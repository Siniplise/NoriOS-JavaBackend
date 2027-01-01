package net.siniplise.noriosbackend.arcade.cartridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Random;
import net.siniplise.noriosbackend.arcade.CartridgeRuntime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link PictionaryEngine} 的规则级验收。
 *
 * <h2>对齐哪份实现</h2>
 * <ul>
 *   <li>{@code golden/20261030-174825/ws.jsonl} 的 v1–v14：state 键名、事件形状、
 *       settings 合并、history 里带 {@code drawingId}、submitStrokeBatch 回 {@code committed:false}。</li>
 *   <li>前端 bundle {@code GameScreen-*.js} 的 reducer：拒绝文案、roles 轮换、超时结算、
 *       zh 的"子串包含"判定。</li>
 * </ul>
 *
 * <p>随机源注入固定种子：选词结果不影响断言（测试从 state 里读回 {@code round.word} 再猜），
 * 但固定种子让失败可复现。
 */
class PictionaryEngineTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final long T0 = 1_793_383_231_362L;

    private final PictionaryEngine engine = new PictionaryEngine(() -> T0, new Random(20261122));

    // ── 小工具 ────────────────────────────────────────────────

    private static ObjectNode cmd(String type) {
        ObjectNode c = MAPPER.createObjectNode();
        c.put("type", type);
        return c;
    }

    private static ObjectNode cmd(String type, long atMs) {
        ObjectNode c = cmd(type);
        c.put("atMs", atMs);
        return c;
    }

    private static ObjectNode guess(long atMs, String text) {
        ObjectNode c = cmd("submitGuess", atMs);
        c.put("text", text);
        return c;
    }

    private CartridgeEngine.ApplyResult start(long atMs, Long sessionDurationMs, String locale) {
        ObjectNode c = cmd("startSession", atMs);
        ObjectNode settings = c.putObject("settings");
        if (sessionDurationMs != null) {
            settings.put("sessionDurationMs", sessionDurationMs);
        }
        if (locale != null) {
            settings.put("locale", locale);
        }
        return engine.reduce(engine.initialState(), "player", c);
    }

    private static ObjectNode gameOf(JsonNode state) {
        return (ObjectNode) state.get("gameState");
    }

    private static ObjectNode roundOf(JsonNode state) {
        return (ObjectNode) gameOf(state).get("round");
    }

    private static String wordOf(JsonNode state) {
        return roundOf(state).path("word").asString("");
    }

    private static ArrayNode historyOf(JsonNode state) {
        return (ArrayNode) gameOf(state).get("history");
    }

    // ── 初始状态 / 挂载形状 ───────────────────────────────────

    @Test
    @DisplayName("initialState 与 LocalArcadeWebSocket.pictionaryIdle() 的同形：settings 三键 + gameState:null")
    void initialStateMatchesPictionaryIdle() {
        ObjectNode state = engine.initialState();

        assertThat(state.size()).isEqualTo(2);
        assertThat(state.has("gameState")).isTrue();
        assertThat(state.get("gameState").isNull()).isTrue();
        assertThat(state.path("settings").path("sessionDurationMs").asLong()).isEqualTo(180_000L);
        assertThat(state.path("settings").path("inferenceMode").asString()).isEqualTo("fast");
        assertThat(state.path("settings").path("locale").asString()).isEqualTo("zh-CN");
    }

    @Test
    @DisplayName("挂载走 CartridgeRuntime.of(engine)：给的 state 就是 initialState，版本从 0 起")
    void mountUsesEngineInitialState() {
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        assertThat(runtime.state()).isEqualTo(engine.initialState());
        assertThat(runtime.headVersion()).isZero();
        assertThat(runtime.headVersion()).isEqualTo(runtime.visibleVersion());
    }

    // ── startSession ──────────────────────────────────────────

    @Test
    @DisplayName("startSession：state/events/result 与 golden v1 同形，settings 被 cmd 覆盖")
    void startSessionShape() {
        CartridgeEngine.ApplyResult r = start(T0, 120_000L, "zh-CN");
        ObjectNode game = gameOf(r.state());
        ObjectNode round = roundOf(r.state());
        String roundId = round.path("roundId").asString("");

        assertThat(game.path("phase").asString()).isEqualTo("PLAYING");
        assertThat(game.path("score").path("solved").asInt()).isZero();
        assertThat(game.path("score").path("skipped").asInt()).isZero();
        assertThat(game.path("history").isArray()).isTrue();
        assertThat(game.path("history")).isEmpty();

        assertThat(roundId).startsWith("round_" + T0 + "_");
        assertThat(roundId).hasSize("round_".length() + 13 + 1 + 6);
        assertThat(round.path("startedAtMs").asLong()).isEqualTo(T0);
        assertThat(round.path("word").asString()).isNotBlank();
        assertThat(round.path("drawingId").asString()).isNotBlank();
        assertThat(round.path("pinyin").isArray()).isTrue();
        assertThat(round.path("pinyin")).isNotEmpty();
        assertThat(round.path("synonyms").isArray()).isTrue();
        assertThat(round.path("roles").path("drawer").asString()).isEqualTo("player");
        assertThat(round.path("roles").path("guesser").asString()).isEqualTo("agent");
        assertThat(round.path("status").asString()).isEqualTo("active");
        assertThat(round.path("noriRedrawEpoch").asInt()).isZero();
        assertThat(round.has("lastGuess")).isFalse();

        assertThat(r.state().path("settings").path("sessionDurationMs").asLong()).isEqualTo(120_000L);
        assertThat(r.state().path("settings").path("inferenceMode").asString()).isEqualTo("fast");
        assertThat(r.state().path("settings").path("locale").asString()).isEqualTo("zh-CN");

        assertThat(r.events()).hasSize(2);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("session_started");
        ObjectNode roundStarted = (ObjectNode) r.events().get(1);
        assertThat(roundStarted.path("type").asString()).isEqualTo("round_started");
        assertThat(roundStarted.path("roundId").asString()).isEqualTo(roundId);
        assertThat(roundStarted.path("drawingId").asString())
                .isEqualTo(round.path("drawingId").asString());
        assertThat(roundStarted.path("roles").path("drawer").asString()).isEqualTo("player");

        assertThat(r.result().path("success").asBoolean()).isTrue();
        assertThat(r.result().path("roundId").asString()).isEqualTo(roundId);
    }

    @Test
    @DisplayName("startSession 二次进入：\"Session already in progress\"")
    void startSessionTwiceRejected() {
        ObjectNode state = start(T0, null, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "player", cmd("startSession", T0 + 1)))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Session already in progress");
    }

    @Test
    @DisplayName("startSession 的 cmd 没给 settings 时，保留 idle 的 180s/fast/zh-CN")
    void startSessionKeepsIdleSettings() {
        ObjectNode state = engine.reduce(engine.initialState(), "player", cmd("startSession", T0)).state();
        assertThat(state.path("settings").path("sessionDurationMs").asLong()).isEqualTo(180_000L);
        assertThat(state.path("settings").path("locale").asString()).isEqualTo("zh-CN");
    }

    // ── submitGuess ───────────────────────────────────────────

    @Test
    @DisplayName("错猜：只写 lastGuess，score/status 不动，事件只有 guess_submitted")
    void wrongGuessKeepsRoundActive() {
        ObjectNode state = start(T0, 120_000L, null).state();
        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 500, "问号"));
        ObjectNode round = roundOf(r.state());

        assertThat(round.path("status").asString()).isEqualTo("active");
        assertThat(round.path("lastGuess").path("by").asString()).isEqualTo("agent");
        assertThat(round.path("lastGuess").path("text").asString()).isEqualTo("问号");
        assertThat(round.path("lastGuess").path("correct").asBoolean()).isFalse();
        assertThat(gameOf(r.state()).path("score").path("solved").asInt()).isZero();
        assertThat(historyOf(r.state())).isEmpty();

        assertThat(r.events()).hasSize(1);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("guess_submitted");
        assertThat(r.events().get(0).path("correct").asBoolean()).isFalse();
        assertThat(r.result().path("correct").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("猜中：status=solved、solvedAtMs、history 带 drawingId/elapsedMs、两条事件")
    void correctGuessSolvesRound() {
        ObjectNode state = start(T0, 120_000L, null).state();
        String word = wordOf(state);
        long atMs = T0 + 11_652;

        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(atMs, word));
        ObjectNode round = roundOf(r.state());

        assertThat(round.path("status").asString()).isEqualTo("solved");
        assertThat(round.path("solvedAtMs").asLong()).isEqualTo(atMs);
        assertThat(gameOf(r.state()).path("score").path("solved").asInt()).isEqualTo(1);
        assertThat(historyOf(r.state())).hasSize(1);

        ObjectNode entry = (ObjectNode) historyOf(r.state()).get(0);
        assertThat(entry.path("word").asString()).isEqualTo(word);
        assertThat(entry.path("drawingId").asString()).isEqualTo(round.path("drawingId").asString());
        assertThat(entry.path("elapsedMs").asLong()).isEqualTo(11_652L);
        assertThat(entry.path("outcome").asString()).isEqualTo("solved");
        assertThat(entry.path("roles").path("guesser").asString()).isEqualTo("agent");

        assertThat(r.events()).hasSize(2);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("guess_submitted");
        ObjectNode solved = (ObjectNode) r.events().get(1);
        assertThat(solved.path("type").asString()).isEqualTo("round_solved");
        assertThat(solved.path("by").asString()).isEqualTo("agent");
        assertThat(solved.path("word").asString()).isEqualTo(word);
        assertThat(solved.path("elapsedMs").asLong()).isEqualTo(11_652L);
    }

    @Test
    @DisplayName("zh 判定是子串包含：\"这是<词>吧\" 也算对（对齐前端 xn 的 includes）")
    void zhGuessIsSubstringBased() {
        ObjectNode state = start(T0, 120_000L, null).state();
        String word = wordOf(state);

        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 10, "这是" + word + "吧"));
        assertThat(roundOf(r.state()).path("status").asString()).isEqualTo("solved");
    }

    @Test
    @DisplayName("zh 判定要先去标点与全角：\"<词>！\" 仍算对")
    void zhGuessNormalizesPunctuationAndWidth() {
        ObjectNode state = start(T0, 120_000L, null).state();
        String word = wordOf(state);

        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 10, " " + word + "！"));
        assertThat(roundOf(r.state()).path("status").asString()).isEqualTo("solved");
    }

    @Test
    @DisplayName("synonym 也算对（前端 e.synonyms.some(...)），且事件里的 roundId 与当前轮一致")
    void synonymGuessSolvesRound() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ObjectNode round = roundOf(state);
        ArrayNode synonyms = (ArrayNode) round.get("synonyms");
        if (synonyms.isEmpty()) {
            return;   // 抽到的词没有同义词：这条用例不适用（别的用例仍覆盖主路径）
        }
        String synonym = synonyms.get(0).asString();

        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 10, synonym));
        assertThat(roundOf(r.state()).path("status").asString()).isEqualTo("solved");
        assertThat(r.events().get(1).path("roundId").asString())
                .isEqualTo(round.path("roundId").asString());
    }

    @Test
    @DisplayName("非猜者的猜测被拒：\"Not the current guesser\"")
    void nonGuesserRejected() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "player", guess(T0 + 10, "随便")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Not the current guesser");
    }

    @Test
    @DisplayName("空猜测被拒：\"Empty guess\"（trim 后为空）")
    void emptyGuessRejected() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "agent", guess(T0 + 10, "   ")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Empty guess");
    }

    @Test
    @DisplayName("已结束的轮次不能再猜：\"Round is not active\"")
    void guessOnFinishedRoundRejected() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ObjectNode solved = engine.reduce(state, "agent", guess(T0 + 10, wordOf(state))).state();
        assertThatThrownBy(() -> engine.reduce(solved, "agent", guess(T0 + 20, "再来")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Round is not active");
    }

    @Test
    @DisplayName("未开局就猜：\"Session is not active\"")
    void guessBeforeStartRejected() {
        assertThatThrownBy(() -> engine.reduce(engine.initialState(), "agent", guess(T0, "问号")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Session is not active");
    }

    // ── startNextRound ────────────────────────────────────────

    @Test
    @DisplayName("换轮：roles 轮换、新词避开当前与历史 drawingId、score/history 保留")
    void startNextRoundSwapsRolesAndAvoidsUsedWords() {
        ObjectNode state = start(T0, 120_000L, null).state();
        String firstWord = wordOf(state);
        String firstDrawing = roundOf(state).path("drawingId").asString();
        ObjectNode solved = engine.reduce(state, "agent", guess(T0 + 10, firstWord)).state();

        CartridgeEngine.ApplyResult r = engine.reduce(solved, "agent", cmd("startNextRound", T0 + 100));
        ObjectNode round = roundOf(r.state());

        assertThat(round.path("roles").path("drawer").asString()).isEqualTo("agent");
        assertThat(round.path("roles").path("guesser").asString()).isEqualTo("player");
        assertThat(round.path("status").asString()).isEqualTo("active");
        assertThat(round.path("drawingId").asString()).isNotEqualTo(firstDrawing);
        assertThat(gameOf(r.state()).path("score").path("solved").asInt()).isEqualTo(1);
        assertThat(historyOf(r.state())).hasSize(1);
        assertThat(r.events()).hasSize(1);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("round_started");
        assertThat(r.result().path("roundId").asString())
                .isEqualTo(round.path("roundId").asString());
    }

    @Test
    @DisplayName("轮次还在进行时不能换轮：\"Round is still active\"")
    void startNextRoundWhileActiveRejected() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "agent", cmd("startNextRound", T0 + 10)))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Round is still active");
    }

    // ── skipRound ─────────────────────────────────────────────

    @Test
    @DisplayName("skipRound：score.skipped+1、status=skipped、history outcome=skipped、lastGuess 保留")
    void skipRoundRecordsSkip() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ObjectNode withGuess = engine.reduce(state, "agent", guess(T0 + 100, "问号")).state();

        CartridgeEngine.ApplyResult r = engine.reduce(withGuess, "player", cmd("skipRound", T0 + 15_319));
        ObjectNode round = roundOf(r.state());

        assertThat(round.path("status").asString()).isEqualTo("skipped");
        assertThat(round.path("lastGuess").path("text").asString()).isEqualTo("问号");
        assertThat(gameOf(r.state()).path("score").path("skipped").asInt()).isEqualTo(1);
        assertThat(historyOf(r.state())).hasSize(1);
        ObjectNode entry = (ObjectNode) historyOf(r.state()).get(0);
        assertThat(entry.path("outcome").asString()).isEqualTo("skipped");
        assertThat(entry.path("elapsedMs").asLong()).isEqualTo(15_319L);
        assertThat(r.events()).hasSize(1);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("round_skipped");
        assertThat(r.events().get(0).path("by").asString()).isEqualTo("player");
        assertThat(r.result().path("success").asBoolean()).isTrue();
    }

    // ── noriRedraw ────────────────────────────────────────────

    @Test
    @DisplayName("noriRedraw：她要真的是画者，epoch+1，事件 nori_redraw")
    void noriRedrawBumpsEpoch() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ObjectNode solved = engine.reduce(state, "agent", guess(T0 + 10, wordOf(state))).state();
        ObjectNode next = engine.reduce(solved, "agent", cmd("startNextRound", T0 + 100)).state();
        // 换轮后 drawer=agent
        assertThat(roundOf(next).path("roles").path("drawer").asString()).isEqualTo("agent");

        CartridgeEngine.ApplyResult r = engine.reduce(next, "agent", cmd("noriRedraw", T0 + 200));
        assertThat(roundOf(r.state()).path("noriRedrawEpoch").asInt()).isEqualTo(1);
        assertThat(r.events()).hasSize(1);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("nori_redraw");
        assertThat(r.events().get(0).path("epoch").asInt()).isEqualTo(1);
        assertThat(r.result().path("epoch").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("noriRedraw：玩家不能重画（\"Only Nori can redraw\"），她不是画者时也不能（\"Nori is not the drawer\"）")
    void noriRedrawRejections() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "player", cmd("noriRedraw", T0 + 1)))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Only Nori can redraw");
        assertThatThrownBy(() -> engine.reduce(state, "agent", cmd("noriRedraw", T0 + 1)))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Nori is not the drawer");
    }

    // ── submitStrokeBatch ─────────────────────────────────────

    @Test
    @DisplayName("submitStrokeBatch：state 不变、events 为空 ⇒ 运行时回 committed:false（golden 同形）")
    void submitStrokeBatchCommitsNothing() {
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        runtime.dispatch("player", cmd("startSession", T0));

        ObjectNode batch = cmd("submitStrokeBatch", T0 + 1);
        batch.putArray("batch");
        CartridgeRuntime.Commit commit = runtime.dispatch("player", batch);

        assertThat(commit.committed()).isFalse();
        assertThat(commit.transition()).isNull();
        assertThat(commit.result().path("success").asBoolean()).isTrue();
        assertThat(runtime.headVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("submitStrokeBatch：她不能替玩家画（\"Only player can submit strokes\"）")
    void submitStrokeBatchActorRejected() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThatThrownBy(() -> engine.reduce(state, "agent", cmd("submitStrokeBatch", T0 + 1)))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("Only player can submit strokes");
    }

    // ── Q74：驱动缺口（由 WS 层补） ──────────────────────────

    @Test
    @DisplayName("Q74：玩家作画轮里她不会自己动 —— 笔画批不进 transition，她的猜词要靠事件通道外部驱动")
    void playerDrawerRoundWaitsForExternalDriver() {
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        runtime.dispatch("player", cmd("startSession", T0));

        ObjectNode batch = cmd("submitStrokeBatch", T0 + 1);
        batch.putArray("batch");
        assertThat(runtime.dispatch("player", batch).committed()).isFalse();

        JsonNode state = runtime.state();
        assertThat(roundOf(state).path("roles").path("drawer").asString()).isEqualTo("player");
        assertThat(roundOf(state).path("roles").path("guesser").asString()).isEqualTo("agent");
        // 轮还在进行、轮到她猜 —— 但引擎不产出任何动作，等 WS 层把图送进她的回合。
        assertThat(roundOf(state).path("status").asString()).isEqualTo("active");
        assertThat(engine.actingIndex(state)).isEqualTo(1);
        assertThat(engine.agentCommand(state)).isNull();
        assertThat(engine.recoveryCommand(state)).isNull();
        assertThat(runtime.headVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("Q74：轮结束后引擎不自动开下一轮 —— actingIndex=-1，startNextRound 得由外部发")
    void finishedRoundNeedsExternalStartNextRound() {
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        runtime.dispatch("player", cmd("startSession", T0));
        assertThat(runtime.dispatch("player", cmd("skipRound", T0 + 2_000)).committed()).isTrue();

        JsonNode state = runtime.state();
        assertThat(roundOf(state).path("status").asString()).isEqualTo("skipped");
        assertThat(gameOf(state).path("phase").asString()).isEqualTo("PLAYING");
        assertThat(engine.actingIndex(state)).isEqualTo(-1);
        assertThat(engine.agentCommand(state)).isNull();
        assertThat(engine.recoveryCommand(state)).isNull();
    }

    // ── forceEndSession / 超时 ────────────────────────────────

    @Test
    @DisplayName("forceEndSession：phase=RESULTS、status=unfinished、history 记 unfinished、session_finished")
    void forceEndSessionFinishesSession() {
        ObjectNode state = start(T0, 120_000L, null).state();
        CartridgeEngine.ApplyResult r = engine.reduce(state, "player", cmd("forceEndSession", T0 + 5_000));

        assertThat(gameOf(r.state()).path("phase").asString()).isEqualTo("RESULTS");
        assertThat(roundOf(r.state()).path("status").asString()).isEqualTo("unfinished");
        assertThat(historyOf(r.state())).hasSize(1);
        assertThat(historyOf(r.state()).get(0).path("outcome").asString()).isEqualTo("unfinished");
        assertThat(historyOf(r.state()).get(0).path("elapsedMs").asLong()).isEqualTo(5_000L);
        assertThat(r.events()).hasSize(1);
        assertThat(r.events().get(0).path("type").asString()).isEqualTo("session_finished");
        assertThat(r.result().path("success").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("forceEndSession 在非 PLAYING 时只回 success:false，不改 state")
    void forceEndSessionWhenNotPlayingReturnsFalse() {
        CartridgeEngine.ApplyResult r = engine.reduce(engine.initialState(), "player", cmd("forceEndSession", T0));
        assertThat(r.result().path("success").asBoolean()).isFalse();
        assertThat(r.state().path("gameState").isNull()).isTrue();
        assertThat(r.events()).isEmpty();
    }

    @Test
    @DisplayName("会话累计时长到点：猜中后顺带转 RESULTS 并多发一条 session_finished")
    void sessionFinishesWhenDurationReached() {
        ObjectNode state = start(T0, 1_000L, null).state();
        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 2_500, wordOf(state)));

        assertThat(gameOf(r.state()).path("phase").asString()).isEqualTo("RESULTS");
        assertThat(r.events()).hasSize(3);
        assertThat(r.events().get(2).path("type").asString()).isEqualTo("session_finished");
    }

    // ── 其它 ──────────────────────────────────────────────────

    @Test
    @DisplayName("未知指令被拒：\"Unknown Pictionary command: ...\"")
    void unknownCommandRejected() {
        assertThatThrownBy(() -> engine.reduce(engine.initialState(), "player", cmd("dance")))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessageContaining("Unknown Pictionary command: dance");
    }

    @Test
    @DisplayName("缺 cmd.type 被拒")
    void missingTypeRejected() {
        assertThatThrownBy(() -> engine.reduce(engine.initialState(), "player", MAPPER.createObjectNode()))
                .isInstanceOf(CartridgeEngine.CommandRejected.class)
                .hasMessage("cmd.type is required");
    }

    @Test
    @DisplayName("actingIndex：未开局 -1；猜者是 player→0、agent→1；RESULTS 后 -1")
    void actingIndexFollowsGuesser() {
        assertThat(engine.actingIndex(engine.initialState())).isEqualTo(-1);

        ObjectNode state = start(T0, 120_000L, null).state();
        assertThat(engine.actingIndex(state)).isEqualTo(1);   // 初始猜者是 agent

        ObjectNode solved = engine.reduce(state, "agent", guess(T0 + 10, wordOf(state))).state();
        assertThat(engine.actingIndex(solved)).isEqualTo(-1); // 轮次结束，没人该动

        ObjectNode next = engine.reduce(solved, "agent", cmd("startNextRound", T0 + 100)).state();
        assertThat(engine.actingIndex(next)).isEqualTo(0);    // 换轮后猜者是 player

        ObjectNode ended = engine.reduce(next, "player", cmd("forceEndSession", T0 + 200)).state();
        assertThat(engine.actingIndex(ended)).isEqualTo(-1);
    }

    @Test
    @DisplayName("她不在没人问的时候乱动：agentCommand/recoveryCommand 给 null")
    void agentCommandsAreNull() {
        ObjectNode state = start(T0, 120_000L, null).state();
        assertThat(engine.agentCommand(state)).isNull();
        assertThat(engine.recoveryCommand(state)).isNull();
    }

    // ── 词库 / 判定细节 ───────────────────────────────────────

    @Test
    @DisplayName("词库：zh/en 各 325 条（345 减去 20 条 removed），带拼音与 drawingId")
    void poolsMatchBundle() {
        assertThat(PictionaryEngine.poolSize("zh-CN")).isEqualTo(325);
        assertThat(PictionaryEngine.poolSize("en")).isEqualTo(325);
        for (PictionaryEngine.Word word : PictionaryEngine.poolFor("zh-CN")) {
            assertThat(word.word()).isNotBlank();
            assertThat(word.drawingId()).isNotBlank();
            assertThat(word.pinyin()).isNotNull();
            assertThat(word.pinyin()).isNotEmpty();
        }
        for (PictionaryEngine.Word word : PictionaryEngine.poolFor("en")) {
            assertThat(word.word()).isEqualTo(word.drawingId());
            assertThat(word.pinyin()).isNull();
        }
    }

    @Test
    @DisplayName("拼音是 [声母, 韵母] 的二元组数组，允许 null 声母（前端数据里就是 null）")
    void pinyinShape() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ArrayNode pinyin = (ArrayNode) roundOf(state).get("pinyin");
        assertThat(pinyin).isNotEmpty();
        for (JsonNode syllable : pinyin) {
            assertThat(syllable.isArray()).isTrue();
            assertThat(syllable).hasSize(2);
            assertThat(syllable.get(1).isNull()).isFalse();
        }
    }

    @Test
    @DisplayName("en 会话：settings.locale=en 时选英文词（word==drawingId）、round 不带 pinyin、The/a 前缀不影响判定")
    void englishSession() {
        ObjectNode state = start(T0, 120_000L, "en").state();
        ObjectNode round = roundOf(state);
        String word = round.path("word").asString("");

        assertThat(state.path("settings").path("locale").asString()).isEqualTo("en");
        assertThat(word).isEqualTo(round.path("drawingId").asString());
        assertThat(round.has("pinyin")).isFalse();

        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent",
                guess(T0 + 10, ("the " + word).toUpperCase()));
        assertThat(roundOf(r.state()).path("status").asString()).isEqualTo("solved");
    }

    @Test
    @DisplayName("normalize：全角转半角、zh 去标点；en 去重音/小写/去 the|a|an")
    void normalizeRules() {
        assertThat(PictionaryEngine.normalize("  龙卷风。， ", "zh-CN")).isEqualTo("龙卷风");
        // 前端 He 先做全角→半角，再去标点；而它的标点字符类里没有 '!'（只有全角 '！'），
        // 所以 "！！" 会先变成 "!!" 再原样留下。这里照抄前端，不"修好"这个细节：
        // 判定是 includes(子串包含)，尾巴上的 !! 不影响命中（见 zhGuessNormalizesPunctuationAndWidth）。
        assertThat(PictionaryEngine.normalize("  龙卷风！！ ", "zh-CN")).isEqualTo("龙卷风!!");
        assertThat(PictionaryEngine.normalize("ＴＯＲＮＡＤＯ", "zh-CN")).isEqualTo("TORNADO");
        assertThat(PictionaryEngine.normalize("  the   Tornado! ", "en")).isEqualTo("tornado");
        assertThat(PictionaryEngine.normalize("Café", "en")).isEqualTo("cafe");
    }

    @Test
    @DisplayName("golden v1 对拍：runtime.dispatch(startSession) 的 patches 先 /gameState 再 /settings")
    void startSessionPatchesMatchGolden() {
        CartridgeRuntime runtime = CartridgeRuntime.of(engine);
        ObjectNode c = cmd("startSession", T0);
        ObjectNode settings = c.putObject("settings");
        settings.put("sessionDurationMs", 120_000L);
        settings.put("locale", "zh-CN");

        CartridgeRuntime.Commit commit = runtime.dispatch("player", c);

        assertThat(commit.committed()).isTrue();
        assertThat(commit.version()).isEqualTo(1);
        ArrayNode patches = (ArrayNode) commit.transition().get("patches");
        assertThat(patches).hasSize(2);
        assertThat(patches.get(0).path("op").asString()).isEqualTo("replace");
        assertThat(patches.get(0).path("path").asString()).isEqualTo("/gameState");
        assertThat(patches.get(1).path("path").asString()).isEqualTo("/settings");

        ArrayNode events = (ArrayNode) commit.transition().get("events");
        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("version").asLong()).isEqualTo(1);
        assertThat(events.get(0).path("index").asInt()).isZero();
        assertThat(events.get(1).path("index").asInt()).isEqualTo(1);
    }

    // ── Q90：已猜词记录与重复判定 ─────────────────────────────

    @Test
    @DisplayName("Q90 错猜记入 round.guesses，isDuplicateGuess 按去空白整串比较")
    void wrongGuessIsRecordedInRoundGuesses() {
        ObjectNode state = start(T0, 120_000L, null).state();
        CartridgeEngine.ApplyResult r = engine.reduce(state, "agent", guess(T0 + 500, "完全不沾边"));

        ObjectNode round = roundOf(r.state());
        assertThat(round.path("guesses")).hasSize(1);
        assertThat(round.path("guesses").get(0).asString()).isEqualTo("完全不沾边");
        assertThat(PictionaryEngine.isDuplicateGuess(r.state(), "完全不沾边")).isTrue();
        assertThat(PictionaryEngine.isDuplicateGuess(r.state(), " 完全不沾边 ")).isTrue();
        assertThat(PictionaryEngine.isDuplicateGuess(r.state(), "月亮")).isFalse();
    }

    @Test
    @DisplayName("Q90 同一轮重复猜词不重复记录，不同词追加")
    void guessesAreDedupedAndAppended() {
        ObjectNode state = start(T0, 120_000L, null).state();
        ObjectNode afterFirst = engine.reduce(state, "agent", guess(T0 + 500, "完全不沾边")).state();
        ObjectNode afterRepeat = engine.reduce(afterFirst, "agent", guess(T0 + 600, "完全不沾边")).state();
        ObjectNode afterSecond = engine.reduce(afterRepeat, "agent", guess(T0 + 700, "另一个词")).state();

        assertThat(roundOf(afterRepeat).path("guesses")).hasSize(1);
        assertThat(roundOf(afterSecond).path("guesses")).hasSize(2);
        assertThat(PictionaryEngine.isDuplicateGuess(afterSecond, "另一个词")).isTrue();
    }

    @Test
    @DisplayName("Q90 换轮后已猜列表清空（新轮同一词可再猜）")
    void guessesResetOnNextRound() {
        ObjectNode state = start(T0, 120_000L, null).state();
        String word = wordOf(state);
        ObjectNode wrong = engine.reduce(state, "agent", guess(T0 + 10, "完全不沾边")).state();
        ObjectNode solved = engine.reduce(wrong, "agent", guess(T0 + 20, word)).state();

        CartridgeEngine.ApplyResult r = engine.reduce(solved, "agent", cmd("startNextRound", T0 + 100));

        assertThat(roundOf(r.state()).path("guesses")).isEmpty();
        assertThat(PictionaryEngine.isDuplicateGuess(r.state(), "完全不沾边")).isFalse();
    }
}
