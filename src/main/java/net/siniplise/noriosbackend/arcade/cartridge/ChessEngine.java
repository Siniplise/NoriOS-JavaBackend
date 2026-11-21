package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.siniplise.noriosbackend.game.chess.Board;
import net.siniplise.noriosbackend.game.chess.Move;
import net.siniplise.noriosbackend.game.chess.MoveGen;
import net.siniplise.noriosbackend.game.chess.San;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 国际象棋的服务端权威状态机（本地模式用）。
 *
 * <h2>这里**不重写**任何象棋规则</h2>
 * 走法生成、易位、吃过路兵、升变、将军判定早就在 {@code game/chess/} 里了
 * （{@link Board} 311 行 + {@link MoveGen} 382 行 + {@link San} 115 行）。
 * 本类只做三件事：**接协议、维护 state 形状、把结果转成 patch 友好的 JSON**。
 *
 * <p>这个分工是有意的：规则那份代码是给 driver/大脑做「局面描述」用的，已被大量对局验证过；
 * 在这里复制一份必然分叉，而分叉的后果是「她算的合法步」和「服务端认的合法步」不一致 ——
 * 表现为她偶发"走了不合法的一步然后卡住"，极难归因。
 *
 * <h2>state 形状（golden 实测，别改键名）</h2>
 * <pre>
 * settings:       {playerSide, difficulty, locale}
 * gameState:      null = 未开局；开局后见 {@link #startGame}
 * drawOffer / takebackRequest / tutorial / debugScenarioId / debugScenario: null
 * </pre>
 * ★ 顶层键是 {@code gameState}，**不是** {@code game}（那是 cakeduel 的）。
 * 前端与 {@code GameDriverService.STATE_KEYS} 都按这个键名找局面。
 *
 * <h2>为什么 history 只存 {from,to,san}</h2>
 * 每条 patch 都要把变化的字段推给前端。存整盘快照会让 state 随步数线性膨胀
 * （60 步 × 64 格），而 FEN 一个字符串就够前端重建。
 */
public class ChessEngine implements CartridgeEngine {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 标准开局 FEN。 */
    static final String START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    @Override
    public String cartridgeId() {
        return "chess";
    }

    @Override
    public ObjectNode initialState() {
        ObjectNode st = MAPPER.createObjectNode();
        ObjectNode settings = st.putObject("settings");
        settings.put("playerSide", "white");
        settings.put("difficulty", "casual");
        settings.put("locale", "zh-CN");
        st.putNull("gameState");
        st.putNull("drawOffer");
        st.putNull("takebackRequest");
        st.putNull("tutorial");
        st.putNull("debugScenarioId");
        st.putNull("debugScenario");
        return st;
    }

    @Override
    public ApplyResult reduce(JsonNode state, String actor, JsonNode cmd) {
        String type = text(cmd, "type");
        if (type == null || type.isEmpty()) {
            throw new CommandRejected("cmd.type is required");
        }
        ObjectNode next = (ObjectNode) state.deepCopy();
        ArrayNode events = MAPPER.createArrayNode();
        ObjectNode result = MAPPER.createObjectNode();

        switch (type) {
            case "startGame" -> startGame(next, cmd, events, result);
            case "move" -> playMove(next, actor, cmd, events, result);
            case "resign" -> resign(next, actor, events, result);
            case "offerDraw" -> offerDraw(next, events, result);
            case "acceptDraw" -> acceptDraw(next, events, result);
            case "declineDraw" -> {
                next.putNull("drawOffer");
                result.put("ok", true);
            }
            default -> throw new CommandRejected("Unsupported cmd: " + type);
        }
        return new ApplyResult(next, result, events);
    }

    // ── 命令实现 ──────────────────────────────────────────────

    private void startGame(ObjectNode state, JsonNode cmd, ArrayNode events, ObjectNode result) {
        ObjectNode settings = (ObjectNode) state.get("settings");
        if (settings == null) {
            settings = state.putObject("settings");
        }
        // golden 实测字段：{mode, side, difficulty}
        String side = text(cmd, "side");
        if (side != null && ("white".equals(side) || "black".equals(side))) {
            settings.put("playerSide", side);
        }
        String difficulty = text(cmd, "difficulty");
        if (difficulty != null && !difficulty.isBlank()) {
            settings.put("difficulty", difficulty);
        }
        String mode = text(cmd, "mode");
        if ("tutorial".equals(mode)) {
            ObjectNode tutorial = state.putObject("tutorial");
            tutorial.put("step", "free_play");
        } else {
            state.putNull("tutorial");
        }

        state.set("gameState", freshGameState(START_FEN));
        state.putNull("drawOffer");
        state.putNull("takebackRequest");

        ObjectNode started = events.addObject();
        started.put("type", "game_start");
        started.put("fen", START_FEN);
        started.put("playerSide", settings.path("playerSide").asString("white"));
        result.put("ok", true);
        result.put("fen", START_FEN);
    }

    private void playMove(ObjectNode state, String actor, JsonNode cmd, ArrayNode events, ObjectNode result) {
        Board board = boardOf(state);
        String phase = state.path("gameState").path("phase").asString("");
        if (!"playing".equals(phase)) {
            throw new CommandRejected("Game is not in playing phase: " + phase);
        }
        int mover = "agent".equals(actor) ? 1 : 0;
        if (mover != sideToMove(state)) {
            throw new CommandRejected("Not the mover's turn");
        }

        Move move = resolve(board, cmd);
        if (move == null) {
            throw new CommandRejected("Illegal move: " + text(cmd, "from") + "->" + text(cmd, "to"));
        }
        String san = San.of(board, move);
        Board after = MoveGen.apply(board, move);

        ObjectNode game = gameOf(state);
        game.put("fen", after.toFen());
        game.put("turn", after.turn() == Board.WHITE ? "w" : "b");
        game.put("moveNumber", after.fullmove());
        ObjectNode lastMove = game.putObject("lastMove");
        lastMove.put("from", Board.squareName(move.from()));
        lastMove.put("to", Board.squareName(move.to()));
        lastMove.put("san", san);
        ArrayNode history = game.withArray("history");
        ObjectNode item = history.addObject();
        item.put("from", Board.squareName(move.from()));
        item.put("to", Board.squareName(move.to()));
        item.put("san", san);
        // 历史太长会让每条 patch 都变重（整块 /gameState 推送）；保留最近 200 步足够复盘
        while (history.size() > 200) {
            history.remove(0);
        }

        // ★ 终局判定必须在这儿做：前端靠 phase 决定是否禁用棋盘。
        //   漏了它的后果是棋局结束后玩家还能继续走，而我们每一步都拒 —— 看起来像"卡住"。
        List<Move> replies = MoveGen.legalMoves(after);
        if (replies.isEmpty()) {
            boolean inCheck = MoveGen.kingAttacked(after, after.turn());
            game.put("phase", inCheck ? "checkmate" : "stalemate");
            ObjectNode ended = events.addObject();
            ended.put("type", "game_ended");
            ended.put("result", inCheck ? "checkmate" : "stalemate");
            ended.put("winner", inCheck ? (moveOwner(after) == 0 ? "player" : "agent") : "draw");
        } else if (inCheck(after)) {
            ObjectNode check = events.addObject();
            check.put("type", "check");
        }

        ObjectNode moved = events.addObject();
        moved.put("type", "move_made");
        // ★ 结构化：谁走的必须显式带上。战报/回放都靠它，
        //   不能指望下游从 san 或"上一手是谁"反推（同一格可能反复走）。
        moved.put("by", "agent".equals(actor) ? "agent" : "player");
        moved.put("from", Board.squareName(move.from()));
        moved.put("to", Board.squareName(move.to()));
        moved.put("san", san);

        result.put("ok", true);
        result.put("san", san);
        result.put("fen", after.toFen());
    }

    private void resign(ObjectNode state, String actor, ArrayNode events, ObjectNode result) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull()) {
            throw new CommandRejected("Game not started");
        }
        game.put("phase", "resigned");
        ObjectNode ended = events.addObject();
        ended.put("type", "game_ended");
        ended.put("result", "resigned");
        // 认输方是发起者
        ended.put("winner", "agent".equals(actor) ? "player" : "agent");
        result.put("ok", true);
    }

    private void offerDraw(ObjectNode state, ArrayNode events, ObjectNode result) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull()) {
            throw new CommandRejected("Game not started");
        }
        ObjectNode offer = state.putObject("drawOffer");
        offer.put("at", System.currentTimeMillis());
        events.addObject().put("type", "draw_offered");
        result.put("ok", true);
    }

    private void acceptDraw(ObjectNode state, ArrayNode events, ObjectNode result) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull()) {
            throw new CommandRejected("Game not started");
        }
        game.put("phase", "draw");
        state.putNull("drawOffer");
        ObjectNode ended = events.addObject();
        ended.put("type", "game_ended");
        ended.put("result", "agreed_draw");
        ended.put("winner", "draw");
        result.put("ok", true);
    }

    // ── 她的回合 ──────────────────────────────────────────────

    /**
     * 她该走什么。
     *
     * <p>策略刻意简单：**优先吃子（按被吃子力排序），否则随便一个合法步**。
     * 不做搜索 —— 真正的"她会下棋"来自外接大脑（25503 `/game-turn`）；
     * 这个方法只在**本地模式、没有大脑**时兜底，保证棋局能推进而不是僵住。
     * 如果想让她更强，正确做法是让 driver 调大脑，而不是在这里堆评估函数。
     *
     * <p>返回的一定是**合法**走法：`MoveGen.legalMoves` 已剔除会让自己被将的。
     */
    @Override
    public JsonNode agentCommand(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || !"playing".equals(game.path("phase").asString(""))) {
            return null;
        }
        if (sideToMove(state) != 1) {
            return null;
        }
        Board board = boardOf(state);
        List<Move> moves = MoveGen.legalMoves(board);
        if (moves.isEmpty()) {
            return null;
        }
        return moveCommand(pickMove(board, moves, game.path("fen").asString("")));
    }

    /**
     * 从合法走法里挑一步：**先比"吃了多值的东西"，平手时按局面散列选**。
     *
     * <p>为什么平手不能直接取第一个/最后一个：那会让她的开局永远是同一步
     * （实测第一版不管什么局面都走 {@code a7a6}），看起来像坏掉的机器人。
     * 用 FEN 的散列做平手选择 ⇒ 同一个局面仍然给出同一个答案（可复现、能写测试），
     * 但不同局面会散开。
     *
     * <p>这不是"棋力"：真正的棋力来自外接大脑（25503 `/game-turn`）。
     * 这里只要**合法且不呆板**，保证本地模式能推下去。
     */
    private static Move pickMove(Board board, List<Move> moves, String fen) {
        int bestScore = Integer.MIN_VALUE;
        List<Move> best = new ArrayList<>();
        for (Move m : moves) {
            int score = valueOf(board.pieceAt(m.to())) * 10 + (m.promotion() != 0 ? 90 : 0);
            if (score > bestScore) {
                bestScore = score;
                best.clear();
                best.add(m);
            } else if (score == bestScore) {
                best.add(m);
            }
        }
        if (best.size() == 1) {
            return best.get(0);
        }
        int idx = Math.floorMod(fen.hashCode() * 31 + board.fullmove(), best.size());
        return best.get(idx);
    }

    /** 兜底：她的动作被拒时，随便给一个合法步（绝不给 pass —— 象棋没有 pass）。 */
    @Override
    public JsonNode recoveryCommand(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull() || !"playing".equals(game.path("phase").asString(""))) {
            return null;
        }
        Board board = boardOf(state);
        List<Move> moves = MoveGen.legalMoves(board);
        return moves.isEmpty() ? null : moveCommand(moves.get(0));
    }

    @Override
    public int actingIndex(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull() || !"playing".equals(game.path("phase").asString(""))) {
            return -1;
        }
        return sideToMove(state);
    }

    // ── 工具 ──────────────────────────────────────────────────

    private static ObjectNode moveCommand(Move m) {
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "move");
        cmd.put("from", Board.squareName(m.from()));
        cmd.put("to", Board.squareName(m.to()));
        if (m.promotion() != 0) {
            cmd.put("promotion", promotionLetter(m.promotion()));
        }
        return cmd;
    }

    /**
     * 把 {@code {from,to,promotion?}} 解析成一个**合法** {@link Move}。
     *
     * <p>用「遍历合法走法找匹配」而不是「自己算是否合法」：
     * 后者必然与 {@link MoveGen} 分叉，而分叉就是"她和服务端对同一步看法不同"。
     *
     * @return 匹配不到（非法步/不是己方子/会造成自将）时返回 {@code null}
     */
    private static Move resolve(Board board, JsonNode cmd) {
        String fromName = text(cmd, "from");
        String toName = text(cmd, "to");
        if (fromName == null || toName == null) {
            return null;
        }
        int from;
        int to;
        try {
            from = Board.parseSquare(fromName);
            to = Board.parseSquare(toName);
        } catch (RuntimeException e) {
            return null;
        }
        if (from < 0 || to < 0) {
            return null;
        }
        String promo = text(cmd, "promotion");
        int promoPiece = parsePromotion(promo);

        List<Move> candidates = new ArrayList<>();
        for (Move m : MoveGen.legalMoves(board)) {
            if (m.from() == from && m.to() == to) {
                candidates.add(m);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        // 升变有 4 种走法（同一 from/to），必须按客户端指定的棋子挑；
        // 没指定时默认后（最符合玩家直觉，也避免"我以为升后结果升了马"）。
        for (Move m : candidates) {
            if (m.promotion() == promoPiece) {
                return m;
            }
        }
        for (Move m : candidates) {
            if (m.promotion() == Board.QUEEN) {
                return m;
            }
        }
        return candidates.get(0);
    }

    private static int parsePromotion(String promo) {
        if (promo == null || promo.isBlank()) {
            return 0;
        }
        return switch (promo.toLowerCase()) {
            case "q", "queen" -> Board.QUEEN;
            case "r", "rook" -> Board.ROOK;
            case "b", "bishop" -> Board.BISHOP;
            case "n", "knight" -> Board.KNIGHT;
            default -> 0;
        };
    }

    private static String promotionLetter(int piece) {
        return switch (piece) {
            case Board.QUEEN -> "q";
            case Board.ROOK -> "r";
            case Board.BISHOP -> "b";
            case Board.KNIGHT -> "n";
            default -> "q";
        };
    }

    private static ObjectNode freshGameState(String fen) {
        ObjectNode g = MAPPER.createObjectNode();
        Board board = Board.fromFen(fen);
        g.put("fen", fen);
        g.put("phase", "playing");
        g.put("turn", board.turn() == Board.WHITE ? "w" : "b");
        g.put("moveNumber", board.fullmove());
        g.putNull("lastMove");
        g.putArray("history");
        return g;
    }

    /**
     * 安全取 {@code gameState}。
     *
     * <p>★ 不能写 {@code (ObjectNode) state.get("gameState")}：
     * Jackson 的 {@code get()} 在字段存在但值为 {@code null} 时返回
     * <b>{@code NullNode}</b>（不是 Java null），强转会抛 {@code ClassCastException}。
     * 未开局的局面正是这种情况 ⇒ 只要有代码路径在 startGame 之前调
     * {@code agentCommand}/{@code actingIndex}，就会炸成一个看起来毫无道理的异常。
     * （这个 bug 是 {@code ChessEngineTest#agentCommandNullBeforeStart} 抓出来的。）
     *
     * @return 是对象则返回它；缺失/null/类型不对一律返回 {@code null}
     */
    private static ObjectNode gameOf(JsonNode state) {
        if (state == null) {
            return null;
        }
        JsonNode g = state.get("gameState");
        return (g != null && g.isObject()) ? (ObjectNode) g : null;
    }

    private static Board boardOf(JsonNode state) {
        String fen = state.path("gameState").path("fen").asString(null);
        if (fen == null || fen.isBlank()) {
            throw new CommandRejected("Game not started");
        }
        return Board.fromFen(fen);
    }

    /** 0 = 玩家，1 = 她。 */
    private static int sideToMove(JsonNode state) {
        String playerSide = state.path("settings").path("playerSide").asString("white");
        String turn = state.path("gameState").path("turn").asString("w");
        boolean playerIsWhite = !"black".equalsIgnoreCase(playerSide);
        boolean whiteToMove = "w".equalsIgnoreCase(turn);
        return (playerIsWhite == whiteToMove) ? 0 : 1;
    }

    private static boolean inCheck(Board board) {
        return MoveGen.kingAttacked(board, board.turn());
    }

    /** 刚走完的那一方（用于判定将死是谁赢）。 */
    private static int moveOwner(Board after) {
        // after.turn() 是"该走了"的一方，赢家是另一方
        return after.turn() == Board.WHITE ? 1 : 0;
    }

    /** 子力价值，只用于"优先吃子"的排序。 */
    private static int valueOf(int piece) {
        return switch (piece & Board.TYPE_MASK) {
            case Board.PAWN -> 1;
            case Board.KNIGHT, Board.BISHOP -> 3;
            case Board.ROOK -> 5;
            case Board.QUEEN -> 9;
            case Board.KING -> 100;
            default -> 0;
        };
    }

    private static String text(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return (v == null || v.isNull() || v.isContainer()) ? null : v.asString();
    }
}
