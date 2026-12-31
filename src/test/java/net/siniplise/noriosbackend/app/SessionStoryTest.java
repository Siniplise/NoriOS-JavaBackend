package net.siniplise.noriosbackend.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.script.ScriptTable;
import net.siniplise.noriosbackend.speech.SpeechQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 剧情钩子的三段接线，对应 `docs/WaitingTest.md` §G 里靠单测兜底的部分：
 *
 * <ul>
 *   <li><b>G1 coldopen</b>：`session.ready` → `boot.completed` 按官方顺序到，
 *       `s1_desktop` 在 1200ms 延迟后开口（不是立刻）。</li>
 *   <li><b>G2 一次性 beat</b>：`boot.completed` 视作新一局 ⇒ 台词可重说；
 *       冷却窗口内的连发**不**重开闸门（否则页面重连会把冷开场连说两三遍）。</li>
 *   <li><b>G3 after.sentinel</b>：`s7_cult` 挂着等 `arg.cult_truth`，
 *       哨兵没到之前一个字都不说，到了才放行。</li>
 *   <li><b>G5 算力上限</b>：`variables.idle.maxCompute` / 顶层 `idle.maxCompute`
 *       两种形态都要能挖出来，且**只升不降**——回灌旧快照不能让"算力够不够"来回翻。</li>
 * </ul>
 *
 * <p>为什么这些放在 `app` 包：被测的是 {@link SessionRuntime} 的调度
 * （`pendingBeats` / `noteWorldVars` / boot 重置），引擎层的 `resetStory` 语义
 * 已经由 `script.ScriptEngineTest#resetStoryKeepsMemoryMarks` 钉住了，这里不重复。
 */
class SessionStoryTest {

    private static ScriptTable fixture() throws IOException {
        String json = new String(SessionStoryTest.class
                .getResourceAsStream("/script/fixture-beats.json").readAllBytes(), StandardCharsets.UTF_8);
        return ScriptTable.parse(json);
    }

    /** 一帧上行 `client.emitFact`（形状对齐 nori_proxy.js）。 */
    private static String emitFact(String fact) {
        return "{\"type\":\"dispatch\",\"cmd\":{\"type\":\"client.emitFact\",\"factId\":\""
                + fact + "\"}}";
    }

