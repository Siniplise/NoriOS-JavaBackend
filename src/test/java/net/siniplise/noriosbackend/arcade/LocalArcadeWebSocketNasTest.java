package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.content.ArtifactStore;
import net.siniplise.noriosbackend.content.WorldPack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 【G5】游戏内终端 ssh 剧情：寒月（韩越）家用 NAS 的 {@code nas.connect / nas.list / nas.read / nas.download}。
 *
 * <p>行为照旧 Node {@code nori_proxy.js handleNas}：
 * <ul>
 *   <li>只接受 NAS_HOSTS 里的主机，带端口/陌生主机回「连接被拒绝」；</li>
 *   <li>connect 成功补 {@code nas.connected} 事实；</li>
 *   <li>download 成功补 {@code download.hanyue_consent} 事实，文件进入下载目录，可提交省钱喵 → {@code dirt.hanyue_ssh}。</li>
 * </ul>
 */
class LocalArcadeWebSocketNasTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static Path writePack(Path dir) throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        var files = root.putArray("file_artifacts");
        var file = files.addObject();
        file.put("id", "file.hanyue_consent");
        file.put("type", "file");
        file.putObject("data")
                .put("display_path", "下载/deep-dive-consent-review.pdf")
                .put("mime", "application/pdf")
                .put("folder", "下载")
                .put("binary_asset_path", "/webAssets/nas/deep-dive-consent-review.pdf")
                .put("size_bytes", 99665);
        Path p = dir.resolve("pack.json");
        Files.writeString(p, MAPPER.writeValueAsString(root));
        return p;
    }

    /** 发一条 {@code manifold.command.request} 事件帧，回包 payload（{ok, result}）原样返回。 */
    private static JsonNode command(LocalArcadeWebSocket ws, String command, ObjectNode fields, String requestId)
            throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", command);
        payload.set("payload", fields == null ? MAPPER.createObjectNode() : fields);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.command.request");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", requestId);
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }

    /** 只关心 result 的业务层（前端 F() 读的也是这一层）。 */
    private static JsonNode result(LocalArcadeWebSocket ws, String command, ObjectNode fields, String requestId)
            throws Exception {
        JsonNode payload = command(ws, command, fields, requestId);
        assertThat(payload.path("ok").asBoolean()).as("外层回执应为 ok:true").isTrue();
        return payload.path("result");
    }

    private static JsonNode submitBounty(LocalArcadeWebSocket ws, ObjectNode payload, String requestId) throws Exception {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.bounty.submit");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", requestId);
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }

    private static List<String> fileIds(LocalArcadeWebSocket ws) {
        List<String> out = new ArrayList<>();
        ws.handleEvent(json("""
                {"type":"event","channel":"manifold.artifacts.request","cartridgeId":"manifold.web",
                 "requestId":"r-files","payload":{"artifactType":"file"}}
                """), out::add);
        List<String> ids = new ArrayList<>();
        for (JsonNode a : json(out.get(0)).path("payload").path("artifacts")) {
            ids.add(a.path("id").asString());
        }
        return ids;
    }

    private static JsonNode json(String s) {
        return MAPPER.readTree(s);
    }

    private static List<String> names(JsonNode entries) {
        List<String> out = new ArrayList<>();
        for (JsonNode e : entries) {
            out.add(e.path("name").asString() + ":" + e.path("kind").asString());
        }
        return out;
    }

    @Test
    @DisplayName("G5：nas.connect 接受 nas.hanyue.tech 与 198.51.100.74（含 user@ 与大小写），拒绝带端口与陌生主机")
    void connectAcceptsHostsAndRefusesPorts(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));

            JsonNode ok = result(ws, "nas.connect", MAPPER.createObjectNode().put("host", "nas.hanyue.tech"), "r-1");
            assertThat(ok.path("ok").asBoolean()).isTrue();
            assertThat(ok.path("motd").asString())
                    .contains("FT-HOMENAS 4.2.1")
                    .contains("仅限授权用户");

            for (String host : List.of("root@NAS.HANYUE.TECH", "198.51.100.74", "ft-homenas", "[2001:db8:f7c0::1a]")) {
                JsonNode r = result(ws, "nas.connect", MAPPER.createObjectNode().put("host", host), "r-ok");
                assertThat(r.path("ok").asBoolean()).as("主机 %s 应允许", host).isTrue();
            }

            // 带端口一律拒绝；陌生主机、空主机拒绝
            for (String bad : List.of("nas.hanyue.tech:443", "198.51.100.74:22", "198.51.100.74:3389",
                    "evil.example", "10.0.0.1", "")) {
                JsonNode r = result(ws, "nas.connect", MAPPER.createObjectNode().put("host", bad), "r-bad");
                assertThat(r.path("ok").asBoolean()).as("主机 %s 应被拒绝", bad).isFalse();
                assertThat(r.path("error").asString()).isEqualTo("连接被拒绝");
            }

            assertThat(runtime.snapshot().get(5, TimeUnit.SECONDS).facts()).contains("nas.connected");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G5：nas.list / nas.read 输出旧 Node 的目录与文本，错误文案逐字一致")
    void listAndReadMirrorOldNas(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));

        JsonNode root = result(ws, "nas.list", MAPPER.createObjectNode().put("path", "/"), "r-1");
        assertThat(root.path("ok").asBoolean()).isTrue();
        assertThat(names(root.path("entries"))).containsExactly("personal:dir", "work:dir", "README.txt:file");

        JsonNode work = result(ws, "nas.list", MAPPER.createObjectNode().put("path", "/work"), "r-2");
        assertThat(names(work.path("entries"))).containsExactly(
                "deep-dive-consent-review.pdf:file", "q3-forecast.xlsx:file", "standup-notes.txt:file");

        JsonNode personal = result(ws, "nas.list", MAPPER.createObjectNode().put("path", "/personal"), "r-3");
        assertThat(names(personal.path("entries"))).containsExactly(
                "photos:dir", "日记.md:file", "homenas-backup.log:file");

        // 缺省路径 = 根
        JsonNode implicit = result(ws, "nas.list", MAPPER.createObjectNode(), "r-4");
        assertThat(implicit.path("entries")).hasSize(3);

        JsonNode missing = result(ws, "nas.list", MAPPER.createObjectNode().put("path", "/nope"), "r-5");
        assertThat(missing.path("ok").asBoolean()).isFalse();
        assertThat(missing.path("error").asString()).isEqualTo("ls: /nope: No such file or directory");

        JsonNode readme = result(ws, "nas.read", MAPPER.createObjectNode().put("path", "/README.txt"), "r-6");
        assertThat(readme.path("ok").asBoolean()).isTrue();
        assertThat(readme.path("text").asString()).contains("work/ 是工作的东西").contains("又被安全主管骂了");

        JsonNode diary = result(ws, "nas.read", MAPPER.createObjectNode().put("path", "/personal/日记.md"), "r-7");
        assertThat(diary.path("text").asString()).contains("2026-07-31");

        JsonNode bin = result(ws, "nas.read",
                MAPPER.createObjectNode().put("path", "/work/deep-dive-consent-review.pdf"), "r-8");
        assertThat(bin.path("ok").asBoolean()).isFalse();
        assertThat(bin.path("error").asString())
                .isEqualTo("cat: /work/deep-dive-consent-review.pdf: binary file, 请用 download");

        JsonNode nofile = result(ws, "nas.read", MAPPER.createObjectNode().put("path", "/nope"), "r-9");
        assertThat(nofile.path("ok").asBoolean()).isFalse();
        assertThat(nofile.path("error").asString()).isEqualTo("cat: /nope: No such file or directory");
    }

    @Test
    @DisplayName("G5：nas.download → 记 download.hanyue_consent 事实、文件进下载目录、可提交省钱喵；设备忙/非二进制错误照旧")
    void downloadGrantsFactAndBountyWorks(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = new SessionRuntime("test");
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));

            // 下载前：下载目录里看不到
            assertThat(fileIds(ws)).doesNotContain("file.hanyue_consent");

            JsonNode ok = result(ws, "nas.download",
                    MAPPER.createObjectNode().put("path", "/work/deep-dive-consent-review.pdf"), "r-1");
            assertThat(ok.path("ok").asBoolean()).isTrue();
            assertThat(ok.path("filename").asString()).isEqualTo("deep-dive-consent-review.pdf");
            assertThat(ok.path("downloadFact").asString()).isEqualTo("download.hanyue_consent");
            assertThat(ok.path("already").asBoolean()).isFalse();

            var facts = runtime.snapshot().get(5, TimeUnit.SECONDS).facts();
            assertThat(facts).contains("download.hanyue_consent");
            ws.resetFacts(facts);

            // 下载后：文件进入下载目录（且随后按下载事实可见）
            assertThat(fileIds(ws)).contains("file.hanyue_consent");

            // 再下载一次：already=true
            JsonNode again = result(ws, "nas.download",
                    MAPPER.createObjectNode().put("path", "/work/deep-dive-consent-review.pdf"), "r-2");
            assertThat(again.path("ok").asBoolean()).isTrue();
            assertThat(again.path("already").asBoolean()).isTrue();

            // q3-forecast.xlsx：设备忙错误原样透传
            JsonNode busy = result(ws, "nas.download",
                    MAPPER.createObjectNode().put("path", "/work/q3-forecast.xlsx"), "r-3");
            assertThat(busy.path("ok").asBoolean()).isFalse();
            assertThat(busy.path("error").asString()).isEqualTo("错误：设备或资源忙: /work/q3-forecast.xlsx");

            // 非二进制文件不能下载
            JsonNode notBin = result(ws, "nas.download", MAPPER.createObjectNode().put("path", "/README.txt"), "r-4");
            assertThat(notBin.path("ok").asBoolean()).isFalse();
            assertThat(notBin.path("error").asString()).isEqualTo("找不到可下载的文件：/README.txt");
            JsonNode missing = result(ws, "nas.download", MAPPER.createObjectNode().put("path", "/nope.pdf"), "r-5");
            assertThat(missing.path("ok").asBoolean()).isFalse();
            assertThat(missing.path("error").asString()).isEqualTo("找不到可下载的文件：/nope.pdf");

            // 提交省钱喵：装扩展后提交 file.hanyue_consent → dirt.hanyue_ssh
            runtime.acceptServerFact("bounty.ext_installed").get(5, TimeUnit.SECONDS);
            ws.resetFacts(Set.of("bounty.ext_installed", "download.hanyue_consent"));
            JsonNode bounty = submitBounty(ws,
                    MAPPER.createObjectNode().put("fileId", "file.hanyue_consent"), "r-6");
            assertThat(bounty.path("ok").asBoolean()).isTrue();
            assertThat(bounty.path("fact").asString()).isEqualTo("dirt.hanyue_ssh");
            assertThat(runtime.snapshot().get(5, TimeUnit.SECONDS).facts()).contains("dirt.hanyue_ssh");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G6：换账号后上一个账号的下载记录不泄漏——新账号「下载」目录看不到没下载过的 deep-dive PDF")
    void downloadedFilesDoNotLeakAcrossAccounts(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));

        // 新账号（空 facts）：下载目录里还看不到
        ws.resetFacts(Set.of());
        assertThat(fileIds(ws)).doesNotContain("file.hanyue_consent");

        // 账号 A：ssh 下载 deep-dive（没有 observer，事实不落账，只走 downloadedFiles 记录）
        JsonNode ok = result(ws, "nas.download",
                MAPPER.createObjectNode().put("path", "/work/deep-dive-consent-review.pdf"), "r-1");
        assertThat(ok.path("ok").asBoolean()).isTrue();
        assertThat(fileIds(ws)).contains("file.hanyue_consent");

        // 换到账号 B：投影重置成空 facts，账号 A 的下载记录不能跟过来
        ws.resetFacts(Set.of());
        assertThat(fileIds(ws)).doesNotContain("file.hanyue_consent");

        // 账号 B 自己下载后正常出现
        JsonNode again = result(ws, "nas.download",
                MAPPER.createObjectNode().put("path", "/work/deep-dive-consent-review.pdf"), "r-2");
        assertThat(again.path("ok").asBoolean()).isTrue();
        assertThat(again.path("already").asBoolean()).isFalse();
        assertThat(fileIds(ws)).contains("file.hanyue_consent");
    }

    @Test
    @DisplayName("G5：NasSimulator 路径规范化与主机判定（旧 Node nasResolve 语义）")
    void simulatorPathAndHostRules() {
        assertThat(NasSimulator.resolve("")).isEqualTo("/");
        assertThat(NasSimulator.resolve(".")).isEqualTo("/");
        assertThat(NasSimulator.resolve("~")).isEqualTo("/");
        assertThat(NasSimulator.resolve("work/")).isEqualTo("/work");
        assertThat(NasSimulator.resolve("/work//standup-notes.txt")).isEqualTo("/work/standup-notes.txt");
        assertThat(NasSimulator.resolve("\\work\\standup-notes.txt")).isEqualTo("/work/standup-notes.txt");
        assertThat(NasSimulator.parent("/work/standup-notes.txt")).isEqualTo("/work");
        assertThat(NasSimulator.parent("/README.txt")).isEqualTo("/");
        assertThat(NasSimulator.base("/work/standup-notes.txt")).isEqualTo("standup-notes.txt");

        assertThat(NasSimulator.hostAllowed("nas.hanyue.tech")).isTrue();
        assertThat(NasSimulator.hostAllowed("198.51.100.74")).isTrue();
        assertThat(NasSimulator.hostAllowed("nas.hanyue.tech:22")).isFalse();
        assertThat(NasSimulator.hostAllowed("evil.example")).isFalse();
    }
}
