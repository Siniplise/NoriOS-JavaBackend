package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 质疑揭示静默闸门的判据（Q74）：引擎事件包在 {@code {type:"engine", event:{...}}} 里，
 * 前端 dF 是这么解包的；闸门若只认顶层类型，会永远等不到 challenge_made。
 */
class LocalArcadeWebSocketRevealGateTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode transition(String eventsJson) throws Exception {
        return MAPPER.readTree("{\"events\":" + eventsJson + "}");
    }

    @Test
    @DisplayName("引擎包装里的 challenge_made 也能认出来")
    void wrappedEvent() throws Exception {
        JsonNode t = transition("[{\"type\":\"engine\",\"event\":{\"type\":\"challenge_made\"}}]");
        assertThat(LocalArcadeWebSocket.hasEvent(t, "challenge_made")).isTrue();
        assertThat(LocalArcadeWebSocket.hasEvent(t, "claim_made")).isFalse();
    }

    @Test
    @DisplayName("顶层事件与非数组/空 transition 不误判")
    void plainEventAndEdgeCases() throws Exception {
        assertThat(LocalArcadeWebSocket.hasEvent(
                transition("[{\"type\":\"challenge_made\"}]"), "challenge_made")).isTrue();
        assertThat(LocalArcadeWebSocket.hasEvent(transition("[]"), "challenge_made")).isFalse();
        assertThat(LocalArcadeWebSocket.hasEvent(MAPPER.readTree("{}"), "challenge_made")).isFalse();
        assertThat(LocalArcadeWebSocket.hasEvent(null, "challenge_made")).isFalse();
    }

    @Test
    @DisplayName("教程态判定：只有森林寻宝的 tutorial 对象算教程；其它卡带/空值不算")
    void tutorialDetection() throws Exception {
        JsonNode tutorialState = MAPPER.readTree("{\"tutorial\":{\"step\":\"free_play\"}}");
        JsonNode nullTutorial = MAPPER.readTree("{\"tutorial\":null}");
        assertThat(LocalArcadeWebSocket.inCodenamesTutorial("codenames", tutorialState)).isTrue();
        assertThat(LocalArcadeWebSocket.inCodenamesTutorial("codenames", nullTutorial)).isFalse();
        assertThat(LocalArcadeWebSocket.inCodenamesTutorial("cakeduel", tutorialState)).isFalse();
        assertThat(LocalArcadeWebSocket.inCodenamesTutorial("codenames", null)).isFalse();
    }
}
