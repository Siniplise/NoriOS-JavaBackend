package net.siniplise.noriosbackend.tts;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.config.SecretRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 直接连 Inworld TTS REST 的客户端（**不再经过 8880 Python 桥**）。
 *
 * <h2>它替代了什么</h2>
 * 原来链路是 {@code Java → 8880 Python(aiohttp + inworld-tts SDK) → api.inworld.ai}。
 * Python 层只做"供应商适配"（密钥、音色、格式、限长、WAV 长度修补、keepalive），
 * 现在这些收敛进本类 ⇒ 少一个进程、少一份 Python 运行时依赖。
 *
 * <h2>协议（从 SDK 源码核对，不是猜的）</h2>
 * <ul>
 *   <li>整段：{@code POST {base}/tts/v1/voice}，响应 JSON {@code {"audioContent":"<base64>"}}</li>
 *   <li>流式：{@code POST {base}/tts/v1/voice:stream}，响应 **NDJSON**，每行取
 *       {@code result.audioContent}（base64），空行/坏行跳过</li>
 *   <li>鉴权：{@code Authorization: Basic <INWORLD_API_KEY>}
 *       —— key 本身就是 base64 凭据，**直接拼，别二次编码**</li>
 * </ul>
 *
 * <h2>为什么内部只取 PCM@32k</h2>
 * 前端 worklet 固定 32kHz；直接要 {@code PCM}（裸 PCM16LE）就能跳过 WAV 解码与重采样，
 * 少两个"忘了处理"的出错点。只有给 {@code /nori-tts} 的 WAV 兼容端点才请求 WAV@48k。
 *
 * <h2>密钥</h2>
 * 只从 {@code secrets.inworldKeyEnv} 指向的环境变量读（{@link SecretRef}），
 * 日志里只打"已配置/未配置"，绝不回显值。
 */
public class InworldTtsClient implements TtsClient {

