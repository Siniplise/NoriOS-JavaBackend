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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import javax.net.ssl.SSLException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.ProxyProvider;
import reactor.util.retry.Retry;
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
@Component
public class InworldTtsClient implements TtsProvider {

    private static final Logger log = LoggerFactory.getLogger(InworldTtsClient.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static final String DEFAULT_BASE_URL = "https://api.inworld.ai";
    private static final String PATH_GENERATE = "/tts/v1/voice";
    private static final String PATH_STREAM = "/tts/v1/voice:stream";

    private final WebClient http;
    /** 直连备用客户端：仅当 http 带代理时非空；代理请求失败时自动改走它。 */
    private final WebClient directHttp;
    /** 代理失败后的直连冷却截止时间（毫秒时间戳）：冷却期内直接走直连，别每个请求都先等一次代理失败。 */
    private volatile long directUntil;
    /** 代理失败后优先直连多久（毫秒）；过后重新试代理。 */
    private static final long DIRECT_COOLDOWN_MS = 5 * 60_000L;
    private final Function<String, String> env;
    // 管理页 AI/TTS 配置热重载：以下参数保存后会重新计算（reload），所以不能是 final
    private volatile String baseUrl;
    private volatile String keyEnvName;
    private volatile String model;
    private volatile String defaultVoice;
    private volatile String language;
    private volatile String deliveryMode;
    private volatile double speakingRate;
    private volatile double temperature;
    private volatile int timeoutMs;
    /** ★ 唯一真正的上游并发闸门（8880 下线后，它代替了 Python 侧 concurrency=2）。 */
    private final Semaphore gate;
    private final int gatePermits;

    /**
     * 生产装配：从一层配置 + 进程环境变量构造（@Autowired 因为还有可直接 new 的测试构造器）。
     */
    @Autowired
    public InworldTtsClient(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        this(loadTts(configProvider), System::getenv, productionClients());
    }

    /** 构造期取配置；只读，不碰 this。 */
    private static NoriConfig.Tts loadTts(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        return loaded.config().tts();
    }

    /** 生产客户端对：走代理的那只（没代理时就是直连那只）+ 直连备用。 */
    private record Clients(WebClient http, WebClient direct) {
    }

    /**
     * 生产用 HTTP 客户端对。
     *
     * <p>TLS 握手超时从 Netty 默认的 10s 放宽到 20s（与默认 {@code timeoutMs} 对齐）——
     * 本机走规则模式代理时，到 {@code api.inworld.ai} 的握手偶发超过 10s，
     * 默认值会把还在握手的请求直接判死，而 {@code timeoutMs} 管不到这一步。
     *
     * <p>系统代理按「系统属性 → 环境变量 → gsettings」的顺序找（浏览器规则模式走 127.0.0.1:7897）。
     * 找到了就**先走代理**，同时建一只直连备用：代理请求失败时自动改直连（见 {@link #markProxyUnusable}）。
     */
    private static Clients productionClients() {
        ProxyTarget proxy = resolveProxy();
        WebClient direct = buildWebClient(null);
        if (proxy == null) {
            log.info("tts: Inworld 直连（未发现系统代理）");
            return new Clients(direct, null);
        }
        log.info("tts: Inworld 优先走代理 {}:{}（失败自动回退直连）", proxy.host(), proxy.port());
        return new Clients(buildWebClient(proxy), direct);
    }

    private static WebClient buildWebClient(ProxyTarget proxy) {
        HttpClient netty = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .secure(spec -> spec.sslContext(defaultClientSslContext())
                        .handshakeTimeout(handshakeTimeoutFor(proxy)));
        if (proxy != null) {
            netty = netty.proxy(p -> p.type(ProxyProvider.Proxy.HTTP)
                    .host(proxy.host()).port(proxy.port())
                    // 代理隧道（HTTP CONNECT）的连接超时，默认 10 秒，且不受 CONNECT_TIMEOUT_MILLIS 管：
                    // 7897 这种「端口在听但不回话」的代理会拖满 10 秒，回退直连来不及。压到 3 秒，失败立刻改直连。
                    .connectTimeoutMillis(PROXY_CONNECT_TIMEOUT_MS));
        }
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(netty))
                // 长句 PCM 响应（base64 后的 JSON）会超过 Spring 默认的 256KB 读缓冲：
                // DataBufferLimitException: Exceeded limit on max bytes to buffer : 262144。
                .codecs(c -> c.defaultCodecs().maxInMemorySize(MAX_IN_MEMORY_BYTES))
                .build();
    }

