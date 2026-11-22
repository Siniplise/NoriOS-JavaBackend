package net.siniplise.noriosbackend.persona.memory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import net.siniplise.noriosbackend.persona.state.PersonaState;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 记忆卡的建卡、连边、访问计数（{@code n_llm.js:395-464} —— {@code mkCard} / {@code linkCards} / {@code rememberCard}）。
 *
 * <h2>为什么连边值得单独写这么一段</h2>
 * 卡片不是孤立的：{@code linkCards()} 在新卡落库时和旧卡算两件事 ——
 * 情绪像不像（emo）、字面像不像（sem）。情绪差 &lt; 0.45 就归到 {@code emotion_cluster}，
 * 否则字面够近（&gt; 0.30）归 {@code causal}，两样都不够也**必须**挂一条 {@code related} 到最像的那张。
 * 最后这条是硬要求（源注释：never leave an orphan card）——孤儿卡在
 * {@code retrieve()} 的 expand 阶段永远勾不出来，等于写了没人读。
 *
 * <p>所有方法都直接读写 {@link PersonaState}（JS 侧同样操作全局 {@code S}），
 * 但时间的来源是参数，随机数也是参数 —— 单测里能钉死到毫秒和指定值。</p>
 */
public final class MemoryCards {

    /** 边数上限（{@code n_llm.js:423}）：超了就按权重降序砍尾。 */
    public static final int MAX_LINKS = 1500;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private MemoryCards() {
    }

    /**
     * 建卡参数（{@code mkCard} 的解构入参）。
     *
     * <p>用不可变 record + {@code with*} 而不是 13 个位置参数：调用点在
     * {@code Consolidator} 里，参数一多最容易把 facts 和 entities 传反，
     * 而且谁都能看出来哪些字段没给。</p>
     */
    public record CardSpec(String summary, List<String> facts, Double importance, Integer turn,
                           JsonNode noriEmo, String noriTag, JsonNode playerEmo, JsonNode d,
                           List<String> entities, JsonNode arg) {

        public static CardSpec of(String summary) {
            return new CardSpec(summary, List.of(), null, null, null, null, null, null, List.of(), null);
        }

        public CardSpec withFacts(List<String> v) {
            return new CardSpec(summary, v, importance, turn, noriEmo, noriTag, playerEmo, d, entities, arg);
        }

        public CardSpec withImportance(Double v) {
            return new CardSpec(summary, facts, v, turn, noriEmo, noriTag, playerEmo, d, entities, arg);
        }

        public CardSpec withTurn(Integer v) {
            return new CardSpec(summary, facts, importance, v, noriEmo, noriTag, playerEmo, d, entities, arg);
        }

        public CardSpec withNori(JsonNode emo, String tag) {
            return new CardSpec(summary, facts, importance, turn, emo, tag, playerEmo, d, entities, arg);
        }

        public CardSpec withPlayer(JsonNode emo) {
            return new CardSpec(summary, facts, importance, turn, noriEmo, noriTag, emo, d, entities, arg);
        }

        public CardSpec withEntities(List<String> v) {
            return new CardSpec(summary, facts, importance, turn, noriEmo, noriTag, playerEmo, d, v, arg);
        }

        public CardSpec withArg(JsonNode v) {
            return new CardSpec(summary, facts, importance, turn, noriEmo, noriTag, playerEmo, d, entities, v);
        }

        public CardSpec withData(JsonNode v) {
            return new CardSpec(summary, facts, importance, turn, noriEmo, noriTag, playerEmo, v, entities, arg);
        }
    }

