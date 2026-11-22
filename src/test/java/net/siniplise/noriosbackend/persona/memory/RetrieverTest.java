package net.siniplise.noriosbackend.persona.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import net.siniplise.noriosbackend.persona.PromptFixtures;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 召回打分与连带展开：与 Node 侧同一份夹具、同一串期望分数。
 *
 * <h2>为什么用 {@code isCloseTo(…, within(1e-12))} 而不是精确相等</h2>
 * 打分是一条 8 项加法的 double 链，Java 与 V8 的游程不同就会在末位分叉
 * （实测差在 1e-16 量级）。1e-12 远小于任何一次真实换位所需的差距（相邻两张卡差 0.03），
 * 又足够严到能抓出"某一项权重写错了"。
 */
class RetrieverTest {

    private static Retriever fixtureRetriever(PersonaState s) {
        return new Retriever(s, () -> PromptFixtures.FIX_NOW, () -> PromptFixtures.FIX_RANDOM);
    }

    @Test
    @DisplayName("relWeight = trust*.45 + intimacy*.45 + (1-fear)*.10")
    void relWeightMatchesNode() {
        assertThat(fixtureRetriever(PromptFixtures.state()).relWeight())
                .isCloseTo(0.42865000000000003, within(1e-15));
    }

    @Test
    @DisplayName("retrieve：四张卡的名次、分数、语义分、情绪分、关键词命中数全部与 Node 一致")
    void retrieveMatchesNode() {
        PersonaState s = PromptFixtures.state();
        Retriever.Retrieval r = fixtureRetriever(s).retrieve("他今天在忙什么");

        assertThat(r.hits()).hasSize(4);
        assertThat(r.ids()).isEqualTo("m1,m2,m5,m4");

        Hit m1 = r.hits().get(0);
        assertThat(m1.score()).isCloseTo(1.0153543317143217, within(1e-12));
        assertThat(m1.sem()).isCloseTo(0.47089564654801086, within(1e-12));
        assertThat(m1.emo()).isCloseTo(0.95, within(1e-12));
        assertThat(m1.kwh()).isEqualTo(4);

        Hit m2 = r.hits().get(1);
        assertThat(m2.score()).isCloseTo(0.6476663317314263, within(1e-12));
        assertThat(m2.sem()).isCloseTo(0.06205052250354326, within(1e-12));
        assertThat(m2.emo()).isCloseTo(0.85, within(1e-12));
        assertThat(m2.kwh()).isZero();

        // m5 排在 m4 前面：它命中了 0 个关键词，但重要性 0.8 与"字面完全无关"的 m4 拉开了差距
        assertThat(r.hits().get(2).card().path("id").asString()).isEqualTo("m5");
        assertThat(r.hits().get(2).score()).isCloseTo(0.39146274398021746, within(1e-12));
        assertThat(r.hits().get(3).score()).isCloseTo(0.3600871537661821, within(1e-12));
        assertThat(r.hits().get(3).emo()).isCloseTo(0.925, within(1e-12));
    }

    @Test
    @DisplayName("expand：从第二名走一条 related 边勾出 m3，分数 = 命中分 * 0.7 * 边权")
    void expandMatchesNode() {
        Retriever.Retrieval r = fixtureRetriever(PromptFixtures.state()).retrieve("他今天在忙什么");

        assertThat(r.expand()).hasSize(1);
        Hit e = r.expand().get(0);
        assertThat(e.card().path("id").asString()).isEqualTo("m3");
        assertThat(e.via()).isEqualTo("related");
        assertThat(e.score()).isCloseTo(0.18134657288479936, within(1e-12));
    }

    @Test
    @DisplayName("没有记忆时返回空结果，不抛异常")
    void emptyStateGivesEmptyRetrieval() {
        Retriever.Retrieval r = fixtureRetriever(PromptFixtures.emptyState()).retrieve("随便说点什么");
        assertThat(r.hits()).isEmpty();
        assertThat(r.expand()).isEmpty();
        assertThat(r.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("topK 截断主命中，但 expand 仍从第 1、2 名出发")
    void topKLimitsHitsNotExpandRoots() {
        Retriever.Retrieval r = fixtureRetriever(PromptFixtures.state()).retrieve("他今天在忙什么", 2);
        assertThat(r.hits()).hasSize(2);
        assertThat(r.ids()).isEqualTo("m1,m2");
        // 第 1 名 m1 勾出 m4（topK=2 时 m4 不在 hits 里），第 2 名 m2 勾出 m3
        assertThat(r.expand()).extracting(h -> h.card().path("id").asString())
                .containsExactly("m4", "m3");
    }

    @Test
    @DisplayName("时间衰减：同一张卡，越旧分数越低（decay 只作用在 W_TIME 那一项）")
    void olderCardsDecay() {
        PersonaState fresh = PromptFixtures.state();
        PersonaState old = PromptFixtures.state();
        // 把 m4 的 at 往前推 300 天（10 个时间常数），decay 从 e^-0.33 掉到 e^-10
        ((tools.jackson.databind.node.ObjectNode) old.memories().get(3)).put("at",
                PromptFixtures.FIX_NOW - 300L * 86_400_000L);

        double freshScore = scoreOf(fixtureRetriever(fresh).retrieve("水母 夜光藻").hits(), "m4");
        double oldScore = scoreOf(fixtureRetriever(old).retrieve("水母 夜光藻").hits(), "m4");
        assertThat(oldScore).isLessThan(freshScore);
        // 差值应当正好落在 W_TIME * (decay 差) 的量级内，而不是整条分崩
        // 差值 = W_TIME * (decay 差) * (0.4 + importance) ≈ 0.1*0.72*0.9
        assertThat(freshScore - oldScore).isLessThan(0.08);
    }

    private static double scoreOf(List<Hit> hits, String id) {
        return hits.stream()
                .filter(h -> id.equals(h.card().path("id").asString()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有召回到 " + id))
                .score();
    }
}
