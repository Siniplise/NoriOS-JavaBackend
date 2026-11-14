package net.siniplise.noriosbackend.game.driver;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 节奏闸门。
 *
 * <p>这些数字不是随便定的，都是从 `nori_game.js` 的实测常量抄来的
 * （前端动画时长是读 bundle 得到的，不是估的）。所以这里把"每个卡带至少等多久"钉住——
 * 将来谁想调小，至少会先看到这条测试并想一下"动画播得完吗"。
 */
class PacerTest {

    @Test
    @DisplayName("各卡带的最短思考时间（象棋最长，画猜最短）")
    void thinkMsPerCartridge() {
        assertThat(Pacer.thinkMs("chess")).as("想棋").isEqualTo(2600);
        assertThat(Pacer.thinkMs("codenames")).isEqualTo(1600);
        assertThat(Pacer.thinkMs("cakeduel")).isEqualTo(1400);
        assertThat(Pacer.thinkMs("pictionary"))
                .as("由停笔触发、已有 700ms 去抖，再等太久会显得迟钝")
                .isEqualTo(1200);
        assertThat(Pacer.thinkMs("chat")).as("非游戏卡带不节流").isZero();
        assertThat(Pacer.thinkMs(null)).isZero();
    }

    @Test
    @DisplayName("多步动作间隔 2200ms（JS 从 1100 调到这个值才跟得上动画）")
    void stepMs() {
        assertThat(Pacer.STEP_MS).isEqualTo(2200);
    }

    @Test
    @DisplayName("★ 质疑揭示静默必须 ≥ 前两个常量之和（1000+3000），不能「留余量」留成负数")
    void afterRevealMs() {
        // 前端 bundle 的真实常量（NormalApp-*.js → PNe）：
        //   CHALLENGE_PRE_REVEAL_PAUSE 1000 + CHALLENGE_REVEAL_HOLD 3000 = 4000
        //   另有 CHALLENGE_FLIP_STAGGER 400（翻牌错开）
        //
        // ★ 这里原来断言 `>= 4000 - 500`，于是 3600 也能过测试 —— 而 3600 是**提前** 400ms，
        //   注释却写着"留一点余量"。测试给了宽容度，缺口就被盖住了：
        //   它只在 drive() 入口用（等完还要问大脑 ~1s，侥幸够），
        //   一旦有第二条"回复已到手、只等动画"的路径就必然抢。
        //   现在两条路径共用，判据必须是**硬下限**。
        assertThat(Pacer.AFTER_REVEAL_MS)
                .as("必须覆盖 PRE_REVEAL_PAUSE(1000) + REVEAL_HOLD(3000)")
                .isGreaterThanOrEqualTo(4000);
    }

    @Test
    @DisplayName("★ 配置值小于动画总时长 ⇒ 自动抬到下限（不信任配置）")
    void afterRevealClampsUp() {
        // 真机上 IDEA 配的就是 3000，比前端 4000 还短。
        // 让人记住"不能小于 4000"不现实 ⇒ 代码兜住：配小抬起来，配大照用。
        // 调大是安全的（最多显得在思考）；调小会把前端过渡顶掉，日志上却是"已发出"，极难归因。
        assertThat(Pacer.revealMs("3000")).as("配 3000 必须被抬到 4400").isEqualTo(4400);
        assertThat(Pacer.revealMs("3600")).as("老默认值也不够").isEqualTo(4400);
        assertThat(Pacer.revealMs("5000")).as("配得更大就照用").isEqualTo(5000);
        assertThat(Pacer.revealMs(null)).as("没配用默认").isEqualTo(4400);
        assertThat(Pacer.revealMs("abc")).as("脏值退回默认，不能抛").isEqualTo(4400);
        assertThat(Pacer.AFTER_REVEAL_MS).isGreaterThanOrEqualTo(4000);
    }

    @Test
    @DisplayName("waitMs：大脑已经想够时间就不再等")
    void waitAlreadyEnough() {
        // 象棋要 2600；大脑花了 3000 ⇒ 不用再等
        assertThat(Pacer.waitMs(2600, 3000)).isZero();
        assertThat(Pacer.waitMs(2600, 2600)).isZero();
        // 大脑只花了 1200 ⇒ 还要等 1400
        assertThat(Pacer.waitMs(2600, 1200)).isEqualTo(1400);
    }

    @Test
    @DisplayName("waitMs：负数/异常输入不能返回负延迟")
    void waitNegativeSafe() {
        assertThat(Pacer.waitMs(2600, -500)).isEqualTo(2600);
        assertThat(Pacer.waitMs(0, 0)).isZero();
        assertThat(Pacer.waitMs(-100, 0)).isZero();
    }
}
