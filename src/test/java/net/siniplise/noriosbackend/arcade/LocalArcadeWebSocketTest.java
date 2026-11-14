package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 本地 arcade 报文形状的回归钉子。
 *
 * <h2>为什么值得单独钉</h2>
 * 这些字段**没有编译期约束**：前端按自己的 schema 解析，字段名/护栏 id/版本号
 * 错一个的表现是"页面能开、但某块功能不动"（2026-11-15 已经踩过：dispatch_ack
 * 写成嵌套 ⇒ Zod 拒收 ⇒ 游戏窗加载失败）。
 *
 * <p>期望值全部来自 {@code golden/*}{@code /ws.jsonl} 的真实帧，不是文档转述：
 * <ul>
 *   <li>{@code manifold.web} 的 {@code visibilityFenceId="player"}，其余是 {@code "ui"}；</li>
 *   <li>{@code world_joined} 的 {@code state.variables} 里有 {@code playerChatCount} 与 {@code idle}；</li>
 *   <li>{@code pong.serverId="nori-local-arcade"}；</li>
 *   <li>{@code dispatch_ack} 是**扁平**的（{@code success/committed/headVersion/result} 在顶层）。</li>
 * </ul>
 *
 * <p>版本号只钉"三处一致"（world_joined / mounted / dispatch_ack 都是 1），
 * 不钉具体值 —— golden 里 0/0 与 1/1 都出现过，它是上游按世界单调递增的计数。
 */
class LocalArcadeWebSocketTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 从 world_joined 里取某个卡带的第一个 runtime；找不到返回 null。 */
    private static JsonNode runtimeOf(JsonNode worldJoined, String cartridgeId) {
        for (JsonNode mc : worldJoined.path("world").path("mountedCartridges")) {
            if (cartridgeId.equals(mc.path("cartridgeId").asString())) {
                return mc.path("runtimes").path(0);
            }
        }
        return null;
    }

    @Test
    @DisplayName("world_joined：卡带护栏/版本/state 与 golden 一致")
    void worldJoinedShape() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        JsonNode wj = ws.worldJoined("grant-1");

        assertThat(wj.path("type").asString()).isEqualTo("world_joined");
        assertThat(wj.path("world").path("worldId").asString()).isNotEmpty();
        assertThat(wj.path("session").path("isAdmin").asBoolean()).isTrue();
        assertThat(wj.path("session").path("mediaGrant").asString()).isEqualTo("grant-1");

        JsonNode manifold = runtimeOf(wj, "manifold.web");
        assertThat(manifold).isNotNull();
        assertThat(manifold.path("visibilityFenceId").asString()).isEqualTo("player");
        assertThat(manifold.path("headVersion").asInt()).isEqualTo(1);
        assertThat(manifold.path("visibleVersion").asInt()).isEqualTo(1);

        JsonNode state = manifold.path("state");
        assertThat(state.path("facts").isObject()).isTrue();
        assertThat(state.path("facts").isEmpty()).isTrue();
        JsonNode vars = state.path("variables");
        assertThat(vars.path("playerChatCount").asInt()).isZero();
        assertThat(vars.path("gameStats").path("cakeduel").isMissingNode()).isTrue();
        assertThat(vars.path("gameStats").path("chess").path("plays").asInt()).isZero();
        assertThat(vars.path("idle").path("gemPowerUnlocked").asBoolean()).isFalse();
        assertThat(vars.path("idle").path("heritagesUnlocked").isArray()).isTrue();
        assertThat(vars.path("chipScans").isArray()).isTrue();

        JsonNode chat = runtimeOf(wj, "chat");
        assertThat(chat).isNotNull();
        assertThat(chat.path("visibilityFenceId").asString()).isEqualTo("ui");
        assertThat(chat.path("headVersion").asInt()).isEqualTo(1);
        assertThat(chat.path("state").path("nextMessageId").asInt()).isEqualTo(1);
        assertThat(chat.path("state").path("turn").path("phase").asString()).isEqualTo("idle");
        assertThat(chat.path("state").path("presentationMode").asString()).isEqualTo("audio");
    }

    @Test
    @DisplayName("同一 handler 两次 world_joined 的 worldId 不变（重连不换世界）")
    void worldIdStable() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        String first = ws.worldJoined("a").path("world").path("worldId").asString();
        String second = ws.worldJoined("b").path("world").path("worldId").asString();
        assertThat(second).isEqualTo(first);
    }

    @Test
    @DisplayName("cartridge_mounted：transition 区分 already_mounted / created，并带对应护栏")
    void mountedMessageShape() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        ObjectNode state = MAPPER.createObjectNode();

        JsonNode ack = ws.mountedMsg("manifold.web", "req-1", state, "already_mounted", true);
        assertThat(ack.path("type").asString()).isEqualTo("cartridge_mounted_ack");
        assertThat(ack.path("requestId").asString()).isEqualTo("req-1");
        assertThat(ack.path("transition").asString()).isEqualTo("already_mounted");
        assertThat(ack.path("runtimes").path(0).path("visibilityFenceId").asString())
                .isEqualTo("player");

        JsonNode created = ws.mountedMsg("cakeduel", "req-2", state, "created", false);
        assertThat(created.path("type").asString()).isEqualTo("cartridge_mounted");
        assertThat(created.has("requestId")).isFalse();
        assertThat(created.path("transition").asString()).isEqualTo("created");
        assertThat(created.path("runtimes").path(0).path("visibilityFenceId").asString())
                .isEqualTo("ui");
    }

    @Test
    @DisplayName("dispatch_ack：扁平形状（顶层 success/committed/headVersion/result，没有 ack 子对象）")
    void dispatchAckIsFlat() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        ws.dispatchAck(MAPPER.readTree("""
                {"type":"dispatch","cartridgeId":"cakeduel","requestId":"r-1",
                 "cmd":{"type":"start"}}
                """), replies::add);

        assertThat(replies).hasSize(1);
        JsonNode ack = MAPPER.readTree(replies.get(0));
        assertThat(ack.path("type").asString()).isEqualTo("dispatch_ack");
        assertThat(ack.path("cartridgeId").asString()).isEqualTo("cakeduel");
        assertThat(ack.path("requestId").asString()).isEqualTo("r-1");
        // ★ 这就是 2026-11-15 踩的坑：写成 ack.success 会被客户端 Zod 拒收。
        assertThat(ack.has("ack")).isFalse();
        assertThat(ack.path("success").asBoolean()).isTrue();
        assertThat(ack.path("committed").asBoolean()).isFalse();
        assertThat(ack.path("headVersion").asInt()).isEqualTo(1);
        assertThat(ack.path("result").isObject()).isTrue();
        // committed:false 时 golden 不带 committedVersion；多带一个就与真实形状分叉。
        assertThat(ack.has("committedVersion")).isFalse();
    }

    @Test
    @DisplayName("pong：serverId 用契约里的名字")
    void pongShape() {
        JsonNode pong = LocalArcadeWebSocket.pong();
        assertThat(pong.path("type").asString()).isEqualTo("pong");
        assertThat(pong.path("serverId").asString()).isEqualTo("nori-local-arcade");
        assertThat(pong.path("now").asLong()).isPositive();
    }

    @Test
    @DisplayName("游戏卡带最小 state：cakeduel 有 settings.difficulty，未确认的卡带回 null")
    void gameInitialState() {
        JsonNode cakeduel = LocalArcadeWebSocket.initialStateFor("cakeduel");
        assertThat(cakeduel).isNotNull();
        assertThat(cakeduel.path("game").isNull()).isTrue();
        assertThat(cakeduel.path("settings").path("difficulty").asString()).isEqualTo("soldier");

        assertThat(LocalArcadeWebSocket.initialStateFor("pictionary")).isNull();
        assertThat(LocalArcadeWebSocket.initialStateFor("no-such-cartridge")).isNull();
    }

    @Test
    @DisplayName("护栏归属：manifold.web=player，其余=ui")
    void fenceIds() {
        assertThat(LocalArcadeWebSocket.fenceIdFor("manifold.web")).isEqualTo("player");
        assertThat(LocalArcadeWebSocket.fenceIdFor("chat")).isEqualTo("ui");
        assertThat(LocalArcadeWebSocket.fenceIdFor("cakeduel")).isEqualTo("ui");
    }
}
