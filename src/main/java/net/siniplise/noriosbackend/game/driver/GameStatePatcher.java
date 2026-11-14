package net.siniplise.noriosbackend.game.driver;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 把 {@code runtime_transition.patches} **应用到**一份缓存的 {@code gameState} 上。
 *
 * <h2>为什么必须是"应用"而不是"整块取"</h2>
 * 上游有两种推进方式，而且在**不同卡带上是不同的**：
 * <ul>
 *   <li><b>整块替换</b>：{@code {op:"replace", path:"/gameState", value:{…}}}。
 *       象棋实测就是这种（一次给完整局面）。</li>
 *   <li><b>细粒度增量</b>：{@code path} 指到 {@code /gameState/phase}、
 *       {@code /gameState/players/0/hand} 这种**子路径**。</li>
 * </ul>
 * 之前的实现只认 {@code path.equals("/gameState")} 或 {@code endsWith("/gameState")}，
 * 遇到第二种就**一个字段都拿不到** ⇒ {@code gameState} 永远是缓存里的旧值或 null ⇒
 * 判定直接放弃 ⇒ 表现为"这条卡带她完全不动，日志里只说'这一帧没有 /gameState'"。
 *
 * <h2>为什么不照抄 JS 的 {@code Object.assign}</h2>
 * JS 那边对子路径的处理是"值是个对象就浅合并进 {@code this.gs}"——它**根本没解析 pointer**，
 * 所以 {@code /gameState/players/0/hand} 这种会合并到错误的位置（合并到根上）。
 * 那是"能用就行"的权宜之计，不是意图。这里按 JSON Pointer 真解析，
 * 顺带把 {@code remove} 也支持上（否则"牌从手牌里消失了"这种更新会永远残留在快照里）。
 *
 * <p><b>纯函数</b>：不改入参，返回新的快照（没有相关 patch 时原样返回入参）。
 * 这样单测可以逐条钉死行为，不会出现"测完还顺手改了什么"。
 */
public final class GameStatePatcher {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 缓存在 {@code gameState} 里的那个键名（上游的 state 结构用它）。 */
    /**
     * 各卡带「局面」在上游 {@code runtimes[].state} 里的键名。
     *
     * <h2>为什么不是一个常量</h2>
     * 2026-11-14 抓真帧实测，**同一套协议下卡带各自不同**：
     * <pre>
     *   chess    → runtimes[].state.gameState  （patcher 的老假设，命名也叫 gameState）
     *   cakeduel → runtimes[].state.game       （没有 gameState 这层）
     * </pre>
     * 而蛋糕开局的 transition 推的是 {@code patches=[/config, /game, /settings]}，
     * 一个 {@code /gameState} 都没有 ⇒ 老实现判定"还没收到过局面"⇒ **整局她一动不动**，
     * 日志只说一句"这一帧也没带 gameState"，看起来像开局没收到数据。
     *
     * <p>所以把「哪些键算局面」集中在这里，patcher 与挂载读取共用一份，
     * 避免两处各写一套（迟早漂移）。
     */
    private static final List<String> STATE_KEYS = List.of("gameState", "game");

    private GameStatePatcher() {
    }

    /** 局面键名清单（只读）。给挂载读取等别处复用，避免两处各写一套。 */
    public static List<String> stateKeys() {
        return STATE_KEYS;
    }

    /**
     * 一次应用的结果。
     *
     * @param state  应用后的快照（没落任何东西时就是原封不动的缓存，可为 null）
     * @param paths  本次见到的、与 gameState 相关的 patch 路径（排障用：一眼看出上游推的是什么粒度）
     * @param changed 是否**真的有** patch 落到了快照上（落不下去的不算改）
     */
    public record Result(JsonNode state, List<String> paths, boolean changed) {
    }

    /**
     * 把这一帧的 patches 应用到 {@code cache} 上。
     *
     * @param cache      上一份快照（可为 null）
     * @param transition {@code transition} 对象
     */
    public static Result apply(JsonNode cache, JsonNode transition) {
        JsonNode patches = (transition == null) ? null : transition.get("patches");
        if (patches == null || !patches.isArray() || patches.isEmpty()) {
            return new Result(cache, List.of(), false);
        }
        JsonNode state = cache;
        int landed = 0;
        List<String> applied = new ArrayList<>();
        for (JsonNode patch : patches) {
            if (patch == null || !patch.isObject()) {
                continue;
            }
            String path = stringField(patch, "path");
            if (path == null || path.isBlank()) {
                continue;
            }
            JsonNode value = patch.get("value");
            String op = stringField(patch, "op");

            // ① 整块替换：path 正好落在 gameState 上（任意前缀深度）
            if (isWholeGameState(path)) {
                if (value != null && value.isObject()) {
                    state = value.deepCopy();
                    landed++;
                    applied.add(path);
                }
                continue;
            }
            // ② 子路径：path 穿过局面键往下
            int at = indexOfStateSegment(path);
            if (at < 0) {
                continue;
            }
            // 命中的是哪个键（gameState / game）——按它的长度截出 pointer
            String key = stateKeyAt(path, at);
            String pointer = path.substring(at + key.length());   // 以 "/" 开头，或空串
            if (pointer.isEmpty()) {
                if (value != null && value.isObject()) {
                    state = value.deepCopy();
                    landed++;
                    applied.add(path);
                }
                continue;
            }
            if (state == null) {
                // 还没有底座：子路径没法落，但**整块**会在后续 patch 里给。
                // 这里不静默成功——把它记进 paths，让上层日志能看出"先到的是增量"。
                applied.add(path + "(无底座，跳过)");
                continue;
            }
            JsonNode next = applyPointer(state, op, pointer, value);
            if (next != null) {
                state = next;
                landed++;
                applied.add(path);
            } else {
                applied.add(path + "(落不下去)");
            }
        }
        if (applied.isEmpty()) {
            return new Result(cache, List.of(), false);
        }
        return new Result(state, List.copyOf(applied), landed > 0);
    }

