package net.siniplise.noriosbackend.arcade.cartridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Consumer;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.ApplyResult;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.CommandRejected;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝状态机的行为测试。
 *
 * <p>覆盖的是<b>协议</b>：命令名、拒绝文案、事件名、状态位置（侧别在顶层）——
 * 这些一旦和上游歪了，前端点了没反应或整局卡住，所以逐条钉住。
 */
class CodenamesEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static CodenamesEngine engine() {
        return new CodenamesEngine(() -> 1000L);
    }

    // ── 挂载形状 ─────────────────────────────────────────────

    @Test
    void initialState_isIdleShape_frontendShowsStartScreen() {
        ObjectNode state = engine().initialState();

        assertTrue(state.has("gameState"));
        assertTrue(state.get("gameState").isNull(),
                "gameState 必须是 null，前端 StartScreen 靠它停在开始屏");
        ObjectNode settings = (ObjectNode) state.get("settings");
        assertEquals("zh-CN", settings.get("locale").asString());
        assertEquals(9, settings.get("tokens").asInt());
        assertEquals("A", state.get("counterpartSide").asString());
        assertEquals("B", state.get("agentSide").asString());
        assertTrue(state.get("tutorial").isNull());
    }

    @Test
    void idleState_rejectsGameCommandsWithGameNotStarted() {
        CodenamesEngine engine = engine();
        ObjectNode idle = engine.initialState();

        for (String type : List.of("submitClue", "submitGuess", "endTurn")) {
            CommandRejected error = assertThrows(CommandRejected.class,
                    () -> engine.reduce(idle, "player", cmd(type)));
            assertEquals("Game not started", error.getMessage());
        }
    }

    // ── 开局 ─────────────────────────────────────────────────

    @Test
    void startGame_deals25Cards_andNineTargetsEachSide() {
        CodenamesEngine engine = engine();
        ApplyResult result = engine.reduce(engine.initialState(), "player", cmd("startGame"));

        ObjectNode game = (ObjectNode) result.state().get("gameState");
        assertEquals(25, game.get("board").size());
        assertEquals(25, game.get("cells").size());
        assertEquals("NORMAL", game.get("phase").asString());
        assertEquals(9, game.get("tokensRemaining").asInt());
        assertEquals("A", game.get("whoseTurnToGive").asString());
        assertTrue(game.get("winner").isNull());
        assertEquals(0, game.get("history").size());

        // 两侧各 9 个目标、3 个刺客，其余旁观者；共用 3 目标 + 1 刺客
        ArrayNode keyA = (ArrayNode) game.get("key").get("A");
        ArrayNode keyB = (ArrayNode) game.get("key").get("B");
        assertEquals(9, count(keyA, "AGENT"));
        assertEquals(9, count(keyB, "AGENT"));
        assertEquals(3, count(keyA, "ASSASSIN"));
        assertEquals(3, count(keyB, "ASSASSIN"));
        assertEquals(25, keyA.size());
        assertEquals(25, keyB.size());

        assertEquals("game_start", result.events().get(0).get("type").asString());
        assertEquals("A", result.events().get(0).get("counterpartSide").asString());
    }

    @Test
    void startGame_isRejectedForAgentWhileGameIsLive() {
        CodenamesEngine engine = engine();
        ObjectNode state = engine.reduce(engine.initialState(), "player", cmd("startGame")).state();

        CommandRejected error = assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "agent", cmd("startGame")));
        assertTrue(error.getMessage().startsWith("A game is already in progress"));
    }

    @Test
    void startGame_mergesCommandSettings() {
        CodenamesEngine engine = engine();
        ObjectNode state = engine.reduce(engine.initialState(), "player",
                cmd("startGame", c -> c.putObject("settings").put("tokens", 3))).state();

        assertEquals(3, state.get("settings").get("tokens").asInt());
        assertEquals(3, state.get("gameState").get("tokensRemaining").asInt());
    }

    @Test
    void patch_isSingleTopLevelGameStateReplace() {
        CodenamesEngine engine = engine();
        ObjectNode idle = engine.initialState();
        ApplyResult result = engine.reduce(idle, "player", cmd("startGame"));

        ArrayNode patch = JsonDiffs.topLevelPatch(idle, result.state());
        assertEquals(1, patch.size(), "只应该动 gameState 一个顶层键");
        assertEquals("replace", patch.get(0).get("op").asString());
        assertEquals("/gameState", patch.get(0).get("path").asString());
    }

    // ── 给词 ─────────────────────────────────────────────────

    @Test
    void submitClue_byPlayer_startsTurn() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);

        ApplyResult result = engine.reduce(state, "player", clue("颜色", 3));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        ObjectNode turn = (ObjectNode) game.get("history").get(0);
        assertEquals("A", turn.get("clueGiver").asString());
        assertEquals("颜色", turn.get("clue").get("word").asString());
        assertEquals(3, turn.get("clue").get("count").asInt());
        assertTrue(turn.get("endedBy").isNull());
        assertEquals(0, turn.get("guesses").size());
        assertEquals("clue", result.events().get(0).get("type").asString());
        assertEquals("counterpart", result.events().get(0).get("by").asString());
    }

    @Test
    void submitClue_rejectsWrongPhaseWrongTurnAndBadClues() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);

        // 不是她的轮次
        assertEquals("Not your turn", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "agent", clue("颜色", 3))).getMessage());
        // 含数字
        assertEquals("Clue rejected: CONTAINS_NUMBERS", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", clue("颜色3", 3))).getMessage());
        // 短语（含空白）
        assertEquals("Clue rejected: PHRASE_NOT_ALLOWED", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", clue("颜 色", 3))).getMessage());
        // 棋盘上的词
        assertEquals("Clue rejected: WORD_ON_BOARD", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", clue("月亮", 3))).getMessage());
        // 子串命中棋盘词
        assertEquals("Clue rejected: SUBSTRING", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", clue("月亮光", 3))).getMessage());
    }

    // ── 猜牌 ─────────────────────────────────────────────────

    @Test
    void guess_hitAgent_marksSolvedByGuesser_andCanContinue() {
        CodenamesEngine engine = engine();
        // key: 0=AGENT 1=ASSASSIN 2=BYSTANDER
        ObjectNode state = presetGame(engine, 9);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        ApplyResult result = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 0)));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals("B", game.get("cells").get(0).get("solvedBy").asString());
        assertEquals("NORMAL", game.get("phase").asString());
        assertTrue(game.get("history").get(0).get("endedBy").isNull(),
                "猜中不结束回合，还能继续猜");
        assertEventSequence(result, "card_reveal", "guess");
        assertEquals("agent", result.events().get(1).get("result").asString());
        assertEquals("agent", result.result().get("result").asString());
        assertFalse(result.result().get("word").asString().isEmpty(), "result 要带被猜的词");
        assertTrue(game.get("board").toString().contains(result.result().get("word").asString()));
        assertFalse(result.result().get("turnEnded").asBoolean());
    }

    @Test
    void guess_hitBystander_endsTurn_andBurnsToken() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        ApplyResult result = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 10)));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals("BYSTANDER", game.get("history").get(0).get("endedBy").asString());
        assertEquals(8, game.get("tokensRemaining").asInt());
        assertEquals(List.of("B"), marksOf(game, 10), "旁观标记只记猜的人，两个槽是给两侧各一次");
        assertEquals("B", game.get("whoseTurnToGive").asString(), "旁观者后换给词方——她的侧接着给词（上游 qE）");
        assertEventSequence(result, "card_reveal", "guess", "turn_end");
        assertTrue(result.result().get("turnEnded").asBoolean());
    }

    @Test
    void guess_assassin_endsGameWithoutWinner() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        ApplyResult result = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 3)));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals("GAME_OVER", game.get("phase").asString());
        assertTrue(game.get("winner").isNull());
        assertEquals("B", game.get("cells").get(3).get("assassinatedBy").asString());
        assertEventSequence(result, "card_reveal", "guess", "game_over", "turn_end");
        assertEquals("assassin", result.events().get(2).get("winner").asString());
    }

    @Test
    void guess_rejectsClueGiverSolvedCellAndOutOfRange() {
        CodenamesEngine engine = engine();
        ObjectNode dealing = presetGame(engine, 9);
        final ObjectNode state = engine.reduce(dealing, "player", clue("颜色", 3)).state();

        assertEquals("Clue giver cannot make guesses", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", cmd("submitGuess", c -> c.put("cell", 0))))
                .getMessage());
        assertEquals("Cell index must be between 0 and 24", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "agent", cmd("submitGuess", c -> c.put("cell", 25))))
                .getMessage());
        assertEquals("Cell index must be between 0 and 24", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "agent", cmd("submitGuess"))).getMessage());

        ObjectNode solved = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 0))).state();
        assertEquals("Cannot guess an already solved agent", assertThrows(CommandRejected.class,
                () -> engine.reduce(solved, "agent", cmd("submitGuess", c -> c.put("cell", 0))))
                .getMessage());
    }

    @Test
    void guess_withoutClue_isRejectedByRuleLayer() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);

        assertEquals("No clue has been given yet", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "agent", cmd("submitGuess", c -> c.put("cell", 0))))
                .getMessage());
    }

    // ── 收手 ─────────────────────────────────────────────────

    @Test
    void endTurn_afterAGuess_closesTurnAndPassesClueDuty() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();
        state = engine.reduce(state, "agent", cmd("submitGuess", c -> c.put("cell", 0))).state();

        ApplyResult result = engine.reduce(state, "agent", cmd("endTurn"));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals("VOLUNTARY_END", game.get("history").get(0).get("endedBy").asString());
        assertEquals(8, game.get("tokensRemaining").asInt());
        assertEquals("B", game.get("whoseTurnToGive").asString(), "收手后换给词方——她的侧给新词（上游 qE）");
        // clue.count=3 但只猜中 1 个就收手 ⇒ 先报 agent_turn（给词权换到她，上游 endTurn 分支），
        // 再报"提前收手"，最后 turn_end（上游 lr 的顺序）
        assertEventSequence(result, "agent_turn", "turn_passed_prematurely", "turn_end");
        assertEquals("clue", result.events().get(0).get("action").asString());
        assertEquals("voluntary", result.events().get(2).get("reason").asString());
    }

    @Test
    void endTurn_rejectsBeforeAnyGuess_andFromClueGiver() {
        CodenamesEngine engine = engine();
        ObjectNode dealing = presetGame(engine, 9);
        final ObjectNode state = engine.reduce(dealing, "player", clue("颜色", 3)).state();

        assertEquals("Must make at least one guess before ending turn",
                assertThrows(CommandRejected.class,
                        () -> engine.reduce(state, "agent", cmd("endTurn"))).getMessage());
        assertEquals("Not your turn", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", cmd("endTurn"))).getMessage());
        assertEquals("No turn to end", assertThrows(CommandRejected.class,
                () -> engine.reduce(presetGame(engine, 9), "agent", cmd("endTurn"))).getMessage());
    }

    // ── 机会用尽 → 突然死亡 ─────────────────────────────────

    @Test
    void lastTokenBystander_dropsIntoSuddenDeath() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 1);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        ApplyResult result = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 10)));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals(0, game.get("tokensRemaining").asInt());
        assertEquals("SUDDEN_DEATH", game.get("phase").asString());
        assertEventSequence(result, "card_reveal", "guess", "sudden_death", "turn_end");
    }

    @Test
    void suddenDeath_bystanderEndsTheWholeGame() {
        CodenamesEngine engine = engine();
        ObjectNode state = suddenDeathGame(engine);

        ApplyResult result = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 10)));
        ObjectNode game = (ObjectNode) result.state().get("gameState");

        assertEquals("GAME_OVER", game.get("phase").asString(), game.toString());
        assertTrue(game.get("winner").isNull(), "突然死亡踩旁观者=整局结束，没有赢家");
        assertEquals("bystander", result.events().get(2).get("winner").asString());
    }

    @Test
    void submitClueAndEndTurn_areRejectedInSuddenDeath() {
        CodenamesEngine engine = engine();
        ObjectNode state = suddenDeathGame(engine);

        assertEquals("Cannot submit clue in sudden death", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", clue("颜色", 3))).getMessage());
        assertEquals("Cannot end turn in sudden death", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", cmd("endTurn"))).getMessage());
    }

    // ── 重置 / 非法指令 ─────────────────────────────────────

    @Test
    void reset_rejectsLiveGame_allowsIdle() {
        CodenamesEngine engine = engine();
        ObjectNode live = presetGame(engine, 9);

        assertEquals("Cannot reset a live game", assertThrows(CommandRejected.class,
                () -> engine.reduce(live, "player", cmd("reset"))).getMessage());

        ObjectNode idle = engine.reduce(engine.initialState(), "player", cmd("reset")).state();
        assertTrue(idle.get("gameState").isNull());
    }

    @Test
    void unknownAndTutorialCommands_areRejectedExplicitly() {
        CodenamesEngine engine = engine();
        ObjectNode idle = engine.initialState();

        assertEquals("Unknown codenames command: newGame", assertThrows(CommandRejected.class,
                () -> engine.reduce(idle, "player", cmd("newGame"))).getMessage());
        assertEquals("Game not started", assertThrows(CommandRejected.class,
                () -> engine.reduce(idle, "player", cmd("tutorialLoadStage"))).getMessage());
        assertEquals("Unknown actor: spectator", assertThrows(CommandRejected.class,
                () -> engine.reduce(idle, "spectator", cmd("reset"))).getMessage());

        // 教程开局现在是活的：mode=tutorial 成功且从第一步起步（细节见 CodenamesEngineTutorialTest）。
        ObjectNode tutorial = engine.reduce(idle, "player",
                cmd("startGame", c -> c.put("mode", "tutorial"))).state();
        assertEquals("nori_opening_clue", tutorial.get("tutorial").get("step").asString());
    }

    // ── 本地驱动 ─────────────────────────────────────────────

    @Test
    void agentCommand_givesClueOnHerTurn_usingOffBoardFallbackWord() {
        CodenamesEngine engine = engine();
        // 手工摆成"轮到她给词"：history 为空 + whoseTurnToGive=B。
        // 真实的交接路径由 actingIndex/settle 测试覆盖，这里只钉"她给词时发什么"。
        ObjectNode state = presetGame(engine, 9);
        ObjectNode herTurn = state.deepCopy();
        ObjectNode game = (ObjectNode) herTurn.get("gameState");
        game.put("whoseTurnToGive", "B");

        JsonNode command = engine.agentCommand(herTurn);
        assertNotNull(command);
        assertEquals("submitClue", command.get("type").asString());
        String word = command.get("clue").get("word").asString();
        assertTrue(CodenamesEngine.FALLBACK_CLUES.contains(word), "兜底词必须是通用词，不能是「诺莉」");
        assertNull(CodenamesEngine.validateClue(word, game), "兜底词本身必须是合法线索");
        assertTrue(command.get("clue").get("count").asInt() >= 1);
    }

    @Test
    void repairClueCommand_replacesOnlyIllegalClues() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        ObjectNode herTurn = state.deepCopy();
        ObjectNode game = (ObjectNode) herTurn.get("gameState");
        game.put("whoseTurnToGive", "B");

        // 棋盘词（月亮在盘上）→ 换成合法的通用兜底词，count 收成 1
        JsonNode fixed = engine.repairClueCommand(herTurn, clue("月亮", 3));
        assertNotNull(fixed, "非法线索必须被替换");
        assertEquals("submitClue", fixed.get("type").asString());
        String word = fixed.get("clue").get("word").asString();
        assertTrue(CodenamesEngine.FALLBACK_CLUES.contains(word), "替换后必须是通用兜底词");
        assertEquals(1, fixed.get("clue").get("count").asInt());
        assertNull(CodenamesEngine.validateClue(word, game), "兜底词本身必须合法");

        // 合法线索原样放过
        assertNull(engine.repairClueCommand(herTurn, clue("颜色", 2)));
        // 不是 submitClue 的命令不碰
        assertNull(engine.repairClueCommand(herTurn, cmd("endTurn", c -> {})));
    }

    @Test
    void agentCommand_guessesSolvedCellsOnly_once_neverReadsKey() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        // 夹具默认第 24 格是 BYSTANDER；把它改成目标，保证这次猜中、回合不结束，
        // 才能验证"下一次挑到的还是未解格、且不重复"。
        ObjectNode preset = (ObjectNode) state.get("gameState").get("key");
        for (String side : new String[]{"A", "B"}) {
            var row = (tools.jackson.databind.node.ArrayNode) preset.get(side);
            row.set(24, row.get(0)); // 0 号格就是 AGENT
        }
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        JsonNode first = engine.agentCommand(state);
        assertEquals("submitGuess", first.get("type").asString());
        int cell = first.get("cell").asInt();
        assertTrue(cell >= 0 && cell < 25);

        ObjectNode afterOne = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", cell))).state();
        JsonNode second = engine.agentCommand(afterOne);
        if (second != null) {
            assertEquals("submitGuess", second.get("type").asString());
            assertTrue(second.get("cell").asInt() != cell,
                    "不能重复挑同一格——被拒会让 runAgentTurns 卡住");
        }
    }

    @Test
    void recoveryCommand_prefersGuessingThenEndingTurn() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();

        JsonNode guess = engine.recoveryCommand(state);
        assertEquals("submitGuess", guess.get("type").asString());

        ObjectNode afterGuess = engine.reduce(state, "agent",
                cmd("submitGuess", c -> c.put("cell", 0))).state();
        JsonNode endTurn = engine.recoveryCommand(afterGuess);
        assertEquals("endTurn", endTurn.get("type").asString());
    }

    @Test
    void actingIndex_pointsAtWhoeverMustMove() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);

        assertEquals(0, engine.actingIndex(state), "开局该玩家给词");
        state = engine.reduce(state, "player", clue("颜色", 3)).state();
        assertEquals(1, engine.actingIndex(state), "给词后该她猜");
        state = engine.reduce(state, "agent", cmd("submitGuess", c -> c.put("cell", 10))).state();
        assertEquals(1, engine.actingIndex(state), "旁观者后换给词方——她的侧；上游 qE");
    }

    @Test
    void reduce_isPure_forTheGivenState() {
        CodenamesEngine engine = engine();
        ObjectNode state = presetGame(engine, 9);
        String before = state.toString();

        engine.reduce(state, "player", clue("颜色", 3));

        assertEquals(before, state.toString(), "reduce 入参必须原样不动");
    }

    // ── 夹具 ─────────────────────────────────────────────────

    /** settings.tokens + 预设 key：0/1/2=AGENT、3=ASSASSIN、10=BYSTANDER，其余 BYSTANDER。 */
    private static ObjectNode presetGame(CodenamesEngine engine, int tokens) {
        ObjectNode start = cmd("startGame");
        start.putObject("settings").put("tokens", tokens);
        ObjectNode key = start.putObject("key");
        key.set("A", keyRow(0));
        key.set("B", keyRow(0));
        return engine.reduce(engine.initialState(), "player", start).state();
    }

    /** 已经进 SUDDEN_DEATH 的局面：token 用尽 + 敌方还有目标。 */
    private static ObjectNode suddenDeathGame(CodenamesEngine engine) {
        ObjectNode state = presetGame(engine, 1);
        state = engine.reduce(state, "player", clue("颜色", 3)).state();
        return engine.reduce(state, "agent", cmd("submitGuess", c -> c.put("cell", 10))).state();
    }

    private static ArrayNode keyRow(int ignored) {
        ArrayNode row = MAPPER.createArrayNode();
        for (int i = 0; i < 25; i++) {
            row.add(i <= 2 ? "AGENT" : i == 3 ? "ASSASSIN" : "BYSTANDER");
        }
        return row;
    }

    private static ObjectNode cmd(String type) {
        return cmd(type, c -> {
        });
    }

    private static ObjectNode cmd(String type, Consumer<ObjectNode> mutator) {
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", type);
        mutator.accept(cmd);
        return cmd;
    }

    private static ObjectNode clue(String word, int count) {
        return cmd("submitClue", c -> {
            ObjectNode clue = c.putObject("clue");
            clue.put("word", word);
            clue.put("count", count);
        });
    }

    private static int count(ArrayNode owners, String owner) {
        int n = 0;
        for (JsonNode node : owners) {
            if (owner.equals(node.asString())) {
                n++;
            }
        }
        return n;
    }

    private static List<String> marksOf(ObjectNode game, int cell) {
        JsonNode marks = game.get("cells").get(cell).get("bystanderMarks");
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode mark : marks) {
            if (mark != null && !mark.isNull()) {
                out.add(mark.asString());
            }
        }
        return out;
    }

    private static void assertEventSequence(ApplyResult result, String... expected) {
        ArrayNode events = result.events();
        assertEquals(expected.length, events.size(),
                "事件条数不符：" + events.toString());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], events.get(i).get("type").asString(),
                    "第 " + i + " 个事件类型不符：" + events.toString());
        }
    }
}
