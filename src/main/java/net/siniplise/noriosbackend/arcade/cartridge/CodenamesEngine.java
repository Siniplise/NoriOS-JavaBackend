package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * tutorial:        null | {step}                    ← 教程脚本；{@link #startGame} mode=tutorial 写入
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
 * <h2>教程脚本</h2>
 * {@code startGame mode=tutorial} 照上游 reducer 的 tutorial 分支开局：固定线索词表 + 固定 key
 * （{@code OAe}）+ agent 先手（{@code starter:B}），state 写 {@code tutorial:{step}}。
 * 之后每一步由 {@link #advanceTutorial} 照上游 {@code WAe} 推进并补 {@code tutorial_step} 事件；
 * 玩家的命令先过 {@link #enforceTutorialGate}（上游 {@code Kw}/{@code jAe} 的同一套文案）；
 * 教程里的 agent 动作由 {@link #agentCommand} 按当前 step 的 scripted move 产出。
 *
 * <h2>与上游的唯一已知差异（不是 bug，是本地边界）</h2>
 * <ul>
 *   <li><b>PRNG 不同</b>：上游用 {@code HV(seed)} 生成洗牌序列，这里用 {@code java.util.Random}。
 *       同 seed 不会得到同一张图。要精确复现上游局面，用 {@code restore}（上游也有这条命令）。</li>
 * </ul>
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

    // ── 教程脚本（照上游 W$ / H$ / OAe / pO / fu，逐项对齐） ─────

    static final String TUTORIAL_START_STEP = "nori_opening_clue";
    static final String TUTORIAL_FREE_PLAY = "free_play";
    static final String TUTORIAL_MOVER_PLAYER = "player";
    static final String TUTORIAL_MOVER_AGENT = "agent";

    /** 脚本一步：id + 该谁动 + 动作种类（guess/freeClue/freeGuessing/clue/loadStage）。 */
    private record TutorialStep(String id, String mover, String kind, String clueKey, int cell,
                                String stage) {
    }

    /** 上游 {@code W$} 的 13 步（格号即 {@code fu} 的 night1/night2/berry/monster/finale）。 */
    private static final List<TutorialStep> TUTORIAL_SCRIPT = List.of(
            new TutorialStep("nori_opening_clue", TUTORIAL_MOVER_AGENT, "clue", "nori_opening", -1, null),
            new TutorialStep("player_first_treasure", TUTORIAL_MOVER_PLAYER, "guess", null, 0, null),
            new TutorialStep("player_second_treasure", TUTORIAL_MOVER_PLAYER, "guess", null, 10, null),
            new TutorialStep("player_berry_lesson", TUTORIAL_MOVER_PLAYER, "guess", null, 17, null),
            new TutorialStep("player_real_clue", TUTORIAL_MOVER_PLAYER, "freeClue", null, -1, null),
            new TutorialStep("nori_real_guessing", TUTORIAL_MOVER_AGENT, "freeGuessing", null, -1, null),
            new TutorialStep("nori_canine_clue", TUTORIAL_MOVER_AGENT, "clue", "nori_second", -1, null),
            new TutorialStep("player_free_guessing", TUTORIAL_MOVER_PLAYER, "freeGuessing", null, -1, null),
            new TutorialStep("load_monster_lesson", TUTORIAL_MOVER_AGENT, "loadStage", null, -1, "monster"),
            new TutorialStep("nori_chime_clue", TUTORIAL_MOVER_AGENT, "clue", "nori_chime", -1, null),
            new TutorialStep("player_monster_touch", TUTORIAL_MOVER_PLAYER, "guess", null, 23, null),
            new TutorialStep("load_sudden_death", TUTORIAL_MOVER_AGENT, "loadStage", null, -1, "sudden_death"),
            new TutorialStep("player_finale_guess", TUTORIAL_MOVER_PLAYER, "guess", null, 12, null));

    /** 步骤顺序（上游 {@code H$.stepOrder}）：13 个脚本步 + 末位 {@code free_play}。 */
    private static final List<String> TUTORIAL_STEPS = tutorialStepOrder();

    /** 重读档时被打回原样的格（上游 {@code fu.finale}）。 */
    private static final int TUTORIAL_FINALE_CELL = 12;

    /** 教程固定牌局（上游 {@code OAe}），A 是玩家侧、B 是她那侧。 */
    private static final String[] TUTORIAL_KEY_A = {
            OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_ASSASSIN, OWNER_AGENT,
            OWNER_AGENT, OWNER_AGENT, OWNER_BYSTANDER, OWNER_AGENT, OWNER_BYSTANDER,
            OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_AGENT, OWNER_BYSTANDER, OWNER_AGENT,
            OWNER_AGENT, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_AGENT,
            OWNER_BYSTANDER, OWNER_AGENT, OWNER_ASSASSIN, OWNER_ASSASSIN, OWNER_BYSTANDER};
    private static final String[] TUTORIAL_KEY_B = {
            OWNER_AGENT, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER,
            OWNER_BYSTANDER, OWNER_AGENT, OWNER_AGENT, OWNER_BYSTANDER, OWNER_AGENT,
            OWNER_AGENT, OWNER_ASSASSIN, OWNER_AGENT, OWNER_AGENT, OWNER_BYSTANDER,
            OWNER_ASSASSIN, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER, OWNER_BYSTANDER,
            OWNER_BYSTANDER, OWNER_AGENT, OWNER_AGENT, OWNER_ASSASSIN, OWNER_BYSTANDER};

    /** 上游 {@code pO.en.board}。 */
    private static final List<String> TUTORIAL_BOARD_EN = List.of(
            "MOON", "RIVER", "ACORN", "SPARROW", "BRIDGE",
            "CASTLE", "HONEY", "WOLF", "LANTERN", "MAPLE",
            "STAR", "MUSHROOM", "BELL", "FOX", "CLOUD",
            "IVY", "COMPASS", "OWL", "PEBBLE", "SNOW",
            "FERN", "MEADOW", "CROW", "EMBER", "SHELL");

    /** 上游 {@code pO.ja.board}。 */
    private static final List<String> TUTORIAL_BOARD_JA = List.of(
            "満月", "小川", "どんぐり", "スズメ", "つり橋",
            "古城", "ハチミツ", "オオカミ", "ランタン", "モミジ",
            "星空", "キノコ", "ベル", "キツネ", "入道雲",
            "ツタ", "コンパス", "フクロウ", "小石", "吹雪",
            "シダ", "草原", "カラス", "残り火", "貝殻");

    /** 上游 {@code pO[locale].clues} 里教程真正用到的那三条。 */
    private static final Map<String, Map<String, String>> TUTORIAL_CLUE_WORDS = Map.of(
            "en", Map.of("nori_opening", "NIGHT", "nori_second", "CANINE", "nori_chime", "CHIME"),
            "zh-CN", Map.of("nori_opening", "黑夜", "nori_second", "犬类", "nori_chime", "钟声"),
            "ja", Map.of("nori_opening", "真夜中", "nori_second", "イヌ科", "nori_chime", "チャイム"));

    /** 线索数字（上游 {@code z$(locale).clues[key].count}）。 */
    private static final Map<String, Integer> TUTORIAL_CLUE_COUNTS = Map.of(
            "nori_opening", 2, "nori_second", 2, "nori_chime", 1);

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
            case "tutorialLoadStage" -> tutorialLoadStage(next, cmd, events, result);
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
            startTutorial(state, cmd, events, result);
            return;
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

    /**
     * 教程开局（上游 startGame reducer 的 tutorial 分支）：固定牌局 {@code OAe} + 对应语种词表，
     * 她的那一侧（B）先给词，{@code tutorial.step} 从 {@code nori_opening_clue} 起步。
     *
     * <p>settings 只留 {@code {tokens:9, wordLocale?}}（不合并旧 settings，上游就这样）；
     * 事件只有一条 {@code game_start}，result 只有 {@code {success:true}}。
     */
    private void startTutorial(ObjectNode state, JsonNode cmd, ArrayNode events, ObjectNode result) {
        JsonNode cmdSettings = cmd == null ? null : cmd.get("settings");
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("tokens", DEFAULT_TOKENS);
        String wordLocale = textOrNull(cmdSettings == null ? null : cmdSettings.get("wordLocale"));
        if (wordLocale != null) {
            settings.put("wordLocale", wordLocale);
        }
        ObjectNode presetKey = MAPPER.createObjectNode();
        presetKey.set(SIDE_A, strings(TUTORIAL_KEY_A));
        presetKey.set(SIDE_B, strings(TUTORIAL_KEY_B));
        ObjectNode game = newGame(DEFAULT_SEED, tutorialWords(normalizeLocale(wordLocale)), presetKey,
                SIDE_B, DEFAULT_TOKENS);
        state.set("gameState", game);
        state.set("settings", settings);
        state.put("counterpartSide", DEFAULT_COUNTERPART_SIDE);
        state.put("agentSide", DEFAULT_AGENT_SIDE);
        ObjectNode tutorial = state.putObject("tutorial");
        tutorial.put("step", TUTORIAL_START_STEP);

        ObjectNode event = events.addObject();
        event.put("type", "game_start");
        event.put("counterpartSide", DEFAULT_COUNTERPART_SIDE);
        result.put("success", true);
    }

    /** 教程门用的原始 cell（非整数给 -1，交给后面的 cellIndex 报错）。 */
    private static int rawCell(JsonNode cmd) {
        JsonNode node = cmd == null ? null : cmd.get("cell");
        return node != null && node.isIntegralNumber() ? node.asInt() : -1;
    }

    /** 重置：上游只允许"没有进行中的局"（活着且非 GAME_OVER）时重置，否则拒。 */
    private void reset(ObjectNode state, ArrayNode events, ObjectNode result) {
        JsonNode game = state.get("gameState");
        boolean live = game != null && game.isObject()
                && !PHASE_GAME_OVER.equals(text(game, "phase"));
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
        enforceTutorialGate(state, actor, "submitClue", -1);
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
        advanceTutorial(state, actor, false, false, events);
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
        enforceTutorialGate(state, actor, "submitGuess", rawCell(cmd));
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
        advanceTutorial(state, actor, turnEnded, PHASE_GAME_OVER.equals(afterPhase), events);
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
        enforceTutorialGate(state, actor, "endTurn", -1);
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
        advanceTutorial(state, actor, true, false, events);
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
     * 回合结算（上游 {@code qE}）：token 用完或双方都给不了词 ⇒ 突然死亡；
     * 否则把给词权交给<b>对方</b>（对方还能给词时），否则原给词方继续——标准规则。
     *
     * <p>★ 参数是<b>刚结束回合的给词方</b>（{@code whoseTurnToGive}），不是猜测方。
     * 上游 {@code qE} 里 {@code e = whoseTurnToGive}、{@code n = other(e)}，
     * {@code whoseTurnToGive = canGive(n) ? n : e}；两端必须同一向，否则回合交接反了，
     * 下一回合的给词方对不上（教程第 4→5 步、第 6→7 步就会卡住）。
     */
    static void settle(ObjectNode game, String giver) {
        int tokens = intOr(game.get("tokensRemaining"), 0);
        if (tokens == 0 && !allAgentsSolved(game)) {
            game.put("phase", PHASE_SUDDEN_DEATH);
            return;
        }
        boolean giverCan = canGiveClues(game, giver);
        String next = other(giver);
        boolean nextCan = canGiveClues(game, next);
        if (!giverCan && !nextCan) {
            game.put("phase", PHASE_SUDDEN_DEATH);
            return;
        }
        game.put("whoseTurnToGive", nextCan ? next : giver);
    }

    /** 收一条回合（写 endedBy + 扣机会），再 {@link #settle} 交接给词权。 */
    private static void settleTurnEnd(ObjectNode game, ObjectNode turn, String endedBy) {
        turn.put("endedBy", endedBy);
        int tokens = intOr(game.get("tokensRemaining"), 0);
        if (tokens > 0) {
            game.put("tokensRemaining", tokens - 1);
        }
        String clueGiver = text(turn, "clueGiver");
        settle(game, clueGiver == null ? SIDE_A : clueGiver);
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

    // ── 教程脚本 ──────────────────────────────────────────────

    private static List<String> tutorialStepOrder() {
        List<String> ids = new ArrayList<>();
        for (TutorialStep step : TUTORIAL_SCRIPT) {
            ids.add(step.id());
        }
        ids.add(TUTORIAL_FREE_PLAY);
        return Collections.unmodifiableList(ids);
    }

    /** 按 id 找脚本步；{@code free_play} 或未知 id 返回 null（= 不设限/不是脚本步）。 */
    private static TutorialStep tutorialStep(String id) {
        if (id == null || TUTORIAL_FREE_PLAY.equals(id)) {
            return null;
        }
        for (TutorialStep candidate : TUTORIAL_SCRIPT) {
            if (candidate.id().equals(id)) {
                return candidate;
            }
        }
        return null;
    }

    /** 上游 {@code Ia}：归一化 wordLocale（falsy→en，en/zh/ja 前缀，默认 en）。 */
    static String normalizeLocale(String raw) {
        if (raw == null) {
            return "en";
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return "en";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        switch (lower) {
            case "en", "en-us", "en-gb" -> {
                return "en";
            }
            case "zh", "zh-cn", "zh-hans" -> {
                return "zh-CN";
            }
            case "ja", "ja-jp" -> {
                return "ja";
            }
            default -> {
                // 落到前缀判断
            }
        }
        if (lower.startsWith("zh")) {
            return "zh-CN";
        }
        if (lower.startsWith("ja")) {
            return "ja";
        }
        return "en";
    }

    private static String localeOf(JsonNode state) {
        JsonNode settings = state == null ? null : state.get("settings");
        return normalizeLocale(textOrNull(settings == null ? null : settings.get("wordLocale")));
    }

    private static List<String> tutorialWords(String locale) {
        if ("zh-CN".equals(locale)) {
            return DEFAULT_BOARD;
        }
        if ("ja".equals(locale)) {
            return TUTORIAL_BOARD_JA;
        }
        return TUTORIAL_BOARD_EN;
    }

    private static String tutorialClueWord(String locale, String clueKey) {
        Map<String, String> clues = TUTORIAL_CLUE_WORDS.get(locale);
        if (clues == null) {
            clues = TUTORIAL_CLUE_WORDS.get("en");
        }
        String word = clues == null || clueKey == null ? null : clues.get(clueKey);
        if (word == null) {
            throw new CommandRejected("Unknown tutorial clue: " + clueKey);
        }
        return word;
    }

    private static int tutorialClueCount(String clueKey) {
        Integer count = clueKey == null ? null : TUTORIAL_CLUE_COUNTS.get(clueKey);
        if (count == null) {
            throw new CommandRejected("Unknown tutorial clue: " + clueKey);
        }
        return count;
    }

    /**
     * 教程里玩家命令的门（上游 {@code Kw}/{@code jAe}）：只有脚本要求玩家这一步时放行，
     * 否则抛与上游逐字一致的文案。非教程、非 player 一律放行（她的普通回合不受影响）。
     */
    private static void enforceTutorialGate(ObjectNode state, String actor, String type, int cell) {
        JsonNode tutorial = state.get("tutorial");
        if (tutorial == null || !tutorial.isObject() || !TUTORIAL_MOVER_PLAYER.equals(actor)) {
            return;
        }
        String problem = tutorialGateProblem(text(tutorial, "step"), type, cell);
        if (problem != null) {
            throw new CommandRejected(problem);
        }
    }

    /** 上游 {@code $$}/{@code jAe}：返回 null 表示这步允许，否则是要抛的文案。 */
    static String tutorialGateProblem(String step, String type, int cell) {
        TutorialStep def = tutorialStep(step);
        if (def == null) {
            // free_play（#off）或未知 step：不设限
            return null;
        }
        if (!TUTORIAL_MOVER_PLAYER.equals(def.mover())) {
            return "Tutorial: wait — it is not your move yet.";
        }
        return switch (def.kind()) {
            case "guess" -> {
                if (!"submitGuess".equals(type)) {
                    yield "Tutorial: this step asks you to guess a card.";
                }
                yield cell == def.cell()
                        ? null : "Tutorial: this step asks you to guess the highlighted card.";
            }
            case "freeClue" -> "submitClue".equals(type)
                    ? null : "Tutorial: this step asks you to give a clue of your own.";
            case "freeGuessing" -> ("submitGuess".equals(type) || "endTurn".equals(type))
                    ? null : "Tutorial: this step asks you to guess (or end your turn).";
            default -> "Tutorial: wait — it is not your move yet.";
        };
    }

    /**
     * 照上游 {@code fv}/{@code WAe} 推进 tutorial 并补事件：旧 step 只要不是 {@code free_play}
     * 就发一条 {@code tutorial_step}，即便这一步没推进（不是该动的人）。
     */
    private static void advanceTutorial(ObjectNode state, String mover, boolean turnEnded,
                                        boolean gameOver, ArrayNode events) {
        JsonNode tutorial = state.get("tutorial");
        if (tutorial == null || !tutorial.isObject()) {
            return;
        }
        String step = text(tutorial, "step");
        String next = tutorialNextStep(step, mover, turnEnded, gameOver);
        ((ObjectNode) tutorial).put("step", next);
        if (step != null && !TUTORIAL_FREE_PLAY.equals(step)) {
            ObjectNode event = events.addObject();
            event.put("type", "tutorial_step");
            event.put("step", step);
        }
    }

    /** 上游 {@code WAe(step, mover, flags)}：不满足推进条件就停在原 step。 */
    static String tutorialNextStep(String step, String mover, boolean turnEnded, boolean gameOver) {
        if (step == null || TUTORIAL_FREE_PLAY.equals(step)) {
            return step;
        }
        TutorialStep def = tutorialStep(step);
        if (def == null || !def.mover().equals(mover)) {
            return step;
        }
        if ("freeGuessing".equals(def.kind()) && !turnEnded) {
            return step;
        }
        String next = tutorialStepAfter(step);
        return gameOver ? tutorialResumeStep(next) : next;
    }

    /** 上游 {@code advanceStep}：只看脚本顺序，取下一步 id，末尾即 {@code free_play}。 */
    private static String tutorialStepAfter(String step) {
        int index = TUTORIAL_STEPS.indexOf(step);
        return (index >= 0 && index + 1 < TUTORIAL_STEPS.size())
                ? TUTORIAL_STEPS.get(index + 1) : TUTORIAL_FREE_PLAY;
    }

    /** 上游 {@code zAe}：整局结束/换阶段后，从当前位置往下找第一个 {@code free_play} 或 loadStage 步。 */
    private static String tutorialResumeStep(String step) {
        int index = TUTORIAL_STEPS.indexOf(step);
        if (index < 0) {
            return TUTORIAL_FREE_PLAY;
        }
        for (int i = index; i < TUTORIAL_STEPS.size(); i++) {
            String candidate = TUTORIAL_STEPS.get(i);
            if (TUTORIAL_FREE_PLAY.equals(candidate)) {
                return candidate;
            }
            TutorialStep def = tutorialStep(candidate);
            if (def != null && "loadStage".equals(def.kind())) {
                return candidate;
            }
        }
        return TUTORIAL_FREE_PLAY;
    }

    /** 教程里她当前 step 的命令：clue→固定文案 submitClue；loadStage→tutorialLoadStage；其它→null。 */
    private static JsonNode tutorialAgentCommand(ObjectNode state) {
        JsonNode tutorial = state.get("tutorial");
        if (tutorial == null || !tutorial.isObject()) {
            return null;
        }
        String step = text(tutorial, "step");
        if (TUTORIAL_FREE_PLAY.equals(step)) {
            return null;
        }
        TutorialStep def = tutorialStep(step);
        if (def == null || !TUTORIAL_MOVER_AGENT.equals(def.mover())) {
            return null;
        }
        if ("clue".equals(def.kind())) {
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", "submitClue");
            ObjectNode clue = cmd.putObject("clue");
            clue.put("word", tutorialClueWord(localeOf(state), def.clueKey()));
            clue.put("count", tutorialClueCount(def.clueKey()));
            return cmd;
        }
        if ("loadStage".equals(def.kind())) {
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", "tutorialLoadStage");
            cmd.put("stage", def.stage());
            return cmd;
        }
        return null;
    }

    /** 教程脚本是否正停在一个"该她动"的脚本步上（freeGuessing 要落到普通猜牌逻辑）。 */
    private static boolean tutorialAgentFreeGuessing(ObjectNode state) {
        JsonNode tutorial = state.get("tutorial");
        if (tutorial == null || !tutorial.isObject()) {
            return false;
        }
        TutorialStep def = tutorialStep(text(tutorial, "step"));
        return def != null && TUTORIAL_MOVER_AGENT.equals(def.mover())
                && "freeGuessing".equals(def.kind());
    }

    /** 教程换阶段（上游 reducer 的 {@code tutorialLoadStage}）。 */
    private void tutorialLoadStage(ObjectNode state, JsonNode cmd, ArrayNode events,
                                   ObjectNode result) {
        ObjectNode game = requireGame(state);
        JsonNode tutorial = state.get("tutorial");
        if (tutorial == null || !tutorial.isObject()) {
            throw new CommandRejected("No tutorial running");
        }
        String stage = text(cmd, "stage");
        TutorialStep def = tutorialStep(text(tutorial, "step"));
        if (def == null || !"loadStage".equals(def.kind())
                || stage == null || !stage.equals(def.stage())) {
            throw new CommandRejected("Tutorial: not at the \"" + stage + "\" stage boundary");
        }
        state.set("gameState", loadStage(game, stage, text(state, "agentSide")));
        advanceTutorial(state, TUTORIAL_MOVER_AGENT, false, false, events);
        if ("sudden_death".equals(stage)) {
            ObjectNode event = events.addObject();
            event.put("type", "sudden_death");
        }
        result.put("success", true);
    }

    /**
     * 上游 {@code $Ae}：把牌局换成某个阶段的初态。
     *
     * <p>monster：清掉所有 {@code assassinatedBy}，{@code finale} 格整格重置，回合收到
     * {@code VOLUNTARY_END}，相位回 NORMAL、给词权交给她。
     * sudden_death：{@code finale} 格整格重置；其余格若两侧 key 都不是目标就只清
     * {@code assassinatedBy}，是目标就把 {@code solvedBy} 补齐（缺省归 key 是 AGENT 的那侧），
     * 相位切 SUDDEN_DEATH、机会清零、没有赢家。
     */
    private static ObjectNode loadStage(ObjectNode game, String stage, String agentSide) {
        ObjectNode next = game.deepCopy();
        JsonNode cellsNode = next.get("cells");
        if (!(cellsNode instanceof ArrayNode cells)) {
            return next;
        }
        boolean monster = "monster".equals(stage);
        boolean suddenDeath = "sudden_death".equals(stage);
        if (!monster && !suddenDeath) {
            return next;
        }
        for (int i = 0; i < cells.size(); i++) {
            if (!(cells.get(i) instanceof ObjectNode cell)) {
                continue;
            }
            if (i == TUTORIAL_FINALE_CELL) {
                cell.putNull("solvedBy");
                ArrayNode marks = cell.putArray("bystanderMarks");
                marks.addNull();
                marks.addNull();
                cell.putNull("assassinatedBy");
                continue;
            }
            if (monster) {
                cell.putNull("assassinatedBy");
                continue;
            }
            boolean sideAAgent = OWNER_AGENT.equals(keyAt(next, SIDE_A, i));
            boolean sideBAgent = OWNER_AGENT.equals(keyAt(next, SIDE_B, i));
            if (!sideAAgent && !sideBAgent) {
                cell.putNull("assassinatedBy");
                continue;
            }
            if (isNull(cell.get("solvedBy"))) {
                cell.put("solvedBy", sideBAgent ? SIDE_A : SIDE_B);
            }
            cell.putNull("assassinatedBy");
        }
        closeOpenTurn(next);
        if (monster) {
            next.put("phase", PHASE_NORMAL);
            next.putNull("winner");
            next.put("whoseTurnToGive", SIDE_A.equals(agentSide) ? SIDE_A : SIDE_B);
            return next;
        }
        next.put("phase", PHASE_SUDDEN_DEATH);
        next.putNull("winner");
        next.put("tokensRemaining", 0);
        return next;
    }

    /** 上游 {@code gO}：还开着的最后一回合收成 {@code VOLUNTARY_END}（换阶段/改档时补历史）。 */
    private static void closeOpenTurn(ObjectNode game) {
        ObjectNode turn = lastTurn(game);
        if (turn != null && isNull(turn.get("endedBy"))) {
            turn.put("endedBy", END_VOLUNTARY);
        }
    }

    // ── 本地驱动 ─────────────────────────────────────────────

    /** 她该动时给一条确定性动作；没有外接大脑时靠这个把局面推下去。 */
    @Override
    public JsonNode agentCommand(JsonNode state) {
        // 教程脚本：先按当前 step 出固定动作（固定线索词 / 换阶段），这一步在判 GAME_OVER 之前，
        // 因为 load_sudden_death 时牌局已经是 GAME_OVER 了。
        if (state instanceof ObjectNode stateObj) {
            JsonNode tutorialCmd = tutorialAgentCommand(stateObj);
            if (tutorialCmd != null) {
                return tutorialCmd;
            }
        }
        // 教程里不是她该动的步（player 步 / 等玩家）一律不出命令，免得抢跑。
        JsonNode tutorial = state.get("tutorial");
        if (tutorial != null && tutorial.isObject()) {
            String step = text(tutorial, "step");
            if (!TUTORIAL_FREE_PLAY.equals(step)) {
                TutorialStep def = tutorialStep(step);
                if (def == null || !TUTORIAL_MOVER_AGENT.equals(def.mover())
                        || !"freeGuessing".equals(def.kind())) {
                    return null;
                }
            }
        }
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

    /**
     * Q89：她（llm 模式）给的提示词被 {@link #validateClue} 判非法时的兜底替换。
     *
     * <p>旧 Node 实测踩过：她把棋盘上的词（甚至自己要猜的目标词）当提示词，
     * 引擎拒绝后这一轮的提示词就没了（nori_game.js:502-516 会换 fallbackClueWord）。
     * 这里返回一条合法的 submitClue；返回 null 表示无需替换
     * （不是 submitClue / 提示词合法 / 没有可用兜底词）。
     */
    public JsonNode repairClueCommand(JsonNode state, JsonNode command) {
        ObjectNode game = gameOf(state);
        if (game == null || command == null) {
            return null;
        }
        JsonNode clue = clueNode(command);
        if (clue == null) {
            return null;
        }
        String word = text(clue, "word");
        if (word == null || validateClue(word, game) == null) {
            return null;
        }
        String fallback = safeFallbackClue(game);
        if (fallback == null) {
            return null;
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "submitClue");
        ObjectNode node = cmd.putObject("clue");
        node.put("word", fallback);
        node.put("count", 1);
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