    /**
     * 建一张记忆卡（{@code mkCard}）。
     *
     * <p>三处容易被"顺手优化"掉、但一改就变行为的细节：</p>
     * <ul>
     *   <li>{@code turn} 传 0 等价于没传（JS 的 {@code turn || S.turns}），会落到当前轮次；</li>
     *   <li>嵌入用的是**完整** summary 与**全部** facts，而落库的 summary/facts 是截断版
     *       （120 / 6）。即"存进去的"和"参与检索的"不是同一段文本 —— 照抄。</li>
     *   <li>{@code importance == null} 才取 0.5；显式的 0 是合法值，不能被当成缺省。</li>
     * </ul>
     *
     * @param nowMs  当前毫秒（决定 {@code id} 与 {@code at}）
     * @param random [0,1) 的随机数，只用于 id 后缀
     */
    public static ObjectNode mkCard(PersonaState state, CardSpec spec, long nowMs, double random) {
        String summary = spec.summary() == null ? "" : spec.summary();
        List<String> factsIn = spec.facts() == null ? List.of() : spec.facts();
        List<String> entitiesIn = spec.entities() == null ? List.of() : spec.entities();

        ObjectNode card = NODES.objectNode();
        card.put("id", newId(nowMs, random));
        int turn = spec.turn() == null || spec.turn() == 0 ? state.turns() : spec.turn();
        card.put("turn", turn);
        card.put("at", nowMs);
        card.put("summary", slice(summary, 120));

        ArrayNode facts = card.putArray("facts");
        for (int i = 0; i < Math.min(6, factsIn.size()); i++) {
            facts.add(factsIn.get(i));
        }
        card.set("nori", EmotionSpace.vaObj(spec.noriEmo(), spec.noriTag()));
        card.set("player", EmotionSpace.vaObj(spec.playerEmo(), null));
        card.set("d", spec.d() == null || !spec.d().isObject() ? NODES.objectNode() : spec.d());

        ArrayNode entities = card.putArray("entities");
        for (int i = 0; i < Math.min(8, entitiesIn.size()); i++) {
            entities.add(entitiesIn.get(i));
        }
        double importance = spec.importance() == null ? 0.5 : spec.importance();
        card.put("importance", Math.max(0, Math.min(1, importance)));
        card.put("access", 0);
        if (spec.arg() == null || spec.arg().isNull()) {
            card.putNull("arg");
        } else {
            card.set("arg", spec.arg());
        }

        // 检索用的嵌入：完整 summary + 全部 facts（不截断），拼接符号是单个空格
        String embSource = summary + " " + String.join(" ", factsIn);
        ArrayNode emb = card.putArray("emb");
        for (float f : Embedder.emb(embSource)) {
            emb.add((double) f);
        }
        return card;
    }

    /**
     * 新卡与既有卡连边（{@code linkCards}），返回本次新增的边数。
     *
     * <p>顺序很关键：先按"情绪 &gt; 0.55 → emotion_cluster，否则字面 &gt; 0.30 → causal"
     * 给每一张够格的旧卡连边，最后再补一条到"最像的那张"的兜底边。
     * 兜底边用的是 {@code max(rel, 0.05)}：最像的也可能一点都不像，
     * 但权重至少给 0.05 —— 免得排序时被当成 0 权重直接扔掉。</p>
     */
    public static int linkCards(PersonaState state, JsonNode newCard) {
        ArrayNode links = state.links();
        ArrayNode memories = state.memories();
        String newId = text(newCard, "id");
        float[] newEmb = embOf(newCard);
        EmotionSpace.Va a = EmotionSpace.vaOfCard(newCard.get("nori"));

        int added = 0;
        JsonNode bestCard = null;
        double bestRel = 0;
        double bestEmo = 0;

        List<JsonNode> existing = new ArrayList<>();
        iterable(memories).forEach(existing::add);
        for (JsonNode m : existing) {
            if (newId.equals(text(m, "id"))) {
                continue;
            }
            double sem = Embedder.cosine(newEmb, embOf(m));
            EmotionSpace.Va b = EmotionSpace.vaOfCard(m.get("nori"));
            double emo = 1 - (Math.abs(a.v() - b.v()) + Math.abs(a.a() - b.a())) / 2;
            double rel = sem * 0.5 + emo * 0.5;

            if (bestCard == null || rel > bestRel) {
                bestCard = m;
                bestRel = rel;
                bestEmo = emo;
            }
            if (emo > 0.55) {
                if (addEdge(links, newId, text(m, "id"), "emotion_cluster", rel)) {
                    added++;
                }
            } else if (sem > 0.30) {
                if (addEdge(links, newId, text(m, "id"), "causal", rel)) {
                    added++;
                }
            }
        }
        // 不留孤儿卡：最像的那张无论如何连一条
        if (bestCard != null) {
            String type = bestEmo > 0.55 ? "emotion_cluster" : "related";
            if (addEdge(links, newId, text(bestCard, "id"), type, Math.max(bestRel, 0.05))) {
                added++;
            }
        }
        if (links.size() > MAX_LINKS) {
            List<JsonNode> sorted = new ArrayList<>();
            iterable(links).forEach(sorted::add);
            sorted.sort(Comparator.comparingDouble((JsonNode l) -> l.path("w").asDouble(0)).reversed());
            ArrayNode trimmed = NODES.arrayNode();
            for (int i = 0; i < MAX_LINKS; i++) {
                trimmed.add(sorted.get(i));
            }
            state.setLinks(trimmed);
        }
        return added;
    }

