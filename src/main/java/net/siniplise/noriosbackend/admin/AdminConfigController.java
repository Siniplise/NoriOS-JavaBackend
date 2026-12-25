package net.siniplise.noriosbackend.admin;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.tts.TtsRouter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/**
 * 管理端：只给运维/管理器用，前端不感知（HANDOFF §2 的 8 个注入脚本不会碰这些路径）。
 *
 * <p>第一个端点是 {@code GET /api/admin/config}：返回「当前真正生效的全部配置」JSON。
 * 管理器的读写契约就在这里——读它渲染表单，写 {@code ./config/nori-backend.json}，
 * 重启后生效。密钥不在里面，只有 {@code secrets.*KeyEnv} 这样的环境变量名。
 *
 * <p>返回 {@code Mono} 而不是直接返回字符串：WebFlux 下所有响应都走响应式管道，
 * 这里暂不涉及阻塞 IO，但接口签名先摆正，免得后面接存储时又改一遍。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminConfigController {

    /** 编译目标（build.gradle.kts 的 --release）：运行时低于这个版本就不兼容。 */
    static final int REQUIRED_JAVA = 21;

    private final ConfigLoader.Loaded loaded;
    private final LlmClient llm;
    private final TtsRouter ttsRouter;
    /** 管理页「AI 与语音」那份热生效配置；有它就以它为准，别拿启动快照误报。 */
    private final AdminAiConfigController aiConfig;

    /** 上次健康探测结果。页面自动轮询只读它，不触发真实调用（LLM/TTS 都要花钱）。 */
    private volatile HealthReport cachedHealth;
    /** 单飞中的健康探测；完成后由 doFinally 清空。 */
    private volatile Mono<HealthReport> healthInflight;

    public AdminConfigController(ObjectProvider<ConfigLoader.Loaded> configProvider,
                                 ObjectProvider<LlmClient> llmProvider,
                                 ObjectProvider<TtsRouter> ttsProvider,
                                 ObjectProvider<AdminAiConfigController> aiConfigProvider) {
        // 正常情况下由 main() 注册；万一没注册（比如单测直接起容器），自己读一份兜底
        this.loaded = configProvider.getIfAvailable(ConfigLoader::load);
        this.llm = llmProvider.getIfAvailable();
        this.ttsRouter = ttsProvider.getIfAvailable();
        this.aiConfig = aiConfigProvider.getIfAvailable();
    }

    /** 健康探测读的配置：优先用管理页热生效的那份（保存后会换），没有才用启动快照。 */
    private ConfigLoader.Loaded liveConfig() {
        AdminAiConfigController a = this.aiConfig;
        ConfigLoader.Loaded c = a == null ? null : a.currentConfig();
        return c != null ? c : loaded;
    }

    /** 生效中的完整配置。 */
    @GetMapping(value = "/config", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<JsonNode> effectiveConfig() {
        // 返回 JSON 树而不是字符串：WebFlux 里 String 配 application/json 会被当成字符串值序列化，
        // 出去是带转义引号的一坨，管理器没法当对象读
        return Mono.just(loaded.effectiveTree());
    }

    /** 配置来源与拼错的字段名，管理器保存前可以先探一眼。 */
    @GetMapping(value = "/config/meta", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Meta> configMeta() {
        return Mono.just(new Meta(loaded.source(), loaded.unknownKeys()));
    }

    /** 管理端返回的元信息。 */
    public record Meta(String source, java.util.List<String> unknownKeys) {
    }

    /**
     * 健康探测（给管理网页用）：不再只是「端口通不通」，而是四个真实项。
     *
     * <ul>
     *   <li><b>LLM API</b>：真发一条极短对话，量端到端延迟；</li>
     *   <li><b>TTS API</b>：真合成一句短语音（当前 TTS 服务商，量延迟）；</li>
     *   <li><b>人格（进程内）</b>：本进程承接，恒正常；</li>
     *   <li><b>Java 运行时</b>：当前版本 + 是否满足编译目标 Java 21。</li>
     * </ul>
     *
     * <p>不暴露旧 Node 代理 / 游戏 exe：两者都已退场，留着只会被误读成「服务没起」。
     *
     * <p><b>只在需要时真探</b>（真探会调一次 LLM 短对话 + 一次 TTS 合成，计费且慢）：
     * 默认（{@code fresh=false}）有上次结果就直接返回，所以页面 5 秒轮询只读旧结果；
     * 只有手动点「刷新」（{@code fresh=1}）或还没有任何结果（首次打开）时才真探一次。
     * 新结果会被记下，之后的轮询/首屏都读它。
     */
    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<HealthReport> health(@org.springframework.web.bind.annotation.RequestParam(name = "fresh", required = false, defaultValue = "false") boolean fresh) {
        HealthReport c = cachedHealth;
        if (!fresh && c != null) {
            return Mono.just(c);
        }
        // 单飞：页面可能在首屏并发拉两次、每 5 秒轮询一次；同一时刻只跑一次真探测，
        // 后到的请求（含 fresh）复用这次结果，promise 式的 Mono.cache() 保证只订阅一次上游。
        Mono<HealthReport> running = healthInflight;
        if (running != null) {
            return running;
        }
        synchronized (this) {
            running = healthInflight;
            if (running != null) {
                return running;
            }
            Mono<HealthReport> probe = Mono.zip(probeLlm(), probeTts(), Mono.just(inProcessItem()), Mono.just(javaItem()))
                    .map(t -> {
                        HealthReport r = new HealthReport(System.currentTimeMillis(),
                                List.of(t.getT1(), t.getT2(), t.getT3(), t.getT4()));
                        cachedHealth = r;
                        return r;
                    })
                    // doFinally 在 cache 之内：只执行一次，避免后来的订阅者（拿的是已完成缓存）误清新探测的引用
                    .doFinally(signal -> healthInflight = null)
                    .cache();
            healthInflight = probe;
            return probe;
        }
    }

    /**
     * 运行时信息：端口、以及所有 {@code nori.*} 系统属性。
     *
     * <p>这些值来自 <b>JVM 系统属性</b>（{@code -Dnori.*=…}），不在配置文件里，所以 {@code /config} 读不到。
     *
     * <p>只暴露 {@code nori.*} 前缀，不吐全部系统属性——那里面有路径和用户名，没必要给页面看。
     */
    @GetMapping(value = "/runtime", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<RuntimeInfo> runtime() {
        var props = new TreeMap<String, String>();
        for (String k : System.getProperties().stringPropertyNames()) {
            if (k.startsWith("nori.")) {
                props.put(k, System.getProperty(k, ""));
            }
        }
        var ports = new java.util.LinkedHashMap<String, Integer>();
        ports.put("game", loaded.config().ports().game());
        ports.put("admin", loaded.config().ports().admin());
        return Mono.just(new RuntimeInfo(ports, props));
    }

    /** 运行时信息。 */
    public record RuntimeInfo(java.util.Map<String, Integer> ports,
                              java.util.Map<String, String> properties) {
    }

    /** 一个健康项的结果。 */
    public record HealthItem(String name, String url, boolean up, Long ms, String note) {
    }

    /** 健康报告。 */
    public record HealthReport(long at, java.util.List<HealthItem> upstreams) {
    }

    // ---------------------------------------------------------------- 四项探测

    private static HealthItem inProcessItem() {
        return new HealthItem("人格（进程内）", "in-process", true, null,
                "由本进程 PersonaStateController 承接");
    }

    private static HealthItem javaItem() {
        int feature = Runtime.version().feature();
        String version = System.getProperty("java.version", "?");
        String vendor = System.getProperty("java.vendor", "?");
        boolean compatible = feature >= REQUIRED_JAVA;
        String note = compatible
                ? "兼容：编译目标 Java " + REQUIRED_JAVA + "（构建工具链 25），当前 " + feature + " · " + vendor
                : "不兼容：需要 Java " + REQUIRED_JAVA + "+，当前 " + feature + "（请换 Java 21 或 25 运行）";
        return new HealthItem("Java 运行时", "Java " + version, compatible, null, note);
    }

    /** LLM：发一条 8 token 上限的短对话，量端到端延迟。 */
    private Mono<HealthItem> probeLlm() {
        LlmClient c = this.llm;
        if (c == null) {
            return Mono.just(new HealthItem("LLM API", "-", false, null, "LlmClient 未装配"));
        }
        Map<String, Object> diag = c.diagnostics();
        String endpoint = String.valueOf(diag.getOrDefault("endpoint", "-"));
        String model = String.valueOf(diag.getOrDefault("model", "-"));
        String keyEnv = loaded.config().secrets().deepseekKeyEnv();
        if (!c.configured()) {
            return Mono.just(new HealthItem("LLM API", endpoint, false, null, "密钥未配置（环境变量 " + keyEnv + "）"));
        }
        long t0 = System.currentTimeMillis();
        LlmClient.Request req = new LlmClient.Request(
                List.of(Map.of("role", "user", "content", "请只回复两个字：正常")),
                0.1, 8, false, false, false, 8_000, null);
        return c.chat(req)
                .timeout(Duration.ofMillis(9_000))
                .map(reply -> new HealthItem("LLM API", endpoint, true,
                        System.currentTimeMillis() - t0,
                        model + " · 回复「" + shorten(reply.content(), 20) + "」"))
                .onErrorResume(e -> Mono.just(new HealthItem("LLM API", endpoint, false,
                        System.currentTimeMillis() - t0, rootMessage(e))))
                .defaultIfEmpty(new HealthItem("LLM API", endpoint, false,
                        System.currentTimeMillis() - t0, "上游无回复"));
    }

    /** TTS：经 {@link TtsRouter} 真合成一句（当前服务商）。读热生效配置，不读启动快照。 */
    private Mono<HealthItem> probeTts() {
        ConfigLoader.Loaded live = liveConfig();
        NoriConfig.Tts tts = live.config().tts();
        TtsRouter c = this.ttsRouter;
        if (c == null) {
            return Mono.just(new HealthItem("TTS API", "-", false, null, "TtsRouter 未装配"));
        }
        String providerId;
        String providerName;
        try {
            providerId = c.providerId();
            providerName = c.providerDisplayName();
        } catch (RuntimeException e) {
            return Mono.just(new HealthItem("TTS API", "-", false, null, rootMessage(e)));
        }
        String label = "TTS API（" + providerName + "）";
        Map<String, Object> diag = c.diagnostics();
        String baseUrl = String.valueOf(diag.getOrDefault("baseUrl", "-"));
        String voice = String.valueOf(diag.getOrDefault("voice",
                "bailian".equals(providerId) ? tts.bailian().voice() : tts.inworld().voice()));
        String model = String.valueOf(diag.getOrDefault("model", "-"));
        String keyEnv = "bailian".equals(providerId) ? tts.bailian().keyEnv() : tts.inworld().keyEnv();
        if (diag.containsKey("keyConfigured") && !Boolean.TRUE.equals(diag.get("keyConfigured"))) {
            return Mono.just(new HealthItem(label, baseUrl, false, null, "密钥未配置（环境变量 " + keyEnv + "）"));
        }
        long t0 = System.currentTimeMillis();
        // 健康探测只回答「此刻能不能用」，不能跟着真实合成最长 20 秒 + 重试一起等：
        // 封顶 15 秒（LLM 探测 9 秒与之并行）。冷 JVM 首次到上游的 TLS 握手可能十几秒，
        // 10 秒会把刚启动的实例误报成 down，而手动刷新语义下这个 down 会一直留着。
        long probeTimeout = Math.min(15_000L, Math.max(3_000L, tts.timeoutMs() + 2_000L));
        return c.wav48kBytes("你好", voice)
                .timeout(Duration.ofMillis(probeTimeout))
                .map(bytes -> new HealthItem(label, baseUrl, true,
                        System.currentTimeMillis() - t0,
                        model + " · voice " + voice + " · " + bytes.length + " B WAV"))
                .onErrorResume(e -> Mono.just(new HealthItem(label, baseUrl, false,
                        System.currentTimeMillis() - t0, rootMessage(e))))
                .defaultIfEmpty(new HealthItem(label, baseUrl, false,
                        System.currentTimeMillis() - t0, "上游无回复"));
    }

    private static HealthItem probe(String name, String url) {
        if (url == null || url.isBlank()) {
            return new HealthItem(name, "-", false, null, "未配置");
        }
        long t0 = System.currentTimeMillis();
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(Duration.ofMillis(800))
                    .GET()
                    .build();
            java.net.http.HttpResponse<Void> resp = HTTP.send(req,
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            long ms = System.currentTimeMillis() - t0;
            // 连上了就算 up：4xx 只说明根路径没内容，不代表服务没起
            return new HealthItem(name, url, true, ms, "HTTP " + resp.statusCode());
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            String note = e.getClass().getSimpleName();
            Throwable cause = e.getCause();
            if (cause != null) {
                note += " / " + cause.getClass().getSimpleName();
            }
            return new HealthItem(name, url, false, ms, note);
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        if (m == null || m.isBlank()) {
            m = t.getClass().getSimpleName();
        } else if (!(t instanceof java.util.concurrent.TimeoutException)) {
            m = t.getClass().getSimpleName() + " · " + m;
        }
        return shorten(m, 160);
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        String one = s.replace('\n', ' ').replace('\r', ' ').trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    /** 探活用的 HTTP 客户端：**必须连 127.0.0.1 不走系统代理**（本机有代理时会连不上）。 */
    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(600))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();
}
