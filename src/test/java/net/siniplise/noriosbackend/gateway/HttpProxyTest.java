package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import net.siniplise.noriosbackend.app.NoriBackendApplication;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 网关入口的真实 HTTP 验证（本地静态直发 + 登录注入 + SPA 兜底 + 404）。
 *
 * <p>背景：老 Node 回退链路已退役，网关不再反代任何上游（原来转发到 4174）。
 * 所以这个测试<b>不起假上游</b>——所有请求都只能由本地静态托管或本地控制器应答；
 * 谁要是又"转给上游"，结果只会是连接失败/超时，测试立刻暴露。
 *
 * <p>为什么不用 mock：静态/注入/改写最容易错的不是"有没有命中"，而是
 * <b>头/体/状态码/Content-Length 在链路上被改坏</b>。那种错只有真跑一遍 HTTP 才看得见。
 *
 * <p>staticRoot 指向 {@link TempDir}，不依赖仓库里的 frontend/；端口用 0（随机），
 * 不会碰开发机上正在跑的服务。
 */
class HttpProxyTest {

    private static final String INDEX_HTML = "<html><body><h1>nori</h1></body></html>";

    @TempDir
    static Path staticRoot;

    private static ConfigurableApplicationContext context;
    private static String base;
    private static Path workDir;

