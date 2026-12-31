package net.siniplise.noriosbackend.content;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 「内容层」的纯逻辑：把玩家的操作（读信 / 下载 / 读线程）翻译成该补发的事实，
 * 以及归档区密封卷的恢复判据。
 *
 * <h2>为什么需要它</h2>
 * 官方服务器在 {@code mail.read} / {@code file.download} / {@code signal.read} 之后会自己往世界状态里
 * 写事实（{@code source=mail.read} 之类），客户端据此把信标已读、把文件放进下载目录、
 * 让线程不再算未读。本地后端这些命令是空操作（返回 ok 但什么都没改），
 * 于是：信永远未读、下载点了没反应、重开线程时每条留言又被当成新消息插一遍
 * （用户反馈的「每条提问下面多一条」）。
 *
 * <p>本类只回答「该发哪些事实」，**不做任何 IO、不发事件、不节流**。
 * 补发动作（{@code injectFact}）和节流由调用方（会话循环）负责 —— 这样这里全是纯函数，
 * 单测不需要起 Spring，也不会因为时间而出现偶发失败。
 *
 * <h2>为什么调用方负责节流</h2>
 * 上游 Node 版在 {@code runRecovery} 里用模块级变量 {@code RECOVER_LAST} 做 1500 ms 节流。
 * 那是「进程里只有一局」的前提。这里将来可能一个进程多个会话，全局节流会互相饿死，
 * 所以把「多久调一次」交给持有会话状态的调用方，本类只保证「同样的输入给出同样的答案」。
 *
 * <p>线程安全性：不可变（只持有 {@link WorldPack} 的不可变视图），可安全跨线程共享。
 */
public final class ArtifactHooks {

    /**
     * 「发这个事实时要通知客户端刷新哪些工件」。
     *
     * <p>客户端只在收到 {@code manifold.facts.changed}（带 changedArtifactTypes）或
     * {@code manifold.artifacts.invalidated} 时才重新拉工件列表；官方服务端天然带这个字段，
     * 本地后端不带，所以关键事实到达时得自己推一次，否则「事实到了、界面没动」。
     *
     * <p>值里的 {@code app} 是安装态（浏览器 / 消息应用），{@code file} 是文件列表。
     */
    private static final Map<String, List<String>> ART_SIGNAL_HOOK = hookTable();

    /** 归档卷恢复：{@code recover.*} 一律意味着「归档区多了一个文件」。 */
    private static final Pattern RECOVER_PREFIX = Pattern.compile("^recover\\.");

    /**
     * 能触发「读补偿」的命令。只认这五种媒体 × 四种动作：
     * 其余（{@code chat.send}、{@code game.*}）与工件无关，不该产生任何事实。
     */
    private static final Pattern READ_CMDS = Pattern.compile("^(mail|file|signal|artifact|manifold)\\.(read|download|open|fetch)$");

    /**
     * 读某封邮件时官方会顺带发的其它事实。
     *
     * <p>pulse / driftnet 的中期内容只在 {@code act2_hinge} 被读时一起发，本地不补的话永远出不来。
     * 《一些发现，关于算力上限》（{@code mail.cap_hint.unlocked}）不再附带：Q67 起改由
     * 「算力值首次抵达当前算力上限」触发，见 {@code LocalArcadeWebSocket#noteComputeCapReached} 与
     * {@code StoryBeats.TABLE} 的 {@code compute.at_cap} 规则。
     */
    private static final Map<String, List<String>> READ_EXTRA = readExtraTable();

    /** 死者留言的 id 以 {@code dm1} 结尾，官方 {@code signal.read} 会连带发它的已读事实。 */
    private static final Pattern DM1_SUFFIX = Pattern.compile("dm1$");

    /** 官方约定的邮箱 id 形态（包没读到时用它拼兜底事实）。 */
    private static final Pattern MAIL_ID = Pattern.compile("^mail\\.[a-zA-Z0-9_.]+$");

