package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.game.cakeduel.CakeduelRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 蛋糕对决回合翻译器：谁该动 + 命令形状。
 *
 * <p>相位/行动者的判据全部来自 {@link CakeduelRules}（照 {@code GameDriverService} 的 cakeduel 分支），
 * 所以测试用 {@link CakeduelRules#AGENT_INDEX} 造局面——环境变量 {@code NORI_AGENT_INDEX}
 * 改成 0 时这些用例仍然成立。
 *
 * <p>两条最容易写错、这里各钉一条：
 * <ul>
 *   <li>{@code block} 相位该动的是<b>被攻击方</b>，不是 {@code attackerIndex}；</li>
 *   <li>局面在 {@code state.game} 里，不在顶层（只认顶层会让她整局不动）。</li>
 * </ul>
 */
class CakeduelTurnPlannerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final int AGENT = CakeduelRules.AGENT_INDEX;
    private static final int PLAYER = CakeduelRules.other(AGENT);

    private static final String CARD_LIST =
            "[\"soldier\",\"archer\",\"wizard\",\"defender\",\"scientist\",\"wolfy\"]";

    private final CakeduelTurnPlanner planner = new CakeduelTurnPlanner();

    private static JsonNode json(String raw) {
        return MAPPER.readTree(raw);
    }

    /**
     * 造一份 runtime state：局面挂在 {@code game} 下（与真实 state 同形）。
     *
     * @param phase         相位
     * @param attackerIndex 攻击方下标
     * @param agentHand     她的手牌（牌号数组，会被塞进 {@code players[AGENT]}）
     * @param extra         追加到 game 里的字段（例如 {@code ,"attackingClaim":{...}}）
     */
    private static JsonNode state(String phase, int attackerIndex, String agentHand, String extra) {
        String playerSide = "{\"hand\":[1],\"cakes\":2}";
        String agentSide = "{\"hand\":" + agentHand + ",\"cakes\":3}";
        String players = AGENT == 0
                ? "[" + agentSide + "," + playerSide + "]"
                : "[" + playerSide + "," + agentSide + "]";
        return json("""
                {"settings":{"difficulty":"wizard"},
                 "game":{"phase":"%s","attackerIndex":%d,"cardList":%s,"players":%s%s}}
                """.formatted(phase, attackerIndex, CARD_LIST, players, extra));
    }

    // ── 谁该动 ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("攻击相位轮到她 ⇒ plan 有值，请求的 game 是 cakeduel（局面取自 state.game）")
    void planWhenAgentAttacks() {
        // 她手牌 [soldier, defender]：attack 相位只有 soldier 能宣称，defender 不能
        JsonNode state = state("attack", AGENT, "[0,3]", "");

        Optional<GameTurnRequest> request = planner.plan(TurnContext.of(state).withDirective("打他"));

        assertThat(request).isPresent();
        GameTurnRequest req = request.get();
        assertThat(req.game()).isEqualTo("cakeduel");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.directive()).isEqualTo("打他");
        assertThat(req.observation()).contains("蛋糕对决").contains("轮到你行动");
        assertThat(req.legalIds()).contains("claim:0", "pass", "concede");
        assertThat(req.legalIds()).as("盾兵不能宣称").doesNotContain("claim:1");
    }

    @Test
    @DisplayName("攻击相位是玩家 ⇒ 不轮到她，plan 为空")
    void planEmptyWhenPlayerAttacks() {
        JsonNode state = state("attack", PLAYER, "[0,3]", "");

        assertThat(planner.plan(TurnContext.of(state))).isEmpty();
    }

    @Test
    @DisplayName("★ 格挡相位：攻击方是玩家，该动的仍是她（actor 不是 attackerIndex）")
    void planWhenAgentMustBlock() {
        // 玩家宣称 soldier（物理），她手里有 defender（挡物理）
        JsonNode state = state("block", PLAYER, "[3]",
                ",\"attackingClaim\":{\"claim\":\"soldier\",\"cardIds\":[1]}");

        Optional<GameTurnRequest> request = planner.plan(TurnContext.of(state));

        assertThat(request).isPresent();
        assertThat(request.get().legalIds()).contains("claim:0", "pass", "challenge", "concede");
        assertThat(request.get().observation()).contains("对方宣称的伤害类型是「physical」");
    }

    @Test
    @DisplayName("本轮结束（bout_end）没人该动 ⇒ plan 为空")
    void planEmptyWhenBoutEnded() {
        JsonNode state = state("bout_end", AGENT, "[0,3]", "");

        assertThat(CakeduelTurnPlanner.gameOf(state)).isPresent();
        assertThat(CakeduelTurnPlanner.agentPhase(state.get("game"))).isEmpty();
        assertThat(planner.plan(TurnContext.of(state))).isEmpty();
    }

    @Test
    @DisplayName("局面已平铺（没有 state.game 那层）也认；空对象不认")
    void flatStateAcceptedButEmptyRejected() {
        JsonNode flat = state("attack", AGENT, "[0,3]", "").get("game");
        assertThat(planner.plan(TurnContext.of(flat))).as("平铺局面").isPresent();

        assertThat(planner.plan(TurnContext.of(json("{}")))).as("空对象不是局面").isEmpty();
        assertThat(planner.plan(TurnContext.of(json("{\"game\":{}}")))).isEmpty();
        assertThat(planner.plan(null)).isEmpty();
    }

    // ── 回复 → 命令 ────────────────────────────────────────────────────

    @Test
    @DisplayName("actions=[\"claim:0\"] ⇒ {\"type\":\"play\",\"action\":{claim, handIndices, claim 名}}")
    void claimBecomesPlayCommand() {
        planner.plan(TurnContext.of(state("attack", AGENT, "[0,3]", "")));

        Optional<ObjectNode> command = planner.toCommand(json("{\"ok\":true,\"actions\":[\"claim:0\"]}"));

        assertThat(command).isPresent();
        ObjectNode cmd = command.get();
        assertThat(cmd.get("type").asString()).isEqualTo("play");
        JsonNode action = cmd.get("action");
        assertThat(action.isObject()).as("action 是对象，不是相位字符串").isTrue();
        assertThat(action.get("type").asString()).isEqualTo("claim");
        assertThat(action.get("handIndices").get(0).asInt()).isEqualTo(0);
        // 牌名必须从手牌翻出来：引擎 makeClaim 会用 claimOptions().contains(claim) 校验
        assertThat(action.get("claim").asString()).isEqualTo("soldier");
    }

    @Test
    @DisplayName("没先 plan 过也能发不需要手牌的动作（pass）")
    void passWorksWithoutPlan() {
        Optional<ObjectNode> command = planner.toCommand(json("{\"ok\":true,\"actions\":[\"pass\"]}"));

        assertThat(command).isPresent();
        assertThat(command.get().get("type").asString()).isEqualTo("play");
        assertThat(command.get().get("action").get("type").asString()).isEqualTo("pass");
    }

    @Test
    @DisplayName("actions 为空 / ok 不是 true / id 不认识 ⇒ 没有命令")
    void noCommandCases() {
        planner.plan(TurnContext.of(state("attack", AGENT, "[0,3]", "")));

        assertThat(planner.toCommand(json("{\"ok\":true,\"actions\":[]}"))).isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":false,\"actions\":[\"pass\"]}"))).isEmpty();
        assertThat(planner.toCommand(json("{\"actions\":[\"pass\"]}"))).as("缺 ok 也算失败").isEmpty();
        assertThat(planner.toCommand(json("{\"ok\":true,\"actions\":[\"attack\"]}")))
                .as("引擎不认 \"attack\" 这种相位名做 action id").isEmpty();
        assertThat(planner.toCommand(null)).isEmpty();
    }
}
