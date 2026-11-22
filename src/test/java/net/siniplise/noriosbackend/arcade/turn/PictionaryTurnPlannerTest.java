package net.siniplise.noriosbackend.arcade.turn;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import net.siniplise.noriosbackend.arcade.CartridgeRuntime;
import net.siniplise.noriosbackend.arcade.cartridge.PictionaryEngine;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 你画我猜回合翻译器：**该不该猜**、**拿什么问**、**猜出来怎么发**。
 *
 * <p>盯住三件容易悄悄坏掉的事：
 * <ul>
 *   <li>方向：{@code roles.guesser} 在 {@code round} 里，读错位置她会永远不动；</li>
 *   <li>画面：没有图的请求等于让她瞎猜，必须挡在 {@code plan} 里；</li>
 *   <li>命令：{@code submitGuess} 的 {@code text} 来自 {@code clue.word} 或 {@code actions}，
 *       形状必须与 {@code PictionaryEngine} 的 switch 认的完全一致。</li>
 * </ul>
 */
class PictionaryTurnPlannerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 不必是真 PNG：planner 只做 base64 包装，真正解码的是上游大脑。 */
    private static final byte[] PNG_BYTES = "fake-png".getBytes(StandardCharsets.UTF_8);

    private final PictionaryTurnPlanner planner = new PictionaryTurnPlanner();

    // ── fixture ───────────────────────────────────────────────────────

    private static JsonNode json(String s) {
        return MAPPER.readTree(s);
    }

    /**
     * 卡带 state，形状与 {@code PictionaryEngine.initialState()} 之后的一致：
     * {@code {settings, gameState:{phase, score, round, history}}}。
     *
     * <p>注意 {@code roles} 在 {@code round} 里 —— 这正是之前读错的地方。
     */
    private static ObjectNode cardState(String guesser, String phase, String roundStatus) {
        ObjectNode state = MAPPER.createObjectNode();
        ObjectNode settings = state.putObject("settings");
        settings.put("sessionDurationMs", 120_000);
        settings.put("inferenceMode", "auto");
        settings.put("locale", "zh");

        ObjectNode game = state.putObject("gameState");
        game.put("phase", phase);
        ObjectNode score = game.putObject("score");
        score.put("solved", 0);
        score.put("skipped", 0);

        ObjectNode round = game.putObject("round");
        round.put("roundId", "round_1");
        round.put("startedAtMs", 1L);
        round.put("word", "鲸鱼");
        round.put("drawingId", "whale");
        // 两个音节 ⇒ 答案两个字（PictionaryPosition 只用 size）
        var pinyin = round.putArray("pinyin");
        pinyin.addArray().add("j").add("ing");
        pinyin.addArray().add("y").add("u");
        ObjectNode roles = round.putObject("roles");
        // 引擎 roles()：drawer 与 guesser 恒互斥（第一位画者恒为玩家，之后每轮互换）
        roles.put("drawer", "agent".equals(guesser) ? "player" : "agent");
        roles.put("guesser", guesser);
        round.put("status", roundStatus);
        round.put("noriRedrawEpoch", 0);

        game.putArray("history");
        return state;
    }

    private static JsonNode reply(String body) {
        return json(body);
    }

    /** 放进 state 的一段笔画（形状同 submitStrokeBatch 的 batch）。 */
    private static ObjectNode strokesBatch() {
        ObjectNode batch = MAPPER.createObjectNode();
        var arr = batch.putArray("batch");
        ObjectNode stroke = arr.addObject();
        stroke.put("color", "#333333");
        stroke.put("width", 8);
        var points = stroke.putArray("points");
        points.addObject().put("x", 0.2).put("y", 0.5);
        points.addObject().put("x", 0.8).put("y", 0.5);
        return batch;
    }

    /**
     * 她画、玩家猜的局面（引擎第 2/4 轮的正常轮换）。
     *
     * @param redrawEpoch 本轮已重画次数；{@code >= 1} 表示这一轮催过了
     * @param lastGuess   引擎写的 {@code round.lastGuess}，{@code null} 表示还没人猜
     */
    private static ObjectNode drawerState(int redrawEpoch, ObjectNode lastGuess) {
        ObjectNode state = cardState("player", "PLAYING", "active");
        ObjectNode round = (ObjectNode) state.get("gameState").get("round");
        round.put("noriRedrawEpoch", redrawEpoch);
        if (lastGuess != null) {
            round.set("lastGuess", lastGuess);
        }
        return state;
    }

    /** 引擎 {@code submitGuess} 落在 {@code round.lastGuess} 上的那一份。 */
    private static ObjectNode lastGuess(String text, boolean correct) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("by", "player");
        node.put("text", text);
        node.put("atMs", 2L);
        node.put("correct", correct);
        return node;
    }

    // ── 该不该问 ───────────────────────────────────────────────────────

    @Test
    @DisplayName("轮到她猜 ⇒ 有请求：game/legal/clueMode 对齐 buildPicGuess，带图")
    void plansWhenSheGuesses() {
        var ctx = TurnContext.of(cardState("agent", "PLAYING", "active"))
                .withDirective("看仔细点")
                .withImage(PNG_BYTES);

        var plan = planner.plan(ctx);

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.game()).isEqualTo("pictionary");
        assertThat(req.observation()).as("必须告诉她在看图猜词").isNotBlank().contains("你画我猜");
        assertThat(req.legalIds()).as("猜词的占位动作").containsExactly("guess");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.clueMode()).as("答案写在 clue.word").isTrue();
        assertThat(req.directive()).as("玩家的话要原样带过去").isEqualTo("看仔细点");
        assertThat(req.image())
                .as("image 必须是 PNG data URI")
                .startsWith("data:image/png;base64,");
    }

    @Test
    @DisplayName("她在画、还没人猜 ⇒ 空：开局直接让前端播画，不问她")
    void emptyWhenSheDrawsAndNobodyGuessedYet() {
        assertThat(planner.plan(TurnContext.of(drawerState(0, null)).withImage(PNG_BYTES))).isEmpty();
    }

    @Test
    @DisplayName("她画、他刚猜错 ⇒ 有请求：legal 只有 redraw/wait，不带图、不是 clueMode")
    void plansRedrawWhenHeGuessedWrong() {
        var ctx = TurnContext.of(drawerState(0, lastGuess("鲨鱼", false)))
                .withDirective("再画清楚点");

        var plan = planner.plan(ctx);

        assertThat(plan).isPresent();
        GameTurnRequest req = plan.get();
        assertThat(req.game()).isEqualTo("pictionary");
        assertThat(req.legalIds()).as("她画时的全部合法动作").containsExactly("redraw", "wait");
        assertThat(req.maxActions()).isEqualTo(1);
        assertThat(req.clueMode()).as("clueMode 是森林寻宝给词用的").isFalse();
        assertThat(req.image()).as("题目在她手里，不用画布").isNull();
        assertThat(req.directive()).isEqualTo("再画清楚点");
        assertThat(req.observation())
                .as("要告诉她题目和他猜错的词")
                .contains("你在画", "鲸鱼", "鲨鱼");
    }

    @Test
    @DisplayName("她画、本轮已重画过 ⇒ 空：noriRedraw 是 committed 的，没有这道闸就会连步重画")
    void emptyWhenSheAlreadyRedrewThisRound() {
        assertThat(planner.plan(TurnContext.of(drawerState(1, lastGuess("鲨鱼", false))))).isEmpty();
        assertThat(planner.plan(TurnContext.of(drawerState(3, lastGuess("鲨鱼", false))))).isEmpty();
    }

    @Test
    @DisplayName("她画、他猜对了 ⇒ 空（status 也已经是 solved）")
    void emptyWhenHeGuessedRightWhileSheDraws() {
        assertThat(planner.plan(TurnContext.of(drawerState(0, lastGuess("鲸鱼", true))))).isEmpty();
        assertThat(planner.plan(TurnContext.of(
                cardState("player", "PLAYING", "solved").deepCopy()))).isEmpty();
    }

    @Test
    @DisplayName("她既不是画者也不是猜者（脏/旁观局面）⇒ 空")
    void emptyWhenSheIsNeither() {
        ObjectNode state = cardState("player", "PLAYING", "active");
        ((ObjectNode) state.get("gameState").get("round").get("roles")).put("drawer", "player");
        assertThat(planner.plan(TurnContext.of(state).withImage(PNG_BYTES))).isEmpty();
    }

    @Test
    @DisplayName("本轮已结束（solved/skipped）⇒ 空，不再白猜一次")
    void emptyWhenRoundNotActive() {
        assertThat(planner.plan(TurnContext.of(cardState("agent", "PLAYING", "solved"))
                .withImage(PNG_BYTES))).isEmpty();
        assertThat(planner.plan(TurnContext.of(cardState("agent", "PLAYING", "skipped"))
                .withImage(PNG_BYTES))).isEmpty();
        assertThat(planner.plan(TurnContext.of(cardState("agent", "RESULTS", "active"))
                .withImage(PNG_BYTES))).isEmpty();
    }

    @Test
    @DisplayName("没有任何画面 ⇒ 空：空白画面猜出来的必然是瞎猜")
    void emptyWithoutPicture() {
        // state 里没有 strokes，ctx 也没有 image
        assertThat(planner.plan(TurnContext.of(cardState("agent", "PLAYING", "active")))).isEmpty();
    }

    @Test
    @DisplayName("state 里带了笔画 ⇒ planner 自己还原画布并渲染出 PNG")
    void rendersImageFromStateStrokes() {
        ObjectNode state = cardState("agent", "PLAYING", "active");
        ((ObjectNode) state.get("gameState").get("round")).set("strokes", strokesBatch().get("batch"));

        var plan = planner.plan(TurnContext.of(state));

        assertThat(plan).isPresent();
        assertThat(plan.get().image())
                .as("由 PictionaryCanvas 渲染成 256×256 PNG 后包成 data URI")
                .startsWith("data:image/png;base64,");
        assertThat(plan.get().observation()).contains("图片附在本条消息里");
    }

    @Test
    @DisplayName("没有 state / 未开局 / 脏 state ⇒ 空（一条脏局面不该触发推理）")
    void toleratesMissingState() {
        assertThat(planner.plan(null)).isEmpty();
        assertThat(planner.plan(TurnContext.of(null))).isEmpty();
        assertThat(planner.plan(TurnContext.of(json("{}")))).isEmpty();
        // 卡带 state 已存在但 gameState:null（开始屏）
        ObjectNode idle = MAPPER.createObjectNode();
        idle.putNull("gameState");
        idle.putObject("settings").put("locale", "zh");
        assertThat(planner.plan(TurnContext.of(idle))).isEmpty();
    }

    // ── 回答 → 命令 ───────────────────────────────────────────────────

    @Test
    @DisplayName("actions=[\"鲸鱼\"] ⇒ submitGuess，text 就是猜的词")
    void toCommandSubmitGuess() {
        var cmd = planner.toCommand(reply("{\"ok\":true,\"game\":\"pictionary\",\"actions\":[\"鲸鱼\"]}"));

        assertThat(cmd).isPresent();
        ObjectNode node = cmd.get();
        assertThat(node.path("type").asString()).isEqualTo("submitGuess");
        assertThat(node.path("text").asString()).isEqualTo("鲸鱼");
    }

    @Test
    @DisplayName("clue.word 优先于 actions；引号/书名号要去掉")
    void toCommandPrefersClueWord() {
        var cmd = planner.toCommand(reply(
                "{\"ok\":true,\"actions\":[\"guess\"],\"clue\":{\"word\":\"「鲸鱼」\"}}"));

        assertThat(cmd).isPresent();
        assertThat(cmd.get().path("text").asString()).isEqualTo("鲸鱼");
    }

    @Test
    @DisplayName("画者回复 actions=[\"redraw\"] ⇒ noriRedraw（引擎 switch 认的那个 type，且只带 type）")
    void toCommandRedraw() {
        var cmd = planner.toCommand(reply(
                "{\"ok\":true,\"actions\":[\"redraw\"],\"lines\":[\"我重画一遍。\"]}"));

        assertThat(cmd).isPresent();
        ObjectNode node = cmd.get();
        assertThat(node.path("type").asString()).isEqualTo("noriRedraw");
        assertThat(node.size()).as("别塞引擎不认的字段").isEqualTo(1);
    }

    @Test
    @DisplayName("画者回复 actions=[\"wait\"] ⇒ 空：她明确选择不动")
    void toCommandWaitDoesNothing() {
        assertThat(planner.toCommand(reply("{\"ok\":true,\"actions\":[\"wait\"]}"))).isEmpty();
        assertThat(planner.toCommand(reply("{\"ok\":true,\"actions\":[\"wait\",\"redraw\"]}")))
                .as("先命中者胜：wait 在前就不动").isEmpty();
    }

    @Test
    @DisplayName("没有可执行动作 / ok 非 true / 只有占位 id ⇒ 空")
    void emptyWhenNothingExecutable() {
        assertThat(planner.toCommand(reply("{\"ok\":true,\"actions\":[]}"))).as("空数组").isEmpty();
        assertThat(planner.toCommand(reply("{\"ok\":true,\"actions\":[\"guess\"]}")))
                .as("只有 legal 占位 id，不是答案").isEmpty();
        assertThat(planner.toCommand(reply("{\"ok\":false,\"actions\":[\"鲸鱼\"]}")))
                .as("ok=false").isEmpty();
        assertThat(planner.toCommand(reply("{\"actions\":[\"鲸鱼\"]}")))
                .as("缺 ok 当失败").isEmpty();
        assertThat(planner.toCommand(null)).isEmpty();
        assertThat(planner.toCommand(json("\"not-an-object\""))).isEmpty();
    }

    @Test
    @DisplayName("过长的猜测截到 50 字（上游只认这么长）")
    void truncatesLongGuess() {
        String longWord = "鲸".repeat(80);
        var cmd = planner.toCommand(reply(
                "{\"ok\":true,\"actions\":[\"" + longWord + "\"]}"));

        assertThat(cmd).isPresent();
        assertThat(cmd.get().path("text").asString()).hasSize(50);
    }

    // ── 命令形状 ↔ 引擎 ───────────────────────────────────────────────

    private static ObjectNode cmd(String type) {
        ObjectNode c = MAPPER.createObjectNode();
        c.put("type", type);
        return c;
    }

    @Test
    @DisplayName("端到端：她画的一拍 → noriRedraw → 引擎接受（committed、epoch+1），再问就空")
    void redrawIsAcceptedByEngineAndStopsAfterOneStep() {
        CartridgeRuntime runtime = CartridgeRuntime.of(new PictionaryEngine());
        runtime.dispatch("player", cmd("startSession"));
        // 第 1 轮她是猜方（引擎：第一位画者恒为玩家）；跳过它，第 2 轮才是她画
        runtime.dispatch("player", cmd("skipRound"));
        runtime.dispatch("player", cmd("startNextRound"));
        assertThat(runtime.state().path("gameState").path("round").path("roles").path("drawer").asString())
                .as("第 2 轮 role 互换 ⇒ 她是画者").isEqualTo("agent");

        // 玩家猜错一次；用拉丁字母保证 zh 的"子串包含"判定必然不命中
        ObjectNode guess = cmd("submitGuess");
        guess.put("text", "abc");
        assertThat(runtime.dispatch("player", guess).result().path("correct").asBoolean()).isFalse();

        assertThat(planner.plan(TurnContext.of(runtime.state())))
                .as("他猜错了 ⇒ 轮到她决定要不要重画").isPresent();

        var command = planner.toCommand(reply("{\"ok\":true,\"actions\":[\"redraw\"]}"));
        assertThat(command).isPresent();

        CartridgeRuntime.Commit commit = runtime.dispatch("agent", command.get());
        assertThat(commit.committed()).as("noriRedraw 改 state 且有事件").isTrue();
        assertThat(commit.result().path("epoch").asInt()).isEqualTo(1);
        assertThat(runtime.state().path("gameState").path("round").path("noriRedrawEpoch").asInt())
                .as("state 真的进了 epoch").isEqualTo(1);

        assertThat(planner.plan(TurnContext.of(runtime.state())))
                .as("本轮已重画 ⇒ 不再问她，runAgentTurns 的连步循环在这一步退出")
                .isEmpty();
    }

    // ── 注册 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("cartridgeId=pictionary，能被 registry 找到")
    void registeredUnderPictionary() {
        assertThat(planner.cartridgeId()).isEqualTo("pictionary");
        var registry = new TurnPlannerRegistry(java.util.List.of(planner));
        assertThat(registry.find("pictionary")).containsSame(planner);
        assertThat(registry.find("chess")).isEmpty();
    }
}
