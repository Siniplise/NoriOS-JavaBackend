package net.siniplise.noriosbackend.arcade.cartridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import net.siniplise.noriosbackend.game.chess.Board;
import net.siniplise.noriosbackend.game.chess.Move;
import net.siniplise.noriosbackend.game.chess.MoveGen;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link ChessEngine} 的规则级验收。
 *
 * <h2>为什么还要这层测试</h2>
 * {@code tools/chess_probe.py} 只验"端到端能走棋"（协议 + 开局 + 她的应招）。
 * 但**终局判定、易位、升变、自将**这些用探针很难构造，而它们一旦错，
 * 表现是"棋局结束了玩家还能走"或"她走了一步不合法然后卡住"——都很难归因。
 *
 * <p>规则本身（{@link MoveGen}）已有自己的测试；这里只验**引擎对这层的接线**：
 * FEN 有没有更新、status 有没有推进（终局）、派生字段有没有算对、非法步有没有被拒、她给的是不是合法步。
 *
 * <p>★ Q74 之后 gameState 与前端 ChessScreen 的 reducer 输出逐字段同形（status/winner/turn/"white"/
 * moveHistory/startFen/...），这里从 state 字段层面盯住这个契约 —— 少一个 status，前端就当对局已结束。
 */
class ChessEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ChessEngine engine = new ChessEngine();

    // ── 小工具 ────────────────────────────────────────────────

    /** 直接把局面摆成指定 FEN（跳过开局流程，构造边界局用）；字段与前端 reducer 同形。 */
    private ObjectNode stateAt(String fen) {
        ObjectNode st = engine.initialState();
        ObjectNode settings = (ObjectNode) st.get("settings");
        settings.put("playerSide", "white");
        Board b = Board.fromFen(fen);
        ObjectNode game = st.putObject("gameState");
        game.put("fen", fen);
        game.put("pgn", "");
        game.put("turn", b.turn() == Board.WHITE ? "white" : "black");
        game.put("phase", "opening");
        game.put("status", "playing");
        game.put("fullMoveNumber", b.fullmove());
        game.put("halfMoveClock", b.halfmove());
        game.put("isCheck", false);
        game.put("isCheckmate", false);
        game.put("isStalemate", false);
        game.put("isDraw", false);
        game.put("isInsufficientMaterial", false);
        game.put("isThreefoldRepetition", false);
        game.putNull("winner");
        game.putArray("moveHistory");
        game.put("startFen", fen);
        game.putNull("openingMatch");
        return st;
    }

    private static ObjectNode move(String from, String to) {
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "move");
        cmd.put("from", from);
        cmd.put("to", to);
        return cmd;
    }

    private static ObjectNode cmd(String type) {
        ObjectNode c = MAPPER.createObjectNode();
        c.put("type", type);
        return c;
    }

    private static String fenOf(CartridgeEngine.ApplyResult r) {
        return r.state().path("gameState").path("fen").asString("");
    }

    /** 对局状态（前端 ChessScreen 看的就是这个字段）。 */
    private static String statusOf(CartridgeEngine.ApplyResult r) {
        return r.state().path("gameState").path("status").asString("");
    }

    /** 赢家颜色：null = 对局进行中，"white"/"black" = 胜方，"draw" = 和棋。 */
    private static String winnerOf(CartridgeEngine.ApplyResult r) {
        JsonNode w = r.state().path("gameState").path("winner");
        return (w == null || w.isNull()) ? null : w.asString();
    }

    /** 阶段标签：opening/middlegame/endgame（不是对局状态）。 */
    private static String phaseOf(CartridgeEngine.ApplyResult r) {
        return r.state().path("gameState").path("phase").asString("");
    }

    private static boolean flag(CartridgeEngine.ApplyResult r, String field) {
        return r.state().path("gameState").path(field).asBoolean(false);
    }

    // ── 初始状态 ──────────────────────────────────────────────

    @Test
    @DisplayName("初始 state 的形状：gameState 为 null，settings 三键齐全")
    void initialStateShape() {
        ObjectNode st = engine.initialState();
        assertThat(st.has("gameState")).isTrue();
        assertThat(st.get("gameState").isNull())
                .as("未开局必须是 null —— 给半成品对局前端会去渲染牌桌然后崩")
                .isTrue();
        assertThat(st.path("settings").path("playerSide").asString()).isEqualTo("white");
        assertThat(st.path("settings").path("difficulty").asString()).isNotBlank();
        assertThat(st.path("settings").path("locale").asString()).isNotBlank();
        // golden 实测这几个键存在且为 null
        for (String k : new String[]{"drawOffer", "takebackRequest", "tutorial",
                "debugScenarioId", "debugScenario"}) {
            assertThat(st.has(k)).as("顶层键 %s 必须存在（golden 实测）", k).isTrue();
            assertThat(st.get(k).isNull()).as("%s 初始应为 null", k).isTrue();
        }
    }

    // ── 开局 ──────────────────────────────────────────────────

    @Test
    @DisplayName("startGame：gameState 从 null 变成标准开局，走子方是白")
    void startGame() {
        ObjectNode st = engine.initialState();
        ObjectNode start = MAPPER.createObjectNode();
        start.put("type", "startGame");
        start.put("mode", "normal");
        start.put("side", "white");
        start.put("difficulty", "serious");

        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", start);

        assertThat(fenOf(r)).isEqualTo(ChessEngine.START_FEN);
        assertThat(statusOf(r)).as("对局状态走 status（旧实现写 phase，前端不认 → Q74）").isEqualTo("playing");
        assertThat(r.state().path("gameState").path("turn").asString()).isEqualTo("white");
        assertThat(phaseOf(r)).as("phase 只是阶段标签").isEqualTo("opening");
        assertThat(winnerOf(r)).as("开局时 winner 必须是 null").isNull();
        assertThat(r.state().path("settings").path("difficulty").asString()).isEqualTo("serious");
        assertThat(r.events().toString()).as("要有 game_start 事件").contains("game_start");
    }

    @Test
    @DisplayName("startGame：side=black 时玩家执黑，actingIndex 立刻指向玩家(0)")
    void startGameAsBlack() {
        ObjectNode start = MAPPER.createObjectNode();
        start.put("type", "startGame");
        start.put("side", "black");
        CartridgeEngine.ApplyResult r = engine.reduce(engine.initialState(), "player", start);

        // 白先走、玩家执黑 ⇒ 此刻轮到白 = 她（1）
        assertThat(engine.actingIndex(r.state()))
                .as("玩家执黑时开局是白方（她）先走")
                .isEqualTo(1);

        // 她走一步后应轮到玩家
        JsonNode herMove = engine.agentCommand(r.state());
        assertThat(herMove).as("她应该能给出开局着法").isNotNull();
        CartridgeEngine.ApplyResult after = engine.reduce(r.state(), "agent", herMove);
        assertThat(engine.actingIndex(after.state()))
                .as("她走完该轮到玩家")
                .isEqualTo(0);
    }

    // ── 走子 ──────────────────────────────────────────────────

    @Test
    @DisplayName("走 e2e4：FEN 更新、turn 变 black、moveHistory 记一条前端形状摘要")
    void playMove() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", move("e2", "e4"));

        assertThat(fenOf(r)).contains("4P3");
        assertThat(fenOf(r).split(" ")[1]).isEqualTo("b");
        JsonNode item = r.state().path("gameState").path("moveHistory").get(0);
        assertThat(r.state().path("gameState").path("moveHistory").size()).isEqualTo(1);
        assertThat(item.path("san").asString()).isEqualTo("e4");
        assertThat(item.path("by").asString()).isEqualTo("white");
        assertThat(item.path("piece").asString()).isEqualTo("p");
        assertThat(item.path("move").path("from").asString()).isEqualTo("e2");
        assertThat(item.path("move").path("to").asString()).isEqualTo("e4");
        assertThat(item.has("captured")).isFalse();
        assertThat(item.path("isPromotion").asBoolean()).isFalse();
        // 前端 ChessScreen 的 turn 是 "white"/"black"（旧实现的 "w"/"b" 会被判成"不是你的回合"）
        assertThat(r.state().path("gameState").path("turn").asString()).isEqualTo("black");
        assertThat(statusOf(r)).isEqualTo("playing");
        assertThat(winnerOf(r)).isNull();
        assertThat(r.state().path("gameState").path("pgn").asString()).isEqualTo("1. e4");
        assertThat(r.result().path("san").asString()).isEqualTo("e4");
    }

    @Test
    @DisplayName("非法步被拒：走对方的子 / 走不存在的格子")
    void rejectsIllegalMove() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        assertThatThrownBy(() -> engine.reduce(st, "player", move("e7", "e5")))
                .as("白方回合不能动黑棋")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
        assertThatThrownBy(() -> engine.reduce(st, "player", move("e2", "e9")))
                .as("不存在的格子")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
        assertThatThrownBy(() -> engine.reduce(st, "player", move("e2", "d5")))
                .as("兵不能斜着空走")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }

    @Test
    @DisplayName("不是自己的回合时，player 发指令被拒")
    void rejectsWhenNotYourTurn() {
        // 白先，玩家执黑 ⇒ 现在该她
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        ((ObjectNode) st.get("settings")).put("playerSide", "black");
        assertThatThrownBy(() -> engine.reduce(st, "player", move("e2", "e4")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessageContaining("turn");
    }

    // ── 终局 ──────────────────────────────────────────────────

    @Test
    @DisplayName("★ 笨蛋将死（fool's mate）：走完必须进 checkmate，否则玩家还能继续走")
    void detectsCheckmate() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        // 1. f3 e5  2. g4 Qh4#
        CartridgeEngine.ApplyResult r1 = engine.reduce(st, "player", move("f2", "f3"));
        CartridgeEngine.ApplyResult r2 = engine.reduce(r1.state(), "agent", move("e7", "e5"));
        CartridgeEngine.ApplyResult r3 = engine.reduce(r2.state(), "player", move("g2", "g4"));
        CartridgeEngine.ApplyResult r4 = engine.reduce(r3.state(), "agent", move("d8", "h4"));

        assertThat(statusOf(r4))
                .as("Qh4# 是将死，status 必须是 checkmate（否则前端还以为能走）")
                .isEqualTo("checkmate");
        assertThat(winnerOf(r4)).as("Qh4# 是黑方将死白方，赢家是下将的一方（黑）").isEqualTo("black");
        assertThat(flag(r4, "isCheck")).isTrue();
        assertThat(flag(r4, "isCheckmate")).isTrue();
        assertThat(flag(r4, "isStalemate")).isFalse();
        assertThat(r4.state().path("gameState").path("moveHistory").size()).isEqualTo(4);
        assertThat(r4.state().path("gameState").path("moveHistory").get(3).path("san").asString())
                .isEqualTo("Qh4#");
        assertThat(r4.state().path("gameState").path("moveHistory").get(3).path("isCheckmate").asBoolean())
                .isTrue();
        assertThat(r4.events().toString()).contains("game_ended");

        // 终局后不能再走
        assertThatThrownBy(() -> engine.reduce(r4.state(), "player", move("a2", "a3")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
        assertThat(engine.actingIndex(r4.state()))
                .as("终局后没人该动")
                .isEqualTo(-1);
        assertThat(engine.agentCommand(r4.state()))
                .as("终局后她不该再出着")
                .isNull();
    }

    @Test
    @DisplayName("认输：status=resigned、winner=对方颜色，且发出 game_ended")
    void resign() {
        // 玩家执白认输 ⇒ 赢家是黑
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", cmd("resign"));
        assertThat(statusOf(r)).isEqualTo("resigned");
        assertThat(winnerOf(r)).isEqualTo("black");
        assertThat(r.events().toString()).contains("game_ended");
        assertThatThrownBy(() -> engine.reduce(r.state(), "player", move("e2", "e4")))
                .as("认输后不能再走")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }

    // ── 特殊规则（这些最容易错，错了没人报错）──────────────────

    @Test
    @DisplayName("★ 王车易位：e1g1 必须走成易位，且 FEN 的易位权要更新")
    void castling() {
        // 白王 e1、白车 h1，f1/g1 空、未被攻击
        String fen = "r3k2r/pppppppp/8/8/8/8/PPPPPPPP/R3K2R w KQkq - 0 1";
        ObjectNode st = stateAt(fen);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", move("e1", "g1"));

        // 易位后王在 g1、车在 f1 ⇒ 棋盘第一段末应出现 "R4RK1" 之类
        String board = fenOf(r).split(" ")[0];
        assertThat(board.split("/")[7])
                .as("白王应到 g1、车到 f1（易位完成）")
                .contains("R");
        assertThat(fenOf(r).split(" ")[2])
                .as("白方易位权用掉后应从 KQkq 里去掉 K/Q")
                .doesNotContain("K");
        JsonNode item = r.state().path("gameState").path("moveHistory").get(0);
        assertThat(item.path("isCastling").asBoolean()).as("易位手必须标 isCastling").isTrue();
        assertThat(item.path("move").path("from").asString()).isEqualTo("e1");
        assertThat(item.path("move").path("to").asString()).isEqualTo("g1");
    }

    @Test
    @DisplayName("★ 兵升变：未指定棋子时默认升后")
    void promotionDefaultsToQueen() {
        // 白兵在 a7，可直接冲到 a8
        String fen = "8/P6k/8/8/8/8/8/K7 w - - 0 1";
        ObjectNode st = stateAt(fen);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", move("a7", "a8"));
        assertThat(fenOf(r).split(" ")[0])
                .as("a8 应变成白后（Q）")
                .startsWith("Q");
    }

    @Test
    @DisplayName("★ 兵升变：指定马时升马，不是升后")
    void promotionHonoursChoice() {
        String fen = "8/P6k/8/8/8/8/8/K7 w - - 0 1";
        ObjectNode st = stateAt(fen);
        ObjectNode mv = move("a7", "a8");
        mv.put("promotion", "n");
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", mv);
        assertThat(fenOf(r).split(" ")[0])
                .as("指定 n 就必须升马 —— 忽略指定的后果是玩家以为升了后")
                .startsWith("N");
        JsonNode item = r.state().path("gameState").path("moveHistory").get(0);
        assertThat(item.path("isPromotion").asBoolean()).isTrue();
        assertThat(item.path("promotionPiece").asString()).isEqualTo("n");
        assertThat(item.path("move").path("promotion").asString()).as("前端重放升变要看 move.promotion").isEqualTo("n");
    }

    @Test
    @DisplayName("自将（把王暴露给对方）必须被拒 —— MoveGen 已剔除，这里验接线")
    void rejectsSelfCheck() {
        // 白王 e1、白车 e2 挡在黑车 e8 前面；动 e2 车会让王被将 ⇒ 非法
        String fen = "4r2k/8/8/8/8/8/4R3/4K3 w - - 0 1";
        ObjectNode st = stateAt(fen);
        assertThatThrownBy(() -> engine.reduce(st, "player", move("e2", "a2")))
                .as("挪开挡车的子会让自己的王被将，必须拒绝")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }

    // ── 她的回合 ──────────────────────────────────────────────

    @Test
    @DisplayName("★ agentCommand 给的每一步都必须是合法的（给了非法步她会卡死）")
    void agentCommandIsAlwaysLegal() {
        // 她执白先走；之后用「谁该动」决定这一步是谁走
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        ((ObjectNode) st.get("settings")).put("playerSide", "black");

        JsonNode state = st;
        int herMoves = 0;
        for (int ply = 0; ply < 12; ply++) {
            Board board = Board.fromFen(state.path("gameState").path("fen").asString());
            List<Move> legal = MoveGen.legalMoves(board);
            if (legal.isEmpty()) {
                break;
            }
            boolean herTurn = engine.actingIndex(state) == 1;
            JsonNode c;
            String actor;
            if (herTurn) {
                c = engine.agentCommand(state);
                assertThat(c)
                        .as("第 %d 手轮到她，agentCommand 不该返回 null", ply + 1)
                        .isNotNull();
                actor = "agent";
                herMoves++;
            } else {
                // 玩家侧：直接拿一个合法步，不用 agentCommand（那是她的策略）
                Move m = legal.get(ply % legal.size());
                ObjectNode pc = MAPPER.createObjectNode();
                pc.put("type", "move");
                pc.put("from", Board.squareName(m.from()));
                pc.put("to", Board.squareName(m.to()));
                c = pc;
                actor = "player";
            }

            // 独立复算：她的指令必须能在 MoveGen 的合法步里找到
            Move resolved = MoveGen.legalMoves(board).stream()
                    .filter(m -> Board.squareName(m.from()).equals(c.path("from").asString())
                            && Board.squareName(m.to()).equals(c.path("to").asString()))
                    .findFirst().orElse(null);
            assertThat(resolved)
                    .as("第 %d 手（%s）给的 %s->%s 不是合法走法",
                            ply + 1, actor, c.path("from").asString(), c.path("to").asString())
                    .isNotNull();

            CartridgeEngine.ApplyResult r = engine.reduce(state, actor, c);
            state = r.state();
            if (!"playing".equals(statusOf(r))) {
                break;
            }
        }
        assertThat(herMoves).as("她应该实际走了若干步").isGreaterThan(2);
    }

    @Test
    @DisplayName("没开局时 agentCommand 返回 null（不该她动）")
    void agentCommandNullBeforeStart() {
        assertThat(engine.agentCommand(engine.initialState())).isNull();
    }

    // ── Q74：state schema 与前端 reducer 对齐 ──────────────────

    @Test
    @DisplayName("★ Q74：startGame 的 gameState 与前端 bn() 同形（status/winner/turn/moveHistory/...）")
    void gameStateMatchesFrontendShape() {
        ObjectNode start = MAPPER.createObjectNode();
        start.put("type", "startGame");
        start.put("side", "white");
        CartridgeEngine.ApplyResult r = engine.reduce(engine.initialState(), "player", start);
        JsonNode g = r.state().path("gameState");

        // 前端 ChessScreen 的分支只看 status；缺失 ≠ "playing" → 一进对局就被判成已结束，
        // 再读不到 winner → 结果页按"Nori 赢了"渲染（用户报的症状）。
        assertThat(statusOf(r)).isEqualTo("playing");
        assertThat(g.path("turn").asString()).isEqualTo("white");
        assertThat(g.path("winner").isNull()).as("对局进行中 winner 必须是 null").isTrue();
        assertThat(g.path("phase").asString()).as("phase 是阶段标签，不是对局状态").isEqualTo("opening");
        assertThat(g.path("startFen").asString()).isEqualTo(ChessEngine.START_FEN);
        assertThat(g.path("moveHistory").isArray()).isTrue();
        assertThat(g.path("moveHistory").size()).isZero();
        assertThat(g.path("fullMoveNumber").asInt()).isEqualTo(1);
        assertThat(g.path("halfMoveClock").asInt()).isZero();
        assertThat(g.path("isCheck").asBoolean()).isFalse();
        assertThat(g.path("isCheckmate").asBoolean()).isFalse();
        assertThat(g.path("isStalemate").asBoolean()).isFalse();
        assertThat(g.path("isDraw").asBoolean()).isFalse();
        assertThat(g.path("isInsufficientMaterial").asBoolean()).isFalse();
        assertThat(g.path("isThreefoldRepetition").asBoolean()).isFalse();
        assertThat(g.path("openingMatch").isNull()).isTrue();
        assertThat(g.path("pgn").asString()).isEmpty();
        for (String f : new String[]{"fen", "pgn", "turn", "phase", "status", "fullMoveNumber",
                "halfMoveClock", "isCheck", "isCheckmate", "isStalemate", "isDraw",
                "isInsufficientMaterial", "isThreefoldRepetition", "winner", "moveHistory",
                "startFen", "openingMatch"}) {
            assertThat(g.has(f)).as("gameState 缺前端 bn() 的字段 %s", f).isTrue();
        }
    }

    @Test
    @DisplayName("吃子手：moveHistory 摘要带 captured，且 by/move{piece,from,to}/san 与前端 ld() 同形")
    void moveHistoryItemCapturesPiece() {
        // 白王 e1 吃 e2 黑车
        String fen = "4k3/8/8/8/8/8/4r3/4K3 w - - 0 1";
        CartridgeEngine.ApplyResult r = engine.reduce(stateAt(fen), "player", move("e1", "e2"));
        JsonNode item = r.state().path("gameState").path("moveHistory").get(0);

        assertThat(item.path("by").asString()).isEqualTo("white");
        assertThat(item.path("piece").asString()).isEqualTo("k");
        assertThat(item.path("san").asString()).isEqualTo("Kxe2");
        assertThat(item.path("captured").asString()).isEqualTo("r");
        assertThat(item.path("move").path("piece").asString()).isEqualTo("k");
        assertThat(item.path("move").path("from").asString()).isEqualTo("e1");
        assertThat(item.path("move").path("to").asString()).isEqualTo("e2");
        assertThat(item.path("move").has("promotion")).isFalse();
        assertThat(item.path("isCheck").isBoolean()).isTrue();
        assertThat(item.path("isCastling").asBoolean()).isFalse();
        assertThat(item.path("isEnPassant").asBoolean()).isFalse();
        assertThat(item.has("promotionPiece")).isFalse();
    }

    @Test
    @DisplayName("★ 逼和：无合法步且未被将 → status=stalemate、winner=draw")
    void detectsStalemate() {
        // 黑王 a8，白后 b2→b6：a7/b7/b8 全被后控、a8 本身不被攻击 ⇒ 逼和（不是将死）
        String fen = "k7/8/8/8/8/8/1Q6/K7 w - - 0 1";
        CartridgeEngine.ApplyResult r = engine.reduce(stateAt(fen), "player", move("b2", "b6"));

        assertThat(statusOf(r)).isEqualTo("stalemate");
        assertThat(winnerOf(r)).isEqualTo("draw");
        assertThat(flag(r, "isStalemate")).isTrue();
        assertThat(flag(r, "isCheck")).isFalse();
        assertThat(flag(r, "isCheckmate")).isFalse();
        assertThat(flag(r, "isDraw")).as("前端 chess.js 的 isDraw() 包含 stalemate").isTrue();
        assertThat(r.events().toString()).contains("game_ended");
        assertThat(engine.actingIndex(r.state())).isEqualTo(-1);
    }

    @Test
    @DisplayName("★ 三次重复：Nf3 Nf6 Ng1 Ng8 两轮 → status=draw 且 isThreefoldRepetition")
    void detectsThreefoldRepetition() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        String[][] moves = {{"g1", "f3"}, {"g8", "f6"}, {"f3", "g1"}, {"f6", "g8"},
                {"g1", "f3"}, {"g8", "f6"}, {"f3", "g1"}, {"f6", "g8"}};
        JsonNode state = st;
        CartridgeEngine.ApplyResult last = null;
        for (int i = 0; i < moves.length; i++) {
            String actor = (i % 2 == 0) ? "player" : "agent";
            last = engine.reduce(state, actor, move(moves[i][0], moves[i][1]));
            state = last.state();
            if (i < moves.length - 1) {
                assertThat(statusOf(last)).as("第 %d 手后还没到三次重复，status 应仍是 playing", i + 1)
                        .isEqualTo("playing");
            }
        }
        assertThat(statusOf(last)).isEqualTo("draw");
        assertThat(winnerOf(last)).isEqualTo("draw");
        assertThat(flag(last, "isThreefoldRepetition")).isTrue();
        assertThat(flag(last, "isDraw")).isTrue();
        assertThat(state.path("gameState").path("moveHistory").size()).isEqualTo(8);
        assertThat(last.events().toString()).contains("game_ended");
    }

    @Test
    @DisplayName("★ 50 回合规则：halfMoveClock 到 100 → status=draw")
    void detectsFiftyMoveDraw() {
        // 半回合数 99、轮到白；白王走一步（无兵动、无吃子）→ 100
        String fen = "7k/8/8/8/8/8/4K3/R7 w - - 99 60";
        CartridgeEngine.ApplyResult r = engine.reduce(stateAt(fen), "player", move("e2", "e3"));

        assertThat(r.state().path("gameState").path("halfMoveClock").asInt()).isEqualTo(100);
        assertThat(statusOf(r)).isEqualTo("draw");
        assertThat(winnerOf(r)).isEqualTo("draw");
        assertThat(flag(r, "isDraw")).isTrue();
        assertThat(flag(r, "isCheckmate")).isFalse();
        assertThat(r.state().path("gameState").path("fullMoveNumber").asInt())
                .as("黑方还没走，fullMoveNumber 不应前进").isEqualTo(60);
    }

    @Test
    @DisplayName("★ 子力不足：只剩双王 → status=draw 且 isInsufficientMaterial")
    void detectsInsufficientMaterial() {
        String fen = "7k/8/8/8/8/8/8/6K1 w - - 0 1";
        CartridgeEngine.ApplyResult r = engine.reduce(stateAt(fen), "player", move("g1", "f1"));

        assertThat(statusOf(r)).isEqualTo("draw");
        assertThat(winnerOf(r)).isEqualTo("draw");
        assertThat(flag(r, "isInsufficientMaterial")).isTrue();
        assertThat(flag(r, "isDraw")).isTrue();
        assertThat(flag(r, "isCheckmate")).isFalse();
        assertThat(r.state().path("gameState").path("moveHistory").get(0).path("isCheckmate").asBoolean())
                .isFalse();
    }

    @Test
    @DisplayName("协议和棋：offerDraw → acceptDraw 后 status=draw、winner=draw、isDraw=true")
    void agreedDrawUpdatesStatusAndWinner() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        CartridgeEngine.ApplyResult offered = engine.reduce(st, "player", cmd("offerDraw"));
        assertThat(offered.state().path("drawOffer").isNull()).isFalse();
        assertThatThrownBy(() -> engine.reduce(offered.state(), "player", cmd("offerDraw")))
                .as("同一时刻只能有一个挂起的和棋请求")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);

        CartridgeEngine.ApplyResult accepted = engine.reduce(offered.state(), "agent", cmd("acceptDraw"));
        assertThat(statusOf(accepted)).isEqualTo("draw");
        assertThat(winnerOf(accepted)).isEqualTo("draw");
        assertThat(flag(accepted, "isDraw")).isTrue();
        assertThat(flag(accepted, "isCheck")).isFalse();
        assertThat(flag(accepted, "isCheckmate")).isFalse();
        assertThat(flag(accepted, "isStalemate")).isFalse();
        assertThat(accepted.state().path("drawOffer").isNull()).isTrue();
        assertThat(accepted.events().toString()).contains("game_ended");
        assertThatThrownBy(() -> engine.reduce(accepted.state(), "player", move("e2", "e4")))
                .as("和棋后不能再走")
                .isInstanceOf(CartridgeEngine.CommandRejected.class);
    }
}
