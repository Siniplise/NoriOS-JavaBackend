package net.siniplise.noriosbackend.persona.memory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

import net.siniplise.noriosbackend.persona.state.PersonaState;

import tools.jackson.databind.JsonNode;

/**
 * 记忆召回（{@code n_llm.js:424-461} 的 {@code W} / {@code relWeight} / {@code retrieve}）。
 *
 * <h2>打分公式（照抄，不"优化"）</h2>
 * <pre>
 * sem  = cosine(emb(query), emb(card)) * 0.6 + jaccard(bigrams(query), bigrams(card)) * 0.4
 * emo  = 1 - (|cur.v - card.v| + |cur.a - card.a|) / 2
 * score = (0.30*sem + 0.25*emo + 0.20*relWeight + 0.15*有剧情锚点
 *          + 0.10*(时间衰减 + 随机抖动) + 0.12*min(关键词命中数, 3))
 *         * (0.4 + importance)
 * </pre>
 *
 * <h2>为什么保留了那点随机性</h2>
 * {@code rand = random()*0.1} 让"分数接近的两张卡"每轮顺序略有不同，
 * 避免每回合都想起同一条。它是**加权项而不是排序后打乱**：随机只影响
 * 时间维（0~0.1 分），不会盖过语义维。单测里把 random 钉死即可复现。
 *
 * <h2>相关性权重 relWeight</h2>
 * {@code trust*0.45 + intimacy*0.45 + (1-fear)*0.10}：关系越近、越不怕，
 * 整体相关性基线越高 —— 这是"她愿意想起他"的数学表达，不是无关紧要的常数。
 */
public final class Retriever {

    /** 五项权重（{@code n_llm.js:424}）。 */
    public static final double W_SEM = 0.30;
    public static final double W_EMO = 0.25;
    public static final double W_REL = 0.20;
    public static final double W_PLOT = 0.15;
    public static final double W_TIME = 0.10;

    /** 默认召回条数（{@code retrieve(query)} 的 topK 缺省值）。 */
    public static final int DEFAULT_TOP_K = 4;

    /** 连带勾起的上限（{@code expand.slice(0,3)}）。 */
    public static final int MAX_EXPAND = 3;

    private final PersonaState state;
    private final LongSupplier nowMs;
    private final DoubleSupplier random;

    /** 生产用：系统时钟 + 线程本地随机。 */
    public Retriever(PersonaState state) {
        this(state, System::currentTimeMillis, () -> ThreadLocalRandom.current().nextDouble());
    }

    /** 单测用：钉死时间与随机数。 */
    public Retriever(PersonaState state, LongSupplier nowMs, DoubleSupplier random) {
        this.state = state;
        this.nowMs = nowMs;
        this.random = random;
    }

    /** 检索结果：主命中 + 被连带勾起的（都按分数降序）。 */
    public record Retrieval(List<Hit> hits, List<Hit> expand) {

        public Retrieval {
            hits = List.copyOf(hits);
            expand = List.copyOf(expand);
        }

        public static Retrieval empty() {
            return new Retrieval(List.of(), List.of());
        }

        public boolean isEmpty() {
            return hits.isEmpty() && expand.isEmpty();
        }

        /** 检索前几名的 id，日志用。 */
        public String ids() {
            List<String> out = new ArrayList<>();
            for (Hit h : hits) {
                out.add(MemoryCards.text(h.card(), "id"));
            }
            return String.join(",", out);
        }
    }

    /** 相关性基线（{@code relWeight}）。 */
    public double relWeight() {
        JsonNode p = state.root().path("persona");
        double trust = p.path("trust").asDouble(0);
        double intimacy = p.path("intimacy").asDouble(0);
        double fear = p.path("fear").asDouble(0);
        return trust * 0.45 + intimacy * 0.45 + (1 - fear) * 0.10;
    }

    public Retrieval retrieve(String query) {
        return retrieve(query, DEFAULT_TOP_K);
    }

