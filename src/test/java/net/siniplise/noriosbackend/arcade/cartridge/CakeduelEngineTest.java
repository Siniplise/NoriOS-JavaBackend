package net.siniplise.noriosbackend.arcade.cartridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.siniplise.noriosbackend.arcade.CartridgeRuntime;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 蛋糕对决引擎的规则测试。
 *
 * <p>期望值来源：
 * <ul>
 *   <li>{@code golden/20261031-035029/ws.jsonl} —— Python 后端的真实开局帧（本机仓库里有，直接读）；</li>
 *   <li>参考实现的单元测试语义（provable lie / plausible claim / doubtful / stacking / bluff），
 *       我们按同样的局面自己造 state 来钉，不依赖第三方夹具路径。</li>
 * </ul>
 *
 * <p>随机数（洗牌）不追求与 Python 相同：golden 帧里的牌序是 Python 的 RNG，必然不同。
 * 比对时只把**随机数组**（deck / hand / discard / cardIds）当通配，其余逐字节对 ——
 * 这正是上游 parity 夹具的做法（README 明确写了 cakeduel 的洗牌区被 mask）。
 */
class CakeduelEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final List<String> BASE_CARDS = List.of(
            "soldier", "soldier", "soldier", "soldier", "soldier",
            "archer", "archer", "archer", "archer",
            "defender", "defender", "defender", "defender",
            "wizard", "wizard", "wizard",
            "scientist", "scientist", "scientist",
            "wolfy");

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static CakeduelEngine engine(long clock) {
        return new CakeduelEngine(() -> clock);
    }

    private static CakeduelEngine engine() {
        return engine(1000L);
    }

    private static ObjectNode start(CakeduelEngine engine, String difficulty) {
        return engine.reduce(engine.initialState(), "player", json("""
                {"type":"startGame","mode":"normal","difficulty":"%s"}
                """.formatted(difficulty))).state();
    }

    private static ObjectNode reduce(CakeduelEngine engine, ObjectNode state, String actor, String cmd) {
        return engine.reduce(state, actor, json(cmd)).state();
    }

    private static int handSize(JsonNode game, int player) {
        return game.path("players").path(player).path("hand").size();
    }

    private static List<String> eventTypes(ArrayNode events) {
        List<String> types = new ArrayList<>();
        for (JsonNode envelope : events) {
            JsonNode event = envelope.path("event");
            types.add(event.isObject()
                    ? event.path("type").asString()
                    : envelope.path("type").asString());
        }
        return types;
    }

    @Test
    @DisplayName("初始 state：7 个顶层键（与夹具一致，两个 debug 键也给 null）")
    void initialStateShape() {
        JsonNode state = engine().initialState();
        assertThat(state.path("config").isNull()).isTrue();
        assertThat(state.path("game").isNull()).isTrue();
        assertThat(state.path("tutorial").isNull()).isTrue();
        assertThat(state.path("lastError").isNull()).isTrue();
        assertThat(state.path("debugScenarioId").isNull()).isTrue();
        assertThat(state.path("debugScenario").isNull()).isTrue();
        assertThat(state.path("settings").path("difficulty").asString()).isEqualTo("soldier");
        assertThat(state.path("settings").path("roundsToWin").asInt()).isEqualTo(3);
        assertThat(state.path("settings").path("seed").asLong()).isEqualTo(20260127L);
    }

    @Test
    @DisplayName("startGame：seed/gameId 取固定时钟，开两局后手牌 4/4、牌堆 12、事件顺序固定")
    void startGameShape() {
        CakeduelEngine engine = engine(123456789L);
        CakeduelEngine.ApplyResult result = engine.reduce(engine.initialState(), "player", json("""
                {"type":"startGame","mode":"normal","difficulty":"wizard"}
                """));
        JsonNode state = result.state();
        JsonNode game = state.path("game");

        assertThat(state.path("settings").path("difficulty").asString()).isEqualTo("wizard");
        assertThat(state.path("settings").path("seed").asLong()).isEqualTo(123456789L);
        assertThat(state.path("config").path("gameId").asString()).isEqualTo("cakeduel_123456789");
        assertThat(state.path("config").path("seed").asLong()).isEqualTo(123456789L);
        assertThat(state.path("config").path("roundsToWin").asInt()).isEqualTo(3);
        assertThat(state.path("config").path("baseCardList").size()).isEqualTo(20);
        assertThat(state.path("config").path("specialCardList").size()).isEqualTo(10);
        assertThat(state.path("config").path("specialCardsToAdd").asInt()).isZero();

        assertThat(game.path("phase").asString()).isEqualTo("attack");
        assertThat(game.path("frame").asInt()).isZero();
        assertThat(game.path("lastEventId").asInt()).isZero();
        assertThat(game.path("attackerIndex").asInt()).isZero();
        assertThat(game.path("deck").size()).isEqualTo(12);
        assertThat(handSize(game, 0)).isEqualTo(4);
        assertThat(handSize(game, 1)).isEqualTo(4);
        assertThat(game.path("players").path(0).path("cakes").asInt()).isEqualTo(3);
        assertThat(game.path("players").path(1).path("cakes").asInt()).isEqualTo(4);
        assertThat(game.path("cardList").size()).isEqualTo(20);
        assertThat(game.path("config").path("gameId").asString()).isEqualTo("cakeduel_123456789");
        assertThat(game.path("gameEnded").isNull()).isTrue();
        assertThat(game.path("attackingClaim").isNull()).isTrue();
        assertThat(game.path("blockingClaim").isNull()).isTrue();

        assertThat(eventTypes(result.events())).containsExactly(
                "game_started", "deck_shuffled", "bout_started", "phase_changed",
                "card_drawn", "card_drawn");
    }

    @Test
    @DisplayName("难度非法：难度参数/设置的任何非法值都拒绝（消息与上游一致）")
    void rejectsBadDifficulty() {
        CakeduelEngine engine = engine();
        for (String bad : new String[]{"null", "7", "{}", "\"easy\""}) {
            String cmd = "{\"type\":\"startGame\",\"difficulty\":" + bad + "}";
            assertThatThrownBy(() -> engine.reduce(engine.initialState(), "player", json(cmd)))
                    .isInstanceOf(CartridgeEngine.CommandRejected.class)
                    .hasMessage("difficulty must be soldier, wizard, or assassin");
        }
        ObjectNode state = engine.reduce(engine.initialState(), "player",
                json("{\"type\":\"startGame\"}")).state();
        ((ObjectNode) state.get("settings")).put("difficulty", 7);
        assertThatThrownBy(() -> engine.reduce(state, "player", json("{\"type\":\"startGame\"}")))
                .hasMessage("difficulty must be soldier, wizard, or assassin");
    }

    @Test
    @DisplayName("claim → block：手牌 -1、attackingClaim 填好、事件是 claim_made + phase_changed")
    void claimMovesToBlock() {
        CakeduelEngine engine = engine();
        ObjectNode state = start(engine, "soldier");
        JsonNode game = state.get("game");
        JsonNode claimFrom = CakeduelEngine.legalActions(game).get(0).path("claimFrom");
        assertThat(claimFrom.size()).isGreaterThan(0);
        assertThat(claimFrom.toString()).doesNotContain("wolfy").doesNotContain("summoner");

        String claim = claimFrom.get(0).asString();
        CakeduelEngine.ApplyResult result = engine.reduce(state, "player", json("""
                {"type":"play","action":{"type":"claim","handIndices":[0],"claim":"%s"}}
                """.formatted(claim)));
        JsonNode next = result.state().path("game");
        assertThat(next.path("phase").asString()).isEqualTo("block");
        assertThat(next.path("frame").asInt()).isEqualTo(1);
        assertThat(handSize(next, 0)).isEqualTo(3);
        assertThat(next.path("attackingClaim").path("claim").asString()).isEqualTo(claim);
        assertThat(next.path("attackingClaim").path("cardIds").size()).isEqualTo(1);
        assertThat(next.path("players").path(0).path("lastAttackingClaim").asString()).isEqualTo(claim);
        assertThat(eventTypes(result.events())).containsExactly("claim_made", "phase_changed");
    }

    @Test
    @DisplayName("block 过牌 → 回到 attack 且攻击权交给对方（不是 review）")
    void passInBlockReturnsToAttackWithSwappedAttacker() {
        CakeduelEngine engine = engine();
        ObjectNode state = start(engine, "soldier");
        JsonNode claim = CakeduelEngine.legalActions(state.get("game")).get(0).path("claimFrom").get(0);
        state = reduce(engine, state, "player", """
                {"type":"play","action":{"type":"claim","handIndices":[0],"claim":"%s"}}
                """.formatted(claim.asString()));
        assertThat(state.path("game").path("phase").asString()).isEqualTo("block");

        state = reduce(engine, state, "agent", """
                {"type":"play","action":{"type":"pass"}}
                """);
        assertThat(state.path("game").path("phase").asString()).isEqualTo("attack");
        assertThat(state.path("game").path("attackerIndex").asInt()).isEqualTo(1);
        // 过牌会清掉本轮 claim
        assertThat(state.path("game").path("attackingClaim").isNull()).isTrue();
    }

    @Test
    @DisplayName("两次连续过牌（轮到谁裁）→ 按蛋糕数结束本 bout，输家先攻")
    void doublePassEndsBoutByCakes() {
        CakeduelEngine engine = engine();
        ObjectNode state = start(engine, "soldier");
        state = reduce(engine, state, "player", "{\"type\":\"play\",\"action\":{\"type\":\"pass\"}}");
        assertThat(state.path("game").path("attackerIndex").asInt()).isEqualTo(1);
        state = reduce(engine, state, "agent", "{\"type\":\"play\",\"action\":{\"type\":\"pass\"}}");
        JsonNode game = state.path("game");
        assertThat(game.path("boutWinners").size()).isEqualTo(1);
        // 蛋糕 3 vs 4 ⇒ 玩家输，赢家=1；下一 bout 输家（玩家）先攻
        assertThat(game.path("boutWinners").path(0).asInt()).isEqualTo(1);
        assertThat(game.path("attackerIndex").asInt()).isZero();
    }

    @Test
    @DisplayName("挑战：只有每张牌都真才算真 —— 一张真牌盖不住一张诈")
    void challengeFailsUnlessEveryCardIsReal() {
        CakeduelEngine engine = engine();
        // 玩家宣称 wizard，真实打出的却是 wizard + soldier；她（agent）在 block 相位挑战
        ObjectNode state = staged(engine, "block", 0,
                List.of("soldier"), new Pending("wizard", List.of("wizard", "soldier")), null);
        // 直接以 agent 身份挑战（她是否会选择挑战是另一条用例的事）
        JsonNode result = engine.reduce(state, "agent",
                json("{\"type\":\"play\",\"action\":{\"type\":\"challenge\"}}"))
                .state().path("game");
        assertThat(result.path("boutWinners").path(0).asInt()).isEqualTo(1);
        assertThat(result.path("phase").asString()).isEqualTo("attack");
    }

    @Test
    @DisplayName("concede：直接结束整局，并产生 game_outcome=loss")
    void concedeEndsGame() {
        CakeduelEngine engine = engine();
        ObjectNode state = start(engine, "soldier");
        CakeduelEngine.ApplyResult result = engine.reduce(state, "player",
                json("{\"type\":\"play\",\"action\":{\"type\":\"concede\"}}"));
        JsonNode game = result.state().path("game");
        assertThat(game.path("gameEnded").path("winner").asInt()).isEqualTo(1);
        assertThat(eventTypes(result.events())).containsExactly(
                "concede_made", "game_ended", "game_outcome");
        assertThat(result.events().get(2).path("outcome").asString()).isEqualTo("loss");
    }

    @Test
    @DisplayName("她的决策：能证明的诈 ⇒ challenge")
    void agentChallengesProvableLie() {
        CakeduelEngine engine = engine();
        // block 相位：玩家宣称 wizard，但 Nori 手里握着全部 3 张 wizard
        ObjectNode state = staged(engine, "block", 0,
                List.of("wizard", "wizard", "wizard", "soldier"),
                new Pending("wizard", List.of("soldier")), null);
        JsonNode command = engine.agentCommand(state);
        assertThat(command.path("action").path("type").asString()).isEqualTo("challenge");
        CakeduelEngine.ApplyResult result = engine.reduce(state, "agent", command);
        JsonNode call = result.events().get(0).path("event");
        assertThat(call.path("type").asString()).isEqualTo("challenge_made");
        assertThat(call.path("success").asBoolean()).isTrue();
        assertThat(result.state().path("game").path("boutWinners").path(0).asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("她的决策：合理的宣称不冒险挑战 ⇒ pass")
    void agentPassesPlausibleClaim() {
        CakeduelEngine engine = engine();
        ObjectNode state = staged(engine, "review", 1,
                List.of("archer", "wizard", "scientist"),
                new Pending("soldier", List.of("soldier")),
                new Pending("defender", List.of("defender")));
        JsonNode command = engine.agentCommand(state);
        assertThat(command.path("action").path("type").asString()).isEqualTo("pass");
    }

    @Test
    @DisplayName("她的决策：只剩最后一张未见 ⇒ 质疑")
    void agentChallengesDoubtfulClaim() {
        CakeduelEngine engine = engine();
        ObjectNode state = staged(engine, "review", 1,
                List.of("scientist", "scientist", "soldier"),
                new Pending("wizard", List.of("wizard")),
                new Pending("scientist", List.of("soldier")));
        JsonNode command = engine.agentCommand(state);
        assertThat(command.path("action").path("type").asString()).isEqualTo("challenge");
    }

    @Test
    @DisplayName("她的决策：手里有能挡的真牌 ⇒ 诚实地挡，而不是赌")
    void agentBlocksHonestly() {
        CakeduelEngine engine = engine();
        ObjectNode state = staged(engine, "block", 0,
                List.of("wizard", "wizard", "scientist", "soldier"),
                new Pending("wizard", List.of("wizard")), null);
        JsonNode command = engine.agentCommand(state);
        assertThat(command.path("action").path("type").asString()).isEqualTo("claim");
        assertThat(command.path("action").path("claim").asString()).isEqualTo("scientist");
        assertThat(command.path("action").path("handIndices").path(0).asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("她的决策：难度决定诈不诈（soldier 不诈 / wizard 用第一张 / assassin 用垃圾牌）")
    void agentDifficultyChangesPlay() {
        CakeduelEngine engine = engine();
        ObjectNode base = staged(engine, "attack", 1,
                List.of("defender", "wolfy", "scientist"), null, null);
        assertThat(engine.agentCommand(withDifficulty(base, "soldier")).path("action").path("type").asString())
                .isEqualTo("pass");
        JsonNode normal = engine.agentCommand(withDifficulty(base, "wizard"));
        assertThat(normal.path("action").path("type").asString()).isEqualTo("claim");
        assertThat(normal.path("action").path("claim").asString()).isEqualTo("soldier");
        assertThat(normal.path("action").path("handIndices").path(0).asInt()).isZero();
        JsonNode hard = engine.agentCommand(withDifficulty(base, "assassin"));
        assertThat(hard.path("action").path("claim").asString()).isEqualTo("soldier");
        assertThat(hard.path("action").path("handIndices").path(0).asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("pick 相位：本实现不产生（special 卡整块剔除）—— 但合法动作查询不能抛")
    void legalActionsSurvivesOddPhases() {
        CakeduelEngine engine = engine();
        ObjectNode state = start(engine, "soldier");
        ObjectNode game = (ObjectNode) state.get("game");
        game.put("phase", "pick");
        ObjectNode effect = ((ArrayNode) game.get("pickPhaseEffects")).addObject();
        effect.put("player", 1);
        // special 卡整块剔除后 pick 相位不会出现；这里只钉"查询不抛、也没有可行动作"。
        assertThat(CakeduelEngine.legalActions(game)).isEmpty();
    }

    @Test
    @DisplayName("debug 场景：实体 id 从 1000 连续递增，数量与场景一致")
    void debugScenarioEntities() {
        CakeduelEngine engine = engine();
        CakeduelEngine.ApplyResult result = engine.reduce(engine.initialState(), "player",
                json("{\"type\":\"debugLoadScenario\",\"scenarioId\":\"attack-phase\"}"));
        JsonNode scenario = result.state().path("debugScenario");
        assertThat(result.state().path("debugScenarioId").asString()).isEqualTo("attack-phase");
        assertThat(scenario.path("playerHand").size()).isEqualTo(5);
        assertThat(scenario.path("opponentHand").size()).isEqualTo(3);
        assertThat(scenario.path("attackPile").size()).isEqualTo(2);
        assertThat(scenario.path("blockPile").size()).isZero();
        assertThat(scenario.path("deckCount").asInt()).isEqualTo(12);
        assertThat(scenario.path("discardCount").asInt()).isEqualTo(3);
        long expectedId = 1000;
        for (String key : List.of("playerHand", "opponentHand", "attackPile", "blockPile", "deckTop")) {
            for (JsonNode entity : scenario.path(key)) {
                assertThat(entity.path("entityId").asLong()).isEqualTo(expectedId++);
            }
        }
        assertThat(result.events().size()).isEqualTo(1);
        assertThat(result.events().get(0).path("type").asString()).isEqualTo("debug_scenario_loaded");
    }

    @Test
    @DisplayName("★ 从开局一路打到分出胜负：三种难度各 20 局，她永远不会卡住")
    void fullGamesAlwaysFinish() {
        for (String difficulty : List.of("soldier", "wizard", "assassin")) {
            for (int gameIndex = 0; gameIndex < 20; gameIndex++) {
                long seed = 7000L + gameIndex;
                CakeduelEngine seeded = new CakeduelEngine(() -> seed);
                ObjectNode state = seeded.reduce(seeded.initialState(), "player", json("""
                        {"type":"startGame","mode":"normal","difficulty":"%s"}
                        """.formatted(difficulty))).state();
                Random rng = new Random(seed);
                boolean finished = false;
                for (int step = 0; step < 800; step++) {
                    JsonNode game = state.get("game");
                    if (game.get("gameEnded") != null && !game.get("gameEnded").isNull()) {
                        finished = true;
                        break;
                    }
                    int phasing = CakeduelRulesPhasing.acting(game);
                    if (phasing == 1) {
                        JsonNode command = seeded.agentCommand(state);
                        assertThat(command).as("game %s step %s: 她必须有动作", gameIndex, step).isNotNull();
                        state = seeded.reduce(state, "agent", command).state();
                    } else {
                        JsonNode command = randomHumanCommand(game, rng);
                        state = seeded.reduce(state, "player", command).state();
                    }
                }
                assertThat(finished).as("%s game %s 没打完", difficulty, gameIndex).isTrue();
            }
        }
    }

    // ── 夹具/局面构造 ────────────────────────────────────────

    private record Pending(String claim, List<String> played) {
    }

    private static ObjectNode withDifficulty(ObjectNode state, String difficulty) {
        ObjectNode copy = (ObjectNode) state.deepCopy();
        ((ObjectNode) copy.get("settings")).put("difficulty", difficulty);
        return copy;
    }

    /** 开一局后把局面摆到指定相位：Nori 手牌、攻击/格挡宣称都是给定的真牌。 */
    private static ObjectNode staged(CakeduelEngine engine, String phase, int attacker,
                                     List<String> noriHand, Pending attack, Pending block) {
        ObjectNode state = start(engine, "wizard");
        ObjectNode game = (ObjectNode) state.get("game");
        List<Long> used = new ArrayList<>();
        ((ObjectNode) game.get("players").get(0)).set("hand", MAPPER.createArrayNode());
        ((ObjectNode) game.get("players").get(1)).set("hand", numbers(deal(used, noriHand)));
        game.put("phase", phase);
        game.put("attackerIndex", attacker);
        game.set("attackingClaim", claim(used, attack));
        game.set("blockingClaim", claim(used, block));
        return state;
    }

    private static JsonNode claim(List<Long> used, Pending pending) {
        if (pending == null) {
            return MAPPER.nullNode();
        }
        ObjectNode claim = MAPPER.createObjectNode();
        claim.put("claim", pending.claim());
        claim.set("cardIds", numbers(deal(used, pending.played())));
        return claim;
    }

    private static List<Long> deal(List<Long> used, List<String> names) {
        List<Long> ids = new ArrayList<>();
        for (String name : names) {
            long id = -1;
            for (int i = 0; i < BASE_CARDS.size(); i++) {
                if (BASE_CARDS.get(i).equals(name) && !used.contains((long) i)) {
                    id = i;
                    break;
                }
            }
            assertThat(id).as("牌堆里已经没有 %s 了", name).isGreaterThanOrEqualTo(0);
            used.add(id);
            ids.add(id);
        }
        return ids;
    }

    private static ArrayNode numbers(List<Long> values) {
        ArrayNode array = MAPPER.createArrayNode();
        for (long value : values) {
            array.add(value);
        }
        return array;
    }

    /** 一个随机的玩家动作（不含 concede —— 用它结束游戏就测不出"打完整局"）。 */
    private static JsonNode randomHumanCommand(JsonNode game, Random rng) {
        List<JsonNode> actions = new ArrayList<>();
        for (JsonNode action : CakeduelEngine.legalActions(game)) {
            if (!"concede".equals(action.path("type").asString())) {
                actions.add(action);
            }
        }
        assertThat(actions).as("玩家必须有可行动作").isNotEmpty();
        JsonNode action = actions.get(rng.nextInt(actions.size()));
        ObjectNode command = MAPPER.createObjectNode();
        command.put("type", "play");
        ObjectNode body = command.putObject("action");
        String type = action.path("type").asString();
        body.put("type", type);
        if ("claim".equals(type)) {
            int hand = game.path("players").path(0).path("hand").size();
            JsonNode claimFrom = action.path("claimFrom");
            body.putArray("handIndices").add(rng.nextInt(hand));
            body.put("claim", claimFrom.get(rng.nextInt(claimFrom.size())).asString());
        }
        return command;
    }

    /** 只为了复用 {@code CakeduelRules.actingIndex} 的相位判定（引擎与 driver 共享）。 */
    private static final class CakeduelRulesPhasing {
        static int acting(JsonNode game) {
            return net.siniplise.noriosbackend.game.cakeduel.CakeduelRules.actingIndex(game);
        }
    }

    // ── golden 回放 ──────────────────────────────────────────

    @Test
    @DisplayName("★ golden 回放：固定 seed 下 startGame 的 patch 序列/事件与真帧一致（洗牌数组当通配）")
    void goldenStartGameReplay() throws Exception {
        Path golden = Path.of("golden/20261031-035029/ws.jsonl");
        Assumptions.assumeTrue(Files.exists(golden), "本机没有 golden 录制，跳过");
        long seed = 1793419161859L;
        JsonNode expected = null;
        for (String line : Files.readAllLines(golden)) {
            JsonNode frame = MAPPER.readTree(line);
            if (!"ws-msg".equals(frame.path("kind").asString()) || !frame.path("text").isTextual()) {
                continue;
            }
            JsonNode message = MAPPER.readTree(frame.path("text").asString());
            if ("runtime_transition".equals(message.path("type").asString())
                    && "cakeduel".equals(message.path("cartridgeId").asString())) {
                expected = message;
                break;
            }
        }
        assertThat(expected).as("golden 里应有 cakeduel 的 startGame transition").isNotNull();

        CartridgeRuntime runtime = CartridgeRuntime.of(new CakeduelEngine(() -> seed));
        CartridgeRuntime.Commit commit = runtime.dispatch("player", json("""
                {"type":"startGame","mode":"normal","difficulty":"wizard"}
                """));
        assertThat(commit.committed()).isTrue();
        assertThat(commit.version()).isEqualTo(expected.path("version").asLong());

        JsonNode actual = commit.transition();
        JsonNode expectedTransition = expected.path("transition");
        // 1) 顶层 patch 顺序与 golden 一致
        List<String> expectedPaths = new ArrayList<>();
        for (JsonNode patch : expectedTransition.path("patches")) {
            expectedPaths.add(patch.path("path").asString());
        }
        List<String> actualPaths = new ArrayList<>();
        for (JsonNode patch : actual.path("patches")) {
            actualPaths.add(patch.path("path").asString());
        }
        assertThat(actualPaths).containsExactlyElementsOf(expectedPaths);

        // 2) /config 与 /settings 不含随机值，必须逐字段一致（含 seed / gameId）
        assertJsonMatches(expectedTransition.path("patches").get(0).path("value"),
                actual.path("patches").get(0).path("value"), "/config");
        assertJsonMatches(expectedTransition.path("patches").get(2).path("value"),
                actual.path("patches").get(2).path("value"), "/settings");

        // 3) /game 里只有洗牌区是随机的：mask 掉 deck/discard/hand 后逐字段一致
        assertJsonMatchesMasked(expectedTransition.path("patches").get(1).path("value"),
                actual.path("patches").get(1).path("value"), "/game",
                List.of("/game/deck", "/game/discard",
                        "/game/players/0/hand", "/game/players/1/hand"));

        // 4) events：数量/类型/version/index 一致；每条的 cardIds 数组当通配
        JsonNode expectedEvents = expectedTransition.path("events");
        JsonNode actualEvents = actual.path("events");
        assertThat(actualEvents.size()).isEqualTo(expectedEvents.size());
        for (int i = 0; i < expectedEvents.size(); i++) {
            JsonNode expectedEvent = expectedEvents.get(i);
            JsonNode actualEvent = actualEvents.get(i);
            assertThat(actualEvent.path("type").asString()).isEqualTo(expectedEvent.path("type").asString());
            assertThat(actualEvent.path("version").asLong()).isEqualTo(expectedEvent.path("version").asLong());
            assertThat(actualEvent.path("index").asLong()).isEqualTo(expectedEvent.path("index").asLong());
            assertJsonMatchesMaskedEvent(expectedEvent.path("event"), actualEvent.path("event"));
        }
    }

    private static void assertJsonMatchesMaskedEvent(JsonNode expected, JsonNode actual) {
        assertJsonMatchesMasked(expected, actual, "event", List.of("event/cardIds"));
    }

    private static void assertJsonMatchesMasked(JsonNode expected, JsonNode actual, String path,
                                                List<String> maskedPaths) {
        if (maskedPaths.contains(path)) {
            assertThat(actual.isArray()).as("%s 应是数组（被 mask 的随机区）", path).isTrue();
            return;
        }
        if (expected == null || expected.isNull()) {
            assertThat(actual).as(path).isNotNull();
            assertThat(actual.isNull()).as(path).isTrue();
            return;
        }
        assertThat(actual).as(path).isNotNull();
        if (expected.isObject()) {
            assertThat(actual.isObject()).as(path).isTrue();
            assertThat(actual.size()).as("%s 字段数", path).isEqualTo(expected.size());
            for (String key : expected.propertyNames()) {
                assertJsonMatchesMasked(expected.get(key), actual.get(key), path + "/" + key, maskedPaths);
            }
        } else if (expected.isArray()) {
            assertThat(actual.isArray()).as(path).isTrue();
            assertThat(actual.size()).as(path + " 长度").isEqualTo(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertJsonMatchesMasked(expected.get(i), actual.get(i), path + "/" + i, maskedPaths);
            }
        } else if (expected.isNumber()) {
            assertThat(actual.isNumber()).as(path).isTrue();
            assertThat(actual.decimalValue()).as(path).isEqualByComparingTo(expected.decimalValue());
        } else if (expected.isBoolean()) {
            assertThat(actual.isBoolean()).as(path).isTrue();
            assertThat(actual.asBoolean()).as(path).isEqualTo(expected.asBoolean());
        } else if (expected.isTextual()) {
            assertThat(actual.isTextual()).as(path).isTrue();
            assertThat(actual.asString()).as(path).isEqualTo(expected.asString());
        }
    }

    private static void assertJsonMatches(JsonNode expected, JsonNode actual, String path) {
        assertJsonMatchesMasked(expected, actual, path, List.of());
    }
}
