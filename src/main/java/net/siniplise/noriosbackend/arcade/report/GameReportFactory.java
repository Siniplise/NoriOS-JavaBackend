package net.siniplise.noriosbackend.arcade.report;

import java.util.ArrayList;
import java.util.List;
import net.siniplise.noriosbackend.arcade.report.GameReport.Kind;
import net.siniplise.noriosbackend.arcade.report.GameReport.Line;
import net.siniplise.noriosbackend.arcade.report.GameReport.Outcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * 把一次 dispatch 产出的 <b>结构化事件流</b>翻译成 {@link GameReport}。
 *
 * <h2>输入是事件，不是句子</h2>
 * 上游（Node {@code nori_game.js}）是边发生边拼句子（{@code turnLog.push('Nori（她）走了 e2→e4')}），
 * 事后再 {@code join('；')}。那样拼出来的东西<b>只能给人看</b>：想知道"这一步是谁走的"、
 * "猜中了没有"，只能回头对字符串做正则。
 *
 * <p>Java 侧的事件本来就带了这些字段（{@code type}/{@code by}/{@code result}/{@code winner}），
 * 所以这里只做"字段 → 条目"的映射，句子在渲染时才出现。
 *
 * <h2>为什么要给 chess 的 {@code move_made} 补 {@code by}</h2>
 * 原来只有 {@code from/to/san}，看不出是谁走的。战报里"他走了 e2→e4"和
 * "她走了 e2→e4"是完全不同的两件事，靠 san 与历史去猜并不可靠（同一格可能反复走）。
 * 所以引擎侧补一个 {@code by} 字段 —— 这是结构化的最小代价。
 */
public final class GameReportFactory {

    private GameReportFactory() {
    }

    /**
     * @param cartridgeId 卡带 id
     * @param worldId     世界 id（可空）
     * @param headVersion 这批事件提交后的版本
     * @param events      一次 dispatch 的 events（{@code transition.events}）
     */
    public static GameReport build(String cartridgeId, String worldId, long headVersion, JsonNode events) {
        List<Line> lines = new ArrayList<>();
        Outcome[] outcome = new Outcome[1];
        if (events != null && events.isArray()) {
            for (JsonNode event : events) {
                if (event == null || !event.isObject()) {
                    continue;
                }
                switch (cartridgeId == null ? "" : cartridgeId) {
                    case "codenames" -> codenames(event, lines, outcome);
                    case "chess" -> chess(event, lines, outcome);
                    case "cakeduel" -> cakeduel(event, lines, outcome);
                    case "pictionary" -> pictionary(event, lines, outcome);
                    default -> generic(event, lines, outcome);
                }
            }
        }
        return GameReport.of(cartridgeId, worldId, headVersion, System.currentTimeMillis(),
                lines, outcome[0]);
    }

    // ── 森林寻宝 ──────────────────────────────────────────────

    private static void codenames(JsonNode e, List<Line> lines, Outcome[] out) {
        String type = text(e, "type");
        if (type == null) {
            return;
        }
        switch (type) {
            case "game_start" -> add(lines, Kind.START, null, "开局");
            case "clue" -> {
                String by = text(e, "by");
                String word = text(e, "word");
                String count = text(e, "count");
                add(lines, Kind.CLUE, by, who(by) + "给的提示词是「" + nz(word)
                        + (count == null ? "" : "（" + count + " 个）") + "」");
            }
            case "guess" -> {
                String by = text(e, "by");
                add(lines, Kind.GUESS, by, who(by) + "猜了「" + nz(text(e, "word")) + "」"
                        + guessResult(text(e, "result")));
            }
            case "sudden_death" -> add(lines, Kind.SYSTEM, null, "进入决胜回合");
            case "game_over" -> {
                String winner = text(e, "winner");
                String side = switch (nz(winner)) {
                    case "team", "assassin" -> "player";
                    case "bystander" -> "agent";
                    default -> null;
                };
                out[0] = new Outcome("agent".equals(side) ? "win" : "player".equals(side) ? "loss" : null, side);
                add(lines, Kind.RESULT, null, "局终：" + switch (nz(winner)) {
                    case "team" -> "他们找齐了";
                    case "assassin" -> "黑牌被踩中";
                    case "bystander" -> "路人的牌被踩中";
                    default -> nz(winner);
                });
            }
            case "agent_turn" -> add(lines, Kind.SYSTEM, null, "轮到她给提示词");
            case "turn_passed_prematurely" -> add(lines, Kind.SYSTEM, null, "这一回合提前结束");
            default -> {
                // turn_end 等高频事件不进战报（噪音），其余未知类型留一条便于排查
                if (!"turn_end".equals(type)) {
                    add(lines, Kind.SYSTEM, null, "事件：" + type);
                }
            }
        }
    }

    private static String guessResult(String result) {
        return switch (result == null ? "" : result) {
            case "agent" -> "，猜中了";
            case "bystander" -> "，猜错了（路人的牌）";
            case "assassin" -> "，踩到黑牌";
            default -> "";
        };
    }

    // ── 国际象棋 ──────────────────────────────────────────────

