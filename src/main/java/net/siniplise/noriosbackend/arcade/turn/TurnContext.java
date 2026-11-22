package net.siniplise.noriosbackend.arcade.turn;

import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一次"问她怎么走"的现场。
 *
 * <p>只带三样东西：局面、玩家说过的话、以及可选的图（你画我猜要 PNG）。
 * <b>刻意不带 worldId / 版本 / 连接</b>——那些是投递层的事，planner 不该知道怎么广播。
 *
 * @param state     卡带当前的 {@code gameState}（本地运行时里的那一份）
 * @param directive 玩家对她说的话；没有就是空串
 * @param image     你画我猜的画布 PNG；其余卡带为 {@code null}
 */
public record TurnContext(JsonNode state, String directive, byte[] image) {

    public TurnContext {
        directive = directive == null ? "" : directive;
    }

    public static TurnContext of(JsonNode state) {
        return new TurnContext(state, "", null);
    }

    public TurnContext withDirective(String directive) {
        return new TurnContext(state, directive, image);
    }

    public TurnContext withImage(byte[] image) {
        return new TurnContext(state, directive, image);
    }

    /** 取字段；缺失/非标量返回 null（避免各 planner 各写一遍 instanceof 判断）。 */
    public String text(String field) {
        return text(state, field);
    }

    public static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || v.isContainer()) {
            return null;
        }
        return v.asString();
    }

    public static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode v = node == null ? null : node.get(field);
        return v != null && v.isBoolean() ? v.asBoolean() : fallback;
    }

    public static int integer(JsonNode node, String field, int fallback) {
        JsonNode v = node == null ? null : node.get(field);
        return v != null && v.isNumber() ? v.asInt() : fallback;
    }

    /** 空串当"没说"，避免 planner 里到处写 {@code directive == null || directive.isEmpty()}。 */
    public boolean hasDirective() {
        return directive != null && !directive.isBlank();
    }

    /** 给日志用的一句话摘要：哪个卡带、几字节局面、有没有指令/图。 */
    public String summary() {
        return "state=" + (state == null ? "null" : state.toString().getBytes(StandardCharsets.UTF_8).length + "B")
                + " directive=" + (hasDirective() ? "有" : "无")
                + " image=" + (image == null ? "无" : image.length + "B");
    }

    static ObjectNode objectNode() {
        return tools.jackson.databind.json.JsonMapper.builder().build().createObjectNode();
    }
}
