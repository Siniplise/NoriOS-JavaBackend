package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝回合翻译器：**什么时候该她动**、**动哪一边**、**回复怎么变成引擎认的指令**。
 *
 * <p>这个卡带有两个方向相反的坑，测试按坑分三段：
 * <ul>
 *   <li>给词：只有上一轮收尾后才轮到她；否则玩家正猜着，她再给一次词会顶掉 history；</li>
 *   <li>猜牌：{@code current} 是本地帧字段（"刚猜完的人"）；上游 schema 没有它，
 *       必须靠 {@code history} 末条未结束 + {@code clueGiver} 不是她来判；</li>
 *   <li>指令：引擎读的是 {@code cell: 0..24}（格子下标），给词是平铺的 {@code word/count}。</li>
 * </ul>
 */
class CodenamesTurnPlannerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 固定 25 个棋盘词：key.B 的前两个是她的目标，第三个是怪兽。 */
    private static final String[] WORDS = {
            "森林", "河流", "石头", "火焰", "月亮",
            "星星", "云朵", "雨滴", "雪花", "松树",
            "狐狸", "兔子", "猫头鹰", "蝴蝶", "蘑菇",
            "苔藓", "藤蔓", "岩石", "山谷", "湖泊",
            "灯塔", "小船", "鱼群", "贝壳", "沙滩"
    };

    private final CodenamesTurnPlanner planner = new CodenamesTurnPlanner();

    private static JsonNode json(String s) {
        return MAPPER.readTree(s);
    }

    private static JsonNode reply(String actionsJson) {
        return json("{\"ok\":true,\"game\":\"codenames\",\"actions\":" + actionsJson + "}");
    }

    /**
     * 一帧完整局面：25 个词、双侧 key、全未翻开。
     *
     * @param whoseTurnToGive 该给词的一侧；null 表示帧里没这个字段
     * @param current         本地帧的"刚猜完的人"；null 表示上游 schema（没有这个字段）
     */
    private static ObjectNode state(String whoseTurnToGive, String current) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode gs = root.putObject("gameState");

        ArrayNode board = gs.putArray("board");
        for (int i = 0; i < WORDS.length; i++) {
            board.addObject().put("id", "c" + i).put("text", WORDS[i]);
        }

        ObjectNode key = gs.putObject("key");
        ArrayNode keyA = key.putArray("A");
        ArrayNode keyB = key.putArray("B");
        for (int i = 0; i < WORDS.length; i++) {
            // A 侧随便给一个怪兽，避免两侧完全对称掩盖 side 取错的问题。
            keyA.add(i == 3 ? "ASSASSIN" : "BYSTANDER");
            // B 侧（她）：0、1 是目标，2 是怪兽，其余中性。
            keyB.add(i < 2 ? "AGENT" : i == 2 ? "ASSASSIN" : "BYSTANDER");
        }

        ArrayNode cells = gs.putArray("cells");
        for (int i = 0; i < WORDS.length; i++) {
            ObjectNode cell = cells.addObject();
            cell.putNull("solvedBy");
            cell.putArray("bystanderMarks").addNull().addNull();
            cell.putNull("assassinatedBy");
        }

        gs.put("tokensRemaining", 9);
        gs.put("phase", "NORMAL");
        gs.putNull("winner");
        if (whoseTurnToGive != null) {
            gs.put("whoseTurnToGive", whoseTurnToGive);
        }
        if (current != null) {
            gs.put("current", current);
        }
        gs.putArray("history");

        root.put("counterpartSide", "A");
        root.put("agentSide", "B");
        root.putObject("settings").put("locale", "zh-CN").put("tokens", 9);
        root.putNull("tutorial");
        return root;
    }

    /** 往 history 末尾放一条"进行中的轮次"：某人给了词，还没人猜/没结束。 */
    private static void openTurn(ObjectNode root, String clueGiver, String word, int count) {
        ObjectNode gs = (ObjectNode) root.get("gameState");
        ArrayNode history = (ArrayNode) gs.get("history");
        ObjectNode turn = history.addObject();
        turn.put("clueGiver", clueGiver);
        turn.putObject("clue").put("word", word).put("count", count);
        turn.putArray("guesses");
        turn.putNull("endedBy");
    }

    private static TurnContext ctx(ObjectNode state) {
        return TurnContext.of(state);
    }

    // ── A. 该不该问：给词 ─────────────────────────────────────────────

    @Test
    @DisplayName("轮到她给词 ⇒ clueMode=true，legal 只有 clue，目标词来自她的地图")
    void plansClueWhenHerTurn() {
        var plan = planner.plan(ctx(state("B", null)).withDirective("给个稳一点的"));

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.game()).isEqualTo("codenames");
        assertThat(req.clueMode()).isTrue();
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.legalIds()).containsExactly("clue");
        assertThat(req.observation()).contains("轮到你给提示词").contains("森林");
        assertThat(req.directive()).isEqualTo("给个稳一点的");
        assertThat(req.image()).isNull();
    }

    @Test
    @DisplayName("玩家该给词 ⇒ 空，绝不替玩家开口")
    void emptyWhenPlayerToGive() {
        assertThat(planner.plan(ctx(state("A", "A")))).isEmpty();
    }

    @Test
    @DisplayName("上一轮还没收尾 ⇒ 就算 whoseTurnToGive 是她也不给词（防顶掉 history）")
    void noSecondClueWhileTurnOpen() {
        var root = state("B", null);
        openTurn(root, "A", "云朵", 2);

        // history 未结束、clueGiver 是 A：现在该她猜，而不是再给一次词。
        var plan = planner.plan(ctx(root));
        assertThat(plan).isPresent();
        assertThat(plan.get().clueMode()).isFalse();
    }

    @Test
    @DisplayName("她刚给完词、玩家正在猜 ⇒ 空，这一回合没有任何动作")
    void emptyWhenSheGaveClueAndPlayerIsGuessing() {
        var root = state("A", "A");
        openTurn(root, "B", "森林", 2);

        assertThat(planner.plan(ctx(root))).isEmpty();
    }

    // ── B. 该不该问：猜牌 ─────────────────────────────────────────────

    @Test
    @DisplayName("current=她、上一轮未结束 ⇒ clueMode=false，legal 含格子/收手/给词")
    void plansGuessWhenCurrentIsHer() {
        var root = state("A", "B");
        openTurn(root, "A", "森林", 2);

        var plan = planner.plan(ctx(root));

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.clueMode()).isFalse();
        assertThat(req.maxActions()).isEqualTo(9);
        assertThat(req.legalIds()).contains("cell:0", "cell:24", "end", "clue");
        assertThat(req.observation()).contains("现在是你要猜牌").contains("森林（2 个）");
    }

    @Test
    @DisplayName("没有 current（上游 schema）⇒ 靠 history 判定：末条未结束且 clueGiver 不是她 ⇒ 她猜")
    void plansGuessByHistoryWhenCurrentMissing() {
        var root = state("A", null);
        openTurn(root, "A", "河流", 1);

        var plan = planner.plan(ctx(root));

        assertThat(plan).isPresent();
        assertThat(plan.get().clueMode()).isFalse();
        assertThat(plan.get().observation()).contains("河流（1 个）");
    }

    @Test
    @DisplayName("current 指向玩家、history 未结束 ⇒ 空")
    void emptyWhenCurrentIsPlayer() {
        var root = state("A", "A");
        openTurn(root, "A", "森林", 2);

        assertThat(planner.plan(ctx(root))).isEmpty();
    }

    @Test
    @DisplayName("没有未翻开的格 ⇒ 空，省一次推理")
    void emptyWhenAllCellsSolved() {
        var root = state("A", "B");
        openTurn(root, "A", "森林", 2);
        ArrayNode cells = (ArrayNode) root.get("gameState").get("cells");
        for (JsonNode cell : cells) {
            ((ObjectNode) cell).put("solvedBy", "player");
        }

        assertThat(planner.plan(ctx(root))).isEmpty();
    }

    @Test
    @DisplayName("GAME_OVER / 无 state / 无 gameState ⇒ 空")
    void emptyWhenNothingToAsk() {
        var over = state("B", null);
        ((ObjectNode) over.get("gameState")).put("phase", "GAME_OVER");
        assertThat(planner.plan(ctx(over))).isEmpty();

        assertThat(planner.plan(null)).isEmpty();
        assertThat(planner.plan(TurnContext.of(null))).isEmpty();
        assertThat(planner.plan(TurnContext.of(json("{\"settings\":{}}")))).isEmpty();
    }

    // ── C. 回复 → 指令 ───────────────────────────────────────────────

    @Test
    @DisplayName("clue 回复 ⇒ submitClue{word,count}（平铺，本地引擎认的形状）")
    void toCommandClue() {
        var cmd = planner.toCommand(json(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"森林\",\"count\":2}}"));

        assertThat(cmd).isPresent();
        ObjectNode node = cmd.get();
        assertThat(node.get("type").asString()).isEqualTo("submitClue");
        assertThat(node.get("word").asString()).isEqualTo("森林");
        assertThat(node.get("count").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("actions=[\"cell:N\"] ⇒ submitGuess{cell:N}（格名不是词），多个取第一个合法")
    void toCommandGuess() {
        var cmd = planner.toCommand(reply("[\"cell:7\"]"));
        assertThat(cmd).isPresent();
        assertThat(cmd.get().get("type").asString()).isEqualTo("submitGuess");
        assertThat(cmd.get().get("cell").asInt()).isEqualTo(7);

        var first = planner.toCommand(reply("[\"cell:99\",\"cell:x\",\"cell:12\",\"cell:3\"]"));
        assertThat(first).isPresent();
        assertThat(first.get().get("cell").asInt()).isEqualTo(12);
    }

    @Test
    @DisplayName("actions=[\"end\"] ⇒ endTurn（收手必须保留）")
    void toCommandEnd() {
        var cmd = planner.toCommand(reply("[\"end\"]"));

        assertThat(cmd).isPresent();
        assertThat(cmd.get().get("type").asString()).isEqualTo("endTurn");
    }

    @Test
    @DisplayName("ok!=true / 空 actions / 脏动作 / 空词 ⇒ 空")
    void emptyWhenNothingExecutable() {
        assertThat(planner.toCommand(null)).isEmpty();
        assertThat(planner.toCommand(json("{\"actions\":[\"cell:1\"]}"))).as("缺 ok 当失败").isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":false,\"actions\":[\"cell:1\"]}"))).isEmpty();
        assertThat(planner.toCommand(reply("[]"))).isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":true}"))).isEmpty();
        assertThat(planner.toCommand(reply("[\"nonsense\",\"cell:25\",\"cell:-1\"]"))).isEmpty();
        assertThat(planner.toCommand(json(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"  \",\"count\":1}}")))
                .as("空白词不发").isEmpty();
    }

    @Test
    @DisplayName("给词的 count 缺失/越界 ⇒ 夹到 1..9，不让引擎因非法 count 拒掉")
    void clueCountIsClamped() {
        var missing = planner.toCommand(json(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"月亮\"}}"));
        assertThat(missing).isPresent();
        assertThat(missing.get().get("count").asInt()).isEqualTo(1);

        var tooBig = planner.toCommand(json(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"月亮\",\"count\":42}}"));
        assertThat(tooBig).isPresent();
        assertThat(tooBig.get().get("count").asInt()).isEqualTo(9);
    }

    // ── 注册 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("cartridgeId=codenames，能被 registry 找到")
    void registeredUnderCodenames() {
        assertThat(planner.cartridgeId()).isEqualTo("codenames");
        var registry = new TurnPlannerRegistry(List.of(planner));
        assertThat(registry.find("codenames")).containsSame(planner);
        assertThat(registry.find("chess")).isEmpty();
    }
}
