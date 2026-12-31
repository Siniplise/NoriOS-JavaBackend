package net.siniplise.noriosbackend.arcade.cartridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.Consumer;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.ApplyResult;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.CommandRejected;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝「让 Nori 教你玩」教程脚本的测试。
 *
 * <p>对照上游 NormalApp 的 startGame(tutorial) / tutorialLoadStage / Kw 门 / fv·WAe 推进：
 * 开局形状、换阶段、玩家门文案，以及 13 步从头走到 {@code free_play}。
 */
class CodenamesEngineTutorialTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static CodenamesEngine engine() {
        return new CodenamesEngine(() -> 1000L);
    }

    private static ObjectNode tutorialState(CodenamesEngine engine, Consumer<ObjectNode> settings) {
        ObjectNode start = cmd("startGame", c -> c.put("mode", "tutorial"));
        if (settings != null) {
            ObjectNode node = start.putObject("settings");
            settings.accept(node);
        }
        return engine.reduce(engine.initialState(), "player", start).state();
    }

    private static ObjectNode tutorialState(CodenamesEngine engine) {
        return tutorialState(engine, null);
    }

    private static String stepOf(ObjectNode state) {
        return state.get("tutorial").get("step").asString();
    }

    private static ArrayNode keyOf(ObjectNode state, String side) {
        return (ArrayNode) state.get("gameState").get("key").get(side);
    }

    // ── 开局 ─────────────────────────────────────────────────

    @Test
    void startGame_tutorial_startsFromFirstStep_withFixedBoardAndKey() {
        CodenamesEngine engine = engine();
        ApplyResult result = engine.reduce(engine.initialState(), "player",
                cmd("startGame", c -> c.put("mode", "tutorial")));
        ObjectNode state = result.state();

        assertEquals("nori_opening_clue", stepOf(state), "教程从第一步 nori_opening_clue 起步");
        ObjectNode settings = (ObjectNode) state.get("settings");
        assertEquals(9, settings.get("tokens").asInt());
        assertFalse(settings.has("locale"), "教程 settings 只留 tokens/wordLocale，不合并旧 settings");
        assertFalse(settings.has("seed"), "教程 settings 不合并旧 seed");
        assertEquals("A", state.get("counterpartSide").asString());
        assertEquals("B", state.get("agentSide").asString());

        ObjectNode game = (ObjectNode) state.get("gameState");
        assertEquals("NORMAL", game.get("phase").asString());
        assertEquals("B", game.get("whoseTurnToGive").asString(), "教程她的侧（B）先给词");
        assertEquals(9, game.get("tokensRemaining").asInt());
        assertEquals(25, game.get("board").size());
        assertEquals("MOON", game.get("board").get(0).get("text").asString(),
                "不传 wordLocale 时教程用英文词表");
        assertEquals("SHELL", game.get("board").get(24).get("text").asString());

        // 固定牌局 OAe：A 侧 0..24 / B 侧 0..24
        ArrayNode keyA = keyOf(state, "A");
        ArrayNode keyB = keyOf(state, "B");
        assertEquals("BYSTANDER", keyA.get(0).asString());
        assertEquals("ASSASSIN", keyA.get(3).asString());
        assertEquals("AGENT", keyA.get(4).asString());
        assertEquals("AGENT", keyB.get(0).asString(), "night1 在 B 侧是目标——玩家首猜必中");
        assertEquals("AGENT", keyB.get(10).asString(), "night2 在 B 侧是目标——玩家次猜必中");
        assertEquals("BYSTANDER", keyB.get(17).asString(), "berry 是旁观者——讲教训用的");
        assertEquals("ASSASSIN", keyB.get(23).asString(), "monster 是刺客");
        assertEquals("AGENT", keyB.get(12).asString(), "finale 两侧都是目标");
        assertEquals("AGENT", keyA.get(12).asString());

        assertEquals(1, result.events().size());
        assertEquals("game_start", result.events().get(0).get("type").asString());
        assertEquals("A", result.events().get(0).get("counterpartSide").asString());
        assertTrue(result.result().get("success").asBoolean());
        assertFalse(result.result().has("starter"), "教程开局 result 只有 success");
    }

    @Test
    void startGame_tutorial_usesWordLocaleBoardAndClues() {
        CodenamesEngine engine = engine();
        ObjectNode zh = tutorialState(engine, s -> s.put("wordLocale", "zh-CN"));
        assertEquals("月亮", zh.get("gameState").get("board").get(0).get("text").asString());
        assertEquals("贝壳", zh.get("gameState").get("board").get(24).get("text").asString());
        assertEquals("zh-CN", zh.get("settings").get("wordLocale").asString());

        JsonNode firstClue = engine.agentCommand(zh);
        assertEquals("submitClue", firstClue.get("type").asString());
        assertEquals("黑夜", firstClue.get("clue").get("word").asString());
        assertEquals(2, firstClue.get("clue").get("count").asInt());

        ObjectNode ja = tutorialState(engine, s -> s.put("wordLocale", "ja-JP"));
        assertEquals("満月", ja.get("gameState").get("board").get(0).get("text").asString());
        assertEquals("真夜中", engine.agentCommand(ja).get("clue").get("word").asString());

        ObjectNode en = tutorialState(engine);
        assertEquals("NIGHT", engine.agentCommand(en).get("clue").get("word").asString());
    }

    // ── 玩家门（Kw / jAe） ───────────────────────────────────

    @Test
    void playerCommands_beforeTheirStep_areRejectedWithUpstreamCopy() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);

        // 第一步是她的固定线索：玩家不管发什么都得等
        for (String type : new String[]{"submitClue", "submitGuess", "endTurn"}) {
            CommandRejected error = assertThrows(CommandRejected.class,
                    () -> engine.reduce(state, "player", cmd(type)));
            assertEquals("Tutorial: wait — it is not your move yet.", error.getMessage());
        }
        // 她的命令不受门限制：第一步 agent 能正常给词
        assertNotNull(engine.agentCommand(state));
    }

    @Test
    void playerGuessStep_onlyAcceptsTheHighlightedCard() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        assertEquals("player_first_treasure", stepOf(state));
        final ObjectNode at = state;

        CommandRejected wrongKind = assertThrows(CommandRejected.class,
                () -> engine.reduce(at, "player", clue("颜色", 2)));
        assertEquals("Tutorial: this step asks you to guess a card.", wrongKind.getMessage());

        CommandRejected wrongCell = assertThrows(CommandRejected.class,
                () -> engine.reduce(at, "player", guess(5)));
        assertEquals("Tutorial: this step asks you to guess the highlighted card.",
                wrongCell.getMessage());

        CommandRejected wrongTurn = assertThrows(CommandRejected.class,
                () -> engine.reduce(at, "player", cmd("endTurn")));
        assertEquals("Tutorial: this step asks you to guess a card.", wrongTurn.getMessage());

        // 指的那张才放行
        ObjectNode after = engine.reduce(state, "player", guess(0)).state();
        assertEquals("player_second_treasure", stepOf(after));
    }

    @Test
    void freeClueStep_requiresAClueOfYourOwn() {
        CodenamesEngine engine = engine();
        ObjectNode state = walkToStep5(engine);

        CommandRejected error = assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", guess(4)));
        assertEquals("Tutorial: this step asks you to give a clue of your own.", error.getMessage());
    }

    @Test
    void freeGuessingStep_acceptsGuessOrEndTurn() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "player", guess(0)).state();
        state = engine.reduce(state, "player", guess(10)).state();
        state = engine.reduce(state, "player", guess(17)).state();
        state = engine.reduce(state, "player", clue("颜色", 2)).state();
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        assertEquals("player_free_guessing", stepOf(state));
        final ObjectNode at = state;

        CommandRejected error = assertThrows(CommandRejected.class,
                () -> engine.reduce(at, "player", clue("颜色", 2)));
        assertEquals("Tutorial: this step asks you to guess (or end your turn).",
                error.getMessage());

        // 猜中一张但回合没完（B 侧还有 6 张目标）→ 步不动
        ObjectNode afterHit = engine.reduce(state, "player", guess(7)).state();
        assertEquals("player_free_guessing", stepOf(afterHit), "freeGuessing 只在回合结束时推进");

        // 收手算推进（上游 WAe：turnEnded 才算）
        ObjectNode afterEndTurn = engine.reduce(afterHit, "player", cmd("endTurn")).state();
        assertEquals("load_monster_lesson", stepOf(afterEndTurn));
    }

    // ── 换阶段（tutorialLoadStage） ──────────────────────────

    @Test
    void tutorialLoadStage_rejectsWrongStageAndWrongStep() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);

        assertEquals("Tutorial: not at the \"monster\" stage boundary",
                assertThrows(CommandRejected.class,
                        () -> engine.reduce(state, "agent",
                                cmd("tutorialLoadStage", c -> c.put("stage", "monster"))))
                        .getMessage(),
                "第一步不是换阶段的步");

        ObjectNode stage9 = walkToStep9(engine);
        assertEquals("load_monster_lesson", stepOf(stage9));
        assertEquals("Tutorial: not at the \"sudden_death\" stage boundary",
                assertThrows(CommandRejected.class,
                        () -> engine.reduce(stage9, "agent",
                                cmd("tutorialLoadStage", c -> c.put("stage", "sudden_death"))))
                        .getMessage());

        ObjectNode idle = engine.initialState();
        assertEquals("Game not started", assertThrows(CommandRejected.class,
                () -> engine.reduce(idle, "agent",
                        cmd("tutorialLoadStage", c -> c.put("stage", "monster")))).getMessage());

        ObjectNode noTutorial = engine.reduce(engine.initialState(), "player", cmd("startGame")).state();
        assertEquals("No tutorial running", assertThrows(CommandRejected.class,
                () -> engine.reduce(noTutorial, "agent",
                        cmd("tutorialLoadStage", c -> c.put("stage", "monster")))).getMessage());
    }

    @Test
    void loadMonsterStage_resetsFinaleCard_andHandsClueDutyToHer() {
        CodenamesEngine engine = engine();
        ObjectNode state = walkToStep9(engine);
        ObjectNode game = (ObjectNode) state.get("gameState");
        int tokensBefore = game.get("tokensRemaining").asInt();

        // 先把第 12 格（finale）和第 23 格（刺客）弄脏，验证换阶段会清
        ((ObjectNode) game.get("cells").get(12)).put("solvedBy", "A");
        ((ObjectNode) game.get("cells").get(23)).put("assassinatedBy", "A");

        ApplyResult result = engine.reduce(state, "agent",
                cmd("tutorialLoadStage", c -> c.put("stage", "monster")));
        ObjectNode after = (ObjectNode) result.state().get("gameState");

        assertEquals("NORMAL", after.get("phase").asString());
        assertTrue(after.get("winner").isNull());
        assertEquals("B", after.get("whoseTurnToGive").asString(), "换阶段后该她给词");
        assertTrue(after.get("cells").get(12).get("solvedBy").isNull(), "finale 格整格重置");
        assertTrue(after.get("cells").get(23).get("assassinatedBy").isNull(), "刺客印记清掉");
        assertEquals(tokensBefore, after.get("tokensRemaining").asInt(), "换阶段不扣机会");
        assertEquals("nori_chime_clue", stepOf(result.state()));
        assertEquals(1, result.events().size(), "monster 阶段不追加 sudden_death 事件");
        assertEquals("tutorial_step", result.events().get(0).get("type").asString());
        assertEquals("load_monster_lesson", result.events().get(0).get("step").asString());
    }

    @Test
    void loadSuddenDeathStage_backfillsSolved_andEmitsSuddenDeathEvent() {
        CodenamesEngine engine = engine();
        ObjectNode state = walkToStep12(engine);
        ObjectNode before = (ObjectNode) state.get("gameState");
        assertEquals("GAME_OVER", before.get("phase").asString());

        ApplyResult result = engine.reduce(state, "agent",
                cmd("tutorialLoadStage", c -> c.put("stage", "sudden_death")));
        ObjectNode after = (ObjectNode) result.state().get("gameState");

        assertEquals("SUDDEN_DEATH", after.get("phase").asString());
        assertTrue(after.get("winner").isNull());
        assertEquals(0, after.get("tokensRemaining").asInt());
        assertTrue(after.get("cells").get(12).get("solvedBy").isNull(), "finale 格留给玩家收尾");
        assertTrue(after.get("cells").get(23).get("assassinatedBy").isNull(), "刺客印记清掉");
        assertEquals("B", after.get("cells").get(4).get("solvedBy").asString(),
                "A 侧目标没解过就补成 key 里是 AGENT 的那一侧（B）");
        assertEquals("player_finale_guess", stepOf(result.state()));
        assertEquals(2, result.events().size());
        assertEquals("tutorial_step", result.events().get(0).get("type").asString());
        assertEquals("load_sudden_death", result.events().get(0).get("step").asString());
        assertEquals("sudden_death", result.events().get(1).get("type").asString());
    }

    // ── 一路走完 ─────────────────────────────────────────────

    @Test
    void tutorial_runsAll13StepsToFreePlay_withAgentCommands() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine, s -> s.put("wordLocale", "zh-CN"));
        StringBuilder trail = new StringBuilder();

        // 1 她的开场线索
        JsonNode cmd1 = engine.agentCommand(state);
        assertEquals("submitClue", cmd1.get("type").asString());
        assertEquals("黑夜", cmd1.get("clue").get("word").asString());
        ApplyResult first = engine.reduce(state, "agent", cmd1);
        state = first.state();
        assertEquals("clue", first.events().get(0).get("type").asString());
        assertEquals("tutorial_step", first.events().get(1).get("type").asString());
        assertEquals("nori_opening_clue", first.events().get(1).get("step").asString());
        trail.append("nori_opening_clue,");
        assertEquals("player_first_treasure", stepOf(state));

        // 2/3 玩家猜 night1（0）、night2（10）——B 侧都是目标
        state = apply(engine, state, "player", guess(0), trail);
        assertEquals("player_second_treasure", stepOf(state));
        state = apply(engine, state, "player", guess(10), trail);
        assertEquals("player_berry_lesson", stepOf(state));

        // 4 玩家踩 berry（17，旁观者）→ 收回合，轮到 A 给词
        state = apply(engine, state, "player", guess(17), trail);
        assertEquals("player_real_clue", stepOf(state));
        assertEquals("A", state.get("gameState").get("whoseTurnToGive").asString(),
                "踩旁观者后换给词方——她的侧 B 的对方 A 给新词，教程才接得上");

        // 5 玩家给一条自己的线索
        state = apply(engine, state, "player", clue("颜色", 2), trail);
        assertEquals("nori_real_guessing", stepOf(state));

        // 6 她自己猜：踩旁观者结束回合，教程才往下走
        JsonNode cmd6 = engine.agentCommand(state);
        assertEquals("submitGuess", cmd6.get("type").asString());
        state = apply(engine, state, "agent", cmd6, trail);
        assertEquals("nori_canine_clue", stepOf(state));

        // 7 她的第二条线索
        JsonNode cmd7 = engine.agentCommand(state);
        assertEquals("submitClue", cmd7.get("type").asString());
        assertEquals("犬类", cmd7.get("clue").get("word").asString());
        assertEquals(2, cmd7.get("clue").get("count").asInt());
        state = apply(engine, state, "agent", cmd7, trail);
        assertEquals("player_free_guessing", stepOf(state));

        // 8 玩家自由猜：踩一格旁观者结束回合
        state = apply(engine, state, "player", guess(1), trail);
        assertEquals("load_monster_lesson", stepOf(state));

        // 9 她换怪物阶段
        JsonNode cmd9 = engine.agentCommand(state);
        assertEquals("tutorialLoadStage", cmd9.get("type").asString());
        assertEquals("monster", cmd9.get("stage").asString());
        state = apply(engine, state, "agent", cmd9, trail);
        assertEquals("nori_chime_clue", stepOf(state));

        // 10 她的钟声线索
        JsonNode cmd10 = engine.agentCommand(state);
        assertEquals("submitClue", cmd10.get("type").asString());
        assertEquals("钟声", cmd10.get("clue").get("word").asString());
        assertEquals(1, cmd10.get("clue").get("count").asInt());
        state = apply(engine, state, "agent", cmd10, trail);
        assertEquals("player_monster_touch", stepOf(state));

        // 11 玩家碰怪物（23，刺客）→ 棋局 GAME_OVER，教程直接跳到换阶段
        state = apply(engine, state, "player", guess(23), trail);
        assertEquals("load_sudden_death", stepOf(state));
        assertEquals("GAME_OVER", state.get("gameState").get("phase").asString());

        // 12 她切突然死亡阶段
        JsonNode cmd12 = engine.agentCommand(state);
        assertEquals("tutorialLoadStage", cmd12.get("type").asString());
        assertEquals("sudden_death", cmd12.get("stage").asString());
        state = apply(engine, state, "agent", cmd12, trail);
        assertEquals("player_finale_guess", stepOf(state));

        // 13 玩家收尾猜 finale（12）
        state = apply(engine, state, "player", guess(12), trail);

        ObjectNode game = (ObjectNode) state.get("gameState");
        assertEquals("free_play", stepOf(state), "末步之后进 free_play");
        assertEquals("GAME_OVER", game.get("phase").asString());
        assertEquals("TEAM", game.get("winner").asString(), "finale 收掉最后一个目标，队伍获胜");
        assertEquals(
                "nori_opening_clue,player_first_treasure,player_second_treasure,player_berry_lesson,"
                        + "player_real_clue,nori_real_guessing,nori_canine_clue,player_free_guessing,"
                        + "load_monster_lesson,nori_chime_clue,player_monster_touch,load_sudden_death,"
                        + "player_finale_guess,",
                trail.toString(),
                "每一步都该留下一条 tutorial_step");
        assertNull(CodenamesEngine.tutorialGateProblem(stepOf(state), "submitClue", -1),
                "free_play 之后不再设门");
        assertNull(engine.agentCommand(state), "free_play 之后她不抢自动驾驶");

        // 教程局走完（GAME_OVER）后允许 reset，含 tutorial
        ObjectNode cleared = engine.reduce(state, "player", cmd("reset")).state();
        assertTrue(cleared.get("gameState").isNull());
        assertTrue(cleared.get("tutorial").isNull());
    }

    @Test
    void agentCommand_isNullOnPlayerSteps_andOnFreePlay() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);
        assertEquals("nori_opening_clue", stepOf(state));

        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        assertEquals("player_first_treasure", stepOf(state));
        assertNull(engine.agentCommand(state), "玩家步上她不该抢跑");

        state = engine.reduce(state, "player", guess(0)).state();
        assertNull(engine.agentCommand(state));
    }

    @Test
    void reset_isRejectedDuringTutorial_likeAnyLiveGame() {
        CodenamesEngine engine = engine();
        ObjectNode state = tutorialState(engine);

        assertEquals("Cannot reset a live game", assertThrows(CommandRejected.class,
                () -> engine.reduce(state, "player", cmd("reset"))).getMessage());
    }

    // ── 夹具 ─────────────────────────────────────────────────

    /** 把一条命令 dispatch 下去，同时把 tutorial_step 的 step 名记进 trail。 */
    private static ObjectNode apply(CodenamesEngine engine, ObjectNode state, String actor,
                                    JsonNode command, StringBuilder trail) {
        ApplyResult result = engine.reduce(state, actor, command);
        for (int i = 0; i < result.events().size(); i++) {
            JsonNode event = result.events().get(i);
            if ("tutorial_step".equals(event.get("type").asString())) {
                trail.append(event.get("step").asString()).append(',');
            }
        }
        return result.state();
    }

    /** 开局 + 她的开场线索 + 玩家 0/10/17，停在 player_real_clue。 */
    private static ObjectNode walkToStep5(CodenamesEngine engine) {
        ObjectNode state = tutorialState(engine);
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "player", guess(0)).state();
        state = engine.reduce(state, "player", guess(10)).state();
        state = engine.reduce(state, "player", guess(17)).state();
        return state;
    }

    /** 停在 load_monster_lesson。 */
    private static ObjectNode walkToStep9(CodenamesEngine engine) {
        ObjectNode state = walkToStep5(engine);
        state = engine.reduce(state, "player", clue("颜色", 2)).state();
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "player", guess(1)).state();
        return state;
    }

    /** 停在 load_sudden_death。 */
    private static ObjectNode walkToStep12(CodenamesEngine engine) {
        ObjectNode state = walkToStep9(engine);
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "agent", engine.agentCommand(state)).state();
        state = engine.reduce(state, "player", guess(23)).state();
        return state;
    }

    private static ObjectNode guess(int cell) {
        return cmd("submitGuess", c -> c.put("cell", cell));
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
}
