package net.siniplise.noriosbackend.tts;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import io.netty.channel.ChannelOption;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.config.SecretRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 阿里云百炼 Qwen TTS 直连客户端（{@code tts.bailian} 配置段）。
 *
 * <h2>协议（实测核对）</h2>
 * <ul>
 *   <li>合成：{@code POST {base}/api/v1/services/audio/tts/SpeechSynthesizer}，鉴权
 *       {@code Authorization: Bearer <key>}，JSON body 里 {@code input} 放文本/音色/格式等</li>
 *   <li>非流式：响应 JSON 的 {@code output.audio.url} 是预签名 URL，音频要再 GET 一次下载
 *       （{@code output.audio.data} 为空）；{@code usage.characters} 是计费字数</li>
 *   <li>流式：加 {@code X-DashScope-SSE: enable} + {@code Accept: text/event-stream}，响应是一串
 *       {@code data:{...}} 事件；{@code output.type=sentence-synthesis} 的 {@code output.audio.data}
 *       是 base64 的 PCM 分片，{@code output.finish_reason=stop} 表示结束</li>
 * </ul>
 *
 * <p>只在本机内部统一产出：裸 PCM16LE@32kHz（给前端 worklet）与 WAV@48kHz（兼容端点）。
 *
 * <h2>密钥</h2>
 * 只从 {@code tts.bailian.keyEnv} 指向的环境变量读（{@link SecretRef}），日志只打"已配置/未配置"，
 * 绝不回显值；预签名音频 URL 也不进日志。
 */
@Component
public class BailianTtsClient implements TtsProvider {