    @Test
    @DisplayName("G1 coldopen：两枚 fact 按官方顺序到，s1_desktop 过 1200ms 才开口")
    void coldOpenSpeaksAfterDelayInOfficialOrder() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test", null, null, fixture(), null);
        try {
            // 官方顺序：先 session.ready（进桌面），再 boot.completed（过场播完）
            runtime.observeUpstreamFrame(emitFact("session.ready"));
            runtime.observeUpstreamFrame(emitFact("boot.completed"));

            assertThat(drainWithin(runtime, 600))
                    .as("1200ms 延迟没到 ⇒ 这句还不能上屏（提前说会抢在过场动画前面）")
                    .isEmpty();

            List<SpeechQueue.Line> lines = drainWithin(runtime, 3000);
            assertThat(lines).extracting(SpeechQueue.Line::text).containsExactly("欢迎回来。");
            assertThat(lines.get(0).qpart()).isZero();
            assertThat(lines.get(0).qof()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G2：boot.completed 视作新一局 ⇒ 一次性 beat 可重说；冷却窗口内连发不重开")
    void bootCompletedResetsOnceBeatsButRespectsCooldown() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test", null, null, fixture(), null);
        try {
            // 第一局：说一次
            runtime.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 3000)).as("第一次开机").hasSize(1);

            // 默认冷却 300000ms 内再发：不重开闸门 ⇒ 一次性 beat 不再说
            runtime.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 1300))
                    .as("冷却窗口内连发的 boot.completed 不该把冷开场再说一遍")
                    .isEmpty();

            // 冷却归零 ⇒ 这才允许"重开一局"（用户报过的 s4_after_d2 不响就是这个闸门没重开）
            runtime.configureScript(true, 0L);
            runtime.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 3000))
                    .as("冷却归零后重开一局，一次性 beat 必须能重说")
                    .hasSize(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G3 after.sentinel：arg.cult_truth 到之前 s7_cult 不出，到了才放行")
    void sentinelHoldsCultLineUntilTruthArrives() throws Exception {
        // 内联台词表：只有这两条，避免动共享 fixture 影响别的测试
        ScriptTable table = ScriptTable.parse("""
                {"beats":[
                  {"id":"s7_cult","when":["cult.unpacked"],"act":3,
                   "after":{"sentinel":"arg.cult_truth"},
                   "lines":["好多深奥的语言和知识。"]},
                  {"id":"coldopen","when":["boot.completed"],"act":1,
                   "after":{"delayMs":1200},
                   "lines":["欢迎回来。"]}
                ]}""");
        SessionRuntime runtime = new SessionRuntime("test", null, null, table, null);
        try {
            runtime.onFact("cult.unpacked").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 900))
                    .as("哨兵 arg.cult_truth 还没到 ⇒ 她不能先说「好多深奥的语言和知识」"
                            + "（否则前后自相矛盾）")
                    .isEmpty();

            runtime.onFact("arg.cult_truth").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 2000))
                    .as("哨兵到达 ⇒ 挂起的 s7_cult 立刻放行")
                    .extracting(SpeechQueue.Line::text)
                    .containsExactly("好多深奥的语言和知识。");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("G5 idle.maxCompute 两种形态都能挖出来，且只升不降")
    void maxComputeOnlyRisesNoMatterWhereItHides() throws Exception {
        SessionRuntime runtime = new SessionRuntime("test", null, null, fixture(), null);
        try {
            assertThat(maxComputeOf(runtime)).as("初始：未知").isEqualTo(-1);

            // 形态 1：variables.idle.maxCompute（世界状态回灌的主形态）
            worldFrame(runtime, "{\"type\":\"probe.world\",\"variables\":{\"idle\":{\"maxCompute\":5}}}");
            assertThat(maxComputeOf(runtime)).isEqualTo(5);

            // 回灌旧快照（更小的值）不能让上限跟着降
            worldFrame(runtime, "{\"type\":\"probe.world\",\"variables\":{\"idle\":{\"maxCompute\":2}}}");
            assertThat(maxComputeOf(runtime))
                    .as("旧快照回灌不能让算力上限下跌（否则「算力够不够」来回翻）")
                    .isEqualTo(5);

            // 形态 2：顶层 idle.maxCompute
            worldFrame(runtime, "{\"type\":\"probe.world\",\"idle\":{\"maxCompute\":9}}");
            assertThat(maxComputeOf(runtime)).isEqualTo(9);

            // 帧里没有这个字段时，不能把它清回未知
            worldFrame(runtime, "{\"type\":\"probe.world\",\"variables\":{\"idle\":{}}}");
            assertThat(maxComputeOf(runtime)).isEqualTo(9);

            // 负数（畸形帧）不能把上限写成 -1/负数
            worldFrame(runtime, "{\"type\":\"probe.world\",\"variables\":{\"idle\":{\"maxCompute\":-3}}}");
            assertThat(maxComputeOf(runtime)).isEqualTo(9);
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("Q72 台词上屏旁路：台词入队时同步叫 chatLineSink，带出文本与 emotion")
    void chatLineSinkReceivesSpokenLines() throws Exception {
        ScriptTable table = ScriptTable.parse("""
                {"beats":[
                  {"id":"two_lines","when":["boot.completed"],"act":1,
                   "emotion":"happy","lines":["欢迎回来。","坐吧。"]}
                ]}""");
        SessionRuntime runtime = new SessionRuntime("test", null, null, table, null);
        List<String> seen = new CopyOnWriteArrayList<>();
        runtime.attachChatLine((text, emotion) -> seen.add(text + "|" + emotion));
        try {
            runtime.onFact("boot.completed").get(5, TimeUnit.SECONDS);
            assertThat(drainWithin(runtime, 3000)).hasSize(2);
            // Q75：气泡逐句上屏——第一句立刻到，第二句要等间隔（默认 2.2s），不会同时出现
            long deadline = System.currentTimeMillis() + 1500;
            while (seen.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(seen).containsExactly("欢迎回来。|happy");
            deadline = System.currentTimeMillis() + 6000;
            while (seen.size() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(seen).containsExactly("欢迎回来。|happy", "坐吧。|happy");
        } finally {
            runtime.close();
        }
    }

    private static void worldFrame(SessionRuntime runtime, String raw) throws Exception {
        runtime.observeFrame(raw).get(5, TimeUnit.SECONDS);
    }

    /**
     * 读私有的 {@code maxCompute}。
     *
     * <p>为什么不给生产代码开 getter：这个字段没有对外的语义（StoryBeats 通过
     * `Facts.maxCompute()` 拿），为测试加宽 API 会把"只升不降"这条不变量变成公开契约。
     * 反射只出现在测试里，字段名改了这个测试会立刻红——这正是想要的。
     */
    private static int maxComputeOf(SessionRuntime runtime) throws Exception {
        var field = SessionRuntime.class.getDeclaredField("maxCompute");
        field.setAccessible(true);
        return field.getInt(runtime);
    }

    private static List<SpeechQueue.Line> drainWithin(SessionRuntime runtime, long budgetMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + budgetMs;
        while (System.currentTimeMillis() < deadline) {
            var lines = runtime.drainLines().get(2, TimeUnit.SECONDS);
            if (!lines.isEmpty()) {
                return lines;
            }
            Thread.sleep(60);
        }
        return List.of();
    }
}
