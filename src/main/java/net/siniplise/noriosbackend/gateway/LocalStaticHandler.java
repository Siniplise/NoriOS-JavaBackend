package net.siniplise.noriosbackend.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.siniplise.noriosbackend.mod.ModRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 自己托管前端静态资源（老 Node 的 exe 时代已结束，这里现在是唯一出口）。
 *
 * <h2>为什么要有这个类</h2>
 * 静态文件（`NormalApp-*.js`、字体、贴图、音频）原先都从游戏本体的 exe 反代取。
 * 那意味着"只要 exe 不在，页面就开不了"；而 exe 是 Windows 二进制（靠 wine 跑），
 * 这是跨平台唯一的硬障碍。把静态资源接过来之后，exe 才能在整条链路上彻底退场。
 *
 * <h2>未命中怎么办</h2>
 * {@link #serve} 返回 `false` 表示"这个我没法给"；调用方（{@link HttpReverseProxy}）
 * 对页面类 GET/HEAD 走 SPA 兜底（回 index.html），其余一律 404。
 *
 * <h2>为什么按扩展名判断"是不是静态"</h2>
 * 可枚举、不会误伤：`/api/arcade/web/v1`、`/nori-line`、`/api/admin/*` 都没有扩展名，
 * 天然不会被接管。反过来若按"前缀白名单"（assets/、fonts/…），
 * 新增一类资源就要改代码 —— 而扩展名是随资源自带的。
 *
 * <h2>必须支持 Range</h2>
 * 31.5MB 的贴图和音频是浏览器用 Range 请求分段取的；不支持的话
 * 大文件会整份重下、音频不能 seek，加载进度条会卡住（用户已经见过一次"一直 7.5MB"）。
 */
@Component
public class LocalStaticHandler {

    private static final Logger log = LoggerFactory.getLogger(LocalStaticHandler.class);

    /**
     * 接管哪些扩展名。**刻意保守**：只收前端确实会用的类型。
     *
     * <p>不收 `.pyd`：那是发行包里 Python 的原生扩展，属于 exe 自己，不该由我们发出去。
     */
    private static final List<String> EXTENSIONS = List.of(
            "js", "mjs", "css", "json", "map", "html", "htm",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif",
            "woff", "woff2", "ttf", "otf", "eot",
            "m4a", "mp3", "wav", "ogg", "opus", "flac", "webm", "mp4",
            "glb", "gltf", "bin", "moc3", "model3", "physics3", "pose3", "cdi3",
            "txt", "xml", "wasm", "csv", "atlas", "skel", "mtn",
            // 剧情里的论文/文件（/webAssets/docs/*.pdf）由游戏内文件预览直链打开
            "pdf");

    private final Path root;

    /** mod 自带的前端资源（`/_mods/{id}/…`）。可为 null。 */
    private final ModRegistry mods;

    /** mod 资源前缀。刻意固定在这里：不许 mod 占用 `/assets/`，否则会互相覆盖文件。 */
    static final String MODS_PREFIX = "/_mods/";

    /**
     * 维护版前端模块的静态路由覆盖：请求路径 → classpath 资源。
     * 前端包（frontend/）是第三方产物不手改（R2），游戏内终端的改造版放
     * {@code src/main/resources/static/terminal/TerminalWindow.js}，用同 URL 覆盖旧模块，
     * 这样模块之间的相对 import 与前端包里的动态引用都不用动。
     */
    static final Map<String, String> OVERRIDES = Map.of(
            "/assets/TerminalWindow-Hb4yqnNK.js", "static/terminal/TerminalWindow.js",
            // 「核验」彩蛋视频（EasterEggPages.VIDEO_SRC）：B 站视频在沙盒页里播不了，
            // 直接从 classpath 托管本地 mp4（Range/ETag 由 serve 统一处理）。
            "/egg/never-gonna-give-you-up.mp4", "static/egg/never-gonna-give-you-up.mp4",
            // Q94：新版前端包漏带 pictionary/ 画稿目录（frontend/ 不手改，R2），
            // NoriAutoDrawer 要按词取笔迹模板；缺它时画布空白 → 用维护版资源覆盖同 URL。
            "/pictionary/drawings.json", "static/pictionary/drawings.json");

    /** 渲染对照脚本在 classpath 里的位置（入口页内联注入，不走 HTTP）。 */
    static final String RENDER_FIX_RESOURCE = "static/nori-render-fix.js";

    /** 注入标记：已含它就不再插（与 injectLoginScript 的防重复同理）。 */
    static final String RENDER_FIX_MARKER = "data-nori-render-fix";

    /** 渲染对照脚本正文缓存（3KB 的静态文件，入口页注入不重复读盘）。 */
    private static volatile String renderFixBody;

    public LocalStaticHandler(ObjectProvider<
            net.siniplise.noriosbackend.config.ConfigLoader.Loaded> configProvider,
                              ObjectProvider<ModRegistry> modRegistry) {
        // 走 ConfigLoader.Loaded：本项目**没有** NoriConfig bean，
        // 直接构造注入 NoriConfig 会在启动时炸（UnsatisfiedDependency）。
        var loaded = configProvider.getIfAvailable(
                net.siniplise.noriosbackend.config.ConfigLoader::load);
        var paths = loaded == null || loaded.config() == null ? null : loaded.config().paths();
        String dir = paths == null ? null : paths.staticRoot();
        this.mods = modRegistry == null ? null : modRegistry.getIfAvailable();
        Path resolved = null;
        if (dir != null && !dir.isBlank()) {
            resolved = Path.of(dir).toAbsolutePath().normalize();
            if (!Files.isDirectory(resolved)) {
                // 配了但目录不存在：宁可退成"不接管"，也不要让整个页面 500。
                // 这类错误在启动时吵一次就够，不必每个请求刷一遍。
                log.error("static: 配置的 staticRoot 不是目录，静态托管已禁用：{}", resolved);
                resolved = null;
            } else {
                log.info("static: 自己托管静态资源 {}", resolved);
            }
        }
        this.root = resolved;
    }

    /** 没配 staticRoot ⇒ 不接管静态资源（页面请求会 SPA 兜底失败后 404）。 */
    public boolean enabled() {
        return root != null;
    }

    /**
     * 这个请求该不该由我们处理。
     *
     * <p>只认 GET/HEAD：静态资源没有别的动词，POST 之类一律不接管。
     *
     * <p>实例方法里**自带** {@link #enabled()} 判断：这样调用方不必记得先查一次。
     * 靠调用方记住"先问 enabled 再问 handles"是个定时炸弹 ——
     * 漏一次就会在没配 staticRoot 的环境里把请求接过来、然后全部 404。
     */
    public boolean handles(ServerHttpRequest request) {
        return enabled() && handles(request.getMethod(), request.getURI().getRawPath());
    }

    /**
     * 判定逻辑本体，抽成 (方法, 路径) 纯函数 — 这样测试不用 mock 请求
     * （本项目不引 spring-test），也就能真正钉住"是否接管"的组合结果。
     */
    static boolean handles(HttpMethod method, String path) {
        if (path == null) {
            return false;
        }
        if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
            return false;
        }
        if (path.startsWith(MODS_PREFIX)) {
            return true;   // mod 资源与主资源分开判定，见 resolveModFile
        }
        return isStaticPath(path);
    }

    /**
     * `/_mods/{modId}/{rest}` → mod 自己声明的目录下的文件。
     *
     * <p>分段解析再拼：先把 modId 取出来定位到该 mod 的 root，
     * 剩下的部分交给 {@link #resolveUnder} 做遍历防护 ——
     * 于是 mod 之间也互相隔离（A 的路径走不到 B 的目录）。
     */
    private Path resolveModFile(String rawPath) {
        if (mods == null || rawPath == null || !rawPath.startsWith(MODS_PREFIX)) {
            return null;
        }
        String rest = rawPath.substring(MODS_PREFIX.length());
        int slash = rest.indexOf('/');
        String modId = slash < 0 ? rest : rest.substring(0, slash);
        if (modId.isBlank()) {
            return null;
        }
        Path modRoot = mods.staticRoot(modId);
        if (modRoot == null) {
            return null;
        }
        String tail = slash < 0 ? "/" : rest.substring(slash);
        return resolveUnder(modRoot, tail, true);
    }

    /** 按扩展名判定；根路径与 `/index.html` 也算（那是入口页）。 */
    static boolean isStaticPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        if ("/".equals(rawPath) || "/index.html".equals(rawPath)) {
            return true;
        }
        // 带查询串的（`?v=xxx`）只看路径部分；调用方传的已是 rawPath，通常不带 '?'
        int q = rawPath.indexOf('?');
        String p = q < 0 ? rawPath : rawPath.substring(0, q);
        int dot = p.lastIndexOf('.');
        if (dot < 0 || dot < p.lastIndexOf('/')) {
            return false;   // 没有扩展名，或点在最后一段目录里
        }
        String ext = p.substring(dot + 1).toLowerCase(Locale.ROOT);
        return EXTENSIONS.contains(ext);
    }

    /**
     * 页面类请求的 SPA 兜底：本地没有对应页面文件时退回前端入口 `index.html`。
     *
     * <p>浏览器页面里的 `/door` 之类导航是前端路由，本来就没有同名文件；
     * 退回 index.html 后前端再按 URL 去拉 `browser_page` 工件。让 SPA 接管。
     * 注意：这里**不注入登录脚本**（只有入口页 `/`、`/index.html` 经 {@link #serve} 注入）。
     */
    public Mono<Boolean> serveSpaFallback(ServerWebExchange exchange) {
        if (!enabled()) {
            return Mono.just(false);
        }
        Path index = root.resolve("index.html");
        if (!Files.isRegularFile(index)) {
            return Mono.just(false);
        }
        byte[] body;
        try {
            body = Files.readAllBytes(index);
        } catch (IOException e) {
            log.warn("static: 读不了 SPA 入口 {}: {}", index, e.toString());
            return Mono.just(false);
        }
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(org.springframework.http.HttpStatus.OK);
        response.getHeaders().setContentType(org.springframework.http.MediaType.TEXT_HTML);
        response.getHeaders().setCacheControl("no-cache");
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body))).thenReturn(true);
    }

    /**
     * 尝试本地返回。
     *
     * @return 已处理返回 {@code true}；**没法处理返回 {@code false}**（调用方走 SPA 兜底或 404）。
     */
    public Mono<Boolean> serve(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        ServerHttpResponse response = exchange.getResponse();
        String rawPath = request.getURI().getRawPath();
        // 维护版模块优先：命中覆盖表的 URL 直接从 classpath 读（见 OVERRIDES）
        byte[] body;
        long mtime;
        Path typeHint;
        ClasspathOverride override = overrideFor(rawPath);
        if (override != null) {
            body = override.body();
            mtime = override.mtime();
            typeHint = override.typeHint();
        } else {
            // mod 资源走自己的目录；其余走主静态根目录
            Path file = rawPath != null && rawPath.startsWith(MODS_PREFIX)
                    ? resolveModFile(rawPath)
                    : resolve(rawPath);
            if (file == null) {
                return Mono.just(false);   // 越界或不存在 ⇒ 交给调用方走 SPA 兜底/404
            }
            try {
                body = Files.readAllBytes(file);
            } catch (IOException e) {
                log.warn("static: 读不了 {}: {}", file, e.toString());
                return Mono.just(false);
            }
            mtime = lastModifiedMillis(file);
            typeHint = file;
        }

        long size = body.length;
        // ETag 用"大小+修改时间"：内容变了它必变，且不用读两遍算哈希。
        // 强 ETag（不加 W/ 前缀），因为范围请求要靠它判断分片是否还对应同一份内容。
        String etag = "\"" + Long.toHexString(size) + "-" + Long.toHexString(mtime) + "\"";

        HttpHeaders headers = response.getHeaders();
        headers.setETag(etag);
        headers.setLastModified(Instant.ofEpochMilli(mtime));
        // 与上游一致：前端会自己带 hash 做文件名，但我们无法保证它永远不被覆盖，
        // 所以用 no-cache（**允许**缓存，但每次要回来确认），既省流量又不会拿陈旧文件。
        headers.set(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.setContentType(mediaTypeFor(typeHint));
        headers.set(HttpHeaders.CONTENT_LENGTH, Long.toString(size));

        // 入口页要注入登录补丁（原先是对上游返回的 HTML 做，现在换我们自己的文件，逻辑不变）
        if (HttpReverseProxy.needsLoginInjection(request)) {
            String html = new String(body, StandardCharsets.UTF_8);
            try {
                html = HttpReverseProxy.injectLoginScript(html);
            } catch (RuntimeException e) {
                log.warn("static: 注入登录脚本失败，原样输出: {}", e.toString());
            }
            try {
                html = injectRenderFixScript(html);
            } catch (RuntimeException e) {
                log.warn("static: 注入渲染对照脚本失败，原样输出: {}", e.toString());
            }
            byte[] patched = html.getBytes(StandardCharsets.UTF_8);
            headers.remove(HttpHeaders.CONTENT_LENGTH);
            headers.setContentLength(patched.length);
            headers.setContentType(MediaType.TEXT_HTML);
            return write(response, request, patched, 0, patched.length);
        }

        // 条件请求：没变就 304，省掉整份重传（贴图 3~4MB，这一步省得很实在）
        String inm = request.getHeaders().getFirst(HttpHeaders.IF_NONE_MATCH);
        if (inm != null && inm.contains(etag)) {
            response.setStatusCode(HttpStatus.NOT_MODIFIED);
            headers.remove(HttpHeaders.CONTENT_LENGTH);
            return Mono.just(true);
        }

        // Range：音频 seek、大图分段都靠它
        String range = request.getHeaders().getFirst(HttpHeaders.RANGE);
        if (range != null) {
            long[] span = parseRange(range, size);
            if (span == null) {
                // 语法不可解析/范围越界 ⇒ 按 RFC 回 416，并告诉它总长度
                response.setStatusCode(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
                headers.remove(HttpHeaders.CONTENT_LENGTH);
                return Mono.just(true);
            }
            long start = span[0];
            long end = span[1];
            response.setStatusCode(HttpStatus.PARTIAL_CONTENT);
            headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
            headers.setContentLength(end - start + 1);
            return write(response, request, body, start, end + 1);
        }

        return write(response, request, body, 0, size);
    }

    /**
     * 把 rawPath 映射到 root 下的真实文件；越界或非文件返回 {@code null}。
     *
     * <p>路径遍历是这里唯一的真风险：`/assets/../../../../etc/passwd` 之类必须挡掉。
     * 做法是**先 URL 解码、再 normalize、最后用 startsWith(root) 复核**。
     * 只查字符串 ".." 是不够的 —— `%2e%2e` 解码后才是 ".."，先判断就会漏。
     */
    private Path resolve(String rawPath) {
        return resolveUnder(root, rawPath, true);
    }

    /** {@link #resolve} 的可测版本：root 由调用方给，避免测试里去造 Spring 上下文。 */
    static Path resolveUnder(Path root, String rawPath, boolean requireFile) {
        if (root == null || rawPath == null) {
            return null;
        }
        String p = rawPath;
        if ("/".equals(p)) {
            p = "/index.html";
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(p, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;   // 非法百分号编码
        }
        // 去掉前导 '/' 后相对 root 解析；留着会让 resolve 跳到文件系统根目录
        while (decoded.startsWith("/")) {
            decoded = decoded.substring(1);
        }
        Path candidate;
        try {
            candidate = root.resolve(decoded).normalize();
        } catch (RuntimeException e) {
            return null;
        }
        if (!candidate.startsWith(root)) {
            log.warn("static: 拒绝越界路径 {}", rawPath);
            return null;
        }
        return requireFile && !Files.isRegularFile(candidate) ? null : candidate;
    }

    /** 写响应；HEAD 只回头不给体。 */
    private Mono<Boolean> write(ServerHttpResponse response, ServerHttpRequest request,
                                byte[] body, long from, long to) {
        if (request.getMethod() == HttpMethod.HEAD) {
            return Mono.just(true);
        }
        int len = (int) Math.max(0, Math.min(to, body.length) - from);
        DataBuffer buffer = response.bufferFactory().wrap(java.nio.ByteBuffer.wrap(body, (int) from, len));
        return response.writeWith(Mono.just(buffer)).thenReturn(true);
    }

    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return System.currentTimeMillis();
        }
    }

    /**
     * 解析单区间 Range。返回 {@code [start, end]}（含两端），无法满足返回 {@code null}。
     *
     * <p>只支持单个区间：浏览器对静态资源只会发单区间。多区间（`bytes=0-1,5-9`）在
     * HTTP 里要发 multipart/byteranges，实现复杂且没人真用 —— 不支持时回 416 也不会坏，
     * 浏览器会退化成整份请求。
     */
    static long[] parseRange(String header, long size) {
        if (header == null || size <= 0) {
            return null;
        }
        String h = header.trim();
        if (!h.startsWith("bytes=")) {
            return null;
        }
        String spec = h.substring("bytes=".length()).trim();
        if (spec.contains(",")) {
            return null;   // 多区间不支持
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        try {
            if (left.isEmpty()) {
                // `bytes=-500` = 最后 500 字节
                long n = Long.parseLong(right);
                if (n <= 0) {
                    return null;
                }
                long start = Math.max(0, size - n);
                return new long[]{start, size - 1};
            }
            long start = Long.parseLong(left);
            long end = right.isEmpty() ? size - 1 : Long.parseLong(right);
            if (start < 0 || start >= size || end < start) {
                return null;
            }
            return new long[]{start, Math.min(end, size - 1)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record ClasspathOverride(byte[] body, long mtime, Path typeHint) {}

    /**
     * 在入口页 head 末尾内联渲染对照脚本（不改 frontend/index.html，合 R2）。
     * 脚本自己读 ?renderprobe= 或 localStorage 开关，默认什么都不做。
     * 内联而非 script src：frontend/ 是第三方产物没有这个文件，而 classpath:/static/ 下的
     * nori-*.js 不在静态托管根目录里（请求会 404）。
     */
    static String injectRenderFixScript(String html) {
        if (html == null || html.isEmpty() || html.contains(RENDER_FIX_MARKER)) {
            return html;
        }
        String body = renderFixScriptBody();
        if (body.isEmpty()) {
            return html;
        }
        // 正文里若出现 </script 会提前终止内联标签；脚本当前没有，留一道替换兜底。
        String tag = "<script " + RENDER_FIX_MARKER + ">" + body.replace("</script", "<\\/script") + "</script>";
        int at = html.indexOf("</head>");
        return at < 0 ? tag + html : html.substring(0, at) + tag + html.substring(at);
    }

    /** 读一次缓存；读不到就跳过注入（宁可不注入也不弄坏入口页）。 */
    private static String renderFixScriptBody() {
        String cached = renderFixBody;
        if (cached != null) {
            return cached;
        }
        synchronized (LocalStaticHandler.class) {
            if (renderFixBody != null) {
                return renderFixBody;
            }
            try (InputStream in = new ClassPathResource(RENDER_FIX_RESOURCE).getInputStream()) {
                renderFixBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.warn("static: 读取渲染对照脚本失败，跳过注入：{}", e.toString());
                renderFixBody = "";
            }
            return renderFixBody;
        }
    }

    /**
     * 查覆盖表并从 classpath 读维护版模块；没命中或资源缺失返回 {@code null}（退回原静态文件）。
     * 资源缺失只记一条 warn：退回旧模块仍能跑，不至于让整个终端模块 404。
     */
    private static ClasspathOverride overrideFor(String rawPath) {
        String resourcePath = rawPath == null ? null : OVERRIDES.get(rawPath);
        if (resourcePath == null) {
            return null;
        }
        ClassPathResource res = new ClassPathResource(resourcePath);
        if (!res.exists()) {
            log.warn("static: 覆盖资源不存在，退回原文件：{}", resourcePath);
            return null;
        }
        try (InputStream in = res.getInputStream()) {
            long mtime = res.lastModified();
            return new ClasspathOverride(in.readAllBytes(),
                    mtime > 0 ? mtime : System.currentTimeMillis(), Path.of(resourcePath));
        } catch (IOException e) {
            log.warn("static: 读不了覆盖资源 {}: {}", resourcePath, e.toString());
            return null;
        }
    }

    /** 扩展名 → Content-Type。未知类型给 octet-stream，别猜成 text 让浏览器当 HTML 解析。 */
    static MediaType mediaTypeFor(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        return switch (ext) {
            case "js", "mjs" -> MediaType.parseMediaType("text/javascript; charset=utf-8");
            case "css" -> MediaType.parseMediaType("text/css; charset=utf-8");
            case "html", "htm" -> MediaType.parseMediaType("text/html; charset=utf-8");
            case "json", "map" -> MediaType.parseMediaType("application/json; charset=utf-8");
            case "txt" -> MediaType.parseMediaType("text/plain; charset=utf-8");
            case "xml" -> MediaType.parseMediaType("application/xml; charset=utf-8");
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "avif" -> MediaType.parseMediaType("image/avif");
            case "svg" -> MediaType.parseMediaType("image/svg+xml");
            case "ico" -> MediaType.parseMediaType("image/x-icon");
            case "bmp" -> MediaType.parseMediaType("image/bmp");
            case "woff" -> MediaType.parseMediaType("font/woff");
            case "woff2" -> MediaType.parseMediaType("font/woff2");
            case "ttf" -> MediaType.parseMediaType("font/ttf");
            case "otf" -> MediaType.parseMediaType("font/otf");
            case "eot" -> MediaType.parseMediaType("application/vnd.ms-fontobject");
            case "m4a" -> MediaType.parseMediaType("audio/mp4");
            case "mp3" -> MediaType.parseMediaType("audio/mpeg");
            case "wav" -> MediaType.parseMediaType("audio/wav");
            case "ogg", "opus" -> MediaType.parseMediaType("audio/ogg");
            case "flac" -> MediaType.parseMediaType("audio/flac");
            case "mp4" -> MediaType.parseMediaType("video/mp4");
            case "webm" -> MediaType.parseMediaType("video/webm");
            case "pdf" -> MediaType.APPLICATION_PDF;
            case "wasm" -> MediaType.parseMediaType("application/wasm");
            case "glb" -> MediaType.parseMediaType("model/gltf-binary");
            case "gltf" -> MediaType.parseMediaType("model/gltf+json");
            default -> MediaType.APPLICATION_OCTET_STREAM;   // moc3 / model3 / bin 等二进制素材
        };
    }
}