    private static final Logger log = LoggerFactory.getLogger(InworldTtsClient.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static final String DEFAULT_BASE_URL = "https://api.inworld.ai";
    private static final String PATH_GENERATE = "/tts/v1/voice";
    private static final String PATH_STREAM = "/tts/v1/voice:stream";

    private final WebClient http;
    private final String baseUrl;
    private final Function<String, String> env;
    private final String keyEnvName;

    private final String model;
    private final String defaultVoice;
    private final String language;
    private final String deliveryMode;
    private final double speakingRate;
    private final double temperature;
    private final int timeoutMs;
    /** ★ 唯一真正的上游并发闸门（8880 下线后，它代替了 Python 侧 concurrency=2）。 */
    private final Semaphore gate;
    private final int gatePermits;

    /** 生产装配：从一层配置 + 进程环境变量构造。 */
    public InworldTtsClient(ConfigLoader.Loaded loaded) {
        this(loaded.config().tts(), loaded.config().secrets().inworldKeyEnv(),
                System::getenv, WebClient.builder().build());
    }

    /** 可注入版本（测试用：假 baseUrl / 假 key / 假 env）。 */
    public InworldTtsClient(NoriConfig.Tts tts, String keyEnvName,
                            Function<String, String> env, WebClient http) {
        this.http = http;
        this.baseUrl = (tts.inworldBaseUrl() == null || tts.inworldBaseUrl().isBlank())
                ? DEFAULT_BASE_URL : tts.inworldBaseUrl().replaceAll("/+$", "");
        this.keyEnvName = keyEnvName;
        this.env = env;
        this.model = blankTo(tts.model(), "inworld-tts-2");
        this.defaultVoice = blankTo(tts.voice(), "Xinyi");
        this.language = blankTo(tts.language(), "zh-CN");
        this.deliveryMode = blankTo(tts.deliveryMode(), "STABLE");
        this.speakingRate = tts.speakingRate() <= 0 ? 0.95 : tts.speakingRate();
        this.temperature = tts.temperature() < 0 ? 0.9 : tts.temperature();
        this.timeoutMs = tts.timeoutMs() <= 0 ? 20_000 : tts.timeoutMs();
        // ★ 旧链路是"Java 闸门(3) → Python 闸门(2)"，实际并发 = min(3,2) = 2。
        //   8880 下线后只剩这一道 ⇒ 默认 parallel 也调成 2，**等效替换**而不是悄悄放宽到 3。
        //   （项目默认配置 tts.parallel=2；想放宽要显式改配置并观察 Inworld 的 429。）
        this.gatePermits = Math.max(1, tts.parallel());
        this.gate = new Semaphore(gatePermits, true);
        log.info("tts: Inworld 直连 {} model={} voice={} lang={} key={}（{}）并发={}",
                baseUrl, model, defaultVoice, language,
                SecretRef.isPresent(env, keyEnvName) ? "已配置" : "未配置", keyEnvName,
                gatePermits);
    }

    /** 运维/健康端点用：只报"哪个供应商、什么参数、key 有没有配"，**绝不回显 key**。 */
    public java.util.Map<String, Object> diagnostics() {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("provider", "inworld");
        out.put("baseUrl", baseUrl);
        out.put("model", model);
        out.put("voice", defaultVoice);
        out.put("language", language);
        out.put("deliveryMode", deliveryMode);
        out.put("keyConfigured", SecretRef.isPresent(env, keyEnvName));
        return out;
    }

    @Override
    public Mono<short[]> synthesize32k(String text, String voice) {
        return pcm32kBytes(text, voice).map(InworldTtsClient::pcm16leToShorts);
    }

    /**
     * 合成裸 PCM16LE@32kHz（内部台词队列用）。
     *
     * <p>返回的 {@code Mono} emit 恰好一次；失败抛 {@link TtsException}（带可读原因）。
     */
    public Mono<byte[]> pcm32kBytes(String text, String voice) {
        return generate(text, voice, "PCM", 32_000);
    }

    /**
     * 合成整段 WAV@48kHz（给前端 shim 的 {@code /nori-tts} 兼容端点用）。
     *
     * <p>请求 WAV 后回填长度字段：Inworld 流式 WAV 的长度是占位值（见 {@link WavPatcher}）。
     */
    public Mono<byte[]> wav48kBytes(String text, String voice) {
        return generate(text, voice, "WAV", 48_000).map(WavPatcher::patchLengths);
    }

    /**
     * 真流式：边收 Inworld 的 NDJSON 边产出 PCM 块（裸 PCM16LE@32kHz）。
     *
     * <p>调用方（{@code /nori-tts?stream=1}）拿到一块写一块，不要 join ——
     * 首块延迟是这条路唯一的价值。
     */
    public Flux<byte[]> streamPcm32k(String text, String voice) {
        if (text == null || text.isBlank()) {
            return Flux.error(new IllegalArgumentException("text 不能为空"));
        }
        Flux<String> rawLines = Flux.defer(() -> {
            String key = apiKey();
            ObjectNode body = buildBody(text, voice, "PCM", 32_000);
            return http.post()
                    .uri(baseUrl + PATH_STREAM)
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body.toString())
                    .retrieve()
                    .onStatus(status -> status.value() >= 400, response -> response
                            .bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(errorBody -> new TtsException(
                                    "Inworld TTS 返回 " + response.statusCode().value()
                                            + ": " + shorten(errorBody))))
                    .bodyToFlux(DataBuffer.class)
                    .map(InworldTtsClient::textAndRelease)
                    .timeout(Duration.ofMillis(timeoutMs));
        });
        return withPermit(splitLines(rawLines)
                .concatMap(InworldTtsClient::decodeStreamLine)
                .onErrorMap(TimeoutException.class,
                        e -> new TtsException("Inworld TTS 超时（" + timeoutMs + "ms）")));
    }

    // ── 请求 ──────────────────────────────────────────────────