    /** 命令里可能承载工件 id 的字段，顺序即优先级（与上游 {@code c.mailId || c.fileId || ...} 一致）。 */
    private static final List<String> ID_FIELDS =
            List.of("mailId", "fileId", "threadId", "messageId", "artifactId", "lookup_key", "id");

    private final WorldPack pack;

    public ArtifactHooks(WorldPack pack) {
        this.pack = pack;
    }

    /**
     * 事实 → 需要通知客户端刷新的工件类型。
     *
     * <p>静态方法是因为它不依赖世界包：调用方只想知道「这个事实要不要推信号」时，
     * 不该被迫先加载一个几 MB 的包。
     *
     * @return 空列表表示这个事实与工件无关，不用推
     */
    public static List<String> artifactTypesFor(String fact) {
        if (fact == null) {
            return List.of();
        }
        List<String> types = ART_SIGNAL_HOOK.get(fact);
        if (types != null) {
            return types;
        }
        // 归档卷恢复 → 重新拉文件列表，客户端才会看到新「已恢复」的文件正文
        return RECOVER_PREFIX.matcher(fact).find() ? List.of("file") : List.of();
    }

    /**
     * 归档区（密封卷）该恢复哪些。
     *
     * <p>判据三条，缺一不可：① 已装 QFR（{@code qfr.installed}）—— 官方是「装了 QFR 才有归档区恢复进程」，
     * 未装就补发会让 QFR 面板提前亮；② 算力到位（{@code maxCompute >= threshold}，阈值缺失的卷不由算力驱动，跳过）；
     * ③ 该事实还没出现过。
     *
     * <p>节流（上游 1500 ms）由调用方负责，见类注释。返回顺序跟世界包里的顺序一致。
     *
     * @param hasFact    当前世界事实集合的查询函数
     * @param maxCompute {@code variables.idle.maxCompute}；{@code < 0} 表示还不知道，此时不恢复
     */
    public List<String> recoverable(Predicate<String> hasFact, int maxCompute) {
        if (!hasFact.test("qfr.installed")) {
            return List.of();
        }
        if (maxCompute < 0 || pack.fileGates().isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, WorldPack.Gate> e : pack.fileGates().entrySet()) {
            WorldPack.Gate gate = e.getValue();
            String fact = gate.fact();
            if (fact == null || fact.isEmpty() || hasFact.test(fact)) {
                continue;
            }
            // 阈值缺失：这类卷由别的节奏驱动，硬按算力恢复会让剧情提前。
            if (gate.threshold() == null || maxCompute < gate.threshold()) {
                continue;
            }
            out.add(fact);
        }
        return out;
    }

    /**
     * 工件 id → 读/下载时官方会发的事实。
     *
     * <p>包没读到时（{@link WorldPack#loaded()} 为 false）退回官方约定的 {@code mail.x → x.read}：
     * 邮件这一类的命名是稳定的，这个兜底能让读信置已读在包缺失时也基本可用。
     */
    public Optional<String> readFactFor(String artifactId) {
        if (artifactId == null || artifactId.isEmpty()) {
            return Optional.empty();
        }
        String fact = pack.artFacts().get(artifactId);
        if (fact != null) {
            return Optional.of(fact);
        }
        if (!pack.loaded() && MAIL_ID.matcher(artifactId).matches()) {
            return Optional.of(artifactId + ".read");
        }
        return Optional.empty();
    }