    private static void chess(JsonNode e, List<Line> lines, Outcome[] out) {
        String type = text(e, "type");
        if (type == null) {
            return;
        }
        switch (type) {
            case "game_start" -> add(lines, Kind.START, null, "开局");
            case "move_made" -> {
                String by = text(e, "by");
                String san = text(e, "san");
                add(lines, Kind.MOVE, by, who(by) + "走了 " + nz(text(e, "from")) + "→"
                        + nz(text(e, "to")) + (san == null ? "" : "（" + san + "）"));
            }
            case "check" -> add(lines, Kind.CHECK, null, "将军");
            case "draw_offered" -> add(lines, Kind.SYSTEM, null, "他提出和棋");
            case "game_ended" -> {
                String winner = text(e, "winner");
                String result = text(e, "result");
                out[0] = new Outcome(result, winner);
                add(lines, Kind.RESULT, null, "局终：" + switch (nz(winner)) {
                    case "player" -> "他赢了";
                    case "agent" -> "她赢了";
                    case "draw" -> "平局";
                    default -> nz(result);
                });
            }
            default -> add(lines, Kind.SYSTEM, null, "事件：" + type);
        }
    }

    // ── 蛋糕对决 ──────────────────────────────────────────────

    private static void cakeduel(JsonNode e, List<Line> lines, Outcome[] out) {
        String type = text(e, "type");
        if (type == null) {
            return;
        }
        if ("engine".equals(type)) {
            // 引擎事件是 {type:"engine", event:{type:"claim_made", player:0|1, claim:"…"}}
            JsonNode inner = e.get("event");
            String innerType = text(inner, "type");
            if ("claim_made".equals(innerType)) {
                JsonNode player = inner == null ? null : inner.get("player");
                String by = player != null && player.asInt(0) == 1 ? "agent" : "player";
                add(lines, Kind.SCORE, by, who(by) + "声明了「" + nz(text(inner, "claim")) + "」");
            }
            return;
        }
        if ("game_outcome".equals(type)) {
            // 引擎的 outcome 是**玩家视角**（win=玩家赢）；Outcome.status 统一成**她的**视角，
            // 否则会出现 "status=loss 但 winner=agent" 这种自相矛盾的战报。
            String engineOutcome = text(e, "outcome");
            String winner = "win".equals(engineOutcome) ? "player" : "loss".equals(engineOutcome) ? "agent" : null;
            out[0] = new Outcome("agent".equals(winner) ? "win" : "player".equals(winner) ? "loss" : null, winner);
            add(lines, Kind.RESULT, null, "局终：" + ("player".equals(winner) ? "他赢了" : "agent".equals(winner) ? "她赢了" : "平局"));
        }
    }

    // ── 你画我猜 ──────────────────────────────────────────────

    private static void pictionary(JsonNode e, List<Line> lines, Outcome[] out) {
        String type = text(e, "type");
        if (type == null) {
            return;
        }
        switch (type) {
            case "session_started" -> add(lines, Kind.START, null, "开局");
            case "guess_submitted" -> {
                String by = text(e, "by");
                JsonNode correct = e.get("correct");
                add(lines, Kind.GUESS, by, who(by) + "猜「" + nz(text(e, "text")) + "」"
                        + (correct != null && correct.asBoolean(false) ? "，猜中了" : "，不对"));
            }
            case "round_solved" -> add(lines, Kind.SCORE, text(e, "by"),
                    "「" + nz(text(e, "word")) + "」被猜中");
            case "round_skipped" -> add(lines, Kind.SCORE, text(e, "by"), "这一轮跳过");
            case "nori_redraw" -> add(lines, Kind.SYSTEM, "agent", "她要求重画");
            case "session_finished" -> {
                out[0] = new Outcome("finished", null);
                add(lines, Kind.RESULT, null, "局终：这一局结束");
            }
            case "round_started" -> {
                // 每轮都发，战报里不单独占位（信息量为零）
            }
            default -> add(lines, Kind.SYSTEM, null, "事件：" + type);
        }
    }

    // ── 兜底 ──────────────────────────────────────────────────

    private static void generic(JsonNode e, List<Line> lines, Outcome[] out) {
        String type = text(e, "type");
        if (type == null) {
            return;
        }
        if ("game_over".equals(type) || "game_ended".equals(type) || "game_outcome".equals(type)
                || "session_finished".equals(type)) {
            String winner = text(e, "winner");
            String status = text(e, "result");
            if (status == null) {
                status = text(e, "outcome");
            }
            out[0] = new Outcome(status, winner);
        }
        add(lines, Kind.SYSTEM, text(e, "by"), "事件：" + type);
    }

    // ── 小工具 ────────────────────────────────────────────────

    /**
     * 加一行；<b>连续重复的完全相同内容合并成一条</b>并标 {@code ×N}。
     *
     * <p>蛋糕对决里她会连着声明同一张牌（引擎每拍都会发 {@code claim_made}），
     * 不合并的话一局战报会变成十行"她声明了「soldier」"，人看着就是噪音。
     */
    private static void add(List<Line> lines, Kind kind, String by, String text) {
        if (!lines.isEmpty()) {
            Line last = lines.get(lines.size() - 1);
            if (last.kind() == kind && java.util.Objects.equals(last.by(), by)
                    && last.text().startsWith(text)) {
                int at = last.text().indexOf(" ×");
                String base = at >= 0 ? last.text().substring(0, at) : last.text();
                int count = 2;
                if (at >= 0) {
                    try {
                        count = Integer.parseInt(last.text().substring(at + 2)) + 1;
                    } catch (NumberFormatException ignored) {
                        count = 2;
                    }
                }
                lines.set(lines.size() - 1, new Line(kind, by, base + " ×" + count));
                return;
            }
        }
        lines.add(new Line(kind, by, text));
    }

    private static String who(String by) {
        return "agent".equals(by) ? "她" : "player".equals(by) ? "他" : "";
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || v.isContainer()) {
            return null;
        }
        return v.asString();
    }

    /** 供测试与外部构造：直接给事件数组。 */
    public static GameReport build(String cartridgeId, ArrayNode events) {
        return build(cartridgeId, null, 0, events);
    }
}