    private static final Logger log = LoggerFactory.getLogger(BailianTtsClient.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static final String ID = "bailian";
    static final String DISPLAY_NAME = "百炼 Qwen TTS";
    static final String DEFAULT_MODEL = "qwen-audio-3.1-tts-plus";
    static final String DEFAULT_KEY_ENV = "DASHSCOPE_API_KEY";
    static final int PCM_SAMPLE_RATE = 32_000;
    static final int WAV_SAMPLE_RATE = 48_000;

    private static final int DEFAULT_TIMEOUT_MS = 20_000;
    /** 单次响应最大读取字节数（长句 PCM 的 JSON 远超 Spring 默认的 256KB）。 */
    private static final int MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024;
    /** 音频下载响应也允许大一点（整段 32k PCM）。 */
    private static final String PATH_SYNTHESIZE = "/api/v1/services/audio/tts/SpeechSynthesizer";

    /** 配置段里 {@code bailian} 缺失时的空值兜底；各字段都走"空则用默认"的解析。 */
    private static final NoriConfig.Bailian EMPTY_BAILIAN =
            new NoriConfig.Bailian("", "", "", "", "", 0, 0, 0, "", false, false, "");

    private final WebClient http;
    private final Function<String, String> env;
    // 管理页保存配置后可热改：以下字段都是 volatile，reload 里整体替换
    private volatile String baseUrl;
    private volatile String workspace;
    private volatile String model;
    private volatile String defaultVoice;
    private volatile String language;
    private volatile double rate;
    private volatile double pitch;
    private volatile int volume;
    private volatile String instruction;
    private volatile boolean enableSsml;
    private volatile boolean markdownFilter;
    private volatile String keyEnvName;
    private volatile int timeoutMs;
    /** 上游并发闸门（tts.parallel；容量只在启动时定，热改不了）。 */
    private final Semaphore gate;
    private final int gatePermits;

    /** 生产装配：从配置 + 进程环境变量构造。 */
    @Autowired
    public BailianTtsClient(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        this(configProvider.getIfAvailable(ConfigLoader::load).config().tts(),
                System::getenv, productionHttp());
    }

    /** 可注入版本（测试用：假 baseUrl / 假 key / 假 env）。 */
    public BailianTtsClient(NoriConfig.Tts tts, Function<String, String> env, WebClient http) {
        this.env = env;
        this.http = http;
        this.gatePermits = Math.max(1, tts.parallel());
        this.gate = new Semaphore(gatePermits, true);
        applyConfig(tts);
    }

    private static WebClient productionHttp() {
        HttpClient netty = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(netty))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(MAX_IN_MEMORY_BYTES))
                .build();
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return DISPLAY_NAME;
    }

    /** 热重载（管理页保存 AI/TTS 配置后调用）。 */
    @Override
    public synchronized void reload(NoriConfig config) {
        applyConfig(config.tts());
    }

    /**
     * 落配置（构造器与 {@link #reload} 共用）：private 不可覆盖，构造期调用不会让 {@code this} 逃逸。
     */
    private void applyConfig(NoriConfig.Tts tts) {
        NoriConfig.Bailian b = tts.bailian() != null ? tts.bailian() : EMPTY_BAILIAN;
        this.baseUrl = trim(b.baseUrl()).replaceAll("/+$", "");
        this.workspace = trim(b.workspace());
        this.model = blankTo(trim(b.model()), DEFAULT_MODEL);
        this.defaultVoice = trim(b.voice());
        this.language = trim(b.language());
        this.rate = b.rate() <= 0 ? 1.0 : b.rate();
        this.pitch = b.pitch() <= 0 ? 1.0 : b.pitch();
        this.volume = b.volume() <= 0 ? 50 : b.volume();
        this.instruction = trim(b.instruction());
        this.enableSsml = b.enableSsml();
        this.markdownFilter = b.markdownFilter();
        this.keyEnvName = blankTo(trim(b.keyEnv()), DEFAULT_KEY_ENV);
        this.timeoutMs = tts.timeoutMs() <= 0 ? DEFAULT_TIMEOUT_MS : tts.timeoutMs();
        log.info("tts: 百炼直连 {} model={} voice={} key={}（{}）并发={}",
                describeBaseUrl(), model, defaultVoice,
                SecretRef.isPresent(env, keyEnvName) ? "已配置" : "未配置", keyEnvName,
                gatePermits);
    }

    /** 运维/健康端点用：只报"哪个供应商、什么参数、key 有没有配"，**绝不回显 key**。 */
    @Override
    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", ID);
        out.put("baseUrl", describeBaseUrl());
        out.put("workspace", workspace);
        out.put("model", model);
        out.put("voice", defaultVoice);
        out.put("language", language);
        out.put("rate", rate);
        out.put("pitch", pitch);
        out.put("volume", volume);
        out.put("keyConfigured", SecretRef.isPresent(env, keyEnvName));
        return out;
    }

    @Override
    public Mono<short[]> synthesize32k(String text, String voice) {
        return pcm32kBytes(text, voice).map(BailianTtsClient::pcm16leToShorts);
    }

    /** 合成裸 PCM16LE@32kHz（内部台词队列用）：非流式 + 归一化响度。 */
    @Override
    public Mono<byte[]> pcm32kBytes(String text, String voice) {
        return synthesizePcm(text, voice, PCM_SAMPLE_RATE).map(BailianTtsClient::normalizeForPlayback);
    }

    /** 整段 WAV@48kHz：32k PCM 经 {@link Resampler} 重采样到 48k，再套 44 字节 RIFF 头。 */
    @Override
    public Mono<byte[]> wav48kBytes(String text, String voice) {
        return synthesizePcm(text, voice, PCM_SAMPLE_RATE)
                .map(BailianTtsClient::normalizeForPlayback)
                .map(BailianTtsClient::wav48kFromPcm32k);
    }

    /**
     * 真流式：SSE 事件里的 PCM 分片边收边产出（裸 PCM16LE@32kHz）。
     *
     * <p>分片可能落在半个样本上：保留 1 字节 carry 与下一片拼齐再下发。
     * 上游没有给 {@code finish_reason=stop} 就断开视为断流，显式报错。
     */
    @Override
    public Flux<byte[]> streamPcm32k(String text, String voice) {
        if (text == null || text.isBlank()) {
            return Flux.error(new IllegalArgumentException("text 不能为空"));
        }
        return withPermit(Flux.defer(() -> streamOnce(text, voice)));
    }

    // ── 请求 ──────────────────────────────────────────────────

    private Mono<byte[]> synthesizePcm(String text, String voice, int sampleRate) {
        if (text == null || text.isBlank()) {
            return Mono.error(new IllegalArgumentException("text 不能为空"));
        }
        return withPermit(Mono.defer(() -> synthesizeOnce(text, voice, sampleRate)));
    }

    /** 非流式：POST 拿预签名 URL，再 GET 下载音频（URL 不进日志）。 */
    private Mono<byte[]> synthesizeOnce(String text, String voice, int sampleRate) {
        String v = requireVoice(voice);
        String url = synthesisUrl();
        String key = apiKey();
        String body = buildBody(text, v, "pcm", sampleRate).toString();
        return http.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .onStatus(status -> status.value() >= 400, response -> response
                        .bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(error -> new TtsException(
                                "百炼 TTS 返回 " + response.statusCode().value() + ": " + shorten(error))))
                .bodyToMono(String.class)
                .map(BailianTtsClient::audioUrlFromResponse)
                .flatMap(this::download)
                .timeout(Duration.ofMillis(timeoutMs))
                .onErrorMap(this::mapError);
    }

    /** 流式：SSE 逐事件解析。 */
    private Flux<byte[]> streamOnce(String text, String voice) {
        String v = requireVoice(voice);
        String url = synthesisUrl();
        String key = apiKey();
        String body = buildBody(text, v, "pcm", PCM_SAMPLE_RATE).toString();
        AtomicBoolean finished = new AtomicBoolean();
        AtomicReference<byte[]> carry = new AtomicReference<>();
        AtomicReference<String> lastUsage = new AtomicReference<>();
        return http.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                .header("X-DashScope-SSE", "enable")
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .onStatus(status -> status.value() >= 400, response -> response
                        .bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(error -> new TtsException(
                                "百炼 TTS 返回 " + response.statusCode().value() + ": " + shorten(error))))
                // 不用 bodyToFlux(String.class)：text/event-stream 会被 Spring 的 SSE 解码器接管，
                // 多个事件的 data 会被直接拼在一起（丢换行）。这里拿原始字节自己按行切。
                .bodyToFlux(byte[].class)
                .transform(BailianTtsClient::splitLines)
                .concatMap(line -> decodeSseLine(line, carry, finished, lastUsage))
                .concatWith(Mono.defer(() -> {
                    if (!finished.get()) {
                        return Mono.error(new TtsException(
                                "百炼 TTS 流式响应中断：未收到 finish_reason=stop"));
                    }
                    String usage = lastUsage.get();
                    if (usage != null) {
                        log.debug("tts: 百炼流式合成完成 usage={}", usage);
                    }
                    return Mono.empty();
                }))
                .timeout(Duration.ofMillis(timeoutMs))
                .onErrorMap(this::mapError);
    }

    /** 二次下载音频（预签名 URL，不带 Authorization，也不写日志）。 */
    private Mono<byte[]> download(String audioUrl) {
        return http.get()
                // 传 URI 对象：预签名 URL 里已含 %XX 编码，.uri(String) 会再编码一次（%25）导致 OSS 签名失配
                .uri(URI.create(audioUrl))
                .retrieve()
                .onStatus(status -> status.value() >= 400, response -> response
                        .bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(error -> new TtsException(
                                "百炼 TTS 音频下载失败 " + response.statusCode().value()
                                        + ": " + shorten(error))))
                .bodyToMono(byte[].class);
    }

    // ── 响应解析 ──────────────────────────────────────────────

    /**
     * 非流式响应 → 音频 URL；读 usage.characters / request_id 打日志（不含 key/URL）。
     *
     * <p>包可见以便单测直接钉解析行为。
     */
    static String audioUrlFromResponse(String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (RuntimeException e) {
            throw new TtsException("百炼 TTS 响应不是合法 JSON");
        }
        String code = text(root, "code");
        if (!code.isEmpty()) {
            throw new TtsException("百炼 TTS 返回错误 " + code + "：" + text(root, "message"));
        }
        JsonNode output = root.path("output");
        JsonNode chars = root.path("usage").path("characters");
        log.info("tts: 百炼合成完成 chars={} requestId={}",
                chars.isNumber() ? chars.asInt() : -1, text(root, "request_id"));
        String audioUrl = text(output.path("audio"), "url");
        if (audioUrl.isEmpty()) {
            throw new TtsException("百炼 TTS 响应缺少 output.audio.url");
        }
        return audioUrl;
    }

    /** 流式的一行：SSE {@code data:{...}} 或（上游未走 SSE 时）裸 JSON 行。 */
    private static Flux<byte[]> decodeSseLine(String line, AtomicReference<byte[]> carry,
                                              AtomicBoolean finished, AtomicReference<String> lastUsage) {
        String payload = ssePayload(line);
        if (payload.isEmpty()) {
            return Flux.empty();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(payload);
        } catch (RuntimeException e) {
            log.debug("tts: 百炼流式跳过无法解析的行");
            return Flux.empty();
        }
        JsonNode usage = root.path("usage");
        if (usage.path("characters").isNumber()) {
            lastUsage.set(usage.toString());
        }
        String code = text(root, "code");
        if (!code.isEmpty()) {
            throw new TtsException("百炼 TTS 流式错误 " + code + "：" + text(root, "message"));
        }
        JsonNode output = root.path("output");
        if ("stop".equals(text(output, "finish_reason"))) {
            finished.set(true);
        }
        if (!"sentence-synthesis".equals(text(output, "type"))) {
            return Flux.empty();
        }
        String data = text(output.path("audio"), "data");
        if (data.isEmpty()) {
            return Flux.empty();
        }
        byte[] chunk;
        try {
            chunk = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            return Flux.empty();
        }
        return emitPcm(chunk, carry);
    }

    /** 把 base64 解码后的 PCM 分片与 carry 拼齐：奇数长度留 1 字节给下一片。 */
    private static Flux<byte[]> emitPcm(byte[] chunk, AtomicReference<byte[]> carry) {
        byte[] prev = carry.getAndSet(null);
        if (prev != null && prev.length > 0) {
            byte[] joined = new byte[prev.length + chunk.length];
            System.arraycopy(prev, 0, joined, 0, prev.length);
            System.arraycopy(chunk, 0, joined, prev.length, chunk.length);
            chunk = joined;
        }
        if (chunk.length % 2 != 0) {
            carry.set(new byte[] {chunk[chunk.length - 1]});
            chunk = Arrays.copyOf(chunk, chunk.length - 1);
        }
        return chunk.length == 0 ? Flux.empty() : Flux.just(chunk);
    }

    /** 从 SSE 行里取 data 负载：剥 {@code data:} 前缀，跳过注释/event/id/retry 行。 */
    private static String ssePayload(String line) {
        if (line == null) {
            return "";
        }
        String s = line.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.startsWith("data:")) {
            return s.substring(5).trim();
        }
        if (s.startsWith(":") || s.startsWith("event:") || s.startsWith("id:") || s.startsWith("retry:")) {
            return "";
        }
        // 上游若忽略 SSE 头回了普通 JSON 正文，整行本身就是负载
        return s;
    }

    // ── 请求体 / 工具 ─────────────────────────────────────────

    /** 请求体形状（字段名以实测为准，别改）。包可见以便单测直接钉形状。 */
    ObjectNode buildBody(String text, String voice, String format, int sampleRate) {
        ObjectNode input = MAPPER.createObjectNode();
        input.put("text", text);
        input.put("voice", voice);
        input.put("format", format);
        input.put("sample_rate", sampleRate);
        input.put("volume", volume);
        input.put("rate", rate);
        input.put("pitch", pitch);
        if (!instruction.isEmpty()) {
            input.put("instruction", instruction);
        }
        if (!language.isEmpty()) {
            input.putArray("language_hints").add(language);
        }
        if (enableSsml) {
            input.put("enable_ssml", true);
        }
        if (markdownFilter) {
            input.put("enable_markdown_filter", true);
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.set("input", input);
        return body;
    }

    /** 32k PCM → 48k WAV（重采样 + 手写 44 字节 RIFF 头）。 */
    static byte[] wav48kFromPcm32k(byte[] pcm32k) {
        short[] samples = pcm16leToShorts(pcm32k);
        short[] resampled = Resampler.resample(samples, PCM_SAMPLE_RATE, WAV_SAMPLE_RATE);
        return wav48kHeader(shortsToPcm16le(resampled));
    }

    /** 给裸 PCM16LE@48k 套 44 字节 RIFF/WAVE 头（16bit 单声道 48k）。 */
    static byte[] wav48kHeader(byte[] pcm48k) {
        ByteBuffer b = ByteBuffer.allocate(44 + pcm48k.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII))
                .putInt(36 + pcm48k.length)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII))
                .put("fmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) 1)
                .putInt(WAV_SAMPLE_RATE)
                .putInt(WAV_SAMPLE_RATE * 2)
                .putShort((short) 2)
                .putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII))
                .putInt(pcm48k.length)
                .put(pcm48k);
        return b.array();
    }

    /** 裸 PCM 去掉半个样本的尾巴（奇数长度）再归一化响度。 */
    private static byte[] normalizeForPlayback(byte[] pcm) {
        byte[] even = pcm.length % 2 == 0 ? pcm : Arrays.copyOf(pcm, pcm.length - 1);
        return PcmNormalizer.normalize16le(even);
    }

    static short[] pcm16leToShorts(byte[] pcm) {
        short[] samples = new short[pcm.length / 2];
        ByteBuffer buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples.length; i++) {
            samples[i] = buffer.getShort();
        }
        return samples;
    }

    static byte[] shortsToPcm16le(short[] samples) {
        ByteBuffer buffer = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buffer.putShort(s);
        }
        return buffer.array();
    }

    /**
     * 按行切分字节块（块边界可能落在 UTF-8 字符或 JSON 中间，保留半行缓冲）。
     *
     * <p>{@code 0x0A} 不会出现在 UTF-8 多字节序列里，所以先在字节层找换行，
     * 再对整行做 UTF-8 解码，跨块的多字节字符不会被切坏。
     *
     * <p>订阅时才创建缓冲，避免多订阅互相污染。
     */
    static Flux<String> splitLines(Flux<byte[]> chunks) {
        return Flux.defer(() -> {
            ByteArrayOutputStream pending = new ByteArrayOutputStream();
            Flux<String> complete = chunks.concatMap(chunk -> {
                pending.write(chunk, 0, chunk.length);
                byte[] all = pending.toByteArray();
                pending.reset();
                List<String> lines = new ArrayList<>();
                int start = 0;
                for (int i = 0; i < all.length; i++) {
                    if (all[i] == '\n') {
                        String line = new String(all, start, i - start, StandardCharsets.UTF_8);
                        start = i + 1;
                        if (!line.isBlank()) {
                            lines.add(line);
                        }
                    }
                }
                if (start < all.length) {
                    pending.write(all, start, all.length - start);
                }
                return Flux.fromIterable(lines);
            });
            return complete.concatWith(Flux.defer(() -> {
                String rest = new String(pending.toByteArray(), StandardCharsets.UTF_8)
                        .replace("\r", "");
                return rest.isBlank() ? Flux.empty() : Flux.just(rest);
            }));
        });
    }

    // ── 配置解析 ──────────────────────────────────────────────

    /** {@code baseUrl} 优先，否则由 {@code workspace} 推导出默认区域地址；都没配返回 null。 */
    private String resolvedBaseUrl() {
        if (!baseUrl.isEmpty()) {
            return baseUrl;
        }
        if (!workspace.isEmpty()) {
            return "https://" + workspace + ".cn-beijing.maas.aliyuncs.com";
        }
        return null;
    }

    private String describeBaseUrl() {
        String resolved = resolvedBaseUrl();
        return resolved == null ? "<未配置>" : resolved;
    }

    private String synthesisUrl() {
        String resolved = resolvedBaseUrl();
        if (resolved == null) {
            throw new TtsException(
                    "百炼 TTS 未配置 baseUrl/workspace：请在 tts.bailian.baseUrl 或 tts.bailian.workspace 里填一个");
        }
        return resolved + PATH_SYNTHESIZE;
    }

    /** 请求里的 voice 非空优先，否则用配置默认音色；都空显式报错。 */
    private String requireVoice(String voice) {
        String resolved = blankTo(trim(voice), defaultVoice);
        if (resolved.isEmpty()) {
            throw new TtsException(
                    "百炼 TTS 未配置音色：请在 tts.bailian.voice 里填默认音色，或在请求里指定 voice");
        }
        return resolved;
    }

    private String apiKey() {
        try {
            return SecretRef.resolve(env, keyEnvName);
        } catch (IllegalStateException e) {
            throw new TtsException("TTS 密钥不可用：" + e.getMessage());
        }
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

    // ── 文本小工具 ────────────────────────────────────────────

    private TtsException mapError(Throwable err) {
        if (err instanceof TtsException te) {
            return te;
        }
        if (err instanceof TimeoutException) {
            return new TtsException("百炼 TTS 超时（" + timeoutMs + "ms）");
        }
        return new TtsException("百炼 TTS 请求失败：" + briefError(err));
    }

    private static String briefError(Throwable err) {
        String m = err == null ? ""
                : (err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage());
        return m.length() > 160 ? m.substring(0, 160) + "…" : m;
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.asString() : "";
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String blankTo(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
