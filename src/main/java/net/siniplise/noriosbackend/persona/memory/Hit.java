package net.siniplise.noriosbackend.persona.memory;

import tools.jackson.databind.JsonNode;

/**
 * 一条检索命中（{@code n_llm.js#retrieve} 返回数组的元素）。
 *
 * <p>字段与 JS 侧那颗对象一字不差：{@code {m, score, sem, emo, kwh}}。
 * 之所以保留 {@code sem/emo/kwh} 这三个"中间量"而不只留 score：
 * 排查"为什么这条排第一"时，光看总分没用，得知道是词面撞上了（sem/kwh）
 * 还是情绪贴上了（emo）。{@code _lastHits} 也是这样整条持久化进 state 的。</p>
 *
 * <p>{@code via} 只在 {@link #expand} 一侧有值，记录"是被哪类边勾起来的"。
 * 两张表共用一个类型，是为了让 {@code memoryBlock()} 能对二者套同一个渲染函数。</p>
 *
 * @param card 原始记忆卡片节点（**引用**，不是副本 —— {@code rememberCard()} 要回写 access）
 */
public record Hit(JsonNode card, double score, double sem, double emo, int kwh, String via) {

    /** 主命中：没有 {@code via}。 */
    public static Hit of(JsonNode card, double score, double sem, double emo, int kwh) {
        return new Hit(card, score, sem, emo, kwh, null);
    }

    /** 连带命中：{@code via} = 边类型（emotion_cluster / causal / related）。 */
    public static Hit expanded(JsonNode card, double score, String via) {
        return new Hit(card, score, 0, 0, 0, via);
    }

    /** 卡片摘要，缺失当空串。 */
    public String summary() {
        JsonNode s = card == null ? null : card.get("summary");
        return s == null || s.isNull() ? "" : s.asString();
    }
}
