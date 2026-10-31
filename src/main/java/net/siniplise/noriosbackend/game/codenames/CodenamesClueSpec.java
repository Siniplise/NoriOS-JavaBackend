package net.siniplise.noriosbackend.game.codenames;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import tools.jackson.databind.JsonNode;

/**
 * 森林寻宝的「她给提示词」侧：把 {@code key} 地图摊给她看，让她出一个词 + 数量。
 *
 * <h2>信息不对称是这一侧的全部难点</h2>
 * 她能看到整张 {@code key}（哪个词是宝箱、哪个是怪兽），玩家看不到。
 * 所以 observation 必须把这张图**画出来**并反复强调"他屏幕上没有这些标记"——
 * 否则模型会默认"他都看见了"，于是给一个指不到目标的词。
 *
 * <h2>★ 语义极易搞反的一处（照抄 JS 的定案，别"理顺"）</h2>
 * {@code myTargets} 取的是 <b>{@code key[她这一侧] == "AGENT"} 且未翻开</b>的词，
 * 而按 JS 里用户**当面定案**的说法，这些是<b>「玩家还要找的宝箱」</b>
 * （原话：「她给不给提示由**我的**剩余宝箱决定」）。
 * 直觉上会以为那是"她自己的宝箱"——**按直觉改就是错的**。
 * 同理：{@code myTargets} 为空 ⇒ 他没得找了 ⇒ **她不必给词**，直接返回 null 让回合过去。
 *
 * <h2>为什么要本地复刻引擎的校验</h2>
 * 引擎 {@code _validate_clue} 会拒三种输入：非字符串 / 含空白或数字 / 词在棋盘上。
 * 被拒的表现是"这一轮白给"（不报错、也不推进），很难归因。所以发出去之前先在本地判一遍，
 * 不合法就换兜底词（兜底词表也和 JS 一致，都是棋盘上不可能出现的通用名词）。
 */
public final class CodenamesClueSpec {

    /**
     * 兜底词表：都是棋盘上不太可能出现的通用名词。
     *
     * <p>与 JS 的 {@code CODEX_FALLBACK_CLUES} 同一份。**不要**用角色名（比如"诺莉"）兜底——
     * 那正是本地假 AI 的占位词，玩家看到会以为"假 AI 又活了"。
     */
    private static final List<String> FALLBACK_WORDS = List.of(
            "词语", "东西", "事情", "物体", "概念", "名词", "主题", "类别",
            "事物", "情形", "内容", "名字", "种类", "样子", "方向", "地方");

    /** 棋盘边长（用于画地图）。引擎是 5×5；实际按 board 长度自适应。 */
    private static final int GRID_COLS = 5;

    /** 提示词最长几个字：与 {@code normalizeClue} 的 {@code slice(0, 12)} 一致。 */
    private static final int MAX_CLUE_CHARS = 12;

    /** count 上限：引擎接受 1~9（0 会变成"不限"，不是我们要的语义）。 */
    private static final int MAX_COUNT = 9;

    private final String side;
    private final List<String> targets;
    private final List<String> assassins;
    private final List<String> boardWords;
    private final boolean[] solved;
    private final List<String> gridLines;

    private CodenamesClueSpec(String side, List<String> targets, List<String> assassins,
                              List<String> boardWords, boolean[] solved, List<String> gridLines) {
        this.side = side;
        this.targets = targets;
        this.assassins = assassins;
        this.boardWords = boardWords;
        this.solved = solved;
        this.gridLines = gridLines;
    }

    /**
     * 从局面解析出给词所需的一切。
     *
     * @param gameState   上个 transition 的 {@code gameState}
     * @param agentSide   她在地图里是哪一侧（A/B）；null 时先看 {@code gameState.agentSide}，
     *                    再退回 {@code "B"}（JS 的默认值）。可用
     *                    {@code -Dnori.codenames.agentSide=A} 强制指定——真机对不上时改它就行，
     *                    不用改代码。
     * @return 没有 board/key、或"他没得找了"时返回 {@code null}（＝这回合不该她给词）
     */
    public static CodenamesClueSpec from(JsonNode gameState, String agentSide) {
        if (gameState == null || !gameState.isObject()) {
            return null;
        }
        JsonNode board = gameState.get("board");
        JsonNode key = gameState.get("key");
        if (board == null || !board.isArray() || board.isEmpty()) {
            return null;
        }
        String side = resolveSide(agentSide, gameState);
        if (side == null) {
            return null;
        }
        JsonNode keyRow = keyOf(key, side);
        if (keyRow == null) {
            // 有 key 但没这一侧：说明我们对 side 的判断错了。返回 null，让上层打日志放弃，
            // 而不是拿另一侧的图去给词（那会把怪兽指给他，直接输）。
            return null;
        }
        JsonNode cells = gameState.get("cells");

        List<String> words = new ArrayList<>();
        boolean[] solvedFlags = new boolean[board.size()];
        for (int i = 0; i < board.size(); i++) {
            words.add(wordOf(board.get(i), i));
            solvedFlags[i] = isSolved(cells, i);
        }

        List<String> targets = new ArrayList<>();
        List<String> assassins = new ArrayList<>();
        for (int i = 0; i < board.size() && i < keyRow.size(); i++) {
            if (solvedFlags[i]) {
                continue;   // 已翻开的不必再提示
            }
            String role = scalar(keyRow.get(i));
            if (role == null) {
                continue;
            }
            String r = role.toUpperCase(Locale.ROOT);
            if ("AGENT".equals(r)) {
                targets.add(words.get(i));
            } else if ("ASSASSIN".equals(r)) {
                assassins.add(words.get(i));
            }
        }
        if (targets.isEmpty()) {
            // 他没得找了 ⇒ 不用给词。这不是错误，是正常回合结束。
            return null;
        }
        return new CodenamesClueSpec(side, List.copyOf(targets), List.copyOf(assassins),
                List.copyOf(words), solvedFlags, renderGrid(words, solvedFlags, keyRow));
    }

