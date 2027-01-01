package net.siniplise.noriosbackend.content;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * concord 后台 14 张页（Q95，用户 m12564 卡片选 B 方案）：仪表盘、文章列表、
 * 12 篇文章（含 4 篇缺正文的占位标注）。
 */
class ConcordAdminPagesTest {

    private static Map<String, JsonNode> byUrl() {
        return ConcordAdminPages.build().stream()
                .collect(Collectors.toMap(p -> p.path("data").path("url").asString(), Function.identity()));
    }

    @Test
    @DisplayName("十四张页 + browser_page schema 必备字段齐全，不读 fact")
    void pagesHaveRequiredSchemaFields() {
        List<JsonNode> pages = ConcordAdminPages.build();
        assertThat(pages).hasSize(14);
        assertThat(ConcordAdminPages.POST_IDS).hasSize(12);
        for (JsonNode page : pages) {
            assertThat(page.path("type").asString()).isEqualTo("browser_page");
            assertThat(page.path("id").asString()).startsWith("browser.concord.admin.");
            JsonNode data = page.path("data");
            assertThat(data.path("url").asString()).startsWith(ConcordAdminPages.BASE_URL + "/admin");
            assertThat(data.path("supported_locales").get(0).asString()).isEqualTo("zh-CN");
            assertThat(data.path("title").asString()).isNotBlank();
            assertThat(data.path("body_html").asString()).contains("<!doctype html>");
            assertThat(data.path("allowed_commands").isArray()).isTrue();
            assertThat(data.has("read_fact")).isFalse();
        }
    }

    @Test
    @DisplayName("仪表盘与文章列表：标题来自页面自己的 title，列表里引的 12 条链接全命中")
    void dashboardAndPostsLinkToExistingPages() {
        Map<String, JsonNode> pages = byUrl();
        JsonNode dash = pages.get(ConcordAdminPages.BASE_URL + "/admin");
        assertThat(dash).isNotNull();
        assertThat(dash.path("data").path("title").asString()).startsWith("仪表盘 ‹ 和合医疗");

        JsonNode posts = pages.get(ConcordAdminPages.BASE_URL + "/admin/posts");
        assertThat(posts).isNotNull();
        assertThat(posts.path("data").path("title").asString()).startsWith("文章 ‹ 和合医疗");
        String listBody = posts.path("data").path("body_html").asString();
        for (int id : ConcordAdminPages.POST_IDS) {
            String url = ConcordAdminPages.BASE_URL + "/admin/post/" + id;
            assertThat(listBody).contains(url);
            assertThat(pages.get(url)).as("post %d 对应的站内链接能打开", id).isNotNull();
        }
    }

    @Test
    @DisplayName("第 73 天（post 108）：正文逐字在、字数与导航正确")
    void day73PostHasFullBody() {
        JsonNode page = byUrl().get(ConcordAdminPages.BASE_URL + "/admin/post/108");
        String body = page.path("data").path("body_html").asString();
        assertThat(body).contains("有个八岁孩子的父亲");
        assertThat(body).contains("这种问题全世界也只有我有资格问");
        assertThat(body).contains("字数：402");
        assertThat(body).contains("admin/post/104\">← 上一篇：Day 69");
        assertThat(body).contains("admin/post/111\">下一篇：Day 77 →");
        assertThat(body).doesNotContain("**");
    }

    @Test
    @DisplayName("正文丢失的四篇：带标注占位段，不假造内容")
    void lostBodiesAreHonestlyMarked() {
        Map<String, JsonNode> pages = byUrl();
        for (int id : List.of(78, 90, 114, 117)) {
            String body = pages.get(ConcordAdminPages.BASE_URL + "/admin/post/" + id)
                    .path("data").path("body_html").asString();
            assertThat(body).as("post %d", id).contains("该条目的正文在离线存档中已丢失");
            assertThat(body).contains("字数：36");
        }
        String day1 = pages.get(ConcordAdminPages.BASE_URL + "/admin/post/78")
                .path("data").path("body_html").asString();
        assertThat(day1).doesNotContain("← 上一篇");
        assertThat(day1).contains("下一篇：Day 16 →");
    }

    @Test
    @DisplayName("讣告（post 121）：公开、无下一篇")
    void obituaryIsLast() {
        String body = byUrl().get(ConcordAdminPages.BASE_URL + "/admin/post/121")
                .path("data").path("body_html").asString();
        assertThat(body).contains("沉痛悼念杰克·怀特医生");
        assertThat(body).contains("← 上一篇：Day 79");
        assertThat(body).doesNotContain("下一篇");
    }
}
