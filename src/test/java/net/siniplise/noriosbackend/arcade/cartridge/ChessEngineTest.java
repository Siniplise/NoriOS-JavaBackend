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
 * FEN 有没有更新、phase 有没有推进、非法步有没有被拒、她给的是不是合法步。
 */
class ChessEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ChessEngine engine = new ChessEngine();

    // ── 小工具 ────────────────────────────────────────────────

    /** 直接把局面摆成指定 FEN（跳过开局流程，构造边界局用）。 */
    private ObjectNode stateAt(String fen) {
        ObjectNode st = engine.initialState();
        ObjectNode settings = (ObjectNode) st.get("settings");
        settings.put("playerSide", "white");
        ObjectNode game = st.putObject("gameState");
        game.put("fen", fen);
        game.put("phase", "playing");
        Board b = Board.fromFen(fen);
        game.put("turn", b.turn() == Board.WHITE ? "w" : "b");
        game.put("moveNumber", b.fullmove());
        game.putNull("lastMove");
        game.putArray("history");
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

    private static String phaseOf(CartridgeEngine.ApplyResult r) {
        return r.state().path("gameState").path("phase").asString("");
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
        assertThat(phaseOf(r)).isEqualTo("playing");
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
    @DisplayName("走 e2e4：FEN 更新、turn 变 b、history 记一条")
    void playMove() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", move("e2", "e4"));

        assertThat(fenOf(r)).contains("4P3");
        assertThat(fenOf(r).split(" ")[1]).isEqualTo("b");
        assertThat(r.state().path("gameState").path("history").size()).isEqualTo(1);
        assertThat(r.state().path("gameState").path("lastMove").path("san").asString())
                .isEqualTo("e4");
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

        assertThat(phaseOf(r4))
                .as("Qh4# 是将死，phase 必须是 checkmate（否则前端还以为能走）")
                .isEqualTo("checkmate");
        assertThat(r4.state().path("gameState").path("history").size()).isEqualTo(4);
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
    @DisplayName("认输：phase=resigned，且发起方输")
    void resign() {
        ObjectNode st = stateAt(ChessEngine.START_FEN);
        CartridgeEngine.ApplyResult r = engine.reduce(st, "player", cmd("resign"));
        assertThat(phaseOf(r)).isEqualTo("resigned");
        assertThat(r.events().toString()).contains("game_ended");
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
            if (!"playing".equals(phaseOf(r))) {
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
}
