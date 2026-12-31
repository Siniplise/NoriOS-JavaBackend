package net.siniplise.noriosbackend.arcade;

/**
 * 她的回合节奏闸门（Q74）。
 *
 * <p>为什么需要它（这是旧 driver 踩过的坑，新回合循环重写时丢了）：
 * 大脑回复只要 1 秒左右，如果拿到就立刻发指令，会同时坏两件事：
 * <ol>
 *   <li>观感上的"抢跑"：玩家还在看她上一句台词/看动画，她的下一手已经生效了。</li>
 *   <li>更严重的：指令太密会让前端丢掉过渡——{@code gameState} 已经推进，
 *       界面却停在旧状态，表现成"卡在 Nori 正在想提示"。这个症状极容易误判成
 *       "她卡住了"，实际是发太快。</li>
 * </ol>
 *
 * <p>三个闸门：最短思考时间（{@link #thinkMs}）、多步动作间隔（{@link #STEP_MS}）、
 * 质疑揭示后的静默（{@link #AFTER_REVEAL_MS}）。数值与 2026-12-25 删除的旧
 * {@code game/driver/Pacer.java} 一致，可用系统属性覆盖，方便真机上调。
 */
public final class ArcadePacer {

    /** 多步动作之间的间隔（旧 JS 的 AGENT_STEP_MS，从 1100 调到 2200 才跟得上动画）。 */
    public static final long STEP_MS = longProp("nori.game.stepMs", 2200);

    /**
     * 质疑揭示动画的总时长：这期间她不能发任何指令。
     *
     * <p>前端编排（{@code NormalApp-*}）：banner("challenge") → 等
     * CHALLENGE_PRE_REVEAL_PAUSE 1000 → revealPileCards → 等翻牌 Promise →
     * 等 CHALLENGE_REVEAL_HOLD 3000 → banner(boutEnd)。翻牌 Promise 在牌堆为空时
     * 会被前端早退，只能等 bridge 的 10 秒看门狗，所以静默按客户端最坏情况取
     * 11500ms（1000 + 10000 + 余量）。配小了会把指令推进"前端还没收尾"的中间态。
     */
    private static final long REVEAL_TOTAL_MS = 11_500;

    /** 见 {@link #REVEAL_TOTAL_MS}；小于该值时自动抬到下限（调大永远安全，调小是破坏性的）。 */
    public static final long AFTER_REVEAL_MS = revealMs(System.getProperty("nori.game.afterRevealMs"));

    /**
     * 你画我猜：玩家停笔多久之后她才看图猜（Q74，旧 JS 的 {@code PIC_DEBOUNCE_MS = 700}）。
     *
     * <p>旧 Node 也不是收到 {@code pictionary.revision} 才猜（实测 exe 根本不发该通道），
     * 而是收到上行的 {@code submitStrokeBatch} 就重置这个定时器，停笔了才把画交给大脑。
     */
    public static final long PIC_DEBOUNCE_MS = longProp("nori.game.picDebounceMs", 700);

    /**
     * 你画我猜：一轮结束（{@code round.status} 不再是 {@code active}）到下一轮开始。
     *
     * <p>golden/20261030-174825 里 {@code startNextRound} 是 {@code actor:"agent"} 发的，
     * 距上一轮的结束 transition 320–650ms（ws.jsonl seq 1481→1492、1521→1529）。
     */
    public static final long PIC_NEXT_ROUND_MS = longProp("nori.game.picNextRoundMs", 600);

    private ArcadePacer() {
    }

    /** 各卡带的"最短思考时间"：从轮到她算起的总时长（含大脑本身耗时），不是额外延迟。 */
    public static long thinkMs(String cartridgeId) {
        if (cartridgeId == null) {
            return 0;
        }
        return switch (cartridgeId) {
            // 象棋要"想棋"
            case "chess" -> longProp("nori.game.think.chess", 2600);
            // 蛋糕对决的常规节拍（质疑之后的静默由 AFTER_REVEAL_MS 单独管）
            case "cakeduel" -> longProp("nori.game.think.cakeduel", 1400);
            // 森林寻宝：她在"看提示词、想同族的词"，给一点缓冲
            case "codenames" -> longProp("nori.game.think.codenames", 1600);
            // 你画我猜：由"玩家停笔"触发，已有去抖；再等太久会让互动变迟钝
            case "pictionary" -> longProp("nori.game.think.pictionary", 1200);
            default -> 0;
        };
    }

    /** 还要等多久才该出手：已经够了返回 0。 */
    public static long waitMs(long thinkMs, long elapsed) {
        return Math.max(0, thinkMs - Math.max(0, elapsed));
    }

    /** 解析揭示静默时长并保证不低于动画总时长；抽成静态方法是为了能被测到。 */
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
