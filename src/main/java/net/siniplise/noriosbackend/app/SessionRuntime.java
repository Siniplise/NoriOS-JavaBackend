package net.siniplise.noriosbackend.app;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import net.siniplise.noriosbackend.contract.ArcadeFrame;
import net.siniplise.noriosbackend.game.GestureFacts;
import net.siniplise.noriosbackend.game.GestureRuntime;
import net.siniplise.noriosbackend.gateway.UpstreamChannels;
import net.siniplise.noriosbackend.lifecycle.LifecycleMachine;
import net.siniplise.noriosbackend.obs.logging.Critical;
import net.siniplise.noriosbackend.obs.logging.FatalGuard;
import net.siniplise.noriosbackend.persona.PersonaClient;
import net.siniplise.noriosbackend.persona.ScriptLineWrite;
import net.siniplise.noriosbackend.runtime.SessionLoop;
import net.siniplise.noriosbackend.save.AccountStore;
import net.siniplise.noriosbackend.script.ScriptEngine;
import net.siniplise.noriosbackend.script.ScriptTable;
import net.siniplise.noriosbackend.store.ScriptStateStore;
import net.siniplise.noriosbackend.speech.MediaSink;
import net.siniplise.noriosbackend.speech.MediaSinkProvider;
import net.siniplise.noriosbackend.speech.SpeechQueue;
import net.siniplise.noriosbackend.tts.SpeechFramer;
import net.siniplise.noriosbackend.tts.TtsClient;
import reactor.core.publisher.Mono;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 一个会话的运行时：把「串行执行器 + 生命周期 + 台词队列」绑在一起。
 *
 * <p>存在的理由：这三样东西都要求**同一线程**访问（{@link LifecycleMachine} 与
 * {@link SpeechQueue} 都用 ThreadGuard 守着），而 HTTP 请求线程是并发的。
 * 所以对外只暴露 {@code CompletableFuture}：调用方（控制器 / WS 代理）投递任务后异步等结果，
 * 永远不直接碰内部状态。
 *
 * <p>为什么是 CompletableFuture 而不是 Mono：这一层不认识 WebFlux——
 * 换成 Netty 或命令行跑测试都能用。控制器那边一句 {@code Mono.fromFuture(...)} 就接上了。
 */