    /**
     * 按 {@code query} 召回 {@code topK} 张卡，并把前两张各自"最像的两条邻居"作为 expand 带出。
     *
     * <p>expand 的存在意义：主命中只按查询词算分，会把"当时一起发生、但字面不同"的卡漏掉。
     * 所以从第一、二名出发走一步图（每条边只能带出两张），最多带 3 条 ——
     * 多了就冲淡主命中，这也是源实现选 3 的原因。</p>
     */
    public Retrieval retrieve(String query, int topK) {
        JsonNode memories = state.memories();
        if (memories.isEmpty()) {
            return Retrieval.empty();
        }
        int k = topK > 0 ? topK : DEFAULT_TOP_K;
        float[] q = Embedder.emb(query);
        double curV = state.valence();
        double curA = state.arousal();
        double rel = relWeight();
        List<String> kw = Embedder.keywords(query);
        Set<String> qb = Embedder.bigrams(query);
        long now = nowMs.getAsLong();

        List<Hit> scored = new ArrayList<>();
        for (JsonNode m : memories) {
            double lex = Embedder.cosine(q, MemoryCards.embOf(m));
            Set<String> cardBigrams = Embedder.bigrams(
                    MemoryCards.text(m, "summary") + " " + joinFacts(m));
            double jac = Embedder.jaccard(qb, cardBigrams);
            double sem = lex * 0.6 + jac * 0.4;

            String cardText = MemoryCards.text(m, "summary") + " " + joinFactsNoSeparator(m);
            int kwh = 0;
            for (String w : kw) {
                if (cardText.contains(w)) {
                    kwh++;
                }
            }
            EmotionSpace.Va va = EmotionSpace.vaOfCard(m.get("nori"));
            double emo = 1 - (Math.abs(curV - va.v()) + Math.abs(curA - va.a())) / 2;

            long at = m.path("at").asLong(0);
            double days = (now - at) / 86400000.0;
            double dec = Math.exp(-days / 30.0);
            double rand = random.getAsDouble() * 0.1;
            boolean hasPlot = m.hasNonNull("arg");

            double score = (W_SEM * sem + W_EMO * emo + W_REL * rel
                    + W_PLOT * (hasPlot ? 1 : 0) + W_TIME * (dec + rand)
                    + 0.12 * Math.min(kwh, 3)) * (0.4 + m.path("importance").asDouble(0));
            scored.add(Hit.of(m, score, sem, emo, kwh));
        }
        // 稳定排序：分数相等时保持 memories 里的先后（JS 的 Array#sort 从 ES2019 起也稳定）
        scored.sort(Comparator.comparingDouble(Hit::score).reversed());
        List<Hit> hits = new ArrayList<>(scored.subList(0, Math.min(k, scored.size())));

        Set<String> seen = new LinkedHashSet<>();
        for (Hit h : hits) {
            seen.add(MemoryCards.text(h.card(), "id"));
        }
        List<Hit> expand = new ArrayList<>();
        for (Hit h : hits.subList(0, Math.min(2, hits.size()))) {
            String id = MemoryCards.text(h.card(), "id");
            List<JsonNode> edges = new ArrayList<>();
            for (JsonNode l : state.links()) {
                if (id.equals(MemoryCards.text(l, "a")) || id.equals(MemoryCards.text(l, "b"))) {
                    edges.add(l);
                }
            }
            edges.sort(Comparator.comparingDouble((JsonNode l) -> l.path("w").asDouble(0)).reversed());
            for (JsonNode l : edges.subList(0, Math.min(2, edges.size()))) {
                String other = id.equals(MemoryCards.text(l, "a"))
                        ? MemoryCards.text(l, "b") : MemoryCards.text(l, "a");
                if (seen.contains(other)) {
                    continue;
                }
                JsonNode mm = findMemory(other);
                if (mm == null) {
                    continue; // 悬空边：目标卡已被裁掉。此时不标记 seen，与源实现一致
                }
                seen.add(other);
                expand.add(Hit.expanded(mm, h.score() * 0.7 * l.path("w").asDouble(0),
                        MemoryCards.text(l, "type")));
            }
        }
        if (expand.size() > MAX_EXPAND) {
            expand = new ArrayList<>(expand.subList(0, MAX_EXPAND));
        }
        return new Retrieval(hits, expand);
    }

    private JsonNode findMemory(String id) {
        for (JsonNode m : state.memories()) {
            if (id.equals(MemoryCards.text(m, "id"))) {
                return m;
            }
        }
        return null;
    }

    /** {@code facts.join(' ')}：facts 之间一个空格。 */
    private static String joinFacts(JsonNode m) {
        return String.join(" ", facts(m));
    }

    /** {@code facts.join('')}：关键词匹配那份**不加**空格（源实现就两种拼法并存）。 */
    private static String joinFactsNoSeparator(JsonNode m) {
        return String.join("", facts(m));
    }

    private static List<String> facts(JsonNode m) {
        JsonNode facts = m == null ? null : m.get("facts");
        if (facts == null || !facts.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(facts.size());
        for (JsonNode f : facts) {
            out.add(f.isNull() ? "" : f.asString());
        }
        return out;
    }

    /** 诊断：把 {@code hits} 展开成 {@code id=score} 列表，方便日志与测试断言。 */
    public static List<String> describe(List<Hit> hits) {
        List<String> out = new ArrayList<>();
        Set<String> guard = new HashSet<>();
        for (Hit h : hits) {
            String id = MemoryCards.text(h.card(), "id");
            if (guard.add(id)) {
                out.add(id + "=" + h.score());
            }
        }
        return out;
    }
}
