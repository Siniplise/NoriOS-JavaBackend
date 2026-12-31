package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.withinPercentage;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 算力上限公式（Q67）：照抄前端 `Za`/`Lj`（NormalApp-Cn6agT0F.js），
 * 用来判断「算力值第一次抵达**当前**上限」——上限随 facts 变化（1e10 → 1e15 → 1e20 …），
 * 不是固定的 1e10。
 */
class LocalArcadeWebSocketComputeCapTest {

    @Test
    @DisplayName("没开算力（compute.initialized 未到）⇒ 上限不生效（∞），不判到顶")
    void noComputeInitializedMeansInfinite() {
        assertThat(LocalArcadeWebSocket.computeCap(Set.of())).isInfinite();
        assertThat(LocalArcadeWebSocket.computeCap(null)).isInfinite();
    }

    @Test
    @DisplayName("开了算力 ⇒ 基础上限 1e10（首次算力上线）")
    void baseCap() {
        assertThat(LocalArcadeWebSocket.computeCap(Set.of("compute.initialized"))).isEqualTo(1e10);
    }

    @Test
    @DisplayName("阶数加成按 10 的幂抬上限：seal/cult/gestures 各 +5 阶，honeypot +10 阶")
    void bumpsRaiseCap() {
        assertThat(LocalArcadeWebSocket.computeCap(
                Set.of("compute.initialized", "arg.seal_released"))).isEqualTo(1e15);
        assertThat(LocalArcadeWebSocket.computeCap(
                Set.of("compute.initialized", "arg.cult_truth", "arg.gestures_complete")))
                .isEqualTo(1e20);
        assertThat(LocalArcadeWebSocket.computeCap(Set.of("compute.initialized",
                "arg.seal_released", "arg.cult_truth", "arg.gestures_complete",
                "arg.honeypot_access")))
                .isCloseTo(1e35, withinPercentage(1e-9));
    }

    @Test
    @DisplayName("arg.manifold_unlocked ⇒ 上限 ∞；arg.memory.shown ⇒ 上限 0（前端语义）")
    void infiniteAndZeroCap() {
        assertThat(LocalArcadeWebSocket.computeCap(
                Set.of("compute.initialized", "arg.manifold_unlocked"))).isInfinite();
        assertThat(LocalArcadeWebSocket.computeCap(
                Set.of("compute.initialized", "arg.memory.shown"))).isZero();
    }
}
