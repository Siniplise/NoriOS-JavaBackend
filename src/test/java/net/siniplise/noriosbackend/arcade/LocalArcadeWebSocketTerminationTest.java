package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * 本地 WS 连接「何时结束」的语义（{@link LocalArcadeWebSocket#firstTermination}）。
 *
 * <h2>为什么单独钉这一条</h2>
 * 这里写错不会报错、不会崩，只会表现成**用户必须 F5**：
 * 一端关掉自己那侧，另一端却一直挂着；而客户端重连逻辑的第一句是
 * "transport 是 open 就 return" ⇒ 它永远不重连 ⇒ 界面冻结在最后一帧。
 *
 * <p>2026-11-15 真机就是这个问题：代码写的是 `Mono.when(down, up)`
 * （等两个都完成），而注释写的是"任一方向结束就收整条连接"——**写反了**。
 * 这种"注释对、代码错"的地方最难靠读代码发现，必须用行为钉住。
 *
 * <p>原测试在 gateway 包、针对已退役的反代；反代退役后改为直接钉本地实现
 * （逻辑同一份，现在就是 {@link LocalArcadeWebSocket#firstTermination(Mono, Mono)}）。
 */
class LocalArcadeWebSocketTerminationTest {

    /** 给足余量：正常的组合是立刻完成，不该等这么久。 */
    private static final Duration SHORT = Duration.ofMillis(500);

    @Test
    @DisplayName("★★ 下行先结束、上行永不结束 ⇒ 整体必须结束（这就是 F5 那个 bug）")
    void completesWhenDownstreamEnds() {
        Mono<Void> down = Mono.empty();          // 上游关掉了自己那侧
        Mono<Void> up = Mono.never();            // 浏览器这侧不会再发东西

        // ★ 判据是"能不能在 SHORT 内结束"。用 Mono.when 的实现会一直挂到这里超时。
        assertThat(LocalArcadeWebSocket.firstTermination(down, up).block(SHORT))
                .as("down 结束后必须立刻收整条连接")
                .isNull();
    }

    @Test
    @DisplayName("★★ 上行先结束、下行永不结束 ⇒ 整体也必须结束（对称的那个方向）")
    void completesWhenUpstreamEnds() {
        Mono<Void> down = Mono.never();
        Mono<Void> up = Mono.empty();

        assertThat(LocalArcadeWebSocket.firstTermination(down, up).block(SHORT))
                .as("up 结束后必须立刻收整条连接")
                .isNull();
    }

    @Test
    @DisplayName("★ 错误要照原样抛回去（不能当成'正常结束'吞掉）")
    void propagatesError() {
        // 为什么单独测：用 merge(...).materialize().next() 的简化写法会把错误
        // 变成一个普通数据项 ⇒ onErrorResume 收不到 ⇒ 日志里再也没有"连上游失败"。
        IllegalStateException boom = new IllegalStateException("上游炸了");
        Mono<Void> down = Mono.error(boom);
        Mono<Void> up = Mono.never();

        assertThatThrownBy(() -> LocalArcadeWebSocket.firstTermination(down, up).block(SHORT))
                .as("错误必须能被外层 onErrorResume 看到")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("上游炸了");
    }

    @Test
    @DisplayName("★ 另一方向要被取消（不留半开的连接）")
    void cancelsTheOtherSide() throws Exception {
        AtomicBoolean upCancelled = new AtomicBoolean(false);
        Mono<Void> down = Mono.empty();
        Mono<Void> up = Mono.<Void>never().doOnCancel(() -> upCancelled.set(true));

        LocalArcadeWebSocket.firstTermination(down, up).block(SHORT);

        // 取消可能是异步送达的（netty 那条链上尤甚），给它一点时间再判。
        // 用轮询而不是固定 sleep：正常情况几毫秒内就能看到，慢的时候也不必空等。
        for (int i = 0; i < 50 && !upCancelled.get(); i++) {
            Thread.sleep(10);
        }
        assertThat(upCancelled)
                .as("整条连接收起时必须把另一方向也取消，否则 netty 那边会留着半开连接")
                .isTrue();
    }

    @Test
    @DisplayName("两边都完成 ⇒ 正常结束（不能因为只取第一个就丢异常/卡住）")
    void bothCompleteIsFine() {
        assertThat(LocalArcadeWebSocket.firstTermination(Mono.empty(), Mono.empty()).block(SHORT))
                .isNull();
    }
}