    /**
     * {@code compensateRead}：客户端执行了「读」类命令后，本地后端该补发哪些事实。
     *
     * <p>两类语义：
     * <ul>
     *   <li>{@code signal.read}：官方按线程发「线程已读 + 线程内每条消息的已读」。
     *       消息事实在包里大多没写，只有 {@code dm1}（死者留言）走
     *       {@code signal.daniel.dm1 → daniel.dm1.read} 的兜底 —— 少它这一条，重开线程就会多插一条。</li>
     *   <li>其余读命令：只补主事实，外加 {@link #READ_EXTRA} 里「官方同刻」的附带事实。
     *       主事实已在时仍然要把附带事实补齐（玩家可能在修复前就读过了）。</li>
     * </ul>
     *
     * @param cmdType 命令类型（{@code mail.read} / {@code signal.read} ...）
     * @param fields  命令字段（{@code mailId} / {@code fileId} / {@code threadId} ...）；可为 null
     * @param hasFact 当前世界事实集合的查询函数
     * @return 有补发就按「主事实 → 附带事实」的顺序返回；无补发返回空列表
     */
    public List<String> compensationFacts(String cmdType, Map<String, Object> fields, Predicate<String> hasFact) {
        if (cmdType == null || !READ_CMDS.matcher(cmdType).matches()) {
            return List.of();
        }
        Map<String, Object> f = fields == null ? Map.of() : fields;

        if ("signal.read".equals(cmdType)) {
            Object rawThread = f.get("threadId");
            if (rawThread != null && !String.valueOf(rawThread).isEmpty()) {
                return signalReadFacts(String.valueOf(rawThread), hasFact);
            }
        }

        String id = firstId(f);
        if (id == null) {
            return List.of();
        }
        Optional<String> fact = readFactFor(id);
        if (fact.isEmpty()) {
            return List.of();
        }
        String main = fact.get();
        List<String> pend = new ArrayList<>();
        List<String> extra = READ_EXTRA.get(main);
        if (extra != null) {
            for (String x : extra) {
                if (!hasFact.test(x)) {
                    pend.add(x);
                }
            }
        }
        if (hasFact.test(main)) {
            // 主事实已经有了（玩家在修复前就读过）：只补同刻的附带事实，别重复发主事实。
            return pend;
        }
        List<String> out = new ArrayList<>(pend.size() + 1);
        out.add(main);
        out.addAll(pend);
        return out;
    }

    /** 线程维度的已读补偿：线程事实 + 线程内每条消息的事实（含 dm1 兜底）。 */
    private List<String> signalReadFacts(String threadId, Predicate<String> hasFact) {
        List<String> pend = new ArrayList<>();
        String tf = pack.threadFacts().get(threadId);
        if (tf != null && !hasFact.test(tf)) {
            pend.add(tf);
        }
        for (String mid : pack.threadMsgs().getOrDefault(threadId, List.of())) {
            String mf = pack.msgFacts().get(mid);
            if (mf == null && DM1_SUFFIX.matcher(mid).find()) {
                // signal.daniel.dm1 → daniel.dm1.read（官方约定：去掉 signal. 前缀加 .read）
                mf = mid.replaceFirst("^signal\\.", "") + ".read";
            }
            if (mf != null && !hasFact.test(mf)) {
                pend.add(mf);
            }
        }
        return pend;
    }

    /** JS {@code c.mailId || c.fileId || ...} 的等价物：跳过 null 与空串。 */
    private static String firstId(Map<String, Object> fields) {
        for (String key : ID_FIELDS) {
            Object v = fields.get(key);
            if (v instanceof String s && !s.isEmpty()) {
                return s;
            }
        }
        return null;
    }

    private static Map<String, List<String>> hookTable() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("arg.memory.start", List.of("file"));          // 记忆过场要训练日志窗口
        m.put("arg.memory.shown", List.of("file"));
        m.put("arg.cult_truth", List.of("file", "app"));
        // Q72：聊天里的 Pharos 口令（老 Node pushArtifactSignal(['file','app'], 'arg.seal_released')）
        m.put("arg.seal_released", List.of("file", "app"));
        m.put("system.repaired", List.of("app"));            // 浏览器 / 消息应用安装
        return Map.copyOf(m);
    }

    private static Map<String, List<String>> readExtraTable() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        // Q67：mail.cap_hint.unlocked 已移出——它跟着「首次抵达算力上限」（compute.at_cap）走，不再随读信附带。
        m.put("mail.act2_hinge.read", List.of("pulse.phase_2", "driftnet.phase_mid"));
        return Map.copyOf(m);
    }
}
