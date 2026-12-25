package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝（codenames）的服务端权威状态机（本地模式用）。
 *
 * <h2>对齐哪份实现</h2>
 * 上游 bundle（{@code frontend/assets/NormalApp-*.js}）里同时有**三层**：
 * <ol>
 *   <li>纯规则层 {@code Pd}（newGame/generateKeyPair/submitClue/submitGuess/endTurn/suddenDeathGuess）；
 *       拒绝文案是 {@code "Can only submit guesses during NORMAL phase"} 这一套；</li>
 *   <li>卡带 reducer {@code dPe}（startGame/reset/submitClue/submitGuess/endTurn/…）；
 *       它先做 actor→side 映射、相位与轮次校验，文案是 {@code "Game not started"} /
 *       {@code "Not your turn"} 这一套，然后调纯规则层；</li>
 *   <li>命令表 {@code ko} 与事件表 {@code lr}（事件名 {@code clue}/{@code guess}/{@code turn_end}/…）。</li>
 * </ol>
 * 本类照的是**第 2 层**（dispatch 收到的就是这一层的指令），内部规则函数照第 1 层。
 * 也就是说：命令名、拒绝文案、事件 name 都能与上游逐条对上，不是自造协议。
 *
 * <h2>state 形状（顶层，别改键名）</h2>
 * <pre>
 * gameState:       null = 还没开局（前端停在开始屏）；开局后见 {@link #startGame}
 * settings:        { tokens, locale, seed? }        ← startGame 时与 cmd.settings 合并
 * counterpartSide: "A"                              ← player 执哪侧
 * agentSide:       "B"                              ← 她执哪侧
 * tutorial:        null                             ← 教程脚本；本类不支持（明确拒绝，不假实现）
 * </pre>
 * ★ 关键：侧别在**顶层**（{@code counterpartSide}/{@code agentSide}），不在 {@code gameState} 里。
 * 上游 reducer 的 {@code sideOf} 就是 {@code actor === "player" ? counterpartSide : agentSide}。
 *
 * <h2>gameState 形状</h2>
 * <pre>
 * board:  [ {id, text} × 25 ]
 * key:    { A: [OWNER × 25], B: [OWNER × 25] }      OWNER = AGENT|BYSTANDER|ASSASSIN
 * cells:  [ {solvedBy, bystanderMarks:[null,null], assassinatedBy} × 25 ]
 * tokensRemaining: 9
 * whoseTurnToGive: "A"|"B"
 * phase: "NORMAL"|"SUDDEN_DEATH"|"GAME_OVER"
 * winner: "TEAM"|null
 * history: [ {clueGiver, clue:{word,count}, guesses:[{cell,result,at}], endedBy} ]
 * </pre>
 *
 * <h2>三条容易搞反的语义</h2>
 * <ul>
 *   <li><b>猜牌方猜的是"给词方"的 key</b>：{@code key[clueGiver][cell]}。命中 {@code AGENT} 记
 *       {@code solvedBy=猜的人} 并可连猜；{@code ASSASSIN} 整局立刻结束。</li>
 *   <li><b>旁观者要扣一次机会</b>（{@code tokensRemaining}），扣完用 {@link #settle} 结算
 *       是否进 SUDDEN_DEATH / 把给词权交给谁。</li>
 *   <li><b>SUDDEN_DEATH 没有独立命令</b>：还是 {@code submitGuess}，reducer 按相位分派到
 *       {@link #suddenDeathGuess}；那里 key 取**对方**侧，踩旁观者=整局结束（NORMAL 只结束回合）。</li>
 * </ul>
 *
 * <h2>patches 粒度</h2>
 * {@link JsonDiffs} 只做顶层 diff，所以每次提交的 patch 都是 {@code /gameState} 整块 replace
 * （与 chess 相同）。顶层其它键（settings/counterpartSide/agentSide/tutorial）不动，
 * 版本号也只在真正改变局面时才 +1。
 *
 * <h2>与上游的两处已知差异（不是 bug，是本地边界）</h2>
 * <ol>
 *   <li><b>PRNG 不同</b>：上游用 {@code HV(seed)} 生成洗牌序列，这里用 {@code java.util.Random}。
 *       同 seed 不会得到同一张图。要精确复现上游局面，用 {@code restore}（上游也有这条命令）。</li>
 *   <li><b>教程脚本不实现</b>：{@code startGame mode=tutorial} 与 {@code tutorialLoadStage}
 *       直接抛 {@code CommandRejected}，而不是假装开了教程（假实现会让前端停在半截脚本里）。</li>
 * </ol>
 */
public class CodenamesEngine implements CartridgeEngine {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // ── 枚举值（与上游字符串逐字一致，别改大小写） ──────────────

    static final String SIDE_A = "A";
    static final String SIDE_B = "B";

    static final String OWNER_AGENT = "AGENT";
    static final String OWNER_BYSTANDER = "BYSTANDER";
    static final String OWNER_ASSASSIN = "ASSASSIN";

    static final String PHASE_NORMAL = "NORMAL";
    static final String PHASE_SUDDEN_DEATH = "SUDDEN_DEATH";
    static final String PHASE_GAME_OVER = "GAME_OVER";

    static final String END_VOLUNTARY = "VOLUNTARY_END";
    static final String END_BYSTANDER = "BYSTANDER";
    static final String END_ALL_FOUND = "ALL_FOUND";

    static final String WINNER_TEAM = "TEAM";

    static final int BOARD_SIZE = 25;
    static final int DEFAULT_TOKENS = 9;
    static final long DEFAULT_SEED = 20260127L;

    /** 默认侧别：上游 startGame 写死 {@code counterpartSide:"A", agentSide:"B"}。 */
    static final String DEFAULT_COUNTERPART_SIDE = SIDE_A;
    static final String DEFAULT_AGENT_SIDE = SIDE_B;

    /** 默认词表：上游 {@code zh-CN} 词表就是这 25 个词。 */
    static final List<String> DEFAULT_BOARD = List.of(
            "月亮", "溪流", "坚果", "麻雀", "吊桥",
            "城堡", "蜂蜜", "野狼", "灯笼", "枫叶",
            "星星", "蘑菇", "铃铛", "狐狸", "云朵",
            "藤蔓", "罗盘", "猫头鹰", "鹅卵石", "雪花",
            "蕨草", "草地", "乌鸦", "余烬", "贝壳");

    /**
     * 本地没有大脑时用的兜底提示词。
     *
     * <p>★ 不能用「诺莉」——那是上游本地假 AI 的占位词，玩家看到会以为假 AI 又活了
     * （见 {@code docs/GAME_DRIVERS.md} §2）。这里只用最泛的通用词。
     */
    static final List<String> FALLBACK_CLUES = List.of("词语", "东西", "事情", "物品");

    /** 线索校验：位置/字母提示类词一律拒（与上游 {@code validateClue} 同一组正则）。 */
    private static final Pattern CLUE_LETTER_OR_POSITION = Pattern.compile(
            "^[A-Z]-\\d+$|\\b(ROW|COL|COLUMN|POSITION|TOP|BOTTOM|LEFT|RIGHT|MIDDLE|CENTER)\\b"
                    + "|\\b(FIRST|SECOND|THIRD|FOURTH|FIFTH|STARTS|ENDS|LETTER)\\b",
            Pattern.CASE_INSENSITIVE);

    /** 中日韩文字：命中则长度上限 10，否则 24（与上游一致）。 */
    private static final Pattern CJK = Pattern.compile(
            "[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF]");

    private static final int MAX_CLUE_CHARS_CJK = 10;
    private static final int MAX_CLUE_CHARS_LATIN = 24;

    private final LongSupplier clock;

    public CodenamesEngine() {
        this(System::currentTimeMillis);
    }

    /** 测试用：固定时钟，让 {@code history[].guesses[].at} 可断言。 */
    public CodenamesEngine(LongSupplier clock) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public String cartridgeId() {
        return "codenames";
    }

    // ── 初始（挂载）state ─────────────────────────────────────

    /**
     * 挂载形状：{@code gameState:null} —— 前端靠这个停在开始屏，点"开始"才 dispatch
     * {@code startGame}。和 {@code LocalArcadeWebSocket.codenamesIdle()} 的打点一致，
     * 只是补上了 side 与 settings.tokens（它们最终都要被 startGame 用到）。
     */
    @Override
    public ObjectNode initialState() {
        ObjectNode st = MAPPER.createObjectNode();
        st.putNull("gameState");
        ObjectNode settings = st.putObject("settings");
        settings.put("locale", "zh-CN");
        settings.put("tokens", DEFAULT_TOKENS);
        settings.put("seed", DEFAULT_SEED);
        st.put("counterpartSide", DEFAULT_COUNTERPART_SIDE);
        st.put("agentSide", DEFAULT_AGENT_SIDE);
        st.putNull("tutorial");
        return st;
    }

    // ── 指令分派 ──────────────────────────────────────────────

    @Override
    public ApplyResult reduce(JsonNode stateNode, String actor, JsonNode cmd) {
        if (stateNode == null || !stateNode.isObject()) {
            throw new CommandRejected("state must be an object");
        }
        String type = text(cmd, "type");
        if (type == null || type.isEmpty()) {
            throw new CommandRejected("cmd.type is required");
        }
        if (!"player".equals(actor) && !"agent".equals(actor)) {
            throw new CommandRejected("Unknown actor: " + actor);
        }
        ArrayNode events = MAPPER.createArrayNode();
        ObjectNode result = MAPPER.createObjectNode();

        // restore 是整份 state 替换，不参与下面"复制→改→返回"的流程。
        if ("restore".equals(type)) {
            JsonNode restored = cmd.get("state");
            if (restored == null || !restored.isObject()) {
                throw new CommandRejected("state is required");
            }
            result.put("success", true);
            return new ApplyResult((ObjectNode) restored.deepCopy(), result, events);
        }

        ObjectNode next = (ObjectNode) stateNode.deepCopy();
        switch (type) {
            case "startGame" -> startGame(next, actor, cmd, events, result);
            case "reset" -> reset(next, events, result);
            case "submitClue" -> submitClue(next, actor, cmd, events, result);
            case "submitGuess" -> submitGuess(next, actor, cmd, events, result);
            case "endTurn" -> endTurn(next, actor, events, result);
            case "tutorialLoadStage" -> throw new CommandRejected("Tutorial is not supported in the local arcade");
            case "debugLoadScenario" -> throw new CommandRejected("Codenames debug harness is disabled");
            default -> throw new CommandRejected("Unknown codenames command: " + type);
        }
        return new ApplyResult(next, result, events);
    }

    /**
     * 开局：{@code settings} = 默认 ⊕ 旧 state.settings ⊕ cmd.settings（上游同一顺序）。
     *
     * <p>starter 固定 A（上游非教程分支就是 {@code starter: Ln.A}）；玩家先给词。
     * {@code counterpartSide/agentSide} 也照上游写死 A/B。
     */
    private void startGame(ObjectNode state, String actor, JsonNode cmd, ArrayNode events,
                           ObjectNode result) {
        ObjectNode current = gameOf(state);
        if ("agent".equals(actor) && current != null
                && !PHASE_GAME_OVER.equals(text(current, "phase"))) {
            throw new CommandRejected(
                    "A game is already in progress — only the player may start a new one.");
        }
        if ("tutorial".equals(text(cmd, "mode"))) {
            throw new CommandRejected("Tutorial is not supported in the local arcade");
        }
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("tokens", DEFAULT_TOKENS);
        mergeInto(settings, state.get("settings"));
        mergeInto(settings, cmd.get("settings"));

        long seed = longOr(settings.get("seed"), DEFAULT_SEED);
        int tokens = intOr(settings.get("tokens"), DEFAULT_TOKENS);
        if (tokens < 0) {
            throw new CommandRejected("tokens must be >= 0");
        }
        List<String> words = wordsOf(cmd.get("words"));
        if (words == null) {
            words = shuffledBoard(seed);
        }
        JsonNode presetKey = cmd.get("key");
        ObjectNode game = newGame(seed, words, presetKey, SIDE_A, tokens);
        state.set("gameState", game);
        state.set("settings", settings);
        state.put("counterpartSide", DEFAULT_COUNTERPART_SIDE);
        state.put("agentSide", DEFAULT_AGENT_SIDE);
        state.putNull("tutorial");

        ObjectNode event = events.addObject();
        event.put("type", "game_start");
        event.put("counterpartSide", DEFAULT_COUNTERPART_SIDE);
        result.put("success", true);
        result.put("starter", SIDE_A);
        result.put("tokensRemaining", tokens);
    }

    /** 重置：上游只允许"没有进行中的局"（活着且非 tutorial）时重置，否则拒。 */
    private void reset(ObjectNode state, ArrayNode events, ObjectNode result) {
        JsonNode game = state.get("gameState");
        boolean live = game != null && game.isObject()
                && !PHASE_GAME_OVER.equals(text(game, "phase"))
                && (state.get("tutorial") == null || state.get("tutorial").isNull());
        if (live) {
            throw new CommandRejected("Cannot reset a live game");
        }
        state.putNull("gameState");
        state.putNull("tutorial");
        result.put("success", true);
    }

    /** 给提示词。reducer 层先拦相位与轮次，纯规则层再拦"能给词吗/线索合法性"。 */
    private void submitClue(ObjectNode state, String actor, JsonNode cmd, ArrayNode events,
                            ObjectNode result) {
        ObjectNode game = requireGame(state);
        if (!PHASE_NORMAL.equals(text(game, "phase"))) {
            throw new CommandRejected("Cannot submit clue in sudden death");
        }
        String side = sideOf(actor, state);
        if (!side.equals(text(game, "whoseTurnToGive"))) {
            throw new CommandRejected("Not your turn");
        }
        JsonNode clue = clueNode(cmd);
        if (clue == null) {
            throw new CommandRejected("clue is required");
        }
        // ── 纯规则层（Pd.submitClue）──
        if (!canGiveClues(game, side)) {
            throw new CommandRejected("Side " + side + " cannot give clues");
        }
        JsonNode count = clue.get("count");
        if (!validCount(count)) {
            throw new CommandRejected("Clue count must be a non-negative integer or \"infinity\"");
        }
        String rawWord = text(clue, "word");
        String problem = validateClue(rawWord, game);
        if (problem != null) {
            throw new CommandRejected("Clue rejected: " + problem);
        }
        String word = rawWord.strip();
        ObjectNode turn = MAPPER.createObjectNode();
        turn.put("clueGiver", side);
        ObjectNode stored = turn.putObject("clue");
        stored.put("word", word);
        if (count.isContainer() || count.isNull()) {
            throw new CommandRejected("Clue count must be a non-negative integer or \"infinity\"");
        }
        if (count.isString()) {
            stored.put("count", count.asString());
        } else {
            stored.put("count", count.asInt());
        }
        turn.putArray("guesses");
        turn.putNull("endedBy");
        historyOf(game).add(turn);

        ObjectNode event = events.addObject();
        event.put("type", "clue");
        event.put("by", by(actor));
        event.put("word", word);
        if (count.isString()) {
            event.put("count", count.asString());
        } else {
            event.put("count", count.asInt());
        }
        result.put("success", true);
        result.put("clueGiver", side);
    }

    /**
     * 猜牌。**没有独立的 suddenDeathGuess 命令**：上游 reducer 按相位分派，
     * 前端 dispatch 一律发 {@code submitGuess}。
     */
    private void submitGuess(ObjectNode state, String actor, JsonNode cmd, ArrayNode events,
                             ObjectNode result) {
        ObjectNode game = requireGame(state);
        String side = sideOf(actor, state);
        int cell = cellIndex(cmd);
        boolean sudden = PHASE_SUDDEN_DEATH.equals(text(game, "phase"));
        ObjectNode before = game.deepCopy();
        ObjectNode after;
        if (sudden) {
            after = suddenDeathGuess(game, side, cell);
        } else {
            after = guess(game, side, cell);
        }
        String word = boardText(after, cell);
        String owner = sudden
                ? keyAt(after, other(side), cell, before)
                : keyAt(after, text(before, "whoseTurnToGive"), cell, before);
        String outcome = OWNER_AGENT.equals(owner) ? "agent"
                : OWNER_BYSTANDER.equals(owner) ? "bystander" : "assassin";

        ObjectNode reveal = events.addObject();
        reveal.put("type", "card_reveal");
        reveal.put("cell", cell);
        reveal.put("by", by(actor));
        ObjectNode guess = events.addObject();
        guess.put("type", "guess");
        guess.put("by", by(actor));
        guess.put("word", word);
        guess.put("result", outcome);

        String beforePhase = text(before, "phase");
        String afterPhase = text(after, "phase");
        if (PHASE_NORMAL.equals(beforePhase) && PHASE_SUDDEN_DEATH.equals(afterPhase)) {
            ObjectNode event = events.addObject();
            event.put("type", "sudden_death");
        }
        ObjectNode lastTurn = lastTurn(after);
        int correctGuesses = lastTurn == null ? 0 : correctGuesses(lastTurn);
        if (PHASE_GAME_OVER.equals(afterPhase)) {
            String winner;
            if (WINNER_TEAM.equals(text(after, "winner"))) {
                winner = "team";
            } else if ("assassin".equals(outcome)) {
                winner = "assassin";
            } else if ("bystander".equals(outcome)) {
                winner = "bystander";
            } else {
                throw new CommandRejected("codenames: GAME_OVER with winner="
                        + text(after, "winner") + " result=" + outcome);
            }
            ObjectNode over = events.addObject();
            over.put("type", "game_over");
            over.put("winner", winner);
            if ("assassin".equals(outcome)
                    || (sudden && "bystander".equals(outcome))) {
                addTurnEnd(events, by(actor), outcome, correctGuesses);
            }
        } else if (!sudden && "bystander".equals(outcome)) {
            addTurnEnd(events, by(actor), "bystander", correctGuesses);
        } else if (!sudden && lastTurn != null
                && END_ALL_FOUND.equals(text(lastTurn, "endedBy"))) {
            addTurnEnd(events, by(actor), "all_found", correctGuesses);
        }

        state.set("gameState", after);

        boolean turnEnded = sudden
                ? PHASE_GAME_OVER.equals(afterPhase)
                : !PHASE_NORMAL.equals(afterPhase)
                        || (lastTurn != null && !isNull(lastTurn.get("endedBy")));
        result.put("success", true);
        result.put("result", outcome);
        result.put("word", word);
        result.set("gameStateBefore", before);
        result.set("gameStateAfter", after.deepCopy());
        result.put("turnEnded", turnEnded);
    }

    private void addTurnEnd(ArrayNode events, String by, String reason, int correctGuesses) {
        ObjectNode event = events.addObject();
        event.put("type", "turn_end");
        event.put("by", by);
        event.put("reason", reason);
        event.put("correctGuesses", correctGuesses);
    }

    /** 收手（只能主动收；猜错/全找齐由 {@link #submitGuess} 内部收）。 */
    private void endTurn(ObjectNode state, String actor, ArrayNode events, ObjectNode result) {
        ObjectNode game = requireGame(state);
        if (!PHASE_NORMAL.equals(text(game, "phase"))) {
            throw new CommandRejected("Cannot end turn in sudden death");
        }
        String side = sideOf(actor, state);
        ObjectNode last = lastTurn(game);
        if (last == null) {
            throw new CommandRejected("No turn to end");
        }
        if (side.equals(text(last, "clueGiver"))) {
            throw new CommandRejected("Not your turn");
        }
        JsonNode guesses = last.get("guesses");
        if (guesses == null || !guesses.isArray() || guesses.isEmpty()) {
            throw new CommandRejected("Must make at least one guess before ending turn");
        }
        int correct = correctGuesses(last);
        JsonNode countNode = last.get("clue") == null ? null : last.get("clue").get("count");
        Integer clueCount = countNode != null && countNode.isIntegralNumber()
                ? countNode.asInt() : null;
        boolean premature = clueCount != null && correct < clueCount;

        String beforePhase = text(game, "phase");
        String beforeTurn = text(game, "whoseTurnToGive");
        settleTurnEnd(game, last, END_VOLUNTARY);
        String afterPhase = text(game, "phase");

        if (text(state, "agentSide") != null
                && text(state, "agentSide").equals(text(game, "whoseTurnToGive"))
                && !text(state, "agentSide").equals(beforeTurn)) {
            ObjectNode event = events.addObject();
            event.put("type", "agent_turn");
            event.put("action", "clue");
        }
        if (premature) {
            ObjectNode event = events.addObject();
            event.put("type", "turn_passed_prematurely");
            event.put("by", by(actor));
            event.put("clueCount", clueCount);
            event.put("correctGuesses", correct);
        }
        addTurnEnd(events, by(actor), "voluntary", correct);
        if (PHASE_NORMAL.equals(beforePhase) && PHASE_SUDDEN_DEATH.equals(afterPhase)) {
            ObjectNode event = events.addObject();
            event.put("type", "sudden_death");
        }
        result.put("success", true);
        result.put("enteredSuddenDeath", PHASE_SUDDEN_DEATH.equals(afterPhase));
    }

    // ── 纯规则层（照上游 Pd） ─────────────────────────────────

    /**
     * NORMAL 阶段的猜牌。
     *
     * @throws CommandRejected 未给词 / 回合已结束 / 给词方自己猜 / 格子非法或已解
     */
    ObjectNode guess(ObjectNode game, String side, int cell) {
        if (!PHASE_NORMAL.equals(text(game, "phase"))) {
            throw new CommandRejected("Can only submit guesses during NORMAL phase");
        }
        ObjectNode turn = lastTurn(game);
        if (turn == null) {
            throw new CommandRejected("No clue has been given yet");
        }
        if (!isNull(turn.get("endedBy"))) {
            throw new CommandRejected("Current turn has already ended");
        }
        String clueGiver = text(turn, "clueGiver");
        if (side.equals(clueGiver)) {
            throw new CommandRejected("Clue giver cannot make guesses");
        }
        ObjectNode cellNode = cellAt(game, cell);
        if (cellNode == null) {
            throw new CommandRejected("Cell index must be between 0 and 24");
        }
        if (!isNull(cellNode.get("solvedBy"))) {
            throw new CommandRejected("Cannot guess an already solved agent");
        }
        String owner = keyAt(game, clueGiver, cell);
        recordGuess(turn, cell, owner);
        if (OWNER_ASSASSIN.equals(owner)) {
            cellNode.put("assassinatedBy", side);
            game.put("phase", PHASE_GAME_OVER);
            game.putNull("winner");
            return game;
        }
        if (OWNER_AGENT.equals(owner)) {
            cellNode.put("solvedBy", side);
            if (allAgentsSolved(game)) {
                game.put("phase", PHASE_GAME_OVER);
                game.put("winner", WINNER_TEAM);
                return game;
            }
            // 给词方的目标全被找齐 ⇒ 这一轮自动结束（还要扣机会）
            if (remainingAgents(game, clueGiver) == 0) {
                settleTurnEnd(game, turn, END_ALL_FOUND);
            }
            return game;
        }
        markBystander(cellNode, side);
        settleTurnEnd(game, turn, END_BYSTANDER);
        return game;
    }

    /**
     * SUDDEN_DEATH 的猜牌：key 取**对方**侧；踩旁观者**整局立刻结束**（NORMAL 只结束回合）。
     */
    ObjectNode suddenDeathGuess(ObjectNode game, String side, int cell) {
        if (!PHASE_SUDDEN_DEATH.equals(text(game, "phase"))) {
            throw new CommandRejected("Can only make sudden death guesses during SUDDEN_DEATH phase");
        }
        if (!canGuessInSuddenDeath(game, side)) {
            throw new CommandRejected(
                    "Side " + side + " cannot guess in sudden death (no remaining targets)");
        }
        ObjectNode cellNode = cellAt(game, cell);
        if (cellNode == null) {
            throw new CommandRejected("Cell index must be between 0 and 24");
        }
        if (!isNull(cellNode.get("solvedBy"))) {
            throw new CommandRejected("Cannot guess an already solved agent");
        }
        String owner = keyAt(game, other(side), cell);
        if (OWNER_ASSASSIN.equals(owner)) {
            cellNode.put("assassinatedBy", side);
            game.put("phase", PHASE_GAME_OVER);
            game.putNull("winner");
            return game;
        }
        if (OWNER_BYSTANDER.equals(owner)) {
            markBystander(cellNode, side);
            game.put("phase", PHASE_GAME_OVER);
            game.putNull("winner");
            return game;
        }
        cellNode.put("solvedBy", side);
        if (allAgentsSolved(game)) {
            game.put("phase", PHASE_GAME_OVER);
            game.put("winner", WINNER_TEAM);
        }
        return game;
    }

    /** 该侧还剩几个未解的目标（上游 {@code remainingAgentsFor}）。 */
    static int remainingAgents(JsonNode game, String side) {
        ArrayNode key = keyRow(game, side);
        JsonNode cells = game.get("cells");
        if (key == null || cells == null || !cells.isArray()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < Math.min(key.size(), cells.size()); i++) {
            if (OWNER_AGENT.equals(key.get(i).asString()) && isNull(solvedBy(cells.get(i)))) {
                count++;
            }
        }
        return count;
    }

    static boolean canGiveClues(JsonNode game, String side) {
        return remainingAgents(game, side) > 0;
    }

    /** 两侧共用的终局判定：任一 AGENT 格没解完就不是终局。 */
    static boolean allAgentsSolved(JsonNode game) {
        ArrayNode keyA = keyRow(game, SIDE_A);
        ArrayNode keyB = keyRow(game, SIDE_B);
        JsonNode cells = game.get("cells");
        if (keyA == null || keyB == null || cells == null) {
            return false;
        }
        for (int i = 0; i < BOARD_SIZE; i++) {
            boolean target = OWNER_AGENT.equals(keyA.get(i).asString())
                    || OWNER_AGENT.equals(keyB.get(i).asString());
            if (target && isNull(solvedBy(cells.get(i)))) {
                return false;
            }
        }
        return true;
    }

    /** 突然死亡能猜：得在那个相位、且对方（key 所在侧）还有未解目标。 */
    static boolean canGuessInSuddenDeath(JsonNode game, String side) {
        return PHASE_SUDDEN_DEATH.equals(textOf(game, "phase"))
                && remainingAgents(game, other(side)) > 0;
    }

    /**
     * 回合结算（上游 {@code settleTurn}）：token 用完或双方都给不了词 ⇒ 突然死亡；
     * 否则把给词权交给"刚猜完的人的对方"——即谁没猜错、谁继续给新词。
     *
     * <p>★ 参数是<b>刚结束回合的猜测方</b>，不是 {@code whoseTurnToGive}。搞反的后果：
     * 猜错的人自己接着给词，前端看到"轮到自己却要输入线索"，整局错位（第一版就是这么错的）。
     */
    static void settle(ObjectNode game, String guesser) {
        int tokens = intOr(game.get("tokensRemaining"), 0);
        if (tokens == 0 && !allAgentsSolved(game)) {
            game.put("phase", PHASE_SUDDEN_DEATH);
            return;
        }
        boolean guesserCan = canGiveClues(game, guesser);
        String opponent = other(guesser);
        boolean opponentCan = canGiveClues(game, opponent);
        if (!guesserCan && !opponentCan) {
            game.put("phase", PHASE_SUDDEN_DEATH);
            return;
        }
        game.put("whoseTurnToGive", opponentCan ? opponent : guesser);
    }

    /** 收一条回合（写 endedBy + 扣机会），再 {@link #settle} 交接给词权。 */
    private static void settleTurnEnd(ObjectNode game, ObjectNode turn, String endedBy) {
        turn.put("endedBy", endedBy);
        int tokens = intOr(game.get("tokensRemaining"), 0);
        if (tokens > 0) {
            game.put("tokensRemaining", tokens - 1);
        }
        String clueGiver = text(turn, "clueGiver");
        settle(game, clueGiver == null ? SIDE_A : other(clueGiver));
    }

    private void recordGuess(ObjectNode turn, int cell, String owner) {
        ArrayNode guesses = turn.get("guesses") instanceof ArrayNode array
                ? array : turn.putArray("guesses");
        ObjectNode guess = guesses.addObject();
        guess.put("cell", cell);
        guess.put("result", owner);
        guess.put("at", clock.getAsLong());
    }

    /** 旁观者标记：填第一个空槽；两槽都占着就覆盖第二槽（与上游一致）。 */
    private static void markBystander(ObjectNode cellNode, String side) {
        JsonNode marksNode = cellNode.get("bystanderMarks");
        ArrayNode marks = marksNode instanceof ArrayNode array
                ? array : cellNode.putArray("bystanderMarks");
        while (marks.size() < 2) {
            marks.addNull();
        }
        if (isNull(marks.get(0))) {
            marks.set(0, MAPPER.getNodeFactory().stringNode(side));
        } else {
            marks.set(1, MAPPER.getNodeFactory().stringNode(side));
        }
    }

    /** 这一轮里猜中了几个（上游 {@code correctGuessesOf}）。 */
    static int correctGuesses(JsonNode turn) {
        JsonNode guesses = turn == null ? null : turn.get("guesses");
        if (guesses == null || !guesses.isArray()) {
            return 0;
        }
        int n = 0;
        for (JsonNode guess : guesses) {
            if (OWNER_AGENT.equals(text(guess, "result"))) {
                n++;
            }
        }
        return n;
    }

    /** 线索校验（与上游 {@code validateClue} 同口径），返回 null 表示合法。 */
    static String validateClue(String rawWord, JsonNode game) {
        if (rawWord == null || rawWord.strip().isEmpty()) {
            return "WORD_EMPTY";
        }
        String word = rawWord.strip().toUpperCase();
        if (word.codePoints().anyMatch(Character::isWhitespace)) {
            return "PHRASE_NOT_ALLOWED";
        }
        boolean cjk = CJK.matcher(word).find();
        if (word.length() > (cjk ? MAX_CLUE_CHARS_CJK : MAX_CLUE_CHARS_LATIN)) {
            return "WORD_TOO_LONG";
        }
        if (word.codePoints().anyMatch(Character::isDigit)) {
            return "CONTAINS_NUMBERS";
        }
        if (CLUE_LETTER_OR_POSITION.matcher(word).find()) {
            return "LETTER_OR_POSITION_HINT";
        }
        List<String> boardWords = boardWords(game);
        if (boardWords.contains(word)) {
            return "WORD_ON_BOARD";
        }
        for (String other : boardWords) {
            if (other.length() >= minMatchLength(other) && word.contains(other)) {
                return "SUBSTRING";
            }
            if (word.length() >= minMatchLength(word) && other.contains(word)) {
                return "SUBSTRING";
            }
        }
        return null;
    }

    /** 短词不参与子串判定：CJK 1 字起，拉丁 3 字起（与上游一致）。 */
    private static int minMatchLength(String word) {
        return CJK.matcher(word).find() ? 1 : 3;
    }

    private static List<String> boardWords(JsonNode game) {
        JsonNode board = game == null ? null : game.get("board");
        List<String> out = new ArrayList<>();
        if (board == null || !board.isArray()) {
            return out;
        }
        for (JsonNode item : board) {
            String text = wordText(item);
            if (text != null) {
                out.add(text.toUpperCase());
            }
        }
        return out;
    }

    // ── 本地驱动 ─────────────────────────────────────────────

    /** 她该动时给一条确定性动作；没有外接大脑时靠这个把局面推下去。 */
    @Override
    public JsonNode agentCommand(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null) {
            return null;
        }
        String phase = text(game, "phase");
        if (phase == null || PHASE_GAME_OVER.equals(phase)) {
            return null;
        }
        String her = sideOf("agent", state);
        if (PHASE_SUDDEN_DEATH.equals(phase)) {
            if (!canGuessInSuddenDeath(game, her)) {
                return null;
            }
            return guessCommand(state, "submitGuess");
        }
        ObjectNode turn = lastTurn(game);
        if (turn == null || !isNull(turn.get("endedBy"))) {
            // 该她给词
            if (!her.equals(text(game, "whoseTurnToGive")) || !canGiveClues(game, her)) {
                return null;
            }
            String word = safeFallbackClue(game);
            if (word == null) {
                return null;
            }
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", "submitClue");
            ObjectNode clue = cmd.putObject("clue");
            clue.put("word", word);
            clue.put("count", Math.max(1, Math.min(9, remainingAgents(game, her))));
            return cmd;
        }
        if (her.equals(text(turn, "clueGiver"))) {
            return null;
        }
        return guessCommand(state, "submitGuess");
    }

    /** 兜底：能收手就收手；没猜过时先猜一格（{@code endTurn} 会被拒）。 */
    @Override
    public JsonNode recoveryCommand(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null) {
            return null;
        }
        String phase = text(game, "phase");
        String her = sideOf("agent", state);
        if (PHASE_SUDDEN_DEATH.equals(phase)) {
            return canGuessInSuddenDeath(game, her) ? guessCommand(state, "submitGuess") : null;
        }
        if (!PHASE_NORMAL.equals(phase)) {
            return null;
        }
        ObjectNode turn = lastTurn(game);
        if (turn == null || !isNull(turn.get("endedBy")) || her.equals(text(turn, "clueGiver"))) {
            return null;
        }
        JsonNode guesses = turn.get("guesses");
        if (guesses == null || !guesses.isArray() || guesses.isEmpty()) {
            return guessCommand(state, "submitGuess");
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "endTurn");
        return cmd;
    }

    /**
     * 谁该动：0 = player，1 = agent，-1 = 没人。
     *
     * <p>NORMAL 下看 history 最后一条：未结束 ⇒ 猜牌方（clueGiver 的另一侧）；
     * 已结束/为空 ⇒ whoseTurnToGive。SUDDEN_DEATH 双方都能猜，交给调用方决定，返回 -1。
     */
    @Override
    public int actingIndex(JsonNode state) {
        ObjectNode game = gameOf(state);
        if (game == null || !PHASE_NORMAL.equals(text(game, "phase"))) {
            return -1;
        }
        String side;
        ObjectNode turn = lastTurn(game);
        if (turn == null || !isNull(turn.get("endedBy"))) {
            side = text(game, "whoseTurnToGive");
        } else {
            side = other(text(turn, "clueGiver"));
        }
        return side == null ? -1 : (side.equals(sideOf("agent", state)) ? 1 : 0);
    }

    /**
     * 本地策略：挑**下标最大**的未解格。
     *
     * <p>为什么不随机：随机可能连续两次挑到同一格（被 {@code Cannot guess an already solved agent}
     * 拒掉），而 {@code runAgentTurns} 拿不到进展就会停住、把回合卡在原地。确定性递增保证每步都有推进。
     *
     * <p><b>不读答案</b>：只用 {@code cells.solvedBy} 判断"没解开"，不看 key —— 上游本地对手
     * 读得到答案、会替她连猜，那正是 {@code docs/GAME_DRIVERS.md} 点名要避免的行为。
     */
    private JsonNode guessCommand(JsonNode state, String type) {
        ObjectNode game = gameOf(state);
        JsonNode cells = game == null ? null : game.get("cells");
        if (cells == null || !cells.isArray()) {
            return null;
        }
        int pick = -1;
        for (int i = 0; i < cells.size(); i++) {
            if (isNull(solvedBy(cells.get(i)))) {
                pick = i;
            }
        }
        if (pick < 0) {
            return null;
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", type);
        cmd.put("cell", pick);
        return cmd;
    }

    /** 挑一个不在棋盘上、不冲突的兜底词；实在没有就返回 null（调用方跳过给词）。 */
    static String safeFallbackClue(JsonNode game) {
        for (String word : FALLBACK_CLUES) {
            if (validateClue(word, game) == null) {
                return word;
            }
        }
        return null;
    }

    // ── 新局构造 ─────────────────────────────────────────────

    private static ObjectNode newGame(long seed, List<String> words, JsonNode presetKey, String starter,
                                      int tokens) {
        ObjectNode game = MAPPER.createObjectNode();
        ArrayNode board = game.putArray("board");
        for (String word : words) {
            ObjectNode item = board.addObject();
            item.put("id", word);
            item.put("text", word);
        }
        ObjectNode key = game.putObject("key");
        if (presetKey != null && presetKey.isObject()) {
            key.set(SIDE_A, keyRowOf(presetKey.get(SIDE_A)));
            key.set(SIDE_B, keyRowOf(presetKey.get(SIDE_B)));
        } else {
            Random random = new Random(seed);
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < BOARD_SIZE; i++) {
                order.add(i);
            }
            for (int n = order.size() - 1; n > 0; n--) {
                Collections.swap(order, n, random.nextInt(n + 1));
            }
            String[] a = new String[BOARD_SIZE];
            String[] b = new String[BOARD_SIZE];
            Arrays.fill(a, OWNER_BYSTANDER);
            Arrays.fill(b, OWNER_BYSTANDER);
            int cursor = 0;
            // 3 个双方共有的目标 + 1 个双方共有的刺客（照上游 generateKeyPair）
            for (int i = 0; i < 3; i++) {
                int at = order.get(cursor++);
                a[at] = OWNER_AGENT;
                b[at] = OWNER_AGENT;
            }
            int sharedAssassin = order.get(cursor++);
            a[sharedAssassin] = OWNER_ASSASSIN;
            b[sharedAssassin] = OWNER_ASSASSIN;
            int aAgentBAssassin = order.get(cursor++);
            a[aAgentBAssassin] = OWNER_AGENT;
            b[aAgentBAssassin] = OWNER_ASSASSIN;
            int aAssassinBAgent = order.get(cursor++);
            a[aAssassinBAgent] = OWNER_ASSASSIN;
            b[aAssassinBAgent] = OWNER_AGENT;
            // A 侧专属 5 个 / B 侧专属 5 个
            for (int i = 0; i < 5; i++) {
                a[order.get(cursor++)] = OWNER_AGENT;
            }
            for (int i = 0; i < 5; i++) {
                b[order.get(cursor++)] = OWNER_AGENT;
            }
            // 两侧各一个专属刺客
            a[order.get(cursor++)] = OWNER_ASSASSIN;
            b[order.get(cursor)] = OWNER_ASSASSIN;
            key.set(SIDE_A, strings(a));
            key.set(SIDE_B, strings(b));
        }
        ArrayNode cells = game.putArray("cells");
        for (int i = 0; i < BOARD_SIZE; i++) {
            ObjectNode cell = cells.addObject();
            cell.putNull("solvedBy");
            ArrayNode marks = cell.putArray("bystanderMarks");
            marks.addNull();
            marks.addNull();
            cell.putNull("assassinatedBy");
        }
        game.put("tokensRemaining", tokens);
        game.put("whoseTurnToGive", SIDE_A.equals(starter) || SIDE_B.equals(starter)
                ? starter : SIDE_A);
        game.put("phase", PHASE_NORMAL);
        game.putNull("winner");
        game.putArray("history");
        return game;
    }

    private static ArrayNode keyRowOf(JsonNode row) {
        if (row == null || !row.isArray() || row.size() != BOARD_SIZE) {
            throw new CommandRejected("key.A / key.B must be arrays of 25 owners");
        }
        ArrayNode out = MAPPER.createArrayNode();
        for (JsonNode item : row) {
            String owner = textOrNull(item);
            if (!OWNER_AGENT.equals(owner) && !OWNER_BYSTANDER.equals(owner)
                    && !OWNER_ASSASSIN.equals(owner)) {
                throw new CommandRejected("Unknown key owner: " + owner);
            }
            out.add(owner);
        }
        return out;
    }

    /** 显式词表（长度必须是 25）；不合法时返回 null，由调用方退回默认词表。 */
    private static List<String> wordsOf(JsonNode node) {
        if (node == null || !node.isArray() || node.size() != BOARD_SIZE) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            String text = wordText(item);
            if (text == null) {
                return null;
            }
            out.add(text);
        }
        return out;
    }

    /** 按 seed 洗一遍默认词表（上游也是从词表里按 seed 抽 25 个）。 */
    private static List<String> shuffledBoard(long seed) {
        List<String> words = new ArrayList<>(DEFAULT_BOARD);
        Random random = new Random(seed * 31 + 7);
        Collections.shuffle(words, random);
        return words;
    }

    // ── 取值工具 ─────────────────────────────────────────────

    /** 上游 {@code sideOf}：player → counterpartSide，agent → agentSide。 */
    private static String sideOf(String actor, JsonNode state) {
        String side = "player".equals(actor)
                ? text(state, "counterpartSide")
                : text(state, "agentSide");
        if (!SIDE_A.equals(side) && !SIDE_B.equals(side)) {
            side = "player".equals(actor) ? DEFAULT_COUNTERPART_SIDE : DEFAULT_AGENT_SIDE;
        }
        return side;
    }

    /** 事件里的 by：上游用 "counterpart" / "agent"（不是 A/B）。 */
    private static String by(String actor) {
        return "player".equals(actor) ? "counterpart" : "agent";
    }

    private static ObjectNode requireGame(ObjectNode state) {
        ObjectNode game = gameOf(state);
        if (game == null) {
            throw new CommandRejected("Game not started");
        }
        return game;
    }

    static ObjectNode gameOf(JsonNode state) {
        if (state == null) {
            return null;
        }
        JsonNode g = state.get("gameState");
        return (g != null && g.isObject()) ? (ObjectNode) g : null;
    }

    static ObjectNode lastTurn(JsonNode game) {
        JsonNode history = game == null ? null : game.get("history");
        if (history == null || !history.isArray() || history.isEmpty()) {
            return null;
        }
        JsonNode last = history.get(history.size() - 1);
        return last != null && last.isObject() ? (ObjectNode) last : null;
    }

    private static ArrayNode historyOf(ObjectNode game) {
        JsonNode history = game.get("history");
        return history instanceof ArrayNode array ? array : game.putArray("history");
    }

    private static ArrayNode keyRow(JsonNode game, String side) {
        JsonNode key = game == null ? null : game.get("key");
        if (key == null || !key.isObject()) {
            return null;
        }
        JsonNode row = key.get(side);
        return row instanceof ArrayNode array && array.size() == BOARD_SIZE ? array : null;
    }

    /** 某侧 key 里某一格的归属。取不到时按旁观者处理（保守：不误判为"猜中"）。 */
    private static String keyAt(JsonNode game, String side, int cell) {
        ArrayNode row = keyRow(game, side);
        if (row == null || cell < 0 || cell >= row.size()) {
            return OWNER_BYSTANDER;
        }
        String owner = textOrNull(row.get(cell));
        return owner == null ? OWNER_BYSTANDER : owner;
    }

    /** 猜之前那一格的归属（reducer 的 result/event 用的是**猜之前**的 key 行）。 */
    private static String keyAt(JsonNode after, String side, int cell, JsonNode before) {
        return keyAt(before == null ? after : before, side, cell);
    }

    private static String boardText(JsonNode game, int cell) {
        JsonNode board = game == null ? null : game.get("board");
        if (board == null || !board.isArray() || cell < 0 || cell >= board.size()) {
            return "";
        }
        String text = wordText(board.get(cell));
        return text == null ? "" : text;
    }

    private static ObjectNode cellAt(JsonNode game, int cell) {
        JsonNode cells = game == null ? null : game.get("cells");
        if (cells == null || !cells.isArray() || cell < 0 || cell >= cells.size()) {
            return null;
        }
        JsonNode node = cells.get(cell);
        return node != null && node.isObject() ? (ObjectNode) node : null;
    }

    private static JsonNode solvedBy(JsonNode cell) {
        return cell == null || !cell.isObject() ? null : cell.get("solvedBy");
    }

    private static int cellIndex(JsonNode cmd) {
        JsonNode cell = cmd.get("cell");
        if (cell == null || !cell.isIntegralNumber()) {
            throw new CommandRejected("Cell index must be between 0 and 24");
        }
        int value = cell.asInt();
        if (value < 0 || value >= BOARD_SIZE) {
            throw new CommandRejected("Cell index must be between 0 and 24");
        }
        return value;
    }

    private static JsonNode clueNode(JsonNode cmd) {
        JsonNode direct = cmd.get("clue");
        if (direct != null && direct.isObject()) {
            return direct;
        }
        // 兼容平铺写法 {word, count}
        return cmd.has("word") ? cmd : null;
    }

    private static boolean validCount(JsonNode count) {
        if (count == null || count.isNull()) {
            return false;
        }
        if (count.isString()) {
            return "infinity".equals(count.asString());
        }
        return count.isIntegralNumber() && count.asLong() >= 0;
    }

    static String other(String side) {
        if (SIDE_A.equals(side)) {
            return SIDE_B;
        }
        if (SIDE_B.equals(side)) {
            return SIDE_A;
        }
        throw new CommandRejected("Unknown side: " + side);
    }

    private static void mergeInto(ObjectNode target, JsonNode source) {
        if (source == null || !source.isObject()) {
            return;
        }
        for (var it = source.properties().iterator(); it.hasNext(); ) {
            var entry = it.next();
            target.set(entry.getKey(), entry.getValue().deepCopy());
        }
    }

    private static String wordText(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            String text = textOrNull(node.get("text"));
            return text != null ? text : textOrNull(node.get("id"));
        }
        return node.isContainer() ? null : node.asString();
    }

    private static ArrayNode strings(String[] values) {
        ArrayNode array = MAPPER.createArrayNode();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static boolean isNull(JsonNode node) {
        return node == null || node.isNull();
    }

    private static String text(JsonNode node, String field) {
        return textOrNull(node == null ? null : node.get(field));
    }

    private static String textOf(JsonNode node, String field) {
        return text(node, field);
    }

    private static String textOrNull(JsonNode value) {
        return (value == null || value.isNull() || value.isContainer()) ? null : value.asString();
    }

    private static int intOr(JsonNode value, int fallback) {
        return (value == null || !value.isNumber()) ? fallback : value.asInt();
    }

    private static long longOr(JsonNode value, long fallback) {
        return (value == null || !value.isNumber()) ? fallback : value.asLong();
    }
}
