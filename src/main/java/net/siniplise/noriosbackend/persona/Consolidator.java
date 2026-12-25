package net.siniplise.noriosbackend.persona;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.memory.EmotionSpace;
import net.siniplise.noriosbackend.persona.memory.Hit;
import net.siniplise.noriosbackend.persona.memory.MemoryCards;
import net.siniplise.noriosbackend.persona.memory.PersonaDelta;
import net.siniplise.noriosbackend.persona.memory.Retriever;
import net.siniplise.noriosbackend.persona.prompt.PromptText;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一轮对话结束后的"事后整理"：让模型回看这一轮，写一张记忆卡、修一下关系数值、更新印象卡与远期摘要。
 *
 * <h2>为什么这件事要单独一次模型调用</h2>
 * 回复时她的注意力在"怎么接话"上，没有余力结构化地回顾。所以这一轮说完了，再用一次
 * 低温（0.4）、JSON 模式、允许思考的调用，让她像写日记一样把刚才发生的事收起来。
 * 这次调用失败不影响已经发出的回复 —— 记忆是加分的，不是必需路径。
 *
 * <h2>★ 战报与真实对话必须分开（2026-10-01 管线加固，源 B-032）</h2>
 * 「游戏后端」会直接向人格层发请求，我们不在那条链路上，加不了 {@code source} 字段，
 * 唯一可靠的信号是文本前缀 {@code 【NoriOS战报}（由我们自己的代理拼出）。分岔：
 * <ul>
 *   <li>记忆卡 <b>照写</b>：它记的是"这一局发生了什么"，是结构化事件，不是编出来的因果；</li>
 *   <li>印象卡 / 远期摘要 <b>不覆盖</b>：它们是"他是谁"的定义，必须由真实对话养出来，
 *       否则机器文本会整张重写印象卡（源事故 B-023「把你当对手」就是这么来的）；</li>
 *   <li>关系数值 / 心情 / 目标 <b>不驱动</b>：对战情绪另有一条轻量通路（applyGameAffect）。</li>
 * </ul>
 *
 * <h2>可测性</h2>
 * 模型调用是唯一的外部依赖，抽成 {@link LlmCall} 注入；时钟与随机数也注入，
 * 这样「模型返回什么 → 状态变成什么」可以完全确定性地断言，不需要 mock 框架。
 */
public final class Consolidator {

    /** 一次模型调用。生产实现直接 {@code client.chat(req).block()}，测试里换成固定返回。 */
    @FunctionalInterface
    public interface LlmCall {
        LlmClient.Reply call(LlmClient.Request request) throws Exception;
    }

    /** 战报的文本指纹：游戏后端发来的请求只有这一处可辨。 */
    public static final String REPORT_MARK = "【NoriOS战报";

    /** 允许写进人格状态的心情；angry / disgusted 会被折成 doubtful（她不记仇）。 */
    public static final Set<String> MOOD_OK = Set.of(
            "happy", "excited", "sad", "fearful", "doubtful", "surprised", "dizzy", "serious", "neutral");

    /** 记忆卡上限：超过就丢最旧的（embedding 检索的边际收益早就到顶了）。 */
    public static final int MAX_MEMORIES = 400;

    /** 语义事实上限。 */
    public static final int MAX_FACTS = 60;

    private static final int MAX_RETRIES = 3;
    private static final int MAX_TOKENS = 3200;
    private static final Pattern JSON_OBJECT = Pattern.compile("\\{[\\s\\S]*\\}");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(Consolidator.class);

    private final PersonaState state;
    private final LlmCall llm;
    private final Runnable save;
    private final LongSupplier clock;
    private final DoubleSupplier random;

    /** 生产入口：JVM 时钟 + 线程随机数，模型调用走 {@link LlmClient}，落盘走 {@code store::save}。 */
    public static Consolidator create(PersonaState state, LlmClient client, Runnable save) {
        return new Consolidator(state, req -> client.chat(req).block(), save,
                System::currentTimeMillis, () -> ThreadLocalRandom.current().nextDouble());
    }

    /** 可注入时钟 / 随机数的入口，单测用。 */
    public Consolidator(PersonaState state, LlmCall llm, Runnable save, LongSupplier clock, DoubleSupplier random) {
        this.state = state;
        this.llm = llm;
        this.save = save;
        this.clock = clock;
        this.random = random;
    }