    private Mono<byte[]> generate(String text, String voice, String encoding, int sampleRate) {
        if (text == null || text.isBlank()) {
            return Mono.error(new IllegalArgumentException("text 不能为空"));
        }
        return withPermit(Mono.defer(() -> {
            String key = apiKey();
            ObjectNode body = buildBody(text, voice, encoding, sampleRate);
            return http.post()
                    .uri(baseUrl + PATH_GENERATE)
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body.toString())
                    .retrieve()
                    .onStatus(status -> status.value() >= 400, response -> response
                            .bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(errorBody -> new TtsException(
                                    "Inworld TTS 返回 " + response.statusCode().value()
                                            + ": " + shorten(errorBody))))
                    .bodyToMono(String.class)
                    .map(InworldTtsClient::decodeAudioContent)
                    .timeout(Duration.ofMillis(timeoutMs));
        }).onErrorMap(TimeoutException.class,
                e -> new TtsException("Inworld TTS 超时（" + timeoutMs + "ms）")));
    }

    /** 并发闸门：拿不到许可就等（不拒绝）；等不到才显式失败，绝不无限堆积。 */
    private <T> Mono<T> withPermit(Mono<T> task) {
        return Mono.defer(() -> Mono
                .fromCallable(() -> gate.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(acquired -> acquired
                        ? task.doFinally(signal -> gate.release())
                        : Mono.error(new TtsException(
                                "TTS 并发已满（上限 " + gatePermits + "，等待超时）"))));
    }

    private Flux<byte[]> withPermit(Flux<byte[]> task) {
        return Mono.defer(() -> Mono
                .fromCallable(() -> gate.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS))
                .subscribeOn(Schedulers.boundedElastic()))
                .flatMapMany(acquired -> acquired
                        ? task.doFinally(signal -> gate.release())
                        : Flux.error(new TtsException(
                                "TTS 并发已满（上限 " + gatePermits + "，等待超时）")));
    }

    private String apiKey() {
        try {
            return SecretRef.resolve(env, keyEnvName);
        } catch (IllegalStateException e) {
            throw new TtsException("TTS 密钥不可用：" + e.getMessage());
        }
    }

    /** 请求体形状与官方 SDK 一致（字段名别改）。包可见以便单测直接钉形状。 */
    ObjectNode buildBody(String text, String voice, String encoding, int sampleRate) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("text", text);
        body.put("voiceId", blankTo(voice, defaultVoice));
        body.put("modelId", model);
        ObjectNode audioConfig = body.putObject("audioConfig");
        audioConfig.put("audioEncoding", encoding);
        audioConfig.put("sampleRateHertz", sampleRate);
        audioConfig.put("speakingRate", speakingRate);
        body.put("temperature", temperature);
        if (language != null && !language.isBlank()) {
            body.put("language", language);
        }
        if (deliveryMode != null && !deliveryMode.isBlank()) {
            body.put("deliveryMode", deliveryMode);
        }
        return body;
    }

    // ── 响应解析 ──────────────────────────────────────────────

    private static byte[] decodeAudioContent(String json) {
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (RuntimeException e) {
            throw new TtsException("Inworld TTS 响应不是合法 JSON");
        }
        JsonNode audio = node.path("audioContent");
        if (!audio.isTextual() || audio.asString().isEmpty()) {
            throw new TtsException("Inworld TTS 响应缺少 audioContent");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(audio.asString());
        } catch (IllegalArgumentException e) {
            throw new TtsException("Inworld TTS 的 audioContent 不是合法 base64");
        }
        if (bytes.length == 0) {
            throw new TtsException("Inworld TTS 返回空音频");
        }
        return bytes;
    }

    /** 流式的一行：{@code {"result":{"audioContent":"..."}}}；其它行（空/心跳/坏行）跳过。 */
    private static Flux<byte[]> decodeStreamLine(String line) {
        if (line == null || line.isBlank()) {
            return Flux.empty();
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(line);
        } catch (RuntimeException e) {
            return Flux.empty();   // 坏行跳过：SDK 也是这个行为
        }
        JsonNode audio = node.path("result").path("audioContent");
        if (!audio.isTextual() || audio.asString().isEmpty()) {
            return Flux.empty();
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(audio.asString());
            return bytes.length == 0 ? Flux.empty() : Flux.just(bytes);
        } catch (IllegalArgumentException e) {
            return Flux.empty();
        }
    }

    /**
     * NDJSON 行切分。
     *
     * <p>★ 不能假设"一个网络块 = 一行"：块边界可能落在 JSON 中间。
     * 这里保留半行缓冲，只把完整行往下游送（订阅时才创建缓冲，避免多订阅互相污染）。
     */
    static Flux<String> splitLines(Flux<String> chunks) {
        return Flux.defer(() -> {
            StringBuilder pending = new StringBuilder();
            Flux<String> complete = chunks.concatMap(chunk -> {
                pending.append(chunk);
                List<String> lines = new ArrayList<>();
                int index;
                while ((index = pending.indexOf("\n")) >= 0) {
                    String line = pending.substring(0, index);
                    pending.delete(0, index + 1);
                    if (!line.isBlank()) {
                        lines.add(line);
                    }
                }
                return Flux.fromIterable(lines);
            });
            return complete.concatWith(Flux.defer(() -> {
                String rest = pending.toString();
                return rest.isBlank() ? Flux.empty() : Flux.just(rest);
            }));
        });
    }

    static short[] pcm16leToShorts(byte[] pcm) {
        short[] samples = new short[pcm.length / 2];
        ByteBuffer buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples.length; i++) {
            samples[i] = buffer.getShort();
        }
        return samples;
    }

    private static String textAndRelease(DataBuffer buffer) {
        try {
            return buffer.toString(StandardCharsets.UTF_8);
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "…" : oneLine;
    }

    private static String blankTo(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