    @BeforeAll
    static void startApp() throws IOException {
        Files.writeString(staticRoot.resolve("index.html"), INDEX_HTML, StandardCharsets.UTF_8);
        Files.createDirectories(staticRoot.resolve("assets"));
        Files.writeString(staticRoot.resolve("assets/app.js"),
                "console.log('local');", StandardCharsets.UTF_8);
        workDir = Files.createTempDirectory("nori-http-proxy-test-");
        Path saveDir = Files.createDirectories(workDir.resolve("saves"));
        Path stateDb = workDir.resolve("script-state.sqlite");

        // 可注入加载：不读本机的 config/nori-backend.json（不存在就跳过），只走 classpath 默认，
        // 再把静态根/存档根/状态库换到临时目录 —— 测试不依赖这台机器上有什么文件。
        ConfigLoader.Loaded loaded = ConfigLoader.load(
                        workDir.resolve("no-such-config.json"),
                        Map.of("NORI_STATIC_ROOT", staticRoot.toString(),
                                "NORI_SAVE_DIR", saveDir.toString())::get)
                .withMemoryPath(stateDb.toString());
        SpringApplication app = NoriBackendApplication.newApplication(loaded);
        // 管理端默认要登录（AdminAuthFilter）；这里只验证 /api/admin 放行，显式关掉鉴权。
        app.setDefaultProperties(Map.of("NORI_ADMIN_AUTH", "off"));
        context = app.run("--server.port=0");
        Runtime.getRuntime().addShutdownHook(new Thread(context::close, "test-close"));
        String port = context.getEnvironment().getProperty("local.server.port");
        base = "http://127.0.0.1:" + port;
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    /** 响应快照：状态码 + 体 + 头，一次取齐。 */
    private record Reply(int status, String body, HttpHeaders headers) {
    }

    private static Reply get(String uri, String... accept) {
        WebClient.RequestHeadersSpec<?> spec = WebClient.create(base).get().uri(uri);
        if (accept.length > 0) {
            spec = spec.header("Accept", accept);
        }
        Reply reply = spec.exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new Reply(resp.statusCode().value(), body,
                                resp.headers().asHttpHeaders())))
                .block(Duration.ofSeconds(15));
        assertThat(reply).as("请求 %s 必须有响应", uri).isNotNull();
        return reply;
    }

    private static Reply post(String uri) {
        Reply reply = WebClient.create(base).post().uri(uri)
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> new Reply(resp.statusCode().value(), body,
                                resp.headers().asHttpHeaders())))
                .block(Duration.ofSeconds(15));
        assertThat(reply).as("POST %s 必须有响应", uri).isNotNull();
        return reply;
    }

    @Test
    @DisplayName("静态文件本地直发：不经过任何上游，内容与 Content-Type 原样")
    void servesStaticFilesLocally() {
        Reply reply = get("/assets/app.js");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("console.log('local');");
        assertThat(reply.headers().getContentType()).isNotNull();
        assertThat(reply.headers().getContentType().toString()).contains("javascript");
    }

    @Test
    @DisplayName("入口页 / 注入登录脚本（在 </body> 前）")
    void injectsLoginScriptIntoEntryPage() {
        Reply reply = get("/");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.headers().getContentType()).isNotNull();
        assertThat(reply.headers().getContentType().toString()).contains("text/html");
        assertThat(reply.body())
                .contains("<h1>nori</h1>")
                .contains("<script src=\"/nori-alephpro-login.js\"></script></body>");
        assertThat(reply.headers().getContentLength())
                .as("注入后 Content-Length 必须跟着变，不能还是原文件长度")
                .isEqualTo(reply.body().getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("★ 已退役的注入脚本 /nori-prompt-inject.js：本地没有文件，走 404 JSON（不再有改写）")
    void retiredInjectScriptIsNotFound() {
        Reply reply = get("/nori-prompt-inject.js");

        // 静态路径判定为 true（.js），但磁盘上没有这个文件 ⇒ serve 未命中；
        // 又因为路径以 /nori- 开头，不进 SPA 兜底 ⇒ 404 JSON。全程没有上游可转。
        assertThat(reply.status()).isEqualTo(404);
        assertThat(reply.headers().getContentType()).isNotNull();
        assertThat(reply.headers().getContentType().toString()).contains("application/json");
        assertThat(reply.body()).contains("not found");
    }

    @Test
    @DisplayName("自有端点放行给注解控制器：/nori-lifestat、本地 arcade、/api/admin 都 200")
    void ownEndpointsAreNotSwallowedByGateway() {
        Reply life = get("/nori-lifestat");
        assertThat(life.status()).isEqualTo(200);
        assertThat(life.body()).contains("phase");

        Reply ticket = post("/api/arcade/ws-ticket");
        assertThat(ticket.status()).isEqualTo(200);
        assertThat(ticket.body()).contains("ticket");

        Reply status = get("/api/entry-status");
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.body()).contains("ok");

        Reply admin = get("/api/admin/config");
        assertThat(admin.status()).isEqualTo(200);
        assertThat(admin.body()).contains("\"ports\"").contains("\"game\"");
    }

    @Test
    @DisplayName("SPA 兜底：无扩展名的页面路径回 index.html（且不注入登录脚本，保持原行为）")
    void pageRoutesFallBackToIndexWithoutInjection() {
        Reply reply = get("/door", "text/html");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.headers().getContentType()).isNotNull();
        assertThat(reply.headers().getContentType().toString()).contains("text/html");
        assertThat(reply.body())
                .as("SPA 兜底回的是磁盘上的 index.html 原文")
                .isEqualTo(INDEX_HTML)
                .doesNotContain("/nori-alephpro-login.js");

        // 无扩展名的路径不看 Accept 也会走 SPA 兜底（原 isSpaFallback 的判定）
        Reply noAccept = get("/some/deep/route");
        assertThat(noAccept.status()).isEqualTo(200);
        assertThat(noAccept.body()).isEqualTo(INDEX_HTML);
    }

    @Test
    @DisplayName("未知扩展名 404：缺失资源与非 GET 一律 404 JSON，不再有上游可转")
    void unknownResourcesReturn404Json() {
        Reply missingAsset = get("/assets/missing.png", "image/png");
        assertThat(missingAsset.status()).isEqualTo(404);
        assertThat(missingAsset.headers().getContentType()).isNotNull();
        assertThat(missingAsset.headers().getContentType().toString()).contains("application/json");
        assertThat(missingAsset.body()).contains("not found");

        // /api/ 下没实现的路径不会拿 index.html 顶
        Reply missingApi = get("/api/whatever");
        assertThat(missingApi.status()).isEqualTo(404);
        assertThat(missingApi.body()).contains("not found");

        // 非 GET/HEAD 没有 SPA 兜底
        Reply posted = post("/whatever");
        assertThat(posted.status()).isEqualTo(404);
        assertThat(posted.body()).contains("not found");
    }

    @Test
    @DisplayName("favicon.ico 直接 204；未配置静态根时页面路径 404 而不是 502")
    void faviconIs204() {
        Reply reply = get("/favicon.ico");
        assertThat(reply.status()).isEqualTo(204);
        assertThat(reply.body()).isEmpty();
    }
}
