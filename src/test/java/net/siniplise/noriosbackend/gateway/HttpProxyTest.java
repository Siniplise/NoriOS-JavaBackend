package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.siniplise.noriosbackend.app.NoriBackendApplication;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * HTTP 反代的真实验证：起一个假上游 + 起完整应用，用 WebClient 当浏览器打过去。
 *
 * <p>为什么不用 mock：反代最容易错的不是"有没有转发"，而是**头/体/状态码在链路上被改坏**。
 * 那种错只有真跑一遍 HTTP 才看得见。
 *
 * <p>用的端口都是 0（随机），不会碰开发机上正在跑的 4174。
 */
class HttpProxyTest {

    private static HttpServer upstream;
    private static String upstreamBase;
    private static final AtomicReference<String> lastRequest = new AtomicReference<>();

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String seen = exchange.getRequestMethod() + " " + exchange.getRequestURI()
                    + " host=" + exchange.getRequestHeaders().getFirst("Host")
                    + " x-test=" + exchange.getRequestHeaders().getFirst("x-test")
                    + " body=" + body;
            lastRequest.set(seen);

            // 注入脚本：这份必须被转发到上游、并由我们改写掉 4173
            if ("/nori-prompt-inject.js".equals(exchange.getRequestURI().getRawPath())) {
                byte[] js = "var NORI_LLM_BASE = \"http://127.0.0.1:4173/v1\";"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("content-type", "text/javascript; charset=utf-8");
                exchange.sendResponseHeaders(200, js.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(js);
                }
                return;
            }
            // 如果我们的 /nori-* 端点被误转发到上游，这里会返回 500，测试立刻暴露
            if (exchange.getRequestURI().getRawPath().startsWith("/nori-")) {
                byte[] leaked = "leaked-to-upstream".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, leaked.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(leaked);
                }
                return;
            }
            byte[] payload = ("echo:" + exchange.getRequestURI().getRawPath()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("x-upstream", "yes");
            exchange.getResponseHeaders().add("Connection", "keep-alive"); // 逐跳头，必须被过滤掉
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        upstream.start();
        upstreamBase = "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @AfterAll
    static void stopUpstream() {
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    private static String startAppAndProxy(String fakeUpstream) {
        ConfigLoader.Loaded loaded = ConfigLoader.load().withGameExe(fakeUpstream);
        SpringApplication app = NoriBackendApplication.newApplication(loaded);
        // 管理端默认要登录（AdminAuthFilter）；这里的断言只测反代没抢走 /api/admin/**，显式关掉鉴权。
        app.setDefaultProperties(Map.of("NORI_ADMIN_AUTH", "off"));
        // 这个测试测的是"能转发"，必须显式要求上游模式：默认 NORI_ARCADE_PROBE=off
        // 会走本地实现，/api/arcade/ws-ticket 由 LocalArcadeController 自己应答，反代根本不过。
        String prev = System.getProperty("nori.arcade.local");
        System.setProperty("nori.arcade.local", "off");
        ConfigurableApplicationContext context;
        try {
            context = app.run("--server.port=0");
        } finally {
            if (prev == null) {
                System.clearProperty("nori.arcade.local");
            } else {
                System.setProperty("nori.arcade.local", prev);
            }
        }
        // 关掉时回收，避免测试之间抢端口（随机端口但仍要释放）
        Runtime.getRuntime().addShutdownHook(new Thread(context::close, "test-close"));
        String port = context.getEnvironment().getProperty("local.server.port");
        return "http://127.0.0.1:" + port;
    }

    @Test
    @DisplayName("GET 透传：状态码、响应体、上游头都在；逐跳头被过滤；Host 被改写成上游")
    void proxiesGet() {
        String proxy = startAppAndProxy(upstreamBase);

        var response = WebClient.create(proxy)
                .get()
                .uri("/assets/app.js?v=1")
                .header("x-test", "hello")
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .map(body -> new Object[] {resp.statusCode().value(), body,
                                resp.headers().asHttpHeaders()}))
                .block(Duration.ofSeconds(15));

        assertThat(response).isNotNull();
        assertThat(response[0]).isEqualTo(200);
        assertThat((String) response[1]).isEqualTo("echo:/assets/app.js");

        var headers = (org.springframework.http.HttpHeaders) response[2];
        assertThat(headers.getFirst("x-upstream")).isEqualTo("yes");
        assertThat(headers.getFirst("connection"))
                .as("逐跳头不能回给客户端").isNull();

        assertThat(lastRequest.get())
                .as("查询串、自定义头要带到上游")
                .contains("GET /assets/app.js?v=1")
                .contains("x-test=hello");
        assertThat(lastRequest.get())
                .as("Host 必须改写成上游，不能是客户端那个端口")
                .contains("host=127.0.0.1:" + upstream.getAddress().getPort());
    }

    @Test
    @DisplayName("POST 透传：请求体原样到达上游")
    void proxiesPost() {
        String proxy = startAppAndProxy(upstreamBase);

        String body = "{\"text\":\"你好\"}";
        var response = WebClient.create(proxy)
                .post()
                .uri("/api/arcade/ws-ticket")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(resp -> resp.bodyToMono(String.class))
                .block(Duration.ofSeconds(15));

        assertThat(response).isEqualTo("echo:/api/arcade/ws-ticket");
        assertThat(lastRequest.get()).contains("POST /api/arcade/ws-ticket").contains("body=" + body);
    }

    @Test
    @DisplayName("/nori-* 由控制器处理，不会被转发到上游")
    void ownEndpointsAreNotForwarded() {
        String proxy = startAppAndProxy(upstreamBase);

        var result = WebClient.create(proxy)
                .get()
                .uri("/nori-lifestat")
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .map(body -> new Object[] {resp.statusCode().value(), body}))
                .block(Duration.ofSeconds(15));

        assertThat(result).isNotNull();
        assertThat(result[0]).as("上游对 /nori-* 会回 500，能返回 200 说明没被转发").isEqualTo(200);
        assertThat((String) result[1]).contains("phase");
    }

    @Test
    @DisplayName("管理端仍然由 @RestController 处理（没被 catch-all 抢走）")
    void adminEndpointStillWorks() {
        String proxy = startAppAndProxy(upstreamBase);

        String body = WebClient.create(proxy)
                .get()
                .uri("/api/admin/config")
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(15));

        assertThat(body).contains("\"ports\"").contains("\"upstreams\"");
    }

    @Test
    @DisplayName("上游不可达时回 502 且带可读原因，不是 500 堆栈")
    void unreachableUpstreamReturns502() {
        // 一个肯定没人监听的端口
        String proxy = startAppAndProxy("http://127.0.0.1:1");

        // 页面类 GET（无扩展名、非 /api/）上游不可达时会走 SPA 兜底回 index.html（见 isSpaFallback），
        // 这里用接口路径验证真正的 502 分支。
        var result = WebClient.create(proxy)
                .get()
                .uri("/api/whatever")
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .map(body -> new Object[] {resp.statusCode().value(), body}))
                .block(Duration.ofSeconds(15));

        assertThat(result).isNotNull();
        assertThat(result[0]).isEqualTo(502);
        assertThat((String) result[1]).contains("upstream unreachable");
    }

    @Test
    @DisplayName("上游不可达时页面 GET 走 SPA 兜底回入口页，不回 502")
    void unreachableUpstreamPageGetFallsBackToSpa() {
        String proxy = startAppAndProxy("http://127.0.0.1:1");

        var result = WebClient.create(proxy)
                .get()
                .uri("/whatever")
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .map(body -> new Object[] {resp.statusCode().value(), body}))
                .block(Duration.ofSeconds(15));

        assertThat(result).isNotNull();
        assertThat(result[0]).isEqualTo(200);
        assertThat(((String) result[1]).toLowerCase()).contains("<html");
    }

    // ── 入口页注入（「接入 AlephPro」页面补丁）─────────────────────────────

    @Test
    @DisplayName("注入：脚本插在 </body> 之前，且只插一次（重复调用不叠加）")
    void injectScriptBeforeBody() {
        String html = "<html><body><div id=root></div></body></html>";
        String out = HttpReverseProxy.injectLoginScript(html);

        assertThat(out).contains(HttpReverseProxy.LOGIN_SCRIPT_SRC);
        assertThat(out.indexOf("<script")).isLessThan(out.indexOf("</body>"));
        assertThat(HttpReverseProxy.injectLoginScript(out)).as("已插过就不再插").isEqualTo(out);
    }

    @Test
    @DisplayName("注入：没有 </body> 就追加到末尾，不至于把页面弄坏")
    void injectWithoutBodyTag() {
        String out = HttpReverseProxy.injectLoginScript("<div>片段</div>");
        assertThat(out).startsWith("<div>片段</div>").contains(HttpReverseProxy.LOGIN_SCRIPT_SRC);
    }

    @Test
    @DisplayName("注入：只对入口页 GET 生效（别把脚本撒到每一条 HTML 上）")
    void injectOnlyOnEntryPage() {
        assertThat(HttpReverseProxy.needsLoginInjection(org.springframework.http.HttpMethod.GET, "/")).isTrue();
        assertThat(HttpReverseProxy.needsLoginInjection(
                org.springframework.http.HttpMethod.GET, "/index.html")).isTrue();
        assertThat(HttpReverseProxy.needsLoginInjection(
                org.springframework.http.HttpMethod.GET, "/assets/x.html")).isFalse();
        assertThat(HttpReverseProxy.needsLoginInjection(
                org.springframework.http.HttpMethod.GET, "/aleph")).isFalse();
        assertThat(HttpReverseProxy.needsLoginInjection(
                org.springframework.http.HttpMethod.POST, "/")).isFalse();
    }

    // ── LLM 出口改同源（脱离 4173 的唯一硬阻塞）────────────────────────────

    @Test
    @DisplayName("改写：完整的 base URL ⇒ 运行时求值的绝对同源地址（不能是相对路径）")
    void rewriteLegacyBase() {
        String js = "var NORI_LLM_BASE = \"http://127.0.0.1:4173/v1\";";
        // ★ 必须是 `location.origin+"/v1"` 而不是字符串 "/v1"：
        //   这个值会被写进 localStorage 当 baseUrl，前端拿它当绝对地址拼
        //   `${baseUrl}/chat/completions`。相对路径会让它拼不出来 ⇒ 静默回落到 exe 兜底。
        assertThat(HttpReverseProxy.rewriteLegacyBase(js))
                .isEqualTo("var NORI_LLM_BASE = location.origin+\"/v1\";");
    }

    @Test
    @DisplayName("改写：多处出现全部替换；没有 4173 时原样返回（幂等）")
    void rewriteIsThoroughAndIdempotent() {
        String js = "a=\"http://127.0.0.1:4173/v1\";b='http://127.0.0.1:4173/x';";
        String once = HttpReverseProxy.rewriteLegacyBase(js);
        assertThat(once).doesNotContain("4173").contains("/v1").contains("/x");
        assertThat(HttpReverseProxy.rewriteLegacyBase(once)).isEqualTo(once);

        String clean = "var x = \"/v1\";";
        assertThat(HttpReverseProxy.rewriteLegacyBase(clean)).isEqualTo(clean);
        assertThat(HttpReverseProxy.rewriteLegacyBase(null)).isNull();
    }

    @Test
    @DisplayName("★ 端到端：注入脚本被转发到上游，且响应里的 4173 已被改写成同源")
    void legacyBaseRewrittenEndToEnd() {
        String proxy = startAppAndProxy(upstreamBase);
        String js = WebClient.create(proxy)
                .get().uri("/nori-prompt-inject.js")
                .exchangeToMono(resp -> resp.bodyToMono(String.class))
                .block(Duration.ofSeconds(15));

        assertThat(js).as("必须真的转发出去了（而不是被我们自己 404）").isNotNull();
        assertThat(js).doesNotContain("4173").contains("/v1");
    }

    @Test
    @DisplayName("只对那个脚本的 GET 生效（别把别的 js 也 buffer 了）")
    void onlyThatScript() {
        var get = org.springframework.http.HttpMethod.GET;
        assertThat(HttpReverseProxy.isLegacyBaseScript(get, "/nori-prompt-inject.js")).isTrue();
        assertThat(HttpReverseProxy.isLegacyBaseScript(get, "/nori-game-voice.js")).isFalse();
        assertThat(HttpReverseProxy.isLegacyBaseScript(
                org.springframework.http.HttpMethod.POST, "/nori-prompt-inject.js")).isFalse();
    }
}
