package net.siniplise.noriosbackend.content;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * 忆链（MemoraChain）动态页（G20/G21）。
 *
 * <p>世界包里只有李翔那一张官方忆链页，frank / mags 的历史快照链接点进去会 404 白屏。
 * 规则按官方录屏抽帧（docs/NoriOS视频抽帧(手动)/MemoryChain）：站点日历高亮的日期才存过快照
 * （frank 10 张、mags 9 张），正常快照显示 pulse 原文（含畸变字，不做还原）；
 * 异常快照（frank 07-29 / mags 07-22）里已编辑的帖显示为乱码/瞎话、头像换成花斑图；
 * 异常之后那两张（frank 07-30 / mags 07-23）是已编辑后的短文本（带「已编辑」标记）。
 */
class MemoryChainPagesTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Path REAL = net.siniplise.noriosbackend.TestFixtures.worldPack().orElse(null);

    /** 官方站点示例页的骨架（含忆链页那两个 style 块）。 */
    private static final String MOCK_SITE_HTML = "<!doctype html><html lang=\"zh-CN\"><head>"
            + "<style>@scope (.capture) { .pulse-marker { color: #0f1115 } }</style>"
            + "<style>.mc-marker { color: #fff }</style></head><body>"
            + "<header><nav class=\"logo\">MemoraChain</nav></header><main></main><footer></footer></body></html>";

    /** 官方快照示例页的骨架（含侧栏、点赞条与三段内联脚本）。 */
    private static final String MOCK_SNAP_HTML = "<!doctype html><html lang=\"zh-CN\"><head>"
            + "<style>@scope (.capture) { .pulse-marker { color: #0f1115 } }</style>"
            + "<style>.mc-marker { color: #fff }</style></head><body>"
            + "<div class=\"snap-view\"><div class=\"archive-bar\"></div><div class=\"capture\"><div class=\"app\">"
            + "<div class=\"app-grid\"><nav class=\"sidenav\"><a class=\"sidenav-brand\">Pulse</a></nav>"
            + "<main class=\"column\"><div class=\"feed\"><article class=\"post\">"
            + "<div class=\"engage\" aria-hidden=\"true\"><span class=\"engage-item\"><b>18</b></span></div>"
            + "</article></div></main></div></div></div></div>"
            + "<script>window.__ptab = 1;</script><script>window.__nav = 1;</script><script>window.__lightbox = 1;</script>"
            + "</body></html>";

    private static void post(StringBuilder sb, String name, String handle, String date, String text) {
        sb.append("<div>").append(name).append(" ").append(handle).append(" ").append(date).append("</div>");
        sb.append("<div>").append(text).append("</div>");
    }

    private static void edited(StringBuilder sb, String name, String handle, String date, String text) {
        sb.append("<div>").append(name).append(" ").append(handle).append(" ").append(date).append("</div>");
        sb.append("<div class=\"post-edited\"><svg></svg>已编辑</div>");
        sb.append("<div>").append(text).append("</div>");
    }

    /** 弗兰克 pulse 主页：7/26–7/29 是「已编辑」的短文本，更早的帖含畸变字（鸤醯）。 */
    private static String frankPulseHtml() {
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"profile\"><div class=\"profile-name\">弗兰克·默歇尔</div>")
                .append("<span class=\"profile-handle\">@frank_mercer48</span>")
                .append("<img src=\"/webAssets/pulse/avatar-frank.jpg\" alt=\"\"/></div>")
                .append("<div class=\"ptabs\"><button>帖子</button></div><div>");
        edited(sb, "弗兰克·默歇尔", "@frank_mercer48", "7 月 29 日", "今天有点累，先睡了");
        edited(sb, "弗兰克·默歇尔", "@frank_mercer48", "7 月 27 日", "这阵子状态不太好，先歇一阵");
        edited(sb, "弗兰克·默歇尔", "@frank_mercer48", "7 月 26 日", "最近记性差了点，可能是累的");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "7 月 19 日", "路过以前常去的那家鸤醯");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "7 月 8 日", "现在的澡洮是真敢标价");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "6 月 27 日", "今天上班一直在想那个“真”字");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "6 月 16 日", "怎么突然又梦到了松渡");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "6 月 5 日", "儿子考了87分");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "5 月 26 日", "今天滨海怎么突然升温");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "5 月 15 日", "把VV健康这app卸了");
        post(sb, "弗兰克·默歇尔", "@frank_mercer48", "5 月 4 日", "返工第一天");
        sb.append("</div>");
        return sb.toString();
    }

    /** 麦吉 pulse 主页：7/19–7/22 是「已编辑」的短文本，更早的帖照原样。 */
    private static String magsPulseHtml() {
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"profile\"><div class=\"profile-name\">麦吉</div>")
                .append("<span class=\"profile-handle\">@mags_cole</span>")
                .append("<img src=\"/webAssets/pulse/avatar-maggie.jpg\" alt=\"\"/></div>")
                .append("<div class=\"ptabs\"><button>帖子</button></div><div>");
        edited(sb, "麦吉", "@mags_cole", "7 月 22 日", "最近状态不好，谢谢大家关心，我歇一阵");
        edited(sb, "麦吉", "@mags_cole", "7 月 21 日", "换了头像，顺手清了清旧动态");
        edited(sb, "麦吉", "@mags_cole", "7 月 19 日", "想通了一点事，先这样吧");
        post(sb, "麦吉", "@mags_cole", "7 月 12 日", "你们是真的看不见还是装的");
        post(sb, "麦吉", "@mags_cole", "7 月 7 日", "为什么拉黑我，是不敢承认吗");
        post(sb, "麦吉", "@mags_cole", "6 月 22 日", "问了ai颈椎病真的会导致记忆混乱");
        post(sb, "麦吉", "@mags_cole", "6 月 1 日", "第一张快照那天");
        post(sb, "麦吉", "@mags_cole", "3 月 12 日", "最早的那天");
        sb.append("</div>");
        return sb.toString();
    }

    private static void addTemplate(ArrayNode pages, String id, String url, String html) {
        var tpl = pages.addObject();
        tpl.put("id", id);
        var data = tpl.putObject("data");
        data.put("url", url);
        data.put("favicon", "/webAssets/timecapsule/favicon.svg");
        if (id.startsWith("browser.timecapsule.site.")) {
            data.putArray("fonts").add("NotoSansSC");
        }
        data.put("body_html", html);
    }

    private static void addTemplates(ArrayNode pages) {
        addTemplate(pages, "browser.timecapsule.site.lixiang_indata.lixiang_indata",
                "https://memorachain.xyz/site/lixiang_indata", MOCK_SITE_HTML);
        addTemplate(pages, "browser.timecapsule.snap.lixiang_indata.08-26.08-26",
                "https://memorachain.xyz/snap/lixiang_indata/08-26", MOCK_SNAP_HTML);
    }

    private static String packJson(boolean withTemplates) throws Exception {
        var root = MAPPER.createObjectNode();
        var pages = root.putArray("browser_pages");
        if (withTemplates) {
            addTemplates(pages);
        }
        var prof = pages.addObject();
        prof.put("id", "browser.pulse.user.frank_mercer48.frank_mercer48");
        var profData = prof.putObject("data");
        profData.put("url", "https://pulse.social/user/frank_mercer48");
        profData.put("body_html", frankPulseHtml());
        return MAPPER.writeValueAsString(root);
    }

    private static String magsPackJson() throws Exception {
        var root = MAPPER.createObjectNode();
        var pages = root.putArray("browser_pages");
        addTemplates(pages);
        var prof = pages.addObject();
        prof.put("id", "browser.pulse.user.mags_cole.mags_cole");
        var profData = prof.putObject("data");
        profData.put("url", "https://pulse.social/user/mags_cole");
        profData.put("body_html", magsPulseHtml());
        return MAPPER.writeValueAsString(root);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int at = 0;
        while ((at = haystack.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    @Test
    @DisplayName("合成包：按官方日历日期生成 10 张快照，正常快照照 pulse 原文，异常快照 07-29 是乱码")
    void buildsSiteAndSnapshots(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("pack.json");
        Files.writeString(file, packJson(true));
        ArtifactStore store = ArtifactStore.from(new WorldPack(file), "w");

        JsonNode site = store.fetch("browser_page", "https://memorachain.xyz/site/frank_mercer48");
        assertThat(site).isNotNull();
        assertThat(site.path("id").asString()).isEqualTo("browser.timecapsule.site.frank_mercer48.frank_mercer48");
        assertThat(site.path("data").path("title").asString()).contains("历史快照");
        String siteBody = site.path("data").path("body_html").asString();
        assertThat(siteBody).contains("@scope (.capture)").contains(".mc-marker")
                .contains("<div class=\"bg-gradient\"></div>")
                .contains("<div class=\"profile-avatar\"><img src=\"/webAssets/pulse/avatar-frank.jpg\"")
                .contains("pulse.social/user/frank_mercer48")
                .contains("<div class=\"stat-number\">10 张</div>")
                .contains("<div class=\"stat-label\">快照总数</div>")
                .contains("title=\"5 月 4 日 · 1 张快照\"")
                .contains("title=\"7 月 29 日 · 1 张快照\"")
                .contains("title=\"7 月 30 日 · 1 张快照\"")
                .doesNotContain("title=\"7 月 1 日 · 1 张快照\"");
        assertThat(count(siteBody, "class=\"cal-day has-snap\"")).isEqualTo(10);
        assertThat(count(siteBody, "class=\"cal-month\"")).isEqualTo(3);
        assertThat(siteBody).doesNotContain("arcade-bounty-slot");
        assertThat(site.path("data").path("read_fact").asString()).isEqualTo("timecapsule.archive.seen");
        assertThat(site.path("data").path("favicon").asString()).isEqualTo("/webAssets/timecapsule/favicon.svg");
        assertThat(site.path("data").path("fonts")).hasSize(1);
        assertThat(site.has("_aliases")).isFalse();
        assertThat(store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-01")).isNull();

        // 最后一张 07-30：已编辑后的短文本 + 「已编辑」标记，不是乱码
        JsonNode last = store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-30");
        assertThat(last).isNotNull();
        assertThat(last.path("id").asString()).isEqualTo("browser.timecapsule.snap.frank_mercer48.07-30.07-30");
        String lastBody = last.path("data").path("body_html").asString();
        assertThat(lastBody).contains("<div class=\"snap-view\">")
                .contains("<div class=\"archive-bar\">")
                .contains("📅 全部 10 张快照")
                .contains("第 10 / 10 张")
                .contains("class=\"sidenav\"")
                .contains("<div class=\"profile\">")
                .contains("最近记性差了点，可能是累的")
                .contains("<div class=\"post-edited\">")
                .contains("window.__ptab = 1;")
                .contains("https://memorachain.xyz/site/frank_mercer48")
                .contains("https://memorachain.xyz/snap/frank_mercer48/07-29")
                .doesNotContain("/webAssets/memorychain/")
                .doesNotContain("我ㄋ瞧");
        assertThat(lastBody).doesNotContain("<b>18</b>").contains("<b></b>");

        // 07-19 正常快照：畸变字照原文显示（不做 MC_FIX 还原），帖子不超过该日（无 7/26 的帖）
        String normal = store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-19")
                .path("data").path("body_html").asString();
        assertThat(normal).contains("鸤醯").contains("澡洮").contains("第 8 / 10 张")
                .doesNotContain("最近记性差了点")
                .doesNotContain("/webAssets/memorychain/");
        assertThat(normal).contains("https://memorachain.xyz/snap/frank_mercer48/07-29");

        // 07-29 异常快照：已编辑的帖（7/29、7/27、7/26）依次换成乱码，更早的仍是原文
        JsonNode abnormal = store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-29");
        assertThat(abnormal).isNotNull();
        String abnormalBody = abnormal.path("data").path("body_html").asString();
        assertThat(abnormalBody).contains("我ㄋ瞧")
                .contains("稿荒梗吹的吹喷")
                .contains("爱了牛相")
                .contains("鸤醯")
                .contains("第 9 / 10 张")
                .contains("https://memorachain.xyz/snap/frank_mercer48/07-30")
                .contains("/webAssets/memorychain/")
                .doesNotContain("最近记性差了点")
                .doesNotContain("这阵子状态不太好")
                .doesNotContain("今天有点累，先睡了");
        // 页面头像 + profile 头像 + 帖文头像都换成花斑版
        assertThat(count(abnormalBody, "/webAssets/memorychain/")).isGreaterThanOrEqualTo(3);
    }

    @Test
    @DisplayName("空包/缺官方示例页模板：不抛，返回空（不回到手写样式）")
    void toleratesMissingTemplate(@TempDir Path dir) throws Exception {
        assertThat(MemoryChainPages.build(List.of())).isEmpty();
        assertThat(MemoryChainPages.build(null)).isEmpty();

        Path file = dir.resolve("pack.json");
        Files.writeString(file, packJson(false));
        ArtifactStore store = ArtifactStore.from(new WorldPack(file), "w");
        assertThat(store.fetch("browser_page", "https://memorachain.xyz/site/frank_mercer48")).isNull();

        // 只有 site 模板、缺快照模板：同样不生成（快照页结构无从提取）
        var root = MAPPER.createObjectNode();
        var pages = root.putArray("browser_pages");
        addTemplate(pages, "browser.timecapsule.site.lixiang_indata.lixiang_indata",
                "https://memorachain.xyz/site/lixiang_indata", MOCK_SITE_HTML);
        var prof = pages.addObject();
        prof.put("id", "browser.pulse.user.frank_mercer48.frank_mercer48");
        prof.putObject("data").put("body_html", frankPulseHtml());
        Files.writeString(file, MAPPER.writeValueAsString(root));
        ArtifactStore store2 = ArtifactStore.from(new WorldPack(file), "w");
        assertThat(store2.fetch("browser_page", "https://memorachain.xyz/site/frank_mercer48")).isNull();
    }

    @Test
    @DisplayName("麦吉：日历 9 张，07-22 异常（花斑头像 + 乱码瞎话），07-23 是已编辑后的短文本")
    void magsAnomalySnapshots(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("pack-mags.json");
        Files.writeString(file, magsPackJson());
        ArtifactStore store = ArtifactStore.from(new WorldPack(file), "w");

        String site = store.fetch("browser_page", "https://memorachain.xyz/site/mags_cole")
                .path("data").path("body_html").asString();
        assertThat(site).contains("<div class=\"stat-number\">9 张</div>");
        assertThat(count(site, "class=\"cal-day has-snap\"")).isEqualTo(9);
        assertThat(site).contains("title=\"7 月 22 日 · 1 张快照\"")
                .contains("title=\"7 月 23 日 · 1 张快照\"")
                .contains("title=\"3 月 12 日 · 1 张快照\"");

        String early = store.fetch("browser_page", "https://memorachain.xyz/snap/mags_cole/06-01")
                .path("data").path("body_html").asString();
        assertThat(early).contains("第一张快照那天").contains("最早的那天")
                .doesNotContain("你们是真的看不见还是装的")
                .doesNotContain("/webAssets/memorychain/");

        String late = store.fetch("browser_page", "https://memorachain.xyz/snap/mags_cole/07-22")
                .path("data").path("body_html").asString();
        assertThat(late).contains("/webAssets/memorychain/").contains("第 8 / 9 张");
        // 三条已编辑的帖（7/22、7/21、7/19）依次换成乱码，更早的仍原文
        // 合成包只有 3 条已编辑帖（7/22、7/21、7/19），对应乱码表前 3 条
        assertThat(late).contains("我刚去翻聊天记录想确认妹妹存在")
                .contains("突然想起这里还有个号")
                .contains("有时候不检查也发现不了")
                .contains("你们是真的看不见还是装的")
                .doesNotContain("最近状态不好，谢谢大家关心")
                .doesNotContain("换了头像，顺手清了清旧动态")
                .doesNotContain("想通了一点事，先这样吧");
        assertThat(count(late, "/webAssets/memorychain/")).isGreaterThanOrEqualTo(4);

        String after = store.fetch("browser_page", "https://memorachain.xyz/snap/mags_cole/07-23")
                .path("data").path("body_html").asString();
        assertThat(after).contains("第 9 / 9 张")
                .contains("最近状态不好，谢谢大家关心，我歇一阵")
                .contains("换了头像，顺手清了清旧动态")
                .contains("<div class=\"post-edited\">")
                .contains("https://memorachain.xyz/snap/mags_cole/07-22")
                .doesNotContain("/webAssets/memorychain/");
    }

    @Test
    @DisplayName("真实包：frank 与 mags 的忆链页按官方示例页生成并可按 URL 命中（21 页）")
    void realPackMemoryChain() {
        Assumptions.assumeTrue(REAL != null, net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        WorldPack pack = new WorldPack(REAL);
        Assumptions.assumeTrue(pack.loaded(), "世界包没读到：" + REAL);
        ArtifactStore store = ArtifactStore.from(pack, "w-1");

        assertThat(store.size("browser_page")).isGreaterThanOrEqualTo(359 + 21);
        JsonNode frank = store.fetch("browser_page", "https://memorachain.xyz/site/frank_mercer48");
        assertThat(frank).isNotNull();
        String frankBody = frank.path("data").path("body_html").asString();
        assertThat(frankBody).contains("<div class=\"stat-number\">10 张</div>")
                .contains("@frank_mercer48")
                .contains("@scope (.capture)")
                .contains("class=\"cal-day has-snap\"");
        assertThat(count(frankBody, "class=\"cal-day has-snap\"")).isEqualTo(10);
        assertThat(frankBody).contains("<div class=\"cal-month-title\">7 月</div>")
                .contains("<div class=\"cal-month-title\">6 月</div>")
                .contains("<div class=\"cal-month-title\">5 月</div>");
        JsonNode mags = store.fetch("browser_page", "https://memorachain.xyz/site/mags_cole");
        assertThat(mags).isNotNull();
        String magsBody = mags.path("data").path("body_html").asString();
        assertThat(magsBody).contains("<div class=\"stat-number\">9 张</div>");
        assertThat(count(magsBody, "class=\"cal-day has-snap\"")).isEqualTo(9);
        // 从 mags site 页里取一个快照链接，确认 snap 页也能取到且是官方快照结构
        int at = magsBody.indexOf("https://memorachain.xyz/snap/mags_cole/");
        assertThat(at).isGreaterThanOrEqualTo(0);
        String link = magsBody.substring(at, magsBody.indexOf('"', at));
        JsonNode snap = store.fetch("browser_page", link);
        assertThat(snap).isNotNull();
        String snapBody = snap.path("data").path("body_html").asString();
        assertThat(snapBody).contains("<div class=\"snap-view\">")
                .contains("<div class=\"archive-bar\">")
                .contains("<div class=\"post-body\">")
                .contains("class=\"sidenav\"");

        // 异常快照：frank 07-29、mags 07-22 是花斑头像；正常的 07-19 / 07-12 不是
        String frankAbnormal = store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-29")
                .path("data").path("body_html").asString();
        assertThat(frankAbnormal).contains("/webAssets/memorychain/avatar-frank-anomaly.png").contains("我ㄋ瞧");
        String frankNormal = store.fetch("browser_page", "https://memorachain.xyz/snap/frank_mercer48/07-19")
                .path("data").path("body_html").asString();
        assertThat(frankNormal).doesNotContain("/webAssets/memorychain/");
        String magsAbnormal = store.fetch("browser_page", "https://memorachain.xyz/snap/mags_cole/07-22")
                .path("data").path("body_html").asString();
        assertThat(magsAbnormal).contains("/webAssets/memorychain/avatar-mags-anomaly.png").contains("我刚去翻聊天记录想确认妹妹存在");
        String magsNormal = store.fetch("browser_page", "https://memorachain.xyz/snap/mags_cole/07-12")
                .path("data").path("body_html").asString();
        assertThat(magsNormal).doesNotContain("/webAssets/memorychain/");
    }
}
