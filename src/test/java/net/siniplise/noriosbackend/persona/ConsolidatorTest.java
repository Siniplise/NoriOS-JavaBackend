package net.siniplise.noriosbackend.persona;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * 事后整理：模型返回什么 → state 变成什么。
 *
 * <h2>为什么这里必须能不上网测</h2>
 * consolidate 有两处最容易出错、也最难靠手测发现的地方：
 * <ol>
 *   <li><b>战报分岔</b>：同一段返回，真实对话该更新印象卡、战报不该。写错了不会报错，
 *       只会让"他把你当对手"这类污染慢慢长进人格；</li>
 *   <li><b>解析失败的重试</b>：模型返回半句话时，是该重试还是该放弃，直接决定 state
 *       会不会被写坏。</li>
 * </ol>
 * 两者都能用固定返回序列完全确定下来，所以模型调用被抽成 {@link Consolidator.LlmCall}。
 */
class ConsolidatorTest {

    /** 一份"像样的"模型输出：记忆卡 + 情绪 + 关系增量 + 印象卡 + 摘要，字段与 CONSOLIDATE_PROMPT 对应。 */
    private static final String GOOD_JSON = """
            {
              "memory": {
                "summary": "他今天在忙工作，说晚上会回来",
                "facts": ["在忙工作", "晚上会回来"],
                "importance": 0.7,
                "entities": ["工作", "晚上"]
              },
              "nori_emotion": {"valence": 0.5, "arousal": 0.4, "labels": ["温暖"]},
              "player_emotion": {"valence": 0.2, "arousal": 0.3},
              "persona_delta": {"trust": 0.06},
              "mood": "happy",
              "goal": "等他说晚上回来",
              "persona_card": "他是会记得回来的那个人。",
              "digest": "他今天在忙工作。"
            }
            """;

    /** 固定返回序列的假模型：按调用顺序吐 reply，同时记录每次请求以便断言参数。 */
    private static final class Scripted implements Consolidator.LlmCall {
        private final Deque<String> replies = new ArrayDeque<>();
        final List<LlmClient.Request> requests = new ArrayList<>();

        Scripted(String... contents) {
            for (String c : contents) {
                replies.add(c);
            }
        }

        @Override
        public LlmClient.Reply call(LlmClient.Request request) {
            requests.add(request);
            String content = replies.isEmpty() ? "" : replies.poll();
            return new LlmClient.Reply(content, "stop", null);
        }
    }

    private static Consolidator consolidator(PersonaState state, Consolidator.LlmCall llm, AtomicInteger saves) {
        return new Consolidator(state, llm, saves::incrementAndGet,
                () -> PromptFixtures.FIX_NOW, () -> PromptFixtures.FIX_RANDOM);
    }

    @Test
    @DisplayName("safeJson：纯 JSON / 前后带废话 / 嵌套 / 不可解析")
    void safeJsonExtractsObject() {
        assertThat(Consolidator.safeJson("{\"a\":1}").path("a").asInt()).isEqualTo(1);
        assertThat(Consolidator.safeJson("好的，这是结果：\n{\"a\":{\"b\":2}}\n希望有用")
                .path("a").path("b").asInt()).isEqualTo(2);
        assertThat(Consolidator.safeJson("没有花括号")).isNull();
        assertThat(Consolidator.safeJson("{坏的}")).isNull();
        assertThat(Consolidator.safeJson("")).isNull();
        assertThat(Consolidator.safeJson(null)).isNull();
    }

    @Test
    @DisplayName("召回输入：有 _lastHits 就用它（不重新检索），没有才现场检索 3 条")
    void currentHitsPrefersLastHits() {
        PersonaState s = PromptFixtures.state();
        Consolidator c = consolidator(s, new Scripted(), new AtomicInteger());

        // 夹具没写 _lastHits → 现场检索，topK=3
        List<?> fromState = c.currentHits("他今天在忙什么");
        assertThat(fromState).hasSize(3);

        ArrayNode lastHits = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        lastHits.addObject().set("m", s.memories().get(1));
        lastHits.addObject().set("m", s.memories().get(3));
        s.setLastHits(lastHits);

        assertThat(c.currentHits("完全无关的一句话")).hasSize(2);
    }

