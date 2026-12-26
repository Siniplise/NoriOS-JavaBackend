package net.siniplise.noriosbackend.gateway;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import net.siniplise.noriosbackend.contract.NoriPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 网关入口过滤器：本地静态资源、SPA 兜底与自有端点放行。
 *
 * <h2>历史（已退役的反代职责）</h2>
 * 这个类原来还把除自有端点外的请求反向代理给游戏本体（走 WebClient）。
 * 老 Node 回退链路退役后，上游转发、目标地址日志、按模式开关分流的分支都已删除。
 * 类名保留是为了不动范围外（控制器注释等）对它的引用。
 *
 * <h2>现在的职责（按顺序）</h2>
 * <ol>
 *   <li>WS 升级放行给 WebSocketHandlerAdapter（本地 LocalArcadeWebSocket）。</li>
 *   <li>管理端 {@code /api/admin}、{@code /admin}、{@code /error} 放行。</li>
 *   <li>{@code /favicon.ico} 直接 204。</li>
 *   <li>自有端点（含本地 arcade 端点）交给注解控制器。</li>
 *   <li>本地静态资源直发（{@link LocalStaticHandler}）。</li>
 *   <li>页面类 GET/HEAD 走 SPA 兜底（回 {@code index.html}）。</li>
 *   <li>其余一律 404 JSON —— 没有任何"转给上游"的退路了。</li>
 * </ol>
 *
 * <h2>线程模型</h2>
 * 无共享可变状态；每请求一条 reactor 管道，不需要锁。
 */
