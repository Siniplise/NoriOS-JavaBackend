package net.siniplise.noriosbackend.persona.memory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 情绪二维空间（{@code EMO_VA} / {@code vaOf} / {@code vaObj} / {@code vaOfCard}）。
 *
 * <h2>为什么这里的"夹逼"和"缺省"值得单独测</h2>
 * 卡片里的情绪值是**另一路 LLM 写的 JSON**，它会给出 2.0、-3、字符串数字、
 * 甚至整段缺失。源实现用 {@code Number()} + clamp 把这些都吃下来，
 * 保证 {@code emo = 1 - (|Δv|+|Δa|)/2} 永远落在 [0,1]。
 * 少了任一条，召回分数就会出现负数或 NaN，排序直接错乱 —— 而且不报错。
 */
class EmotionSpaceTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Test
    @DisplayName("vaOf：11 个标签映射到 (valence, arousal)，未知标签落到 neutral")
    void vaOfKnownAndUnknown() {
        assertThat(EmotionSpace.vaOf("happy")).containsExactly(0.8, 0.5);
        assertThat(EmotionSpace.vaOf("angry")).containsExactly(-0.5, 0.7);
        assertThat(EmotionSpace.vaOf("dizzy")).containsExactly(-0.2, 0.6);
        assertThat(EmotionSpace.vaOf("neutral")).containsExactly(0.0, 0.35);
        // 中文情绪词、大小写不同的英文、null 都走 neutral（源实现只认精确小写标签）
        assertThat(EmotionSpace.vaOf("温柔")).containsExactly(0.0, 0.35);
        assertThat(EmotionSpace.vaOf("HAPPY")).containsExactly(0.0, 0.35);
        assertThat(EmotionSpace.vaOf(null)).containsExactly(0.0, 0.35);
        assertThat(EmotionSpace.moods()).hasSize(11).contains("excited", "doubtful", "serious");
    }

    @Test
    @DisplayName("vaObj：先取标签基线，再用对象里的数值覆盖并夹逼；labels 只留前 4 个")
    void vaObjOverridesAndClamps() {
        ObjectNode emo = NODES.objectNode().put("valence", 2).put("arousal", -1);
        emo.putArray("labels").add("a").add("b").add("c").add("d").add("e");

        ObjectNode out = EmotionSpace.vaObj(emo, "happy");
        assertThat(out.path("v").asDouble()).isEqualTo(1.0);
        assertThat(out.path("a").asDouble()).isZero();
        assertThat(out.path("labels")).hasSize(4);

        // 没有任何数值 ⇒ 用标签的基线（这里 tag 是 sad），labels 空数组
        ObjectNode empty = EmotionSpace.vaObj(null, "sad");
        assertThat(empty.path("v").asDouble()).isEqualTo(-0.6);
        assertThat(empty.path("a").asDouble()).isEqualTo(0.3);
        assertThat(empty.path("labels")).isEmpty();

        // 字符串数字按 Number() 解析；解析不了就是 NaN ⇒ 回落到基线
        ObjectNode text = NODES.objectNode().put("valence", "0.6");
        assertThat(EmotionSpace.vaObj(text, "neutral").path("v").asDouble()).isEqualTo(0.6);
        ObjectNode bad = NODES.objectNode().put("valence", "不知道");
        assertThat(EmotionSpace.vaObj(bad, "neutral").path("v").asDouble()).isZero();
    }

    @Test
    @DisplayName("vaOfCard：卡片缺 v/a 时用 0 / 0.4（0.4 是「默认有点紧张」的基线）")
    void vaOfCardDefaults() {
        assertThat(EmotionSpace.vaOfCard(null).v()).isZero();
        assertThat(EmotionSpace.vaOfCard(null).a()).isEqualTo(0.4);

        ObjectNode card = NODES.objectNode();
        card.putObject("nori").put("v", 0.6);
        EmotionSpace.Va va = EmotionSpace.vaOfCard(card.get("nori"));
        assertThat(va.v()).isEqualTo(0.6);
        assertThat(va.a()).isEqualTo(0.4);
    }

    @Test
    @DisplayName("describe：日志用的 {标签(v,a)} 展开，未知标签也照样能打印")
    void describeIsForLogs() {
        assertThat(EmotionSpace.describe("happy")).isEqualTo("happy(0.8,0.5)");
        assertThat(EmotionSpace.describe("不存在的标签")).isEqualTo("不存在的标签(0.0,0.4)");
    }
}
