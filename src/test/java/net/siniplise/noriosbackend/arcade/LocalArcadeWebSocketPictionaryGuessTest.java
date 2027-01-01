package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 【Q90】你画我猜：旧 Node 的 picTick 用 {@code p.guesses} 记住本轮已猜过的词，重复的不再发；
 * Java 侧没有记录 → 观察里看不到「你已经猜错过」，且可能连猜同一个错词。引擎记了之后，
 * WS 层还要把重复的 {@code submitGuess} 拦下来（不提交、不刷屏）。
 */
class LocalArcadeWebSocketPictionaryGuessTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static ObjectNode guessCmd(String text) {
        ObjectNode c = MAPPER.createObjectNode();
        c.put("type", "submitGuess");
        c.put("atMs", 1_793_383_231_862L);
        c.put("text", text);
        return c;
    }

    @Test
    @DisplayName("Q90：本轮猜过的 submitGuess 被拦下（返回 null），新词与非 pictionary 原样放行")
    void duplicateGuessIsDropped() {
        ObjectNode state = MAPPER.createObjectNode();
        ObjectNode round = state.putObject("gameState").putObject("round");
        round.putArray("guesses").add("完全不沾边");
        CartridgeRuntime runtime = CartridgeRuntime.stateless("pictionary", state);

        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();

        ObjectNode wrong = guessCmd("完全不沾边");
        assertThat(ws.dropDuplicatePictionaryGuess("pictionary", runtime, wrong)).isNull();

        ObjectNode fresh = guessCmd("另一个词");
        assertThat(ws.dropDuplicatePictionaryGuess("pictionary", runtime, fresh)).isSameAs(fresh);
        assertThat(ws.dropDuplicatePictionaryGuess("codenames", runtime, wrong)).isSameAs(wrong);
    }
}