@Component
public class HttpReverseProxy implements WebFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(HttpReverseProxy.class);

    /** 注入到入口页的登录补丁（由我们自己的 static 资源提供）。 */
    static final String LOGIN_SCRIPT_SRC = "/nori-alephpro-login.js";

    /** 本地 arcade 端点：原 4174 的握手/查询接口，现由 {@code LocalArcadeController} 应答。 */
    static final List<String> LOCAL_ARCADE_PATHS = List.of(
            "/api/arcade/ws-ticket", "/api/entry-status", "/api/query");

    /**
     * 自己托管静态资源。
     *
     * <p>用 ObjectProvider 而不是构造注入：这个组件在测试里可能被直接 new，
     * 那些测试不该为了"静态托管"多搭一个 bean。
     */
    private final ObjectProvider<LocalStaticHandler> staticHandler;

    public HttpReverseProxy(ObjectProvider<LocalStaticHandler> staticHandler) {
        this.staticHandler = staticHandler;
        log.debug("gateway: 入口过滤器就绪（本地静态 + SPA 兜底，无上游反代）");
    }

    @Override
    public int getOrder() {
        // 排在最后：让管理端等注解控制器优先拿到机会（这里也主动放行它们的路径）
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getURI().getRawPath();

        // WS 升级必须放行给 WebSocketHandlerAdapter：本地 WS 处理器才能接管握手。
        if (isWebSocketUpgrade(exchange.getRequest())) {
            return chain.filter(exchange);
        }
        // 管理端与 Boot 错误页放行给下游 handler。
        // `/admin` 是管理网页本体（2026-10-31 加）：不放行的话它会被静态兜底挡掉而 404。
        if (path.startsWith("/api/admin") || path.equals("/admin")
                || path.startsWith("/admin/") || path.equals("/error")) {
            return chain.filter(exchange);
        }
        // 浏览器会自己请求站点图标：本地没有图标文件，直接回 204（不刷无意义的 404 日志）。
        if ("/favicon.ico".equals(path)) {
            exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
            return exchange.getResponse().setComplete();
        }
        // 自有端点交给注解控制器；没实现的会自然 404（比 501 更贴近"路径不存在"的真相）
        if (isOwnEndpoint(path)) {
            return chain.filter(exchange);
        }
        // 静态资源本地直发；未命中（文件不存在/越界/没配 staticRoot）走 SPA 兜底或 404。
        LocalStaticHandler local = staticHandler == null ? null : staticHandler.getIfAvailable();
        if (local != null && local.handles(exchange.getRequest())) {
            return local.serve(exchange)
                    .flatMap(served -> served ? Mono.empty() : spaOrNotFound(exchange, local));
        }
        return spaOrNotFound(exchange, local);
    }

    /** 页面类请求走 SPA 兜底（回 {@code index.html}）；不匹配或没配 staticRoot 就 404 JSON。 */
    private Mono<Void> spaOrNotFound(ServerWebExchange exchange, LocalStaticHandler local) {
        ServerHttpRequest request = exchange.getRequest();
        if (local != null && isSpaFallback(request)) {
            return local.serveSpaFallback(exchange)
                    .flatMap(served -> served ? Mono.empty() : notFound(exchange));
        }
        return notFound(exchange);
    }

    /**
     * 页面类请求（浏览器导航/SPA 路由）判断：本地没有对应文件时走 SPA 兜底，回入口页。
     *
     * <p>排除 `/api/`、`/webAssets/`、`/nori-`、`/_mods/`：这些是接口或资源，不能拿 index.html 顶。
     * 带扩展名且 `Accept` 不是 HTML 的也排除（下载/媒体等缺失资源按 404 处理）。
     */
    static boolean isSpaFallback(ServerHttpRequest request) {
        HttpMethod method = request.getMethod();
        if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
            return false;
        }
        String path = request.getURI().getRawPath();
        if (path == null || path.isEmpty()) {
            return false;
        }
        if (path.startsWith("/api/") || path.startsWith("/webAssets/")
                || path.startsWith("/nori-") || path.startsWith("/_mods/")) {
            return false;
        }
        int dot = path.lastIndexOf('.');
        boolean hasExtension = dot > path.lastIndexOf('/');
        String accept = request.getHeaders().getFirst("Accept");
        return !hasExtension || (accept != null && accept.contains("text/html"));
    }

    /**
     * 要不要往这份 HTML 里插登录补丁脚本。
     *
     * <p>只对**入口页**生效（`/` 与 `/index.html`）：那个页面里包含 AlephPro 的接入闸门。
     * 别的 HTML 一律原样透传——在每一份 HTML 里都插一遍会在子页面留下重复脚本。
     */
    static boolean needsLoginInjection(ServerHttpRequest request) {
        return needsLoginInjection(request.getMethod(), request.getURI().getRawPath());
    }

    /** 同上，但只吃 (方法, 路径)：这样单测不用造 mock 请求（本项目不引 spring-test）。 */
    static boolean needsLoginInjection(HttpMethod method, String path) {
        return method == HttpMethod.GET && ("/".equals(path) || "/index.html".equals(path));
    }

    /**
     * 这份响应的内容类型是不是 HTML。
     *
     * <p>保留给"只在真的是网页时才做 HTML 处理"的判断；上游响应已不存在，
     * 所以入参从 {@code ClientResponse} 改成解析后的 {@link MediaType}。
     */
    static boolean isHtml(MediaType type) {
        if (type == null) {
            return false;
        }
        String sub = type.getSubtype();
        return "html".equalsIgnoreCase(sub) || "xhtml".equalsIgnoreCase(sub);
    }

    /** 在最后一个 {@code </body>} 前插入脚本标签；没有 body 就追加到末尾。 */
    static String injectLoginScript(String html) {
        if (html == null || html.isEmpty()) {
            return html;
        }
        if (html.contains(LOGIN_SCRIPT_SRC)) {
            return html;   // 已经插过（上游被重启后我们自己回放时可能出现）
        }
        String tag = "<script src=\"" + LOGIN_SCRIPT_SRC + "\"></script>";
        int at = html.lastIndexOf("</body>");
        return at < 0 ? html + tag : html.substring(0, at) + tag + html.substring(at);
    }

    /** 直接写一个 404 JSON 响应（响应头若已提交就只能放弃——此时再写会触发二次响应）。 */
    private Mono<Void> notFound(ServerWebExchange exchange) {
        ServerHttpResponse out = exchange.getResponse();
        if (out.isCommitted()) {
            return Mono.empty();
        }
        out.setStatusCode(HttpStatus.NOT_FOUND);
        out.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = out.bufferFactory()
                .wrap("{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8));
        return out.writeWith(Flux.just(buffer));
    }

    /** `Upgrade: websocket`（大小写不敏感）。 */
    static boolean isWebSocketUpgrade(ServerHttpRequest request) {
        String upgrade = request.getHeaders().getFirst("Upgrade");
        return upgrade != null && "websocket".equalsIgnoreCase(upgrade.trim());
    }

    /**
     * 哪些路径由我们自己应答、不经过静态/SPA 兜底。
     *
     * <h2>★ 这里**只能精确匹配**，不能用 {@code startsWith("/nori-")}</h2>
     * 曾经就是按前缀判的，结果把一批 `/nori-*.js` 注入脚本一起划给了自己；
     * 而静态目录里未必有这些文件 ⇒ 本该由静态托管发出的脚本全成了 404。
     *
     * <p>所以改成：只认 {@link NoriPaths#HTTP_ENDPOINTS} 里那几个**确切路径**，
     * 其余 `/nori-*.js` 走本地静态托管（frontend/ 下有同名文件就发）。
     */
    static boolean isOwnEndpoint(String path) {
        return NoriPaths.HTTP_ENDPOINTS.contains(path)
                // 我们自己提供的那份登录补丁（在 static/ 里，属于例外：它也叫 nori-*.js）
                || LOGIN_SCRIPT_SRC.equals(path)
                || path.startsWith("/v1/")
                // 账号相关的自有端点（2026-11-01 加）：
                // `/api/auth/**` 是 better-auth 形状的登录接口 —— 上游 exe 没有发信服务，
                // 这几个必须由我们应答，否则「接入 AlephPro」永远卡在"验证码发送失败"。
                || path.startsWith("/api/auth")
                || path.startsWith("/api/saves")
                // 本地 arcade 端点（原 arcade 本地模式分支，现在无条件由本地控制器应答）
                || LOCAL_ARCADE_PATHS.contains(path)
                // 本地人格服务（2026-11-22 加）：Java 进程自己承当原 25503 的那批端点。
                // 仍然逐个精确列，不按前缀划 —— 理由见上面的注释（`/nori-*.js` 踩过）。
                || PERSONA_PATHS.contains(path)
                // 游戏内终端配置（2026-12-27 加）：GET /api/terminal/config 是公开只读的 user/hostname。
                // 不在这里放行的话，请求会掉进下面的静态/SPA 分支并被 404 JSON 顶掉。
                || path.equals("/api/terminal/config")
                // 渲染探针的落盘端点（2026-12-27 加）：诊断脚本把 diag 报告 POST 到这里，落到 build/tmp/renderprobe。
                || path.equals("/api/renderprobe")
                || path.equals("/api/renderprobe/latest");
    }

    /**
     * 原 25503 人格服务的 HTTP 路径（`n_llm.js` 的 17 个端点里落到主端口的这些）。
     *
     * <p>它们现在都有本地 @RestController 实现（PersonaStateController / PersonaGameController 等），
     * 所以必须继续放行。`/v1/chat/completions` 与 `/v1/models` 不在这里：它们被
     * {@code path.startsWith("/v1/")} 统一放行，也在 {@link NoriPaths#HTTP_ENDPOINTS} 里。
     */
    static final Set<String> PERSONA_PATHS = Set.of(
            "/health",
            "/state",
            "/memories",
            "/log",
            "/hub-echo",
            "/segment",
            "/reload",
            "/flush",
            "/reset",
            "/seed",
            "/act",
            "/nori-scriptline",
            "/game-note",
            "/game-turn",
            "/nori-chip");
}
