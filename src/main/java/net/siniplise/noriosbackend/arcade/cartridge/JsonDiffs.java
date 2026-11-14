package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON 深比较 + 顶层 patch。
 *
 * <h2>为什么自己写 deepEquals</h2>
 * 这里要判断"某个顶层字段有没有变"，而 Jackson 3 的 {@code JsonNode.equals} 语义
 * 不适合当契约用（对象字段顺序、数值类型都可能影响），自己按 JSON 值语义比较最稳：
 * 对象按 key 集合比（与顺序无关）、数组按下标、数字按数值。
 *
 * <h2>patch 形状照 upstream（Python/Rust 一致）</h2>
 * 只对**顶层 key** 做 diff，顺序固定：先 remove（按 key 排序）、再 add（排序）、
 * 最后 replace（排序）。前端按 JSON-Pointer 逐条 apply，所以顺序不影响结果，
 * 但一致性让"与 golden 对比"能逐字节比。
 */
public final class JsonDiffs {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private JsonDiffs() {
    }

    /**
     * 顶层 patch：{@code before → after}。
     *
     * <p>返回的数组元素是 {@code {op, path, value}}；{@code path} 已按 JSON-Pointer
     * 规则转义（{@code ~} → {@code ~0}，{@code /} → {@code ~1}）。
     */
    public static ArrayNode topLevelPatch(JsonNode before, JsonNode after) {
        ArrayNode patches = MAPPER.createArrayNode();
        if (!before.isObject() || !after.isObject()) {
            ObjectNode replace = MAPPER.createObjectNode();
            replace.put("op", "replace");
            replace.put("path", "");
            replace.set("value", after);
            patches.add(replace);
            return patches;
        }
        Set<String> removed = new TreeSet<>();
        Set<String> added = new TreeSet<>();
        Set<String> shared = new TreeSet<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = before.properties().iterator(); it.hasNext(); ) {
            String key = it.next().getKey();
            if (after.has(key)) {
                shared.add(key);
            } else {
                removed.add(key);
            }
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = after.properties().iterator(); it.hasNext(); ) {
            String key = it.next().getKey();
            if (!before.has(key)) {
                added.add(key);
            }
        }
        for (String key : removed) {
            ObjectNode patch = MAPPER.createObjectNode();
            patch.put("op", "remove");
            patch.put("path", "/" + escape(key));
            patches.add(patch);
        }
        for (String key : added) {
            ObjectNode patch = MAPPER.createObjectNode();
            patch.put("op", "add");
            patch.put("path", "/" + escape(key));
            patch.set("value", after.get(key));
            patches.add(patch);
        }
        for (String key : shared) {
            if (!deepEquals(before.get(key), after.get(key))) {
                ObjectNode patch = MAPPER.createObjectNode();
                patch.put("op", "replace");
                patch.put("path", "/" + escape(key));
                patch.set("value", after.get(key));
                patches.add(patch);
            }
        }
        return patches;
    }

    private static String escape(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    /** JSON 值语义的深比较（对象不看字段顺序）。 */
    public static boolean deepEquals(JsonNode a, JsonNode b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.isObject() && b.isObject()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (Iterator<Map.Entry<String, JsonNode>> it = a.properties().iterator(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!b.has(e.getKey()) || !deepEquals(e.getValue(), b.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!deepEquals(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        if (a.isNull() || b.isNull()) {
            return a.isNull() && b.isNull();
        }
        if (a.isTextual() && b.isTextual()) {
            return a.asString().equals(b.asString());
        }
        if (a.isBoolean() && b.isBoolean()) {
            return a.asBoolean() == b.asBoolean();
        }
        return a.toString().equals(b.toString());
    }
}
