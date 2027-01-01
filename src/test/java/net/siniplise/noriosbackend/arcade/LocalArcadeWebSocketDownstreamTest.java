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

/**
 * 【Q91】下行帧观察入口：退役旧 Node 代理后，{@code SessionRuntime.observeFrame}
 * 在生产代码里再也没有调用者。于是 {@code world_joined} / {@code cartridge_mounted} /
 * {@code runtime_transition} / {@code cartridge_unmounted} 全都不再被会话层看见：
 * 四枚超限手势剩三枚永不触发、换局收尾也不跑。
 *
 * <p>这里钉死出站单口 {@code deliver}：先喂会话观察者、再写进连接（旁路失败不影响发送）。
 */
class LocalArcadeWebSocketDownstreamTest {

    private static final String WORLD_JOINED = """
            {"type":"world_joined","worldId":"w1","world":{"worldId":"w1","mountedCartridges":[]}}
            """;
    private static final String MOUNT_CHESS = """
            {"type":"cartridge_mounted","worldId":"w1","cartridgeId":"chess"}
            """;
    /** 她（黑）的车吃掉玩家的后：GestureJudge 的 chess 判据命中。 */
    private static final String CHESS_TRANSITION = """
            {"type":"runtime_transition","worldId":"w1","cartridgeId":"chess",
             "transition":{"events":[
               {"type":"game_start","playerSide":"white","version":1,"index":0},
               {"type":"capture","by":"black","from":{"piece":"r","square":"h8"},
                "captured":{"piece":"q","square":"h1"},"version":2,"index":0}
             ],"patches":[]}}
            """;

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
    @DisplayName("Q91：出站帧先喂会话观察者，再交给连接写出")
    void deliverFeedsObserverAndStillWrites() throws Exception {
        Fixture fx = new Fixture();
        try {
            fx.runtime.acceptServerFact("qfr.installed").get(5, TimeUnit.SECONDS);
            LocalArcadeWebSocket ws = new LocalArcadeWebSocket(new CartridgeRegistry(), fx.runtime);
            List<String> written = new CopyOnWriteArrayList<>();

            ws.deliver(WORLD_JOINED, written::add);
            ws.deliver(MOUNT_CHESS, written::add);
            assertThat(written).as("旁路观察不能吞掉帧").hasSize(2);
            var snapshot = fx.runtime.snapshot().get(5, TimeUnit.SECONDS);
            assertThat(snapshot.cartridge()).as("cartridge_mounted 必须被会话层看见").isEqualTo("chess");

            ws.deliver(CHESS_TRANSITION, written::add);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && fx.sent.stream().noneMatch(s -> s.contains("gesture.chess"))) {
                Thread.sleep(20);
            }
            assertThat(fx.sent)
                    .as("runtime_transition 要经观察者喂进手势判定，否则吃子手势永远不触发")
                    .anyMatch(s -> s.contains("gesture.chess"));
        } finally {
            fx.runtime.close();
        }
    }

    @Test
    @DisplayName("Q91：没有观察者（单测/未装配会话）时 deliver 照常写出")
    void deliverWithoutObserverStillWrites() {
        LocalArcadeWebSocket ws = new LocalArcadeWebSocket();
        List<String> written = new CopyOnWriteArrayList<>();

        ws.deliver(MOUNT_CHESS, written::add);

        assertThat(written).containsExactly(MOUNT_CHESS);
    }
}
