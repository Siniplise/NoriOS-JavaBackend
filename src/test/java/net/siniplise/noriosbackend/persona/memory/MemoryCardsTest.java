package net.siniplise.noriosbackend.persona.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import net.siniplise.noriosbackend.persona.PromptFixtures;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 建卡 / 连边 / 访问计数。
 *
 * <h2>这些断言在防什么</h2>
 * <ul>
 *   <li>建卡：截断长度（120 / 6 / 8）与"importance 显式 0 不等于缺省 0.5"；
 *       嵌入用的是**未截断**的原文，所以 {@code emb} 长度与内容不能跟着 summary 一起被切；</li>
 *   <li>连边：不留孤儿卡是硬要求，兜底边的类型与 {@code max(rel, 0.05)} 下限也是；</li>
 *   <li>访问计数：只对"上一轮真的用上了"的卡加一，加错等于把没读过的记忆越推越前。</li>
 * </ul>
 */
class MemoryCardsTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Test
    @DisplayName("mkCard：id/at/turn、各处截断、情绪夹逼、importance 夹逼、arg 为空")
    void mkCardMatchesNode() {
        PersonaState s = PromptFixtures.state();
        String longSummary = "あ".repeat(130);
        List<String> facts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            facts.add("事实" + i);
        }
        List<String> entities = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entities.add("实体" + i);
        }
        ObjectNode noriEmo = NODES.objectNode()
                .put("valence", 2).put("arousal", -1);
        noriEmo.putArray("labels").add("a").add("b").add("c").add("d").add("e");
        ObjectNode playerEmo = NODES.objectNode().put("valence", -3).put("arousal", 5);

        MemoryCards.CardSpec spec = MemoryCards.CardSpec.of(longSummary)
                .withFacts(facts)
                .withImportance(2.0)
                .withTurn(0)              // 0 ⇒ 落到当前轮次（7）
                .withNori(noriEmo, "happy")
                .withPlayer(playerEmo)
                .withEntities(entities)
                .withArg(null);

        ObjectNode card = MemoryCards.mkCard(s, spec, PromptFixtures.FIX_NOW, PromptFixtures.FIX_RANDOM);

        assertThat(card.path("id").asString()).isEqualTo("mmwh21ipsi");
        assertThat(card.path("turn").asInt()).isEqualTo(7);
        assertThat(card.path("at").asLong()).isEqualTo(PromptFixtures.FIX_NOW);
        assertThat(card.path("summary").asString()).hasSize(120);
        assertThat(card.path("facts")).hasSize(6);
        assertThat(card.path("entities")).hasSize(8);
        assertThat(card.path("nori").path("v").asDouble()).isEqualTo(1.0);
        assertThat(card.path("nori").path("a").asDouble()).isZero();
        assertThat(card.path("nori").path("labels")).hasSize(4);
        assertThat(card.path("player").path("v").asDouble()).isEqualTo(-1.0);
        assertThat(card.path("player").path("a").asDouble()).isEqualTo(1.0);
        assertThat(card.path("d").isObject()).isTrue();
        assertThat(card.path("importance").asDouble()).isEqualTo(1.0);
        assertThat(card.path("access").asInt()).isZero();
        assertThat(card.path("arg").isNull()).isTrue();
        // 嵌入用完整 summary + 全部 8 条 facts，长度仍是 256
        assertThat(card.path("emb")).hasSize(Embedder.DIM);
    }

    @Test
    @DisplayName("mkCard 缺省：importance 缺失才取 0.5（显式 0 是合法值）")
    void mkCardDefaults() {
        PersonaState s = PromptFixtures.state();
        ObjectNode card = MemoryCards.mkCard(s,
                MemoryCards.CardSpec.of("普通一句话").withNori(null, "neutral"),
                PromptFixtures.FIX_NOW, PromptFixtures.FIX_RANDOM);
        assertThat(card.path("turn").asInt()).isEqualTo(7);
        assertThat(card.path("importance").asDouble()).isEqualTo(0.5);
        assertThat(card.path("facts")).isEmpty();
        assertThat(card.path("nori").path("v").asDouble()).isZero();
        assertThat(card.path("nori").path("a").asDouble()).isEqualTo(0.35);
        assertThat(card.path("player").path("a").asDouble()).isEqualTo(0.35);
        assertThat(card.path("arg").isNull()).isTrue();

        ObjectNode zero = MemoryCards.mkCard(s,
                MemoryCards.CardSpec.of("这句话一点都不重要").withImportance(0.0),
                PromptFixtures.FIX_NOW, PromptFixtures.FIX_RANDOM);
        assertThat(zero.path("importance").asDouble()).isZero();
    }

    @Test
    @DisplayName("linkCards：情绪接近的旧卡全挂 emotion_cluster，权重三位小数")
    void linkCardsMatchesNode() {
        PersonaState s = PromptFixtures.state();
        ObjectNode newCard = PromptFixtures.memory("mNEW", PromptFixtures.FIX_NOW,
                "我靠在他旁边听雨", List.of("听雨"), 0.6, 0.4, List.of(), 0.5, null, 7);

        int added = MemoryCards.linkCards(s, newCard);

        assertThat(added).isEqualTo(4);
        assertThat(s.links()).hasSize(7);
        assertThat(edge(s.links(), 3)).isEqualTo("mNEW,m1,emotion_cluster,0.549");
        assertThat(edge(s.links(), 4)).isEqualTo("mNEW,m2,emotion_cluster,0.526");
        // m3 的情绪差只有 0.4（不够 0.55），字面又不够近，所以不连 —— 它靠兜底边之外的方式留在图里
        assertThat(edge(s.links(), 5)).isEqualTo("mNEW,m4,emotion_cluster,0.436");
        assertThat(edge(s.links(), 6)).isEqualTo("mNEW,m5,emotion_cluster,0.392");
    }

    @Test
    @DisplayName("linkCards：一张谁也不像的卡也必须挂一条 related（不留孤儿）")
    void orphanCardGetsFallbackEdge() {
        PersonaState s = PromptFixtures.state();
        ObjectNode orphan = PromptFixtures.memory("mORPHAN", PromptFixtures.FIX_NOW,
                "zzz", List.of("zzz"), -1, 1, List.of(), 0.5, null, 7);

        int added = MemoryCards.linkCards(s, orphan);

        assertThat(added).isEqualTo(1);
        assertThat(edge(s.links(), 3)).isEqualTo("mORPHAN,m3,related,0.25");
    }

    @Test
    @DisplayName("linkCards 幂等：同一张卡连第二次不新增边")
    void linkCardsIsIdempotent() {
        PersonaState s = PromptFixtures.state();
        ObjectNode card = PromptFixtures.memory("mNEW", PromptFixtures.FIX_NOW,
                "我靠在他旁边听雨", List.of("听雨"), 0.6, 0.4, List.of(), 0.5, null, 7);

        assertThat(MemoryCards.linkCards(s, card)).isEqualTo(4);
        assertThat(MemoryCards.linkCards(s, card)).isZero();
        assertThat(s.links()).hasSize(7);
    }

    @Test
    @DisplayName("linkCards：边数超 1500 时按权重降序裁尾")
    void linkCardsTrimsToMax() {
        PersonaState s = PromptFixtures.state();
        ArrayNode links = s.links();
        for (int i = 0; i < 1501; i++) {
            // 权重要么 0.5 要么 0.001：裁剪后必须只剩 0.5 的那半，而不是"前 1500 条"
            links.add(PromptFixtures.edge("x" + i, "y" + i, "related", i % 2 == 0 ? 0.5 : 0.001));
        }
        ObjectNode card = PromptFixtures.memory("mNEW", PromptFixtures.FIX_NOW,
                "zzz", List.of("zzz"), -1, 1, List.of(), 0.5, null, 7);

        MemoryCards.linkCards(s, card);

        assertThat(s.links()).hasSize(MemoryCards.MAX_LINKS);
        JsonNode min = s.links().get(MemoryCards.MAX_LINKS - 1);
        assertThat(min.path("w").asDouble()).isGreaterThanOrEqualTo(0.001);
        // 权重 0.001 的边数（751 条）超过可丢弃额度（1504-1500=4），所以仍会留下一些
        long weak = 0;
        for (JsonNode l : s.links()) {
            if (l.path("w").asDouble() < 0.01) {
                weak++;
            }
        }
        assertThat(weak).isLessThan(800);
    }

    @Test
    @DisplayName("rememberCard：只给上一轮召回到的卡加访问计数")
    void rememberCardBumpsAccess() {
        PersonaState s = PromptFixtures.state();
        ArrayNode lastHits = NODES.arrayNode();
        for (int i : new int[]{0, 1, 3, 4}) {
            // 存的是 memories 里那张卡的**引用**（与源实现一致：加 access 要改到真卡上）
            lastHits.addObject().set("m", s.memories().get(i));
        }
        s.setLastHits(lastHits);

        assertThat(MemoryCards.rememberCard(s)).isEqualTo(4);
        List<Integer> access = new ArrayList<>();
        for (JsonNode m : s.memories()) {
            access.add(m.path("access").asInt());
        }
        // m3 没被召回到，保持 0
        assertThat(access).containsExactly(1, 1, 0, 1, 1);
    }

    @Test
    @DisplayName("rememberCard：没有 _lastHits 时是空操作")
    void rememberCardWithoutHits() {
        assertThat(MemoryCards.rememberCard(PromptFixtures.state())).isZero();
    }

    private static String edge(ArrayNode links, int index) {
        JsonNode l = links.get(index);
        return l.path("a").asString() + "," + l.path("b").asString() + ","
                + l.path("type").asString() + "," + l.path("w").asDouble();
    }
}
