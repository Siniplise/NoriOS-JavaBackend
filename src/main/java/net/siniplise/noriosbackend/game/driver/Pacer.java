package net.siniplise.noriosbackend.game.driver;

/**
 * 节奏闸门：让她的动作**等演出播完**再发生。
 *
 * <h2>为什么需要它（这是 JS 版踩过的坑，不要重犯）</h2>
 * 大脑回复只要 1 秒左右。如果拿到就立刻发指令，会同时坏两件事：
 * <ol>
 *   <li><b>观感上的"抢跑"</b>：玩家还在看她上一句台词/看动画，她的下一手已经生效了。</li>
 *   <li><b>更严重的：指令太密会让前端丢掉过渡</b> ——
 *       `gameState` 已经推进，界面却停在旧状态，表现成"卡在 Nori 正在想提示"。
 *       这个症状极容易误判成"她卡住了"，实际是我们发太快。</li>
 * </ol>
 *
 * <h2>三个闸门</h2>
 * <ol>
 *   <li><b>最短思考时间</b>（{@link #thinkMs}）：从"轮到她"到"真正出手"至少隔这么久。
 *       象棋 2600 —— 一个正常人也要想这么久，秒回像个机器人。</li>
 *   <li><b>多步动作间隔</b>（{@link #STEP_MS}）：森林寻宝一次会发"翻牌 + 收手"几条指令，
 *       必须一条一条来，否则前端来不及播翻牌动画。</li>
 *   <li><b>质疑揭示后的静默</b>（{@link #AFTER_REVEAL_MS}）：蛋糕对决质疑一次，
 *       前端要播「质疑！」+「胜负」+「第 N 局」三段横幅，并且**用 {@code activeEffect}
 *       禁用手牌**。这个 effect 在某些情况下要等客户端 10 秒看门狗才收尾，
 *       所以静默按"客户端最坏情况"取 <b>11500ms</b>（详见该字段注释）。</li>
 * </ol>
 *
 * <p>数值来源分两类：节奏类的来自 `nori_game.js` 的常量；
 * {@link #AFTER_REVEAL_MS} 来自**实测 + 客户端的看门狗时长**
 * （常量相加会少算，只看横幅又会忽略交互是否恢复，见该字段注释）。
 * 都可用系统属性覆盖，方便真机上调。
 */
public final class Pacer {

    /** 多步动作之间的间隔（JS 的 `AGENT_STEP_MS`，从 1100 调到 2200 才跟得上动画）。 */
    public static final long STEP_MS = longProp("nori.game.stepMs", 2200);

    /**
     * 质疑揭示动画的**总时长**：这期间她不能发任何指令。
     *
     * <h2>为什么是 11500，而不是"动画看起来有多长"</h2>
     *
     * 前端编排（`NormalApp-*.js#playPrePresentEffect`）：
     * <pre>
     *   await banner("challenge")                    // 「质疑！」
     *   await sleep(CHALLENGE_PRE_REVEAL_PAUSE 1000)
     *   revealPileCards(...)
     *   await kNe(effect)                            // ← 等一个 Promise
     *   await sleep(CHALLENGE_REVEAL_HOLD 3000)      // 「失败/胜利」
     *   banner(boutEnd)                              // 「第 N 局」
     * </pre>
     *
     * 那个 Promise 由翻牌组件（`GameScreen` 里的 `or()`）在
     * `(张数-1) * CHALLENGE_FLIP_STAGGER(400) + 220` 之后调 `art()` 来 resolve。
     * <b>但它有一行早退：`if (!e || n === 0) return;` —— 牌堆为空时根本不排这个定时器。</b>
     * 于是没人调 `art()`，只能等 bridge 自带的 10 秒看门狗：
     * <pre>
     *   [ChoreographyBridge] Watchdog: animation timed out after 10000 ms — force-completing
     * </pre>
     * 这句话出现在用户控制台里（2026-11-15 截图 ⇒ 实测，不是推断）。
     *
     * <h2>为什么不能只看横幅时长</h2>
     * 实测横幅从「质疑！」到画面干净是 7778ms，但那是**视觉**结束，不是**交互**结束：
     * 揭示期间 `activeEffect != null`，而 `GameScreen` 用它禁用手牌
     * （`C = l || !s || !v || R || u != null`）。effect 还在时把指令推进去，
     * 等价于在"前端还没收尾"的中间态改局面 —— 表现就是界面停在旧状态、必须 F5。
     *
     * ⇒ 取值 = `PRE_REVEAL_PAUSE(1000) + WATCHDOG(10000)` 再加余量 = <b>11500</b>。
     *
     * <h2>为什么"听起来很长"但体感不差</h2>
     * 这段时间玩家自己也被同一个 `activeEffect` 挡着，本来就点不了牌；
     * 而且台词已经提前播了（见 `onCardReply`：先说话，再等，再落子），不是整段静默。
     *
     * <h2>历史（错了三次，记下来别再退回去）</h2>
     * 3600 → 4400（拿常量 1000+3000 相加，漏了胜负和"第 N 局"两段 BANNER 2000）
     * → 7800（实测横幅 7778，但那只是视觉结束）
     * → <b>11500</b>（覆盖到客户端看门狗 = 交互真正恢复）。
     *
     * <h2>★ 为什么做成「下限保护」而不是信任配置</h2>
     * 真机上这个值来自 IDEA 的 VM options，配过 3000、也配过 4400，两次都不够。
     * 让人去记住"不能小于 11500"不现实（我自己配错过），
     * 所以：**配得小就抬到下限，配得大就用配的**。调大永远安全；调小是破坏性的。
     */
    private static final long REVEAL_TOTAL_MS = 11_500;