    /** 代理隧道的连接超时：超过它就算代理不通，走已建好的直连备用。 */
    private static final long PROXY_CONNECT_TIMEOUT_MS = 3_000L;

    /** 走代理时 TLS 握手超时：代理把隧道晾着不回数据时，4 秒就判定并回退直连。 */
    private static final long PROXY_TLS_HANDSHAKE_TIMEOUT_SECONDS = 4L;

    /**
     * TLS 握手超时：直连保留原来的 20 秒；走代理时压到 4 秒。
     *
     * <p>7897 会对 CONNECT 回 200、然后把隧道晾在那儿不回数据（TLS 握不了手），只压 CONNECT
     * 隧道超时没用（那一步已经成功）。等满 20 秒才回退的话健康探测早超时了。
     */
    static Duration handshakeTimeoutFor(ProxyTarget proxy) {
        return proxy != null
                ? Duration.ofSeconds(PROXY_TLS_HANDSHAKE_TIMEOUT_SECONDS)
                : Duration.ofSeconds(20);
    }

    /** 单次响应最大读取字节数（长句 WAV/PCM 的 base64 JSON 远超 256KB）。 */
    private static final int MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024;

    /** 按文本长度放宽单次请求超时：长句合成本身更慢，固定 timeoutMs 会把还在生成的句子判死。 */
    private Duration timeoutFor(String text) {
        int len = text == null ? 0 : text.length();
        long ms = Math.max(timeoutMs, 8_000L + len * 1_200L);
        return Duration.ofMillis(Math.min(ms, 120_000L));
    }


    /** 代理目标（host + port）。 */
    record ProxyTarget(String host, int port) {
    }

    /** 按系统属性 → 环境变量 → gsettings 的顺序取系统代理；都没有则返回 null（直连）。 */
    static ProxyTarget resolveProxy() {
        String hp = System.getProperty("https.proxyHost", System.getProperty("http.proxyHost", ""));
        String pp = System.getProperty("https.proxyPort", System.getProperty("http.proxyPort", ""));
        if (!hp.isBlank() && !pp.isBlank()) {
            return parseProxy(hp + ":" + pp);
        }
        for (String name : new String[]{"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"}) {
            String v = System.getenv(name);
            if (v != null && !v.isBlank()) {
                ProxyTarget t = parseProxy(v);
                if (t != null) return t;
            }
        }
        return gnomeProxy();
    }

