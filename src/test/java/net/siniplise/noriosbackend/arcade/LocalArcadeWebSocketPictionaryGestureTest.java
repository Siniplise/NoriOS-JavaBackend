package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.gateway.UpstreamChannels;
import net.siniplise.noriosbackend.script.ScriptTable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 【Q88】四枚超限手势里的 {@code gesture.pictionary}：旧 Node 的 picTick 在她猜出「水母」时
 * 直接 {@code fireGesture('gesture.pictionary')}；Java 侧判据（{@code GestureRuntime.firePictionaryGuess}）
 * 一直没人调，于是这枚 fact 永不注入，四枚集不齐（{@code gestures_complete} 也永不补发）。
 *
 * <p>这两条钉死：会话层按「水母」注入、WS 层把她的 {@code submitGuess} 转给会话层。
 */
class LocalArcadeWebSocketPictionaryGestureTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final class Fixture {
        final UpstreamChannels channels = new UpstreamChannels();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final SessionRuntime runtime;

        Fixture() {
            channels.register(text -> {
                sent.add(text);
                return true;
            });
            runtime = new SessionRuntime("test", null, null, ScriptTable.empty(), null, null, channels);
        }
    }

    @Test
    @DisplayName("Q88：会话层——猜出「水母」注入 gesture.pictionary；别的词不注入")
    void sessionRuntimeInjectsPictionaryGestureOnJellyfish() throws Exception {
        Fixture fx = new Fixture();
        try {
            fx.runtime.acceptServerFact("qfr.installed").get(5, TimeUnit.SECONDS);
            fx.runtime.pictionaryGuessLanded("水母").get(5, TimeUnit.SECONDS);
            assertThat(fx.sent)
                    .as("猜出「水母」要注入 gesture.pictionary")
                    .anyMatch(s -> s.contains("\"gesture.pictionary\""));
            int before = fx.sent.size();
            fx.runtime.pictionaryGuessLanded("水母灯").get(5, TimeUnit.SECONDS);
            assertThat(fx.sent).as("判据是精确等于「水母」").hasSize(before);
        } finally {
            fx.runtime.close();
        }
    }

    @Test
    @DisplayName("Q88：WS 层——她的 submitGuess 落地后转到会话（接线不能断）")
    void webSocketForwardsAgentGuessToRuntime() throws Exception {
        Fixture fx = new Fixture();
        try {
            fx.runtime.acceptServerFact("qfr.installed").get(5, TimeUnit.SECONDS);
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), fx.runtime);
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", "submitGuess");
            cmd.put("text", "水母");

            ws.notePictionaryGuess("pictionary", cmd, new CartridgeRuntime.Commit(true, 2L, null, null));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && fx.sent.stream().noneMatch(s -> s.contains("\"gesture.pictionary\""))) {
                Thread.sleep(20);
            }
            assertThat(fx.sent)
                    .as("WS 层要把她的猜词转到会话层，否则这枚手势永远不触发")
                    .anyMatch(s -> s.contains("\"gesture.pictionary\""));
        } finally {
            fx.runtime.close();
        }
    }
}