    /**
     * 把上一轮召回过的卡片 access +1（{@code rememberCard}）。
     *
     * <p>调用点在"这一轮真的用上了这些记忆"之后（生成成功后），
     * 不是召回时 —— 召回失败也加一，就等于把没读过的卡片越推越前。</p>
     *
     * @return 被加一的条目数
     */
    public static int rememberCard(PersonaState state) {
        JsonNode lastHits = state.root().get("_lastHits");
        if (lastHits == null || !lastHits.isArray()) {
            return 0;
        }
        int n = 0;
        for (JsonNode h : iterable(lastHits)) {
            JsonNode m = h.get("m");
            if (m instanceof ObjectNode card) {
                card.put("access", card.path("access").asInt(0) + 1);
                n++;
            }
        }
        return n;
    }

    /** 卡片 id：{@code 'm' + 毫秒的 36 进制 + 4 位随机 36 进制后缀}。 */
    public static String newId(long nowMs, double random) {
        return "m" + Long.toString(nowMs, 36) + randomSuffix(random, 4);
    }

    /**
     * 复刻 {@code Math.random().toString(36).slice(2,6)}。
     *
     * <p>与 JS 的差别只在极少数随机值上（V8 会先求最短可逆十进制表示再转 36 进制，
     * 这里直接逐位乘 36）。id 只要求"够随机、不撞车"，不参与任何判定。</p>
     */
    private static String randomSuffix(double random, int digits) {
        StringBuilder sb = new StringBuilder(digits);
        double x = random;
        for (int i = 0; i < digits && x > 0; i++) {
            x *= 36;
            int d = (int) Math.floor(x);
            sb.append(Character.forDigit(d, 36));
            x -= d;
        }
        return sb.toString();
    }

    /** 双向查重后追加一条边；返回是否真的加了。 */
    private static boolean addEdge(ArrayNode links, String a, String b, String type, double w) {
        if (a.equals(b)) {
            return false;
        }
        for (JsonNode l : iterable(links)) {
            String la = text(l, "a");
            String lb = text(l, "b");
            if ((la.equals(a) && lb.equals(b)) || (la.equals(b) && lb.equals(a))) {
                return false;
            }
        }
        ObjectNode edge = links.addObject();
        edge.put("a", a);
        edge.put("b", b);
        edge.put("type", type);
        // Number(clamp01(w).toFixed(3))：三位小数，四舍五入（十进制语义，不是二进制舍入）
        double clamped = Math.max(0, Math.min(1, w));
        edge.put("w", BigDecimal.valueOf(clamped).setScale(3, RoundingMode.HALF_UP).doubleValue());
        return true;
    }

    /** 读卡片的 256 维嵌入；缺失或空当全零（cosine 得 0，不会 NaN）。 */
    static float[] embOf(JsonNode card) {
        JsonNode emb = card == null ? null : card.get("emb");
        if (emb == null || !emb.isArray() || emb.isEmpty()) {
            return new float[0];
        }
        float[] out = new float[emb.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (float) emb.get(i).asDouble(0);
        }
        return out;
    }

    /** 按 UTF-16 code unit 截断，与 JS {@code String#slice} 一致；不补省略号。 */
    static String slice(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? "" : v.asString();
    }

    /** Jackson 3 的 {@code JsonNode} 已实现 Iterable，这里只加个可读的别名。 */
    static Iterable<JsonNode> iterable(JsonNode node) {
        return node == null ? List.of() : node;
    }
}