    /**
     * 整理一轮对话。
     *
     * @param userText  他那句话（战报也是从这里识别）
     * @param noriReply 她刚回的那段
     * @param noriEmo   这一轮回复第一行的情绪标签（nori_emotion 缺失时用它兜底情绪坐标）
     * @param source    {@code "report"} 表示机器战报，其它值或 null 视为真实对话
     * @return 是否成功写入（失败时不改状态，只记日志）
     */
    public boolean consolidate(String userText, String noriReply, String noriEmo, String source) {
        String said = userText == null ? "" : userText;
        boolean fromReport = "report".equals(source) || said.startsWith(REPORT_MARK);
        try {
            List<Hit> hits = currentHits(said);
            List<Map<String, Object>> messages = new ArrayList<>();
            messages.add(message("system", PromptText.CONSOLIDATE_PROMPT));
            messages.add(message("user", userContent(said, noriReply, recentSummaries())));
            log.debug("CONSOLIDATE 召回 {} 条，战报={}", hits.size(), fromReport);

            LlmClient.Reply reply = llm.call(request(messages, 0.4, true));
            JsonNode json = safeJson(reply.content());
            for (int i = 0; json == null && i < MAX_RETRIES; i++) {
                // 最后一次不再要思考：严格 JSON 在关掉 reasoning 时可靠得多
                boolean useThink = i < 2;
                log.debug("CONSOLIDATE 重试 {} think={} finish={} len={}",
                        i + 1, useThink, reply.finish(), reply.content() == null ? 0 : reply.content().length());
                reply = llm.call(request(messages, 0.5, useThink));
                json = safeJson(reply.content());
            }
            if (json == null) {
                log.warn("CONSOLIDATE 放弃：输出无法解析 len={} raw={}",
                        reply.content() == null ? 0 : reply.content().length(), slice(reply.content(), 300));
                return false;
            }
            applyMemory(json, noriEmo);
            applyPersona(json, fromReport);
            save.run();
            log.debug("CONSOLIDATE ok mem={} links={} trust={} intimacy={} mood={}",
                    state.memories().size(), state.links().size(),
                    EmotionSpace.jsNumber(state.persona().get("trust")),
                    EmotionSpace.jsNumber(state.persona().get("intimacy")),
                    state.persona().path("mood").asString(""));
            return true;
        } catch (Exception e) {
            // 整理失败不该影响已经发出的回复；下一轮还会再整理
            log.warn("CONSOLIDATE 失败：{}", e.toString());
            return false;
        }
    }

    // ── 输入组装 ───────────────────────────────────────────────────────────

    /**
     * 用上一轮召回到的卡（她刚"想起"的那些）+ 空白 expand；没有就现场检索 3 条。
     * 复用 {@code _lastHits} 是为了让"她刚才想起的事"和"被写进记忆的事"是同一批。
     */
    List<Hit> currentHits(String userText) {
        JsonNode last = state.lastHits();
        if (last != null && last.isArray()) {
            List<Hit> hits = new ArrayList<>();
            for (JsonNode row : last) {
                JsonNode card = row.get("m");
                if (card == null || card.isNull() || !card.isObject()) {
                    continue;
                }
                hits.add(new Hit(card,
                        EmotionSpace.jsNumber(row.get("score")),
                        EmotionSpace.jsNumber(row.get("sem")),
                        EmotionSpace.jsNumber(row.get("emo")),
                        (int) EmotionSpace.jsNumber(row.get("kwh")),
                        null));
            }
            return hits;
        }
        return new Retriever(state, clock, random).retrieve(userText, 3).hits();
    }

