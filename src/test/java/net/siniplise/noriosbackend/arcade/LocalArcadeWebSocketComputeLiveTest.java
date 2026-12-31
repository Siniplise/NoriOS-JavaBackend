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
 * Q67 二次修（2026-12-31）：算力判定必须用**当前算力**（idle.sync 的 compute），
 * 不能用本局最高值 maxComputeThisRun —— 后者会从浏览器 localStorage 继承旧账号/旧局的高值
 * （算力只有 2 却弹《一些发现，关于算力上限》、新号误解锁 10 个归档文件）。
 */
class LocalArcadeWebSocketComputeLiveTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static Path writePack(Path dir) throws Exception {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode file = root.putArray("file_artifacts").addObject();
        file.put("id", "file.gate_a");
        file.put("type", "file");
        ObjectNode data = file.putObject("data");
        data.put("display_path", "RSRCH-COLD-VOL/gate-a.txt");
        data.put("mime", "text/plain");
        data.put("recover_when", "recover.gate_a");
        data.put("threshold", 1_000_000d);
        Path p = dir.resolve("pack.json");
        Files.writeString(p, MAPPER.writeValueAsString(root));
        return p;
    }

    /** 发 idle.sync 命令帧（只带 maxCompute / compute，和注入脚本补过字段后的前端帧同形）。 */
    private static JsonNode idleSync(LocalArcadeWebSocket ws, double maxCompute, Double compute) {
        ObjectNode fields = MAPPER.createObjectNode();
        fields.put("maxCompute", maxCompute);
        if (compute != null) {
            fields.put("compute", compute);
        }
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("command", "idle.sync");
        payload.set("payload", fields);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("channel", "manifold.command.request");
        frame.put("cartridgeId", "manifold.web");
        frame.put("requestId", "r-idle");
        frame.set("payload", payload);
        List<String> out = new ArrayList<>();
        ws.handleEvent(frame, out::add);
        assertThat(out).hasSize(1);
        return MAPPER.readTree(out.get(0)).path("payload");
    }

    private static Set<String> awaitFacts(SessionRuntime runtime, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        Set<String> facts = runtime.snapshot().get(3, TimeUnit.SECONDS).facts();
        while (!facts.contains(expected) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            facts = runtime.snapshot().get(3, TimeUnit.SECONDS).facts();
        }
        return facts;
    }

    /** 把会话事实灌进 runtime（WS 的 knownFacts 会跟着 facts 刷新对齐），再等它同步完。 */
    private static void seed(SessionRuntime runtime, String... facts) throws Exception {
        for (String f : facts) {
            runtime.acceptServerFact(f).get(5, TimeUnit.SECONDS);
        }
        Thread.sleep(200);
    }

    private static SessionRuntime newRuntime() {
        return new SessionRuntime("test");
    }

    @Test
    @DisplayName("当前算力 2、本局最高 1e25（localStorage 残留）⇒ 不解锁归档区、不补 compute.at_cap")
    void staleMaxComputeDoesNotTrigger(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = newRuntime();
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));
            seed(runtime, "qfr.installed", "compute.initialized");

            JsonNode ack = idleSync(ws, 1e25, 2d);
            assertThat(ack.path("ok").asBoolean()).isTrue();

            Thread.sleep(400);
            Set<String> facts = runtime.snapshot().get(3, TimeUnit.SECONDS).facts();
            assertThat(facts).doesNotContain("recover.gate_a");
            assertThat(facts).doesNotContain("compute.at_cap");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("当前算力真的到了 1e6 ⇒ 解锁归档区；到了 1e10（基础上限）⇒ 补 compute.at_cap")
    void liveComputeTriggers(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = newRuntime();
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));
            seed(runtime, "qfr.installed", "compute.initialized");

            idleSync(ws, 1e25, 1e6);
            Set<String> facts = awaitFacts(runtime, "recover.gate_a");
            assertThat(facts).contains("recover.gate_a");
            assertThat(facts).doesNotContain("compute.at_cap");

            idleSync(ws, 1e25, 1e10);
            facts = awaitFacts(runtime, "compute.at_cap");
            assertThat(facts).contains("compute.at_cap");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("resetFacts（换账号/读档）清掉算力：新账号不会沿用旧账号算力；旧客户端只报 maxCompute 也不触发")
    void resetFactsClearsCompute(@TempDir Path dir) throws Exception {
        SessionRuntime runtime = newRuntime();
        try {
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), runtime);
            ws.attachArtifacts(ArtifactStore.from(new WorldPack(writePack(dir)), "w"));
            seed(runtime, "qfr.installed", "compute.initialized");
            idleSync(ws, 1e25, 1e6);
            assertThat(awaitFacts(runtime, "recover.gate_a")).contains("recover.gate_a");
            assertThat(runtime.snapshot().get(3, TimeUnit.SECONDS).facts()).doesNotContain("compute.at_cap");

            ws.resetFacts(Set.of("qfr.installed", "compute.initialized"));
            // 旧客户端（没有 compute 字段）只报 maxCompute=1e25：不能拿它兜底判定
            idleSync(ws, 1e25, null);
            Thread.sleep(300);
            Set<String> facts = runtime.snapshot().get(3, TimeUnit.SECONDS).facts();
            assertThat(facts).doesNotContain("compute.at_cap");
        } finally {
            runtime.close();
        }
    }
}
