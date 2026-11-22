package net.siniplise.noriosbackend.persona.game;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.llm.LlmException;
import net.siniplise.noriosbackend.persona.prompt.PromptBuilder;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link PersonaGameTurn} 的行为钉死。
 *
 * <p>这里测的是**热路径的决策**，不是提示词美化：解析成功与否怎么落 {@code last_ok}、
 * 失败时 {@code actions} 还是不是 {@code [legal[0]]}、{@code reason} 是哪一档。
 * 这些字段前端直接吃，错一个就是"她这回合没动"或"界面没话"。</p>
 */
class PersonaGameTurnTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // ── 夹具 ──────────────────────────────────────────────────────────────────

    /** 假模型：按脚本吐 reply 或抛异常，并记录每次请求。 */
    static final class Scripted implements PersonaGameTurn.LlmCall {
        private final ArrayDeque<Object> queue = new ArrayDeque<>();
        final List<LlmClient.Request> requests = new ArrayList<>();

        Scripted thenReply(String content) {
            queue.add(new LlmClient.Reply(content, "stop", null));
            return this;
        }

        Scripted thenFail(RuntimeException e) {
            queue.add(e);
            return this;
        }

        @Override
        public LlmClient.Reply call(LlmClient.Request request) throws Exception {
            requests.add(request);
            Object next = queue.isEmpty() ? new LlmClient.Reply("", "stop", null) : queue.poll();
            if (next instanceof RuntimeException re) {
                throw re;
            }
            return (LlmClient.Reply) next;
        }
    }

    /** 够长、带标题层级的人格原文（>1200 字，裁剪后仍 >= PERSONA_BRIEF_MIN）。 */
    private static final String PERSONA = buildPersona();

    private static String buildPersona() {
        StringBuilder sb = new StringBuilder("# 测试人格\n\n");
        section(sb, "## 一、她是谁", "她是 Nori。", 40);
        section(sb, "## 二、不该出现在摘要里的节", "这一节必须被裁掉。", 40);
        section(sb, "## 三、她怎么说话", "短句。", 40);
        section(sb, "## 九、禁则", "不许假装人类。", 40);
        section(sb, "## 二十、语言风格", "语气轻。", 0);
        sb.append("### 20.1 自称\n").append("自称 Nori。".repeat(60)).append('\n');
        sb.append("### 20.2 句长\n").append("每行不超过二十二个汉字。".repeat(50)).append('\n');
        sb.append("### 20.5 不该被抽到的子节\n").append("这一段必须被裁掉。".repeat(50)).append('\n');
        section(sb, "## 二十五、记忆", "记忆是最亮的数据。", 40);
        section(sb, "## 三十、尾巴", "尾巴像数据线。", 40);
        return sb.toString();
    }

    private static void section(StringBuilder sb, String heading, String line, int repeat) {
        sb.append(heading).append('\n');
        if (repeat > 0) {
            sb.append(line.repeat(repeat));
        }
        sb.append("\n\n");
    }

    private static JsonNode json(String raw) {
        return MAPPER.readTree(raw);
    }

    private static ObjectNode legal(String... ids) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("game", "codenames");
        body.put("observation", "轮到你出提示词");
        ArrayNode arr = body.putArray("legal");
        for (String id : ids) {
            arr.addObject().put("id", id).put("desc", "动作 " + id);
        }
        body.put("maxActions", 3);
        return body;
    }

    private static PersonaGameTurn engine(PersonaState state, PersonaGameTurn.LlmCall llm,
                                          PersonaGameTurn.Settings settings, long now) {
        return new PersonaGameTurn(state,
                new PromptBuilder.PersonaSource(PERSONA, null, false),
                llm, null, null, settings, () -> now);
    }

    private static PersonaGameTurn.Settings fixed() {
        return new PersonaGameTurn.Settings(6500, false, true, 20000);
    }

    // ── 用例 ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("正常解析：动作按模型给的顺序、last_ok=true、情绪取模型给的")
    void parsesHappyPath() {
        Scripted llm = new Scripted().thenReply(
                "{\"actions\":[\"c2\",\"c1\",\"非法\"],\"line\":\"我想到一个词。\",\"emotion\":\"happy\","
                        + "\"obeyed\":true,\"clue\":{\"word\":\"科研\",\"count\":2}}");
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);

        PersonaGameTurn.TurnResult out = turn.game(legal("c1", "c2"));

        // 清单里的两个都在、顺序照模型给的；清单外的"非法"被丢掉
        assertThat(out.actions()).containsExactly("c2", "c1");
        assertThat(out.lastOk()).isTrue();
        assertThat(out.emotion()).isEqualTo("happy");
        assertThat(out.obeyed()).isTrue();
        assertThat(out.reason()).isEmpty();
        assertThat(out.clue()).isNotNull();
        assertThat(out.clue().word()).isEqualTo("科研");
        assertThat(out.clue().count()).isEqualTo(2);
        assertThat(out.line()).isEqualTo("我想到一个词。");
        // 热路径参数：json=true、noThink 硬关、max_tokens=1400、有超时
        LlmClient.Request req = llm.requests.get(0);
        assertThat(req.json()).isTrue();
        assertThat(req.noThink()).isTrue();
        assertThat(req.think()).isFalse();
        assertThat(req.maxTokens()).isEqualTo(1400);
        assertThat(req.timeoutMs()).isPositive();
    }

    @Test
    @DisplayName("无 JSON：last_ok=null、reason 说模型没给可解析的 JSON、actions 仍是 legal[0]")
    void noJsonFallsBack() {
        Scripted llm = new Scripted()
                .thenReply("抱歉，我不太明白。")
                .thenReply("还是不明白。")
                .thenReply("真的不明白。");
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);

        PersonaGameTurn.TurnResult out = turn.game(legal("c1", "c2", "c3"));

        assertThat(out.lastOk()).isNull();
        assertThat(out.reason()).isEqualTo("模型没给出可解析的 JSON，按兜底走法");
        // 兜底绝不空手：前端靠这个继续走
        assertThat(out.actions()).containsExactly("c1");
        assertThat(out.emotion()).isEqualTo("neutral");
        // 三次尝试都用了
        assertThat(llm.requests).hasSize(3);
        // 温度按尝试次数抬升（0.7 / 0.8 / 0.9）
        assertThat(llm.requests.get(0).temperature()).isCloseTo(0.7, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(llm.requests.get(2).temperature()).isCloseTo(0.9, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    @DisplayName("上游 500：last_ok=null、reason 是「上游报错」档、只尝试一次")
    void upstreamErrorFallsBack() {
        Scripted llm = new Scripted().thenFail(LlmException.upstream(500, "boom"));
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);

        PersonaGameTurn.TurnResult out = turn.game(legal("c1", "c2"));

        assertThat(out.lastOk()).isNull();
        assertThat(out.reason()).isEqualTo("上游报错，按兜底走法");
        assertThat(out.actions()).containsExactly("c1");
        assertThat(out.timedOut()).isFalse();
        assertThat(out.upstreamErr()).contains("500");
        assertThat(llm.requests).hasSize(1);
    }

    @Test
    @DisplayName("超时：按 Kind=TIMEOUT 判定（不是匹配 message 里的 timeout 字样）")
    void timeoutFallsBack() {
        Scripted llm = new Scripted().thenFail(LlmException.timeout(6500));
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);

        PersonaGameTurn.TurnResult out = turn.game(legal("c1"));

        assertThat(out.lastOk()).isNull();
        assertThat(out.timedOut()).isTrue();
        assertThat(out.reason()).isEqualTo("上游超时，按兜底走法");
        assertThat(out.actions()).containsExactly("c1");
    }

    @Test
    @DisplayName("legal 为空：actions 空数组、不抛异常（这次真的无手可走）")
    void emptyLegalLeavesEmptyActions() {
        Scripted llm = new Scripted().thenReply("嗯……");
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);
        ObjectNode body = legal();
        body.put("observation", "局面已结束");

        PersonaGameTurn.TurnResult out = turn.game(body);

        assertThat(out.actions()).isEmpty();
        assertThat(out.lastOk()).isNull();
        // user 消息里要有那句"没有任何合法动作"，否则她会开始编动作
        String user = (String) llm.requests.get(0).messages().get(1).get("content");
        assertThat(user).contains("（此刻没有任何合法动作）");
    }

    @Test
    @DisplayName("directive 透传：原话进 user 消息的【他刚对你说】")
    void directiveIsPassedThrough() {
        Scripted llm = new Scripted().thenReply("{\"actions\":[\"c1\"],\"line\":\"好。\",\"emotion\":\"neutral\"}");
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);
        ObjectNode body = legal("c1", "c2");
        body.put("directive", "  听我的，先翻那张牌  ");

        turn.game(body);

        String user = (String) llm.requests.get(0).messages().get(1).get("content");
        assertThat(user).contains("【他刚对你说】\n听我的，先翻那张牌");
        // 前后空白被 trim 掉
        assertThat(user).doesNotContain("  听我的");
    }

    @Test
    @DisplayName("人格裁剪开关：on 的 system 明显更短，且裁掉「二、」那一节、保留「二十、20.1」")
    void personaBriefShrinksSystem() {
        PersonaState state = PersonaState.fresh();
        Scripted llm = new Scripted();

        String full = engine(state, llm, fixed().withPersonaBrief(false), 1_000).gameSystem();
        String brief = engine(state, llm, fixed().withPersonaBrief(true), 1_000).gameSystem();

        assertThat(full).contains("这一节必须被裁掉");
        assertThat(brief).doesNotContain("## 二、不该出现在摘要里的节");
        assertThat(brief).contains("## 一、她是谁");
        assertThat(brief).contains("### 20.1 自称");
        assertThat(brief).doesNotContain("### 20.5 不该被抽到的子节");
        assertThat(brief.length()).isLessThan(full.length());
        // 裁完仍然是个完整的 system（身份锚点 + 玩法都在）
        assertThat(brief).contains("Nori");
        assertThat(full).contains("【此刻你正在和");
    }

    @Test
    @DisplayName("预算饿死：排到队时已经超预算 ⇒ 不发请求、last_ok=null、reason 说排队超出预算")
    void budgetExhaustedBeforeFirstAttempt() {
        Scripted llm = new Scripted();
        // 预算 2000ms，但时钟已经走到 arrival+3000ms
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm,
                new PersonaGameTurn.Settings(2000, false, true, 20000), 4_000);

        PersonaGameTurn.TurnResult out = turn.game(legal("c1", "c2"), 1_000);

        assertThat(llm.requests).isEmpty();
        assertThat(out.budgetHit()).isTrue();
        assertThat(out.lastOk()).isNull();
        assertThat(out.reason()).isEqualTo("排队超出预算，按兜底走法");
        assertThat(out.actions()).containsExactly("c1");
        assertThat(out.ms()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("chip：先记摘要再说话，回填她说的那句，并同步情绪")
    void chipRemembersThenSpeaks() {
        PersonaState state = PersonaState.fresh();
        Scripted llm = new Scripted().thenReply("[emotion:happy] 唔，我看到了。\n是一份清单呀。");
        PersonaGameTurn turn = engine(state, llm, fixed(), 1_000);

        ObjectNode body = MAPPER.createObjectNode();
        body.put("kind", "html");
        body.put("title", "购物页面");
        body.put("summary", "扫了一个网页。");
        body.put("content", "<h1>待买清单</h1>");

        PersonaGameTurn.ChipResult out = turn.chip(body);

        assertThat(out.kind()).isEqualTo("html");
        assertThat(out.emotion()).isEqualTo("happy");
        assertThat(out.line()).contains("我看到了");
        assertThat(out.ms()).isGreaterThanOrEqualTo(0);

        ArrayNode working = state.working();
        assertThat(working).hasSize(1);
        JsonNode last = working.get(0);
        assertThat(last.path("src").asString("")).isEqualTo("chip");
        assertThat(last.path("u").asString("")).isEqualTo("扫了一个网页。");
        assertThat(last.path("a").asString("")).isNotBlank();
        assertThat(last.path("e").asString("")).isEqualTo("happy");
        // 正文只进当轮 prompt，绝不进记忆
        assertThat(last.toString()).doesNotContain("待买清单");

        // chip 的 system 要带 CONTRACT/STYLE/人格全文/芯片块的硬约束
        String sys = (String) llm.requests.get(0).messages().get(0).get("content");
        assertThat(sys).contains("【你刚刚用了分析芯片】");
        assertThat(sys).contains("他让你扫描了一个网页窗口（购物页面）");
        assertThat(sys).contains("<被扫到的内容>");
        // 正文进当轮 prompt（她在这一轮能读到），但不进记忆（上一行已测）
        assertThat(sys).contains("<h1>待买清单</h1>");
        // 芯片路径不要 JSON、不设超时
        assertThat(llm.requests.get(0).json()).isFalse();
        assertThat(llm.requests.get(0).timeoutMs()).isZero();
        assertThat(llm.requests.get(0).maxTokens()).isEqualTo(220);
    }

    @Test
    @DisplayName("chip：上游挂了也要给出一句兜底（不抛给前端）")
    void chipSurvivesUpstreamFailure() {
        PersonaState state = PersonaState.fresh();
        Scripted llm = new Scripted().thenFail(LlmException.upstream(502, "bad gateway"));
        PersonaGameTurn turn = engine(state, llm, fixed(), 1_000);

        ObjectNode body = MAPPER.createObjectNode();
        body.put("kind", "none");
        body.put("content", "");

        PersonaGameTurn.ChipResult out = turn.chip(body);

        assertThat(out.kind()).isEqualTo("none");
        assertThat(out.emotion()).isEqualTo("neutral");
        assertThat(out.line()).isEmpty();
        // 摘要还是要记上（她说不出话不代表没扫过）
        assertThat(state.working()).hasSize(1);
        assertThat(state.working().get(0).path("u").asString("")).isEqualTo("扫了一个窗口。");
        String sys = (String) llm.requests.get(0).messages().get(0).get("content");
        assertThat(sys).contains("（这个窗口里没有能读的文字。）");
    }

    // ── 纯函数 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("postprocess：剥标签、取情绪、去客服腔、单行切句")
    void postprocessCleansTagsAndSentences() {
        PersonaGameTurn.Post post = PersonaGameTurn.postprocess(
                "[emotion:sad] **唔**，这样呀。我有点难过呢。很高兴为您服务");

        assertThat(post.emotion()).isEqualTo("sad");
        assertThat(post.text()).doesNotContain("**").doesNotContain("很高兴为您服务");
        assertThat(post.lines()).isNotEmpty();
        assertThat(post.lines().size()).isLessThanOrEqualTo(4);
    }

    @Test
    @DisplayName("normEmo：英文同义词与中文情绪词都归到 11 个规范词")
    void normEmoNormalises() {
        assertThat(PersonaGameTurn.normEmo("SHY")).isEqualTo("happy");
        assertThat(PersonaGameTurn.normEmo(" 紧张 ")).isEqualTo("fearful");
        assertThat(PersonaGameTurn.normEmo("中性")).isEqualTo("neutral");
        assertThat(PersonaGameTurn.normEmo("happy")).isEqualTo("happy");
        assertThat(PersonaGameTurn.normEmo("不存在")).isEmpty();
    }

    @Test
    @DisplayName("clueConstraintFor：codenames 出提示词、pictionary 猜答案，两套约束不能混")
    void clueConstraintDiffersByGame() {
        assertThat(PersonaGameTurn.clueConstraintFor("codenames")).contains("出提示词");
        assertThat(PersonaGameTurn.clueConstraintFor("pictionary")).contains("猜答案");
        assertThat(PersonaGameTurn.clueConstraintFor("chess")).contains("出提示词");
    }

    @Test
    @DisplayName("pickPersonaBrief：抽出来太短就回退全文（不能让她残缺）")
    void briefFallsBackWhenTooShort() {
        assertThat(PersonaGameTurn.pickPersonaBrief("# t\n\n## 一、短\n短")).isEqualTo("## 一、短\n短");
        assertThat(PersonaGameTurn.pickPersonaBrief("")).isEmpty();
    }

    @Test
    @DisplayName("image：只认 data:image/png;base64,，其它图片来源一律忽略")
    void imageIsForwardedOnlyForPngDataUrl() {
        Scripted llm = new Scripted().thenReply("{\"actions\":[\"c1\"],\"line\":\"看到啦\",\"emotion\":\"happy\"}");
        PersonaGameTurn turn = engine(PersonaState.fresh(), llm, fixed(), 1_000);
        ObjectNode body = legal("c1");
        body.put("image", "https://example.com/x.png");

        turn.game(body);

        assertThat(llm.requests.get(0).messages().get(1).get("content")).isInstanceOf(String.class);
    }
}
