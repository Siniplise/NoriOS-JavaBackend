package net.siniplise.noriosbackend.persona.game;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.siniplise.noriosbackend.persona.memory.EmotionSpace;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 对局情绪落点：{@code n_llm.js:855-870} 的语义测试。
 *
 * <p>钉三件事：affect/working 各写一条、valence/arousal 按 0.28 混合、
 * mood 有 20s 节流且 angry/disgusted 会折成 doubtful。</p>
 */
class PersonaStateGameAffectTest {

    @Test
    @DisplayName("apply 写入 affect/working，并按 0.28 混合 valence/arousal")
    void applyWritesRecordsAndBlends() {
        PersonaState state = PersonaState.fresh();
        AtomicInteger saves = new AtomicInteger();
        AtomicLong now = new AtomicLong(1_000_000L);
        PersonaStateGameAffect affect = new PersonaStateGameAffect(
                state, saves::incrementAndGet, now::get, 20_000L, message -> {
                });

        affect.apply("happy", "陪我下一盘", "好呀，这次我要赢。", "chess");

        assertThat(state.affect()).hasSize(1);
        JsonNode hit = state.affect().get(0);
        assertThat(hit.path("emo").asString()).isEqualTo("happy");
        assertThat(hit.path("src").asString()).isEqualTo("game");
        assertThat(hit.path("game").asString()).isEqualTo("chess");
        assertThat(hit.path("turn").asInt()).isEqualTo(0);

        assertThat(state.working()).hasSize(1);
        JsonNode work = state.working().get(0);
        assertThat(work.path("src").asString()).isEqualTo("game");
        assertThat(work.path("u").asString()).isEqualTo("陪我下一盘");
        assertThat(work.path("a").asString()).isEqualTo("好呀，这次我要赢。");

        double[] va = EmotionSpace.vaOf("happy");
        assertThat(state.valence()).isEqualTo(Math.round(va[0] * 0.28 * 1000.0) / 1000.0);
        assertThat(state.arousal()).isEqualTo(Math.round((0.35 * 0.72 + va[1] * 0.28) * 1000.0) / 1000.0);

        assertThat(state.root().path("gameMood").path("emo").asString()).isEqualTo("happy");
        assertThat(state.persona().path("mood").asString()).isEqualTo("happy");
        assertThat(saves.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("mood 20s 内只换一次；angry 折成 doubtful")
    void moodThrottleAndAngryMapping() {
        PersonaState state = PersonaState.fresh();
        AtomicLong now = new AtomicLong(5_000_000L);
        PersonaStateGameAffect affect = new PersonaStateGameAffect(
                state, () -> {
        }, now::get, 20_000L, message -> {
        });

        affect.apply("angry", "你作弊", "我没有！", "cakeduel");
        assertThat(state.persona().path("mood").asString()).isEqualTo("doubtful");

        // 20s 内再来一次：mood 不换
        now.addAndGet(1_000L);
        affect.apply("sad", "输了吧", "不算。", "cakeduel");
        assertThat(state.persona().path("mood").asString()).isEqualTo("doubtful");

        // 过了节流窗口：换成 sad
        now.addAndGet(25_000L);
        affect.apply("sad", "输了吧", "不算。", "cakeduel");
        assertThat(state.persona().path("mood").asString()).isEqualTo("sad");
    }

    @Test
    @DisplayName("affect/working 有上限，旧的先掉")
    void capsKeepRecentRecords() {
        PersonaState state = PersonaState.fresh();
        AtomicLong now = new AtomicLong(1L);
        PersonaStateGameAffect affect = new PersonaStateGameAffect(
                state, () -> {
        }, now::get, 20_000L, message -> {
        });

        for (int i = 0; i < 30; i++) {
            affect.apply("neutral", "第" + i + "局", "好。", "chess");
            now.addAndGet(21_000L);
        }
        assertThat(state.affect()).hasSize(30);
        assertThat(state.working()).hasSize(24);
        assertThat(state.working().get(23).path("u").asString()).isEqualTo("第29局");
    }
}
