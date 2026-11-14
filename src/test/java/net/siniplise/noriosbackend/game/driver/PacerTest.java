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
    @DisplayName("★ 质疑揭示静默必须覆盖完整动画（实测 7.8s，不是常量相加的 4s）")
    void afterRevealMs() {
        // ★ 这条测试被现实纠正过两次，记下来免得又退回去：
        //
        //   第一版：3600，注释写"前端 ≈4000，取 3600 留一点余量"——比 4000 短，是提前不是余量。
        //   第二版：4400（1000 PRE_REVEAL + 3000 REVEAL_HOLD + 400 翻牌），看起来"按常量算了"。
        //
        //   两版都错在同一件事：**只算了「质疑!」+「揭示停留」，没算后面的横幅**。
        //   bundle 里 BANNER_DURATION=2000 是另外两段（胜负横幅、第 N 局横幅）。
        //
        //   第三版：7800（实测横幅 7778）。但那只是**视觉**结束，不是**交互**结束：
        //   揭示期间 activeEffect != null，GameScreen 用它禁用手牌；
        //   而这个 effect 在"牌堆为空"时没人调 complete()，要等客户端 10 秒看门狗。
        //   用户控制台原文：
        //     [ChoreographyBridge] Watchdog: animation timed out after 10000 ms — force-completing
        //
        //   所以判据是"客户端最坏情况"：PRE_REVEAL_PAUSE 1000 + WATCHDOG 10000 = 11000，取 11500。
        assertThat(Pacer.AFTER_REVEAL_MS)
                .as("必须覆盖客户端最坏情况：1000 前置停须 + 10000 看门狗（而不是只看横幅 7778）")
                .isGreaterThanOrEqualTo(11_000);
    }

    @Test
    @DisplayName("★ 配置值小于动画总时长 ⇒ 自动抬到下限（不信任配置）")
    void afterRevealClampsUp() {
        // 真机上 IDEA 配的就是 3000（甚至连常量算出来的 4400 都不够）。
        // 让人记住"不能小于 7800"不现实 ⇒ 代码兜住：配小抬起来，配大照用。
        // 调大是安全的（最多显得在思考）；调小会把前端过渡顶掉，日志上却是"已发出"，极难归因。
        assertThat(Pacer.revealMs("3000")).as("配 3000 必须被抬到下限").isEqualTo(11_500);
        assertThat(Pacer.revealMs("4400")).as("按常量算的 4400 也不够").isEqualTo(11_500);
        assertThat(Pacer.revealMs("7800")).as("实测横幅时长 7800 仍不够（交互还没恢复）").isEqualTo(11_500);
        assertThat(Pacer.revealMs("15000")).as("配得更大就照用").isEqualTo(15_000);
        assertThat(Pacer.revealMs(null)).as("没配用默认").isEqualTo(11_500);
        assertThat(Pacer.revealMs("abc")).as("脏值退回默认，不能抛").isEqualTo(11_500);
        assertThat(Pacer.AFTER_REVEAL_MS).isGreaterThanOrEqualTo(11_000);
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