    /** 解析 "http://host:port" / "host:port" / "http://user:pass@host:port"。 */
    private static ProxyTarget parseProxy(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int at = s.lastIndexOf('@');
        if (at >= 0) s = s.substring(at + 1);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon <= 0) return null;
        try {
            int port = Integer.parseInt(s.substring(colon + 1));
            String host = s.substring(0, colon);
            return host.isBlank() || port <= 0 ? null : new ProxyTarget(host, port);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Linux 桌面：读 GNOME 系统代理（gsettings）。非 Linux / 命令不存在一律忽略。 */
    private static ProxyTarget gnomeProxy() {
        try {
            String mode = gsettings("get", "org.gnome.system.proxy", "mode");
            if (mode == null || !mode.contains("manual")) return null;
            String host = gsettings("get", "org.gnome.system.proxy.https", "host");
            String port = gsettings("get", "org.gnome.system.proxy.https", "port");
            if (host == null || host.isBlank()) {
                host = gsettings("get", "org.gnome.system.proxy.http", "host");
                port = gsettings("get", "org.gnome.system.proxy.http", "port");
            }
            if (host == null || host.isBlank() || port == null) return null;
            host = host.replace("'", "").trim();
            int p = Integer.parseInt(port.trim());
            return p > 0 ? new ProxyTarget(host, p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String gsettings(String... args) {
        try {
            String[] cmd = new String[args.length + 1];
            cmd[0] = "gsettings";
            System.arraycopy(args, 0, cmd, 1, args.length);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return p.exitValue() == 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 系统信任库的客户端 TLS 上下文（默认配置，只把构建期受检异常收成运行时异常）。 */
    private static SslContext defaultClientSslContext() {
        try {
            return SslContextBuilder.forClient().build();
        } catch (SSLException e) {
            throw new IllegalStateException("初始化 TTS TLS 上下文失败", e);
        }
    }

    /** 可注入版本（测试用：假 baseUrl / 假 key / 假 env；keyEnv 从 tts.inworld().keyEnv() 读）。 */
    public InworldTtsClient(NoriConfig.Tts tts, Function<String, String> env, WebClient http) {
        this(tts, env, http, null);
    }

    /** 生产装配用：http 首选 + direct 直连备用（见 {@link #productionClients()}）。 */
    private InworldTtsClient(NoriConfig.Tts tts, Function<String, String> env, Clients clients) {
        this(tts, env, clients.http(), clients.direct());
    }

    /**
     * 可注入版本：{@code http} 是首选客户端（生产是带代理的那只），{@code direct} 是直连备用
     * （代理失败时自动改走它；没代理时传 null）。
     */
    public InworldTtsClient(NoriConfig.Tts tts, Function<String, String> env,
                            WebClient http, WebClient direct) {
        this.http = http;
        this.directHttp = direct;
        this.env = env;
        // ★ 旧链路是"Java 闸门(3) → Python 闸门(2)"，实际并发 = min(3,2) = 2。
        //   8880 下线后只剩这一道 ⇒ 默认 parallel 也调成 2，**等效替换**而不是悄悄放宽到 3。
        //   （项目默认配置 tts.parallel=2；想放宽要显式改配置并观察 Inworld 的 429。）
        //   闸门容量只在启动时定（改 tts.parallel 需重启）；其余参数支持热重载。
        this.gatePermits = Math.max(1, tts.parallel());
        this.gate = new Semaphore(gatePermits, true);
        applyConfig(tts);
    }

    @Override
    public String id() {
        return "inworld";
    }

    @Override
    public String displayName() {
        return "Inworld";
    }

    /**
     * 热重载（管理页保存 AI/TTS 配置后调用）：端点 / 模型 / 音色 / 语言 / 语速 / 温度 / 超时 / 密钥变量名。
     *
     * <p>并发闸门容量 {@code tts.parallel} 不在这里改（信号量不可扩容），需重启。
     * 密钥每次请求按 {@code keyEnvName} 现读（{@link #apiKey()}），所以换环境变量名即时生效。
     */
    @Override
    public synchronized void reload(NoriConfig config) {
        applyConfig(config.tts());
    }

    /**
     * 落配置（构造器与 {@link #reload} 共用）：private 不可覆盖，构造期调用不会让 {@code this} 逃逸。
     */
    private void applyConfig(NoriConfig.Tts tts) {
        NoriConfig.Inworld inworld = tts.inworld();
        this.baseUrl = (inworld == null || inworld.baseUrl() == null || inworld.baseUrl().isBlank())
                ? DEFAULT_BASE_URL : inworld.baseUrl().replaceAll("/+$", "");
        this.keyEnvName = inworld == null ? null : inworld.keyEnv();
        this.model = blankTo(inworld == null ? null : inworld.model(), "inworld-tts-2");
        this.defaultVoice = blankTo(inworld == null ? null : inworld.voice(), "Xinyi");
        this.language = blankTo(inworld == null ? null : inworld.language(), "zh-CN");
        this.deliveryMode = blankTo(inworld == null ? null : inworld.deliveryMode(), "STABLE");
        this.speakingRate = inworld == null || inworld.speakingRate() <= 0 ? 0.95 : inworld.speakingRate();
        this.temperature = inworld == null || inworld.temperature() < 0 ? 0.9 : inworld.temperature();
        this.timeoutMs = tts.timeoutMs() <= 0 ? 20_000 : tts.timeoutMs();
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
        // Inworld 输出偏小（实测 RMS 约 -25 dBFS，峰值 0.27），这里按 RMS 归一到 -16 dBFS 再交给前端。
        return generate(text, voice, "PCM", 32_000).map(PcmNormalizer::normalize16le);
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
        Duration timeout = timeoutFor(text);
        Flux<String> rawLines = Flux.defer(() -> {
            WebClient primary = preferred();
            return streamOnce(primary, text, voice, timeout)
                    .onErrorResume(err -> {
                        WebClient direct = this.directHttp;
                        if (direct == null || primary == direct || !isNetworkFailure(err)) {
                            return Flux.error(err);
                        }
                        markProxyUnusable(err);
                        return streamOnce(direct, text, voice, timeout);
                    });
        });
        return withPermit(splitLines(rawLines)
                .concatMap(InworldTtsClient::decodeStreamLine)
                .onErrorMap(TimeoutException.class,
                        e -> new TtsException("Inworld TTS 超时（" + timeout.toMillis() + "ms）")));
    }

    // ── 请求 ──────────────────────────────────────────────────

    private Mono<byte[]> generate(String text, String voice, String encoding, int sampleRate) {
        if (text == null || text.isBlank()) {
            return Mono.error(new IllegalArgumentException("text 不能为空"));
        }
        Duration timeout = timeoutFor(text);
        return withPermit(Mono.defer(() -> {
            WebClient primary = preferred();
            return generateOnce(primary, text, voice, encoding, sampleRate, timeout)
                    .onErrorResume(err -> {
                        WebClient direct = this.directHttp;
                        if (direct == null || primary == direct || !isNetworkFailure(err)) {
                            return Mono.error(err);
                        }
                        markProxyUnusable(err);
                        return generateOnce(direct, text, voice, encoding, sampleRate, timeout);
                    });
        })).onErrorMap(TimeoutException.class,
                e -> new TtsException("Inworld TTS 超时（" + timeout.toMillis() + "ms）"))
                .retryWhen(Retry.backoff(2, Duration.ofMillis(400))
                        .maxBackoff(Duration.ofSeconds(2))
                        .filter(InworldTtsClient::retryable)
                        .onRetryExhaustedThrow((spec, signal) -> signal.failure())
                        .doBeforeRetry(signal -> log.warn(
                                "tts: Inworld 合成第 {} 次重试：{}",
                                signal.totalRetries() + 1, signal.failure().toString())));
    }

    /** 用指定客户端发一次整段合成请求（不重试）。 */
    private Mono<byte[]> generateOnce(WebClient client, String text, String voice,
                                      String encoding, int sampleRate, Duration timeout) {
        String key = apiKey();
        ObjectNode body = buildBody(text, voice, encoding, sampleRate);
        return client.post()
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
                .timeout(timeout);
    }

    /** 用指定客户端发一次流式请求（不重试）。 */
    private Flux<String> streamOnce(WebClient client, String text, String voice, Duration timeout) {
        String key = apiKey();
        ObjectNode body = buildBody(text, voice, "PCM", 32_000);
        return client.post()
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
                .timeout(timeout);
    }

    /** 本次请求先用哪只客户端：代理失败后的冷却期内直接走直连。 */
    private WebClient preferred() {
        WebClient direct = this.directHttp;
        if (direct != null && System.currentTimeMillis() < directUntil) {
            return direct;
        }
        return http;
    }

    /**
     * 代理请求失败（网络级）后：改用直连重试，并在一段时间内跳过代理。
     *
     * <p>代理不通时每个请求都要先等一遍 connect/handshake 超时（几十秒）才轮到直连，太慢；
     * 这里记住失败，{@link #DIRECT_COOLDOWN_MS} 内直接用直连，过后再重新试代理。
     */
    private void markProxyUnusable(Throwable err) {
        directUntil = System.currentTimeMillis() + DIRECT_COOLDOWN_MS;
        log.warn("tts: 代理请求失败（{}），改用直连重试；接下来 {} 分钟内优先直连",
                briefError(err), DIRECT_COOLDOWN_MS / 60_000L);
    }

    /** 是否网络级失败（连接/握手/读超时）：这类错误值得切直连；HTTP 4xx/5xx（TtsException）不算。 */
    private static boolean isNetworkFailure(Throwable t) {
        if (t instanceof TtsException) {
            return false;
        }
        for (Throwable cur = t; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            if (cur instanceof WebClientRequestException
                    || cur instanceof java.io.IOException
                    || cur instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static String briefError(Throwable err) {
        String m = err == null ? ""
                : (err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage());
        return m.length() > 160 ? m.substring(0, 160) + "…" : m;
    }

    /**
     * 哪些错误值得重试：网络/握手/超时/5xx/429/并发等待满。
     *
     * <p>4xx（429 除外）是请求本身的问题，重试只会白等；握手超时（{@code SslHandshakeTimeoutException}）
     * 与连接重置是瞬时网络错误，重试一次通常就能拿到音频。
     */
    private static boolean retryable(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            if (cur instanceof WebClientRequestException
                    || cur instanceof java.io.IOException
                    || cur instanceof TimeoutException) {
                return true;
            }
        }
        if (t instanceof TtsException) {
            String m = t.getMessage() == null ? "" : t.getMessage();
            return m.startsWith("Inworld TTS 超时")
                    || m.startsWith("Inworld TTS 返回 5")
                    || m.startsWith("Inworld TTS 返回 429")
                    || m.startsWith("TTS 并发已满");
        }
        return false;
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
        if (!audio.isString() || audio.asString().isEmpty()) {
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
        if (!audio.isString() || audio.asString().isEmpty()) {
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
