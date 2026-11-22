package net.siniplise.noriosbackend.arcade.turn;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnReply;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.game.pictionary.PictionaryBoard;
import net.siniplise.noriosbackend.game.pictionary.PictionaryPosition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 你画我猜的回合翻译器，她这一侧的两副面孔都在这里：
 * <ul>
 *   <li><b>她猜</b>（{@code round.roles.guesser == "agent"}）：局面 + 画布 → 请求；回复 → {@code submitGuess}；</li>
 *   <li><b>她画</b>（{@code round.roles.drawer == "agent"}）：只能决定<b>要不要重画</b>；
 *       回复 → {@code noriRedraw}（或什么都不做）。</li>
 * </ul>
 *
 * <h2>她画的时候为什么没有"给笔画"这条命令</h2>
 * 上游只让玩家交笔画：前端 reducer 的原文是 {@code "Only player can submit strokes"}
 * （{@code GameScreen-*.js} 的 {@code submitStrokeBatch}，EXE 里同一句在 {@code 65176100}），
 * 本地 {@code PictionaryEngine#submitStrokeBatch} 同样硬性要求 {@code actor == "player"}。
 * 她那一侧的画是<b>前端</b>的 {@code NoriAutoDrawer} 按 {@code round.drawingId} 从
 * {@code /pictionary/drawings.json} 播放的画稿动画（它挂在 {@code DrawingView} 里，
 * 条件 {@code active && drawer === 'agent' && drawingId}）。
 * 所以后端对她这侧唯一的合法动作就是 {@code noriRedraw} —— 一个"清空画布、从头再播一遍"
 * 的信号（{@code round.noriRedrawEpoch + 1}，前端 effect 依赖里确实带着它）。
 *
 * <h2>三处别猜，要按真实来源来</h2>
 * <ol>
 *   <li><b>roles 在 {@code round} 里</b>：{@code round.roles.guesser == "agent"}
 *       才是她猜。读 {@code gameState.roles} 会永远拿不到（见
 *       {@link PictionaryPosition#from} 的实测注释），表现就是她完全不动。</li>
 *   <li><b>画布在 {@code gameState} 里没有</b>：上游不回传 {@code submitStrokeBatch} 的笔画，
 *       所以生产路径靠调用方把本地 {@link PictionaryBoard} 渲染成 PNG 塞进
 *       {@link TurnContext#image()}。planner 只额外支持一种兜底：state 里若真带了
 *       {@code strokes}/{@code batch}（本地运行时随手存了一份），就自己还原，
 *       与 {@code GameDriverService#askPicture} 构造 board 的做法一致。</li>
 *   <li><b>没画面不猜</b>：空白画面猜出来的必然是瞎猜，这与
 *       {@code GameDriverService} 的 {@code !pos.hasPicture()} 闸门一致。</li>
 * </ol>
 *
 * <p>判定口径对齐 {@code GameDriverService}：{@code sheGuesses && hasPicture}；
 * 另外补一条它由帧流天然保证、而本地 state 需要自己查的条件 ——
 * 局面还在 {@code PLAYING}、本轮仍是 {@code active}（猜对后 {@code status} 变
 * {@code solved}，此时她不该再猜一次）。
 *
 * <p><b>为什么不复用 {@code GameDriverService}</b>：那个类是帧流驱动，还牵着
 * {@code picBusy}/{@code lastPicGuess}/去抖定时器；本地运行时没有上游帧，
 * 这些状态都不存在。这里只借它的翻译层（{@link PictionaryPosition}）。
 */
@Component
public class PictionaryTurnPlanner implements TurnPlanner {

    /** 与 {@code PictionaryEngine.CARTRIDGE_ID} 一致。 */
    public static final String CARTRIDGE_ID = "pictionary";

    private static final String PHASE_PLAYING = "PLAYING";
    private static final String ROUND_ACTIVE = "active";

    /** {@link GameTurnRequest#image()} 要求的形状。 */
    private static final String PNG_DATA_URI_PREFIX = "data:image/png;base64,";

    /** {@code submitGuess.text} 的上限，与 {@code GameDriverService#onPicReply} 一致。 */
    private static final int MAX_GUESS_CHARS = 50;

    private static final String ROLE_AGENT = "agent";

    /** 她画时的合法动作 id（**不是**命令名，映射见 {@link #toCommand}）。 */
    static final String ACTION_REDRAW = "redraw";
    static final String ACTION_WAIT = "wait";

    /**
     * 一轮里最多催几次重画。
     *
     * <p>{@code noriRedraw} 改 state（{@code noriRedrawEpoch + 1}）并带事件 ⇒ 运行时回
     * {@code committed:true}，{@code runAgentTurns} 会接着<b>再问她一次</b>。没有这个上限就是
     * 死循环：每步都重画，前端动画被反复清空重播，玩家永远看不到画完的那一刻。
     * 达到上限后 {@link #plan} 返回空，循环自然退出。
     */
    private static final int MAX_REDRAWS_PER_ROUND = 1;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Override
    public String cartridgeId() {
        return CARTRIDGE_ID;
    }

    @Override
    public Optional<GameTurnRequest> plan(TurnContext ctx) {
        if (ctx == null) {
            return Optional.empty();
        }
        JsonNode gameState = gameStateOf(ctx.state());
        if (gameState == null || !gameState.isObject() || !roundPlayable(gameState)) {
            return Optional.empty();
        }

        // 画者分支在画布之前：她画的时候手里有题目，不需要看图，也不用渲染 PNG。
        JsonNode round = gameState.get("round");
        if (ROLE_AGENT.equals(TurnContext.text(round.path("roles"), "drawer"))) {
            return planRedraw(round, ctx.directive());
        }

        PictionaryBoard board = restoreBoard(ctx.state(), gameState);
        // 先按 state 里的笔画问一遍：它同时决定 sheGuesses 与 observation。
        PictionaryPosition pos = PictionaryPosition.from(gameState, board);
        if (!pos.sheGuesses()) {
            return Optional.empty();
        }

        String image = imageOf(ctx.image(), pos.png());
        if (image == null) {
            // 没有画面：既没有外部 PNG，state 里也还原不出笔迹。
            return Optional.empty();
        }
        if (pos.png() == null) {
            // 图来自 ctx.image，但 state 里没有笔画 ⇒ 上一次 observation 会错误地说
            // "他一笔都没画，别猜"。用一个占位笔迹让 PictionaryPosition 生成
            // "图片附在本条消息里" 的那一版描述；真正发出去的图仍是 ctx.image。
            pos = PictionaryPosition.from(gameState, placeholderBoard());
        }

        GameTurnRequest req = pos.toRequest(ctx.directive());
        if (req == null) {
            return Optional.empty();
        }
        if (!image.equals(req.image())) {
            req = new GameTurnRequest(req.game(), req.observation(), req.directive(),
                    req.legal(), req.maxActions(), req.clueMode(), image);
        }
        return Optional.of(req);
    }

    @Override
    public Optional<ObjectNode> toCommand(JsonNode reply) {
        // parse 已经把 ok!=true / 非对象判成 null —— 与 JS 侧 `if (!j || !j.ok) throw` 同口径。
        GameTurnReply parsed = GameTurnReply.parse(reply, 0L);
        if (parsed == null) {
            return Optional.empty();
        }
        // 猜词的回复一定带答案词（clue.word）；没有它才可能是她画那一侧的动作。
        // toCommand 拿不到 state，这条"有没有答案"就是区分两副面孔的可靠依据。
        if (!hasAnswerWord(parsed)) {
            String action = drawerActionOf(parsed.actions());
            if (action != null) {
                if (!ACTION_REDRAW.equals(action)) {
                    return Optional.empty();   // wait：她明确选择不动
                }
                ObjectNode cmd = MAPPER.createObjectNode();
                cmd.put("type", "noriRedraw");
                return Optional.of(cmd);
            }
        }
        String guess = PictionaryPosition.guessOf(parsed);
        if (guess == null || guess.isBlank()) {
            return Optional.empty();
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "submitGuess");
        cmd.put("text", guess.length() > MAX_GUESS_CHARS ? guess.substring(0, MAX_GUESS_CHARS) : guess);
        return Optional.of(cmd);
    }

    // ── 她画 ──────────────────────────────────────────────────────────

    /**
     * 她当画者的一拍：只在**他刚猜错、且本轮还没重画过**时才给她一次决定权。
     *
     * <p>两个闸门各自挡一种坏结果：
     * <ol>
     *   <li>还没人猜（开局）或他刚猜对 ⇒ 不问她。开局就问一次等于每轮白烧一次推理；
     *       而且这时重画只会把刚开始播放的动画打断。</li>
     *   <li>本轮已重画过（{@code noriRedrawEpoch >= 1}）⇒ 不问她。见
     *       {@link #MAX_REDRAWS_PER_ROUND}：{@code noriRedraw} 是 committed 的，
     *       不设上限会被 {@code runAgentTurns} 连步触发。</li>
     * </ol>
     *
     * <p><b>不提供"跳过这一轮"</b>：{@code skipRound} 对她这个画者虽然合法，但让模型
     * 自己决定放弃题目太容易误伤（他可能只差一个词），跳过一直由玩家按按钮触发。
     */
    private static Optional<GameTurnRequest> planRedraw(JsonNode round, String directive) {
        int epoch = TurnContext.integer(round, "noriRedrawEpoch", 0);
        if (epoch >= MAX_REDRAWS_PER_ROUND) {
            return Optional.empty();
        }
        JsonNode lastGuess = round.get("lastGuess");
        if (lastGuess == null || !lastGuess.isObject() || TurnContext.bool(lastGuess, "correct", true)) {
            return Optional.empty();
        }
        return Optional.of(new GameTurnRequest(
                CARTRIDGE_ID,
                drawerObservation(round, TurnContext.text(lastGuess, "text")),
                directive,
                drawerOptions(),
                1,
                false,     // clueMode 是森林寻宝"给提示词"的模式，这里不是
                null));    // 题目在她手里，不用图
    }

    /** 她画时的局面描述：题目 + 他刚才猜错的那个词，以及"你只能重画"这件事。 */
    private static String drawerObservation(JsonNode round, String wrongGuess) {
        StringBuilder sb = new StringBuilder();
        sb.append("你画我猜：这一轮**你在画**，玩家在猜。\n");
        String word = TurnContext.text(round, "word");
        if (word != null && !word.isBlank()) {
            sb.append("本轮题目：").append(word).append('\n');
        }
        if (wrongGuess != null && !wrongGuess.isBlank()) {
            sb.append("他刚猜的是「").append(wrongGuess).append("」——猜错了。\n");
        }
        sb.append("这一轮的画由前端按画稿自动播给你和他看，你不能改动笔画。\n");
        sb.append("你唯一能决定的是：要不要把这一轮**从头再画一遍**（画布会清空、笔画重新播放）。\n");
        sb.append("他还在盯着看的时候选 ").append(ACTION_WAIT)
                .append("；觉得他没看清、或者画到一半像卡住了才选 ").append(ACTION_REDRAW).append("。");
        return sb.toString();
    }

    /** 她画时的合法动作：重画 / 不动。 */
    private static List<Map<String, Object>> drawerOptions() {
        Map<String, Object> redraw = new LinkedHashMap<>();
        redraw.put("id", ACTION_REDRAW);
        redraw.put("desc", "把这一轮重画一遍：画布清空，笔画从头播放");
        Map<String, Object> wait = new LinkedHashMap<>();
        wait.put("id", ACTION_WAIT);
        wait.put("desc", "先不动，让他继续看现在这张画");
        return List.of(redraw, wait);
    }

    /** 回复里的画者动作：{@code redraw}/{@code wait} 先命中者胜；都不是返回 null（按猜词处理）。 */
    private static String drawerActionOf(List<String> actions) {
        for (String action : actions) {
            if (action == null) {
                continue;
            }
            String id = action.strip();
            if (ACTION_REDRAW.equals(id) || ACTION_WAIT.equals(id)) {
                return id;
            }
        }
        return null;
    }

    /** 回复里有没有答案词（{@code clue.word}）—— 猜词那一侧的标志。 */
    private static boolean hasAnswerWord(GameTurnReply reply) {
        var clue = reply.clueNode();
        if (clue.isEmpty() || !clue.get().isObject()) {
            return false;
        }
        JsonNode word = clue.get().get("word");
        return word != null && !word.isNull() && !word.asString().isBlank();
    }

    // ── 局面 ──────────────────────────────────────────────────────────

    /**
     * 取真正的 {@code gameState}。
     *
     * <p>{@link TurnContext#state()} 在本地运行时里是<b>卡带 state</b>
     * （pictionary 形如 {@code {settings, gameState}}）；测试与老调用方也可能直接给
     * 裸的 gameState。两种都认，别让调用方猜契约。
     */
    private static JsonNode gameStateOf(JsonNode state) {
        if (state == null || !state.isObject()) {
            return null;
        }
        JsonNode nested = state.get("gameState");
        if (nested != null && nested.isObject()) {
            return nested;
        }
        return state;
    }

    /**
     * 这一轮还能不能猜：{@code phase=PLAYING}、{@code round.status=active}。
     *
     * <p>字段缺失时<b>放行</b>（老/简版 state 没有 phase），但值不对一律挡下 ——
     * 尤其是猜对之后 {@code status=solved}，再问一次只会白烧一次推理。
     */
    private static boolean roundPlayable(JsonNode gameState) {
        String phase = TurnContext.text(gameState, "phase");
        if (phase != null && !PHASE_PLAYING.equals(phase)) {
            return false;
        }
        JsonNode round = gameState.get("round");
        if (round == null || !round.isObject()) {
            return false;
        }
        String status = TurnContext.text(round, "status");
        return status == null || ROUND_ACTIVE.equals(status);
    }

    // ── 画布 ──────────────────────────────────────────────────────────

    /**
     * 从 state 里尽力还原笔画。找不到就是空 board（生产路径本来也不该有）。
     *
     * <p>三个可能的位置都看：{@code gameState.strokes}、{@code round.strokes}、
     * 以及卡带 state 顶层的 {@code strokes}；每处既认裸 batch 数组，也认
     * {@code {batch:[...]}}（{@code submitStrokeBatch} 的命令体形状）。
     */
    private static PictionaryBoard restoreBoard(JsonNode state, JsonNode gameState) {
        PictionaryBoard board = new PictionaryBoard();
        addStrokes(board, gameState.get("strokes"));
        JsonNode round = gameState.get("round");
        addStrokes(board, round == null ? null : round.get("strokes"));
        if (state != null && state != gameState) {
            addStrokes(board, state.get("strokes"));
        }
        return board;
    }

    private static void addStrokes(PictionaryBoard board, JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            node = node.get("batch");
        }
        if (node != null && node.isArray()) {
            board.addBatch(node);
        }
    }

    /**
     * 只有 {@code ctx.image} 时用的占位画布：一个点，够让
     * {@link PictionaryPosition} 认为"有画面"。
     *
     * <p>它<b>不会</b>被发出去：{@link #plan} 随后一定用真实 image 覆盖
     * {@link GameTurnRequest#image()}。存在的唯一理由是让 observation 措辞走对分支。
     */
    private static PictionaryBoard placeholderBoard() {
        ArrayNode batch = MAPPER.createArrayNode();
        ObjectNode stroke = batch.addObject();
        stroke.put("color", "#333333");
        stroke.put("width", 4);
        stroke.putArray("points").addObject().put("x", 0.5).put("y", 0.5);
        PictionaryBoard board = new PictionaryBoard();
        board.addBatch(batch);
        return board;
    }

    /** 外部给的 PNG 字节优先；否则用 state 渲染出来的 data URI。 */
    private static String imageOf(byte[] bytes, String rendered) {
        if (bytes != null && bytes.length > 0) {
            return PNG_DATA_URI_PREFIX + Base64.getEncoder().encodeToString(bytes);
        }
        return (rendered == null || rendered.isBlank()) ? null : rendered;
    }
}