    @Test
    @DisplayName("最近记得的：取最后 6 张卡的 summary；一张都没有时给占位句")
    void recentSummariesTakesLastSix() {
        PersonaState s = PromptFixtures.state();
        Consolidator c = consolidator(s, new Scripted(), new AtomicInteger());
        // 夹具只有 5 张卡，全都在最近 6 条里
        assertThat(c.recentSummaries()).isEqualTo(
                "- 他今天在忙什么，我说要等他\n"
                        + "- 我叫他别走，他拍了拍我的头\n"
                        + "- 他输了棋有点不开心\n"
                        + "- 夜光藻像水母一样飘\n"
                        + "- 他说他叫Siniplise");

        PersonaState empty = PromptFixtures.emptyState();
        Consolidator c2 = consolidator(empty, new Scripted(), new AtomicInteger());
        assertThat(c2.recentSummaries()).isEqualTo("- （暂无）");
    }

    @Test
    @DisplayName("user 消息模板逐字对齐 Node：人格状态 / 上一张印象卡 / 他说 / 她回 / 最近记得的")
    void userContentLayout() {
        PersonaState s = PromptFixtures.state();
        Consolidator c = consolidator(s, new Scripted(), new AtomicInteger());

        String text = c.userContent("我去忙了", "嗯，我等你。", "- 他今天在忙工作");

        assertThat(text).isEqualTo(
                "【人格状态】信任0.45 亲密0.30 好奇0.79 不安0.08 怀疑0.10 心情happy 目标听他说他在忙什么\n"
                        + "【上一张印象卡】你是陪我一起玩游戏的人。\n"
                        + "【他说的】我去忙了\n"
                        + "【Nori 回的】嗯，我等你。\n"
                        + "【最近记得的】\n"
                        + "- 他今天在忙工作");
    }