    /** 见 {@link #REVEAL_TOTAL_MS}；小于该值时自动抬到下限。 */
    public static final long AFTER_REVEAL_MS = revealMs(System.getProperty("nori.game.afterRevealMs"));

    /**
     * 解析揭示静默时长，并保证不低于动画总时长。
     *
     * <p>抽成静态方法是为了**能被测到**：写成内联 {@code Math.max(...)} 的话，
     * 测试只能复算一遍表达式（等于测了测试自己），
     * 而这个值恰恰是最容易配错、又最难在真机上发现的那种。
     */
    static long revealMs(String raw) {
        if (raw == null || raw.isBlank()) {
            return REVEAL_TOTAL_MS;
        }
        try {
            long n = Long.parseLong(raw.trim());
            return n < REVEAL_TOTAL_MS ? REVEAL_TOTAL_MS : n;
        } catch (NumberFormatException e) {
            return REVEAL_TOTAL_MS;
        }
    }

    private Pacer() {
    }

    /**
     * 各卡带的"最短思考时间"。
     *
     * <p>注意这是**从轮到她算起**的总时长，不是额外延迟——
     * 大脑本身要 1~1.5 秒，所以实际额外等待通常是 {@code thinkMs - 大脑耗时}。
     */
    public static long thinkMs(String cartridgeId) {
        if (cartridgeId == null) {
            return 0;
        }
        return switch (cartridgeId) {
            // 象棋要"想棋"，2600 与 JS 的 CHESS_THINK_MS 一致
            case "chess" -> longProp("nori.game.think.chess", 2600);
            // 蛋糕对决的常规节拍（CHALLENGE 之后的静默由 holdUntil 单独管）
            case "cakeduel" -> longProp("nori.game.think.cakeduel", 1400);
            // 森林寻宝：她在"看提示词、想同族的词"，给一点缓冲
            case "codenames" -> longProp("nori.game.think.codenames", 1600);
            // 你画我猜：由"玩家停笔"触发，已有 700ms 去抖；再等太久会让互动变迟钝
            case "pictionary" -> longProp("nori.game.think.pictionary", 1200);
            default -> 0;
        };
    }

    /**
     * 还要等多久才该出手。
     *
     * @param thinkMs 该卡带的最短思考时间
     * @param elapsed 从"轮到她"到现在已经过去的毫秒（含问大脑的耗时）
     * @return 额外需要等的毫秒；已经够了就返回 0
     */
    public static long waitMs(long thinkMs, long elapsed) {
        return Math.max(0, thinkMs - Math.max(0, elapsed));
    }

    private static long longProp(String key, long fallback) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            long n = Long.parseLong(v.trim());
            return n < 0 ? fallback : n;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
