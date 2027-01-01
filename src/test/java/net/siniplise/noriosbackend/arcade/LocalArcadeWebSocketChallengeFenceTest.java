package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Q93：蛋糕对决质疑揭示（challenge_made）不提前广播 visibility fence。
 *
 * <p>前端 CakeDuelController 的 head 过渡要等横幅 / 暂停 / 翻牌前奏播完，才把
 * prePresentedByVersion 登记好并自己发 advance_visibility_fence（见
 * NormalApp-Cn6agT0F.js 的 offHeadTransition / offViewTransition）。后端如果在
 * dispatch 后立刻广播 fence，view 过渡会在登记之前就触发 —— 取不到等待项，直接
 * syncState 到质疑之后的 state：牌被收回、结果直接显示、翻牌无牌可翻，界面像锁住，
 * 要 F5 才恢复。所以含 challenge_made 的提交只广播 runtime_transition，fence 交给
 * 客户端推。
 */
class LocalArcadeWebSocketChallengeFenceTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static CartridgeRuntime runtimeFor(LocalArcadeWebSocket ws, String cartridgeId) throws Exception {
        Field field = LocalArcadeWebSocket.class.getDeclaredField("mounted");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, CartridgeRuntime> mounted = (Map<String, CartridgeRuntime>) field.get(ws);
        return mounted.get(cartridgeId);
    }

    /** 挂载 + 开局（走真实 dispatch 链，version 0 → 1）。 */
    private static LocalArcadeWebSocket mountedAndStarted(List<String> replies, List<String> broadcasts) {
        // agentMode=off：不让她的自动回合在断言中间插帧；质疑这一轮由玩家发起。
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), null, null, "off");
        ws.outboxes.add(broadcasts::add);
        ws.mount(json("""
                {"type":"mount_cartridge","cartridgeId":"cakeduel","requestId":"m-1"}
                """), replies::add);
        ws.handleDispatch(json("""
                {"type":"dispatch","actor":"player","cartridgeId":"cakeduel",
                 "requestId":"d-1","expectedHeadVersion":0,
                 "cmd":{"type":"startGame","mode":"normal","difficulty":"wizard"}}
                """), replies::add);
        return ws;
    }

    /** 把局面摆到「她宣称 wizard 攻击（实际是三张 soldier）→ 轮到玩家质疑」。 */
    private static void stageProvableLie(LocalArcadeWebSocket ws) throws Exception {
        ObjectNode game = (ObjectNode) runtimeFor(ws, "cakeduel").state().get("game");
        ((ObjectNode) game.get("players").get(0)).set("hand", MAPPER.createArrayNode());
        ((ObjectNode) game.get("players").get(1)).set("hand", MAPPER.createArrayNode());
        game.put("phase", "block");
        game.put("attackerIndex", 1);
        ObjectNode attackingClaim = MAPPER.createObjectNode();
        attackingClaim.put("claim", "wizard");
        ArrayNode cardIds = attackingClaim.putArray("cardIds");
        cardIds.add(0); // soldier
        cardIds.add(1); // soldier
        cardIds.add(2); // soldier
        game.set("attackingClaim", attackingClaim);
        game.putNull("blockingClaim");
    }

    @Test
    @DisplayName("质疑揭示：只广播 runtime_transition，fence 等前端 head 过渡播完后自己推")
    void challengeRevealDoesNotAdvanceFenceEarly() throws Exception {
        List<String> replies = new ArrayList<>();
        List<String> broadcasts = new ArrayList<>();
        LocalArcadeWebSocket ws = mountedAndStarted(replies, broadcasts);
        assertThat(runtimeFor(ws, "cakeduel").headVersion()).isEqualTo(1);
        broadcastFenceCount(broadcasts); // 开局这一条仍然立即广播（对照组）
        broadcasts.clear();

        stageProvableLie(ws);
        ws.handleDispatch(json("""
                {"type":"dispatch","actor":"player","cartridgeId":"cakeduel",
                 "requestId":"d-2","expectedHeadVersion":1,
                 "cmd":{"type":"play","action":{"type":"challenge"}}}
                """), replies::add);

        JsonNode ack = json(replies.get(replies.size() - 1));
        assertThat(ack.path("type").asString()).isEqualTo("dispatch_ack");
        assertThat(ack.path("success").asBoolean()).isTrue();
        assertThat(ack.path("committed").asBoolean()).isTrue();
        assertThat(ack.path("headVersion").asLong()).isEqualTo(2);

        List<JsonNode> frames = broadcasts.stream().map(LocalArcadeWebSocketChallengeFenceTest::json).toList();
        JsonNode transition = frames.stream()
                .filter(f -> "runtime_transition".equals(f.path("type").asString()))
                .findFirst().orElseThrow();
        assertThat(transition.path("version").asLong()).isEqualTo(2);
        assertThat(hasChallengeEvent(transition.path("transition"))).isTrue();
        assertThat(frames.stream().anyMatch(f ->
                "visibility_fence_advanced".equals(f.path("type").asString())))
                .as("质疑揭示后不能提前广播 fence（否则前端 view 过渡抢在 pre-present 登记前）")
                .isFalse();

        // 服务端 visibleVersion 已经跟着 dispatch 推进（只是还没广播）；前端播完翻牌自己推 fence：
        assertThat(runtimeFor(ws, "cakeduel").visibleVersion()).isEqualTo(2);
        ws.handleFence(json("""
                {"type":"advance_visibility_fence","cartridgeId":"cakeduel",
                 "visibilityFenceId":"ui","version":2,"requestId":"f-2"}
                """), replies::add);
        JsonNode fenceAck = json(replies.get(replies.size() - 1));
        assertThat(fenceAck.path("type").asString()).isEqualTo("visibility_fence_advanced_ack");
        assertThat(fenceAck.path("visibleVersion").asLong()).isEqualTo(2);
        assertThat(fenceAck.path("headVersion").asLong()).isEqualTo(2);
        List<JsonNode> after = broadcasts.stream().map(LocalArcadeWebSocketChallengeFenceTest::json).toList();
        JsonNode fence = after.stream()
                .filter(f -> "visibility_fence_advanced".equals(f.path("type").asString()))
                .findFirst().orElseThrow();
        assertThat(fence.path("cartridgeId").asString()).isEqualTo("cakeduel");
        assertThat(fence.path("visibleVersion").asLong()).isEqualTo(2);
        assertThat(fence.path("headVersion").asLong()).isEqualTo(2);
    }

    @Test
    @DisplayName("普通提交（无 challenge_made）仍立刻广播 fence")
    void ordinaryCommitStillBroadcastsFenceImmediately() {
        List<String> replies = new ArrayList<>();
        List<String> broadcasts = new ArrayList<>();
        mountedAndStarted(replies, broadcasts);
        List<JsonNode> frames = broadcasts.stream().map(LocalArcadeWebSocketChallengeFenceTest::json).toList();
        JsonNode transition = frames.stream()
                .filter(f -> "runtime_transition".equals(f.path("type").asString()))
                .findFirst().orElseThrow();
        assertThat(transition.path("version").asLong()).isEqualTo(1);
        assertThat(hasChallengeEvent(transition.path("transition"))).isFalse();
        assertThat(broadcastFenceCount(broadcasts)).isEqualTo(1);
    }

    @Test
    @DisplayName("hasEvent：直挂事件与 engine 包装两种形状都认")
    void hasEventRecognizesBothShapes() {
        JsonNode direct = json("""
                {"events":[{"type":"challenge_made"},{"type":"x"}]}
                """);
        JsonNode wrapped = json("""
                {"events":[{"type":"engine","event":{"type":"challenge_made"}}]}
                """);
        JsonNode other = json("""
                {"events":[{"type":"engine","event":{"type":"claim_made"}}]}
                """);
        assertThat(LocalArcadeWebSocket.hasEvent(direct, "challenge_made")).isTrue();
        assertThat(LocalArcadeWebSocket.hasEvent(wrapped, "challenge_made")).isTrue();
        assertThat(LocalArcadeWebSocket.hasEvent(other, "challenge_made")).isFalse();
        assertThat(LocalArcadeWebSocket.hasEvent(null, "challenge_made")).isFalse();
    }

    private static boolean hasChallengeEvent(JsonNode transition) {
        return LocalArcadeWebSocket.hasEvent(transition, "challenge_made");
    }

    private static long broadcastFenceCount(List<String> broadcasts) {
        return broadcasts.stream().map(LocalArcadeWebSocketChallengeFenceTest::json)
                .filter(f -> "visibility_fence_advanced".equals(f.path("type").asString()))
                .count();
    }
}