public final class SessionRuntime implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SessionRuntime.class);

    private final SessionLoop loop;
    private final LifecycleMachine lifecycle;
    private final SpeechQueue speech;
    private final TtsClient tts;
    private final MediaSinkProvider media;
    private final ScriptEngine script;
    private final PersonaClient persona;
    private final ScriptStateStore scriptStore;
    private final GestureRuntime gesture;
    /** 帧流驱动：该她动的时候替她问大脑并发指令。默认关闭（见类注释）。 */
    private final net.siniplise.noriosbackend.game.driver.GameDriverService driver;
    /** 你画我猜的画布：笔畫面只存在于**上行**命令里，服务端不回传，只能自己攒。 */
    private final net.siniplise.noriosbackend.game.pictionary.PictionaryBoard picBoard =
            new net.siniplise.noriosbackend.game.pictionary.PictionaryBoard();

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 当前 worldId（从 {@code world_joined} / 各消息里带下来），手势去重要用。 */
    private String worldId;

    /**
     * 已提前合成好的语音：{@code qid#qpart → 32k 采样}。
     *
     * <p><b>为什么要在入队时就合成</b>：整段合成的实测耗时是 p50 2.3s / 最长 3.7s，
     * 而客户端大约每 706ms 就取走一次台词。如果等它取走才开始合成，观感是
     * "字已经上屏了，声音两秒后才出来"——比不同步更难受。
     * 入队就并行合成，取走时通常已经好了，出声是即时的。
     *
     * <p>这也是 JS 侧 `pf`（预取提示）想解决的问题，只是那边靠"把下一轮会说的两句
     * 随台词一起下发"来做，这里直接按台词缓存，更简单也更准。
     *
     * <p>只在会话线程里改（入队 / 出队 / 回报都在 loop 内），所以用普通 Map 就够。
     * 键在播完回报或换局时删掉，不会无限涨。
     */
    private final java.util.Map<String, java.util.concurrent.CompletableFuture<short[]>> ttsPrefetch =
            new java.util.LinkedHashMap<>();

    /** 预取缓存上限：正常只有几句在飞，超过这个数说明回报丢了，清掉重来。 */
    private static final int TTS_CACHE_CAP = 64;

    /**
     * 是否自动念台词（{@code -Dnori.tts.auto=off} 关掉）。
     *
     * <p>关掉它只影响"推音频帧"，台词仍然照常入队、照常上屏——排障时要能分开看。
     */
    private final boolean ttsAuto =
            !"off".equalsIgnoreCase(System.getProperty("nori.tts.auto", "on"));

    /** 一次回复内的帧序号发生器；换回复就换一个（chunkId 归零）。 */
    private SpeechFramer framer = new SpeechFramer(UUID.randomUUID(), UUID.randomUUID());

    public SessionRuntime(String name) {
        this(name, null, null, ScriptTable.empty());
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media) {
        this(name, tts, media, ScriptTable.empty());
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media, ScriptTable table) {
        this(name, tts, media, table, null);
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media,
                          ScriptTable table, PersonaClient persona) {
        this(name, tts, media, table, persona, null);
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media,
                          ScriptTable table, PersonaClient persona, ScriptStateStore scriptStore) {
        this(name, tts, media, table, persona, scriptStore, null);
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media,
                          ScriptTable table, PersonaClient persona, ScriptStateStore scriptStore,
                          UpstreamChannels upstream) {
        this(name, tts, media, table, persona, scriptStore, upstream, null);
    }

    public SessionRuntime(String name, TtsClient tts, MediaSinkProvider media,
                          ScriptTable table, PersonaClient persona, ScriptStateStore scriptStore,
                          UpstreamChannels upstream,
                          net.siniplise.noriosbackend.game.GameBrain brain) {
        this.tts = tts;
        this.media = media;
        this.persona = persona;
        this.scriptStore = scriptStore;
        this.script = new ScriptEngine(table);
        this.loop = new SessionLoop(name);
        this.lifecycle = new LifecycleMachine();
        this.speech = new SpeechQueue();
        // 手势注入器：没有上游通道时退化为"只判定、不注入"（日志会喊，方便发现装配漏了）
        UpstreamChannels.InjectorHolder holder = new UpstreamChannels.InjectorHolder(upstream);
        this.injector = holder;
        this.gesture = new GestureRuntime(holder::inject,
                fact -> lifecycle.snapshot().facts().contains(fact));
        this.driver = new net.siniplise.noriosbackend.game.driver.GameDriverService(
                brain, holder,
                // 把任务送回 loop：大脑的回复在 reactor 线程到达，改状态必须回会话线程
                task -> loop.submit(() -> { task.run(); return null; }));
        // 画布要在 driver 里也能读到（上行观察写入、驱动读取）
        this.driver.setPictureBoard(this.picBoard);
        // 她打牌时顺口说的话，走和台词引擎同一条队列（这样 /nori-line 能取到、也会被 TTS 念出来）
        this.driver.setOnSpoken(reply -> {
            var lines = reply.lines();
            if (lines.isEmpty()) {
                return;
            }
            // qid 要唯一：ack（/nori-spoken）按它回报，重复会让上一句被提前标记成已播
            String qid = "game-" + UUID.randomUUID().toString().substring(0, 8);
            for (int i = 0; i < lines.size(); i++) {
                enqueueLine(new SpeechQueue.Line(qid, i, lines.size(), lines.get(i), reply.emotion()));
            }
            log.info("game: 她的台词入队 {} 句（emotion={}）", lines.size(), reply.emotion());
        });
        // 把三个状态机的所有权交给 loop 线程；之后的任何访问都必须在 loop 内
        try {
            loop.submit(() -> {
                lifecycle.ownedByCurrentThread();
                speech.ownedByCurrentThread();
                script.ownedByCurrentThread();
                gesture.ownedByCurrentThread();
                // 启动即恢复上次的台词闸门：否则重启后所有一次性 beat 会重说一遍
                if (scriptStore != null) {
                    script.restore(scriptStore.load());
                    log.info("session: 已恢复台词状态（说过 {} 个 beat）", script.doneCount());
                }
                return null;
            }).join();
        } catch (RuntimeException e) {
            loop.close();
            throw new IllegalStateException("会话初始化失败", e);
        }
        log.debug("session {} 已就绪", name);
    }

    /**
     * 播一句：合成（可并发）→ 组帧（会话线程）→ 推给媒体通道。
     *
     * <p>为什么组帧必须回到会话线程：`seq/chunkId` 的唯一性与发送顺序必须同源（Q5）。
     * 合成放在外面，是为了让多句合成能并行，而帧号与写出保持串行。
     *
     * @return 实际发出去的帧数（没有媒体连接时为 0）
     */
    public CompletableFuture<Integer> speak(String text, String voice, int blockId, int gapMs) {
        if (tts == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("未配置 TtsClient"));
        }
        return tts.synthesize32k(text, voice)
                .flatMap(pcm -> Mono.fromFuture(onLoop(() -> {
                    SpeechFramer current = framer;
                    List<ArcadeFrame> frames = current.sentence(pcm, blockId, gapMs);
                    MediaSink sink = media == null ? null : media.current();
                    if (sink == null) {
                        log.debug("speak: 没有媒体连接，丢弃 {} 帧（block={}）", frames.size(), blockId);
                        return 0;
                    }
                    int sent = 0;
                    for (ArcadeFrame frame : frames) {
                        sink.send(frame);
                        sent++;
                    }
                    return sent;
                })))
                .toFuture();
    }

    /** 一条 fact 的即时处理结果：入队句数（延后触发的 beat 不计入）。 */
    private record FactResult(int queued) {
    }

    /**
     * 一个已命中、但还没到"该说"的 beat。
     *
     * @param fire   已由 {@link ScriptEngine} 判定过（台词/记忆/闸门都在里面），这里只管**什么时候**说
     * @param dueAt  到点时间；0 表示在等 {@code sentinel}
     * @param sentinel 等这枚 fact 出现才说（台词表的 {@code after.sentinel}）
     */
    private record PendingBeat(ScriptEngine.Fire fire, long dueAt, String sentinel) {
    }

    /** 等着的 beat。只在会话线程访问。 */
    private final List<PendingBeat> pendingBeats = new ArrayList<>();

    /** 已经切到的 act（避免每句都 POST 一次）。只在会话线程访问。 */
    private int storyAct;

    /** 台词到点检查器是否已经在跑（有 pending 才开，空了就停——不做无意义的常驻轮询）。 */
    private boolean beatTickerRunning;

    /** 到点检查的最小间隔。只影响"延迟台词"的精度，不影响正常台词（那些立即入队）。 */
    private static final long BEAT_TICK_MS = 250;

    // ── 剧情钩子的另一半：替服务端补发 fact（StoryBeats）────────────────────

    /** 派生规则的执行器。开关见 {@link #storyBeatsOn}。 */
    private final net.siniplise.noriosbackend.story.StoryBeats storyBeats =
            new net.siniplise.noriosbackend.story.StoryBeats();

    /**
     * 是否启用"补发服务端事实"。默认开（缺了它主线会卡死：第一封邮件永不出现、act3 永不开）。
     * {@code -Dnori.story.beats=off} 关掉，用于"只想看原始帧"的排障。
     */
    private final boolean storyBeatsOn =
            !"off".equalsIgnoreCase(System.getProperty("nori.story.beats", "on"));

    /** fact → 首次入库时刻（{@code StoryBeats} 的延迟判据要它）。 */
    private final java.util.Map<String, Long> factAt = new java.util.LinkedHashMap<>();

    /** {@code variables.idle.maxCompute}：算力上限。-1 = 未知（与 JS 同语义，只升不降）。 */
    private int maxCompute = -1;

    /** 正在跑派生规则（防重入：规则里喂 fact 会再次走到这里）。 */
    private boolean inStoryBeats;

    /** 派生规则的定时器是否已在跑（有等待项才排，空了就停）。 */
    private boolean storyTimerRunning;

    /** 一次链式补发最多走几轮（防"表里写错成自环"把线程卡死）。 */
    private static final int STORY_CHAIN_LIMIT = 32;

    /** 上游注入口：补发服务端事实要用它。 */
    private final UpstreamChannels.InjectorHolder injector;

    // ── 自动存档（一个邮箱一份档）────────────────────────────────────────

    /**
     * 账号存储。**可以用 {@link #attachAccounts} 后补**：很多单测只关心台词/驱动，
     * 不该被迫造一个账号目录；没挂上就等于"不自动存档"。
     */
    private volatile net.siniplise.noriosbackend.save.AccountStore accounts;

    /**
     * 当前在玩的是哪个账号（slug）。
     *
     * <p>由登录接口写入（{@code AlephProAuthController.signIn}）。单机单用户，
     * "浏览器里那个登录态"就是"这个进程当前在服务谁"，所以存一个就够了。
     */
    private volatile String activeAccount;

    /**
     * 内容层钩子（工件失效通知 + 归档卷恢复）。没挂上等于不做这两件事。
     *
     * <p>为什么也用 setter：单测不该被迫读一个几 MB 的世界包。
     */
    private volatile net.siniplise.noriosbackend.content.ArtifactHooks content;

    /** 记忆快照仓库（没挂 = 不做记忆快照）。 */
    private volatile net.siniplise.noriosbackend.save.MemoryStore memories;

    /** 世界/事实重置回调（gateway 在本地 WS 就绪时挂上）。 */
    private volatile java.util.function.Consumer<Set<String>> arcadeReset;

    /** 上次存记忆快照的时刻（节流：快照是 300KB 级，不能跟存档一样频繁）。 */
    private long lastMemorySnapshotAt;
    /** 记忆快照最小间隔：5 分钟。 */
    private static final long MEMORY_SNAPSHOT_GAP_MS = 5 * 60_000L;

    /** 存档写盘专用：**不在会话线程上做文件 IO**。 */
    private final java.util.concurrent.ExecutorService saveWriter =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "nori-save");
                t.setDaemon(true);
                return t;
            });

    /** 上次自动存档的时间（节流用，避免每帧都写盘）。 */
    private long lastAutoSaveAt;
    /** 自动存档最小间隔。 */
    private static final long AUTO_SAVE_MIN_GAP_MS = 30_000L;

    /**
     * 「这是一个新回合」的判据 fact：客户端在**过场播完**那一刻上报它。
     *
     * <p>它同时是冷开场的收尾标记（{@code petGate} 用它判断"过场还没播完"），
     * 所以拿它当"新一局"的锚点最省事——不用另外发明一个信号。
     * 用 {@code -Dnori.script.runReset=off} 可关掉"每局重说台词"回到"一次性永久只响一次"。
     */
    private static final String BOOT_FACT = "boot.completed";

    /**
     * 开机是否重开台词闸门。默认 true（单测与"没有配置"的装配路径都用它）；
     * 生产装配在 {@code SessionConfig} 里用 {@code script.resetOnNewRun} 覆盖。
     */
    private boolean runResetOnBoot = true;

    /** 两次"开机重开闸门"之间的最小间隔（{@code script.runResetCooldownMs}）。 */
    private long runResetCooldownMs = 300_000L;

    /** 上一次因开机而重开闸门的时刻。只在会话线程访问。 */
    private long lastBootResetAt;

    /**
     * 挂上账号存储（装配层调用一次）。
     *
     * <p>为什么用 setter 而不是构造参数：{@link SessionRuntime} 的构造器已经有 8 个变体，
     * 全是测试一条条加上来的；再加一个参数会让"该传哪个"更难看清。
     * 没挂上 = 不自动存档，单测不受影响。
     */
    public void attachAccounts(net.siniplise.noriosbackend.save.AccountStore store) {
        this.accounts = store;
    }

    /** 挂上记忆仓库（装配层调用一次）。没挂 = 不做记忆快照。 */
    public void attachMemories(net.siniplise.noriosbackend.save.MemoryStore store) {
        this.memories = store;
    }

    /** 挂上内容层钩子（装配层调用一次）。 */
    public void attachContent(net.siniplise.noriosbackend.content.ArtifactHooks hooks) {
        this.content = hooks;
        if (hooks != null) {
            log.info("content: 工件钩子已挂上");
        }
    }

    /**
     * 谁在用这个进程（登录成功后写进来）。
     *
     * <p>自动存档要靠它决定"存到哪个账号目录"。传 {@code null} 表示登出。
     */
    public void setActiveAccount(String uuid) {
        this.activeAccount = (uuid == null || uuid.isBlank()) ? null : uuid;
        log.info("save: 当前账号 → {}", activeAccount == null ? "（无）" : activeAccount);
    }

    /**
     * 账号的记忆目录名（取不到就 null ⇒ 存档里 persona.memoryId 为空，表示"没挂记忆"）。
     *
     * <p>现在是 uuid 本身（记忆在 {@code accounts/<uuid>/memory/}）。留着这个间接层，
     * 是为了将来"一个账号多个周目"时能把某份存档指向另一份记忆。
     */
    private String memoryIdOf(String uuid) {
        var store = accounts;
        if (store == null || uuid == null) {
            return null;
        }
        return store.profile(uuid).map(net.siniplise.noriosbackend.save.AccountStore.Profile::memoryId)
                .orElse(null);
    }

    /** 当前账号（登出后为 null）。 */
    public String activeAccount() {
        return activeAccount;
    }

    /**
     * 当前账号的世界 id（{@code w-<uuid>}，按账号稳定）；未登录或账号不在库里就 null。
     *
     * <p>WS 帧与 {@code /nori-world-gen} 都从这里取，保证同一账号的每个代号都一致。
     */
    public String activeWorldId() {
        var store = accounts;
        String uuid = activeAccount;
        if (store == null || uuid == null) {
            return null;
        }
        return store.profile(uuid)
                .map(net.siniplise.noriosbackend.save.AccountStore.Profile::worldId)
                .orElse(null);
    }

    /**
     * 当前账号世界的代数（每次抹除 +1）；未登录或账号不在库里返回 0。
     *
     * <p>与 {@link #activeWorldId()} 一起构成世界代号 {@code w-<uuid>@<epoch>}。
     */
    public int activeWorldEpoch() {
        var store = accounts;
        String uuid = activeAccount;
        if (store == null || uuid == null) {
            return 0;
        }
        return store.profile(uuid)
                .map(net.siniplise.noriosbackend.save.AccountStore.Profile::worldEpoch)
                .orElse(0);
    }

    /**
     * 世界印记 {@code w-<uuid>@<epoch>}（未登录为 null）：代号、抹除判定都用它。
     */
    public String activeWorldStamp() {
        String id = activeWorldId();
        return id == null ? null : id + "@" + activeWorldEpoch();
    }

    /** 人格服务：登录/登出时按账户切换人格状态（attach 后补，单测不用传）。 */
    private volatile net.siniplise.noriosbackend.persona.PersonaService personaService;

    public void attachPersonaService(net.siniplise.noriosbackend.persona.PersonaService service) {
        this.personaService = service;
    }

    /**
     * 立刻存一份（不等 milestone）。
     *
     * <p>登录成功时调一次：否则"新账号 + 冷开场还没走到 boot.completed"这段时间里，
     * 管理页上他仍然是"无存档"，备份/删除还是灰的——那正是用户报的现象。
     */
    public CompletableFuture<Void> autosaveNow(String reason) {
        return onLoop(() -> {
            autosave(reason, true);
            return null;
        });
    }

    /**
     * 装配层把 {@code script.*} 的两项配置灌进来。
     *
     * <p>为什么用 setter 而不是构造器参数：构造器已经有 8 个变体（测试一条条加上来的），
     * 再加两个只会让"该传哪个"更难看清。这两项都有安全默认值，晚设不影响正确性。
     */
    public void configureScript(boolean resetOnNewRun, long runResetCooldownMs) {
        this.runResetOnBoot = resetOnNewRun;
        this.runResetCooldownMs = Math.max(0, runResetCooldownMs);
    }

    // ── TTS：入队即预取，取出即推帧 ────────────────────────────────────────

    /** 预取键：客户端回报时带的就是这两个字段。 */
    private static String ttsKey(String qid, int qpart) {
        return qid + "#" + qpart;
    }

    /**
     * 入队一句台词，并**立刻**开始合成（不阻塞）。
     *
     * <p>只在会话线程调用。合成失败不在这里报错——真正需要时报错的是
     * {@link #speakLines}，那里能给出"哪一句没声音"。
     */
    private void enqueueLine(SpeechQueue.Line line) {
        speech.enqueue(line);
        if (tts == null || !ttsAuto || line.text() == null || line.text().isBlank()) {
            return;
        }
        String key = ttsKey(line.qid(), line.qpart());
        if (ttsPrefetch.size() > TTS_CACHE_CAP) {
            // 回报丢了一堆才会走到这里：留着也没人会取，还占内存
            log.warn("tts: 预取缓存 {} 条（回报可能丢了），清空重来", ttsPrefetch.size());
            ttsPrefetch.clear();
        }
        ttsPrefetch.put(key, tts.synthesize32k(line.text(), null)
                .doOnError(e -> log.warn("tts: 预取失败「{}」: {}", shorten(line.text()), e.toString()))
                .onErrorReturn(new short[0])
                .toFuture());
    }

    /**
     * 把取走的这几句合成并推帧。
     *
     * <p><b>串行合成、串行推送</b>：媒体帧的 {@code seq} 必须单调、{@code chunkId} 必须按回复内顺序累计，
     * 而客户端是按 blockId（= qpart）对齐"这句话说到哪了"的。并发推会把这两样都打乱
     * （症状是"听着像卡带"，其实是两路交错——最难查的一类音频故障）。
     *
     * <p>合成在 reactor 线程，组帧+推送回会话线程：{@code seq/chunkId} 的唯一性必须同源（Q5）。
     *
     * @return 推出去的帧数（没有媒体连接时为 0，不影响台词）
     */
    public java.util.concurrent.CompletableFuture<Integer> speakLines(List<SpeechQueue.Line> lines) {
        if (lines == null || lines.isEmpty() || tts == null || !ttsAuto) {
            return java.util.concurrent.CompletableFuture.completedFuture(0);
        }
        java.util.concurrent.CompletableFuture<Integer> chain =
                java.util.concurrent.CompletableFuture.completedFuture(0);
        for (SpeechQueue.Line line : lines) {
            chain = chain.thenCompose(sum -> speakOne(line).thenApply(sent -> sum + sent));
        }
        return chain;
    }

    /** 单句：拿预取结果（没有就现合成）→ 组帧 → 推给媒体通道。 */
    private java.util.concurrent.CompletableFuture<Integer> speakOne(SpeechQueue.Line line) {
        String key = ttsKey(line.qid(), line.qpart());
        java.util.concurrent.CompletableFuture<short[]> ready = ttsPrefetch.get(key);
        if (ready == null) {
            ready = tts.synthesize32k(line.text(), null)
                    .onErrorReturn(new short[0])
                    .toFuture();
            ttsPrefetch.put(key, ready);
        }
        return ready.thenCompose(pcm -> onLoop(() -> {
            // 预取已消费，删掉（回报丢了也不会一直留着）
            ttsPrefetch.remove(key);
            List<ArcadeFrame> frames = framer.sentence(pcm,
                    line.qpart(), SpeechFramer.DEFAULT_GAP_MS);
            MediaSink sink = media == null ? null : media.current();
            if (sink == null) {
                log.debug("tts: 没有媒体连接，丢弃 {} 帧（qid={}）", frames.size(), line.qid());
                return 0;
            }
            for (ArcadeFrame frame : frames) {
                sink.send(frame);
            }
            log.debug("tts: 推送 {} 帧 qid={}#{} 「{}」", frames.size(), line.qid(), line.qpart(),
                    shorten(line.text()));
            return frames.size();
        })).exceptionally(e -> {
            log.warn("tts: 推送失败 qid={}#{}: {}", line.qid(), line.qpart(), e.toString());
            return 0;
        });
    }


    /**
     * 聊天回复分块推帧。
     *
     * <p>与 {@link #speakLines} 的区别：聊天回复的每一块都要独立成「一句」——前端
     * SpeechPlayer 要求每块 {@code chunkId} 从 0 连续，所以每块新建一个
     * {@link SpeechFramer}（{@code seq} 在整条回复内接续，{@code chunkId} 每块归零）。
     * 某块合成失败时仍推一个空 complete 帧，前端照样回 ack，文字不至于卡住。
     *
     * @param blocks      按顺序排好的文本块（blockId = 块号）
     * @param operationId 本次回复的操作 id（与 chat 卡带 turn.operationId 一致）
     * @param messageId   本次回复的消息 id（与 chat 卡带 lines 的 messageId 一致）
     * @return 每块推出去的帧数（没有媒体连接时该块为 0）
     */
    public java.util.concurrent.CompletableFuture<java.util.List<Integer>> speakChatBlocks(
            java.util.List<String> blocks,
            java.util.UUID operationId,
            java.util.UUID messageId,
            int gapMs) {
        return speakChatBlocks(blocks, operationId, messageId, gapMs, null);
    }

    /**
     * 同 {@link #speakChatBlocks(List, UUID, UUID, int)}，额外在每块「合成并推完帧」后回调
     * {@code onBlockFrames.accept(blockId, 帧数)}（0 表示该块没有语音帧）。
     * 调用方（聊天回复的逐句揭示循环）据此知道哪一块已经有音频，不必等整条回复合成完。
     */
    public java.util.concurrent.CompletableFuture<java.util.List<Integer>> speakChatBlocks(
            java.util.List<String> blocks,
            java.util.UUID operationId,
            java.util.UUID messageId,
            int gapMs,
            java.util.function.BiConsumer<Integer, Integer> onBlockFrames) {
        if (blocks == null || blocks.isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(java.util.List.of());
        }
        int[] seq = {0};
        java.util.concurrent.CompletableFuture<java.util.List<Integer>> chain =
                java.util.concurrent.CompletableFuture.completedFuture(java.util.List.of());
        for (int i = 0; i < blocks.size(); i++) {
            final int blockId = i;
            final String text = blocks.get(i);
            chain = chain.thenCompose(sent -> {
                java.util.concurrent.CompletableFuture<Integer> one;
                if (tts == null || !ttsAuto || text == null || text.isBlank()) {
                    one = java.util.concurrent.CompletableFuture.completedFuture(0);
                } else {
                    one = tts.synthesize32k(text, null)
                            .doOnError(e -> log.warn("tts: 聊天回复第 {} 块合成失败（重试后）：{}",
                                    blockId + 1, e.toString()))
                            .onErrorReturn(new short[0])
                            .toFuture()
                            .thenCompose(pcm -> onLoop(() -> {
                                MediaSink sink = media == null ? null : media.current();
                                if (sink == null) {
                                    log.debug("tts: 没有媒体连接，聊天回复第 {} 块不发声", blockId + 1);
                                    return 0;
                                }
                                List<ArcadeFrame> frames = new SpeechFramer(operationId, messageId, seq[0], 0)
                                        .sentence(pcm, blockId, gapMs);
                                for (ArcadeFrame frame : frames) {
                                    sink.send(frame);
                                }
                                seq[0] += frames.size();
                                log.debug("tts: 聊天回复第 {} 块推送 {} 帧（{} 字）",
                                        blockId + 1, frames.size(), text.length());
                                return frames.size();
                            }))
                            .exceptionally(e -> {
                                log.warn("tts: 聊天回复第 {} 块推送失败: {}", blockId + 1, e.toString());
                                return 0;
                            });
                }
                if (onBlockFrames != null) {
                    one = one.whenComplete((count, err) ->
                            onBlockFrames.accept(blockId, count == null ? 0 : count));
                }
                return one.thenApply(count -> append(sent, count));
            });
        }
        return chain;
    }

    private static java.util.List<Integer> append(java.util.List<Integer> sent, int count) {
        java.util.ArrayList<Integer> next = new java.util.ArrayList<>(sent);
        next.add(count);
        return java.util.List.copyOf(next);
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 16 ? text.substring(0, 16) + "…" : text;
    }

    /**
     * 一个 fact 到达：跑台词引擎，把命中的台词入队（供 `/nori-line` 取走）。
     *
     * <p>只入队不上屏：上屏是客户端轮询 `/nori-line` 后自己画的。
     * 发声由 {@link #speakLines} 在客户端取走时推帧——两件事分开，
     * 才不会出现"上屏了但没声音"时无从判断是谁的问题。
     *
     * @return 本次**立即**入队的台词条数（延时/等哨兵的不计入）
     */
    public CompletableFuture<Integer> onFact(String fact) {
        return onLoop(() -> onFactInLoop(fact));
    }

    /**
     * 一个 fact 的**会话线程内**处理。给已经站在 loop 上的调用方直接用
     * （帧观察里注入的手势 fact 就走这里——再从 loop 里调 {@link #onFact} 会自己等自己，死锁）。
     */
    private int onFactInLoop(String fact) {
        return FatalGuard.call("onFact（剧情钩子）", () -> {
            lifecycle.observeFact(fact);
            if (fact != null) {
                // 首次入库时间：StoryBeats 的 delayMs 就是相对它算的
                factAt.putIfAbsent(fact, System.currentTimeMillis());
            }
            // ① 开机 = 新的一局：先重开台词闸门，再判命中。
            //   顺序很重要 —— 先重置，同一次 boot.completed 才能把冷开场的 s1_desktop 放出来。
            //    否则第二局起她会一声不吭（那个 beat 上一局已经"说过"了）。
            //    记忆仍只写第一次（resetStory 保留 memoryWritten），所以不会每局多一张卡。
            if (runResetOnBoot && BOOT_FACT.equals(fact)) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastBootResetAt < runResetCooldownMs) {
                    // 页面重连会连发几条：冷却窗口内不重开，否则冷开场会被连说两三遍
                    log.info("script: 开机事实在冷却窗口内（距上次 {}ms < {}ms），本轮不重开台词闸门",
                            nowMs - lastBootResetAt, runResetCooldownMs);
                } else {
                    lastBootResetAt = nowMs;
                    script.resetStory();
                    log.info("script: 开机（{}）⇒ 视作新一局，台词可重说（记忆不重写）", fact);
                }
            }
            // ② 放走"在等这枚 fact"的 beat（台词表的 after.sentinel，比如 S7 等 arg.cult_truth）
            releaseSentinels(fact);
            // ③ 再判这次命中的
            var fires = script.onFact(fact, System.currentTimeMillis());
            int queued = 0;
            for (var fire : fires) {
                if (fire.sentinel() != null || fire.delayMs() > 0) {
                    hold(fire, System.currentTimeMillis());
                } else {
                    queued += deliver(fire);
                }
            }
            if (queued > 0) {
                log.debug("script: fact={} 命中 {} 条 beat，立即入队 {} 句", fact, fires.size(), queued);
            } else if (!fires.isEmpty()) {
                log.info("script: fact={} 命中 {} 条 beat，等延时/哨兵后再上屏", fact, fires.size());
            }
            if (!fires.isEmpty() && scriptStore != null) {
                // 只把快照交给 store：真正的磁盘 IO 在 store 的写线程里，会话线程不等
                scriptStore.save(script.snapshot());
            }
            // ④ 新事实到了 ⇒ 看看有没有"该由服务端发、但它没发"的下一条（见 StoryBeats）
            if (!inStoryBeats) {
                runStoryBeats();
            }
            // ⑤ 内容层：这枚事实要不要通知客户端重拉工件
            var hooks = content;
            if (hooks != null && fact != null) {
                var types = net.siniplise.noriosbackend.content.ArtifactHooks.artifactTypesFor(fact);
                if (!types.isEmpty()) {
                    pushArtifactSignal(types, fact);
                }
            }
            // ⑥ 归档卷：算力到位就逐份恢复
            runRecoveryIfDue();
            // ⑦ 顺手更新存档：开新局强制写一份，其余节流（见 autosave）
            autosave(BOOT_FACT.equals(fact) ? "开新局 " + fact : "fact " + fact,
                    BOOT_FACT.equals(fact));
            return queued;
        }, 0);
    }

    /**
     * 读信/下载补偿：客户端点了「读邮件 / 下载文件」之后，**补发官方本该发的事实**。
     *
     * <h2>为什么非补不可</h2>
     * 本地 exe 的 `mail.read` / `file.download` 是空操作（实测回 `ok=true`，但世界状态不变）。
     * 官方服务端会在这些命令后发 `read_fact` / `download_fact`——
     * 不补的话：邮件永远显示未读、点过的信重开又当新信插一遍、下载目录里看不到文件。
     *
     * <h2>只在会话线程调用</h2>
     * 判定要用当前事实集合（归 loop 所有），补发也要走注入通道。
     */
    private void compensateReadCommand(JsonNode msg) {
        var hooks = content;
        if (hooks == null) {
            return;
        }
        JsonNode cmd = msg.get("cmd");
        if (cmd == null || !cmd.isObject()) {
            // command.request 形态：{type:"event",channel:"manifold.command.request",payload:{command,payload}}
            JsonNode payload = msg.get("payload");
            if (payload != null && payload.isObject()) {
                String command = net.siniplise.noriosbackend.game.GameEvents.text(payload, "command");
                JsonNode inner = payload.get("payload");
                if (command != null && inner != null && inner.isObject()) {
                    cmd = inner.deepCopy();
                    ((tools.jackson.databind.node.ObjectNode) cmd).put("type", command);
                }
            }
        }
        if (cmd == null || !cmd.isObject()) {
            return;
        }
        String type = net.siniplise.noriosbackend.game.GameEvents.text(cmd, "type");
        if (type == null || type.isBlank()) {
            return;
        }
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        for (String k : new String[] {"mailId", "fileId", "threadId", "messageId", "artifactId",
                "lookup_key", "id"}) {
            String v = net.siniplise.noriosbackend.game.GameEvents.text(cmd, k);
            if (v != null && !v.isBlank()) {
                fields.put(k, v);
            }
        }
        java.util.List<String> facts;
        try {
            facts = hooks.compensationFacts(type, fields, factsView()::has);
        } catch (RuntimeException e) {
            log.error(Critical.CRITICAL, "content: 读补偿判定失败（这是代码 bug）", e);
            return;
        }
        if (facts.isEmpty()) {
            log.debug("content: {} {} 无需补偿", type, fields);
            return;
        }
        log.info("content: {} {} → 补发 {}", type, fields, facts);
        for (String f : facts) {
            injector.inject(f, "客户端 " + type + "（本地后端是空操作）");
            onFactInLoop(f);   // 本地记账：下一帧不再重复补，台词引擎也能为它说话
        }
    }

    // ── 内容层：工件失效通知 + 归档卷恢复 ────────────────────────────────

    /**
     * 推一发「工件失效」，让客户端重拉邮件/文件列表。
     *
     * <h2>为什么必须自己推</h2>
     * 客户端只在收到 `manifold.artifacts.invalidated` 时才把所有数据源标记失效并重新拉一次
     * （`onEvent → artifactSignal.all+1`）。官方服务端天然会带这个事件，本地 exe 不一定带；
     * 不推的话：事实已经变了、列表还是旧的 —— 玩家看到"新邮件不出现"，只能刷新页面。
     *
     * <h2>为什么 1.5 秒后再推一次</h2>
     * 第一发往往和"事实刚落地"同一帧到达，客户端的取数可能还在路上；补一发最省事。
     * 与 Node 版（`setTimeout(...,1500)`）一致。
     */
    private void pushArtifactSignal(java.util.List<String> types, String why) {
        if (types == null || types.isEmpty()) {
            return;
        }
        sendArtifactInvalidate(types, why);
        reactor.core.publisher.Mono.delay(java.time.Duration.ofMillis(1500))
                .subscribe(t -> loop.submit(() -> {
                    sendArtifactInvalidate(types, why + " +1.5s");
                    return null;
                }));
    }

    /** 真正发那一帧。手拼 JSON：两个变量都受控，与 InjectorHolder.inject 同理由。 */
    private void sendArtifactInvalidate(java.util.List<String> types, String why) {
        String reason = (why == null ? "" : why.replace("\"", "'")) + " [" + String.join(",", types) + "]";
        String json = "{\"type\":\"event\",\"channel\":\"manifold.artifacts.invalidated\","
                + "\"payload\":{\"reason\":\"" + reason + "\"}}";
        boolean ok = injector.injectRaw(json);
        log.debug("content: 工件失效 {} → {}（{}）", types, ok ? "已推" : "无可发连接", why);
    }

    /**
     * 归档卷按算力恢复（对应 Node 版 `runRecovery`）。
     *
     * <p>官方在 `idle.sync` 时按算力把 sealed 卷逐份「恢复」（发 `recover.*` 事实）。
     * 本地 exe 没有这个进程 ⇒ 归档区永远出不来、QFR 面板也不亮。
     *
     * <p>**必须先装 QFR**：未装时即使算力够也不该补发，否则面板会提前亮起来（Node 版同判据）。
     * 节流 1.5 秒：这个函数跟着每条事实与定时器走，不节流会连发。
     */
    private void runRecoveryIfDue() {
        var hooks = content;
        if (hooks == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastRecoveryAt < 1500) {
            return;
        }
        lastRecoveryAt = now;
        java.util.List<String> due;
        try {
            due = hooks.recoverable(factsView()::has, maxCompute);
        } catch (RuntimeException e) {
            log.error(Critical.CRITICAL, "content: 归档卷恢复判定失败（这是代码 bug）", e);
            return;
        }
        for (String fact : due) {
            boolean sent = injector.inject(fact, "归档区按算力恢复");
            log.info("content: 恢复密封卷 fact={} {}（maxCompute={}）", fact, sent ? "已发上游" : "上游不可用",
                    maxCompute);
            onFactInLoop(fact);   // 本地也记账，否则下一轮还算它没恢复
        }
    }

    /**
     * 存一份记忆快照（在 saveWriter 线程上跑）。
     *
     * <h2>为什么只跟"强制存档"走、还额外节流 5 分钟</h2>
     * 记忆是 300KB 级的整份状态。跟 30 秒一次的自动存档一起写，等于每分钟往磁盘上拍 600KB；
     * 而记忆的变化比世界状态慢得多（一段对话才动一点）。所以：开新局/离开卡带/登录时各存一份，
     * 中间至少隔 5 分钟。
     *
     * <h2>拉不到就不写</h2>
     * 人格服务没起时 {@link net.siniplise.noriosbackend.save.MemoryStore#snapshot} 返回 false，
     * **保留旧快照**——用一份空记忆覆盖掉真记忆是最坏的失败方式。
     */
    private void maybeSnapshotMemory(String memoryId, String slug, boolean force) {
        var store = memories;
        if (store == null || memoryId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && now - lastMemorySnapshotAt < MEMORY_SNAPSHOT_GAP_MS) {
            return;
        }
        lastMemorySnapshotAt = now;
        store.snapshot(memoryId, slug);
    }

    /** 上次跑归档恢复的时刻（节流）。只在会话线程访问。 */
    private long lastRecoveryAt;

    /**
     * 自动存档：把当前 world + fact + 台词闸门写进**当前账号**的存档。
     *
     * <h2>为什么必须有它</h2>
     * 之前只有 {@code POST /api/saves} 会写存档，而游戏本身从不调它
     * ⇒ 每个账号都是"无存档" ⇒ 管理页的「备份 / 删除」永远是灰的（用户 2026-11-01 报的就是这个）。
     *
     * <h2>什么时候存</h2>
     * <ul>
     *   <li>开新局（{@code boot.completed}）——**强制**，这局从头开始就该有一份；</li>
     *   <li>离开卡带 —— **强制**，那是最有信息量的时刻（这一局打完了）；</li>
     *   <li>其它 fact —— 节流到 30 秒一次，跟着剧情推进慢慢更新。</li>
     * </ul>
     *
     * <h2>为什么快照在这里、写盘不在</h2>
     * 快照必须在会话线程（状态归它所有）；写盘不能，否则一次磁盘抖动就冻住整条会话。
     * 所以这里只取快照，丢给 {@link #saveWriter}（单线程，天然串行，不会两个存档交叉写）。
     */
    private void autosave(String reason, boolean force) {
        var store = accounts;
        String uuid = activeAccount;
        if (store == null || uuid == null) {
            return;   // 没挂账号存储 / 没人登录 —— 很正常（单测、或还没登录）
        }
        long now = System.currentTimeMillis();
        if (!force && now - lastAutoSaveAt < AUTO_SAVE_MIN_GAP_MS) {
            return;
        }
        lastAutoSaveAt = now;
        try {
            var life = lifecycle.snapshot();
            var scriptSnap = script.snapshot();
            net.siniplise.noriosbackend.save.SaveGame game =
                    net.siniplise.noriosbackend.save.SaveGame.of(1, "0.1.0-SNAPSHOT",
                            "", "unknown", "",
                            new net.siniplise.noriosbackend.save.SaveGame.Session(
                                    life.phase(), life.cartridge(), life.ended(), life.seq(),
                                    List.copyOf(life.facts())),
                            net.siniplise.noriosbackend.save.SaveGame.Script.from(scriptSnap),
                            // ★ 以前这里写 List.of() —— 存档里"排队中的台词"永远是空的，
                            //   读档后那几句就永久丢了。现在取真实快照（只读，不取走）。
                            net.siniplise.noriosbackend.save.SaveGame.Speech.fromLines(
                                    speech.snapshotPending(), speech.epoch()),
                            // 记忆不在存档里（用户决定）：只留一句指路
                            new net.siniplise.noriosbackend.save.SaveGame.PersonaRef(
                                    "", "", "自动存档（" + reason + "）：只含 world 与 fact",
                                    memoryIdOf(uuid)));
            // 账户=世界 重设计（2026-12-25）：人格记忆已改为 accounts/<uuid>/persona/state.json，
            // 旧的 25503 记忆快照链不再跟随自动存档跑（否则每次强制存档都会拉不到而刷 WARN）。
            saveWriter.execute(() -> {
                try {
                    store.putSave(uuid, game);
                } catch (RuntimeException e) {
                    log.error(Critical.CRITICAL, "save: 自动存档失败（账号 " + uuid + "）", e);
                }
            });
            log.debug("save: 自动存档入队（{}）→ {}", reason, uuid);
        } catch (RuntimeException e) {
            log.error(Critical.CRITICAL, "save: 自动存档快照失败（" + reason + "）", e);
        }
    }

    /**
     * 等自动存档队列把在途的写入跑完。
     *
     * <p>抹除 / 删档之前必须等：{@link #autosave} 是丢给 {@code saveWriter} 线程异步写的，
     * 异步写落在删除之后就会把刚删掉的 {@code save.json} 又写回来。
     */
    public void flushSaves() {
        try {
            saveWriter.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("save: 等待自动存档落盘被中断");
        } catch (Exception e) {
            log.warn("save: 等待自动存档落盘失败: {}", e.toString());
        }
    }

    // ── 派生事实（StoryBeats）────────────────────────────────────────────
    /**
     * 判一遍"现在该补发哪些服务端事实"，发出去并**喂回本地**。
     *
     * <p>为什么要喂回本地：补发的 fact 是"世界上真的发生了这件事"，
     * 所以它既要发上游（让客户端播过场/解锁邮件），也要进我们自己的 facts 与台词引擎
     * （否则"补发了 system.repaired 却不说话"）。
     *
     * <p>为什么用循环而不是递归：一张表里可能有 A→B→C 的链，
     * 递归会一层层加深且难看出边界；这里最多走 {@value #STORY_CHAIN_LIMIT} 轮，
     * 表写成自环也只转 32 圈就停（不会把会话线程卡死）。
     */
    private void runStoryBeats() {
        if (!storyBeatsOn) {
            return;
        }
        inStoryBeats = true;
        try {
            for (int round = 0; round < STORY_CHAIN_LIMIT; round++) {
                var due = storyBeats.tick(factsView(), this::factAtOf, System.currentTimeMillis());
                if (due.isEmpty()) {
                    break;
                }
                for (var f : due) {
                    boolean sent = injector.inject(f.fact(), "剧情补发 — " + f.why());
                    log.info("story: 补发 fact={} {} — {}", f.fact(), sent ? "已发上游" : "上游不可用", f.why());
                    // 本地也记账：不然 ① 下一条规则看不到它 ② 台词引擎不会说话
                    onFactInLoop(f.fact());
                }
            }
        } finally {
            inStoryBeats = false;
        }
        armStoryTimer();
    }

    /** 规则表要"src 什么时候入库"；查不到返回 0（= 当作刚到，不再等）。 */
    private long factAtOf(String fact) {
        Long at = factAt.get(fact);
        return at == null ? 0L : at;
    }

    /** 给"还没到点的规则"排一次性定时器。没有待等项就**不排**（空闲时零开销）。 */
    private void armStoryTimer() {
        if (storyTimerRunning || !storyBeatsOn) {
            return;
        }
        long due = storyBeats.nextDueInMs(factsView(), this::factAtOf, System.currentTimeMillis());
        if (due <= 0) {
            return;
        }
        storyTimerRunning = true;
        // 上限 60s：更长的等待（如 30s 那条）到点后会重新排一次，行为一样但不会挂一个超长定时器
        long wait = Math.min(due + 40, 60_000);
        reactor.core.publisher.Mono.delay(java.time.Duration.ofMillis(wait))
                .subscribe(t -> loop.submit(() -> {
                    storyTimerRunning = false;
                    runStoryBeats();
                    return null;
                }));
    }

    /** 事实集合视图（给 StoryBeats 用）。只在会话线程调用。 */
    private net.siniplise.noriosbackend.story.StoryBeats.Facts factsView() {
        var snapshot = lifecycle.snapshot();
        return new net.siniplise.noriosbackend.story.StoryBeats.Facts() {
            @Override
            public boolean has(String fact) {
                return fact != null && snapshot.facts().contains(fact);
            }

            @Override
            public int maxCompute() {
                return maxCompute;
            }
        };
    }

    /**
     * 记下算力上限（{@code variables.idle.maxCompute}）。
     *
     * <p>**只升不降**：官方这个值只增，降下去通常是回灌了旧快照，
     * 跟着降会让"算力已够解锁某封邮件"的判断来回翻。
     */
    private void noteMaxCompute(int value) {
        if (value < 0 || value <= maxCompute) {
            return;
        }
        maxCompute = value;
        log.debug("story: maxCompute → {}", value);
    }

    /**
     * 真正把一条 beat 变成"切幕 + 台词入队 + 记忆写入"。
     *
     * @return 入队的句数
     */
    private int deliver(ScriptEngine.Fire fire) {
        ensureAct(fire.beat().act());
        int queued = 0;
        for (int i = 0; i < fire.lines().size(); i++) {
            enqueueLine(new SpeechQueue.Line(
                    fire.beat().id(), i, fire.lines().size(),
                    fire.lines().get(i), fire.beat().emotion()));
            queued++;
        }
        if (persona == null) {
            return queued;
        }
        // 首次带 memory（建卡）；repeatable 的后续触发只上屏（transient）
        if (fire.writeMemory()) {
            writeMemorySafe(ScriptLineWrite.firstTime(fire.beat().id(), fire.beat().emotion(),
                    fire.lines(), fire.memory(), fire.memoryImportance()));
        } else if (fire.beat().repeatable() && !fire.lines().isEmpty()) {
            writeMemorySafe(ScriptLineWrite.repeatOnly(fire.beat().id(), fire.beat().emotion(),
                    fire.lines()));
        }
        return queued;
    }

    /** 记忆写入是**旁路**：失败只记日志，绝不影响已经入队的台词。 */
    private void writeMemorySafe(ScriptLineWrite write) {
        persona.writeScriptLine(write)
                .onErrorResume(e -> {
                    log.warn("script: 记忆写入失败 beat={}（旁路）: {}", write.beat(), e.toString());
                    return Mono.empty();
                })
                .subscribe();
    }

    /**
     * 切幕：{@code beat.act > 0} 时才切，且同一幕只切一次。
     *
     * <p>JS 侧的顺序是"① 切 act → ② 注入记忆 → ③ 上屏"，反了会让人设/记忆错位。
     * 这里同样先发 {@code /act}、再发 {@code /nori-scriptline}，两者进同一个 WebClient 管道，
     * 到达顺序与发出顺序一致；台词上屏不依赖它们任何一方，所以不用等。
     */
    private void ensureAct(int act) {
        if (act <= 0 || act == storyAct || persona == null) {
            return;
        }
        int previous = storyAct;
        storyAct = act;   // 先记账（本字段只在 loop 线程读写，不会和别人抢）
        log.info("script: 切幕 {} → {}（她之后按这一幕的标准记忆说话）", previous, act);
        persona.switchAct(act)
                .onErrorResume(e -> {
                    log.warn("script: 切幕 {} 失败（旁路，台词照说）: {}", act, e.toString());
                    return Mono.empty();
                })
                .subscribe();
    }

    /** 把这条 beat 挂起来，等延时到 / 等哨兵 fact。 */
    private void hold(ScriptEngine.Fire fire, long nowMs) {
        long dueAt = fire.sentinel() == null ? nowMs + Math.max(0, fire.delayMs()) : 0;
        pendingBeats.add(new PendingBeat(fire, dueAt, fire.sentinel()));
        log.debug("script: beat={} 挂起（delay={}ms sentinel={}）",
                fire.beat().id(), fire.delayMs(), fire.sentinel());
        ensureBeatTicker();
    }

    /**
     * 某枚 fact 出现 ⇒ 放走正在等它的 beat。
     *
     * <p>这是台词表 {@code after.sentinel} 的语义（"等某件事发生才继续"）：
     * S7 的「全海之下解锁后」就是在等 {@code arg.cult_truth}——不等的话，
     * 她会在还没读到真相时先说"好多深奥的语言和知识"，前后矛盾。
     *
     * <p>「邮件等待」也走这条路：邮件解锁本身是一枚 fact，等它到了才说下一句。
     */
    private void releaseSentinels(String fact) {
        if (pendingBeats.isEmpty() || fact == null) {
            return;
        }
        List<PendingBeat> ready = new ArrayList<>();
        for (PendingBeat p : pendingBeats) {
            if (fact.equals(p.sentinel())) {
                ready.add(p);
            }
        }
        for (PendingBeat p : ready) {
            pendingBeats.remove(p);
            log.info("script: 哨兵 {} 到达 → 放行 beat={}", fact, p.fire().beat().id());
            deliver(p.fire());
        }
    }

    /** 到点检查：把延时到期的 beat 放走。 */
    private void tickBeats() {
        if (pendingBeats.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<PendingBeat> due = new ArrayList<>();
        for (PendingBeat p : pendingBeats) {
            if (p.sentinel() == null && now >= p.dueAt()) {
                due.add(p);
            }
        }
        for (PendingBeat p : due) {
            pendingBeats.remove(p);
            log.debug("script: 延时到 → 放行 beat={}", p.fire().beat().id());
            deliver(p.fire());
        }
    }

    /**
     * 确保"到点检查"在跑。
     *
     * <p>**只在有挂起项时才排下一拍**，挂起清空了就自然停——不是常驻轮询。
     * 用 {@code Mono.delay} 而不是 sleep：这里在会话线程上，睡一下就冻住整条会话。
     */
    private void ensureBeatTicker() {
        if (beatTickerRunning || pendingBeats.isEmpty()) {
            return;
        }
        beatTickerRunning = true;
        reactor.core.publisher.Mono.delay(java.time.Duration.ofMillis(BEAT_TICK_MS))
                .subscribe(t -> loop.submit(() -> {
                    beatTickerRunning = false;
                    tickBeats();
                    ensureBeatTicker();
                    return null;
                }));
    }

    /** 新一局：清台词闸门（台词重说），保留记忆标记。 */
    public CompletableFuture<Void> resetStory() {
        return onLoop(() -> {
            script.resetStory();
            // 挂起中的 beat 属于上一局，跟着一起清（否则新局会突然补说旧局的话）
            if (!pendingBeats.isEmpty()) {
                log.info("script: 换局，丢弃 {} 条挂起的 beat", pendingBeats.size());
                pendingBeats.clear();
            }
            // 换局也要落盘：否则重启后会把已经清掉的闸门又"恢复"回来
            if (scriptStore != null) {
                scriptStore.save(script.snapshot());
            }
            return null;
        });
    }

    /**
     * 观察一条服务端帧（WS 文本帧）。**只读解析，不参与转发**。
     *
     * <p>这里承担两件事：
     * <ol>
     *   <li><b>游戏事件</b>：喂给 {@link GestureRuntime} 判四枚超限手势（Q22）。</li>
     *   <li><b>换局</b>：`cartridge_unmounted` 到达后 ① 软清空语音队列（当前句说完、其余丢弃）；
     *       ② 只有真的丢了东西才通报人格（`/game-note`，只记不答）。</li>
     * </ol>
     * 条件通报很关键——每退出一次就往记忆里塞一条"被截断"，她的记忆会被噪音填满。
     *
     * <p><b>顺序</b>：先喂 lifecycle（facts 会更新，`qfr.installed` 门控要用），再判手势。
     * 反过来会让"这一帧刚到、她刚装上 QFR"的那枚 fact 被旧快照拦下。
     *
     * @return 是否发生了换局（ended 由 false 变 true）
     */
    public CompletableFuture<Boolean> observeFrame(String rawText) {
        // ★ 兜底：这是**所有下行帧的总入口**，里面任何未预期异常都会让"她不动/台词不出"，
        //   而调用方（WS 转发）只关心"别断连接"。不兜底的话异常会被 future 吞掉 —— 静默。
        return onLoop(() -> FatalGuard.call("observeFrame（下行帧处理）", () -> {
            boolean wasEnded = lifecycle.snapshot().ended();
            boolean changed = lifecycle.observeFrame(rawText);
            dispatchGame(rawText);
            if (driver != null) {
                // 驱动自己管记账（heads/playerSide）与开关，异常一律吞掉：一条脏帧不能打断帧流
                try {
                    driver.observe(rawText);
                } catch (RuntimeException e) {
                    // ★ 这里用 CRTL 而不是 warn/debug：驱动里的异常都是**代码 bug**（不是网络问题），
                    //   而且后果是"她完全不动"。之前吞成 debug 导致排查了两轮，绝不再犯。
                    log.error(Critical.CRITICAL,
                            "game: 驱动观察失败（她这一帧不会动）—— 这是代码 bug，不是网络问题", e);
                }
            }
            if (!changed || wasEnded || !lifecycle.snapshot().ended()) {
                return false;
            }
            // 换局：画布也要清（否则新一局会带着上一局的画去猜）
            picBoard.reset();
            // 离开卡带是最有信息量的时刻（这一局打完了）⇒ 强制存一份再把它清掉
            autosave("离开卡带", true);
            // 换局：软清空（保留正在播的那句）
            String cart = lifecycle.snapshot().cartridge();
            int dropped = speech.softReset();
            ttsPrefetch.clear();   // 丢掉的句子不会再被取走，预取音频一并清掉
            if (dropped > 0 && persona != null) {
                persona.gameNote(cart, dropped)
                        .onErrorResume(e -> {
                            log.warn("cartridge: 通报截断失败 cart={} dropped={}: {}", cart, dropped, e.toString());
                            return Mono.empty();
                        })
                        .subscribe();
            }
            log.info("cartridge: 换局 cart={} 丢弃 {} 句（{}）", cart, dropped,
                    dropped > 0 ? "已通报人格" : "队列为空，未通报");
            return true;
        }, false));
    }

    /**
     * 观察一条**上行**帧（浏览器 → 上游）。
     *
     * <p>只有你画我猜需要它：玩家的笔画是通过 `submitStrokeBatch` 命令发上去的，
     * 而服务端的 `gameState` 里**没有"这张画长什么样"**——要喂图给视觉模型，只能自己攒。
     *
     * <p><b>性能</b>：上行帧在玩家画画时很密（每秒几十帧）。这里先用一次便宜的
     * {@code contains} 预筛（在 reactor 线程做，不进 loop），只有笔画帧才排进会话线程。
     * 否则会给串行的 loop 塞进大量无关任务，连累下行帧的处理。
     *
     * <p>**不返回结果**：观察是旁路，失败也不能影响转发。
     */
    public void observeUpstreamFrame(String rawText) {
        if (rawText == null || rawText.length() < 16) {
            return;
        }
        // 上行命令里有两类我们需要旁路记下：
        //   · submitStrokeBatch —— 你画我猜的笔画（服务端不回传"这张画长什么样"）
        //   · submitClue        —— 森林寻宝的提示词（gameState 里**没有**，history 开局又为空）
        //   · client.emitFact   —— **剧情钩子的主入口**：客户端自己上报的事实
        //                          （boot.completed / system.repaired / virus.cleared / touch.* …）
        boolean isStroke = rawText.contains("submitStrokeBatch");
        boolean isClue = rawText.contains("submitClue");
        boolean isFact = rawText.contains("client.emitFact");
        // 读信/下载/开件：本地 exe 对这些命令是**空操作**（回 ok=true 但不改世界状态），
        // 官方会跟着发 read_fact / download_fact。这里先做一次便宜的字符串预筛，
        // 命中才排进 loop 解析（上行帧很密，不能每帧都解析）。
        boolean isReadCmd = rawText.contains(".read\"") || rawText.contains(".download\"")
                || rawText.contains(".open\"") || rawText.contains(".fetch\"");
        if (!isStroke && !isClue && !isFact && !isReadCmd) {
            return;
        }
        onLoop(() -> FatalGuard.call("observeUpstreamFrame（上行帧处理）", () -> {
            JsonNode msg;
            try {
                msg = MAPPER.readTree(rawText);
            } catch (RuntimeException e) {
                log.warn("pic: 上行帧不是合法 JSON，丢弃: {}", rawText.length() > 120
                        ? rawText.substring(0, 120) + "…" : rawText);
                return null;
            }
            if (isReadCmd) {
                compensateReadCommand(msg);
            }
            if (isFact) {
                // 形状（对齐 nori_proxy.js）：{type:"dispatch", cmd:{type:"client.emitFact", factId:"…"}}
                JsonNode cmd = msg.get("cmd");
                String fact = (cmd != null && cmd.isObject())
                        ? net.siniplise.noriosbackend.game.GameEvents.text(cmd, "factId") : null;
                if (fact == null && cmd != null && cmd.isObject()) {
                    fact = net.siniplise.noriosbackend.game.GameEvents.text(cmd, "fact");
                }
                if (fact != null && !fact.isBlank()) {
                    log.debug("script: 客户端上报 fact={}", fact);
                    onFactInLoop(fact);
                }
            }
            if (isStroke) {
                JsonNode batch = strokeBatchOf(msg);
                if (batch != null) {
                    picBoard.addBatch(batch);
                    log.debug("pic: 已攒 {} 笔", picBoard.strokeCount());
                    // 笔画到达就直接考虑"她要不要猜"，不等上游广播（笔画是上行命令，未必触发 transition）
                    if (driver != null) {
                        driver.pictureChanged();
                    }
                }
            }
            if (isClue && driver != null) {
                JsonNode clue = clueOf(msg);
                if (clue != null) {
                    JsonNode w = clue.get("word");
                    JsonNode c = clue.get("count");
                    if (w != null && !w.isNull() && !w.isArray() && !w.isObject()) {
                        driver.noteClue(w.asString(),
                                (c != null && c.isNumber()) ? c.asInt() : 1);
                    }
                }
            }
            return null;
        }, null)).exceptionally(e -> {
            // FatalGuard 已经吃掉了 Throwable，走到这里基本只剩"loop 被关掉"这类调度问题
            log.error(Critical.CRITICAL,
                    "pic: 上行观察调度失败（这张画的笔画会缺一段）", e);
            return null;
        });
    }

    /**
     * 从上行消息里挖出 {@code clue} 对象（{@code {word, count}}）。
     *
     * <p>兼容 `{cmd:{type:"submitClue", clue:{…}}}` 和 `{type:"submitClue", clue:{…}}` 两种封装——
     * 和 {@link #strokeBatchOf} 同样的理由：玩家命令的封装方式没有文档，两个位置都找。
     */
    private static JsonNode clueOf(JsonNode msg) {
        if (msg == null || !msg.isObject()) {
            return null;
        }
        JsonNode cmd = msg.get("cmd");
        if (cmd != null && cmd.isObject()) {
            JsonNode c = cmd.get("clue");
            if (c != null && c.isObject()) {
                return c;
            }
        }
        JsonNode c = msg.get("clue");
        return (c != null && c.isObject()) ? c : null;
    }

    /**
     * 从上行消息里挖出 {@code batch}（你画我猜的笔画）。
     *
     * <p>兼容两种封装：`{type:"dispatch", cmd:{type:"submitStrokeBatch", batch:[…]}}`
     * 和直接 `{type:"submitStrokeBatch", batch:[…]}`。玩家命令的封装方式我们没有文档，
     * 所以两个位置都找——多找一处不会错，找少了整张图就永远是空的。
     */
    private static JsonNode strokeBatchOf(JsonNode msg) {
        if (msg == null || !msg.isObject()) {
            return null;
        }
        JsonNode cmd = msg.get("cmd");
        if (cmd != null && cmd.isObject()) {
            JsonNode b = cmd.get("batch");
            if (b != null && b.isArray()) {
                return b;
            }
        }
        JsonNode b = msg.get("batch");
        return (b != null && b.isArray()) ? b : null;
    }

    /** 供驱动/测试：当前画布。 */
    public net.siniplise.noriosbackend.game.pictionary.PictionaryBoard pictureBoard() {
        return picBoard;
    }

    /** 从一帧里挖 {@code maxCompute}（世界状态回灌 / idle.sync 都带）。宽容：挖不到就算了。 */
    private void noteWorldVars(JsonNode node) {
        JsonNode vars = node.get("variables");
        JsonNode idle = (vars != null && vars.isObject()) ? vars.get("idle") : node.get("idle");
        if (idle == null || !idle.isObject()) {
            return;
        }
        JsonNode mc = idle.get("maxCompute");
        if (mc != null && mc.isNumber()) {
            noteMaxCompute(mc.asInt());
        }
    }

    /**
     * 从一帧文本里挑出游戏相关消息，喂给手势判定。
     *
     * <p>只在 loop 线程调用。解析失败一律静默——这一层绝不能因为一条畸形帧打断帧流。
     */
    private void dispatchGame(String rawText) {
        if (rawText == null || rawText.length() < 2 || rawText.charAt(0) != '{') {
            return;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(rawText);
        } catch (RuntimeException e) {
            return;
        }
        if (node == null || !node.isObject()) {
            return;
        }
        // 算力上限藏在世界状态里（`variables.idle.maxCompute` 或顶层 `idle.maxCompute`），
        // 第一封求助邮件的放行判据要用它。放在 switch 之前：它不是任何一种"type"。
        noteWorldVars(node);
        String type = net.siniplise.noriosbackend.game.GameEvents.text(node, "type");
        if (type == null) {
            return;
        }
        // worldId：有的消息在顶层，有的裹在 world 里
        String w = net.siniplise.noriosbackend.game.GameEvents.text(node, "worldId");
        if (w == null) {
            JsonNode world = node.get("world");
            if (world != null && world.isObject()) {
                w = net.siniplise.noriosbackend.game.GameEvents.text(world, "worldId");
            }
        }
        if (w != null && !w.isEmpty()) {
            worldId = w;
        }

        switch (type) {
            case "runtime_transition" -> {
                String cart = net.siniplise.noriosbackend.game.GameEvents.text(node, "cartridgeId");
                JsonNode tr = node.get("transition");
                if (cart == null || tr == null || !tr.isObject()) {
                    return;
                }
                GestureRuntime.Outcome out = gesture.onTransition(worldId, cart, tr);
                for (GestureRuntime.Fired f : out.fired()) {
                    log.info("game: 手势命中 {} — {}", f.fact(), f.why());
                    // ★ 剧情钩子的入口之一：手势 fact 进了引擎，她才会为"她的车吃掉了你的后"
                    //   说那三句（台词表 gesture_chess）。原先这里只有一句注释、没有调用，
                    //   所以四枚手势注入了 fact、台词表里也写着词，却**从来没有出过声**。
                    //   这里已经在 loop 上，直接调同步版本（再套一层 onFact 会自己等自己）。
                    onFactInLoop(f.fact());
                }
                if (out.started() || out.over()) {
                    log.debug("game: cart={} started={} over={} 手势 {}", cart, out.started(), out.over(),
                            gesture.progressText());
                }
            }
            case "cartridge_mounted", "cartridge_unmounted" -> {
                String cart = net.siniplise.noriosbackend.game.GameEvents.text(node, "cartridgeId");
                gesture.setCartridge("cartridge_unmounted".equals(type) ? null : cart);
            }
            case "world_joined" -> {
                // 进世界时把已挂载的卡带同步过来，免得第一帧 transition 因为 cart 为 null 被忽略
                JsonNode world = node.get("world");
                JsonNode mounted = world == null ? null : world.get("mountedCartridges");
                if (mounted != null && mounted.isArray() && !mounted.isEmpty()) {
                    String last = null;
                    for (JsonNode mc : mounted) {
                        String id = net.siniplise.noriosbackend.game.GameEvents.text(mc, "cartridgeId");
                        if (id != null && !"manifold.web".equals(id) && !"chat".equals(id)) {
                            last = id;
                        }
                    }
                    if (last != null) {
                        gesture.setCartridge(last);
                    }
                }
            }
            default -> {
                // 其它消息与手势判定无关
            }
        }
    }

    /**
     * 从存档恢复（读档）。
     *
     * <p><b>顺序是有讲究的</b>：`script → lifecycle → speech`。
     * 先恢复台词闸门（否则接下来触发的 fact 会用旧闸门判断），再恢复生命周期（facts 决定 petGate），
     * 最后塞回待播队列。反过来做的话，恢复 lifecycle 时 facts 会覆盖刚恢复的闸门状态。
     *
     * <p>恢复后立刻落盘一次：读档本身就该是一个新的"当前状态"，
     * 不能等下一次 fact 触发才写。
     */
    public CompletableFuture<Void> restoreFrom(net.siniplise.noriosbackend.save.SaveGame game) {
        if (game == null || !game.readableByThisVersion()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("存档不可读"));
        }
        return onLoop(() -> {
            restoreInLoop(game);
            return null;
        });
    }

    /**
     * 为某个账号打开世界：有档就读档、没档就开新局，并把 arcade 侧事实同步过去。
     *
     * <p>登录/切换账号都走这里。以前登录只做 {@code setActiveAccount} + 立即存档，
     * 结果是用**当前会话的世界**覆盖这个账号的旧档；新账号则继承上一个账号的进度。
     */
    public CompletableFuture<Void> openWorld(String uuid) {
        return onLoop(() -> {
            if (uuid == null || uuid.isBlank()) {
                activeAccount = null;
                resetWorldInLoop("未登录");
                return null;
            }
            String current = activeAccount;
            if (current != null && !current.equals(uuid)) {
                // 单进程同一时刻只服务一个账户：顶号被拒绝，先登出/解除锁再登另一个
                throw new IllegalStateException("已有账户在使用（" + current + "），请先退出该账户");
            }
            activeAccount = uuid;
            // 换账号 / 重登录后重新按世界的第一幕对齐人格幕次（旧 storyAct 不能带到新世界）
            storyAct = 0;
            var store = accounts;
            var p = personaService;
            if (p != null && store != null) {
                p.switchAccount(store.personaStateFile(uuid));
            }
            net.siniplise.noriosbackend.save.SaveGame save =
                    store == null ? null : store.save(uuid).orElse(null);
            if (save != null && save.readableByThisVersion()) {
                restoreInLoop(save);
            } else {
                resetWorldInLoop("新账号");
            }
            return null;
        });
    }

    /** 登出：清掉当前账号并把世界重置成空局（存档留在磁盘上，登录回来再读）。 */
    public CompletableFuture<Void> closeWorld() {
        return onLoop(() -> {
            if (activeAccount != null) {
                autosave("登出", true);   // 离开前把这个世界存好（再清世界）
                flushSaves();             // 等它真的落盘再返回，免得后面的抹除被异步写回
            }
            activeAccount = null;
            var p = personaService;
            if (p != null) {
                p.unload();   // 人格先落盘再解绑
            }
            resetWorldInLoop("登出");
            return null;
        });
    }

    /** 由 gateway 在本地 WS 就绪时挂上：把 knownFacts / 世界投影同步成这个账号的。 */
    public void attachArcadeReset(java.util.function.Consumer<Set<String>> reset) {
        this.arcadeReset = reset;
    }

    /**
     * 本地 WS 的 Signal 登录成功后补发 fact。
     *
     * <p>官方是服务端发 `signal_daniel.unlocked`；本地模式没有上游，直接记账。
     * 排到 loop 上执行：事实是会话线程的资产，别的线程不能直接改。
     */
    public CompletableFuture<Void> acceptServerFact(String factId) {
        return onLoop(() -> {
            onFactInLoop(factId);
            return null;
        });
    }

    /**
     * 当前会话事实的只读快照。
     *
     * <p>必须排到 loop 上取：{@link LifecycleMachine#snapshot()} 有属主线程断言，
     * 从 WS receive 线程直接调用会抛异常并断开连接。
     */
    public CompletableFuture<Set<String>> factsSnapshot() {
        return onLoop(() -> new LinkedHashSet<>(lifecycle.snapshot().facts()));
    }

    /**
     * 把「当前世界」整个清掉（facts / 台词闸门 / StoryBeats / arcade 事实投影），
     * 给 admin 的 `reset-facts` 用。全 Java 模式下没有 25503 的
     * {@code nori_llm_state.json} 可改，只能清这里；不动人格记忆。
     */
    public CompletableFuture<Void> resetWorld(String reason) {
        return onLoop(() -> {
            resetWorldInLoop(reason);
            return null;
        });
    }

    /**
     * 「抹除 Nori 的记忆」：当前账号的世界 + 人格整个抹掉，再以全新 ColdOpen 开局。
     *
     * <p>删的是 {@code persona/}、{@code save.json}、{@code save.bak.json}、{@code backups/}、
     * 旧 {@code memory/}，并把 {@code worldEpoch + 1}（见 {@link AccountStore#eraseWorldData(String)}）。
     * 账号外壳（email / uuid / slug / createdAt）保留，所以还能再登录；但世界与经历**无法恢复**。
     *
     * <p>人格必须先在内存里卸掉再删盘：{@link PersonaService#unload()} 会把状态落盘，
     * 先删再卸会把刚抹掉的内容又写回去。
     *
     * @return 抹除后的 worldId（前端 {@code web_world_reset_ack.worldId} 用）
     */
    public CompletableFuture<String> eraseWorld(String reason) {
        return onLoop(() -> {
            String uuid = activeAccount;
            if (uuid == null) {
                throw new IllegalStateException("未登录，不能抹除世界");
            }
            var store = accounts;
            if (store == null) {
                throw new IllegalStateException("账号存储没挂上，不能抹除世界");
            }
            var p = personaService;
            if (p != null) {
                p.unload();
            }
            resetWorldInLoop(reason);
            flushSaves();   // 先等在途的自动存档落盘，再删档（删完被写回就会留下幽灵存档）
            var next = store.eraseWorldData(uuid);
            if (p != null) {
                p.switchAccount(store.personaStateFile(uuid));   // 新 epoch 的空人格
            }
            log.info("session: 已抹除账号 {} 的世界与人格 → {}（epoch {}）",
                    uuid, next.worldId(), next.worldEpoch());
            return next.worldId();
        });
    }

    /**
     * 只重置当前账号的人格（记忆 / 情绪 / 印象卡），保留世界存档与 worldEpoch。
     *
     * <p>管理端「重置记忆」的排障入口；不是玩家的抹除路径（那条走 {@link #eraseWorld(String)}）。
     *
     * @return 有没有活动账号可重置；未登录返回 false
     */
    public CompletableFuture<Boolean> resetPersona(String reason) {
        return onLoop(() -> {
            String uuid = activeAccount;
            var store = accounts;
            if (uuid == null || store == null) {
                return false;
            }
            var p = personaService;
            if (p != null) {
                p.unload();
            }
            store.erasePersona(uuid);
            if (p != null) {
                p.switchAccount(store.personaStateFile(uuid));
            }
            log.info("session: 已重置账号 {} 的人格（{}）", uuid, reason);
            return true;
        });
    }

    private void resetWorldInLoop(String reason) {
        lifecycle.restore("idle", null, false, 0, List.of());
        script.resetStory();
        speech.clearAll();
        storyBeats.reset();
        factAt.clear();
        storyAct = 0;
        lastAutoSaveAt = 0;
        var reset = arcadeReset;
        if (reset != null) {
            reset.accept(Set.of());
        }
        log.info("session: 世界重置 → {}（下一个账号/下一次登录从头开始）", reason);
    }

    private void restoreInLoop(net.siniplise.noriosbackend.save.SaveGame game) {
        script.restore(game.script().toSnapshot());
        var session = game.session();
        lifecycle.restore(session.phase(), session.cartridge(), session.ended(),
                session.seq(), session.facts());
        // 存档里带着已经发生过的事实 ⇒ 派生规则不能把它们再补发一遍
        storyBeats.adopt(new LinkedHashSet<>(session.facts()));
        for (String fact : session.facts()) {
            factAt.putIfAbsent(fact, System.currentTimeMillis());
        }
        List<SpeechQueue.Line> pending = new ArrayList<>();
        if (game.speech() != null) {
            for (var line : game.speech().pending()) {
                pending.add(new SpeechQueue.Line(line.qid(), line.qpart(), line.qof(),
                        line.text(), line.emotion()));
            }
        }
        speech.restore(pending, game.speech() == null ? 0 : game.speech().epoch());
        if (scriptStore != null) {
            scriptStore.save(script.snapshot());
        }
        var reset = arcadeReset;
        if (reset != null) {
            reset.accept(new LinkedHashSet<>(session.facts()));
        }
        log.info("session: 已读档 slot={} phase={} facts={} 待播={}",
                game.slot(), session.phase(), session.facts().size(), pending.size());
    }

    /**
     * 待播语音快照。
     *
     * <p>必须在 loop 上取：队列归会话线程所有，别的线程读它等于读一个正在被改的链表。
     * 这也是为什么 HTTP 手动存档要走 {@code onLoop} 而不是直接读队列。
     */
    public CompletableFuture<net.siniplise.noriosbackend.save.SaveGame.Speech> speechSnapshot() {
        return onLoop(() -> net.siniplise.noriosbackend.save.SaveGame.Speech.fromLines(
                speech.snapshotPending(), speech.epoch()));
    }

    /** 台词状态快照（存档用）。 */
    public CompletableFuture<net.siniplise.noriosbackend.store.ScriptStateSnapshot> scriptSnapshot() {
        return onLoop(script::snapshot);
    }

    /** 观测：台词引擎已落闸的 beat 数。 */
    public CompletableFuture<Integer> scriptDoneCount() {
        return onLoop(script::doneCount);
    }

    /** 新一次回复：chunkId/seq 归零（blockId 从 0 重新数）。 */
    public CompletableFuture<Void> beginReply() {
        return onLoop(() -> {
            framer = new SpeechFramer(UUID.randomUUID(), UUID.randomUUID());
            return null;
        });
    }

    /** 媒体通道是否在线。 */
    public boolean hasMedia() {
        return media != null && media.current() != null;
    }

    /** 只读投递：给调用方一个不阻塞的入口。 */
    private <T> CompletableFuture<T> onLoop(java.util.function.Supplier<T> task) {
        if (!loop.isAccepting()) {
            return CompletableFuture.failedFuture(new IllegalStateException("会话已关闭"));
        }
        return loop.submit(task);
    }

    /** 生命周期快照（跨线程安全）。 */
    public CompletableFuture<LifecycleMachine.Snapshot> snapshot() {
        return onLoop(lifecycle::snapshot);
    }

    /** 记录一个 fact。 */
    public CompletableFuture<Boolean> observeFact(String fact) {
        return onLoop(() -> lifecycle.observeFact(fact));
    }

    /**
     * `/nori-line` 的语义：取走待播并清空。
     *
     * <p>串行执行器保证「取走」与「入队」不会交错（Q3）。
     */
    public CompletableFuture<List<SpeechQueue.Line>> drainLines() {
        return onLoop(speech::drainForClient);
    }

    /** 入队一句台词（对外：会一并触发语音预取）。 */
    public CompletableFuture<Void> enqueue(SpeechQueue.Line line) {
        return onLoop(() -> {
            enqueueLine(line);
            return null;
        });
    }

    /** 开始播下一句；返回是否真的开始了。 */
    public CompletableFuture<Boolean> startNextLine() {
        return onLoop(speech::startNext);
    }

    /** 播放回报。顺带把该句的语音预取缓存删掉（回报到了就再没人会取它）。 */
    public CompletableFuture<SpeechQueue.AckOutcome> ackSpoken(String qid, int qpart) {
        return onLoop(() -> {
            ttsPrefetch.remove(ttsKey(qid, qpart));
            return speech.ack(qid, qpart);
        });
    }

    /** 兜底检查（由定时器或轮询驱动）。 */
    public CompletableFuture<Boolean> forceAdvanceIfExpired() {
        return onLoop(() -> speech.fallbackDue() && speech.forceAdvance());
    }

    /** 换局软清空，返回丢弃句数。 */
    public CompletableFuture<Integer> softResetSpeech() {
        return onLoop(() -> {
            // 被丢掉的句子永远不会再被取走 ⇒ 预取的语音也要一起丢，否则缓存只增不减
            ttsPrefetch.clear();
            return speech.softReset();
        });
    }

    /** 摸头闸门：null 表示放行。 */
    public CompletableFuture<String> petGate() {
        return onLoop(lifecycle::petGate);
    }

    public int queueDepth() {
        return loop.depth();
    }

    @Override
    public void close() {
        // 先让台词状态落盘，再停循环：顺序反了会丢掉最后一次触发
        if (scriptStore != null) {
            scriptStore.flush();
        }
        loop.close();
        // 关掉存档写线程：已入队的写盘会继续做完（shutdown 不中断正在跑的），
        // 之后再来的会抛 RejectedExecution —— 那时已经没人该写了
        saveWriter.shutdown();
    }
}
