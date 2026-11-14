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
 *       前端要播「质疑！」+「胜负」+「第 N 局」三段横幅，**实测约 7.8 秒**，
 *       这期间**她绝对不能出手**，而且前端 `activeEffect` 会禁用交互（玩家点不了）。</li>
 * </ol>
 *
 * <p>数值来源分两类：节奏类的来自 `nori_game.js` 的常量；
 * {@link #AFTER_REVEAL_MS} 来自 {@code tools/measure-cake-animation.js} 的**实测**
 * （常量相加会少算一整段横幅，见该字段注释）。
 * 都可用系统属性覆盖，方便真机上调。
 */
public final class Pacer {

    /** 多步动作之间的间隔（JS 的 `AGENT_STEP_MS`，从 1100 调到 2200 才跟得上动画）。 */
    public static final long STEP_MS = longProp("nori.game.stepMs", 2200);

    /**
     * 质疑揭示动画的**总时长**：这期间她不能发任何指令。
     *
     * <h2>★ 这个数是**实测**的，不是从常量算的（2026-11-15 又一次更正）</h2>
     *
     * 之前两版都是拿前端常量相加（1000+3000=4000，取 4400），**少算了一整段**。
     * 用 {@code tools/measure-cake-animation.js} 每 150ms 采样页面文本，实测一条完整质疑：
     * <pre>
     *   6454ms  「质疑！」  出现
     *   9609ms  「失败」    出现   (+3155)
     *  11699ms  「第 3 局」 出现   (+2090)
     *  12101ms  「第 3 局」 消失   (+402)
     *  14232ms  完全干净          (+2131)
     * </pre>
     * ⇒ 「质疑！」到「第 N 局」消失是 <b>5647ms</b>，到画面完全干净是 <b>7778ms</b>。
     *
     * <h2>为什么常量相加会算错</h2>
     * bundle 里只有 {@code PRE_REVEAL_PAUSE 1000} + {@code REVEAL_HOLD 3000}
     * 描述「暂停 + 揭示停留」，**「胜负横幅」和「第 N 局横幅」是另外两段
     * {@code BANNER_DURATION 2000}**，加起来才是真实时长。
     * 拿 4000 去覆盖 7778，中间差着一整段动画。
     *
     * <h2>为什么这个错很难被抓到</h2>
     * 静默结束时大多"轮不到她"（质疑后通常回到玩家格挡/确认），于是看起来一切正常。
     * 只有恰好轮到她的那一次才会抢 —— 而那一枪是**间歇性**的，
     * 日志上还写着"已 发出"，看起来毫无异常。
     * 2026-11-15 的日志就是证据：02:28:45.001 静默 4400ms，49.403 重判，
     * 而那一刻动画还差 3.8 秒才播完。
     *
     * <h2>取值</h2>
     * 取 <b>7800</b>：覆盖到"完全干净"（7778）并留一点余量。
     * 宁可让她慢半秒（看起来像在想），也不能把过渡顶掉（会卡在"Nori 正在想"）。
     *
     * <h2>为什么做成「下限保护」而不是信任配置</h2>
     * 真机上这个值来自 IDEA 的 VM options（{@code -Dnori.game.afterRevealMs=3000} 就是这么来的），
     * 而 3000 比真实动画短得多 ⇒ 一有第二条发送路径就必然抢。
     * 让人去记住"这个数不能小于 7800"不现实（我自己配错过两次），
     * 所以：**配得小就抬到下限并告警，配得大就用配的**。
     * 调大永远是安全的；调小是破坏性的（把前端过渡顶掉，
     * 表现成"卡在 Nori 正在想"，日志上却是"已发出"，极难归因）。
     */
    private static final long REVEAL_TOTAL_MS = 7800;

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
