package net.siniplise.noriosbackend.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 自己托管静态资源的判定逻辑。
 *
 * <h2>为什么这些点必须钉死</h2>
 * 这个类接管 183MB、上千个文件的静态资源。两种失败方式后果完全不同：
 * <ul>
 *   <li><b>接管太多</b>：把 API 当静态文件本地找 ⇒ 找不到 ⇒ 整站坏掉。</li>
 *   <li><b>接管太少</b>：漏了某类资源 ⇒ 该请求回退上游 ⇒ 只慢一点，不会坏。</li>
 * </ul>
 * 所以设计上"宁可少接管"，测试要保证两头：该接的一定接，不该接的一个都不接。
 *
 * <p>另有两条安全/协议点：路径遍历必须挡住（且 `%2e%2e` 编码也要挡），
 * Range 必须正确（31MB 贴图与音频 seek 全靠它）。
 */
class LocalStaticHandlerTest {

    @Test
    @DisplayName("★ 静态路径判定：按扩展名接管，API 一律不接管")
    void isStaticPath() {
        for (String p : new String[]{
                "/", "/index.html",
                "/assets/NormalApp-Cn6agT0F.js",
                "/fonts/sarasa-fixed-sc.woff2",
                "/fonts.css",
                "/ARGNori_web/ARGNori.moc3",
                "/ARGNori_web/ARGNori.4096/texture_00.png",
                "/audio/cakeduel/hoof.wav",
                "/asset-manifest.json"}) {
            assertThat(LocalStaticHandler.isStaticPath(p))
                    .as("应该本地托管：%s", p).isTrue();
        }
        for (String p : new String[]{
                "/api/arcade/web/v1",
                "/api/arcade/web/v1/media",
                "/api/admin/peek",
                "/nori-line", "/nori-spoken", "/nori-touch", "/nori-world-gen",
                "/v1/models",
                "/assets"}) {
            assertThat(LocalStaticHandler.isStaticPath(p))
                    .as("不该接管（交给上游/控制器）：%s", p).isFalse();
        }
    }