    /** {@code /gameState}、{@code /runtimes/0/state/gameState}、{@code /game} —— 末端正好是某个局面键。 */
    private static boolean isWholeGameState(String path) {
        String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        for (String key : STATE_KEYS) {
            if (p.equals(key) || p.equals("/" + key) || p.endsWith("/" + key)) {
                return true;
            }
        }
        return false;
    }

    /** 路径里某个局面键当下的键名（用于截 pointer）。 */
    private static String stateKeyAt(String path, int at) {
        for (String key : STATE_KEYS) {
            if (path.startsWith(key, at)) {
                return key;
            }
        }
        return STATE_KEYS.get(0);
    }

    /**
     * 局面键作为**一段**出现的位置，返回该段的起始下标。
     *
     * <p>必须按段匹配：{@code /gameStateExtra/x} 不是 gameState 的子路径，
     * 用 {@code indexOf("gameState")} 会误命中。
     *
     * <p>多个键之间按「更长的优先」：{@code gameState} 与 {@code game} 同时前缀匹配时
     * 必须选长的那个，否则 {@code /gameState/phase} 会被 {@code game} 先命中、
     * pointer 变成 {@code State/phase} —— 落不下去，而且看起来很像是上游数据坏了。
     */
    private static int indexOfStateSegment(String path) {
        int best = -1;
        int bestLen = -1;
        for (String key : STATE_KEYS) {
            int i = indexOfSegment(path, key, 0);
            if (i >= 0 && key.length() > bestLen) {
                best = i;
                bestLen = key.length();
            }
        }
        return best;
    }

    private static int indexOfSegment(String path, String key, int fromStart) {
        int from = fromStart;
        while (true) {
            int i = path.indexOf(key, from);
            if (i < 0) {
                return -1;
            }
            boolean leftOk = i > 0 && path.charAt(i - 1) == '/';
            int end = i + key.length();
            boolean rightOk = end == path.length() || path.charAt(end) == '/';
            if (leftOk && rightOk) {
                return i;
            }
            from = i + key.length();
        }
    }

    /**
     * 按 JSON Pointer 落一个操作。
     *
     * @return 新快照；落不下去时 null（调用方只记日志，不打断帧流）
     */
    private static JsonNode applyPointer(JsonNode root, String op, String pointer, JsonNode value) {
        String[] tokens = tokens(pointer);
        if (tokens.length == 0) {
            return null;
        }
        JsonNode copy = root.deepCopy();
        JsonNode parent = copy;
        for (int i = 0; i < tokens.length - 1; i++) {
            parent = child(parent, tokens[i]);
            if (parent == null) {
                return null;
            }
        }
        String last = tokens[tokens.length - 1];
        boolean remove = "remove".equalsIgnoreCase(op);
        if (parent.isObject()) {
            ObjectNode obj = (ObjectNode) parent;
            if (remove) {
                obj.remove(last);
            } else if (value != null) {
                obj.set(last, value.deepCopy());
            } else {
                // 没有 value 的 replace：上游用它表示"置 null"
                obj.putNull(last);
            }
            return copy;
        }
        if (parent.isArray()) {
            ArrayNode arr = (ArrayNode) parent;
            if ("-".equals(last)) {
                if (!remove && value != null) {
                    arr.add(value.deepCopy());
                }
                return copy;
            }
            int idx = parseIndex(last);
            if (idx < 0) {
                return null;
            }
            if (remove) {
                if (idx < arr.size()) {
                    arr.remove(idx);
                }
                return copy;
            }
            if (value == null) {
                return null;
            }
            // 数组下标越界时**不扩容填空值**：那会造出一个上游没有的元素，
            // 后续按 index 取手牌就会错位。宁可这条 patch 落空并留下日志。
            if (idx >= arr.size()) {
                return null;
            }
            arr.set(idx, value.deepCopy());
            return copy;
        }
        return null;
    }

    private static JsonNode child(JsonNode node, String token) {
        if (node.isObject()) {
            return node.get(token);
        }
        if (node.isArray()) {
            int idx = parseIndex(token);
            return (idx >= 0 && idx < node.size()) ? node.get(idx) : null;
        }
        return null;
    }

    /** 拆 pointer 并按 JSON Pointer 规则反转义（{@code ~1} → {@code /}，{@code ~0} → {@code ~}）。 */
    private static String[] tokens(String pointer) {
        String p = pointer.startsWith("/") ? pointer.substring(1) : pointer;
        if (p.isEmpty()) {
            return new String[0];
        }
        String[] raw = p.split("/", -1);
        String[] out = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            out[i] = raw[i].replace("~1", "/").replace("~0", "~");
        }
        return out;
    }

    private static int parseIndex(String token) {
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String stringField(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v == null || v.isNull() || !v.isString()) ? null : v.asString();
    }

    /** 测试用：造一个空对象节点。 */
    static ObjectNode emptyObject() {
        return MAPPER.createObjectNode();
    }
}
