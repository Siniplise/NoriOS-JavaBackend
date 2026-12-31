package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <h2>state 形状（与前端 reducer 同构，别改键名/取值）</h2>
 * <pre>
 * settings:       {playerSide, difficulty, locale}
 * gameState:      null = 未开局；开局后 18 个字段与前端 ChessScreen 的 bn() 完全同形：
 *                 {fen, pgn, turn("white"|"black"), phase("opening"|"middlegame"|"endgame"),
 *                  status("playing"|"checkmate"|"stalemate"|"draw"|"resigned"),
 *                  fullMoveNumber, halfMoveClock, isCheck, isCheckmate, isStalemate, isDraw,
 *                  isInsufficientMaterial, isThreefoldRepetition,
 *                  winner(null|"white"|"black"|"draw"),
 *                  moveHistory([{by, move{piece,from,to,promotion?}, piece, san, captured?,
 *                                isCheck, isCheckmate, isStalemate, isCastling,
 *                                isEnPassant, isPromotion, promotionPiece?}]),
 *                  startFen, openingMatch}
 * drawOffer / takebackRequest / tutorial / debugScenarioId / debugScenario: null
 * </pre>
 * ★ 顶层键是 {@code gameState}，**不是** {@code game}（那是 cakeduel 的）。
 * 前端与 {@code GameDriverService.STATE_KEYS} 都按这个键名找局面。
 *
 * <h2>Q74：为什么必须与前端 reducer 逐字段对齐</h2>
 * 前端 NormalApp 把后端 state 原样当 reducer 状态用（没有归一化/校验层），
 * ChessScreen 的界面分支直接看 {@code gameState.status}、{@code gameState.winner}、
 * {@code gameState.turn}（"white"/"black"）、{@code gameState.moveHistory}/{@code startFen}。
 * 旧实现只有 {fen, phase("playing"|"checkmate"|...), turn("w"|"b"), moveNumber, lastMove, history}：
 * status 缺失 ≠ "playing" ⇒ 一进对局就被判成已结束，winner 缺失 ⇒ 结果页按"Nori 赢了"渲染。
 *
 * <h2>为什么 moveHistory 只存每手摘要</h2>
 * 每条 patch 都要把变化的字段推给前端。存整盘快照会让 state 随步数线性膨胀
 * （60 步 × 64 格），而 FEN 一个字符串就够前端重建。前端用 startFen + moveHistory
 * 重放棋盘（from/to/promotion）与统计（by/captured）；三次重复判和在本类里也是重放它。
 *
 * <h2>status 与 phase 的分工</h2>
 * status 是对局状态（playing/checkmate/stalemate/draw/resigned），决定前端是否禁用棋盘、
 * 结果页显示什么；phase 只是阶段标签（opening/middlegame/endgame）。旧实现把对局状态写进
 * phase，前端不认它（Q74）。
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
        ObjectNode game = gameOf(state);
        String status = statusOf(game);
        if (!"playing".equals(status)) {
            throw new CommandRejected("Game is not in progress: " + status);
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

        // 历史里没有起点（旧 state / 测试手摆的局面）时，以走子前局面为起点：
        // startFen 是前端重放棋盘（Ld）和三次重复判定（本类）的共同起点，缺了它们都不成立。
        String existingStart = text(game, "startFen");
        if (existingStart == null || existingStart.isBlank()) {
            game.put("startFen", normalizedFen(board));
        }
        ArrayNode moveHistory = game.get("moveHistory") instanceof ArrayNode existing
                ? existing
                : game.putArray("moveHistory");

        // ★ 每手摘要必须与前端 ld() 同形：{by, move{piece,from,to,promotion?}, piece, san,
        //   captured?, isCheck, isCheckmate, isStalemate, isCastling, isEnPassant, isPromotion,
        //   promotionPiece?}。前端靠 move.from/to/promotion 重放棋盘、靠 by/captured 出统计。
        //   被吃的子要看走子前的棋盘：走完后 to 格要么已经换了子（升变）要么是空的。
        int capturedSquare = move.enPassant()
                ? move.to() + (board.turn() == Board.WHITE ? -16 : 16)
                : move.to();
        int capturedPiece = board.pieceAt(capturedSquare);
        List<Move> replies = MoveGen.legalMoves(after);
        boolean afterCheck = inCheck(after);
        boolean afterCheckmate = replies.isEmpty() && afterCheck;
        boolean afterStalemate = replies.isEmpty() && !afterCheck;

        ObjectNode item = moveHistory.addObject();
        item.put("by", board.turn() == Board.WHITE ? "white" : "black");
        ObjectNode moveNode = item.putObject("move");
        moveNode.put("piece", pieceLetter(board.pieceAt(move.from())));
        moveNode.put("from", Board.squareName(move.from()));
        moveNode.put("to", Board.squareName(move.to()));
        if (move.promotion() != 0) {
            moveNode.put("promotion", promotionLetter(move.promotion()));
        }
        item.put("piece", pieceLetter(board.pieceAt(move.from())));
        item.put("san", san);
        if (capturedPiece != Board.EMPTY) {
            item.put("captured", pieceLetter(capturedPiece));
        }
        item.put("isCheck", afterCheck);
        item.put("isCheckmate", afterCheckmate);
        item.put("isStalemate", afterStalemate);
        item.put("isCastling", move.castle());
        item.put("isEnPassant", move.enPassant());
        item.put("isPromotion", move.promotion() != 0);
        if (move.promotion() != 0) {
            item.put("promotionPiece", promotionLetter(move.promotion()));
        }
        // 历史太长会让每条 patch 都变重（整块 /gameState 推送）；保留最近 200 步足够复盘
        while (moveHistory.size() > 200) {
            moveHistory.remove(0);
        }

        // ★ 终局判定集中在这里：status 决定前端是否禁用棋盘；漏了它，棋局结束后玩家还能继续走
        //   而我们每一步都拒 —— 看起来像"卡住"。派生字段（isCheck/winner/phase/...）一次算全，
        //   与前端 bn() 的字段含义逐一对齐。
        refresh(game, after);

        String newStatus = statusOf(game);
        if (!"playing".equals(newStatus)) {
            ObjectNode ended = events.addObject();
            ended.put("type", "game_ended");
            ended.put("result", newStatus);
            ended.put("winner", eventWinnerOf(game, state));
        } else if (afterCheck) {
            events.addObject().put("type", "check");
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
        result.put("fen", normalizedFen(after));
    }


    private void resign(ObjectNode state, String actor, ArrayNode events, ObjectNode result) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull()) {
            throw new CommandRejected("Game not started");
        }
        String status = statusOf(game);
        if (!"playing".equals(status)) {
            throw new CommandRejected("Game is not in progress: " + status);
        }
        // ★ 认输只改 status/winner，其余派生字段保持局面原样（与前端 rd() reducer 一致）。
        //   winner 是"赢家颜色"：认输方的反色。
        boolean playerIsWhite = !"black".equalsIgnoreCase(
                state.path("settings").path("playerSide").asString("white"));
        boolean resignerIsWhite = "agent".equals(actor) ? !playerIsWhite : playerIsWhite;
        game.put("status", "resigned");
        game.put("winner", resignerIsWhite ? "black" : "white");
        ObjectNode ended = events.addObject();
        ended.put("type", "game_ended");
        ended.put("result", "resigned");
        // 事件里的 winner 仍是视角（player/agent），战报/驱动都按这个读
        ended.put("winner", "agent".equals(actor) ? "player" : "agent");
        result.put("ok", true);
    }


    private void offerDraw(ObjectNode state, ArrayNode events, ObjectNode result) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull()) {
            throw new CommandRejected("Game not started");
        }
        if (!"playing".equals(statusOf(game))) {
            throw new CommandRejected("Game is not in progress");
        }
        // 同时只能有一个挂起的和棋请求（前端 offerDraw reducer 的同口径保护）
        if (state.has("drawOffer") && !state.get("drawOffer").isNull()) {
            throw new CommandRejected("There is already a draw offer pending");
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
        if (!"playing".equals(statusOf(game))) {
            throw new CommandRejected("Game is not in progress");
        }
        // 与前端 respondDraw(accept) 同形：status=draw 同时表示协议和棋与规则和棋，
        // 前端结果页按 winner=draw 显示平局，所以 isDraw 置真、其余终局标志清零。
        game.put("status", "draw");
        game.put("winner", "draw");
        game.put("isDraw", true);
        game.put("isCheck", false);
        game.put("isCheckmate", false);
        game.put("isStalemate", false);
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
        if (game == null || !"playing".equals(statusOf(game))) {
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
        if (game == null || game.isNull() || !"playing".equals(statusOf(game))) {
            return null;
        }
        Board board = boardOf(state);
        List<Move> moves = MoveGen.legalMoves(board);
        return moves.isEmpty() ? null : moveCommand(moves.get(0));
    }

    @Override
    public int actingIndex(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || game.isNull() || !"playing".equals(statusOf(game))) {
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

    // ── gameState 构造（与前端 ChessScreen 的 bn() 同形，Q74）──────────

    /**
     * 新开一局的 gameState：全部字段按前端 reducer 的初始值先摆好，再用 {@link #refresh} 填真值。
     *
     * <p>★ 字段名/取值必须与前端 bn() 完全一致：前端 NormalApp 把后端 state 原样当 reducer
     * 状态用（没有归一化层），少一个 status 就会被当成"对局已结束"，少一个 winner 就显示"Nori 赢了"。
     */
    private static ObjectNode freshGameState(String fen) {
        ObjectNode g = MAPPER.createObjectNode();
        g.put("fen", fen);
        g.put("pgn", "");
        g.put("turn", "white");
        g.put("phase", "opening");
        g.put("status", "playing");
        g.put("fullMoveNumber", 1);
        g.put("halfMoveClock", 0);
        g.put("isCheck", false);
        g.put("isCheckmate", false);
        g.put("isStalemate", false);
        g.put("isDraw", false);
        g.put("isInsufficientMaterial", false);
        g.put("isThreefoldRepetition", false);
        g.putNull("winner");
        g.set("moveHistory", MAPPER.createArrayNode());
        g.put("startFen", fen);
        g.putNull("openingMatch");
        return refresh(g, Board.fromFen(fen));
    }

    /**
     * 按当前局面重算 gameState 的全部派生字段（对齐前端 bn()/Ra()）。
     *
     * <p>status：checkmate > stalemate > draw(50 回合/子力不足/三次重复) > playing；
     * winner：将死给胜方颜色，和棋给 "draw"，对局进行中为 null；
     * phase 是阶段标签（opening/middlegame/endgame），**不是** status —— 旧实现把
     * 对局状态写进 phase，前端却只看 status，结果一进对局就判"已结束"（Q74）。
     */
    private static ObjectNode refresh(ObjectNode game, Board board) {
        String fen = normalizedFen(board);
        ArrayNode moveHistory = game.get("moveHistory") instanceof ArrayNode existing
                ? existing
                : game.putArray("moveHistory");
        String startFen = text(game, "startFen");
        if (startFen == null || startFen.isBlank()) {
            startFen = fen;
        }

        boolean check = inCheck(board);
        boolean anyMove = !MoveGen.legalMoves(board).isEmpty();
        boolean checkmate = !anyMove && check;
        boolean stalemate = !anyMove && !check;
        boolean insufficient = isInsufficientMaterial(board);
        boolean threefold = isThreefoldRepetition(startFen, moveHistory, board);
        boolean fiftyMoves = board.halfmove() >= 100;
        // 与 chess.js 的 isDraw() 同序：50 回合 || 逼和 || 子力不足 || 三次重复（将死时也可能并列为真）
        boolean draw = fiftyMoves || stalemate || insufficient || threefold;
        String status = checkmate ? "checkmate" : stalemate ? "stalemate" : draw ? "draw" : "playing";
        String winner = checkmate
                ? (board.turn() == Board.WHITE ? "black" : "white")
                : ("playing".equals(status) ? null : "draw");

        game.put("fen", fen);
        game.put("pgn", pgnOf(startFen, moveHistory));
        game.put("turn", board.turn() == Board.WHITE ? "white" : "black");
        game.put("phase", phaseOf(board));
        game.put("status", status);
        game.put("fullMoveNumber", board.fullmove());
        game.put("halfMoveClock", board.halfmove());
        game.put("isCheck", check);
        game.put("isCheckmate", checkmate);
        game.put("isStalemate", stalemate);
        game.put("isDraw", draw);
        game.put("isInsufficientMaterial", insufficient);
        game.put("isThreefoldRepetition", threefold);
        if (winner == null) {
            game.putNull("winner");
        } else {
            game.put("winner", winner);
        }
        game.put("startFen", startFen);
        // 开局库匹配（前端 ed()）只在 UI 之外被 Ra() 用于 11~14 回合的开局判定，
        // 后端没有那份开局库，固定 null；phase 的 fullMoveNumber<=10 那段仍然一致。
        game.putNull("openingMatch");
        return game;
    }

    /** 阶段标签（前端 Ra()）：子力少/残局优先，其次开局（<=10 回合），否则中局。 */
    private static String phaseOf(Board board) {
        int total = 0;
        int nonPawnKing = 0;
        int value = 0;
        for (int rank = 0; rank < 8; rank++) {
            for (int file = 0; file < 8; file++) {
                int piece = board.pieceAt(rank * 16 + file);
                if (piece == Board.EMPTY) {
                    continue;
                }
                total++;
                int type = piece & Board.TYPE_MASK;
                if (type != Board.PAWN && type != Board.KING) {
                    nonPawnKing++;
                    value += valueOf(piece);
                }
            }
        }
        if (value <= 20 || nonPawnKing <= 6 || total <= 12) {
            return "endgame";
        }
        return board.fullmove() <= 10 ? "opening" : "middlegame";
    }

    /** 子力不足判和（前端 chess.js isInsufficientMaterial 的同口径）：双王、王+轻子、同色格主教。 */
    private static boolean isInsufficientMaterial(Board board) {
        int total = 0;
        int bishops = 0;
        int knights = 0;
        boolean lightBishop = false;
        boolean darkBishop = false;
        for (int rank = 0; rank < 8; rank++) {
            for (int file = 0; file < 8; file++) {
                int piece = board.pieceAt(rank * 16 + file);
                if (piece == Board.EMPTY) {
                    continue;
                }
                total++;
                int type = piece & Board.TYPE_MASK;
                if (type == Board.BISHOP) {
                    bishops++;
                    if (((rank + file) & 1) == 0) {
                        darkBishop = true;
                    } else {
                        lightBishop = true;
                    }
                } else if (type == Board.KNIGHT) {
                    knights++;
                }
            }
        }
        if (total == 2) {
            return true;
        }
        if (total == 3 && (bishops == 1 || knights == 1)) {
            return true;
        }
        // 除双王外全是主教：所有主教都在同色格才判和（chess.js 的 sum===0 || sum===s）
        return total == bishops + 2 && lightBishop != darkBishop;
    }

    /**
     * 三次重复判和（前端 chess.js isThreefoldRepetition 的同口径）：从 startFen 重放 moveHistory，
     * 统计"棋盘 + 行棋方 + 易位权 + 可吃的过路兵格"这四元组的出现次数，>=3 即成立。
     *
     * <p>为什么必须重放而不是看 fen 相等：同一个 fen 字符串可能带不带过路兵格（Board.toFen()
     * 无条件写 ep），而 chess.js 只有"对方兵真能吃"时才把 ep 计入局面身份。这里先用
     * {@link #enPassantField} 归一化，再比较。
     */
    private static boolean isThreefoldRepetition(String startFen, ArrayNode moveHistory, Board current) {
        // 三次重复至少要 8 个半回合，且这 8 步里不能有兵动/吃子（否则局面身份改变，无法三次相同）
        if (moveHistory.size() < 8 || current.halfmove() < 8) {
            return false;
        }
        for (int i = moveHistory.size() - 8; i < moveHistory.size(); i++) {
            JsonNode item = moveHistory.get(i);
            if (item == null || !item.isObject()) {
                return false;
            }
            JsonNode promoFlag = item.get("isPromotion");
            if ("p".equals(text(item, "piece")) || item.has("captured")
                    || (promoFlag != null && promoFlag.isBoolean() && promoFlag.booleanValue())) {
                return false;
            }
        }
        try {
            Board board = Board.fromFen(startFen);
            Map<String, Integer> counts = new HashMap<>();
            counts.merge(positionKey(board), 1, Integer::sum);
            for (JsonNode entry : moveHistory) {
                JsonNode moveNode = entry != null && entry.isObject() ? entry.get("move") : null;
                Move m = resolve(board, moveNode != null && moveNode.isObject() ? moveNode : entry);
                if (m == null) {
                    return false;
                }
                board = MoveGen.apply(board, m);
                counts.merge(positionKey(board), 1, Integer::sum);
            }
            String currentKey = positionKey(current);
            // 重放结果必须恰好是当前局面，否则说明历史被裁剪/损坏 —— 宁可不判，也不能错判和棋
            if (!positionKey(board).equals(currentKey)) {
                return false;
            }
            return counts.getOrDefault(currentKey, 0) >= 3;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 局面身份：棋盘 + 行棋方 + 易位权 + 可吃的过路兵（不含半回合/回合计数），与 chess.js 的 _hash 同口径。 */
    private static String positionKey(Board board) {
        String fen = board.toFen();
        String[] parts = fen.split(" ");
        String boardPart = parts.length > 0 ? parts[0] : fen;
        String castling = parts.length > 2 ? parts[2] : "-";
        return boardPart + " " + (board.turn() == Board.WHITE ? "w" : "b") + " " + castling
                + " " + enPassantField(board);
    }

    /** 过路兵字段：只有行棋方真的有兵能吃过路兵时才保留目标格，否则 "-"（chess.js 的 _updateEnPassantSquare）。 */
    private static String enPassantField(Board board) {
        int ep = board.epSquare();
        if (ep < 0) {
            return "-";
        }
        int pawn = Board.PAWN | board.turn();
        for (int delta : new int[]{-1, 1}) {
            int sq = ep + delta;
            if ((sq & Board.MASK88) == 0 && board.pieceAt(sq) == pawn) {
                return Board.squareName(ep);
            }
        }
        return "-";
    }

    /** 归一化后的 FEN：与 chess.js fen() 一样，不可吃的过路兵格写 "-"。 */
    private static String normalizedFen(Board board) {
        String fen = board.toFen();
        String[] parts = fen.split(" ");
        if (parts.length < 6) {
            return fen;
        }
        parts[3] = enPassantField(board);
        return String.join(" ", parts);
    }

    /** SAN 着法串（PGN 的 movetext）。前端不显示它，但状态里 pgn 字段与前端 bn() 同形。 */
    private static String pgnOf(String startFen, ArrayNode moveHistory) {
        Board board;
        try {
            board = Board.fromFen(startFen);
        } catch (RuntimeException e) {
            return "";
        }
        boolean whiteToMove = board.turn() == Board.WHITE;
        int moveNumber = board.fullmove();
        StringBuilder sb = new StringBuilder();
        for (JsonNode entry : moveHistory) {
            String san = entry != null && entry.isObject() ? text(entry, "san") : null;
            if (san == null) {
                break;
            }
            if (whiteToMove) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(moveNumber).append(". ");
            } else if (sb.length() == 0) {
                sb.append(moveNumber).append("... ");
            } else {
                sb.append(' ');
            }
            sb.append(san);
            if (!whiteToMove) {
                moveNumber++;
            }
            whiteToMove = !whiteToMove;
        }
        return sb.toString();
    }

    /** 棋子类型 → 前端 chess.js 的小写字母（p/n/b/r/q/k）。 */
    private static String pieceLetter(int piece) {
        return switch (piece & Board.TYPE_MASK) {
            case Board.PAWN -> "p";
            case Board.KNIGHT -> "n";
            case Board.BISHOP -> "b";
            case Board.ROOK -> "r";
            case Board.QUEEN -> "q";
            case Board.KING -> "k";
            default -> "";
        };
    }

    /** 事件 game_ended 的 winner（视角：player/agent/draw），与 gameState.winner（颜色）区分开。 */
    private static String eventWinnerOf(ObjectNode game, JsonNode state) {
        String colorWinner = text(game, "winner");
        if (colorWinner == null || "draw".equals(colorWinner)) {
            return "draw";
        }
        boolean playerIsWhite = !"black".equalsIgnoreCase(
                state.path("settings").path("playerSide").asString("white"));
        boolean winnerIsWhite = "white".equalsIgnoreCase(colorWinner);
        return (playerIsWhite == winnerIsWhite) ? "player" : "agent";
    }

    /**
     * 当前对局状态（前端字段 status）。
     *
     * <p>旧 state 没有 status（历史上对局状态写在 phase 里），读不到时回退旧 phase，
     * 让手摆的旧局面与测试用的平铺状态还能走。
     */
    private static String statusOf(JsonNode game) {
        if (game == null || game.isNull()) {
            return "playing";
        }
        String status = text(game, "status");
        if (status != null && !status.isEmpty()) {
            return status;
        }
        String phase = text(game, "phase");
        if (phase == null || phase.isEmpty()) {
            return "playing";
        }
        return switch (phase) {
            case "opening", "middlegame", "endgame", "playing" -> "playing";
            default -> phase;
        };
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
        String turn = state.path("gameState").path("turn").asString("white");
        boolean playerIsWhite = !"black".equalsIgnoreCase(playerSide);
        // 前端 turn 是 "white"/"black"；兼容旧 state 的 "w"/"b"
        boolean whiteToMove = !turn.toLowerCase(Locale.ROOT).startsWith("b");
        return (playerIsWhite == whiteToMove) ? 0 : 1;
    }

    private static boolean inCheck(Board board) {
        return MoveGen.kingAttacked(board, board.turn());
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
