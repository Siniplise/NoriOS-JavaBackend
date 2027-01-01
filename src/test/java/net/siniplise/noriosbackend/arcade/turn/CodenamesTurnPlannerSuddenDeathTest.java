package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import net.siniplise.noriosbackend.game.GameTurnRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝的突然死亡（SUDDEN_DEATH）：引擎在这一阶段只接受猜格子
 * （{@code endTurn} 与给词都会被直接拒），所以 llm 模式必须由规划器自己给出猜牌请求。
 *
 * <p>修复前 plan() 只认 NORMAL 的「给词 / 猜牌」两条路，SD 时上一轮早已收尾
 * ⇒ 永远 empty，她一张都不翻、SD 卡死等玩家（Q86）。
 */
class CodenamesTurnPlannerSuddenDeathTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String[] WORDS = {
            "森林", "河流", "石头", "火焰", "月亮",
            "星星", "云朵", "雨滴", "雪花", "松树",
            "狐狸", "兔子", "猫头鹰", "蝴蝶", "蘑菇",
            "苔藓", "藤蔓", "岩石", "山谷", "湖泊",
            "灯塔", "小船", "鱼群", "贝壳", "沙滩"
    };

    private final CodenamesTurnPlanner planner = new CodenamesTurnPlanner();

    /**
     * 一帧突然死亡局面：玩家 A、她 B。key[A] 里 0、1 是她的目标（她要翻 key[对方]），
     * i==2 是怪兽；key[B] 里 i==4 是怪兽、其余中性。
     */
    private static ObjectNode state(String phase) {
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
            keyA.add(i < 2 ? "AGENT" : i == 2 ? "ASSASSIN" : "BYSTANDER");
            keyB.add(i == 4 ? "ASSASSIN" : "BYSTANDER");
        }

        ArrayNode cells = gs.putArray("cells");
        for (int i = 0; i < WORDS.length; i++) {
            ObjectNode cell = cells.addObject();
            cell.putNull("solvedBy");
            cell.putArray("bystanderMarks").addNull().addNull();
            cell.putNull("assassinatedBy");
        }

        gs.put("tokensRemaining", 0);
        gs.put("phase", phase);
        gs.putNull("winner");
        gs.putArray("history");

        root.put("counterpartSide", "A");
        root.put("agentSide", "B");
        root.putObject("settings").put("locale", "zh-CN").put("tokens", 9);
        root.putNull("tutorial");
        return root;
    }

    private static void markSolved(ObjectNode root, int index) {
        ObjectNode cell = (ObjectNode) root.get("gameState").get("cells").get(index);
        cell.put("solvedBy", "B");
    }

    @Test
    @DisplayName("突然死亡且她还有宝箱 ⇒ 规划出猜牌请求：legal 只有未翻格子，没有 end/clue")
    void plansSuddenDeathGuessWhenTargetsRemain() {
        var plan = planner.plan(TurnContext.of(state("SUDDEN_DEATH")).withDirective("该你了"));

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.game()).isEqualTo("codenames");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.clueMode()).isFalse();
        assertThat(req.observation()).contains("突然死亡").contains("你（Nori）这侧还剩 2 个");
        assertThat(req.legalIds()).contains("cell:0", "cell:24").doesNotContain("end", "clue");
    }

    @Test
    @DisplayName("突然死亡但她的目标已全部翻出 ⇒ 不出手（与引擎 canGuessInSuddenDeath 同判据）")
    void returnsEmptyWhenHerTargetsAreAllSolved() {
        ObjectNode root = state("SUDDEN_DEATH");
        markSolved(root, 0);
        markSolved(root, 1);

        assertThat(planner.plan(TurnContext.of(root))).isEmpty();
    }

    @Test
    @DisplayName("突然死亡只解掉一个目标 ⇒ 仍出手，且 observation 报剩余 1 个")
    void stillPlansWithOneTargetLeft() {
        ObjectNode root = state("SUDDEN_DEATH");
        markSolved(root, 0);

        var plan = planner.plan(TurnContext.of(root));
        assertThat(plan).isPresent();
        assertThat(plan.get().observation()).contains("你（Nori）这侧还剩 1 个");
        assertThat(plan.get().legalIds()).doesNotContain("cell:0").contains("cell:1");
    }

    @Test
    @DisplayName("突然死亡的回复 cell:N 翻译成 submitGuess{cell:N}")
    void turnsCellChoiceIntoSubmitGuess() {
        ObjectNode reply = MAPPER.createObjectNode();
        reply.put("ok", true);
        reply.put("game", "codenames");
        reply.putArray("actions").add("cell:5");

        var cmd = planner.toCommand(reply);
        assertThat(cmd).isPresent();
        JsonNode node = cmd.get();
        assertThat(node.get("type").asString()).isEqualTo("submitGuess");
        assertThat(node.get("cell").asInt()).isEqualTo(5);
    }
}
