package net.siniplise.noriosbackend.game.driver;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.siniplise.noriosbackend.game.GameBrain;
import net.siniplise.noriosbackend.game.GameTurnReply;
import net.siniplise.noriosbackend.gateway.UpstreamChannels;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 蛋糕对决 / 森林寻宝的驱动分支。
 *
 * <p>这两个卡带的"轮到谁"判定跟象棋不一样：
 * <ul>
 *   <li>蛋糕对决看**相位**（而且 block 相位的行动者是被攻击方，不是攻击方）；</li>
 *   <li>森林寻宝看**回合记录**（`history` 最后一条是否结束、给词方是谁）。</li>
 * </ul>
 * 判错的后果是"我们替她发了一个不该她发的动作"，所以这里每条边界都单独钉。
 */
class CakeduelCodenamesDriverTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record Harness(GameDriverService driver, List<String> sent, AtomicInteger asks) {
    }

    private static Harness harness(String actionId) {
        return harnessWithReply("{\"ok\":true,\"actions\":[\"" + actionId + "\"],\"lines\":[\"看我的\"],"
                + "\"emotion\":\"happy\"}");
    }

    /** 用一整段回复 JSON 装配（给词场景要用 {@code clue} 而不是 {@code actions}）。 */
    private static Harness harnessWithReply(String replyJson) {
        List<String> sent = new ArrayList<>();
        AtomicInteger asks = new AtomicInteger();

        UpstreamChannels channels = new UpstreamChannels();
        channels.register(t -> { sent.add(t); return true; });

        GameBrain brain = req -> {
            asks.incrementAndGet();
            GameTurnReply reply = GameTurnReply.parse(MAPPER.readTree(replyJson), 50);
            return Mono.just(reply);
        };

        GameDriverService svc = new GameDriverService(brain,
                new UpstreamChannels.InjectorHolder(channels), Runnable::run);
        svc.setEnabled(true);
        svc.setPacingEnabled(false);   // 单测不等动画节拍
        return new Harness(svc, sent, asks);
    }

    private static String transition(String cart, int version, String gameStateJson) {
        return "{\"type\":\"runtime_transition\",\"cartridgeId\":\"" + cart + "\",\"version\":" + version
                + ",\"transition\":{\"version\":" + version
                + ",\"patches\":[{\"op\":\"replace\",\"path\":\"/gameState\",\"value\":"
                + gameStateJson + "}]}}";
    }

    private static void primeHead(GameDriverService svc, String cart) {
        svc.observe("{\"type\":\"cartridge_mounted\",\"cartridgeId\":\"" + cart + "\","
                + "\"runtimes\":[{\"visibilityFenceId\":\"ui\",\"headVersion\":0}]}");
    }

    // ── 蛋糕对决 ───────────────────────────────────────────────────────

    /** 她（1）的 attack 回合，手牌 soldier/defender/wolfy。 */
    private static final String CAKE_HER_TURN = """
            {"phase":"attack","attackerIndex":1,
             "players":[{"hand":[],"cakes":1},{"hand":[0,3,5],"cakes":2}],
             "cardList":["soldier","archer","wizard","defender","scientist","wolfy"]}
            """;

    @Test
    @DisplayName("★ 蛋糕对决：她的 attack 回合 ⇒ 问一次并发出 play")
    void drivesCake() {
        Harness h = harness("claim:0");
        primeHead(h.driver(), "cakeduel");
        h.driver().observe(transition("cakeduel", 3, CAKE_HER_TURN));

        assertThat(h.asks().get()).isEqualTo(1);
        assertThat(h.sent()).hasSize(1);
        String json = h.sent().get(0);
        assertThat(json).contains("\"cartridgeId\":\"cakeduel\"");
        assertThat(json).contains("\"type\":\"play\"");
        assertThat(json).contains("\"actor\":\"agent\"");
        assertThat(json).contains("\"visibilityFenceId\":\"ui\"");
        assertThat(json).contains("\"expectedHeadVersion\":3");
    }

    @Test
    @DisplayName("★ 蛋糕对决：block 相位若是玩家格挡（攻击方是她）⇒ 不问")
    void notHerBlock() {
        Harness h = harness("claim:0");
        primeHead(h.driver(), "cakeduel");
        // 攻击方 1（她）⇒ block 该 0（玩家）格挡
        h.driver().observe(transition("cakeduel", 4,
                "{\"phase\":\"block\",\"attackerIndex\":1,\"players\":[{\"hand\":[0]},{\"hand\":[3]}]}"));

        assertThat(h.asks().get()).isZero();
        assertThat(h.sent()).isEmpty();
    }

    @Test
    @DisplayName("★ 蛋糕对决：block 相位若攻击方是玩家 ⇒ 轮到她格挡，要问")
    void herBlock() {
        // 注意：claim 后面的下标是**手牌下标**（不是牌表下标）。她这张手牌只有 1 张 ⇒ claim:0
        Harness h = harness("claim:0");   // 用盾兵格挡
        primeHead(h.driver(), "cakeduel");
        h.driver().observe(transition("cakeduel", 5,
                "{\"phase\":\"block\",\"attackerIndex\":0,\"attackingClaim\":{\"claim\":\"soldier\"},"
                        + "\"players\":[{\"hand\":[]},{\"hand\":[3]}],"
                        + "\"cardList\":[\"soldier\",\"archer\",\"wizard\",\"defender\"]}"));

        assertThat(h.asks().get()).isEqualTo(1);
        assertThat(h.sent()).hasSize(1);
        assertThat(h.sent().get(0)).contains("\"type\":\"play\"");
    }

    @Test
    @DisplayName("★★ 蛋糕对决：她思考期间 head 已推进 ⇒ 丢弃过期指令并按最新局面重判")
    void discardsStaleHeadAndRedrives() {
        // 真机 2026-11-15：v=23 轮到她 block（head=23），大脑想了 1.1 秒；
        // 这期间上游推了 v=24（phase=review），head 变 24。
        // 若还拿 head=23 发 ⇒ 上游期望 24，**静默丢弃**（不回 ack、不报错），
        // 现象是"她说了话、日志说已发出，牌面却不动"。
        List<String> sent = new ArrayList<>();
        AtomicInteger asks = new AtomicInteger();
        UpstreamChannels channels = new UpstreamChannels();
        channels.register(t -> { sent.add(t); return true; });

        // 第一次问：在「问她」的那一刻把局面推到她不该动（review），模拟真实竞态。
        GameDriverService[] holder = new GameDriverService[1];
        GameBrain brain = req -> {
            asks.incrementAndGet();
            if (asks.get() == 1) {
                // 反问期间上游推进：review + 玩家（0）行动 ⇒ 她这条动作必须作废
                holder[0].observe(transition("cakeduel", 24,
                        "{\"phase\":\"review\",\"attackerIndex\":0,"
                                + "\"players\":[{\"hand\":[0]},{\"hand\":[3]}],"
                                + "\"cardList\":[\"soldier\",\"archer\",\"wizard\",\"defender\"]}"));
            }
            return Mono.just(GameTurnReply.parse(
                    MAPPER.readTree("{\"ok\":true,\"actions\":[\"claim:0\"],\"lines\":[],\"emotion\":\"neutral\"}"), 50));
        };

        GameDriverService svc = new GameDriverService(brain,
                new UpstreamChannels.InjectorHolder(channels), Runnable::run);
        holder[0] = svc;
        svc.setEnabled(true);
        svc.setPacingEnabled(false);

        svc.observe("{\"type\":\"cartridge_mounted\",\"cartridgeId\":\"cakeduel\","
                + "\"runtimes\":[{\"visibilityFenceId\":\"ui\",\"headVersion\":22}]}");
        svc.observe(transition("cakeduel", 23,
                "{\"phase\":\"block\",\"attackerIndex\":0,"
                        + "\"attackingClaim\":{\"claim\":\"soldier\"},"
                        + "\"players\":[{\"hand\":[0]},{\"hand\":[3]}],"
                        + "\"cardList\":[\"soldier\",\"archer\",\"wizard\",\"defender\"]}"));

        assertThat(asks.get()).as("第一帧要问她").isEqualTo(1);
        assertThat(sent)
                .as("head 已经推进到 24，拿 23 发必然被静默丢弃 ⇒ 一条都不该发")
                .isEmpty();
        assertThat(asks.get()).as("丢弃后要按最新局面重判（review 不轮到她 ⇒ 不会再问）").isEqualTo(1);
    }

    @Test
    @DisplayName("★★ 台词必须在属主线程播（SpeechQueue 是 loop 独占的，跨线程会抛异常并让回合整个失败）")
    void speaksOnLoopThread() {
        // 2026-11-15 真机事故：
        //   为了"别整段哑着"，把 onSpoken 从 loop.run 里挪到外面 ⇒ 它跑在
        //   reactor-http-epoll 线程上 ⇒
        //     java.lang.IllegalStateException: SpeechQueue 只能由属主线程 [nori-loop-main] 访问
        //   异常一路冒到 subscribe 的 error 分支 ⇒ fail() ⇒ **这一回合一条指令都没发**
        //   ⇒ 她永久不动 ⇒ 只能 F5。
        //
        //   所以这条测试钉的是"说话时的线程必须是 loop"，而不是"有没有说话"。
        //   用 Runnable::run 那种同步直跑的装配测不出来 —— 必须自己包一层 loop 记录进出。
        List<String> sent = new ArrayList<>();
        List<Boolean> spokenInLoop = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean inLoop = new java.util.concurrent.atomic.AtomicBoolean(false);

        UpstreamChannels channels = new UpstreamChannels();
        channels.register(t -> { sent.add(t); return true; });
        GameBrain brain = req -> Mono.just(GameTurnReply.parse(
                MAPPER.readTree("{\"ok\":true,\"actions\":[\"claim:0\"],\"lines\":[\"看我的\"],"
                        + "\"emotion\":\"happy\"}"), 50));

        // 模拟真实 loop：进出时置标志，等价于"只有这一条线程有资格碰 SpeechQueue"
        GameDriverService.LoopExecutor loop = task -> {
            inLoop.set(true);
            try {
                task.run();
            } finally {
                inLoop.set(false);
            }
        };
        GameDriverService svc = new GameDriverService(brain,
                new UpstreamChannels.InjectorHolder(channels), loop);
        svc.setEnabled(true);
        svc.setPacingEnabled(false);
        svc.setOnSpoken(r -> spokenInLoop.add(inLoop.get()));

        primeHead(svc, "cakeduel");
        svc.observe(transition("cakeduel", 3, CAKE_HER_TURN));

        assertThat(spokenInLoop).as("她说了话").isNotEmpty();
        assertThat(spokenInLoop).as("★ 每一句都必须在 loop 线程里播")
                .allMatch(Boolean::booleanValue);
        assertThat(sent).as("说话不该影响落子").hasSize(1);
    }

    @Test
    @DisplayName("★★ 问大脑失败后必须主动重试（只清标记会等一个永远不来的'下一帧'）")
    void retriesAfterBrainFailure() {
        // 真机现象：fail() 只清 askedAt 等下一帧，而局面静止时上游根本不推帧
        // ⇒ 她整局不动，玩家只能 F5。所以失败后要自己排一次重试。
        AtomicInteger asks = new AtomicInteger();
        List<String> sent = new ArrayList<>();
        UpstreamChannels channels = new UpstreamChannels();
        channels.register(t -> { sent.add(t); return true; });

        GameBrain brain = req -> {
            int n = asks.incrementAndGet();
            if (n == 1) {
                return Mono.error(new IllegalStateException("模拟瞬时失败"));
            }
            return Mono.just(GameTurnReply.parse(
                    MAPPER.readTree("{\"ok\":true,\"actions\":[\"claim:0\"],\"lines\":[],"
                            + "\"emotion\":\"neutral\"}"), 50));
        };

        GameDriverService svc = new GameDriverService(brain,
                new UpstreamChannels.InjectorHolder(channels), Runnable::run);
        svc.setEnabled(true);
        svc.setPacingEnabled(false);

        primeHead(svc, "cakeduel");
        svc.observe(transition("cakeduel", 3, CAKE_HER_TURN));

        // pacing 关掉 ⇒ scheduleAfter 直接执行 ⇒ 重试是同步发生的，不用 sleep
        assertThat(asks.get()).as("第一次失败后应当自动重问，而不是干等下一帧").isGreaterThanOrEqualTo(2);
        assertThat(sent).as("重试成功后要真的发出指令").isNotEmpty();
    }

    @Test
    @DisplayName("蛋糕对决：bout_end 相位没人该动 ⇒ 不问")
    void cakeBoutEnd() {
        Harness h = harness("pass");
        primeHead(h.driver(), "cakeduel");
        h.driver().observe(transition("cakeduel", 6, "{\"phase\":\"bout_end\",\"attackerIndex\":1}"));
        assertThat(h.asks().get()).isZero();
    }

    // ── 森林寻宝 ───────────────────────────────────────────────────────

    /** 玩家给过提示词、她还没猜完。 */
    private static final String CODEX_HER_TURN = """
            {"board":[{"text":"苹果"},{"text":"月亮"},{"text":"辣椒"}],
             "cells":[{"solvedBy":null},{"solvedBy":null},{"solvedBy":null}],
             "history":[{"clueGiver":"player","clue":{"word":"水果","count":1}}]}
            """;

    @Test
    @DisplayName("★ 森林寻宝：玩家给词（上行抓到）⇒ 发 submitGuess 且自动补 endTurn")
    void drivesCodenames() {
        Harness h = harness("cell:0");
        primeHead(h.driver(), "codenames");
        // 实测：gameState 里没有提示词，必须由会话层从上行 submitClue 抓来喂进去
        h.driver().noteClue("水果", 1);
        h.driver().observe(transition("codenames", 7, CODEX_HER_TURN));

        assertThat(h.asks().get()).isEqualTo(1);
        assertThat(h.sent()).as("一条 submitGuess + 一条 endTurn").hasSize(2);
        assertThat(h.sent().get(0)).contains("\"type\":\"submitGuess\"").contains("\"cell\":0");
        assertThat(h.sent().get(1)).as("猜完必须收手（掐断本地对手连猜）").contains("\"type\":\"endTurn\"");
        assertThat(h.sent().get(0)).contains("\"cartridgeId\":\"codenames\"");
    }

    @Test
    @DisplayName("森林寻宝：没收到提示词 ⇒ 不问（这才是实测的真实开局：history 为空）")
    void codenamesNoClue() {
        Harness h = harness("cell:0");
        primeHead(h.driver(), "codenames");
        h.driver().observe(transition("codenames", 8, CODEX_HER_TURN));

        assertThat(h.asks().get()).as("gameState 里没有提示词，也没从上行抓到 ⇒ 不该驱动").isZero();
    }

    @Test
    @DisplayName("森林寻宝：轮到她给词但 gameState 里没有 key ⇒ 放弃（不是去猜牌）")
    void codenamesClueWithoutKeyMap() {
        Harness h = harness("cell:0");
        primeHead(h.driver(), "codenames");
        h.driver().noteClue("水果", 1);
        h.driver().observe(transition("codenames", 9, """
                {"board":[{"text":"苹果"}],"cells":[{"solvedBy":null}],"history":[],
                 "phase":"NORMAL","whoseTurnToGive":"agent"}
                """));

        assertThat(h.asks().get()).as("没有 key 地图就没法给词，也不该退化成猜牌").isZero();
        assertThat(h.sent()).isEmpty();
    }

    /** 轮到给词、有完整 key 地图：B 侧是她的 AGENT 词（要引他去找的）。 */
    private static final String CODEX_CLUE_TURN = """
            {"board":[{"text":"苹果"},{"text":"月亮"},{"text":"辣椒"},{"text":"螺丝"}],
             "cells":[{"solvedBy":null},{"solvedBy":null},{"solvedBy":null},{"solvedBy":null}],
             "history":[],"phase":"NORMAL","whoseTurnToGive":"agent",
             "key":{"A":["NEUTRAL","AGENT","ASSASSIN","NEUTRAL"],
                    "B":["AGENT","NEUTRAL","NEUTRAL","AGENT"]}}
            """;

    @Test
    @DisplayName("★ 森林寻宝：轮到她给词 + 有 key ⇒ 问一次并发 submitClue（word+count）")
    void codenamesSheGivesClueWithKey() {
        Harness h = harnessWithReply(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"水果\",\"count\":2},"
                        + "\"lines\":[\"提示你们一下\"],\"emotion\":\"happy\"}");
        primeHead(h.driver(), "codenames");
        h.driver().observe(transition("codenames", 20, CODEX_CLUE_TURN));

        assertThat(h.asks().get()).as("轮到她给词，要问大脑").isEqualTo(1);
        assertThat(h.sent()).hasSize(1);
        String json = h.sent().get(0);
        assertThat(json).contains("\"type\":\"submitClue\"");
        assertThat(json).contains("\"word\":\"水果\"").contains("\"count\":2");
        assertThat(json).contains("\"actor\":\"agent\"");
        assertThat(json).contains("\"expectedHeadVersion\":20");
    }

    @Test
    @DisplayName("★ 给词时提示词撞棋盘词 ⇒ 换兜底词发出去（否则引擎静默拒掉整轮）")
    void codenamesClueOnBoardFallsBack() {
        Harness h = harnessWithReply(
                "{\"ok\":true,\"actions\":[\"clue\"],\"clue\":{\"word\":\"苹果\",\"count\":1},"
                        + "\"lines\":[\"嗯\"],\"emotion\":\"neutral\"}");
        primeHead(h.driver(), "codenames");
        h.driver().observe(transition("codenames", 21, CODEX_CLUE_TURN));

        assertThat(h.sent()).hasSize(1);
        String json = h.sent().get(0);
        assertThat(json).as("「苹果」印在棋盘上，必须换掉").doesNotContain("\"word\":\"苹果\"");
        assertThat(json).contains("\"type\":\"submitClue\"");
    }

    @Test
    @DisplayName("给词时她没给 clue 字段 ⇒ 不发（这一轮交给服务端，不硬编一个词）")
    void codenamesNoClueField() {
        Harness h = harnessWithReply("{\"ok\":true,\"actions\":[\"clue\"],\"lines\":[\"嗯\"]}");
        primeHead(h.driver(), "codenames");
        h.driver().observe(transition("codenames", 22, CODEX_CLUE_TURN));

        assertThat(h.asks().get()).isEqualTo(1);
        assertThat(h.sent()).isEmpty();
    }

    @Test
    @DisplayName("★ 同一个提示词只能驱动一次（不能因为局面推进就再猜一遍）")
    void codenamesClueConsumedOnce() {
        Harness h = harness("cell:0");
        primeHead(h.driver(), "codenames");
        h.driver().noteClue("水果", 1);

        h.driver().observe(transition("codenames", 10, CODEX_HER_TURN));
        assertThat(h.asks().get()).isEqualTo(1);

        // 她猜中后上游会推进局面（history 里出现这一轮），不能因此再驱动一次
        h.driver().observe(transition("codenames", 11, """
                {"board":[{"text":"苹果"},{"text":"月亮"}],
                 "cells":[{"solvedBy":"agent"},{"solvedBy":null}],
                 "history":[{"clueGiver":"player","clue":{"word":"水果","count":1}}]}
                """));
        assertThat(h.asks().get()).as("同一个 clue 已经消费掉了").isEqualTo(1);
    }

    @Test
    @DisplayName("森林寻宝：格子全翻完了 ⇒ 不问（没得猜）")
    void codenamesAllSolved() {
        Harness h = harness("cell:0");
        primeHead(h.driver(), "codenames");
        h.driver().noteClue("水果", 1);
        h.driver().observe(transition("codenames", 12, """
                {"board":[{"text":"苹果"}],"cells":[{"solvedBy":"agent"}],
                 "history":[],"phase":"NORMAL"}
                """));
        assertThat(h.asks().get()).isZero();
    }

    @Test
    @DisplayName("四个卡带都能识别：未知卡带（chat/manifold.web）一律不驱动")
    void unknownCartridgeIgnored() {
        Harness h = harness("x");
        h.driver().observe(transition("chat", 1, "{\"any\":1}"));
        h.driver().observe(transition("manifold.web", 1, "{\"facts\":{}}"));
        assertThat(h.asks().get()).isZero();
    }
}