    private static String resolveSide(String override, JsonNode gameState) {
        if (override != null && !override.isBlank()) {
            return override.strip().toUpperCase(Locale.ROOT);
        }
        String fromState = scalar(gameState.get("agentSide"));
        if (fromState != null && !fromState.isBlank()) {
            return fromState.strip().toUpperCase(Locale.ROOT);
        }
        String fromProp = System.getProperty("nori.codenames.agentSide");
        if (fromProp != null && !fromProp.isBlank()) {
            return fromProp.strip().toUpperCase(Locale.ROOT);
        }
        return "B";
    }

    private static JsonNode keyOf(JsonNode key, String side) {
        if (key == null) {
            return null;
        }
        JsonNode direct = key.get(side);
        if (direct != null && direct.isArray()) {
            return direct;
        }
        // 兼容小写键
        for (String name : key.propertyNames()) {
            if (name != null && name.equalsIgnoreCase(side)) {
                JsonNode v = key.get(name);
                if (v != null && v.isArray()) {
                    return v;
                }
            }
        }
        return null;
    }

    /** 她这一侧的地图（5 列一行，★=要他猜的，X=怪兽，已翻开加括号）。 */
    private static List<String> renderGrid(List<String> words, boolean[] solved, JsonNode keyRow) {
        List<String> lines = new ArrayList<>();
        StringBuilder row = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            String mark = solved[i] ? "（已翻开）" : markOf(keyRow, i);
            row.append(words.get(i)).append(mark);
            boolean rowEnd = (i + 1) % GRID_COLS == 0;
            if (rowEnd || i == words.size() - 1) {
                lines.add(row.toString());
                row.setLength(0);
            } else {
                row.append("  ");
            }
        }
        return List.copyOf(lines);
    }

    private static String markOf(JsonNode keyRow, int i) {
        String role = (keyRow != null && i < keyRow.size()) ? scalar(keyRow.get(i)) : null;
        if (role == null) {
            return "";
        }
        return switch (role.toUpperCase(Locale.ROOT)) {
            case "AGENT" -> "★";
            case "ASSASSIN" -> "X";
            default -> "";
        };
    }

    private static String wordOf(JsonNode node, int index) {
        if (node != null && node.isObject()) {
            String t = scalar(node.get("text"));
            if (t == null) {
                t = scalar(node.get("id"));
            }
            if (t != null) {
                return t;
            }
        } else {
            String t = scalar(node);
            if (t != null) {
                return t;
            }
        }
        return "第" + index + "格";
    }

    private static boolean isSolved(JsonNode cells, int i) {
        if (cells == null || !cells.isArray() || i >= cells.size()) {
            return false;
        }
        JsonNode cell = cells.get(i);
        if (cell == null || !cell.isObject()) {
            return false;
        }
        JsonNode by = cell.get("solvedBy");
        if (by == null || by.isNull()) {
            return false;
        }
        if (by.isString()) {
            return !by.asString().isBlank();
        }
        return true;
    }

    /** 只接受标量；对象/数组一律 null（{@code asString()} 会抛异常，那会打断整条帧流）。 */
    private static String scalar(JsonNode n) {
        if (n == null || n.isNull() || n.isArray() || n.isObject()) {
            return null;
        }
        if (n.isBoolean()) {
            return n.asBoolean() ? "true" : null;
        }
        return n.asString();
    }

    public String side() {
        return side;
    }

    /** 她需要引他过去的词（{@code key[她].AGENT} 且未翻开）。 */
    public List<String> targets() {
        return targets;
    }

    public List<String> assassins() {
        return assassins;
    }

    /** 拼给大脑的局面描述。 */
    public String observation() {
        StringBuilder sb = new StringBuilder();
        sb.append("森林寻宝：现在轮到你给提示词。他接下来会照着你的提示去猜。\n\n");
        sb.append("【你的地图】—— 只有你能看到这张图，**他屏幕上没有这些标记**：\n");
        sb.append("★ = 你要让他猜出来的「你的词」；X = 怪兽（绝对不能引到）；无标记 = 无关词。\n");
        for (String line : gridLines) {
            sb.append(line).append('\n');
        }
        sb.append('\n');
        sb.append("你要让他猜出这 ").append(targets.size()).append(" 个词：")
                .append(String.join("、", targets)).append("。\n");
        sb.append("要避开：怪兽 ")
                .append(assassins.isEmpty() ? "（无）" : String.join("、", assassins))
                .append("（绝对不能引到）。\n");
        sb.append("说明：他猜的结果**只按你这一张图判** —— 他屏幕上没有你的标记，全靠你的提示词。\n\n");
        sb.append("【给提示词的硬规则 —— 违反了会被判无效，这一轮就白给】\n");
        sb.append("① 提示词**绝对不能是棋盘上已经印着的任何一个词**（包括你自己的那些词）。\n");
        sb.append("   反例：想让他猜「实验室」，提示词就**不能**写「实验室」——那是不允许的。\n");
        sb.append("② 提示词里**不能有空格、也不能有数字**。\n");
        sb.append("③ 提示词应当是**中性的常见词/短语**（1~6 个字），靠意义上的联想指向你的词。\n");
        sb.append("   正例：你的词是「显微镜、画笔、实验室」→ 提示词可以是「科研」或「实验器材」。\n");
        sb.append("④ count = 你想让他一次猜几个（1~9）。词越长越准就 count 小，越宽就 count 大。\n\n");
        sb.append("给一个提示词 + count（写在 clue 字段里）。");
        return sb.toString();
    }

    /** 给词模式只有一个"动作"占位：真正的词在 {@code clue} 字段里。 */
    public List<Map<String, Object>> legalOptions() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "clue");
        m.put("desc", "给你的提示词（写在 clue 字段里）");
        return List.of(m);
    }

    /** {@code clueMode=true}：服务端据此按"给提示词"解析 {@code clue}。 */
    public GameTurnRequest toRequest(String directive) {
        return new GameTurnRequest("codenames", observation(), directive == null ? "" : directive,
                legalOptions(), 1, true, null);
    }

    /**
     * 把她给的提示词规整成**引擎一定接受**的形式；不合法就换兜底词。
     *
     * <p>三条判据是从引擎 {@code _validate_clue} 的异常文案反推出来的（JS 也这么做）：
     * 非字符串 / 含空白或数字 / 词在棋盘上（大小写不敏感）。
     *
     * @return {@code null} 表示连兜底词都不合法（几乎不可能）⇒ 调用方放弃本次给词
     */
    public CodenamesPosition.Clue normalize(String rawWord, int rawCount) {
        String word = stripQuotes(rawWord);
        if (problem(word) == null) {
            return new CodenamesPosition.Clue(truncate(word), clampCount(rawCount));
        }
        String fallback = fallbackWord();
        if (fallback == null || problem(fallback) != null) {
            return null;
        }
        return new CodenamesPosition.Clue(fallback, 1);
    }

    /** 这个提示词为什么不能用；合法时返回 {@code null}。 */
    public String problem(String word) {
        if (word == null) {
            return "缺失";
        }
        String w = word.strip();
        if (w.isEmpty()) {
            return "空词";
        }
        if (w.matches(".*[\\s\\d].*")) {
            return "含空白或数字";
        }
        Set<String> onBoard = new LinkedHashSet<>();
        for (String b : boardWords) {
            onBoard.add(normalizeWord(b));
        }
        if (onBoard.contains(normalizeWord(w))) {
            return "是棋盘上的词";
        }
        return null;
    }

    /** 棋盘上不可能出现的通用名词（跳过已被棋盘占用的）。 */
    private String fallbackWord() {
        Set<String> onBoard = new LinkedHashSet<>();
        for (String b : boardWords) {
            onBoard.add(normalizeWord(b));
        }
        for (String w : FALLBACK_WORDS) {
            if (!onBoard.contains(normalizeWord(w))) {
                return w;
            }
        }
        return null;
    }

    /** 引擎的棋盘比对是 {@code strip().upper()}，所以这里也大小写不敏感。 */
    private static String normalizeWord(String s) {
        return s == null ? "" : s.strip().toUpperCase(Locale.ROOT);
    }

    private static String stripQuotes(String s) {
        if (s == null) {
            return null;
        }
        return s.replaceAll("^[\"'「『\\s]+|[\"'」』\\s]+$", "").strip();
    }

    private static String truncate(String s) {
        return s.length() > MAX_CLUE_CHARS ? s.substring(0, MAX_CLUE_CHARS) : s;
    }

    private static int clampCount(int count) {
        return Math.max(1, Math.min(MAX_COUNT, count));
    }

    /** 已翻开状态的只读副本（测试与诊断用）。 */
    public boolean[] solvedFlags() {
        return solved.clone();
    }
}
