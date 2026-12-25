package net.siniplise.noriosbackend.gateway;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.contract.NoriPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * HTTP 反向代理：除管理端外的所有请求原样转给游戏本体（默认 4174）。
 *
 * <h2>为什么是 WebFilter 而不是 RouterFunction</h2>
 * 先用 {@code RouterFunction + ServerResponse.body(fromDataBuffers(...))} 写过一版，
 * 结果**请求永远不返回**（15s 超时）：{@code exchangeToMono} 的 Mono 要等响应写完才完成，
 * 而响应体又要等这个 Mono 完成才被消费——互相等。改成 filter 里直接
 * {@code response.writeWith(flux)} 才是流式转发的正路：{@code writeWith} 的 Mono
 * 就是「写完」这件事本身，没有第二层语义。
 *
 * <h2>为什么必须流式</h2>
 * golden 里 465 个路径，绝大多数是静态资源（字体、m3 纹理、音频）。全缓冲会把首屏拖慢，
 * 10MB+ 的资源还会把堆顶爆。
 *
 * <h2>线程模型</h2>
 * 无共享可变状态；上游地址在构造时读一次（配置只读）。每请求一条 reactor 管道，不需要锁。
 */
@Component
public class HttpReverseProxy implements WebFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(HttpReverseProxy.class);

    /** 注入到入口页的登录补丁（由我们自己的 static 资源提供）。 */
    static final String LOGIN_SCRIPT_SRC = "/nori-alephpro-login.js";

    /**
     * 把 LLM 出口从旧 Node 反代改到"同源"的那个脚本。
     *
     * <p>它是**唯一**还把浏览器指到 4173 的地方：脚本里硬编码了
     * {@code var NORI_LLM_BASE = "http://127.0.0.1:4173/v1"}。
     * 页面从 4183 打开时其它请求都跟着 {@code window.location} 走，只有这条不会。
     */
    static final String LEGACY_BASE_SCRIPT = "/nori-prompt-inject.js";

    /** 旧 Node 反代的地址片段（要替换掉的东西）。 */
    static final String LEGACY_BASE = "http://127.0.0.1:4173";

    private final URI upstream;
    private final WebClient client;

    /**
     * 自己托管静态资源（可为 null = 保持全量反代）。
     *
     * <p>用 ObjectProvider 而不是构造注入：这个组件在测试里会被直接 new，
     * 那些测试不该为了"静态托管"多搭一个 bean。
     */
    private final ObjectProvider<LocalStaticHandler> staticHandler;

    /** 本地 arcade 模式：为 true 时开机握手的两个端点由我们应答。 */
    private final boolean arcadeLocal;

    /**
     * 是否把 {@code nori-prompt-inject.js} 里的 4173 改写成同源。
     *
     * <p>做成开关（{@code -Dnori.rewrite.legacyBase=off}）是为了能**一条参数回滚**：
     * 万一改成同源后某条链路不对，不用改代码、不用回滚 jar，重启加个参数就回到旧行为。
     */
    private final boolean rewriteLegacyBase;

    public HttpReverseProxy(ObjectProvider<ConfigLoader.Loaded> configProvider,
                            ObjectProvider<LocalStaticHandler> staticHandler) {
        this(configProvider, staticHandler, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HttpReverseProxy(ObjectProvider<ConfigLoader.Loaded> configProvider,
                            ObjectProvider<LocalStaticHandler> staticHandler,
                            ObjectProvider<net.siniplise.noriosbackend.arcade.ArcadeMode> arcadeMode) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        this.upstream = URI.create(loaded.config().upstreams().gameExe());
        // 自己建而不是注入 Builder：Boot 4 把 webclient 自动配置拆成独立 starter，
        // 当前依赖组合下没有 WebClient.Builder bean（实测启动即 UnsatisfiedDependency）。
        this.client = WebClient.builder().build();
        this.rewriteLegacyBase =
                !"off".equalsIgnoreCase(System.getProperty("nori.rewrite.legacyBase", "on"));
        this.staticHandler = staticHandler;
        var mode = arcadeMode == null ? null : arcadeMode.getIfAvailable();
        this.arcadeLocal = mode != null && mode.isLocal();
        log.info("gateway: HTTP 反代目标 {}（LLM 出口改同源：{}，arcade 本地：{}）",
                upstream, rewriteLegacyBase ? "开" : "关", arcadeLocal ? "是" : "否");
    }

    @Override
    public int getOrder() {
        // 排在最后：让管理端等注解控制器优先拿到机会（这里也主动放行它们的路径）
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getURI().getRawPath();

        // WS 升级必须放行给 WebSocketHandlerAdapter：当成普通 GET 转给上游的话，
        // 浏览器只会看到 "Unexpected response code: 200"，通道永远建不起来。
        if (isWebSocketUpgrade(exchange.getRequest())) {
            return chain.filter(exchange);
        }
        // 管理端与 Boot 错误页放行给下游 handler。
        // `/admin` 是管理网页本体（2026-10-31 加）：不放行的话它会被转发给上游 exe 而 404。
        if (path.startsWith("/api/admin") || path.equals("/admin")
                || path.startsWith("/admin/") || path.equals("/error")) {
            return chain.filter(exchange);
        }
        // 浏览器会自己请求站点图标：本地没有图标文件，也不该把它转给上游 4174
        // （那会在日志里留下一条无意义的转发失败）。直接回 204。
        if ("/favicon.ico".equals(path)) {
            exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
            return exchange.getResponse().setComplete();
        }
        // 自有端点交给注解控制器；没实现的会自然 404（比 501 更贴近"路径不存在"的真相）
        if (isOwnEndpoint(path)) {
            return chain.filter(exchange);
        }
        // ★ 本地 arcade 模式下，开机握手的两个端点由我们自己应答（2026-11-15）。
        //   不接管的话它们会被转发给上游，而 4174 一旦不在 ⇒ 502 ⇒
        //   页面永远停在 logo 转圈，且控制台只有 reconnect_scheduled，极难归因。
        if (arcadeLocal && isLocalArcadePath(path)) {
            return chain.filter(exchange);
        }
        // ★ 静态资源优先自己给（2026-11-15）：这是"脱离发行包"的第一刀。
        //   未命中（文件不存在/越界/没配 staticRoot）一律回退反代 ——
        //   所以漏一个文件的最坏后果只是"那一个请求走老路"，不会把页面弄坏。
        LocalStaticHandler local = staticHandler == null ? null : staticHandler.getIfAvailable();
        if (local != null && local.handles(exchange.getRequest())) {
            return local.serve(exchange)
                    .flatMap(served -> served ? Mono.empty() : forward(exchange));
        }
        return forward(exchange);
    }

    /** 本地 arcade 模式下由 {@code LocalArcadeController} 应答的路径。 */
    static boolean isLocalArcadePath(String path) {
        return "/api/arcade/ws-ticket".equals(path) || "/api/entry-status".equals(path)
                || "/api/query".equals(path);
    }

    private Mono<Void> forward(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        URI uri = request.getURI();
        String target = upstream + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());

        var spec = client.method(request.getMethod())
                .uri(URI.create(target))
                .headers(headers -> headers.addAll(
                        HopByHopHeaders.forUpstream(request.getHeaders(), upstream.getAuthority())));

        // GET/HEAD 不带请求体：塞一个空 body 会让上游收到 chunked 编码的"空体"，
        // 少数实现会因此挂住等数据（我们自己的假上游就踩过）。
        var pending = hasBody(request.getMethod())
                ? spec.body(BodyInserters.fromDataBuffers(request.getBody()))
                : spec;

        return pending.exchangeToMono(response -> {
                    ServerHttpResponse out = exchange.getResponse();
                    out.setStatusCode(response.statusCode());
                    out.getHeaders().addAll(HopByHopHeaders.forClient(response.headers().asHttpHeaders()));
                    if (needsLoginInjection(request) && isHtml(response)) {
                        return writeWithLoginInjection(out, response);
                    }
                    if (rewriteLegacyBase && isLegacyBaseScript(request)) {
                        return writeWithLegacyBaseRewrite(out, response);
                    }
                    return out.writeWith(response.bodyToFlux(DataBuffer.class));
                })
                .onErrorResume(error -> {
                    log.error("gateway: 转发 {} 失败: {}", target, error.toString());
                    // 上游不在时，页面类 GET 退回前端入口（官方 exe 对未知路径也这么回）：
                    // 浏览器页面里的 `/door` 之类导航打到我们这里，不能 502，要让 SPA 接管。
                    LocalStaticHandler local = staticHandler == null ? null : staticHandler.getIfAvailable();
                    if (local != null && isSpaFallback(request)) {
                        return local.serveSpaFallback(exchange)
                                .flatMap(served -> served
                                        ? Mono.empty()
                                        : fail(exchange, HttpStatus.BAD_GATEWAY,
                                                "{\"error\":\"upstream unreachable\",\"upstream\":\"" + upstream + "\"}"));
                    }
                    return fail(exchange, HttpStatus.BAD_GATEWAY,
                            "{\"error\":\"upstream unreachable\",\"upstream\":\"" + upstream + "\"}");
                });
    }

    /**
     * 页面类请求（浏览器导航/SPA 路由）判断：上游失败时走 SPA 兜底，不回 502。
     *
     * <p>排除 `/api/`、`/webAssets/`、`/nori-`、`/_mods/`：这些是接口或资源，不能拿 index.html 顶。
     * 带扩展名且 `Accept` 不是 HTML 的也排除（下载/媒体继续走反代失败）。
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
     * 上游这份响应是不是 HTML。
     *
     * <p>必须判：只在"真的是网页"时才 buffer + 注入。上游返回 JSON / 纯文本时原样流出去，
     * 否则我们会给任何 `/` 的响应尾巴上挂一个 script 标签（假上游测试就是这么抓出来的）。
     */
    private static boolean isHtml(org.springframework.web.reactive.function.client.ClientResponse response) {
        MediaType type = response.headers().contentType().orElse(null);
        if (type == null) {
            return false;
        }
        String sub = type.getSubtype();
        return "html".equalsIgnoreCase(sub) || "xhtml".equalsIgnoreCase(sub);
    }

    /** 是不是那个把 LLM 出口写死到 4173 的脚本。 */
    static boolean isLegacyBaseScript(ServerHttpRequest request) {
        return isLegacyBaseScript(request.getMethod(), request.getURI().getRawPath());
    }

    /** 只吃 (方法, 路径)，方便单测。 */
    static boolean isLegacyBaseScript(HttpMethod method, String path) {
        return method == HttpMethod.GET && LEGACY_BASE_SCRIPT.equals(path);
    }

    /**
     * 把脚本里的 {@code http://127.0.0.1:4173} 换成空串 ⇒ 变成同源相对路径 {@code /v1}。
     *
     * <h2>为什么是"删掉前缀"而不是换成 4183</h2>
     * 换成 {@code http://127.0.0.1:4183} 也能跑，但那是**写死端口**：
     * 换端口、换机器、从局域网 IP 打开就全废。删前缀得到的是相对 URL，
     * 浏览器按当前页面的源去解析 —— 页面从哪来，请求就回哪去。
     *
     * <h2>为什么这不是"改前端"</h2>
     * 磁盘上的 {@code nori-prompt-inject.js} 一个字都没动（那是只读工作区）。
     * 这是**响应期**的一次字符串替换，跟入口页注入同一类手法；
     * 出问题加 {@code -Dnori.rewrite.legacyBase=off} 重启就回到原样。
     */
    static String rewriteLegacyBase(String js) {
        if (js == null || js.isEmpty()) {
            return js;
        }
        // ★ 先处理「完整的 base URL」，再处理零散出现。
        //   为什么不能一律删前缀：这个值会被写进 localStorage 当 `baseUrl`，
        //   而前端拿它当**绝对地址**用（拼 `${baseUrl}/chat/completions`）。
        //   写成相对路径 "/v1" 时，前端校验/拼接会失败 ⇒ 静默回落到 exe 内置兜底，
        //   表现就是"发消息她不走 LLM"。
        //   换成 location.origin+"..." 得到的是**运行时求值的绝对地址**，
        //   换端口、换机器、局域网打开都自动跟着走。
        String out = js
                .replace("\"" + LEGACY_BASE + "/v1\"", "location.origin+\"/v1\"")
                .replace("'" + LEGACY_BASE + "/v1'", "location.origin+'/v1'");
        // 其余零散出现（注释、别的子路径）删前缀 ⇒ 变同源相对路径
        return out.replace(LEGACY_BASE, "");
    }

    /** buffer 这个脚本 → 改写 → 写回。脚本 27KB，一次性读进来没问题。 */
    private Mono<Void> writeWithLegacyBaseRewrite(ServerHttpResponse out,
                                                  org.springframework.web.reactive.function.client.ClientResponse response) {
        return org.springframework.core.io.buffer.DataBufferUtils
                .join(response.bodyToFlux(DataBuffer.class))
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .flatMap(bytes -> {
                    String js = new String(bytes, StandardCharsets.UTF_8);
                    String patched;
                    try {
                        patched = rewriteLegacyBase(js);
                        boolean changed = !patched.equals(js);
                        log.info("gateway: LLM 出口改同源 {}（{}）",
                                LEGACY_BASE_SCRIPT, changed ? "已改写为 location.origin+/v1" : "没找到 4173");
                    } catch (RuntimeException e) {
                        log.warn("gateway: 改写 4173 失败，原样输出: {}", e.toString());
                        patched = js;
                    }
                    byte[] body = patched.getBytes(StandardCharsets.UTF_8);
                    out.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
                    out.getHeaders().setContentType(MediaType.parseMediaType("text/javascript"));
                    return out.writeWith(Mono.just(out.bufferFactory().wrap(body)));
                });
    }

    /**
     * buffer 整页 → 在 </body> 前插一行 script → 写回。
     *
     * <p><b>为什么这里破例"重写响应体"</b>：项目铁律是"转发永远是原始字节，不重新序列化"，
     * 那条铁律防的是**无意的**改写（改出乱码、改丢内容）。这里是**有意的**一处注入，
     * 且只针对入口页的一份小 HTML（3KB）；任何解析失败都退化成原样输出，不会把页面弄坏。
     *
     * <p>为什么不能改前端源码：`NoriOSNew` 是只读工作区，而且那是压缩后的产物。
     */
    private Mono<Void> writeWithLoginInjection(ServerHttpResponse out,
                                               org.springframework.web.reactive.function.client.ClientResponse response) {
        return org.springframework.core.io.buffer.DataBufferUtils
                .join(response.bodyToFlux(DataBuffer.class))
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .flatMap(bytes -> {
                    String html = new String(bytes, StandardCharsets.UTF_8);
                    String patched;
                    try {
                        patched = injectLoginScript(html);
                    } catch (RuntimeException e) {
                        log.warn("gateway: 注入登录脚本失败，原样输出: {}", e.toString());
                        patched = html;
                    }
                    byte[] body = patched.getBytes(StandardCharsets.UTF_8);
                    // 上游给的 content-length 已经不对了，必须去掉让容器自己算
                    // 上游给的 content-length 已经不对了，必须去掉让容器自己算；
                    // 类型直接覆盖成 html（这份响应本来就是入口页）
                    out.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
                    out.getHeaders().setContentType(MediaType.TEXT_HTML);
                    return out.writeWith(Mono.just(out.bufferFactory().wrap(body)));
                });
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

    /** 直接写一个 JSON 响应（响应头若已提交就只能放弃——此时再写会触发二次响应）。 */
    private Mono<Void> fail(ServerWebExchange exchange, HttpStatus status, String json) {
        ServerHttpResponse out = exchange.getResponse();
        if (out.isCommitted()) {
            return Mono.empty();
        }
        out.setStatusCode(status);
        out.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = out.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return out.writeWith(Flux.just(buffer));
    }

    /** `Upgrade: websocket`（大小写不敏感）。 */
    static boolean isWebSocketUpgrade(ServerHttpRequest request) {
        String upgrade = request.getHeaders().getFirst("Upgrade");
        return upgrade != null && "websocket".equalsIgnoreCase(upgrade.trim());
    }

    private static boolean hasBody(HttpMethod method) {
        return method == HttpMethod.POST || method == HttpMethod.PUT
                || method == HttpMethod.PATCH || method == HttpMethod.DELETE;
    }

    /**
     * 哪些路径由我们自己应答、不转给上游。
     *
     * <h2>★ 这里**只能精确匹配**，不能用 {@code startsWith("/nori-")}</h2>
     * 曾经就是按前缀判的，结果把 `iso/public/` 下那 6 个注入脚本
     * （`/nori-prompt-inject.js`、`/nori-game-voice.js`、`/nori-ai-settings.js`、
     * `/nori-chat-fix.js`、`/nori-fresh-start.js`、`/nori-runtime-shims.js`）
     * 一起划给了自己 —— 我们又没有这些文件 ⇒ **它们全是 404**。
     * 而页面正是靠这些脚本做提示词注入、游戏内语音、清档逻辑的。
     *
     * <p>所以改成：只认 {@link NoriPaths#HTTP_ENDPOINTS} 里那几个**确切路径**，
     * 其余 `/nori-*.js` 一律交给上游（exe 的静态目录）。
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
                // 本地人格服务（2026-11-22 加）：Java 进程自己承当原 25503 的那批端点。
                // 仍然逐个精确列，不按前缀划 —— 理由见上面的注释（`/nori-*.js` 踩过）。
                || PERSONA_PATHS.contains(path);
    }

    /**
     * 原 25503 人格服务的 HTTP 路径（{@code n_llm.js} 的 17 个端点里落到主端口的这些）。
     *
     * <p>{@code /v1/chat/completions} 与 {@code /v1/models} 不在这里：它们被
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
