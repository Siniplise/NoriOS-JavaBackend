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
        assertThat(store.size("file")).isGreaterThanOrEqualTo(46);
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

    private static Path write(Path dir, String json) throws Exception {
        Path file = dir.resolve("pack.json");
        Files.writeString(file, json);
        return file;
    }
}
