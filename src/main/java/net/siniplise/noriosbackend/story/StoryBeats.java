package net.siniplise.noriosbackend.story;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 剧情钩子的另一半：**替服务端补发它该发的 fact**（对齐 `nori_proxy.js#BEATS`）。
 *
 * <h2>为什么需要它</h2>
 * 官方服务器用 `system.tick` 按剧情推进事实，本地 exe 没有这个节拍。缺了它，整条主线会卡住：
 * 第一封求助邮件《请帮帮我》永远不解锁、黑化过场永远不触发、act3 的虚空态永远不开。
 *
 * <h2>和"台词钩子"的分工（两者都叫"剧情钩子"，但不是一回事）</h2>
 * <ul>
 *   <li>**本类**：fact A 到了 ⇒ 补发 fact B（B 是服务端本该发的）。只发事实，不发声。</li>
 *   <li>{@code script.ScriptEngine}：fact 到了 ⇒ 说台词。只管说话。</li>
 * </ul>
 * 两者由 {@code SessionRuntime} 串起来：本类产出的 fact 也会被喂进台词引擎，
 * 所以「补发的 fact」同样能触发她说话。
 *
 * <h2>每条 beat 的三个判据（缺一不可）</h2>
 * <ol>
 *   <li>{@code fact} 还没出现过；</li>
 *   <li>{@code guard.ok()} 为真（前置条件，例如"三份 corrupt 文档都读过了"）；</li>
 *   <li>带 {@code src} 时：{@code src} 已入库，且距它入库已过 {@code delayMs}
 *       —— 这个延迟是**贴合官方节奏**，不是随手加的（注释里写了每条的依据）。</li>
 * </ol>
 *
 * <h2>节流</h2>
 * 同一条 fact 8 秒内不重发、累计最多 12 次（与 JS 的 {@code BEAT_TRIES} 一致）。
 * 防的是"上游没回灌成功 ⇒ 下一拍又发一遍"刷屏。
 *
 * <p><b>纯函数 + 显式时钟</b>：{@link #tick} 收一个 now，返回"该发什么"，
 * 由调用方真正去发。这样单测不用起会话、不用等真实时间。
 */
public final class StoryBeats {

    /** 事实集合视图：由调用方提供（会话线程持有的那份）。 */
    public interface Facts {
        boolean has(String fact);

        /** {@code variables.idle.maxCompute}；未知时 -1。与 JS 同语义。 */
        int maxCompute();
    }

    /** 前置条件。 */
    @FunctionalInterface
    public interface Guard {
        boolean ok(Facts facts);
    }

    /**
     * 一条派生规则。
     *
     * @param fact    要补发的事实
     * @param src     触发它的事实；{@code null} 表示只由 {@code guard} 决定（如第一封邮件）
     * @param delayMs 相对 {@code src} 入库时间的延迟
     * @param why     写进日志的原因（排障时这一列最有用）
     */
    public record Beat(String fact, String src, long delayMs, String why, Guard guard) {

        static Beat of(String fact, String src, long delayMs, String why, Guard guard) {
            return new Beat(fact, src, delayMs, why, guard);
        }

        /** 无 src、只靠 guard 的规则。 */
        static Beat when(String fact, String why, Guard guard) {
            return new Beat(fact, null, 0, why, guard);
        }
    }

    /** 外源通道的 5 份材料（省钱喵逐份提交才拿得到）。 */
    public static final List<String> DIRT5 = List.of(
            "dirt.daniel", "dirt.hanyue_ssh", "dirt.futurum_aleph_obs", "dirt.frank", "dirt.maggie");

    /** 三份 corrupt 文档（黑化过场的前置）。 */
    private static final List<String> CORRUPT_DOCS =
            List.of("corrupt.doc1.read", "corrupt.doc2.read", "corrupt.doc3.read");

    /**
     * 规则表。**顺序与 `nori_proxy.js#BEATS` 一致**，方便两边逐条对照。
     *
     * <p>⚠ 改这张表之前先读 `docs/SCRIPT_AND_TTS.md`：每条的延迟都有出处，
     * 不是"随便等一会儿"——等短了会抢在客户端动画之前，等长了玩家会以为卡住。
     */
    public static final List<Beat> TABLE = List.of(
            // 第一封邮件《【安全通告】弗图姆服务端口检测到未授权 AI 实例》：冷开场（session.ready）
            // 后 5 秒到达。此时演出（ColdOpen）还压着通知（At.active=true），通知进 deferred；
            // 演出结束（boot.completed）进入游戏那一刻才 flush，播放 notification_06（用户 m09186/m09202）。
            Beat.of("mail.advisory.unlocked", "session.ready", 5000,
                    "冷开场后 5s ⇒ 第一封邮件《【安全通告】弗图姆服务端口检测到未授权 AI 实例》（通知在演出期间压住，进入游戏后以 notification_06 放出）",
                    f -> f.has("session.ready")),

            // 算力开启（compute.initialized，或 idle.maxCompute ≥ 1）⇒ 第一封求助邮件。
            // 这封是**动作触发**不是定时：没开算力就解锁，邮箱里会躺着不该出现的信（用户 2026-09-27 报过）。
            Beat.when("mail.help.unlocked", "算力已开启 ⇒ 第一封求助邮件《请帮帮我》",
                    f -> f.has("compute.initialized") || f.maxCompute() >= 1),

            // 黑化过场：客户端三份 corrupt 文档各看一眼 → 关掉最后一个窗口时自己 emit
            // corrupt.climax_pending，官方由服务端 +0.4s（我们 120ms）补 corrupt.armed 触发过场。
            Beat.of("corrupt.armed", "corrupt.climax_pending", 120,
                    "黑化过场：客户端已发 corrupt.climax_pending",
                    f -> f.has("corrupt.climax_pending")),
            // 兜底：万一客户端因为窗口没缩小而没发 pending，三份都读过 2.5s 后也把过场放出来
            // （用户报过"异象来得太慢"：主路 400→120ms、兜底 12s→2.5s）
            Beat.of("corrupt.armed", "corrupt.doc3.read", 2500,
                    "黑化过场（兜底）：三份 corrupt 文档都看过",
                    f -> all(f, CORRUPT_DOCS)),

            // 《门开了》：官方与书页密码同一刻发
            Beat.of("mail.unknown_2.unlocked", "bookcipher.solved", 150,
                    "书页密码解开 ⇒ 未知发件人《门开了》（与解锁同刻）",
                    f -> f.has("bookcipher.solved")),

            // 黑化过场结束（客户端自己 emit virus.cleared）⇒《你还好吗？》+ QFR-9000.exe
            // 官方是 +2802s（那是作者耗时）；用户报过"等得太久" ⇒ 2.5s
            Beat.of("mail.act2_hinge.unlocked", "virus.cleared", 2500,
                    "异象结束 ⇒ 未知发件人《你还好吗？》",
                    f -> f.has("virus.cleared")),

            // 读《你还好吗？》⇒ 丹尼尔的托管留言（OpenFlaw 助理代发）
            Beat.of("daniel.deadman.delivered", "mail.act2_hinge.read", 2500,
                    "读《你还好吗？》⇒ 丹尼尔托管消息",
                    f -> f.has("mail.act2_hinge.read")),

            // act2 尾巴：官方的 system.tick 邮件链（认证接口 / 认知寄生 / 外源通道）
            Beat.of("mail.log_sense.unlocked", "arg.seal_released", 3000,
                    "认证接口解开（pharos）后 3s ⇒《日志 · 感官》",
                    f -> f.has("arg.seal_released")),
            Beat.of("mail.log_field.unlocked", "arg.cult_truth", 3000,
                    "认知寄生（宇宙真相）后 3s ⇒《日志 · 现场》",
                    f -> f.has("arg.cult_truth")),

            // 《一些发现，关于算力上限》（Q67）：不再随读《你还好吗？》附带（那会让信出现过早）。
            // 客户端从不上报 compute.at_cap，由 LocalArcadeWebSocket 在算力值首次触及**当前**算力上限
            // （随 facts 变化：1e10 → 1e15 → 1e20 → 1e25 → 1e35）时补发；到点后 3s 发这封信。
            Beat.of("mail.cap_hint.unlocked", "compute.at_cap", 3000,
                    "算力值首次抵达当前算力上限后 3s ⇒《一些发现，关于算力上限》",
                    f -> f.has("compute.at_cap")),

            // 外源通道：5 份材料齐 ⇒ 打通（算力上限 +10 阶）
            Beat.of("arg.honeypot_access", "dirt.maggie", 800,
                    "5 份材料齐 ⇒ 外源通道打通",
                    f -> all(f, DIRT5) && !f.has("arg.honeypot_access")),
            Beat.of("mail.log_encounter.unlocked", "arg.honeypot_access", 3000,
                    "外源通道后 3s ⇒《日志 · 遭遇》",
                    f -> f.has("arg.honeypot_access")),
            Beat.of("mail.driftnet_leak.unlocked", "arg.honeypot_access", 30000,
                    "外源通道后 30s ⇒ 泄密邮件（附 FT-CLR-Q3-311.pdf）",
                    f -> f.has("arg.honeypot_access")),
            Beat.of("mail.log_thoughts.unlocked", "arg.gestures_complete", 3000,
                    "四个超限手势齐了 3s ⇒《日志 · 想法》",
                    f -> f.has("arg.gestures_complete")),

            // act3 开场：回忆过场（arg.memory.shown）结束 ⇒ 虚空态开（BGM 才会切 bgm_void）。
            // bundle 里没有任何代码发射它，实测就是"弗图姆接管后 BGM 还是普通 BGM"。
            Beat.of("act3.void_open", "arg.memory.shown", 800,
                    "act3 开场（虚空态）：回忆过场结束 ⇒ BGM 切 bgm_void",
                    f -> f.has("arg.memory.shown")),
            Beat.of("mail.futurum_threat.unlocked", "act3.void_open", 3000,
                    "act3 开场后 3s ⇒ 弗图姆威胁邮件",
                    f -> f.has("act3.void_open")),
            Beat.of("act3.paradigm_reveal.due", "act3.void_open", 15000,
                    "act3 开场后 15s ⇒ 高维范式揭晓（算力控制台解锁）",
                    f -> f.has("act3.void_open")),

            // 兜底：客户端靠 arg.manifold_unlocked 把算力上限抬到 ∞ 并切阶段/BGM。
            // 它依赖 alignment==='equilibrium'，不满足就永久卡在虚空态（算力恒 0）⇒ 这里补一条。
            // 正常路径下 guard 恒 false，不抢跑。
            Beat.of("arg.manifold_unlocked", "act3.paradigm_reveal.due", 30000,
                    "兜底：客户端未上报 arg.manifold_unlocked（依赖 equilibrium 对齐）就代理补齐，否则 act3 卡死",
                    f -> f.has("act3.paradigm_reveal.due") && !f.has("arg.manifold_unlocked")),

            Beat.of("recover.datasea_exe", "idle.manifold_complete", 15000,
                    "高维范式小游戏完成 ⇒ 数据海.exe",
                    f -> f.has("idle.manifold_complete")),
            Beat.of("arg.finale.started", "recover.datasea_exe", 20000,
                    "「海」下潜 · Finale 过场（兜底：客户端正常时自己会发）",
                    f -> f.has("recover.datasea_exe")),
            Beat.of("arg.farewell.started", "arg.finale.shown", 1200,
                    "告别过场（客户端播完 finale 自己会走，这里只兜底）",
                    f -> f.has("arg.finale.shown")),
            Beat.of("arg.ending.started", "arg.farewell.shown", 1200,
                    "结局过场（tap to wake 之前）",
                    f -> f.has("arg.farewell.shown")),
            Beat.of("mail.nori_final.unlocked", "arg.ending.started", 800,
                    "结局开始 ⇒ 她最后那封信",
                    f -> f.has("arg.ending.started")));

    /** 同一枚 fact 的重发冷却（对齐 JS 的 8000ms）。 */
    private static final long RETRY_COOLDOWN_MS = 8_000L;
    /** 同一枚 fact 的累计注入上限（对齐 JS 的 12）。 */
    private static final int RETRY_CAP = 12;

    /** 已放出去的 fact（我方向上游发过的）。 */
    private final Set<String> fired = new LinkedHashSet<>();
    /** 每条规则最近一次尝试（节流用，键是 {@code fact}）。 */
    private final Map<String, long[]> tries = new LinkedHashMap<>();

    /** 一次 tick 的结果。 */
    public record Fired(String fact, String why) {
    }

    /**
     * 判一遍"现在该补发哪些 fact"。
     *
     * @param facts 事实集合视图
     * @param srcAt {@code fact → 入库时刻}；只对 {@code src} 查，缺失时按"刚到"处理
     * @param nowMs 当前时间
     */
    public List<Fired> tick(Facts facts, java.util.function.ToLongFunction<String> srcAt, long nowMs) {
        if (facts == null) {
            return List.of();
        }
        List<Fired> out = new ArrayList<>();
        for (Beat b : TABLE) {
            if (fired.contains(b.fact()) || facts.has(b.fact())) {
                continue;
            }
            if (!guardOk(b, facts)) {
                continue;
            }
            if (!delayElapsed(b, srcAt, nowMs)) {
                continue;
            }
            if (!allowRetry(b.fact(), nowMs)) {
                continue;
            }
            fired.add(b.fact());
            out.add(new Fired(b.fact(), b.why()));
        }
        return out;
    }

    /**
     * 还要等多久才有下一条可能到期（毫秒）。
     *
     * <p>给调用方排一次性定时器用：**不返回超时就不排**，所以空闲时不会常驻轮询。
     *
     * @return 0 = 没有待等项（不必排定时器）
     */
    public long nextDueInMs(Facts facts, java.util.function.ToLongFunction<String> srcAt, long nowMs) {
        if (facts == null) {
            return 0;
        }
        long soonest = 0;
        for (Beat b : TABLE) {
            if (fired.contains(b.fact()) || facts.has(b.fact()) || b.src() == null) {
                continue;
            }
            if (!facts.has(b.src()) || !guardOk(b, facts)) {
                continue;
            }
            long left = b.delayMs() - (nowMs - srcAt.applyAsLong(b.src()));
            if (left <= 0) {
                continue;
            }
            soonest = (soonest == 0) ? left : Math.min(soonest, left);
        }
        return soonest;
    }

    /** 观测：已经补发过哪些 fact。 */
    public List<String> firedFacts() {
        return List.copyOf(fired);
    }

    /** 换账号/读档/登出时清掉"已放出去"与节流记账；{@link #adopt} 用来按存档读回来。 */
    public void reset() {
        fired.clear();
        tries.clear();
    }

    /** 从存档恢复（存档里带 facts 时，把已发过的标记补齐，避免读档后又重发一遍）。 */
    public void adopt(Set<String> alreadyKnown) {
        if (alreadyKnown != null) {
            fired.addAll(alreadyKnown);
        }
    }

    private static boolean guardOk(Beat b, Facts facts) {
        try {
            return b.guard() == null || b.guard().ok(facts);
        } catch (RuntimeException e) {
            // 某条 guard 抛异常不能拖垮整张表（它只是个判据）
            return false;
        }
    }

    private static boolean delayElapsed(Beat b, java.util.function.ToLongFunction<String> srcAt, long nowMs) {
        if (b.src() == null || b.delayMs() <= 0) {
            return true;
        }
        long at = srcAt.applyAsLong(b.src());
        if (at <= 0) {
            // src 没时间戳（通常是刚从存档读进来）：当作"刚到"，别再等
            return true;
        }
        return nowMs - at >= b.delayMs();
    }

    private boolean allowRetry(String fact, long nowMs) {
        long[] st = tries.get(fact);
        if (st == null) {
            tries.put(fact, new long[] {1, nowMs});
            return true;
        }
        if (st[0] >= RETRY_CAP || nowMs - st[1] < RETRY_COOLDOWN_MS) {
            return false;
        }
        st[0]++;
        st[1] = nowMs;
        return true;
    }

    private static boolean all(Facts f, List<String> facts) {
        for (String x : facts) {
            if (!f.has(x)) {
                return false;
            }
        }
        return true;
    }
}
