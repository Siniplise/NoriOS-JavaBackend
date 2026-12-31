package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 节奏闸门（Q74）：旧 {@code game/driver/Pacer.java} 的常量与判据，
 * 新回合循环重新需要它们——没有闸门时她一瞬间走完多步，前端动画跟不上。
 */
class ArcadePacerTest {

    @Test
    @DisplayName("各卡带的最短思考时间：象棋 2600 / 蛋糕对决 1400 / 森林寻宝 1600 / 你画我猜 1200")
    void thinkTimes() {
        assertThat(ArcadePacer.thinkMs("chess")).isEqualTo(2600);
        assertThat(ArcadePacer.thinkMs("cakeduel")).isEqualTo(1400);
        assertThat(ArcadePacer.thinkMs("codenames")).isEqualTo(1600);
        assertThat(ArcadePacer.thinkMs("pictionary")).isEqualTo(1200);
        assertThat(ArcadePacer.thinkMs("unknown")).isZero();
        assertThat(ArcadePacer.thinkMs(null)).isZero();
    }

    @Test
    @DisplayName("waitMs：大脑耗时已经超过最短思考时间就不再额外等")
    void waitMs() {
        assertThat(ArcadePacer.waitMs(2600, 0)).isEqualTo(2600);
        assertThat(ArcadePacer.waitMs(2600, 1000)).isEqualTo(1600);
        assertThat(ArcadePacer.waitMs(2600, 2600)).isZero();
        assertThat(ArcadePacer.waitMs(2600, 9000)).isZero();
        assertThat(ArcadePacer.waitMs(1400, -5)).isEqualTo(1400);
    }

    @Test
    @DisplayName("质疑揭示静默：低于 11500 的下限会被自动抬到下限，调大才用配的值")
    void revealLowerBound() {
        assertThat(ArcadePacer.revealMs(null)).isEqualTo(11500);
        assertThat(ArcadePacer.revealMs("")).isEqualTo(11500);
        assertThat(ArcadePacer.revealMs("3000")).isEqualTo(11500);
        assertThat(ArcadePacer.revealMs("4400")).isEqualTo(11500);
        assertThat(ArcadePacer.revealMs("11500")).isEqualTo(11500);
        assertThat(ArcadePacer.revealMs("20000")).isEqualTo(20000);
        assertThat(ArcadePacer.revealMs("abc")).isEqualTo(11500);
    }

    @Test
    @DisplayName("多步动作间隔默认 2200ms（旧 JS 的 AGENT_STEP_MS）")
    void stepMs() {
        assertThat(ArcadePacer.STEP_MS).isEqualTo(2200);
        assertThat(ArcadePacer.AFTER_REVEAL_MS).isGreaterThanOrEqualTo(11500);
    }
}
