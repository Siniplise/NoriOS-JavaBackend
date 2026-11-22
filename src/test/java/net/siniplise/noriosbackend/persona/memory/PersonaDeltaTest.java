package net.siniplise.noriosbackend.persona.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import net.siniplise.noriosbackend.persona.PromptFixtures;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.ObjectNode;

/**
 * 关系数值护栏。期望值全部来自 Node 侧同一段代码的真实输出（n_llm.js:895-915），
 * 不是手推的 —— 渐近增长与回落叠加后，人算很容易差最后一位。
 */
class PersonaDeltaTest {

    private static ObjectNode persona() {
        // 与 PromptFixtures.state() 同一组数值，方便和检索测试对照
        ObjectNode p = PromptFixtures.emptyState().persona();
        p.put("trust", 0.35);
        p.put("intimacy", 0.15);
        p.put("curiosity", 0.75);
        p.put("fear", 0.10);
        p.put("suspicion", 0.12);
        return p;
    }

    @Test
    @DisplayName("正增长按剩余空间打折：trust .35 吃满 +0.06 只走到 .387")
    void positiveGrowthIsAsymptotic() {
        ObjectNode p = persona();

        List<String> guard = PersonaDelta.apply(p, PromptFixtures.json("{\"trust\":0.06}"));

        // 1 - .35/.92 = .6196 → .06 * .6196 = .0372
        assertThat(p.path("trust").asDouble()).isCloseTo(0.387, within(1e-12));
        assertThat(p.path("intimacy").asDouble()).isCloseTo(0.15, within(1e-12));
        assertThat(guard).isEmpty();
    }

    @Test
    @DisplayName("负向状态被拉回本性：suspicion +0.06 只留下 .158（回落吃掉一部分）")
    void negativeStatesPullBackToBase() {
        ObjectNode p = persona();

        PersonaDelta.apply(p, PromptFixtures.json("{\"suspicion\":0.06}"));

        // .12 + .06*(1-.12/.40)=.162，再回落到 .162-(.162-.12)*.10=.1578
        assertThat(p.path("suspicion").asDouble()).isCloseTo(0.158, within(1e-12));
    }

    @Test
    @DisplayName("信任跌不破 .15 的下限：.16 减满 -0.06 停在 .15")
    void trustHasFloor() {
        ObjectNode p = persona();
        p.put("trust", 0.16);

        PersonaDelta.apply(p, PromptFixtures.json("{\"trust\":-0.06}"));

        assertThat(p.path("trust").asDouble()).isCloseTo(0.15, within(1e-12));
    }

    @Test
    @DisplayName("单轮最多推动 0.06：给 1.0 也只走一步，负数同理")
    void deltaIsCapped() {
        ObjectNode p = persona();

        PersonaDelta.apply(p, PromptFixtures.json("{\"trust\":1.0,\"fear\":-1.0}"));

        assertThat(p.path("trust").asDouble()).isCloseTo(0.387, within(1e-12));
        assertThat(p.path("fear").asDouble()).isCloseTo(0.044, within(1e-12));
    }

    @Test
    @DisplayName("接近上限时收益趋零：trust .80 加满只到 .809")
    void growthNearlyStallsAtCeiling() {
        ObjectNode p = persona();
        p.put("trust", 0.80);

        PersonaDelta.apply(p, PromptFixtures.json("{\"trust\":0.06}"));

        assertThat(p.path("trust").asDouble()).isCloseTo(0.809, within(1e-12));
        assertThat(p.path("trust").asDouble()).isLessThan(PersonaDelta.MAX.get("trust"));
    }

    @Test
    @DisplayName("非法 delta 一律当 0：文字、缺失字段都不该让数值动")
    void invalidDeltaIsIgnored() {
        ObjectNode p = persona();

        PersonaDelta.apply(p, PromptFixtures.json("{\"trust\":\"abc\"}"));
        assertThat(p.path("trust").asDouble()).isCloseTo(0.35, within(1e-12));

        PersonaDelta.apply(p, PromptFixtures.json("{}"));
        PersonaDelta.apply(p, null);
        assertThat(p.path("trust").asDouble()).isCloseTo(0.35, within(1e-12));
        assertThat(p.path("suspicion").asDouble()).isCloseTo(0.12, within(1e-12));
    }

    @Test
    @DisplayName("round3 是三位小数的十进制舍入（对齐 JS 的 Number(v.toFixed(3)))")
    void round3MatchesToFixed() {
        assertThat(PersonaDelta.round3(0.38717391304347827)).isEqualTo(0.387);
        assertThat(PersonaDelta.round3(0.1578)).isEqualTo(0.158);
        assertThat(PersonaDelta.round3(0.1 + 0.2)).isEqualTo(0.3);
        assertThat(PersonaDelta.round3(Double.NaN)).isNaN();
    }
}
