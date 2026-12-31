package net.siniplise.noriosbackend.content;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 「核验」彩蛋页（用户 m08870）：/verify 自动跳 B 站视频页、视频页铺满播放本地 mp4。
 *
 * <p>这里钉住浏览器页 schema 的硬要求（BrowserPageView 的 zod strict：url / supported_locales
 * 非空 / title / body_html / allowed_commands 数组），以及两条关键衔接：/verify 的
 * sky-write 式 navigate 目标、视频页的本地视频 src。
 */
class EasterEggPagesTest {

    @Test
    @DisplayName("两张页 + schema 必备字段齐全")
    void pagesHaveRequiredSchemaFields() {
        List<JsonNode> pages = EasterEggPages.build();
        assertThat(pages).hasSize(2);
        for (JsonNode page : pages) {
            assertThat(page.path("type").asString()).isEqualTo("browser_page");
            assertThat(page.path("id").asString()).isNotBlank();
            JsonNode data = page.path("data");
            assertThat(data.path("url").asString()).startsWith("https://");
            assertThat(data.path("supported_locales").isArray()).isTrue();
            assertThat(data.path("supported_locales").size()).isGreaterThanOrEqualTo(1);
            assertThat(data.path("title").asString()).isNotBlank();
            assertThat(data.path("body_html").asString()).contains("<");
            assertThat(data.path("allowed_commands").isArray()).isTrue();
            // favicon / fonts / read_fact 是可选项 —— 彩蛋页不写，别让它变成「不读事实就 404」
            assertThat(data.has("read_fact")).isFalse();
        }
    }

    @Test
    @DisplayName("/verify：标题与正文在等核验，并自动跳去 B 站视频页")
    void verifyPageRedirectsToVideo() {
        JsonNode verify = EasterEggPages.build().get(0);
        JsonNode data = verify.path("data");
        assertThat(data.path("url").asString()).isEqualTo(EasterEggPages.VERIFY_URL);
        assertThat(data.path("url").asString()).isEqualTo("https://futurum-prize.verify-now.com/verify");
        assertThat(data.path("title").asString()).contains("核验");
        String body = data.path("body_html").asString();
        assertThat(body).contains("正在核验");
        assertThat(body).contains("window.arcade.navigate('https://www.bilibili.com/video/BV1GJ411x7h7')");
        assertThat(body).contains("setTimeout");
    }

    @Test
    @DisplayName("视频页：标题「你 被 骗 了」，video 铺满且指向本地彩蛋 mp4")
    void videoPagePlaysLocalEgg() {
        JsonNode video = EasterEggPages.build().get(1);
        JsonNode data = video.path("data");
        assertThat(data.path("url").asString()).isEqualTo("https://www.bilibili.com/video/BV1GJ411x7h7");
        assertThat(data.path("title").asString()).isEqualTo("你 被 骗 了");
        String body = data.path("body_html").asString();
        assertThat(body).contains("<video");
        assertThat(body).contains("src=\"" + EasterEggPages.VIDEO_SRC + "\"");
        assertThat(EasterEggPages.VIDEO_SRC).isEqualTo("/egg/never-gonna-give-you-up.mp4");
        assertThat(body).contains("autoplay");
        assertThat(body).contains("playsinline");
        assertThat(body).contains("100vw");
        assertThat(body).contains("100vh");
        assertThat(body).contains("你 被 骗 了");
    }
}