    String recentSummaries() {
        ArrayNode memories = state.memories();
        int from = Math.max(0, memories.size() - 6);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < memories.size(); i++) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("- ").append(memories.get(i).path("summary").asString(""));
        }
        return sb.length() == 0 ? "- （暂无）" : sb.toString();
    }

    /** 与 Node 侧逐字相同的 user 消息模板：人格状态 / 上一张印象卡 / 他说 / 她回 / 最近记得的。 */
    String userContent(String userText, String noriReply, String recent) {
        ObjectNode p = state.persona();
        return "【人格状态】信任" + fixed2(p, "trust")
                + " 亲密" + fixed2(p, "intimacy")
                + " 好奇" + fixed2(p, "curiosity")
                + " 不安" + fixed2(p, "fear")
                + " 怀疑" + fixed2(p, "suspicion")
                + " 心情" + p.path("mood").asString("")
                + " 目标" + p.path("goal").asString("")
                + "\n【上一张印象卡】" + (state.card().isEmpty() ? "（无）" : state.card())
                + "\n【他说的】" + userText
                + "\n【Nori 回的】" + (noriReply == null ? "" : noriReply)
                + "\n【最近记得的】\n" + recent;
    }

    /** 等价于 JS 的 {@code Number(v).toFixed(2)}。 */
    static String fixed2(ObjectNode persona, String key) {
        return String.format(java.util.Locale.ROOT, "%.2f", EmotionSpace.jsNumber(persona.get(key)));
    }

    private static LlmClient.Request request(List<Map<String, Object>> messages, double temperature, boolean think) {
        return new LlmClient.Request(messages, temperature, MAX_TOKENS, true, think, false, 0, null);
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content == null ? "" : content);
        return m;
    }

    // ── 应用模型返回 ───────────────────────────────────────────────────────

    /** 记忆卡 + 连边 + 事实增量。战报也照写（它记的是事件本身）。 */
    void applyMemory(JsonNode json, String noriEmo) {
        JsonNode mem = json.get("memory");
        if (mem == null || !mem.isObject()) {
            return;
        }
        String summary = text(mem.get("summary"));
        if (summary.isEmpty()) {
            return;
        }
        MemoryCards.CardSpec spec = new MemoryCards.CardSpec(
                summary,
                stringList(mem.get("facts")),
                importance(mem.get("importance")),
                null,                      // turn 交给 mkCard：用当前轮次
                json.get("nori_emotion"),
                noriEmo,
                json.get("player_emotion"),
                json.get("persona_delta"),
                stringList(mem.get("entities")),
                null);
        ObjectNode card = MemoryCards.mkCard(state, spec, clock.getAsLong(), random.getAsDouble());
        ArrayNode memories = state.memories();
        memories.add(card);
        while (memories.size() > MAX_MEMORIES) {
            memories.remove(0);
        }
        MemoryCards.linkCards(state, card);

        ArrayNode facts = state.facts();
        for (String f : stringList(mem.get("facts"))) {
            if (f == null || f.isEmpty() || hasFact(facts, f)) {
                continue;
            }
            ObjectNode row = facts.addObject();
            row.put("text", slice(f, 24));
            row.put("at", clock.getAsLong());
            row.put("turn", state.turns());
        }
        while (facts.size() > MAX_FACTS) {
            facts.remove(0);
        }
    }

    /** 关系数值 / 心情 / 目标 / 情绪坐标 / 印象卡 / 远期摘要。 */
    void applyPersona(JsonNode json, boolean fromReport) {
        ObjectNode persona = state.persona();
        if (!fromReport) {
            List<String> guarded = PersonaDelta.apply(persona, json.get("persona_delta"));
            if (!guarded.isEmpty()) {
                log.debug("GUARD {}", String.join(", ", guarded));
            }
            String mood = text(json.get("mood"));
            if (!mood.isEmpty()) {
                if ("angry".equals(mood) || "disgusted".equals(mood)) {
                    mood = "doubtful";     // 她不记仇，生气落成"有点疑惑"
                }
                if (MOOD_OK.contains(mood)) {
                    persona.put("mood", mood);
                }
            }
            String goal = text(json.get("goal"));
            if (!goal.isEmpty()) {
                persona.put("goal", slice(goal, 20));
            }
        }
        // 情绪坐标两条路径都同步：对局确实带来情绪，只是不驱动关系数值
        JsonNode emo = json.get("nori_emotion");
        if (emo != null && emo.isObject()) {
            state.setValence(orDefault(emo.get("valence"), 0));
            state.setArousal(orDefault(emo.get("arousal"), 0.4));
        }
        if (!fromReport) {
            String card = text(json.get("persona_card"));
            if (!card.isEmpty()) {
                state.setCard(slice(card, 400));
                state.setCardTurn(state.turns());
            }
            String digest = text(json.get("digest"));
            if (!digest.isEmpty()) {
                state.setDigest(slice(digest, 500));
                state.setDigestTurn(state.turns());
            }
        }
    }

    // ── 工具 ───────────────────────────────────────────────────────────────

    /**
     * 解析模型输出。先当纯 JSON；失败则贪婪取第一个 {@code {} 到最后一个 {@code }} ——
     * 模型常在 JSON 前后加一句"好的，这是整理结果："。
     */
    public static JsonNode safeJson(String content) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.readTree(content);
        } catch (Exception ignored) {
            // 落到下面的贪婪提取
        }
        Matcher m = JSON_OBJECT.matcher(content);
        if (!m.find()) {
            return null;
        }
        try {
            return MAPPER.readTree(m.group());
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean hasFact(ArrayNode facts, String text) {
        for (JsonNode row : facts) {
            if (text.equals(row.path("text").asString(""))) {
                return true;
            }
        }
        return false;
    }

    static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode item : node) {
            if (item == null || item.isNull()) {
                continue;
            }
            String s = item.isString() ? item.asString() : item.toString();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** JS 里 {@code importance} 缺失走 0.5；NaN 也归到"没给"，免得整张卡变成 NaN。 */
    static Double importance(JsonNode node) {
        double v = EmotionSpace.jsNumber(node);
        return Double.isFinite(v) ? v : null;
    }

    /** 等价于 {@code Number(x) || fallback}：NaN 与 0 都落到默认值。 */
    static double orDefault(JsonNode node, double fallback) {
        double v = EmotionSpace.jsNumber(node);
        return (v == 0 || !Double.isFinite(v)) ? fallback : v;
    }

    static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isString() ? node.asString() : node.toString();
    }

    /** 等价于 {@code String(x).slice(0, n)}（按 UTF-16 码元截断，与 JS 一致）。 */
    static String slice(String s, int n) {
        if (s == null) {
            return "";
        }
        return s.length() <= n ? s : s.substring(0, n);
    }
}