    @Test
    @DisplayName("G18：剧情论文 PDF 走本地托管，Content-Type 是 application/pdf")
    void pdfDocsAreServedLocally() {
        String p = "/webAssets/docs/futurum-aleph-obs.pdf";
        assertThat(LocalStaticHandler.isStaticPath(p)).as("文件预览直链要本地托管").isTrue();
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of(p)))
                .as("PDF 不能被当 octet-stream 或 HTML 猜")
                .isEqualTo(org.springframework.http.MediaType.APPLICATION_PDF);
    }

    @Test
    @DisplayName("★★ 路径遍历必须挡住（含 %2e%2e 编码绕过）")
    void rejectsTraversal(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("ok.txt"), "hello");
        Path outside = root.getParent().resolve("secret.txt");
        Files.writeString(outside, "should-never-be-served");

        assertThat(LocalStaticHandler.resolveUnder(root, "/ok.txt", true))
                .as("正常相对路径要能找到").isNotNull();

        // 全部必须 null：返回文件就等于把宿主机文件泄出去了
        for (String evil : new String[]{
                "/../secret.txt",
                "/../../../../etc/passwd",
                "/assets/../../../etc/passwd",
                "/%2e%2e/secret.txt",
                "/%2E%2E%2F%2E%2E%2Fetc/passwd",
                "/..%2f..%2fetc/passwd"}) {
            assertThat(LocalStaticHandler.resolveUnder(root, evil, true))
                    .as("必须拒绝越界路径：%s", evil).isNull();
        }
    }

    @Test
    @DisplayName("文件不存在 ⇒ null（调用方回退反代，不是 404）")
    void missingFallsBack(@TempDir Path root) {
        assertThat(LocalStaticHandler.resolveUnder(root, "/assets/nope.js", true))
                .as("找不到时返回 null —— 漏一个文件不该把页面弄坏")
                .isNull();
    }

    @Test
    @DisplayName("★ Range 解析：单区间/开区间/后缀/越界截断")
    void parseRange() {
        assertThat(LocalStaticHandler.parseRange("bytes=0-99", 1000)).containsExactly(0L, 99L);
        assertThat(LocalStaticHandler.parseRange("bytes=900-", 1000)).containsExactly(900L, 999L);
        assertThat(LocalStaticHandler.parseRange("bytes=-100", 1000)).containsExactly(900L, 999L);
        assertThat(LocalStaticHandler.parseRange("bytes=0-99999", 1000))
                .as("末尾越界要截断，不能声明超出文件长度的范围").containsExactly(0L, 999L);
        assertThat(LocalStaticHandler.parseRange("bytes=1000-", 1000))
                .as("起点越界 ⇒ 无法满足").isNull();
        assertThat(LocalStaticHandler.parseRange("bytes=0-1,5-9", 1000))
                .as("多区间不支持 ⇒ 回退整份（不会坏）").isNull();
        assertThat(LocalStaticHandler.parseRange("items=0-1", 1000)).isNull();
        assertThat(LocalStaticHandler.parseRange("bytes=abc", 1000)).isNull();
        assertThat(LocalStaticHandler.parseRange(null, 1000)).isNull();
    }

    @Test
    @DisplayName("静态脚本一律本地直发，不再为反代让路")
    void staticScriptsAreServedLocally() {
        var get = org.springframework.http.HttpMethod.GET;

        assertThat(LocalStaticHandler.isStaticPath("/nori-anything.js"))
                .as("nori- 前缀的脚本同样长得像静态资源（.js）").isTrue();

        assertThat(LocalStaticHandler.handles(get, "/nori-anything.js"))
                .as("★ 本地直发：handles() 必须返回 true（文件不存在时由网关兜底 404）")
                .isTrue();

        // 对照组：普通脚本照常本地发
        assertThat(LocalStaticHandler.handles(get, "/assets/NormalApp-Cn6agT0F.js"))
                .as("普通脚本仍要本地托管").isTrue();
    }

    @Test
    @DisplayName("渲染对照脚本：注入在 head 末尾，重复注入要防住，空 HTML 原样返回")
    void injectRenderFixScript() {
        String html = "<html><head><title>x</title></head><body>hi</body></html>";
        String patched = LocalStaticHandler.injectRenderFixScript(html);
        assertThat(patched)
                .as("内联脚本插在 head 末尾（内联而非 script src：静态根里没有这个文件）")
                .contains("</script></head>")
                .contains("data-nori-render-fix")
                .contains("__noriRenderProbe")
                .contains("<body>hi</body>");
        assertThat(LocalStaticHandler.injectRenderFixScript(patched))
                .as("重复注入要防住").isEqualTo(patched);
        assertThat(LocalStaticHandler.injectRenderFixScript(""))
                .as("空串原样").isEmpty();
        assertThat(LocalStaticHandler.injectRenderFixScript("<body>no head</body>"))
                .as("没有 head 就放最前面，保证能执行")
                .startsWith("<script data-nori-render-fix>");
    }

    @Test
    @DisplayName("POST/HEAD 等方法的处理：只有 GET/HEAD 才可能被本地接管")
    void methodGate() {
        assertThat(LocalStaticHandler.handles(
                org.springframework.http.HttpMethod.HEAD, "/assets/a.js"))
                .as("HEAD 要接管（浏览器预检/缓存校验会用）").isTrue();
        assertThat(LocalStaticHandler.handles(
                org.springframework.http.HttpMethod.POST, "/assets/a.js"))
                .as("POST 不是静态资源的动词，交给上游").isFalse();
        assertThat(LocalStaticHandler.handles(
                org.springframework.http.HttpMethod.PUT, "/index.html"))
                .as("PUT 同理").isFalse();
    }

    @Test
    @DisplayName("Content-Type：js 必须是 text/javascript，二进制素材不能猜成文本")
    void mediaTypes() {
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("a.js")).toString())
                .startsWith("text/javascript");
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("a.mjs")).toString())
                .startsWith("text/javascript");
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("a.css")).toString())
                .startsWith("text/css");
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("a.woff2")).toString())
                .isEqualTo("font/woff2");
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("a.wasm")).toString())
                .isEqualTo("application/wasm");
        assertThat(LocalStaticHandler.mediaTypeFor(Path.of("ARGNori.moc3")).toString())
                .as("二进制素材给 octet-stream；猜成 text 会让浏览器当 HTML 解析")
                .isEqualTo("application/octet-stream");
    }
}
