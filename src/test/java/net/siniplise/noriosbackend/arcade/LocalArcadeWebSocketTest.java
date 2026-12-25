package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 本地 arcade 报文形状 + dispatch 执行链的回归钉子。
 *
 * <p>形状期望来自 {@code golden/20261031-035029/ws.jsonl} 的真实帧；
 * 执行链（版本、patch、广播、她的自动回合）的期望来自上游 reducer 的 parity 夹具
 * （见 {@link CakeduelFixtureReplayTest}）。
 */
class LocalArcadeWebSocketTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static JsonNode runtimeOf(JsonNode worldJoined, String cartridgeId) {
        for (JsonNode mounted : worldJoined.path("world").path("mountedCartridges")) {
            if (cartridgeId.equals(mounted.path("cartridgeId").asString())) {
                return mounted.path("runtimes").path(0);
            }
        }
        return null;
    }

    @Test
    @DisplayName("world_joined：卡带护栏/初始版本/state 与 golden 一致")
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
        // 新世界的版本从 0 起（golden 首轮 world_joined 就是 0/0）
        assertThat(manifold.path("headVersion").asLong()).isZero();
        assertThat(manifold.path("visibleVersion").asLong()).isZero();
        JsonNode variables = manifold.path("state").path("variables");
        assertThat(variables.path("playerChatCount").asInt()).isZero();
        assertThat(variables.path("idle").path("gemPowerUnlocked").asBoolean()).isFalse();
        assertThat(variables.path("chipScans").isArray()).isTrue();

        JsonNode chat = runtimeOf(wj, "chat");
        assertThat(chat.path("visibilityFenceId").asString()).isEqualTo("ui");
        assertThat(chat.path("state").path("turn").path("phase").asString()).isEqualTo("idle");
        assertThat(chat.path("state").path("presentationMode").asString()).isEqualTo("audio");
    }

    @Test
    @DisplayName("挂载 + startGame：ack 扁平、版本从 0→1、transition 广播")
    void startGameDispatchExecutes() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        List<String> broadcasts = new ArrayList<>();
        ws.outboxes.add(broadcasts::add);

        ws.mount(json("""
                {"type":"mount_cartridge","cartridgeId":"cakeduel","requestId":"m-1"}
                """), replies::add);
        JsonNode mounted = json(replies.get(replies.size() - 1));
        assertThat(mounted.path("type").asString()).isEqualTo("cartridge_mounted_ack");
        assertThat(mounted.path("requestId").asString()).isEqualTo("m-1");
        assertThat(mounted.path("transition").asString()).isEqualTo("created");
        assertThat(mounted.path("runtimes").path(0).path("headVersion").asLong()).isZero();
        assertThat(mounted.path("runtimes").path(0).path("state").path("game").isNull()).isTrue();

        ws.handleDispatch(json("""
                {"type":"dispatch","actor":"player","cartridgeId":"cakeduel",
                 "requestId":"d-1","expectedHeadVersion":0,
                 "cmd":{"type":"startGame","mode":"normal","difficulty":"soldier"}}
                """), replies::add);

        JsonNode ack = json(replies.get(replies.size() - 1));
        assertThat(ack.path("type").asString()).isEqualTo("dispatch_ack");
        assertThat(ack.path("requestId").asString()).isEqualTo("d-1");
        // ★ 扁平 ack：success 在顶层（HANDOFF §10①）
        assertThat(ack.has("ack")).isFalse();
        assertThat(ack.path("success").asBoolean()).isTrue();
        assertThat(ack.path("committed").asBoolean()).isTrue();
        assertThat(ack.path("headVersion").asLong()).isEqualTo(1);
        assertThat(ack.path("committedVersion").asLong()).isEqualTo(1);
        assertThat(ack.path("result").path("success").asBoolean()).isTrue();

        // 广播里应先有 runtime_transition（version 1，patches /config,/game,/settings），
        // 再有 visibility_fence_advanced。
        List<JsonNode> frames = broadcasts.stream().map(LocalArcadeWebSocketTest::json).toList();
        JsonNode transition = frames.stream()
                .filter(f -> "runtime_transition".equals(f.path("type").asString()))
                .findFirst().orElseThrow();
        assertThat(transition.path("version").asLong()).isEqualTo(1);
        assertThat(transition.path("transition").path("actor").asString()).isEqualTo("player");
        assertThat(transition.path("transition").path("patches").size()).isEqualTo(3);
        assertThat(frames.stream().anyMatch(f ->
                "visibility_fence_advanced".equals(f.path("type").asString()))).isTrue();

        // 世界快照里的 cakeduel 已经开局
        JsonNode runtime = runtimeOf(ws.worldJoined("g"), "cakeduel");
        assertThat(runtime.path("headVersion").asLong()).isEqualTo(1);
        assertThat(runtime.path("state").path("game").path("phase").asString()).isEqualTo("attack");
        assertThat(runtime.path("state").path("game").path("deck").size()).isEqualTo(12);
    }

    @Test
    @DisplayName("expectedHeadVersion 对不上：version_mismatch + 回当前快照，不执行")
    void versionMismatchRejected() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        ws.mount(json("""
                {"type":"mount_cartridge","cartridgeId":"cakeduel","requestId":"m-1"}
                """), replies::add);
        ws.handleDispatch(json("""
                {"type":"dispatch","actor":"player","cartridgeId":"cakeduel",
                 "requestId":"d-9","expectedHeadVersion":99,
                 "cmd":{"type":"startGame","mode":"normal","difficulty":"soldier"}}
                """), replies::add);
        JsonNode ack = json(replies.get(replies.size() - 1));
        assertThat(ack.path("success").asBoolean()).isFalse();
        assertThat(ack.path("errorCode").asString()).isEqualTo("version_mismatch");
        assertThat(ack.path("headVersion").asLong()).isZero();
        assertThat(ack.path("runtimes").path(0).path("state").path("game").isNull()).isTrue();
        // 没执行 ⇒ 仍是未开局
        JsonNode runtime = runtimeOf(ws.worldJoined("g"), "cakeduel");
        assertThat(runtime.path("state").path("game").isNull()).isTrue();
    }

    @Test
    @DisplayName("advance_visibility_fence：回 fence_advanced + ack，版本只前进到 head")
    void advanceFence() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        ws.mount(json("""
                {"type":"mount_cartridge","cartridgeId":"cakeduel","requestId":"m-1"}
                """), replies::add);
        ws.handleFence(json("""
                {"type":"advance_visibility_fence","cartridgeId":"cakeduel",
                 "visibilityFenceId":"ui","version":5,"requestId":"f-1"}
                """), replies::add);
        JsonNode ack = json(replies.get(replies.size() - 1));
        assertThat(ack.path("type").asString()).isEqualTo("visibility_fence_advanced_ack");
        assertThat(ack.path("requestId").asString()).isEqualTo("f-1");
        // head 还是 0 ⇒ 可见版本不能越过 head
        assertThat(ack.path("visibleVersion").asLong()).isZero();
        assertThat(ack.path("headVersion").asLong()).isZero();
    }

    @Test
    @DisplayName("没有状态机的卡带（chat）：dispatch 一律 committed:false，不伪造执行")
    void statelessCartridgeDoesNotFakeExecution() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        ws.handleDispatch(json("""
                {"type":"dispatch","actor":"player","cartridgeId":"chat",
                 "requestId":"c-1","expectedHeadVersion":0,
                 "cmd":{"type":"setPresentationMode","presentationMode":"audio"}}
                """), replies::add);
        JsonNode ack = json(replies.get(replies.size() - 1));
        assertThat(ack.path("success").asBoolean()).isTrue();
        assertThat(ack.path("committed").asBoolean()).isFalse();
        assertThat(ack.path("headVersion").asLong()).isZero();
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
    @DisplayName("reset_my_web_world：未登录回 error(unauthenticated)，不假装重置成功")
    void resetWorldWithoutLoginIsRejected() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> replies = new ArrayList<>();
        ws.dispatch("""
                {"type":"reset_my_web_world"}
                """, "grant-1", replies::add);

        JsonNode err = json(replies.get(0));
        assertThat(err.path("type").asString()).isEqualTo("error");
        assertThat(err.path("code").asString()).isEqualTo("unauthenticated");
        assertThat(err.path("worldId").asString()).isNotEmpty();
    }

    @Test
    @DisplayName("护栏归属：manifold.web=player，其余=ui")
    void fenceIds() {
        assertThat(LocalArcadeWebSocket.fenceIdFor("manifold.web")).isEqualTo("player");
        assertThat(LocalArcadeWebSocket.fenceIdFor("chat")).isEqualTo("ui");
        assertThat(LocalArcadeWebSocket.fenceIdFor("cakeduel")).isEqualTo("ui");
    }
}
