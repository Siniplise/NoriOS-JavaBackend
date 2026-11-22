package net.siniplise.noriosbackend.arcade.turn;

import java.util.Base64;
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
 * 你画我猜的「猜词」侧翻译器：本地局面 + 画布 → {@code /game-turn} 请求；
 * 回复 → {@code submitGuess}。
 *
 * <p>本轮只管<b>她猜</b>；{@code noriRedraw}（她画）不在这个类的范围内。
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
        String guess = PictionaryPosition.guessOf(parsed);
        if (guess == null || guess.isBlank()) {
            return Optional.empty();
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "submitGuess");
        cmd.put("text", guess.length() > MAX_GUESS_CHARS ? guess.substring(0, MAX_GUESS_CHARS) : guess);
        return Optional.of(cmd);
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
