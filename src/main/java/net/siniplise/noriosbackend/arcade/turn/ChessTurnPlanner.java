package net.siniplise.noriosbackend.arcade.turn;

import java.util.Locale;
import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.game.driver.GameStatePatcher;
import net.siniplise.noriosbackend.game.chess.Board;
import net.siniplise.noriosbackend.game.chess.ChessPosition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 国际象棋的回合翻译器：本地 {@code gameState} → 问大脑的请求；大脑回复 → {@code move} 指令。
 *
 * <p>只做<b>翻译</b>，不碰网络、不碰版本号：局面来自 {@code CartridgeRuntime.state()}，
 * 拼 observation/legal 的细节全部交给 {@link ChessPosition#toRequest}——
 * 那是和 JS 侧逐字段对齐过的一份实现，这里再拼一遍只会多出一份会漂移的副本。
 *
 * <h2>"轮到她"的判据</h2>
 * 与 {@code ChessDriver.plan} 同一个口径（那边是帧流驱动，这里是本地驱动）：
 * <ol>
 *   <li>有合法 fen；</li>
 *   <li>{@code turnIsWhite() != playerIsWhite}（玩家执白 ⇒ 黑方走时才是她）；</li>
 *   <li>{@code hasMoves()}（将死/逼和时问了也是白花一次推理）。</li>
 * </ol>
 * {@code playerSide} 缺省/空 ⇒ 按玩家执白。任一条件不满足就 {@code empty}，
 * 调用方据此静默返回，这一帧什么都不做。
 *
 * <h2>命令的形状</h2>
 * {@code {"type":"move","from":"e2","to":"e4"}}，升变再加 {@code "promotion":"q"}。
 * 与 {@code ChessDriver.Turn.toCmd} 完全一致——上游只认这一种。
 */
@Component
public class ChessTurnPlanner implements TurnPlanner {

    private static final String CARTRIDGE_ID = "chess";

    /** 从 {@code moveHistory} 里回看的步数（对齐 {@code ChessDriver}）。 */
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ChessTurnPlanner.class);

    private static final int RECENT_LIMIT = 8;

    /**
     * flatten 用的 mapper。只用来 createObjectNode，不解析输入——
     * 与 {@code TurnContext.objectNode()} 等价，但不必每次调用都新建一个 mapper。
     */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * 上一次 {@link #plan} 用的局面（Q92）。
     *
     * <p>为什么需要：{@link #toCommand} 只拿得到 reply，没有局面；而大脑给的
     * {@code e2e5} 这类 id 形状合法、盘上却走不了。不按真实局面校验就一路送到
     * dispatch，引擎抛 {@code Illegal move}，llm 模式下变成前端报错、这盘棋停在她的回合。
     *
     * <p>同一回合里 {@code plan → 问大脑 → toCommand} 共用这一份快照；
     * {@code volatile} 因为 {@code toCommand} 跑在 reactor 的回调线程上。
     * 与 {@link CakeduelTurnPlanner#lastPosition} 同一个做法。
     */
    private volatile ChessPosition lastPosition;

    @Override
    public String cartridgeId() {
        return CARTRIDGE_ID;
    }

    @Override
    public Optional<GameTurnRequest> plan(TurnContext ctx) {
        // Q92：轮不到她就把快照清掉，免得下一个回合的 toCommand 拿旧局面去校验。
        lastPosition = null;
        if (ctx == null || ctx.state() == null || !ctx.state().isObject()) {
            return Optional.empty();
        }
        JsonNode state = ctx.state();
        // 局面在 state.gameState（快照见 ChessEngine#initialState），不在顶层。
        // 早先这里直接读 state.fen ⇒ 永远是 null ⇒ 她一整局都"不轮到她"，最后靠
        // recoveryCommand 兜底乱走一步（人看着像"她会下棋"，其实根本没问她）。
        JsonNode game = gameOf(state);
        if (game == null) {
            return Optional.empty();
        }
        // Q87：对局已结束（认输/和棋/将死等）就别再问——否则她给一条 move，
        // 引擎按 "Game is not in progress" 拒掉，llm 模式下会变成前端报错。
        if (isGameOver(game)) {
            return Optional.empty();
        }

        String fen = TurnContext.text(game, "fen");
        if (LOG.isDebugEnabled()) {
            LOG.debug("arcade: chess 局面键={} fen={} turn={}", game.propertyNames(),
                    fen == null ? "(无)" : fen.substring(0, Math.min(20, fen.length())),
                    TurnContext.text(game, "turn"));
        }
        Optional<ChessPosition> maybe = ChessPosition.tryFromFen(fen);
        if (maybe.isEmpty()) {
            return Optional.empty();
        }
        ChessPosition pos = maybe.get();
        lastPosition = pos;

        // 她执玩家颜色的反面。方向搞反是这类代码最难查的 bug，所以直接写成一个不等式。
        boolean playerIsWhite = isPlayerWhite(TurnContext.text(state.get("settings"), "playerSide"));
        if (pos.turnIsWhite() == playerIsWhite) {
            return Optional.empty();
        }
        if (!pos.hasMoves()) {
            return Optional.empty();
        }

        String recent = TurnContext.text(game, "recentMoves");
        if (recent == null) {
            // ★ moveHistory 是**数组**：text() 对容器返回 null 是刻意的，
            //   但绝不能拿 ArrayNode 当字符串读（asString 会抛）。
            recent = recentFromHistory(game);
        }
        return Optional.of(pos.toRequest(recent, ctx.directive()));
    }

    /**
     * 对局是否已结束（status 非 playing；旧存档没有 status 时回退 phase，与 ChessEngine#statusOf 同口径）。
     */
    static boolean isGameOver(JsonNode game) {
        if (game == null || game.isNull()) {
            return false;
        }
        String status = TurnContext.text(game, "status");
        if (status == null || status.isEmpty()) {
            String phase = TurnContext.text(game, "phase");
            if (phase == null || phase.isEmpty()) {
                return false;
            }
            status = switch (phase.toLowerCase(Locale.ROOT)) {
                case "opening", "middlegame", "endgame", "playing" -> "playing";
                default -> phase.toLowerCase(Locale.ROOT);
            };
        }
        return !"playing".equalsIgnoreCase(status);
    }

    /**
     * 从完整 runtime state 里取出棋盘局面。
     *
     * <p>先按 {@link GameStatePatcher#stateKeys()} 找 {@code gameState}/{@code game}；
     * 找不到再看是不是已经平铺好的局面（有 {@code fen}）。单元测试喂平铺 state，生产喂完整 state。
     */
    static JsonNode gameOf(JsonNode state) {
        if (state == null || !state.isObject()) {
            return null;
        }
        for (String key : GameStatePatcher.stateKeys()) {
            JsonNode game = state.get(key);
            if (game != null && game.isObject() && !game.isEmpty()) {
                return game;
            }
        }
        return state.has("fen") ? state : null;
    }

    @Override
    public Optional<ObjectNode> toCommand(JsonNode reply) {
        if (reply == null || !reply.isObject()) {
            return Optional.empty();
        }
        // ok=false 是"她没答上来"，不是"她选择不走"；两种都不能发指令，但前者调用方要记一笔。
        if (!TurnContext.bool(reply, "ok", false)) {
            return Optional.empty();
        }
        JsonNode actions = reply.get("actions");
        if (actions == null || !actions.isArray() || actions.isEmpty()) {
            return Optional.empty();
        }

        // 象棋一次只走一步：取第一个形状合法**且盘上合法**的 id（Q92）。
        //
        // 合法性按上一次 plan 的局面判定：形状校验（moveCommand）只挡掉脏串，
        // 挡不住「形状对、盘上走不了」的走法。那种走法以前会一路送到 dispatch，
        // 引擎抛 Illegal move → llm 模式下抛 ArcadeAgentException → 前端报错、
        // 这盘棋停在她的回合。现在返回 empty，LocalGameBrain 会带着提醒重问一次，
        // 仍不行才报错（与蛋糕对决、森林寻宝的非法动作同一口径）。
        //
        // 没 plan 过（快照为空）时一律不放行：宁可不发，也不送一条没校验过的棋。
        ChessPosition pos = lastPosition;
        if (pos == null) {
            return Optional.empty();
        }
        for (JsonNode item : actions) {
            if (item == null || !item.isString()) {
                continue;
            }
            Optional<ObjectNode> cmd = moveCommand(item.asString());
            if (cmd.isEmpty()) {
                continue;
            }
            String uci = item.asString().strip().toLowerCase(Locale.ROOT);
            if (pos.parseId(uci).isEmpty()) {
                LOG.debug("arcade: chess 她给的走法 {} 不在合法走法里（{} 条合法），跳过",
                        uci, pos.legalOptions().size());
                continue;
            }
            return cmd;
        }
        return Optional.empty();
    }

    /**
     * {@code e2e4} / {@code e7e8q} → {@code {"type":"move","from":"e2","to":"e4"}}。
     *
     * <p>用 {@link Board#parseSquare} 做形状校验（它认 filerank、不认 {@code e9} 这类脏串），
     * 再把解析回来的坐标写成名字：等于顺带做了一次规范化，不接受任何手工裁剪的猜测。
     */
    private static Optional<ObjectNode> moveCommand(String raw) {
        String uci = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (uci.length() != 4 && uci.length() != 5) {
            return Optional.empty();
        }
        int from;
        int to;
        try {
            from = Board.parseSquare(uci.substring(0, 2));
            to = Board.parseSquare(uci.substring(2, 4));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (from == to) {
            return Optional.empty();
        }

        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "move");
        cmd.put("from", Board.squareName(from));
        cmd.put("to", Board.squareName(to));
        if (uci.length() == 5) {
            char promotion = uci.charAt(4);
            if (promotion != 'q' && promotion != 'r' && promotion != 'b' && promotion != 'n') {
                return Optional.empty();
            }
            cmd.put("promotion", String.valueOf(promotion));
        }
        return Optional.of(cmd);
    }

    /** 从 {@code moveHistory} 数组取最近几步的 SAN，空格分隔；没有就返回 null。 */
    private static String recentFromHistory(JsonNode state) {
        JsonNode history = state.get("moveHistory");
        if (history == null || !history.isArray() || history.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, history.size() - RECENT_LIMIT);
        for (int i = from; i < history.size(); i++) {
            JsonNode item = history.get(i);
            String san = null;
            if (item != null && item.isObject()) {
                san = TurnContext.text(item, "san");
            } else if (item != null && item.isString()) {
                san = item.asString();
            }
            if (san != null && !san.isBlank()) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(san.strip());
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 玩家执白？缺省/空/大小写混乱一律按 white（与手势判据的默认值一致）。 */
    private static boolean isPlayerWhite(String playerSide) {
        return playerSide == null || playerSide.isBlank() || "white".equalsIgnoreCase(playerSide);
    }
}
