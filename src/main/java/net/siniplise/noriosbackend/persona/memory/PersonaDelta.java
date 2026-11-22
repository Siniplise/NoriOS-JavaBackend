package net.siniplise.noriosbackend.persona.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 关系数值的护栏：一次对话只能推动一点点，好心情会自己平息，坏情绪会自己回落。
 *
 * <h2>为什么不是"模型说涨就涨"</h2>
 * <ul>
 *   <li><b>单轮上限 {@code ±0.06}</b>：一句甜言蜜语不会让她瞬间掏心掏肺，</li>
 *   <li><b>正增长渐近</b>：越接近上限，同样的 delta 推得越少（{@code × max(0.15, 1 - v / MAX)}），
 *       所以永远逼不到 0.92 / 0.85 的天花板，留一点余地给自己，</li>
 *   <li><b>负向自动回落</b>：不安 / 怀疑每轮按固定比例往她的本性回拉
 *       （{@code P_PULL}），吵一次架不会永久改变她，</li>
 *   <li><b>硬上下限</b>：怀疑 ≤ 0.40、不安 ≤ 0.50、信任 ≤ 0.92、亲密 ≤ 0.85。</li>
 * </ul>
 * 这些数字是"她是个天真的小孩，不是偏执的机器"这句注释的可执行版本 —— 改任何一个，
 * 人格漂移的性格就变了，所以它们和 Node 侧必须逐个相同。
 */
public final class PersonaDelta {

    /** 参与护栏的五个键，顺序即日志顺序。 */
    public static final List<String> KEYS = List.of("trust", "intimacy", "curiosity", "fear", "suspicion");

    /** 单轮 delta 上限（正负同）。 */
    public static final double DCAP = 0.06;

    /** 她的本性：负向状态回落到这里，正增长也以这里为自然基准。 */
    public static final Map<String, Double> BASE = base();

    /** 上限。信任 / 亲密 是"关系走到尽头"的软天花板，不安 / 怀疑 是"不该失控"的硬顶。 */
    public static final Map<String, Double> MAX = max();

    /** 下限：再糟也不会归零成顺从或敌意。 */
    public static final Map<String, Double> MIN = min();

    /** 每轮回落到本性的比例；只有负向三项有，且越危险的键回落越强。 */
    public static final Map<String, Double> PULL = Map.of("curiosity", 0.02, "fear", 0.07, "suspicion", 0.10);

    private PersonaDelta() {
    }

    /**
     * 把模型给的 delta 应用到她的人格状态上，原地改 {@code persona}。
     *
     * @return 被上限夹住的键（用于日志；JS 侧拼成 {@code GUARD trust capped 0.92}）
     */
    public static List<String> apply(ObjectNode persona, JsonNode delta) {
        List<String> notes = new ArrayList<>();
        for (String k : KEYS) {
            double dv = EmotionSpace.jsNumber(delta == null ? null : delta.get(k));
            if (!Double.isFinite(dv)) {
                dv = 0;
            }
            dv = Math.max(-DCAP, Math.min(DCAP, dv));
            double current = EmotionSpace.jsNumber(persona.get(k));
            if (dv > 0) {
                // 渐近增长：离上限越近，同样的 delta 实际推动越少，但至少保留 15%
                dv *= Math.max(0.15, 1 - current / MAX.get(k));
            }
            double v = current + dv;
            Double pull = PULL.get(k);
            if (pull != null) {
                // 负向状态自己往本性回落：吵一次架不该永久改变她
                v -= (v - BASE.get(k)) * pull;
            }
            if (v > MAX.get(k)) {
                v = MAX.get(k);
                notes.add(k + " capped " + trim1(MAX.get(k)));
            }
            if (v < MIN.get(k)) {
                v = MIN.get(k);
            }
            persona.put(k, round3(v));
        }
        return notes;
    }

    /** 等价于 JS 的 {@code Number(v.toFixed(3))}：三位小数的十进制舍入。 */
    public static double round3(double v) {
        if (!Double.isFinite(v)) {
            return v;
        }
        return Math.round(v * 1000.0) / 1000.0;
    }

    /** JS 的 {@code Number.prototype.toString()} 会把 0.5 打成 {@code 0.5}、0.50 打成 {@code 0.5}。 */
    static String trim1(double v) {
        if (v == Math.rint(v)) {
            return String.valueOf((long) v);
        }
        return String.valueOf(v);
    }

    private static Map<String, Double> base() {
        Map<String, Double> m = new LinkedHashMap<>();
        m.put("trust", 0.35);
        m.put("intimacy", 0.15);
        m.put("curiosity", 0.75);
        m.put("fear", 0.10);
        m.put("suspicion", 0.12);
        return Map.copyOf(m);
    }

    private static Map<String, Double> max() {
        Map<String, Double> m = new LinkedHashMap<>();
        m.put("trust", 0.92);
        m.put("intimacy", 0.85);
        m.put("curiosity", 0.90);
        m.put("fear", 0.50);
        m.put("suspicion", 0.40);
        return Map.copyOf(m);
    }

    private static Map<String, Double> min() {
        Map<String, Double> m = new LinkedHashMap<>();
        m.put("trust", 0.15);
        m.put("intimacy", 0.05);
        m.put("curiosity", 0.40);
        m.put("fear", 0.0);
        m.put("suspicion", 0.0);
        return Map.copyOf(m);
    }
}