    @Test
    @DisplayName("真实对话：写记忆卡 + 连边 + 记事实 + 推关系数值 + 换印象卡与摘要 + 落盘一次")
    void consolidatesRealConversation() {
        PersonaState s = PromptFixtures.state();
        int beforeMemories = s.memories().size();
        int beforeFacts = s.facts().size();
        AtomicInteger saves = new AtomicInteger();
        Scripted llm = new Scripted(GOOD_JSON);
        Consolidator c = consolidator(s, llm, saves);

        assertThat(c.consolidate("我去忙了", "嗯，我等你。", "happy", null)).isTrue();

        // 1) 请求参数：低温、JSON、允许思考、两条消息
        LlmClient.Request req = llm.requests.get(0);
        assertThat(req.temperature()).isEqualTo(0.4);
        assertThat(req.maxTokens()).isEqualTo(3200);
        assertThat(req.json()).isTrue();
        assertThat(req.think()).isTrue();
        assertThat(req.messages()).hasSize(2);
        assertThat(req.messages().get(0).get("role")).isEqualTo("system");
        assertThat(req.messages().get(1).get("role")).isEqualTo("user");

        // 2) 记忆卡：追加、字段完整
        assertThat(s.memories()).hasSize(beforeMemories + 1);
        JsonNode card = s.memories().get(beforeMemories);
        assertThat(card.path("summary").asString()).isEqualTo("他今天在忙工作，说晚上会回来");
        assertThat(card.path("turn").asInt()).isEqualTo(7);
        assertThat(card.path("importance").asDouble()).isEqualTo(0.7);
        assertThat(card.path("nori").path("v").asDouble()).isEqualTo(0.5);
        assertThat(card.path("emb")).hasSize(256);

        // 3) 连边 + 事实增量
        assertThat(s.links().size()).isGreaterThan(3);
        assertThat(s.facts()).hasSize(beforeFacts + 2);
        assertThat(s.facts().get(beforeFacts).path("text").asString()).isEqualTo("在忙工作");

        // 4) 关系数值：.451 + .06*(1-.451/.92) → .482
        assertThat(s.persona().path("trust").asDouble()).isEqualTo(0.482);
        assertThat(s.persona().path("mood").asString()).isEqualTo("happy");
        assertThat(s.persona().path("goal").asString()).isEqualTo("等他说晚上回来");
        assertThat(s.valence()).isEqualTo(0.5);
        assertThat(s.arousal()).isEqualTo(0.4);

        // 5) 印象卡与摘要
        assertThat(s.card()).isEqualTo("他是会记得回来的那个人。");
        assertThat(s.cardTurn()).isEqualTo(7);
        assertThat(s.digest()).isEqualTo("他今天在忙工作。");
        assertThat(s.digestTurn()).isEqualTo(7);

        // 6) 只落盘一次
        assertThat(saves.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("战报：记忆卡照写，但印象卡 / 摘要 / 关系数值 / 心情 / 目标一律不碰")
    void reportDoesNotTouchIdentity() {
        PersonaState s = PromptFixtures.state();
        int beforeMemories = s.memories().size();
        double trustBefore = s.persona().path("trust").asDouble();
        String cardBefore = s.card();
        String digestBefore = s.digest();
        AtomicInteger saves = new AtomicInteger();
        Consolidator c = consolidator(s, new Scripted(GOOD_JSON), saves);

        // 文本前缀是唯一的可靠信号：战报由游戏后端拼出，没有 source 字段
        assertThat(c.consolidate("【NoriOS战报·codenames】他答对了三个词", "嘿嘿，我赢啦。", "excited", null))
                .isTrue();

        assertThat(s.memories()).hasSize(beforeMemories + 1);
        assertThat(s.persona().path("trust").asDouble()).isEqualTo(trustBefore);
        assertThat(s.persona().path("goal").asString()).isEqualTo("听他说他在忙什么");
        assertThat(s.card()).isEqualTo(cardBefore);
        assertThat(s.digest()).isEqualTo(digestBefore);
        // 对局确实带来情绪，只是不驱动关系数值
        assertThat(s.valence()).isEqualTo(0.5);
        assertThat(saves.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("显式 source=report 与文本前缀等效")
    void sourceReportEqualsPrefix() {
        PersonaState s = PromptFixtures.state();
        String cardBefore = s.card();
        Consolidator c = consolidator(s, new Scripted(GOOD_JSON), new AtomicInteger());

        assertThat(c.consolidate("他答对了三个词", "嘿嘿，我赢啦。", "excited", "report")).isTrue();

        assertThat(s.card()).isEqualTo(cardBefore);
    }

    @Test
    @DisplayName("首次输出不可解析就重试，第二次成功即写入（不放弃）")
    void retriesOnceThenSucceeds() {
        PersonaState s = PromptFixtures.state();
        AtomicInteger saves = new AtomicInteger();
        Scripted llm = new Scripted("抱歉，我先说两句闲话", GOOD_JSON);
        Consolidator c = consolidator(s, llm, saves);

        assertThat(c.consolidate("我去忙了", "嗯。", "happy", null)).isTrue();

        assertThat(llm.requests).hasSize(2);
        // 重试升温并继续带思考（前两次），最后一次才关掉 reasoning
        assertThat(llm.requests.get(1).temperature()).isEqualTo(0.5);
        assertThat(llm.requests.get(1).think()).isTrue();
        assertThat(saves.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("三次重试都失败：返回 false，状态与落盘都不动")
    void givesUpAfterRetries() {
        PersonaState s = PromptFixtures.state();
        String before = s.toJson();
        AtomicInteger saves = new AtomicInteger();
        Scripted llm = new Scripted("不是 JSON", "还是不是", "依然不是", "最后一次也不是");
        Consolidator c = consolidator(s, llm, saves);

        assertThat(c.consolidate("我去忙了", "嗯。", "happy", null)).isFalse();

        assertThat(llm.requests).hasSize(4); // 首发 + 3 次重试
        assertThat(llm.requests.get(3).think()).isFalse(); // 最后一次关掉思考
        assertThat(s.toJson()).isEqualTo(before);
        assertThat(saves.get()).isZero();
    }

    @Test
    @DisplayName("记忆卡超过 400 张时丢最旧的，事实超过 60 条同理")
    void trimsOldMemoriesAndFacts() {
        PersonaState s = PromptFixtures.state();
        ArrayNode memories = s.memories();
        while (memories.size() < 400) {
            var filler = memories.addObject();
            filler.put("id", "fill" + memories.size());
            filler.put("summary", "旧记忆 " + memories.size());
        }
        ArrayNode facts = s.facts();
        while (facts.size() < 60) {
            facts.addObject().put("text", "旧事实 " + facts.size());
        }
        Consolidator c = consolidator(s, new Scripted(GOOD_JSON), new AtomicInteger());

        assertThat(c.consolidate("我去忙了", "嗯。", "happy", null)).isTrue();

        assertThat(s.memories()).hasSize(400);
        // 最新的那张还在末尾
        assertThat(s.memories().get(399).path("summary").asString()).isEqualTo("他今天在忙工作，说晚上会回来");
        assertThat(s.facts()).hasSize(60);
        // 旧事实被挤出去，新的留下
        assertThat(Consolidator.hasFact(s.facts(), "在忙工作")).isTrue();
    }
}
