package net.siniplise.noriosbackend.persona.memory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 情绪 → 效价/唤醒度（valence / arousal）的换算表，即 {@code n_llm.js:375-393}。
 *
 * <h2>为什么要夹一层"归一化"</h2>
 * 卡片上的 {@code nori.v / nori.a} 是**另一路 LLM 的输出**，不保证落域：
 * 它会给出 2、-1.5、字符串 "0.6"、甚至 null。源实现的做法是
 * <em>先 Number() 再 isFinite 判断，最后 clamp</em>；没法解析就退回标签对应的基础值。
 * 这层夹逼必须照抄 —— 少一次 clamp，检索里 {@code 1-(|Δ|)/2} 就可能是 -30 分，
 * 那张卡永远排到末尾。
 *
 * <p>纯函数：输入 JSON 节点，输出新节点，不改入参。</p>
 */
public final class EmotionSpace {

    /** 11 个合法情绪标签 → [v, a]。与 {@code EMO_VA} 逐项一致（含顺序无关的数值）。 */
    private static final Map<String, double[]> EMO_VA = Map.ofEntries(
            Map.entry("happy", new double[]{0.8, 0.5}),
            Map.entry("excited", new double[]{0.9, 0.8}),
            Map.entry("sad", new double[]{-0.6, 0.3}),
            Map.entry("angry", new double[]{-0.5, 0.7}),
            Map.entry("fearful", new double[]{-0.7, 0.8}),
            Map.entry("disgusted", new double[]{-0.5, 0.5}),
            Map.entry("surprised", new double[]{0.2, 0.8}),
            Map.entry("doubtful", new double[]{0.0, 0.5}),
            Map.entry("dizzy", new double[]{-0.2, 0.6}),
            Map.entry("serious", new double[]{0.0, 0.4}),
            Map.entry("neutral", new double[]{0.0, 0.35}));

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private EmotionSpace() {
    }

    /** 标签 → {v, a}；未知标签退回 neutral（{@code vaOf}）。 */
    public static double[] vaOf(String emotion) {
        double[] found = emotion == null ? null : EMO_VA.get(emotion);
        return found == null ? EMO_VA.get("neutral") : found;
    }

    /**
     * 卡片上的 {@code {v, a}} 兜底读取（{@code vaOfCard}）。
     * 缺失或非数值时 v=0、a=0.4 —— 0.4 是"没事发生"的中性唤醒度，不是 0（0 代表昏睡）。
     */
    public static Va vaOfCard(JsonNode card) {
        if (card == null || !card.isObject()) {
            return new Va(0, 0.4);
        }
        double v = jsNumber(card.get("v"));
        double a = jsNumber(card.get("a"));
        return new Va(Double.isNaN(v) ? 0 : v, Double.isNaN(a) ? 0.4 : a);
    }

    /** 卡片的 {@code nori} 字段上一路读出来的两个分量。 */
    public record Va(double v, double a) {
    }

    /**
     * 把 LLM 给的情绪对象规整成卡片里的 {@code {v, a, labels}}（{@code vaObj}）。
     *
     * @param e   形如 {@code {valence, arousal, labels}}；可为 null
     * @param tag 情绪标签，作为基础值来源；仅当 e 没给数值时生效
     */
    public static ObjectNode vaObj(JsonNode e, String tag) {
        double[] base = vaOf(tag);
        ObjectNode out = NODES.objectNode();
        double v = base[0];
        double a = base[1];
        ArrayNode labels = NODES.arrayNode();
        if (e != null && e.isObject()) {
            double ev = jsNumber(e.get("valence"));
            double ea = jsNumber(e.get("arousal"));
            if (!Double.isNaN(ev)) {
                v = Math.max(-1, Math.min(1, ev));
            }
            if (!Double.isNaN(ea)) {
                a = Math.max(0, Math.min(1, ea));
            }
            JsonNode raw = e.get("labels");
            if (raw != null && raw.isArray()) {
                int n = Math.min(4, raw.size());
                for (int i = 0; i < n; i++) {
                    labels.add(asJsString(raw.get(i)));
                }
            }
        }
        out.put("v", v);
        out.put("a", a);
        out.set("labels", labels);
        return out;
    }

    /**
     * 复刻 JS 的 {@code Number(x)}：数字原样、字符串按十进制解析、null/false 当 0、
     * 缺失与无法解析当 NaN。这样"LLM 把数值写成字符串"也能过。
     */
    public static double jsNumber(JsonNode node) {
        if (node == null) {
            return Double.NaN;
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isNull()) {
            return 0; // Number(null) === 0
        }
        if (node.isBoolean()) {
            return node.asBoolean() ? 1 : 0;
        }
        if (node.isString()) {
            String s = node.asString().trim();
            if (s.isEmpty()) {
                return 0; // Number('') === 0
            }
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    /** JS 的 {@code String(x)}：数字不带多余小数、null → "null"、缺失 → ""。 */
    static String asJsString(JsonNode node) {
        if (node == null) {
            return "";
        }
        if (node.isString()) {
            return node.asString();
        }
        if (node.isNumber()) {
            double d = node.asDouble();
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                return Long.toString((long) d);
            }
            return Double.toString(d);
        }
        return node.toString();
    }

    /** 合法情绪标签表（顺序固定，便于拼 prompt 时复述）。 */
    public static List<String> moods() {
        return List.of("happy", "excited", "sad", "angry", "fearful", "disgusted",
                "surprised", "doubtful", "dizzy", "serious", "neutral");
    }

    /** 调试用：把情绪标签按 {@code EMO_VA} 打印成 {@code happy(0.8,0.5)}。 */
    public static String describe(String emotion) {
        double[] va = vaOf(emotion);
        return String.format(Locale.ROOT, "%s(%.1f,%.1f)", emotion, va[0], va[1]);
    }
}
