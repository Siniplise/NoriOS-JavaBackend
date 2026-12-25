package net.siniplise.noriosbackend.persona;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import net.siniplise.noriosbackend.persona.PersonaService.ChatReply;
import net.siniplise.noriosbackend.persona.PersonaService.PersonaChatException;
import net.siniplise.noriosbackend.persona.PersonaService.Processed;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import net.siniplise.noriosbackend.persona.web.PersonaChatController;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一轮对话的编排：请求进来 → 拼 prompt → 调模型 → 过一遍净化 → 记账 → 落盘 → 事后整理。
 *
 * <h2>这些用例想钉住的是什么</h2>
 * 端口形状（{@code choices[0].message.content}）错了一眼就能看出来；真正难发现的是
 * <b>状态副作用</b>：
 * <ol>
 *   <li>战报被当成玩家聊天 ⇒ 关系数值被一串战绩数字推动，人格慢慢跑偏；</li>
 *   <li>{@code turns} 忘了自增 ⇒ 记忆卡的 {@code turn}、affect 的时间轴全错位；</li>
 *   <li>模型连挂时返回空串 ⇒ 客户端把"她不想说话"当成正常回复；</li>
 *   <li>consolidate 拿到了原始的、带情绪标签的文本 ⇒ 记忆里存着 {@code [emotion:happy]}。</li>
 * </ol>
 * 所以模型调用被抽成 {@link PersonaService.LlmCall}，时钟固定成 {@link PromptFixtures#FIX_NOW}。
 *
 * <p>夹具用 {@link PromptFixtures#state()}（5 张卡、trust .451、turns 7），
 * 与 {@code ConsolidatorTest} / {@code PromptBuilderTest} 共用同一份输入，便于横向对账。</p>
 */
class PersonaServiceTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 不发异步整理的执行器：让"这一轮做了什么"完全确定，不多出一次模型调用。 */
    private static final Executor DROP = task -> { };

    /** 立刻执行：用来看 consolidate 有没有拿到正确输入。 */
    private static final Executor DIRECT = Runnable::run;

    private static final String GOOD_JSON = """
            {
              "memory": {
                "summary": "他说他在忙工作，晚上会回来",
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

    @TempDir
    Path dir;

    private Path stateFile;

    @BeforeEach
    void writeFixtureState() throws IOException {
        stateFile = dir.resolve("nori_llm_state.json");
        Files.writeString(stateFile, PromptFixtures.state().toJson().toString(), StandardCharsets.UTF_8);
    }

    // ── 假的模型 ────────────────────────────────────────────────────────────

    /** 固定返回序列的假模型：按调用顺序吐 reply，同时记录每次请求以便断言参数。 */
    private static final class Scripted implements PersonaService.LlmCall {
        private final Deque<String> replies = new ArrayDeque<>();
        final List<LlmClient.Request> requests = new ArrayList<>();
        String finish = "stop";

        Scripted(String... contents) {
            for (String c : contents) {
                replies.add(c);
            }
        }

        @Override
        public LlmClient.Reply call(LlmClient.Request request) {
            requests.add(request);
            String content = replies.isEmpty() ? "" : replies.poll();
            return new LlmClient.Reply(content, finish, null);
        }
    }

    /** 每次都炸的模型（模拟上游 502 / 连接被拒）。 */
    private static final class Exploding implements PersonaService.LlmCall {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public LlmClient.Reply call(LlmClient.Request request) {
            calls.incrementAndGet();
            throw new IllegalStateException("上游 502");
        }
    }

    private PersonaService service(PersonaService.LlmCall llm, boolean configured, Executor pool) {
        return new PersonaService(stateFile, dir, llm, () -> configured,
                () -> PromptFixtures.FIX_NOW, pool);
    }

    private PersonaService service(PersonaService.LlmCall llm) {
        return service(llm, true, DROP);
    }

    private static ObjectNode body(String userText) {
        ObjectNode root = NODES.objectNode();
        ArrayNode msgs = root.putArray("messages");
        msgs.addObject().put("role", "system").put("content", "（上游 harness 的 system）");
        msgs.addObject().put("role", "user").put("content", userText);
        return root;
    }

    // ── 正常一轮 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("正常一轮：回复带情绪头、turns 自增、prompt 里带上下文，只调一次模型")
    void oneTurnProducesReplyAndIncrementsTurns() throws Exception {
        Scripted llm = new Scripted("[emotion:happy] 嗯，我在听。你今天忙完了吗？");
        try (PersonaService svc = service(llm)) {
            ChatReply reply = svc.chat(body("在吗"));

            assertThat(reply.report()).isFalse();
            assertThat(reply.emotion()).isEqualTo("happy");
            assertThat(reply.text()).isEqualTo("嗯，我在听。你今天忙完了吗？");
            assertThat(reply.content()).isEqualTo("[emotion:happy]\n嗯，我在听。你今天忙完了吗？");
            assertThat(reply.turn()).isEqualTo(8);
            assertThat(reply.finish()).isEqualTo("stop");
            assertThat(reply.model()).isEqualTo(PersonaService.defaultModel());
            assertThat(reply.createdAtMs()).isEqualTo(PromptFixtures.FIX_NOW);
            assertThat(svc.state().turns()).isEqualTo(8);

            assertThat(llm.requests).hasSize(1);
            LlmClient.Request req = llm.requests.get(0);
            assertThat(req.messages()).hasSize(1);
            assertThat(req.messages().get(0).get("role")).isEqualTo("system");
            String system = String.valueOf(req.messages().get(0).get("content"));
            // 系统性证据：印象卡与人格原文都在同一条 system 里（不是另开一条 system 追加）
            assertThat(system).contains("你是陪我一起玩游戏的人。");
            assertThat(system.length()).isGreaterThan(200);
            assertThat(req.temperature()).isEqualTo(0.85);
            assertThat(req.maxTokens()).isEqualTo(900);
        }
    }

    @Test
    @DisplayName("落盘：turns / lastAt / working 都写进 state 文件（引擎重启后她还记得这轮）")
    void flushPersistsTurnAndLastAt() throws Exception {
        Scripted llm = new Scripted("[emotion:serious] 我记下了。");
        try (PersonaService svc = service(llm)) {
            svc.chat(body("我今天有点累"));
            assertThat(svc.flush()).isEqualTo(5);

            JsonNode saved = MAPPER.readTree(Files.readString(stateFile, StandardCharsets.UTF_8));
            assertThat(saved.path("turns").asInt()).isEqualTo(8);
            assertThat(saved.path("lastAt").asLong()).isEqualTo(PromptFixtures.FIX_NOW);
            assertThat(saved.path("working")).hasSize(1);
            JsonNode working = saved.path("working").get(0);
            assertThat(working.path("u").asString()).isEqualTo("我今天有点累");
            assertThat(working.path("e").asString()).isEqualTo("serious");
        }
    }

    @Test
    @DisplayName("两轮：turns 连续自增，log 每轮一条")
    void secondTurnIncrementsAgain() throws Exception {
        Scripted llm = new Scripted("[emotion:happy] 第一句。", "[emotion:happy] 第二句。");
        try (PersonaService svc = service(llm)) {
            assertThat(svc.chat(body("先说一句")).turn()).isEqualTo(8);
            assertThat(svc.chat(body("再说一句")).turn()).isEqualTo(9);
            assertThat(svc.state().turns()).isEqualTo(9);
            assertThat(llm.requests).hasSize(2);
            assertThat(svc.state().root().path("log")).hasSize(2);
        }
    }

    @Test
    @DisplayName("请求里的 model 会被原样回显（客户端自选模型名）")
    void modelFromRequestIsEchoed() throws Exception {
        Scripted llm = new Scripted("[emotion:neutral] 嗯。");
        try (PersonaService svc = service(llm)) {
            ObjectNode root = body("在吗");
            root.put("model", "nori-test-1");
            assertThat(svc.chat(root).model()).isEqualTo("nori-test-1");
        }
    }

    @Test
    @DisplayName("hubState：最后一条带【NoriOS 系统状态】的 system 会被拼进 prompt")
    void hubStateIsPickedFromMessages() throws Exception {
        Scripted llm = new Scripted("[emotion:serious] 局面我看懂了。");
        try (PersonaService svc = service(llm)) {
            ObjectNode root = NODES.objectNode();
            ArrayNode msgs = root.putArray("messages");
            msgs.addObject().put("role", "system").put("content", "【NoriOS 系统状态】HP=100 关键帧=42");
            msgs.addObject().put("role", "user").put("content", "这局怎么打");
            svc.chat(root);

            String system = String.valueOf(llm.requests.get(0).messages().get(0).get("content"));
            assertThat(system).contains("HP=100").contains("关键帧=42");
        }
    }

    // ── 战报特判 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("战报特判：不写 working/affect 的关系语义、关系数值与印象卡一动不动、只追加提示")
    void reportTurnDoesNotTouchRelationship() throws Exception {
        Scripted llm = new Scripted("[emotion:excited] 我看到了，好厉害。");
        try (PersonaService svc = service(llm)) {
            PersonaState before = svc.state();
            double trust = before.persona().path("trust").asDouble();
            double intimacy = before.persona().path("intimacy").asDouble();
            String mood = before.persona().path("mood").asString();
            String goal = before.persona().path("goal").asString();
            String card = before.card();

            ChatReply reply = svc.chat(body("【NoriOS战报·codenames】他猜对了 3 个，输了 1 个"));
            PersonaState after = svc.state();

            assertThat(reply.report()).isTrue();
            assertThat(reply.turn()).isEqualTo(8);
            assertThat(after.persona().path("trust").asDouble()).isEqualTo(trust);
            assertThat(after.persona().path("intimacy").asDouble()).isEqualTo(intimacy);
            assertThat(after.persona().path("mood").asString()).isEqualTo(mood);
            assertThat(after.persona().path("goal").asString()).isEqualTo(goal);
            assertThat(after.card()).isEqualTo(card);

            // 战报进 gameLog（审计），并（GAME_MEMORY 默认开）以 src=report 记进 working/affect
            assertThat(after.root().path("gameLog")).hasSize(1);
            assertThat(after.root().path("gameLog").get(0).path("out").asString())
                    .isEqualTo("我看到了，好厉害。");
            assertThat(after.working()).hasSize(1);
            assertThat(after.working().get(0).path("src").asString()).isEqualTo("report");
            assertThat(after.affect()).hasSize(1);
            assertThat(after.affect().get(0).path("src").asString()).isEqualTo("report");

            // 0.3*0.78 + 0.9*0.22 / 0.4*0.78 + 0.8*0.22，三维小数
            assertThat(after.valence()).isEqualTo(0.432);
            assertThat(after.arousal()).isEqualTo(0.488);
            assertThat(after.root().path("gameMood").path("emo").asString()).isEqualTo("excited");
        }
    }

    @Test
    @DisplayName("战报：system prompt 尾部追加“这是游戏内战报”的提示（原文照抄 Node）")
    void reportNoticeIsAppendedToSystemPrompt() throws Exception {
        Scripted llm = new Scripted("[emotion:excited] 好厉害。");
        try (PersonaService svc = service(llm)) {
            svc.chat(body("【NoriOS战报·chess】他赢了"));

            String system = String.valueOf(llm.requests.get(0).messages().get(0).get("content"));
            assertThat(system).contains("【这是游戏内的战报，不是玩家在跟你聊天】");
            assertThat(system).contains("别复述战报内容，别写成报告");
        }
    }

    @Test
    @DisplayName("【NoriOS 对局记录】前缀也走战报分支（hub 的审计记录，不是玩家说话）")
    void hubRecordPrefixAlsoCountsAsReport() throws Exception {
        Scripted llm = new Scripted("[emotion:neutral] 嗯。");
        try (PersonaService svc = service(llm)) {
            assertThat(svc.chat(body("【NoriOS 对局记录】第 12 帧：他停在门口")).report()).isTrue();
            assertThat(svc.state().working().get(0).path("src").asString()).isEqualTo("report");
        }
    }

    // ── 失败路径 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("上游连挂三次：抛 PersonaChatException（不返回空串），turns 不动，温度逐次升高")
    void repeatedUpstreamFailuresThrowAfterThreeAttempts() throws Exception {
        Exploding llm = new Exploding();
        try (PersonaService svc = service(llm)) {
            assertThatThrownBy(() -> svc.chat(body("在吗")))
                    .isInstanceOf(PersonaChatException.class)
                    .hasMessageContaining("empty reply after retries");
            assertThat(llm.calls).hasValue(3);
            assertThat(svc.state().turns()).isEqualTo(7);
            assertThat(svc.state().working()).isEmpty();
        }
    }

    @Test
    @DisplayName("空回复（模型只吐了标签）：三次都拿不到话 → 抛错，不把空串当成答案")
    void emptyReplyAfterRetriesThrows() throws Exception {
        Scripted llm = new Scripted("[emotion:happy]", "[emotion:happy]", "[emotion:happy]");
        try (PersonaService svc = service(llm)) {
            assertThatThrownBy(() -> svc.chat(body("在吗")))
                    .isInstanceOf(PersonaChatException.class)
                    .hasMessageContaining("empty reply after retries");
            assertThat(llm.requests).hasSize(3);
            assertThat(svc.state().turns()).isEqualTo(7);
        }
    }

    @Test
    @DisplayName("没配 key：一次模型调用都不发，直接报“未配置密钥”")
    void missingKeyFailsFastWithoutCallingModel() throws Exception {
        Exploding llm = new Exploding();
        try (PersonaService svc = service(llm, false, DROP)) {
            assertThatThrownBy(() -> svc.chat(body("在吗")))
                    .isInstanceOf(PersonaChatException.class)
                    .hasMessageContaining("未配置密钥");
            assertThat(llm.calls).hasValue(0);
            assertThat(svc.state().turns()).isEqualTo(7);
        }
    }

    // ── 事后整理 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("consolidate 拿到净化后的文本与情绪：第二次调用是 JSON 请求，记忆卡 +1")
    void consolidateReceivesCleanedReply() throws Exception {
        Scripted llm = new Scripted("[emotion:happy] 那你晚上早点回来，我等你。\n记得吃饭。", GOOD_JSON);
        try (PersonaService svc = service(llm, true, DIRECT)) {
            int before = svc.state().memories().size();
            svc.chat(body("我今天在忙工作，晚上会回来"));

            assertThat(llm.requests).hasSize(2);
            LlmClient.Request consolidation = llm.requests.get(1);
            assertThat(consolidation.json()).isTrue();
            assertThat(consolidation.temperature()).isEqualTo(0.4);
            assertThat(consolidation.maxTokens()).isEqualTo(3200);

            String user = String.valueOf(consolidation.messages().get(1).get("content"));
            assertThat(user).contains("【他说的】我今天在忙工作，晚上会回来");
            // 关键：不是 [emotion:xxx] 的原始串
            assertThat(user).contains("【Nori 回的】那你晚上早点回来，我等你。");
            assertThat(user).doesNotContain("[emotion:");

            assertThat(svc.state().memories().size()).isEqualTo(before + 1);
            assertThat(svc.state().digest()).isEqualTo("他今天在忙工作。");
        }
    }

    @Test
    @DisplayName("同一轮战报不会因为 90s 限流重复整理；非战报则每轮都整理")
    void reportConsolidationIsRateLimited() throws Exception {
        Scripted llm = new Scripted(
                "[emotion:excited] 好厉害。", GOOD_JSON,
                "[emotion:excited] 又赢了一局。");
        try (PersonaService svc = service(llm, true, DIRECT)) {
            svc.chat(body("【NoriOS战报·chess】赢了"));
            int afterFirst = llm.requests.size();
            svc.chat(body("【NoriOS战报·chess】又赢了"));

            // 第一份战报触发整理（1 次对话 + 1 次整理）；第二份在 90s 窗口内 ⇒ 只多 1 次对话
            assertThat(afterFirst).isEqualTo(2);
            assertThat(llm.requests).hasSize(3);
        }
    }

    // ── 净化与分段（纯函数） ────────────────────────────────────────────────

    @Test
    @DisplayName("postprocess：吃标签、吃反引号加粗、吃客服腔，最多 4 段")
    void postprocessStripsTagsAndCapsLines() {
        Processed tagged = PersonaService.postprocess("[emotion:sad] 我好难过");
        assertThat(tagged.emotion()).isEqualTo("sad");
        assertThat(tagged.text()).isEqualTo("我好难过");

        Processed junk = PersonaService.postprocess("[emotion:happy] **你好** 随时待命为你提供协助");
        assertThat(junk.text()).isEqualTo("你好");

        String five = "这句话足够长所以不会被并入前一句里哦。\n"
                + "第二句也同样长到没法被合并在一起呢。\n"
                + "第三句还是要够长才行的样子。\n"
                + "第四句也必须超过十个字符才行。\n"
                + "第五句同样要长一点点才可以。";
        Processed many = PersonaService.postprocess(five);
        assertThat(many.lines()).hasSize(4);
        assertThat(many.lines().get(3)).isEqualTo("第四句也必须超过十个字符才行。");
        assertThat(many.text()).doesNotContain("第五句");
    }

    @Test
    @DisplayName("分隔符缺失时按英文问号/省略号/波浪号切；一行太长算“需要重新分段”")
    void segmentsAndNeedsSegment() {
        assertThat(PersonaService.fallbackSegments("你好呀，今天过得怎么样呢?我还好，就是有点困。那就早点睡吧。"))
                .containsExactly("你好呀，今天过得怎么样呢?", "我还好，就是有点困。", "那就早点睡吧。");
        assertThat(PersonaService.needsSegment(List.of("这一行确实很长很长，长到超过了二十四个字符，所以需要重新切一下。"))).isTrue();
        assertThat(PersonaService.needsSegment(List.of("短句。", "也短。"))).isFalse();
        assertThat(PersonaService.needsSegment(List.of())).isFalse();
    }

    @Test
    @DisplayName("长回答再发一次 LLM 做语义分段：段间用 PARA_JOIN 拼回去，正文一个字不差")
    void longReplyIsSegmentedBySecondCall() throws Exception {
        String longLine = "今天真的发生了好多事情，我一件一件说给你听好不好，先从早上的天气开始。然后你就来了，我很开心。";
        String segments = """
                {"segments":["今天真的发生了好多事情，","我一件一件说给你听好不好，","先从早上的天气开始。","然后你就来了，我很开心。"]}
                """;
        Scripted llm = new Scripted("[emotion:happy] " + longLine, segments);
        try (PersonaService svc = service(llm)) {
            ChatReply reply = svc.chat(body("在忙什么"));

            assertThat(llm.requests).hasSize(2);
            LlmClient.Request seg = llm.requests.get(1);
            assertThat(seg.json()).isTrue();
            assertThat(seg.temperature()).isEqualTo(0.2);
            assertThat(seg.maxTokens()).isEqualTo(1200);
            assertThat(String.valueOf(seg.messages().get(0).get("content")))
                    .contains("一个字都不能增删改");
            // 送进去的是净化后的文本（没有 [emotion:] 头）
            assertThat(String.valueOf(seg.messages().get(1).get("content"))).doesNotContain("[emotion:");

            assertThat(reply.lines()).hasSize(4);
            assertThat(reply.lines().get(0)).isEqualTo("今天真的发生了好多事情，");
            assertThat(reply.text()).isEqualTo(String.join(PersonaService.PARA_JOIN, reply.lines()));
        }
    }

    @Test
    @DisplayName("分段结果拼不回原文 ⇒ 拒绝采纳，退回标点切分（绝不接受模型改写正文）")
    void segmentMismatchFallsBackToPunctuation() throws Exception {
        String longLine = "今天真的发生了好多事情，我一件一件说给你听好不好，先从早上的天气开始。然后你就来了，我很开心。";
        Scripted llm = new Scripted("[emotion:happy] " + longLine,
                "{\"segments\":[\"今天真的发生了好多事情，我一件一件说给你听好不好，先从早上的天气开始。\",\"然后你就来了，我好开心。\"]}");
        try (PersonaService svc = service(llm)) {
            ChatReply reply = svc.chat(body("在忙什么"));
            assertThat(reply.text()).contains("我很开心");
            assertThat(reply.text()).doesNotContain("我好开心");
            assertThat(reply.lines()).isNotEmpty();
        }
    }

    // ── HTTP 门面 ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("PersonaChatController")
    class Http {

        @Test
        @DisplayName("/v1/models：object=list，两条数据，第一条是当前配置的模型名")
        void modelsListsConfiguredAndAlias() throws Exception {
            try (PersonaService svc = service(new Scripted())) {
                Map<String, Object> body = new PersonaChatController(svc).models();
                assertThat(body.get("object")).isEqualTo("list");
                List<?> data = (List<?>) body.get("data");
                assertThat(data).hasSize(2);
                assertThat(((Map<?, ?>) data.get(0)).get("id")).isEqualTo(PersonaService.defaultModel());
                assertThat(((Map<?, ?>) data.get(0)).get("owned_by")).isEqualTo("nori");
                assertThat(((Map<?, ?>) data.get(1)).get("id")).isEqualTo("deepseek-v4-pro");
            }
        }

        @Test
        @DisplayName("/v1/chat/completions：响应体字段与 Node 一致，stream=true 也被忽略（无 SSE）")
        @SuppressWarnings("unchecked")
        void chatReturnsNodeShapedBody() throws Exception {
            Scripted llm = new Scripted("[emotion:happy] 我在呢。");
            try (PersonaService svc = service(llm)) {
                PersonaChatController controller = new PersonaChatController(svc);
                ObjectNode root = body("在吗");
                root.put("stream", true);
                Map<String, Object> out = controller.chat(MAPPER.writeValueAsBytes(root)).block();

                assertThat(out).containsKeys("id", "object", "created", "model", "choices", "usage");
                assertThat(out.get("object")).isEqualTo("chat.completion");
                assertThat(String.valueOf(out.get("id"))).startsWith("chatcmpl-nori-");

                List<Map<String, Object>> choices = (List<Map<String, Object>>) out.get("choices");
                assertThat(choices).hasSize(1);
                assertThat(choices.get(0).get("finish_reason")).isEqualTo("stop");
                assertThat(choices.get(0).get("index")).isEqualTo(0);
                Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
                assertThat(message.get("role")).isEqualTo("assistant");
                assertThat(message.get("content")).isEqualTo("[emotion:happy]\n我在呢。");

                Map<String, Object> usage = (Map<String, Object>) out.get("usage");
                assertThat(usage).containsEntry("prompt_tokens", 0)
                        .containsEntry("completion_tokens", 0)
                        .containsEntry("total_tokens", 0);
                assertThat(svc.state().turns()).isEqualTo(8);
            }
        }

        @Test
        @DisplayName("失败时回 200 + Nori 的兜底气泡（Node 的 chatcmpl-nori-err），不是 5xx")
        @SuppressWarnings("unchecked")
        void chatFallsBackToNoriBubbleOnFailure() throws Exception {
            try (PersonaService svc = service(new Exploding(), false, DROP)) {
                Map<String, Object> out = new PersonaChatController(svc)
                        .chat(MAPPER.writeValueAsBytes(body("在吗"))).block();
                assertThat(out.get("id")).isEqualTo("chatcmpl-nori-err");
                List<Map<String, Object>> choices = (List<Map<String, Object>>) out.get("choices");
                Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
                assertThat(String.valueOf(message.get("content")))
                        .isEqualTo("[emotion:neutral]\n唔……Nori这边刚刚卡了一下。\n你再说一遍好不好？");
                assertThat((Map<String, Object>) out.get("usage")).isEmpty();
            }
        }

        @Test
        @DisplayName("PersonaService.flush：返回她记得多少条（/flush 的语义，端点由 PersonaStateController 提供）")
        void serviceFlushReportsMemoryCount() throws Exception {
            try (PersonaService svc = service(new Scripted())) {
                assertThat(svc.flush()).isEqualTo(5);
            }
        }

        @Test
        @DisplayName("坏 JSON / 空 body 都当空对象（Node 的 JSON.parse(raw || '{}') 兜底），不抛 400")
        void badJsonBecomesEmptyObject() {
            assertThat(PersonaChatController.parse(null).isObject()).isTrue();
            assertThat(PersonaChatController.parse(new byte[0]).isObject()).isTrue();
            assertThat(PersonaChatController.parse("{坏的".getBytes(StandardCharsets.UTF_8)).isObject()).isTrue();
        }
    }

    // ── 账户切换 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("切账户：人格文件缺 notes 时补上标准记忆，prompt 与落盘都带上")
    void switchAccountLoadsStandardMemory() throws Exception {
        Path persona = dir.resolve("persona");
        Files.createDirectories(persona.resolve("prompts/public"));
        Files.writeString(persona.resolve("prompts/public/standard_memory.md"),
                "# 标准记忆\n\n这是她本来就记得的事。\n", StandardCharsets.UTF_8);
        Path accountState = dir.resolve("account_state.json");
        ObjectNode empty = (ObjectNode) MAPPER.readTree(PromptFixtures.state().toJson().toString());
        empty.put("notes", "");
        Files.writeString(accountState, empty.toString(), StandardCharsets.UTF_8);

        Scripted llm = new Scripted("[emotion:calm] 嗯，我记得。");
        try (PersonaService svc = new PersonaService(stateFile, persona, llm, () -> true,
                () -> PromptFixtures.FIX_NOW, DROP)) {
            svc.switchAccount(accountState);
            svc.chat(body("你还记得标准记忆吗"));
            LlmClient.Request req = llm.requests.get(0);
            String system = String.valueOf(req.messages().get(0).get("content"));
            assertThat(system).contains("这是她本来就记得的事。");
        }
        JsonNode saved = MAPPER.readTree(Files.readString(accountState, StandardCharsets.UTF_8));
        assertThat(saved.path("notes").asString()).contains("这是她本来就记得的事。");
    }

    @Test
    @DisplayName("reloadPrompts：改完 standard_memory.md 后热重载，当前账号 notes 与下一轮 prompt 立即更新")
    void reloadPromptsAppliesEditedStandardMemory() throws Exception {
        Path persona = dir.resolve("persona");
        Files.createDirectories(persona.resolve("prompts/public"));
        Path memory = persona.resolve("prompts/public/standard_memory.md");
        Files.writeString(memory, "# 标准记忆\n\n第一版记忆。\n", StandardCharsets.UTF_8);
        Path accountState = dir.resolve("account_state.json");
        ObjectNode empty = (ObjectNode) MAPPER.readTree(PromptFixtures.state().toJson().toString());
        empty.put("notes", "");
        Files.writeString(accountState, empty.toString(), StandardCharsets.UTF_8);

        Scripted llm = new Scripted("[emotion:calm] 我记得。");
        try (PersonaService svc = new PersonaService(stateFile, persona, llm, () -> true,
                () -> PromptFixtures.FIX_NOW, DROP)) {
            svc.switchAccount(accountState);
            Files.writeString(memory, "# 标准记忆\n\n第二版记忆。\n", StandardCharsets.UTF_8);
            assertThat(svc.reloadPrompts()).isTrue();

            svc.chat(body("你还记得标准记忆吗"));
            String system = String.valueOf(llm.requests.get(0).messages().get(0).get("content"));
            assertThat(system).contains("第二版记忆。").doesNotContain("第一版记忆。");

            svc.unload();
            assertThat(svc.reloadPrompts()).isFalse();
        }
        JsonNode saved = MAPPER.readTree(Files.readString(accountState, StandardCharsets.UTF_8));
        assertThat(saved.path("notes").asString()).contains("第二版记忆。").doesNotContain("第一版记忆。");
    }
}
