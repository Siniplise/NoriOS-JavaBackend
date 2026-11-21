package net.siniplise.noriosbackend.arcade.report;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一局对战的结构化战报。
 *
 * <h2>为什么不是一段字符串</h2>
 * Node 版的战报是拼出来的：{@code '【NoriOS战报·' + 游戏名 + '】' + body + '。Nori，说两句…'}，
 * 下游再用正则 {@code /^【NoriOS战报/} 反解"这到底是不是战报"，用
 * {@code .replace(/^【NoriOS战报·[^】]*】/,'')} 反解"前缀后面才是正文"。
 * 这条路有三个已知坑：
 * <ul>
 *   <li>正文里只要出现一次「】」或「战报」两个字，切分就错；</li>
 *   <li>游戏名是自由文本，改个名字就让所有下游匹配失效；</li>
 *   <li>"是不是战报"这件事只能靠字符串猜 —— 玩家自己打出同样开头也会被当成战报。</li>
 * </ul>
 *
 * <p>所以 Java 侧的口径是：<b>结构先行，文本只是渲染结果</b>。
 * {@link #lines()} 与 {@link #outcome()} 是给程序读的；{@link #toPromptText()}
 * 是给人格模型读的，只在这一层拼中文。任何下游判断都必须看 {@code kind}/{@code status}，
 * 不允许对 {@code text} 做正则。
 *
 * <h2>与 Node 的对外一致性</h2>
 * 渲染出来的文本刻意接近 Node 的措辞（"他走了 e2→e4"、"她猜了「森林」"），
 * 这样人格侧的手感不变；但传输与判定不依赖那层文本。
 */
public record GameReport(
        String cartridgeId,
        String gameName,
        String worldId,
        long headVersion,
        long atMillis,
        List<Line> lines,
        Outcome outcome) {

    /** 条目类型。新增类型必须同时改 {@link GameReportFactory} 的映射表。 */
    public enum Kind {
        /** 开局 / 新回合 */
        START,
        /** 给提示词（森林寻宝） */
        CLUE,
        /** 猜（森林寻宝 / 画猜） */
        GUESS,
        /** 走子（国际象棋 / 蛋糕对决） */
        MOVE,
        /** 将军 */
        CHECK,
        /** 得分 / 解决一轮 */
        SCORE,
        /** 局末结果 */
        RESULT,
        /** 其它（规则变化、重画、和棋提议…） */
        SYSTEM
    }

    /** 一条战报记录。{@code by} 是 {@code "player"} / {@code "agent"} / {@code null}。 */
    public record Line(Kind kind, String by, String text) {
    }

    /**
     * 局末结果。
     *
     * @param status 原始状态串（{@code team} / {@code assassin} / {@code draw} / {@code win} …），
     *               <b>不翻译、不改写</b>：判定用它，展示用 {@link #describe()}
     * @param winner 胜者视角：{@code "player"} / {@code "agent"} / {@code "draw"} / {@code null}
     */
    public record Outcome(String status, String winner) {

        public String describe() {
            if (winner == null) {
                return status == null ? "未知结果" : status;
            }
            return switch (winner) {
                case "player" -> "他赢了";
                case "agent" -> "她赢了";
                case "draw" -> "平局";
                default -> winner;
            };
        }
    }

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    public boolean empty() {
        return lines.isEmpty();
    }

    public boolean ended() {
        return outcome != null;
    }

    /**
     * 渲染给人格模型读的一段话。
     *
     * <p>注意：<b>这个字符串不参与任何判断</b>。要判断"是不是战报"请看类型本身，
     * 要判断"谁赢了"请看 {@link #outcome()}。
     */
    public String toPromptText() {
        StringBuilder sb = new StringBuilder();
        sb.append("【对局·").append(gameName).append('】');
        if (lines.isEmpty()) {
            sb.append("（这一局没有记录到动作）");
        } else {
            sb.append(String.join("；", lines.stream().map(Line::text).toList()));
            sb.append('。');
        }
        if (outcome != null) {
            sb.append("结果：").append(outcome.describe()).append('。');
        } else {
            sb.append("这一局还在进行。");
        }
        return sb.toString();
    }

    /** 结构化输出：落盘、跨进程、前端渲染都用它，**不要**退回文本解析。 */
    public ObjectNode toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "game_report");
        root.put("cartridgeId", cartridgeId);
        root.put("game", gameName);
        if (worldId != null) {
            root.put("worldId", worldId);
        }
        root.put("headVersion", headVersion);
        root.put("at", atMillis);
        ArrayNode arr = root.putArray("lines");
        for (Line line : lines) {
            ObjectNode n = arr.addObject();
            n.put("kind", line.kind().name().toLowerCase());
            if (line.by() != null) {
                n.put("by", line.by());
            }
            n.put("text", line.text());
        }
        if (outcome != null) {
            ObjectNode o = root.putObject("outcome");
            if (outcome.status() != null) {
                o.put("status", outcome.status());
            }
            if (outcome.winner() != null) {
                o.put("winner", outcome.winner());
            }
        }
        return root;
    }

    /** 便捷构造：从事件流直接产出一份（{@link GameReportFactory#build} 的内部用法）。 */
    static GameReport of(String cartridgeId, String worldId, long headVersion, long atMillis,
                         List<Line> lines, Outcome outcome) {
        return new GameReport(cartridgeId, nameOf(cartridgeId), worldId, headVersion, atMillis,
                List.copyOf(lines), outcome);
    }

    /** 游戏显示名。与 Node {@code GAME_NAME} 表一致；未知卡带回退 id。 */
    public static String nameOf(String cartridgeId) {
        if (cartridgeId == null) {
            return "对局";
        }
        return switch (cartridgeId) {
            case "codenames" -> "森林寻宝";
            case "chess" -> "国际象棋";
            case "cakeduel" -> "蛋糕对决";
            case "pictionary" -> "你画我猜";
            default -> cartridgeId;
        };
    }

    /** 事件里取文本字段；缺失或非标量返回 null。 */
    static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        if (v == null || v.isNull() || v.isContainer()) {
            return null;
        }
        return v.asString();
    }

    static List<Line> mutableLines() {
        return new ArrayList<>();
    }
}
