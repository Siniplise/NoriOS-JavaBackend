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

/**
 * 工件 store：按类型取、按 key 取、where 过滤、容量上限、world 隔离。
 *
 * <p>数值断言来自真实世界包（不造假数据）；容量/过滤这类行为用小型临时包钉，
 * 免得整组用例被 12 MB 的包绑死。
 */
class ArtifactStoreTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Path REAL = net.siniplise.noriosbackend.TestFixtures.worldPack().orElse(null);

    @Test
    @DisplayName("真实包：四类工件 + 浏览器页都能按类型取到（数量与包里一致）")
    void realPackCounts() {
        Assumptions.assumeTrue(REAL != null, net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        WorldPack pack = new WorldPack(REAL);
        Assumptions.assumeTrue(pack.loaded(), "世界包没读到：" + REAL);
        ArtifactStore store = ArtifactStore.from(pack, "w-1");

        assertThat(store.worldId()).isEqualTo("w-1");
        assertThat(store.size("mail")).isGreaterThanOrEqualTo(15);
        assertThat(store.size("file")).isGreaterThanOrEqualTo(49);   // 包内 46 + VaultFiles 补 3 条
        assertThat(store.size("signal_thread")).isGreaterThanOrEqualTo(6);
        assertThat(store.size("signal_message")).isGreaterThanOrEqualTo(36);
        assertThat(store.size("browser_page")).isGreaterThanOrEqualTo(359);
        assertThat(store.size("app")).isZero();          // 真实包确实没有 app 工件
        assertThat(store.size("nope")).isZero();

        JsonNode mail = store.fetch("mail", "mail.advisory");
        assertThat(mail).isNotNull();
        assertThat(mail.path("data").path("body_md").asString()).isNotEmpty();
        assertThat(mail.path("surfacedAt").isNumber()).isTrue();

        // 浏览器页：类型靠数组名推出来，data.url/body_html 完整
        JsonNode page = store.fetch("browser_page", "https://beneath-all-seas.net/");
        assertThat(page).isNotNull();
        assertThat(page.path("type").asString()).isEqualTo("browser_page");
        assertThat(page.path("data").path("body_html").asString()).isNotEmpty();
        assertThat(page.has("_lookup")).isFalse();
    }

    @Test
    @DisplayName("真实包：彩蛋页 /verify 与 B 站视频页按 URL 查得到")
    void realPackEasterEggPages() {
        Assumptions.assumeTrue(REAL != null, net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        WorldPack pack = new WorldPack(REAL);
        Assumptions.assumeTrue(pack.loaded(), "世界包没读到：" + REAL);
        ArtifactStore store = ArtifactStore.from(pack, "w-1");

        JsonNode verify = store.fetch("browser_page", "https://futurum-prize.verify-now.com/verify");
        assertThat(verify).isNotNull();
        assertThat(verify.path("data").path("body_html").asString()).contains("window.arcade.navigate");

        JsonNode video = store.fetch("browser_page", "https://www.bilibili.com/video/BV1GJ411x7h7");
        assertThat(video).isNotNull();
        assertThat(video.path("data").path("title").asString()).isEqualTo("你 被 骗 了");
        assertThat(video.path("data").path("body_html").asString()).contains("/egg/never-gonna-give-you-up.mp4");
    }

    @Test
    @DisplayName("真实包：concord 后台 /admin 14 页按 URL 查得到（Q95）")
    void realPackConcordAdminPages() {
        Assumptions.assumeTrue(REAL != null, net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        WorldPack pack = new WorldPack(REAL);
        Assumptions.assumeTrue(pack.loaded(), "世界包没读到：" + REAL);
        ArtifactStore store = ArtifactStore.from(pack, "w-1");

        JsonNode dash = store.fetch("browser_page", "https://concord-clinic.med/admin");
        assertThat(dash).isNotNull();
        assertThat(dash.path("data").path("body_html").asString()).contains("仪表盘");
        JsonNode posts = store.fetch("browser_page", "https://concord-clinic.med/admin/posts");
        assertThat(posts).isNotNull();
        JsonNode post = store.fetch("browser_page", "https://concord-clinic.med/admin/post/108");
        assertThat(post).isNotNull();
        assertThat(post.path("data").path("body_html").asString()).contains("八岁孩子的父亲");
        // 世界包原有的 concord 首页与登录页不受影响
        assertThat(store.fetch("browser_page", "https://concord-clinic.med/")).isNotNull();
        assertThat(store.fetch("browser_page", "https://concord-clinic.med/login")).isNotNull();
    }

    @Test
    @DisplayName("where 过滤：按 data 字段等值/数组命中，多键取与")
    void whereFilter(@TempDir Path dir) throws Exception {
        ArtifactStore store = ArtifactStore.from(new WorldPack(write(dir, """
                {"mail_artifacts":[
                  {"id":"m1","type":"mail","data":{"from":"a@x","tag":"urgent"}},
                  {"id":"m2","type":"mail","data":{"from":"b@x","tag":"chill"}}]}
                """)), "w", 0);

        assertThat(store.list("mail", MAPPER.readTree("{\"from\":\"a@x\"}"))).hasSize(1);
        assertThat(store.list("mail", MAPPER.readTree("{\"tag\":[\"chill\",\"other\"]}"))).hasSize(1);
        assertThat(store.list("mail", MAPPER.readTree("{\"from\":\"a@x\",\"tag\":\"chill\"}"))).isEmpty();
        assertThat(store.list("mail", null)).hasSize(2);
    }

    @Test
    @DisplayName("容量上限：按包里顺序截断，不炸内存")
    void capacityCap(@TempDir Path dir) throws Exception {
        ArtifactStore store = ArtifactStore.from(new WorldPack(write(dir, """
                {"mail_artifacts":[
                  {"id":"m1","type":"mail","data":{}},
                  {"id":"m2","type":"mail","data":{}},
                  {"id":"m3","type":"mail","data":{}}]}
                """)), "w", 2);

        List<JsonNode> list = store.list("mail", null);
        assertThat(list).hasSize(2);
        assertThat(list.get(0).path("id").asString()).isEqualTo("m1");
        assertThat(store.fetch("mail", "m3")).isNull();   // 被截掉的也查不到，口径一致
    }

    @Test
    @DisplayName("空包：所有查询都安全返回空，不抛")
    void emptyStoreIsSafe() {
        ArtifactStore store = ArtifactStore.empty("w");
        assertThat(store.list("mail", null)).isEmpty();
        assertThat(store.fetch("mail", "m1")).isNull();
        assertThat(ArtifactStore.from(null, "w").size("mail")).isZero();
    }

    @Test
    @DisplayName("G20：aliases 登记成查找键；http/https 换协议命中同一页")
    void browserPageAliasesAndSchemeSwap(@TempDir Path dir) throws Exception {
        ArtifactStore store = ArtifactStore.from(new WorldPack(write(dir, """
                {"browser_pages":[
                  {"key":"http://cloud.example/drive/folders/f1",
                   "aliases":["http://cloud.example/drive/folders/f1","https://cloud.example/drive/folders/f1"],
                   "id":"page.drive","data":{"url":"http://cloud.example/drive/folders/f1",
                            "title":"Drive","body_html":"<a href='/file/d/x1/view'>f</a>"}},
                  {"key":"https://cloud.example/file/d/x1/view",
                   "aliases":["https://cloud.example/file/d/x1/view"],
                   "id":"page.file","data":{"url":"https://cloud.example/file/d/x1/view",
                            "title":"PDF","body_html":"<p>pdf</p>"}}]}
                """)), "w");

        // aliases 里的 https 写法也要能命中
        assertThat(store.fetch("browser_page", "https://cloud.example/drive/folders/f1"))
                .isNotNull();
        // 用户从 http 页点进 file 页：包里的 file 页只登记了 https，必须换协议才算命中
        JsonNode viaHttp = store.fetch("browser_page", "http://cloud.example/file/d/x1/view");
        assertThat(viaHttp).isNotNull();
        assertThat(viaHttp.path("id").asString()).isEqualTo("page.file");
        // 内部字段不进通道
        assertThat(viaHttp.has("_aliases")).isFalse();
        assertThat(viaHttp.has("_lookup")).isFalse();
    }

    @Test
    @DisplayName("G20 真实包：弗图姆云 http 链接能命中只登记 https 的 file 页")
    void realPackFuturumFilePageByHttp() {
        Assumptions.assumeTrue(REAL != null, net.siniplise.noriosbackend.TestFixtures.howToFix("live_world_pack.json"));
        WorldPack pack = new WorldPack(REAL);
        Assumptions.assumeTrue(pack.loaded(), "世界包没读到：" + REAL);
        ArtifactStore store = ArtifactStore.from(pack, "w-1");

        JsonNode viaHttps = store.fetch("browser_page",
                "https://[2001:db8:f7c0::1a]/file/d/1m4Pb8wYtC3zRnQe/view");
        assertThat(viaHttps).as("包里登记的 https 键本身要能命中").isNotNull();
        JsonNode viaHttp = store.fetch("browser_page",
                "http://[2001:db8:f7c0::1a]/file/d/1m4Pb8wYtC3zRnQe/view");
        assertThat(viaHttp).as("http 写法换协议后命中同一页").isNotNull();
        assertThat(viaHttp.path("id").asString()).isEqualTo(viaHttps.path("id").asString());
    }

    @Test
    @DisplayName("G18：世界包没有的弗图姆云两份 PDF 与宇宙真相.txt 作为补丁工件注入")
    void vaultFilesAreInjected(@TempDir Path dir) throws Exception {
        ArtifactStore store = ArtifactStore.from(new WorldPack(write(dir, """
                {"file_artifacts":[
                  {"id":"file.note","type":"file","data":{"display_path":"文稿/note.txt","folder":"文稿"}}]}
                """)), "w");

        assertThat(store.size("file")).isEqualTo(4); // 包里 1 条 + 补 3 条
        JsonNode siEval = store.fetch("file", "file.futurum_si_eval");
        assertThat(siEval).isNotNull();
        assertThat(siEval.path("data").path("display_path").asString())
                .isEqualTo("下载/FT-SI-EVAL 流形研究所收购评估.pdf");
        assertThat(siEval.path("data").path("binary_asset_path").asString())
                .isEqualTo("/webAssets/docs/futurum-si-eval.pdf");
        assertThat(siEval.path("data").path("size_bytes").asInt()).isEqualTo(233490);
        assertThat(siEval.path("data").path("download_fact").asString())
                .isEqualTo("futurum.doc1.downloaded");
        assertThat(siEval.path("surfacedAt").asLong()).isZero();

        JsonNode unk = store.fetch("file", "file.futurum_unk");
        assertThat(unk).isNotNull();
        assertThat(unk.path("data").path("binary_asset_path").asString())
                .isEqualTo("/webAssets/docs/futurum-aleph-unk.pdf");
        assertThat(unk.path("data").path("size_bytes").asInt()).isEqualTo(555478);
        assertThat(unk.path("data").path("download_fact").asString())
                .isEqualTo("futurum.doc3.downloaded");

        JsonNode truth = store.fetch("file", "file.cult_truth");
        assertThat(truth).isNotNull();
        assertThat(truth.path("data").path("body_md").asString()).startsWith("# 宇宙真相");
        assertThat(truth.path("data").path("read_fact").asString()).isEqualTo("arg.cult_truth");
        assertThat(truth.path("data").path("download_fact").asString()).isEqualTo("cult.unpacked");
    }

    @Test
    @DisplayName("G18：世界包自带同 id 工件时不重复注入，以包为准")
    void vaultFilesDoNotDuplicatePackEntry(@TempDir Path dir) throws Exception {
        ArtifactStore store = ArtifactStore.from(new WorldPack(write(dir, """
                {"file_artifacts":[
                  {"id":"file.futurum_unk","type":"file",
                   "data":{"display_path":"下载/包里的版本.pdf","folder":"下载"}}]}
                """)), "w");

        assertThat(store.size("file")).isEqualTo(3); // 包里 1 条 + 补另 2 条
        assertThat(store.fetch("file", "file.futurum_unk").path("data")
                .path("display_path").asString()).isEqualTo("下载/包里的版本.pdf");
    }

    private static Path write(Path dir, String json) throws Exception {
        Path file = dir.resolve("pack.json");
        Files.writeString(file, json);
        return file;
    }
}
