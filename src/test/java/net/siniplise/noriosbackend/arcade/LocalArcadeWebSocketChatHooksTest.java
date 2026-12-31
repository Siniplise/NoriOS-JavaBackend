package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Q72 的旁路钩子回归钉子：聊天 Pharos 口令、芯片回应路由、台词上屏气泡。
 *
 * <p>钉三件事：
 * <ul>
 *   <li><b>Pharos</b>：聊天里提到 Pharos/法罗斯才补记 `arg.seal_released`，要等一小段延迟，
 *       已有该 fact 或期间世界被重置就作废（老 Node `maybePharos` 的语义）。</li>
 *   <li><b>芯片</b>：`fixed_chat` 逐句进 chat 气泡并写一条 chip 记忆；
 *       `humanized_display` 走 `/nori-chip` 应答器；`gate.once` 只生效一次。</li>
 *   <li><b>气泡</b>：`pushGameLine` 提交 chat 卡带的 `agentMessage`，空文本不上、超 500 字截断。</li>
 * </ul>
 */
class LocalArcadeWebSocketChatHooksTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String CHIP_TABLE = """
            {
              "chip": {
                "nori:fixed": {
                  "display": "固定台词读数",
                  "fixed_chat": ["第一句固定台词", "第二句固定台词"],
                  "mood": ["happy", "sad"]
                },
                "nori:once": {
                  "display": "只读一次",
                  "gate": {"once": true},
                  "fixed_chat": ["只此一次"]
                },
                "nori:llm": {
                  "display": "读数原文",
                  "humanized_display": "给 LLM 的转述内容",
                  "memory": {"working": "扫了一个窗口"}
                }
              }
            }
            """;

    private static JsonNode chatRuntime(LocalArcadeWebSocket ws) {
        JsonNode wj = ws.worldJoined("grant-q72");
        for (JsonNode mounted : wj.path("world").path("mountedCartridges")) {
            if ("chat".equals(mounted.path("cartridgeId").asString())) {
                return mounted.path("runtimes").path(0);
            }
        }
        throw new AssertionError("chat cartridge not mounted");
    }

    private static List<JsonNode> agentLines(LocalArcadeWebSocket ws) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode line : chatRuntime(ws).path("state").path("lines")) {
            if ("agent".equals(line.path("sender").asString())) {
                out.add(line);
            }
        }
        return out;
    }

    private static void waitFor(BooleanSupplier condition, long budgetMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + budgetMs;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            Thread.sleep(5);
        }
    }

    private static LocalArcadeWebSocket wsWithChips(Path dir) throws Exception {
        Path file = dir.resolve("chip.json");
        Files.writeString(file, CHIP_TABLE);
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ws.attachChips(ChipCatalog.load(file));
        return ws;
    }

    private static String scanFrame(String appId, String contentKey, String requestId) {
        return """
                {"type":"event","channel":"manifold.chip.scan","cartridgeId":"manifold.web",
                 "requestId":"%s",
                 "payload":{"appId":"%s","windowType":"desktop","contentKey":"%s"}}
                """.formatted(requestId, appId, contentKey);
    }

    // ---------- Pharos ----------

    @Test
    @DisplayName("聊天里提 Pharos ⇒ 延迟到点补记 arg.seal_released；同一句只记一次")
    void pharosRecordsFactAfterDelay() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> facts = new CopyOnWriteArrayList<>();
        ws.setFactSink(facts::add);
        ws.setPharosDelayMs(30);

        ws.maybePharos("你能帮我查一下 Pharos 吗");
        ws.maybePharos("你能帮我查一下 Pharos 吗");

        waitFor(() -> facts.size() == 1, 2000);
        Thread.sleep(80);
        assertThat(facts).containsExactly("arg.seal_released");
    }

    @Test
    @DisplayName("没提 Pharos/法罗斯 ⇒ 什么都不记；中文口令「法罗斯」也算")
    void pharosOnlyOnKeyword() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> facts = new CopyOnWriteArrayList<>();
        ws.setFactSink(facts::add);
        ws.setPharosDelayMs(30);

        ws.maybePharos("今天天气不错");
        ws.maybePharos("");
        ws.maybePharos(null);
        Thread.sleep(120);
        assertThat(facts).isEmpty();

        ws.maybePharos("法罗斯到底是什么");
        waitFor(() -> facts.size() == 1, 2000);
        assertThat(facts).containsExactly("arg.seal_released");
    }

    @Test
    @DisplayName("已有 arg.seal_released、或排期期间换过世界 ⇒ 不补记")
    void pharosRespectsExistingFactAndWorldReset() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> facts = new CopyOnWriteArrayList<>();
        ws.setFactSink(facts::add);
        ws.setPharosDelayMs(30);

        ws.resetFacts(Set.of("arg.seal_released"));
        ws.maybePharos("Pharos 是什么");
        Thread.sleep(150);
        assertThat(facts).isEmpty();

        ws.setPharosDelayMs(120);
        ws.resetFacts(Set.of());
        ws.maybePharos("聊聊法罗斯");
        ws.resetFacts(Set.of("virus.cleared"));
        Thread.sleep(300);
        assertThat(facts).isEmpty();
    }

    // ---------- 台词上屏气泡 ----------

    @Test
    @DisplayName("pushGameLine ⇒ chat 卡带多一条 agent 气泡；空文本不上；超 500 字截断")
    void pushGameLineAddsAgentBubble() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();

        assertThat(ws.pushGameLine("   ")).isFalse();
        assertThat(ws.pushGameLine("你好呀")).isTrue();
        assertThat(ws.pushGameLine("超长".repeat(300))).isTrue();

        List<JsonNode> lines = agentLines(ws);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).path("sender").asString()).isEqualTo("agent");
        assertThat(lines.get(0).path("content").asString()).isEqualTo("你好呀");
        assertThat(lines.get(1).path("content").asString()).hasSize(500);
    }

    // ---------- 芯片回应路由 ----------

    @Test
    @DisplayName("芯片命中 fixed_chat ⇒ 读数照回、台词逐句进 chat 气泡、写一条 chip 记忆")
    void chipFixedChatSpeaksAndRemembers(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithChips(dir);
        List<LocalArcadeWebSocket.ChipMemory> memories = new ArrayList<>();
        ws.setChipMemorySink(memories::add);

        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scanFrame("nori", "fixed", "req-fixed-1")), out::add);

        assertThat(out).hasSize(1);
        JsonNode frame = MAPPER.readTree(out.get(0));
        assertThat(frame.path("requestId").asString()).isEqualTo("req-fixed-1");
        assertThat(frame.path("payload").path("kind").asString()).isEqualTo("readout");
        assertThat(frame.path("payload").path("text").asString()).isEqualTo("固定台词读数");

        List<JsonNode> lines = agentLines(ws);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).path("content").asString()).isEqualTo("第一句固定台词");
        assertThat(lines.get(1).path("content").asString()).isEqualTo("第二句固定台词");

        assertThat(memories).hasSize(1);
        assertThat(memories.get(0).beat()).isEqualTo("chip:fixed");
        assertThat(memories.get(0).emotion()).isEqualTo("happy");
        assertThat(memories.get(0).lines()).containsExactly("第一句固定台词", "第二句固定台词");
    }

    @Test
    @DisplayName("gate.once 的固定台词只触发一次：第二次既不接话也不回读数帧")
    void chipGateOnceOnlySpeaksOnce(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithChips(dir);

        List<String> first = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scanFrame("nori", "once", "req-once-1")), first::add);
        assertThat(first).hasSize(1);
        assertThat(agentLines(ws)).hasSize(1);

        List<String> second = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scanFrame("nori", "once", "req-once-2")), second::add);
        assertThat(second).isEmpty();
        assertThat(agentLines(ws)).hasSize(1);
    }

    @Test
    @DisplayName("芯片命中 humanized_display ⇒ 正文交 /nori-chip、回句上气泡")
    void chipHumanizedRoutesToAnswerer(@TempDir Path dir) throws Exception {
        LocalArcadeWebSocket ws = wsWithChips(dir);
        List<LocalArcadeWebSocket.ChipAsk> asks = new ArrayList<>();
        ws.setChipAnswerer(ask -> {
            asks.add(ask);
            return new LocalArcadeWebSocket.ChatReply("嗯，我看到了。", "happy");
        });

        List<String> out = new ArrayList<>();
        ws.handleEvent(MAPPER.readTree(scanFrame("nori", "llm", "req-llm-1")), out::add);

        assertThat(out).hasSize(1);
        assertThat(asks).hasSize(1);
        assertThat(asks.get(0).content()).isEqualTo("给 LLM 的转述内容");
        assertThat(asks.get(0).summary()).isEqualTo("扫了一个窗口");

        List<JsonNode> lines = agentLines(ws);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).path("content").asString()).isEqualTo("嗯，我看到了。");
    }

    // ---------- Q69：终端 nori.say ----------

    private static JsonNode noriSay(LocalArcadeWebSocket ws, String text) throws Exception {
        ObjectNode inner = MAPPER.createObjectNode();
        inner.put("text", text);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", "nori.say");
        payload.set("payload", inner);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.command.request");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", "req-nori-say");
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }

    @Test
    @DisplayName("nori.say ⇒ 台词进 chat 气泡，返回 spoken:true；空文本不发音")
    void noriSayPushesAgentBubble() throws Exception {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();

        JsonNode ok = noriSay(ws, "这个不行。根目录不能删。");
        assertThat(ok.path("ok").asBoolean()).isTrue();
        assertThat(ok.path("result").path("spoken").asBoolean()).isTrue();
        List<JsonNode> lines = agentLines(ws);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).path("content").asString()).isEqualTo("这个不行。根目录不能删。");

        JsonNode blank = noriSay(ws, "   ");
        assertThat(blank.path("ok").asBoolean()).isTrue();
        assertThat(blank.path("result").path("spoken").asBoolean()).isFalse();
        assertThat(agentLines(ws)).hasSize(1);
    }
}
