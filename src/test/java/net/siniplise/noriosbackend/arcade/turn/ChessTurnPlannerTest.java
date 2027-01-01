package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 象棋回合翻译器：**该不该问**、**问什么**、**回答怎么变成指令**。
 *
 * <p>这里盯住三件容易悄悄坏掉的事：
 * <ul>
 *   <li>方向：玩家执白轮到白方时绝不能替她走（会把玩家的回合吃掉）；</li>
 *   <li>请求：observation/legal 必须来自真实局面，不能是空壳；</li>
 *   <li>命令：形状必须与上游认的 {@code move} 完全一致，升变字母单独一位。</li>
 * </ul>
 */
class ChessTurnPlannerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String START = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
    /** 玩家走完 e4 之后：轮到黑方。 */
    private static final String AFTER_E4 = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1";

    private final ChessTurnPlanner planner = new ChessTurnPlanner();

    private static JsonNode json(String s) {
        return MAPPER.readTree(s);
    }

    private static ObjectNode state(String fen, String playerSide) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("fen", fen);
        node.put("status", "playing");
        if (playerSide != null) {
            node.putObject("settings").put("playerSide", playerSide);
        }
        return node;
    }

    private static JsonNode reply(String actionsJson) {
        return json("{\"ok\":true,\"game\":\"chess\",\"actions\":" + actionsJson + "}");
    }

    // ── 该不该问 ───────────────────────────────────────────────────────

    @Test
    @DisplayName("轮到她 ⇒ 有请求，observation/legal 来自真实局面")
    void plansWhenHerTurn() {
        var ctx = TurnContext.of(state(AFTER_E4, "white")).withDirective("走稳一点");

        var plan = planner.plan(ctx);

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.game()).isEqualTo("chess");
        assertThat(req.observation()).as("observation 必须非空").isNotBlank().contains("FEN");
        assertThat(req.legal()).as("legal 必须非空").isNotEmpty();
        assertThat(req.legalIds()).as("黑方开局 20 步").hasSize(20).contains("e7e5");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.clueMode()).isFalse();
        assertThat(req.image()).isNull();
        assertThat(req.directive()).as("玩家的话要原样带过去").isEqualTo("走稳一点");
    }

    @Test
    @DisplayName("轮到他（玩家执白且轮白方）⇒ 空，绝不替玩家走")
    void emptyWhenPlayerToMove() {
        assertThat(planner.plan(TurnContext.of(state(START, "white")))).isEmpty();
    }

    @Test
    @DisplayName("玩家执黑、轮到白方 ⇒ 轮到她（方向反过来也对）")
    void plansWhenPlayerIsBlack() {
        assertThat(planner.plan(TurnContext.of(state(START, "black")))).isPresent();
    }

    @Test
    @DisplayName("playerSide 大小写/缺失 ⇒ 一律按玩家执白")
    void playerSideDefaultsToWhite() {
        assertThat(planner.plan(TurnContext.of(state(AFTER_E4, null)))).isPresent();
        assertThat(planner.plan(TurnContext.of(state(AFTER_E4, "WHITE")))).isPresent();
        assertThat(planner.plan(TurnContext.of(state(START, "White")))).isEmpty();
    }

    @Test
    @DisplayName("无棋可走（将死）⇒ 空，省一次推理")
    void emptyWhenNoMoves() {
        // 愚人开局将死：轮到白方，玩家执黑时本该是她
        var dead = state("rnb1kbnr/pppp1ppp/8/4p3/6Pq/5P2/PPPPP2P/RNBQKBNR w KQkq - 1 3", "black");
        assertThat(planner.plan(TurnContext.of(dead))).isEmpty();
    }

    @Test
    @DisplayName("玩家认输后（status=resigned）轮到她也不出手——否则引擎会拒她的 move 并弹报错")
    void emptyAfterResign() {
        ObjectNode resigned = state(AFTER_E4, "white");
        resigned.put("status", "resigned");
        assertThat(planner.plan(TurnContext.of(resigned))).isEmpty();
    }

    @Test
    @DisplayName("和棋/将死等非 playing 状态同样不出手")
    void emptyWhenGameNotPlaying() {
        for (String status : new String[] {"draw", "checkmate", "stalemate", "RESIGNED"}) {
            ObjectNode done = state(AFTER_E4, "white");
            done.put("status", status);
            assertThat(planner.plan(TurnContext.of(done))).as(status).isEmpty();
        }
    }

    @Test
    @DisplayName("旧存档没有 status、phase 写的是终局状态 ⇒ 按终局处理")
    void legacyPhaseGameOver() {
        ObjectNode legacy = MAPPER.createObjectNode();
        legacy.put("fen", AFTER_E4);
        legacy.put("phase", "resigned");
        legacy.putObject("settings").put("playerSide", "white");
        assertThat(planner.plan(TurnContext.of(legacy))).isEmpty();

        ObjectNode opening = MAPPER.createObjectNode();
        opening.put("fen", AFTER_E4);
        opening.put("phase", "opening");
        opening.putObject("settings").put("playerSide", "white");
        assertThat(planner.plan(TurnContext.of(opening))).isPresent();
    }

    @Test
    @DisplayName("无 state / 无 fen / 坏 fen ⇒ 空（一条脏局面不该触发推理）")
    void toleratesMissingOrBadState() {
        assertThat(planner.plan(null)).isEmpty();
        assertThat(planner.plan(TurnContext.of(null))).isEmpty();
        assertThat(planner.plan(TurnContext.of(json("{\"status\":\"playing\"}")))).isEmpty();
        assertThat(planner.plan(TurnContext.of(json("{\"fen\":\"garbage\"}")))).isEmpty();
    }

    @Test
    @DisplayName("最近走法：recentMoves 优先；没有就从 moveHistory 数组取（对象与纯字符串都认）")
    void recentMovesFallbacks() {
        var withRecent = state(AFTER_E4, "white");
        withRecent.put("recentMoves", "e4");
        assertThat(planner.plan(TurnContext.of(withRecent)).orElseThrow().observation())
                .contains("最近几步：e4");

        var withHistory = state(AFTER_E4, "white");
        var history = withHistory.putArray("moveHistory");
        history.addObject().put("san", "e4");
        history.add("Nf6");
        assertThat(planner.plan(TurnContext.of(withHistory)).orElseThrow().observation())
                .contains("最近几步：e4 Nf6");

        // recentMoves 是数组时不能当字符串读（ArrayNode.asString 会抛），要退回 moveHistory
        var arrayRecent = state(AFTER_E4, "white");
        arrayRecent.putArray("recentMoves").add("e4");
        assertThat(planner.plan(TurnContext.of(arrayRecent))).isPresent();
    }

    // ── 回答 → 命令 ───────────────────────────────────────────────────

    @Test
    @DisplayName("actions=[\"e2e4\"] ⇒ move 指令（from/to 是格名，不升变不带 promotion）")
    void toCommandMove() {
        // Q92：先 plan 一份局面（玩家执黑 ⇒ 轮到白方＝她，e2e4 合法）
        assertThat(planner.plan(TurnContext.of(state(START, "black")))).isPresent();
        var cmd = planner.toCommand(reply("[\"e2e4\"]"));

        assertThat(cmd).isPresent();
        ObjectNode node = cmd.get();
        assertThat(node.get("type").asString()).isEqualTo("move");
        assertThat(node.get("from").asString()).isEqualTo("e2");
        assertThat(node.get("to").asString()).isEqualTo("e4");
        assertThat(node.has("promotion")).as("不升变就不该有 promotion").isFalse();
    }

    @Test
    @DisplayName("升变动作 e7e8q ⇒ 带上 promotion=q")
    void toCommandPromotion() {
        // 白兵 e7、黑王 a8：e7e8q 是合法升变；少了最后一位字母（e7e8）不算合法 id
        assertThat(planner.plan(TurnContext.of(state("k7/4P3/8/8/8/8/8/4K3 w - - 0 1", "black"))))
                .isPresent();
        var cmd = planner.toCommand(reply("[\"e7e8q\"]"));

        assertThat(cmd).isPresent();
        assertThat(cmd.get().get("from").asString()).isEqualTo("e7");
        assertThat(cmd.get().get("to").asString()).isEqualTo("e8");
        assertThat(cmd.get().get("promotion").asString()).isEqualTo("q");
    }

    @Test
    @DisplayName("空 actions / 缺失 actions / ok 非 true / 脏 id ⇒ 空，不发无效指令")
    void emptyWhenNothingExecutable() {
        assertThat(planner.toCommand(reply("[]"))).as("空数组").isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":true}"))).as("没有 actions").isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":false,\"actions\":[\"e2e4\"]}"))).as("ok=false").isEmpty();
        assertThat(planner.toCommand(json("{\"actions\":[\"e2e4\"]}"))).as("缺 ok 当失败").isEmpty();
        assertThat(planner.toCommand(reply("[\"nonsense\",\"e9e4\",\"e2e2\"]"))).as("全是脏 id").isEmpty();
        assertThat(planner.toCommand(null)).isEmpty();
    }

    @Test
    @DisplayName("多个动作取第一个合法形状（象棋一次只走一步）")
    void toCommandTakesFirstUsable() {
        assertThat(planner.plan(TurnContext.of(state(START, "black")))).isPresent();
        var cmd = planner.toCommand(reply("[\"nonsense\",\"g1f3\",\"e7e5\"]"));

        assertThat(cmd).isPresent();
        assertThat(cmd.get().get("from").asString()).isEqualTo("g1");
        assertThat(cmd.get().get("to").asString()).isEqualTo("f3");
    }

    // ── Q92：盘上合法性 ───────────────────────────────────────────────

    @Test
    @DisplayName("Q92：形状合法但盘上走不了（她执黑却给白兵的 e2e4）⇒ 跳过，取下一个合法走法")
    void illegalMoveIsSkipped() {
        // AFTER_E4 轮到黑方，玩家执白 ⇒ 轮到她
        assertThat(planner.plan(TurnContext.of(state(AFTER_E4, "white")))).isPresent();

        assertThat(planner.toCommand(reply("[\"e2e4\"]")))
                .as("e2e4 形状合法，但黑方走不了").isEmpty();

        var cmd = planner.toCommand(reply("[\"e2e4\",\"e7e5\"]"));
        assertThat(cmd).isPresent();
        assertThat(cmd.get().get("from").asString()).isEqualTo("e7");
        assertThat(cmd.get().get("to").asString()).isEqualTo("e5");
    }

    @Test
    @DisplayName("Q92：升变少了字母（e7e8）不算合法 id，只有 e7e8q 放行")
    void promotionNeedsLetter() {
        assertThat(planner.plan(TurnContext.of(state("k7/4P3/8/8/8/8/8/4K3 w - - 0 1", "black"))))
                .isPresent();
        assertThat(planner.toCommand(reply("[\"e7e8\"]"))).isEmpty();
        assertThat(planner.toCommand(reply("[\"e7e8q\"]"))).isPresent();
    }

    @Test
    @DisplayName("Q92：没 plan 过不放行；plan 判「轮不到她」会清掉旧快照")
    void withoutPlanOrAfterStalePlan() {
        assertThat(planner.toCommand(reply("[\"e2e4\"]")))
                .as("没 plan 过 ⇒ 没局面可校验 ⇒ 不发").isEmpty();

        // plan 拿到黑方回合（她）的快照，再 plan 一次玩家回合（轮不到她 ⇒ 清空）
        assertThat(planner.plan(TurnContext.of(state(AFTER_E4, "white")))).isPresent();
        assertThat(planner.plan(TurnContext.of(state(START, "white")))).isEmpty();
        assertThat(planner.toCommand(reply("[\"e7e5\"]")))
                .as("旧快照已清 ⇒ 不放行").isEmpty();
    }

    // ── 注册 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("cartridgeId=chess，能被 registry 找到")
    void registeredUnderChess() {
        assertThat(planner.cartridgeId()).isEqualTo("chess");
        var registry = new TurnPlannerRegistry(java.util.List.of(planner));
        assertThat(registry.find("chess")).containsSame(planner);
        assertThat(registry.find("codenames")).isEmpty();
    }
}
