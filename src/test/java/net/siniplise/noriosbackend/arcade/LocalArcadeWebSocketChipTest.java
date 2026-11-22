package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 芯片通道（`manifold.chip.scan` / `manifold.chip.status`）的回归钉子。
 *
 * <p>钉三件事：
 * <ul>
 *   <li><b>命中</b>：补丁表里有读数 ⇒ 回 `{kind:"readout", text}`，且 requestId 原样带回
 *       （前端只认 `requestId === 自己那个` 的帧，少了就一路超时）。</li>
 *   <li><b>未命中</b>：没有这个键 / 只有骨架 / gate 未满足 ⇒ **一帧都不回**（前端走自己的
 *       `chip.scan_failed`），绝不伪造读数。</li>
 *   <li><b>status</b>：字段集合必须严格（`capacity/heat/coolEveryMs/serverNowMs`），
 *       前端 schema 是 `.strict()`，多一个键就抛 Zod 错。</li>
 * </ul>
 */
class LocalArcadeWebSocketChipTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String TABLE = """
            {
              "_readme": ["运行时只读 chip 表"],
              "chip": {
                "nori:self": {"display": "检测到主控实例；核心完整", "mood": "happy"},
                "browser:browser.beneath.root": {"display": "页;标题与正文一致"},
                "files:file.skeleton": {"_title": "只有骨架"}
              }
            }
            """;

    private static final String MINI_PACK = """
            {
              "world_id": "chip-world",
              "browser_pages": [
                {"key": "https://beneath-all-seas.net/", "id": "browser.beneath.root",
                 "data": {"url": "https://beneath-all-seas.net/", "title": "Beneath",
                          "body_html": "<h1>海</h1>"}}
              ]
            }
            """;

    private static LocalArcadeWebSocket wsWith(Path chipTable, boolean withPack) throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        if (chipTable != null) {
            ws.attachChips(ChipCatalog.load(chipTable));
        }
        if (withPack) {
            Path pack = chipTable.resolveSibling("pack.json");
            Files.writeString(pack, MINI_PACK);
            ws.attachArtifacts(new net.siniplise.noriosbackend.content.WorldPack(pack));
        }
        return ws;
    }

    private static Path table(Path dir) throws Exception {
        Path file = dir.resolve("chip.json");
        Files.writeString(file, TABLE);
        return file;
    }

    private static String scan(String appId, String contentKey) {
        return """
                {"type":"event","channel":"manifold.chip.scan","cartridgeId":"manifold.web",
                 "requestId":"req-1",
                 "payload":{"appId":"%s","windowType":"desktop","contentKey":"%s"}}
                """.formatted(appId, contentKey);
    }

    @Test
    @DisplayName("命中 nori:self ⇒ readout + 原样 requestId + 文本就是表里的 display")
    void scanHit(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWith(table(dir), false);
        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scan("nori", "nori:self")), out::add);

        assertThat(out).hasSize(1);
        JsonNode frame = MAPPER.readTree(out.get(0));
        assertThat(frame.path("type").asString()).isEqualTo("event");
        assertThat(frame.path("channel").asString()).isEqualTo("manifold.chip.scan.result");
        assertThat(frame.path("cartridgeId").asString()).isEqualTo("manifold.web");
        assertThat(frame.path("requestId").asString()).isEqualTo("req-1");
        assertThat(frame.path("payload").path("kind").asString()).isEqualTo("readout");
        assertThat(frame.path("payload").path("text").asString())
                .isEqualTo("检测到主控实例；核心完整");
        // 回包只有 kind/text（4174 的形状），别加 contentKey/mood。
        assertThat(frame.path("payload").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("浏览器：page:<URL> 用世界包的 pageId 做备用键")
    void scanBrowserPageId(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWith(table(dir), true);
        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scan("browser", "page:https://beneath-all-seas.net/")), out::add);

        assertThat(out).hasSize(1);
        assertThat(MAPPER.readTree(out.get(0)).path("payload").path("text").asString())
                .isEqualTo("页;标题与正文一致");
    }

    @Test
    @DisplayName("未命中 / 只有骨架 / gate 未满足 ⇒ 一帧都不回（前端自己报扫描失败）")
    void scanMiss(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWith(table(dir), false);

        List<String> unknown = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scan("browser", "page:https://nope.example/")), unknown::add);
        assertThat(unknown).isEmpty();

        List<String> skeleton = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scan("files", "file:file.skeleton")), skeleton::add);
        assertThat(skeleton).isEmpty();

        // 表还没挂（空表）：任何扫描都不接管。
        LocalArcadeWebSocket bare = wsWith(null, false);
        List<String> none = new ArrayList<>();
        bare.handleEvent(MAPPER.readTree(scan("nori", "nori:self")), none::add);
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("畸形帧（缺字段 / payload 不是对象 / 根本是 null）不抛异常也不回帧")
    void scanMalformed(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWith(table(dir), false);

        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree("""
                {"type":"event","channel":"manifold.chip.scan","requestId":"r",
                 "payload":{"appId":"nori","windowType":"desktop"}}
                """), out::add);
        ws.handleEvent(MAPPER.readTree("""
                {"type":"event","channel":"manifold.chip.scan","requestId":"r",
                 "payload":{"contentKey":"nori:self"}}
                """), out::add);
        ws.handleEvent(MAPPER.readTree("""
                {"type":"event","channel":"manifold.chip.scan","requestId":"r","payload":"nope"}
                """), out::add);
        ws.handleEvent(MAPPER.readTree("""
                {"type":"event","channel":"manifold.chip.scan","requestId":"r"}
                """), out::add);

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("status：字段集合严格（多一个前端就抛），heat 0 ⇒ 满格 5")
    void status(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWith(table(dir), false);
        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree("""
                {"type":"event","channel":"manifold.chip.status","cartridgeId":"manifold.web",
                 "requestId":"st-1","payload":{}}
                """), out::add);

        assertThat(out).hasSize(1);
        JsonNode frame = MAPPER.readTree(out.get(0));
        assertThat(frame.path("channel").asString()).isEqualTo("manifold.chip.status.result");
        assertThat(frame.path("requestId").asString()).isEqualTo("st-1");
        JsonNode payload = frame.path("payload");
        assertThat(payload.path("capacity").asInt()).isEqualTo(5);
        assertThat(payload.path("heat").asInt()).isZero();
        assertThat(payload.path("coolEveryMs").asLong()).isEqualTo(300_000L);
        assertThat(payload.path("serverNowMs").asLong()).isPositive();
        // 严格集合：不含 nextCoolAtMs（本地不扣充能，给了就是假倒计时）。
        List<String> fields = new ArrayList<>();
        payload.properties().forEach(e -> fields.add(e.getKey()));
        assertThat(fields).containsExactlyInAnyOrder(
                "capacity", "heat", "coolEveryMs", "serverNowMs");
    }
}
