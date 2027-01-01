package net.siniplise.noriosbackend.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine;
import net.siniplise.noriosbackend.arcade.cartridge.ChatEngine;
import net.siniplise.noriosbackend.arcade.cartridge.CodenamesEngine;
import net.siniplise.noriosbackend.arcade.cartridge.PictionaryEngine;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.CommandRejected;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.arcade.turn.PaintingCache;
import net.siniplise.noriosbackend.speech.MediaSink;
import net.siniplise.noriosbackend.speech.SpeechQueue;
import net.siniplise.noriosbackend.tts.SpeechFramer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 本地 arcade 服务端：自己应答 `/api/arcade/web/v1`，不再转给上游 exe。
 *
 * <h2>协议从哪来的</h2>
 * 全部来自 `golden/*}{@code /ws.jsonl}` 的真实帧（2026-10-31 录制，Python 后端），不是猜的。
 * 开机握手、挂卡带、dispatch、runtime_transition、visibility fence 的形状都逐帧对过。
 *
 * <h2>这一层负责什么</h2>
 * <ul>
 *   <li>握手/挂载/卸载/ping/media 通道（照 golden）；</li>
 *   <li>dispatch 的**执行**：交给 {@link CartridgeRuntime}（含版本、patch、events），
 *       成功则广播 {@code runtime_transition} + {@code visibility_fence_advanced}；</li>
 *   <li>她的回合：本地模式没有外接大脑，靠 {@link CartridgeEngine#agentCommand}
 *       自动走（确定性规则 AI，见 HANDOFF §11）；</li>
 *   <li>没实现状态机的卡带一律回 {@code committed:false}，绝不假装执行。</li>
 * </ul>
 *
 * <h2>设计约束</h2>
 * <ul>
 *   <li><b>世界状态放在实例上，而 handler 是单例</b>：映射里只 {@code new} 一次，
 *       所以所有连接共享同一个世界（上游语义：可重连、可多开）。</li>
 *   <li><b>不认识的类型不抛错</b>：只记 debug 然后忽略 —— 断连会引发前端重连风暴。</li>
 *   <li><b>pong 必须回</b>：前端靠它判活。</li>
 *   <li><b>WS 收连接用 firstTermination</b>，不用 {@code Mono.when}（HANDOFF §5 的坑）。</li>
 * </ul>
 */
public class LocalArcadeWebSocket implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(LocalArcadeWebSocket.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 她的回合最多连走几步（防止规则 bug 时无限自走）。 */
    private static final int MAX_AGENT_STEPS = 8;

    private final CartridgeRegistry registry;
    /**
     * 未登录/无会话时的兜底 worldId（测试与单机临时连接用）。
     *
     * <p>正常路径按当前账户的 {@code w-<uuid>} 取（见 {@link #worldId()}）；
     * 账户不存在时不会走到这里（未登录不允许 open_my_web_world）。
     */
    private final String anonWorldId = LocalArcadeController.newWorldId();

    /**
     * 当前世界的 worldId：跟着当前活动账号走（{@code w-<uuid>}，按账号稳定）。
     *
     * <p>没有会话（单测/未接入 SessionRuntime）时退回本实例的随机 id。
     * 同一账号重连、重启都不变；换账号才变。
     */
    public String worldId() {
        String active = observer == null ? null : observer.activeWorldId();
        return active != null ? active : anonWorldId;
    }

    /**
     * 剧情的旁路观察者（{@code SessionRuntime}）。
     *
     * <h2>为什么必须在这里调</h2>
     * 每条上行帧都要交给 {@code session.observeUpstreamFrame(...)} —— 剧情钩子
     * （{@code client.emitFact}）、我画你猜的笔画、森林寻宝的提示词都靠它记账。
     *
     * <p>这条链曾经只接在已退役的转发链路上，本地实现不传就**没人接** ⇒
     * 前端上报 {@code boot.completed} 没人理 ⇒ 冷开场不播、
     * {@code /nori-line} 永远是空的 ⇒ 观感就是"Nori 一句话都不说"，
     * 而且**日志里没有任何错误**，极难归因。
     *
     * <p>可以为 {@code null}（单测/无会话场景），为空时只是不记账，不影响协议应答。
     */
    private final net.siniplise.noriosbackend.app.SessionRuntime observer;


    /** 已挂载的卡带 → 运行时（state + 版本 + 引擎）。 */
    private final Map<String, CartridgeRuntime> mounted = new ConcurrentHashMap<>();

    /** 所有活动连接的出站口；提交后要广播给每个连接。测试可直接往里塞 outbox 观察广播。 */
    final Set<Consumer<String>> outboxes = ConcurrentHashMap.newKeySet();

    /** 她的回合串行化：多连接同时 dispatch 时不能交错执行 agent 动作。 */
    private final Object agentLock = new Object();

    /**
     * 她的回合由谁决定：{@code llm} / {@code rules} / {@code off}。
     *
     * <p>默认 {@code llm}——**规则 AI 不再做静默兜底**。以前 LLM 坏了会悄悄按规则走一步，
     * 界面上看不出异常，日志里也没有 error，"她怎么突然变笨了"没法排查。
     * 现在 llm 失败会抛 {@link ArcadeAgentException} 并打完整现场。
     *
     * <p>用 {@code rules} 显式对照（回归用），用 {@code off} 完全不自动走。
     */
    private final String agentMode;

    /** 本地模式下她的「大脑」；{@code rules} 模式不用它，{@code llm} 模式必须非空。 */
    private final ArcadeAgentBrain brain;

    /** 本局攒下来的事件（按卡带），局终出完战报就清掉。 */
    private final Map<String, ArrayNode> reportEvents = new ConcurrentHashMap<>();

    /** 战报落盘。默认写 build/arcade-reports/game-report.jsonl；{@code -Dnori.arcade.report=off} 关掉。 */
    private final net.siniplise.noriosbackend.arcade.report.GameReportLog reportLog;

    /** 战报点评（可空）：接上后她会就这一局说一两句。失败只 warn，不影响对局。 */
    private final net.siniplise.noriosbackend.arcade.report.GameCommentator commentator;

    /**
     * 她的回合在哪跑。
     *
     * <p><b>为什么必须可换</b>：{@code runAgentTurns} 里会同步 {@code .join()} 等 LLM
     * （最长 30s）。在 WS 的 receive 线程上做这件事会把同一条连接的事件循环一起堵住 ——
     * 现象是玩家的 {@code dispatch} 迟迟收不到 {@code dispatch_ack}（血泪：整局卡在第 1 步）。
     * 生产路径传一个单线程执行器；单元测试传 {@code Runnable::run} 保持同步断言。
     */
    private final Consumer<Runnable> agentRunner;

    /** 聊天卡带的回复钩子（人格层 LLM）。null = 不接聊天（测试/无 persona）。 */
    private volatile java.util.function.Function<String, ChatReply> chatReply;

    /**
     * 工件通道的数据源：{@code manifold.artifacts.request/fetch} 从这里取。
     *
     * <p>为 null 表示世界包没配/没读到 —— 通道仍然应答，只是列表为空
     * （{@code ok:true, artifacts:[]}），客户端不会卡在 loading。
     */
    private volatile net.siniplise.noriosbackend.content.ArtifactStore artifacts;

    /**
     * 已经同步进 {@code manifold.web.state.facts} 的事实集合。
     *
     * <p>会话事实的权威在 {@code SessionRuntime}/{@code LifecycleMachine}；这里只是一份投影缓存，
     * 用来算「这一轮新增/撤回了哪些事实」以及避免重复提交。
     */
    private volatile Set<String> knownFacts = Set.of();

    /**
     * 芯片补丁表（{@code persona/chip.json}）：`manifold.chip.scan` 的回包文本从这里来。
     *
     * <p>空表是正常状态（没配 {@code paths.personaDir} / 没这个文件）—— 此时扫描一律不接管，
     * 前端会走它自己的 {@code chip.scan_failed} 分支。
     */
    private volatile ChipCatalog chips = ChipCatalog.empty();

    /**
     * 玩家笔画的暂存（你画我猜她猜的时候要看图）。
     *
     * <p>默认自带一个空缓存：没有装配时通道照常跑，只是她"看不见画"（旧行为）。
     */
    private volatile PaintingCache paintings = new PaintingCache();

    /**
     * 你画我猜的笔画去抖定时器（Q74）：玩家停笔 {@link ArcadePacer#PIC_DEBOUNCE_MS} 后
     * 才叫她看图猜（对齐旧 Node {@code nori_game.js} 的 picKick/picTick）。
     */
    private static final java.util.concurrent.ScheduledExecutorService PIC_TIMER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "nori-pic-kick");
                t.setDaemon(true);
                return t;
            });

    /** 每次新笔画自增：只有最后一次停笔后的定时器才作数。 */
    private final java.util.concurrent.atomic.AtomicLong picKickSeq =
            new java.util.concurrent.atomic.AtomicLong();

    /** 装上画布缓存；{@code null} 等于换回一个空缓存。生产在 {@code GatewayWebSocketConfig} 装配。 */
    public void attachPaintings(PaintingCache cache) {
        this.paintings = cache == null ? new PaintingCache() : cache;
    }

    /** 串行化「提交 + 广播」：dispatch 与 facts 同步各有线程，版本号与帧顺序必须一致。 */
    private final Object commitLock = new Object();

    /** 合并并发的事实刷新请求（一次 snapshot 在途时，后续请求只标记一次）。 */
    private final AtomicBoolean factsRefreshInFlight = new AtomicBoolean();

    public LocalArcadeWebSocket() {
        this(new CartridgeRegistry(), null);
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry) {
        this(registry, null);
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry,
                                net.siniplise.noriosbackend.app.SessionRuntime observer) {
        this(registry, observer, null, agentModeFromEnv());
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry,
                                net.siniplise.noriosbackend.app.SessionRuntime observer,
                                ArcadeAgentBrain brain) {
        this(registry, observer, brain, agentModeFromEnv());
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry,
                                net.siniplise.noriosbackend.app.SessionRuntime observer,
                                ArcadeAgentBrain brain,
                                String agentMode) {
        this(registry, observer, brain, agentMode, null);
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry,
                                net.siniplise.noriosbackend.app.SessionRuntime observer,
                                ArcadeAgentBrain brain,
                                String agentMode,
                                net.siniplise.noriosbackend.arcade.report.GameCommentator commentator) {
        this(registry, observer, brain, agentMode, commentator, Runnable::run);
    }

    public LocalArcadeWebSocket(CartridgeRegistry registry,
                                net.siniplise.noriosbackend.app.SessionRuntime observer,
                                ArcadeAgentBrain brain,
                                String agentMode,
                                net.siniplise.noriosbackend.arcade.report.GameCommentator commentator,
                                Consumer<Runnable> agentRunner) {
        this.registry = registry;
        this.observer = observer;
        this.brain = brain;
        this.agentMode = agentMode == null || agentMode.isBlank() ? "llm" : agentMode.toLowerCase();
        this.reportLog = net.siniplise.noriosbackend.arcade.report.GameReportLog
                .of(System.getProperty("nori.arcade.report"));
        this.commentator = commentator;
        this.agentRunner = agentRunner == null ? Runnable::run : agentRunner;
        // 出生就带着这两个卡带，与上游真实行为一致（golden 的 world_joined 里就有）
        mounted.put("manifold.web", CartridgeRuntime.stateless("manifold.web", manifoldState(knownFacts)));
        mounted.put("chat", CartridgeRuntime.of(new ChatEngine()));
    }

    /** 抹除世界后把挂载回退到「刚出生的两个卡带」，聊天记录和游戏状态一起清空。 */
    private synchronized void resetMountedToBirth() {
        mounted.clear();
        mounted.put("manifold.web", CartridgeRuntime.stateless("manifold.web", manifoldState(knownFacts)));
        mounted.put("chat", CartridgeRuntime.of(new ChatEngine()));
    }

    /** 人格层给的一条回复：纯文本 + 情绪（喂给 chat 卡带的 ingestBlock.emotion）。 */
    public record ChatReply(String text, String emotion) {}

    /** 接上人格层的聊天回复：null = 聊天卡带不接 LLM（测试默认）。 */
    public void setChatReply(java.util.function.Function<String, ChatReply> chatReply) {
        this.chatReply = chatReply;
    }

    /**
     * 芯片扫描后「她说什么」的输入：对应老 Node {@code POST /nori-chip} 的 body
     * （{@code {kind, title, summary, content}}）。{@code content} 是补丁表的
     * {@code humanized_display}（给 LLM 的转述），不是上屏读数。
     */
    public record ChipAsk(String kind, String title, String summary, String content) {
    }

    /**
     * 芯片固定台词要写进记忆的一句话：对应老 Node {@code chipRemember} 的
     * {@code POST /nori-scriptline} body（{@code {beat, emotion, lines}}），
     * {@code beat} 形如 {@code chip:browser.browser.buckonair.episode.aleph-pro.aleph-pro}。
     */
    public record ChipMemory(String beat, String emotion, List<String> lines) {
    }

    /** 接上人格层的 /nori-chip；{@code null} 等于不接（humanized_display 条目不说话）。 */
    public void setChipAnswerer(java.util.function.Function<ChipAsk, ChatReply> chipAnswerer) {
        this.chipAnswerer = chipAnswerer;
    }

    /** 接上记忆写入（/nori-scriptline）；{@code null} 等于不写。 */
    public void setChipMemorySink(Consumer<ChipMemory> sink) {
        this.chipMemorySink = sink;
    }

    /**
     * 服务端事实往哪落账。默认走 {@code SessionRuntime.acceptServerFact}（会话线程记账、
     * 自动推工件失效）；测试可以换成记录器，不启动会话。
     */
    public void setFactSink(Consumer<String> sink) {
        this.factSink = sink;
    }

    /**
     * 换账号/登出时把世界事实投影重置成该账号的（空集合 = 新局）。
     *
     * <p>knownFacts 是单例 WS 上的副本，读档/登出后必须跟着换，
     * 否则下一个账号会继承上一个账号的 facts 差量（前端看到一串 factRetracted）。
     */
    public synchronized void resetFacts(java.util.Set<String> facts) {
        // 重新赋值而不是原地 addAll：knownFacts 初始是 Set.of()（不可变），原地改会抛
        // UnsupportedOperationException；换新集合也顺带保证读侧只看到完整集合。
        knownFacts = facts == null
                ? java.util.Set.of()
                : java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(facts));
        // G6：downloadedFiles 挂在单例 WS 上，跨账号共享。上一个账号下载过的文件会漏进下一个
        // 账号的「下载」目录（没下载事实也看得见）。换账号/登出/读档时跟 facts 一起清掉；
        // 已在 facts 里的下载（download.hanyue_consent、*.downloaded）仍由 visibleArtifact 放行。
        downloadedFiles.clear();
        // Q67 二次修：算力也跟 facts 一起清 —— 否则上一局/上一个账号的当前算力与最高算力
        // 会在新账号上继续判「抵达上限」、按阈值误解锁归档区（m06341/m06381/m06403）。
        maxCompute = -1;
        currentCompute = -1;
        recoverLast = 0;
        // Q74：换账号/读档后，上一个世界的「停笔后叫她猜」定时器必须作废。
        picKickSeq.incrementAndGet();
        // G22：读档/登出/换账号后，manifold.web 的 state 必须一起回到出生形状再写进新 facts。
        // 以前这里只换了 knownFacts（单例 WS 上的副本），state.facts 还是旧的/空的：
        // world_joined 给前端的快照就是空 facts → 世界停在初始（管理页却有 73 条）；
        // 而 syncFacts 比对 knownFacts 会早退，再也不补，刷新多少次都没用。
        // G22-step2：先摆成「出生形状、facts 为空」的卡带，再让 syncFacts 把新 facts 当作一次
        // 真实变化广播出去（transition + fence + invalidated）。若只重建 state 不广播，而 WS 已在
        // openWorld 完成前连上（world_joined 带的是旧/空 facts，见 open_my_web_world 注释），
        // 前端就停在旧快照，直到某次重连才恢复。
        mounted.clear();
        mounted.put("manifold.web", CartridgeRuntime.stateless("manifold.web", manifoldState(Set.of())));
        mounted.put("chat", CartridgeRuntime.of(new ChatEngine()));
        syncFacts(knownFacts);
        log.info("arcade: facts 投影已重置（{} 条）", knownFacts.size());
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        log.debug("arcade: 本地 WS 接入 {}", session.getId());
        final String mediaGrant = randomGrant();

        // 出站用 Sinks 而不是多次调 send()：send() 只能调用一次（第二次抛 "already sent"），
        // 而一个连接上要发很多条响应（含广播）。
        final Sinks.Many<WebSocketMessage> out = Sinks.many().unicast().onBackpressureBuffer();
        final Consumer<String> outbox = text -> deliver(text, t -> {
            try {
                out.tryEmitNext(session.textMessage(t));
            } catch (RuntimeException e) {
                log.debug("arcade: 向 {} 写出失败（连接可能已关）: {}", session.getId(), e.toString());
            }
        });
        outboxes.add(outbox);

        final Mono<Void> send = session.send(out.asFlux());
        final Mono<Void> recv = session.receive()
                .doOnNext(msg -> {
                    if (msg.getType() != WebSocketMessage.Type.TEXT) {
                        return;   // 文本通道里不该有二进制帧：忽略，不断连
                    }
                    dispatch(msg.getPayloadAsText(), mediaGrant, outbox);
                })
                .then()
                .doFinally(signal -> out.tryEmitComplete());

        return firstTermination(send, recv).doFinally(signal -> {
            outboxes.remove(outbox);
            log.debug("arcade: 本地 WS 断开 {}", session.getId());
        });
    }

    /** 谁先结束就收整条连接，并取消另一边（HANDOFF §5 的坑）。包级可见，供同包测试直接验证。 */
    static Mono<Void> firstTermination(Mono<Void> a, Mono<Void> b) {
        return Mono.defer(() -> {
            Sinks.One<Void> first = Sinks.one();
            Disposable da = a.subscribe(v -> { }, first::tryEmitError, first::tryEmitEmpty);
            Disposable db = b.subscribe(v -> { }, first::tryEmitError, first::tryEmitEmpty);
            return first.asMono().doFinally(signal -> {
                da.dispose();
                db.dispose();
            });
        });
    }

    /**
     * 她的回合由谁决定。系统属性优先，其次环境变量 —— 两个都支持是因为
     * 在 IDEA 里跑通常只方便加环境变量，而命令行/测试常用 {@code -D}。
     */
    public static String agentModeFromEnv() {
        String fromProp = System.getProperty("nori.arcade.agent");
        if (fromProp != null && !fromProp.isBlank()) {
            return fromProp;
        }
        String fromEnv = System.getenv("NORI_ARCADE_AGENT");
        return fromEnv == null || fromEnv.isBlank() ? "llm" : fromEnv;
    }

    // ── 消息分发 ─────────────────────────────────────────────

    void dispatch(String text, String mediaGrant, Consumer<String> reply) {
        // ★★ 先喂给剧情观察者，再做协议应答（2026-11-15 接线）。
        //
        //   顺序不能颠倒：observeUpstreamFrame 内部会把处理排进 SessionLoop 队列，
        //   而我们下面的 reply.accept 是同步写出的 —— 先记账，保证她的话不会晚于回执。
        //   它本身是旁路（失败不影响转发），所以不必 try/catch 包起来也不会中断协议。
        if (observer != null && text != null && text.length() >= 16) {
            try {
                observer.observeUpstreamFrame(text);
            } catch (RuntimeException e) {
                log.warn("arcade: 上行观察失败（不影响协议应答）: {}", e.toString());
            }
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(text);
        } catch (RuntimeException e) {
            log.debug("arcade: 收到非 JSON 帧，忽略（len={}）", text == null ? 0 : text.length());
            return;
        }
        String type = node.path("type").asString("");
        switch (type) {
            case "open_my_web_world" -> {
                // 未登录（会话在场但没有活动账号）不允许进世界：
                // 否则未登录用户会拿到一个随机 worldId 的空世界，还能改它的 facts。
                if (observer != null && observer.activeAccount() == null) {
                    ObjectNode denied = MAPPER.createObjectNode();
                    denied.put("type", "error");
                    denied.put("code", "unauthenticated");
                    denied.put("message", "请先登录后再进入世界");
                    denied.put("worldId", worldId());
                    reply.accept(denied.toString());
                    return;
                }
                reply.accept(worldJoined(mediaGrant).toString());
                // 连接建好后立刻把会话事实投影进来：world_joined 里的 facts 可能还是空的
                // （快照是异步读的），随后的 runtime_transition 会补上。
                requestFactsRefresh();
                // 世界就绪（官方 sys fact）：前端的 D1 冷开场过场由它触发
                // （session.ready → boot.completed）。本地模式没有 4174 发这条，
                // 不发的话过场永远不播、boot.completed 也不会回来。
                if (observer != null) {
                    observer.acceptServerFact("session.ready");
                }
            }
            case "reset_my_web_world" -> {
                // 游戏内 设置 → 系统 → 重置系统 的唯一服务端入口。
                // 必须是当前活动账号本人（cookie 已经由 HTTP 登录态决定），否则拒绝。
                if (observer == null || observer.activeAccount() == null) {
                    ObjectNode denied = MAPPER.createObjectNode();
                    denied.put("type", "error");
                    denied.put("code", "unauthenticated");
                    denied.put("message", "请先登录后再重置世界");
                    denied.put("worldId", worldId());
                    reply.accept(denied.toString());
                    return;
                }
                observer.eraseWorld("抹除 Nori 的记忆").whenComplete((newWorldId, err) -> {
                    if (err != null) {
                        Throwable cause = err.getCause() == null ? err : err.getCause();
                        ObjectNode failed = MAPPER.createObjectNode();
                        failed.put("type", "error");
                        failed.put("code", "world_reset_failed");
                        failed.put("message", cause.getMessage() == null ? cause.toString() : cause.getMessage());
                        failed.put("worldId", worldId());
                        reply.accept(failed.toString());
                        return;
                    }
                    resetMountedToBirth();
                    ObjectNode ack = MAPPER.createObjectNode();
                    ack.put("type", "web_world_reset_ack");
                    ack.put("worldId", newWorldId == null ? worldId() : newWorldId);
                    reply.accept(ack.toString());
                    requestFactsRefresh();
                });
            }
            case "mount_cartridge" -> {
                mount(node, reply);
                requestFactsRefresh();
            }
            case "unmount_cartridge" -> unmount(node, reply);
            case "ping" -> {
                reply.accept(pong().toString());
                // 心跳顺带对齐一次事实：剧情钩子可能在两次客户端动作之间改 facts，
                // 没有轮询的话 UI 会一直停在旧解锁状态。
                requestFactsRefresh();
            }
            case "open_media" -> {
                // 媒体通道是独立 WS；这条只在主通道上表示"我要开音频"。
                // 服务端音频我们还没实现，回一条 ack 表态即可。
                ObjectNode ack = MAPPER.createObjectNode();
                ack.put("type", "media_opened");
                reply.accept(ack.toString());
            }
            case "dispatch" -> {
                recordDownload(node.path("cmd"));
                handleDispatch(node, reply);
                requestFactsRefresh();
            }
            case "advance_visibility_fence" -> handleFence(node, reply);
            case "event" -> handleEvent(node, reply);
            default -> log.debug("arcade: 未处理的消息类型 {}（忽略，不断连）", type);
        }
    }

    // ── 工件 / 命令通道（event 帧）──────────────────────────────

    /**
     * 客户端的世界服务调用走 `event` 帧（`publishEvent`），不是 `dispatch`：
     * `{type:"event", channel, cartridgeId?, requestId?, payload}`。
     *
     * <p>回包必须**带 `cartridgeId`**：客户端的 `RuntimeBinding.onEvent` 只收
     * `r.cartridgeId === mountedCartridgeId` 的帧，少了这个字段会被静默丢掉
     * （表现是 `[arcade/client] World service 'manifold.artifacts.request' timed out`）。
     */
    void handleEvent(JsonNode node, Consumer<String> reply) {
        String channel = node.path("channel").asString("");
        String requestId = node.path("requestId").asString("");
        String cartridgeId = node.path("cartridgeId").asString("");
        if (cartridgeId.isEmpty()) {
            cartridgeId = "manifold.web";
        }
        JsonNode payload = node.get("payload");
        switch (channel) {
            case "manifold.artifacts.request" -> reply.accept(
                    eventFrame("manifold.artifacts.response", cartridgeId, requestId,
                            artifactsResponse(payload)).toString());
            case "manifold.artifacts.fetch" -> {
                ObjectNode fetchResp = fetchResponse(payload);
                log.info("arcade: artifacts.fetch {} -> ok={}", payload.path("lookup_key").asString(""),
                        fetchResp.path("ok").asBoolean());
                reply.accept(
                        eventFrame("manifold.artifacts.fetch.response", cartridgeId, requestId,
                                fetchResp).toString());
            }
            case "manifold.command.request" -> reply.accept(
                    eventFrame("manifold.command.response", cartridgeId, requestId,
                            commandResponse(payload)).toString());
            case "manifold.chip.scan" -> {
                ObjectNode result = chipScan(payload, requestId);
                if (result == null) {
                    // 表里没有这条键 / 阶段未到 / 只有骨架 —— **不接管**。
                    // 这里没有「官方读数」可以透传（本地模式没有 4174 的 exe），
                    // 编一句 text 会把前端从 chip.scan_failed 换成一个假读数，更糟。
                    log.debug("arcade: chip.scan 不接管读数（contentKey={}）",
                            payload == null ? "?" : payload.path("contentKey").asString("?"));
                } else {
                    reply.accept(eventFrame("manifold.chip.scan.result", cartridgeId, requestId, result)
                            .toString());
                }
            }
            case "manifold.chip.status" -> reply.accept(
                    eventFrame("manifold.chip.status.result", cartridgeId, requestId, chipStatus())
                            .toString());
            case "manifold.bounty.submit" -> reply.accept(
                    eventFrame("manifold.bounty.submit.result", cartridgeId, requestId,
                            bountySubmit(payload)).toString());
            default -> {
                // 上行 fact（剧情推进靠它）。多数 channel 上游也不回执，所以不回。
                // 但必须留日志：否则"剧情不动"时无从判断是前端没发还是我们没接。
                log.debug("arcade: 上行 event channel={}（无本地实现，忽略）", channel.isEmpty() ? "?" : channel);
            }
        }
        // 工件请求常常紧跟一条读命令（点开信 → 读 → 补偿事实）：刷一次对齐。
        requestFactsRefresh();
    }

    /** `manifold.artifacts.request`：`{artifactType, where?}` → `{ok, artifacts:[...]}`。 */
    private ObjectNode artifactsResponse(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        String type = payload == null ? "" : payload.path("artifactType").asString("");
        if (type.isBlank()) {
            root.put("ok", false);
            root.put("error", "artifactType is required");
            return root;
        }
        if ("app".equals(type)) {
            // 封印卷（官方「密码提示」工件）：随包离线存档没抓到 app_artifacts，本地补齐。
            // 客户端把 app_kind=password_prompt 的工件映射成「带锁的 vault 节点」；
            // 解锁后 file.recovery_keys 真文件下发，tree builder 会让 vault 自动让位。
            return vaultArtifactsResponse();
        }
        List<JsonNode> list = store().list(type, payload.get("where"));
        ArrayNode arr = root.putArray("artifacts");
        long now = System.currentTimeMillis();
        for (JsonNode artifact : list) {
            if (visibleArtifact(type, artifact, now)) {
                arr.add(withBountyMark(sealedArtifact(type, artifact)));
            }
        }
        root.put("ok", true);
        return root;
    }

    /**
     * 归档封印（Node 版 `sealArchiveFiles`）：未恢复的密封卷**剥掉正文**再下发。
     *
     * <p>官方服务端只在「已恢复」后才下发文件正文；演示态的 exe 把 14 份全带正文发出，
     * 客户端把「有正文」视为已解密，QFR 面板开局 14/14。剥掉正文后客户端按
     * `cipher` + `threshold` 显示「加密（未破解）」并按算力给进度；
     * 恢复后（`runRecovery` 发了 `recover.*` 事实）下一轮拉包正文回归。
     */
    private JsonNode sealedArtifact(String type, JsonNode artifact) {
        if (!"file".equals(type) || artifact == null) {
            return artifact;
        }
        Gate gate = sealedGates().get(artifact.path("id").asString(""));
        if (gate == null || recovered(gate)) {
            return artifact;
        }
        JsonNode stripped = stripSealedBody(artifact);
        return stripped != null ? stripped : artifact;
    }

    /** 密封卷正文键（Node 版 `SEALED_BODY_KEYS` 原样）。 */
    private static final java.util.List<String> SEALED_BODY_KEYS = java.util.List.of(
            "body_md", "content", "text", "md", "markdown", "trainlog",
            "binary_asset_path", "asset_path", "imageSrc", "pdfSrc");

    /** 剥掉一条密封卷的正文；没有任何可剥的键时返回 null（调用方原样下发）。 */
    private static JsonNode stripSealedBody(JsonNode artifact) {
        if (!artifact.isObject() || !artifact.path("data").isObject()) {
            return null;
        }
        ObjectNode copy = ((ObjectNode) artifact).deepCopy();
        ObjectNode data = (ObjectNode) copy.get("data");
        boolean hit = false;
        for (String key : SEALED_BODY_KEYS) {
            if (data.has(key)) {
                data.remove(key);
                hit = true;
            }
        }
        return hit ? copy : null;
    }

    /**
     * 判定用算力 = 当前算力（idle.sync 的 compute）。不拿 maxComputeThisRun 兜底：
     * 它照样是 localStorage 里的旧值，回退等于把误弹再放回来；没带 compute 的旧客户端
     * 只是暂时不触发「抵达上限」和阈值恢复，刷新拿到新注入脚本就恢复（m06403）。
     */
    private double activeCompute() {
        return currentCompute;
    }

    /** 一条密封卷是否已恢复：官方 `recover.*` 事实，或「装了 QFR 且算力到阈值」（Node 版同款）。 */
    private boolean recovered(Gate gate) {
        if (gate.fact() != null && !gate.fact().isBlank() && knownFacts.contains(gate.fact())) {
            return true;
        }
        return knownFacts.contains("qfr.installed")
                && gate.threshold() != null && activeCompute() >= gate.threshold();
    }

    /** 从世界包 file 工件读 `recover_when` / `threshold`，建密封卷表（懒构建）。 */
    private Map<String, Gate> sealedGates() {
        Map<String, Gate> cached = sealedGates;
        if (cached != null) {
            return cached;
        }
        Map<String, Gate> gates = new java.util.LinkedHashMap<>();
        for (JsonNode artifact : store().list("file", null)) {
            JsonNode data = artifact.path("data");
            String fact = data.path("recover_when").asString("");
            JsonNode threshold = data.get("threshold");
            if (fact.isBlank() && threshold == null) {
                continue;
            }
            Double th = threshold != null && threshold.isNumber() ? threshold.asDouble() : null;
            gates.put(artifact.path("id").asString(""), new Gate(fact, th));
        }
        sealedGates = gates;
        return gates;
    }

    /**
     * 归档区恢复（Node 版 `runRecovery`）：装了 QFR-9000 之后，算力到阈值的密封卷
     * 逐份「恢复」——补发官方 `recover.*` 事实（客户端据此重新拉包，正文回归）。
     * 事实本身走 {@link #acceptServerFact}，和客户端 emit 的事实同一条路。
     */
    private void runRecovery() {
        double compute = activeCompute();
        if (!knownFacts.contains("qfr.installed") || compute < 0 || sealedGates().isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - recoverLast < 1500) {
            return;
        }
        recoverLast = now;
        for (Map.Entry<String, Gate> entry : sealedGates().entrySet()) {
            Gate gate = entry.getValue();
            if (gate.fact() == null || gate.fact().isBlank() || knownFacts.contains(gate.fact())) {
                continue;
            }
            if (gate.threshold() == null || compute < gate.threshold()) {
                continue;
            }
            log.info("arcade: 归档恢复 {}（算力 {} ≥ {}）",
                    gate.fact(), compute, gate.threshold());
            if (observer != null) {
                observer.acceptServerFact(gate.fact());
            }
        }
    }

    /** 算力值首次抵达当前算力上限（客户端从不上报这个 fact，由这里补发；见 Q67）。 */
    private static final String COMPUTE_AT_CAP = "compute.at_cap";

    /** 算力上限的基数：对齐前端 NormalApp `fE.base`（1e10）。 */
    private static final double COMPUTE_CAP_BASE = 1e10;

    /**
     * 算力上限的阶数加成：对齐前端 `fE.bumps`（fact → 10 的阶数）。
     * 顺序与前端一致，同一组 facts 算出同一个上限。
     */
    private static final List<Map.Entry<String, Integer>> COMPUTE_CAP_BUMPS = List.of(
            Map.entry("arg.seal_released", 5),
            Map.entry("arg.cult_truth", 5),
            Map.entry("arg.gestures_complete", 5),
            Map.entry("arg.honeypot_access", 10));

    /**
     * 当前算力上限——照抄前端 `Za`/`Lj`（NormalApp-Cn6agT0F.js，2026-12-27 对锤）：
     * 没开算力（`activeWhen: compute.initialized` 未满足）→ ∞；`arg.manifold_unlocked` → ∞；
     * `arg.memory.shown` → 0；否则 1e10 × 10^Σorders。
     *
     * <p>“上限”随 facts 变化（玩家可能在第一次顶到 1e10 前就把上限推到 1e15/1e20…），
     * 所以必须按当前 facts 现算，不能用固定 1e10。
     */
    static double computeCap(Set<String> facts) {
        if (facts == null || !facts.contains("compute.initialized")) {
            return Double.POSITIVE_INFINITY;
        }
        if (facts.contains("arg.manifold_unlocked")) {
            return Double.POSITIVE_INFINITY;
        }
        if (facts.contains("arg.memory.shown")) {
            return 0;
        }
        int orders = 0;
        for (Map.Entry<String, Integer> bump : COMPUTE_CAP_BUMPS) {
            if (facts.contains(bump.getKey())) {
                orders += bump.getValue();
            }
        }
        return COMPUTE_CAP_BASE * Math.pow(10, orders);
    }

    /**
     * 算力值首次抵达当前上限 ⇒ 补发 `compute.at_cap`（Q67）。
     *
     * <p>前端只在本地播个音效、不 emit 这个 fact；而《一些发现，关于算力上限》应当等到
     * 「第一次抵达上限」后几秒才发——所以由这里在 `idle.sync` 报上来的算力最高值
     * 第一次 `>= 当前上限` 时补发，StoryBeats 随后按 3s 延迟发邮件。
     * 同一局只发一次：`knownFacts` 里有 `compute.at_cap` 就不再发（换账号/新局 resetFacts 自然重置）。
     */
    private void noteComputeCapReached() {
        double compute = activeCompute();
        if (observer == null || !(compute > 0) || knownFacts.contains(COMPUTE_AT_CAP)) {
            return;
        }
        double cap = computeCap(knownFacts);
        if (!Double.isFinite(cap) || cap <= 0 || compute < cap) {
            return;
        }
        log.info("arcade: 算力值 {} 首次抵达当前上限 {} ⇒ {}", compute, cap, COMPUTE_AT_CAP);
        observer.acceptServerFact(COMPUTE_AT_CAP);
    }

    /**
     * 更新算力上限（Node 版 `setMaxCompute`）：只往上走；`idle.sync` 命令与
     * 世界状态回灌都走这里。到阈值就顺手跑一次恢复。
     */
    private void setMaxCompute(JsonNode source) {
        if (source == null || !source.isObject()) {
            return;
        }
        boolean changed = false;
        // 当前算力：注入脚本补的 compute（idle.sync 的 payload 里），优先于本局最高值。
        JsonNode current = source.path("compute");
        if (!current.isNumber()) {
            current = source.path("variables").path("idle").path("compute");
        }
        if (!current.isNumber()) {
            current = source.path("idle").path("compute");
        }
        if (current.isNumber() && current.asDouble() >= 0 && current.asDouble() != currentCompute) {
            currentCompute = current.asDouble();
            changed = true;
            log.debug("arcade: 当前算力 -> {}", currentCompute);
        }
        JsonNode value = source.path("variables").path("idle").path("maxCompute");
        if (!value.isNumber()) {
            value = source.path("idle").path("maxCompute");
        }
        if (!value.isNumber()) {
            value = source.path("maxComputeThisRun");
        }
        if (!value.isNumber()) {
            // 前端 idle.sync 的 dispatch cmd 是扁平形状：{type:"idle.sync", maxCompute, shards, ...}
            value = source.path("maxCompute");
        }
        if (value.isNumber()) {
            double next = value.asDouble();
            if (next > 0 && next > maxCompute) {
                maxCompute = next;
                changed = true;
                log.info("arcade: 算力上限 -> {}", next);
            }
        }
        if (changed) {
            runRecovery();
        }
        // 每次 idle.sync 都对一遍「是否已顶到当前上限」（Q67）：上限随 facts 变化，
        // 只在 next 变大时查会漏掉「算力没动、上限被 facts 抬/降」的边角。
        noteComputeCapReached();
    }

    /** `artifactType:"app"`：下发封印卷占位（带锁的「账户恢复码.txt」等）。 */
    private ObjectNode vaultArtifactsResponse() {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray("artifacts");
        arr.add(vaultArtifact("app.vault.account_key", "bookcipher", "账户恢复码.txt",
                "文稿/账户恢复码.txt", "bookcipher.solved",
                "输入口令", "我论文里的诗。他没能拯救的她的名字。"));
        if (knownFacts.contains("cult.zip.downloaded")) {
            arr.add(vaultArtifact("app.vault.cult_zip", "cult", "宇宙真相.zip",
                    "下载/宇宙真相.zip", "cult.unpacked",
                    "输入口令", "六位数字。祂让我看见的，都在这里。"));
        }
        root.put("ok", true);
        return root;
    }

    private ObjectNode vaultArtifact(String id, String puzzle, String title, String path,
            String unlockedWhen, String placeholder, String hint) {
        ObjectNode a = MAPPER.createObjectNode();
        a.put("id", id);
        a.put("type", "app");
        a.put("surfacedAt", 0L);
        ObjectNode data = a.putObject("data");
        data.put("app_kind", "password_prompt");
        data.put("command", "vault.unlock");
        data.put("puzzle_id", puzzle);
        data.put("title", title);
        data.put("vault_path", path);
        data.put("vault_kind", "file");
        data.put("unlocked_when", unlockedWhen);
        data.put("placeholder", placeholder);
        data.put("hint", hint);
        return a;
    }

    /**
     * `vault.unlock`：客户端弹口令框后发 `{puzzleId, tokens:[口令]}`（也有 key/password/token 变体）。
     * 成功回 `{ok:true, result:{ok:true}}` 并补发事实；失败回 `{ok:true, result:{ok:false}}`
     * —— 前端按 `result.ok` 判断，和 exe 的形状一致。
     */
    private ObjectNode vaultUnlock(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        JsonNode inner = payload.path("payload");
        String pid = inner.path("puzzleId").asString("").strip();
        java.util.List<String> tokens = new java.util.ArrayList<>();
        if (inner.path("tokens").isArray()) {
            for (JsonNode t : inner.path("tokens")) {
                tokens.add(t.asString(""));
            }
        }
        for (String key : new String[] {"key", "password", "token"}) {
            String v = inner.path(key).asString("");
            if (!v.isBlank()) {
                tokens.add(v);
            }
        }
        java.util.function.Predicate<java.util.List<String>> matches = keys -> tokens.stream()
                .map(LocalArcadeWebSocket::normKey)
                .anyMatch(t -> !t.isEmpty() && keys.stream().anyMatch(k -> k.contains(t)));
        String hit = null;
        if (VAULT_KEYS.containsKey(pid) && matches.test(VAULT_KEYS.get(pid))) {
            hit = pid;
        }
        if (hit == null) {
            for (var entry : VAULT_KEYS.entrySet()) {
                if (matches.test(entry.getValue())) {
                    hit = entry.getKey();
                    break;
                }
            }
        }
        boolean ok = hit != null;
        root.put("ok", true);
        root.putObject("result").put("ok", ok);
        if (ok) {
            String fact = VAULT_FACT.get(hit);
            var runtime = this.observer;
            if (fact != null && runtime != null && !knownFacts.contains(fact)) {
                runtime.acceptServerFact(fact);
            }
        }
        log.info("arcade: vault.unlock puzzle={} ok={}{}", pid, ok, hit == null ? "" : " (" + hit + ")");
        return root;
    }

    /** 口令归一化：小写、去掉非字母数字/汉字（Node `normKey`）。 */
    private static String normKey(String raw) {
        return raw == null ? "" : raw.toLowerCase(java.util.Locale.ROOT).replaceAll("[^0-9a-z\u4e00-\u9fff]", "");
    }

    /**
     * 工件可见性（照 Node 版 `nori_proxy.js` 的 `visibleArtifact` 语义）。
     *
     * <ul>
     *   <li><b>mail</b>：{@link #STATIC_MAIL} 其余三封直接可见；第一封安全通告
     *       （`mail.advisory`）由 StoryBeats 在 `session.ready` 后 5s 发 `mail.advisory.unlocked`
     *       （Q82），之后同样只认 `<id>.unlocked`，不按时间轴 —— 否则开局就会看见通关邮件。</li>
     *   <li><b>signal_thread / signal_message</b>：没登录（{@code signal_daniel.unlocked}）
     *       一件都不给（开局是红点不是数字）；登录批次内的立刻可见；丹尼尔死信
     *       认 {@code daniel.deadman.delivered}。</li>
     *   <li><b>file</b>：{@link #LOCKED_FILE} 先过事实闸门；「文稿」目录常驻；
     *       「训练日志」等 {@code arg.memory.start}；「下载」与其余按时间轴。</li>
     * </ul>
     */
    private boolean visibleArtifact(String type, JsonNode a, long now) {
        String id = a.path("id").asString("");
        long surfacedAt = a.path("surfacedAt").asLong(0);
        switch (type) {
            case "mail" -> {
                if (STATIC_MAIL.contains(id)) {
                    return true;
                }
                return knownFacts.contains(id + ".unlocked");
            }
            case "signal_thread", "signal_message" -> {
                if (!knownFacts.contains(SIGNAL_UNLOCKED_FACT)) {
                    return false;
                }
                // 解锁批次 = 包里 signal 工件的最小 surfacedAt + 5 分钟（WorldPack.sigUnlockBatch，
                // 照 Node 版 SIG_UNLOCK_BATCH）。不能取「登录那一刻的 now」——会把丹尼尔死信、
                // OpenFlaw 托管、托付附件等更晚的消息一起放出来（G19）。
                long batch = this.worldPack == null ? 0L : this.worldPack.sigUnlockBatch();
                if (batch > 0 && surfacedAt > 0 && surfacedAt <= batch) {
                    return true;
                }
                // 核验通过后，丹尼尔线程里托付的附件立即可见（Node 版 daniel.evidence_unlocked 分支）。
                if ("signal_message".equals(type)
                        && knownFacts.contains("daniel.evidence_unlocked")
                        && "daniel".equals(a.path("data").path("thread_id").asString(""))) {
                    return true;
                }
                // 丹尼尔的死信 dm1：官方与 daniel.deadman.delivered 同一刻出现（Node 版
                // SIGNAL_MSG_FACT 只认这一条，不按 thread 放宽）。
                if ("signal_message".equals(type)
                        && "signal.daniel.dm1".equals(id)
                        && knownFacts.contains("daniel.deadman.delivered")) {
                    return true;
                }
                return false;
            }
            case "file" -> {
                String locked = LOCKED_FILE.get(id);
                if (locked != null) {
                    return knownFacts.contains(locked);
                }
                if (sealedGates().containsKey(id)) {
                    // 密封卷整卷列出，锁定态由客户端按 cipher/threshold 渲染（正文在 sealedArtifact 里剥）。
                    return true;
                }
                String folder = a.path("data").path("folder").asString("");
                if (folder.startsWith("文稿")) {
                    return true;
                }
                if (folder.contains("训练日志")) {
                    return knownFacts.contains("arg.memory.start");
                }
                if ("下载".equals(folder)) {
                    // 下载目录：官方是「下载过才出现」，不按时间轴（Node 版 FILE_DL/DOWNLOADED）。
                    String fact = a.path("data").path("download_fact").asString("");
                    if (!fact.isBlank() && knownFacts.contains(fact)) {
                        return true;
                    }
                    for (java.util.Map.Entry<String, java.util.List<String>> entry
                            : DOWNLOAD_FACT_FILES.entrySet()) {
                        if (entry.getValue().contains(id) && knownFacts.contains(entry.getKey())) {
                            return true;
                        }
                    }
                    if (downloadedFiles.contains(id)) {
                        return true;
                    }
                    // 客户端自己发的 `*.downloaded` 事实（如 qfr.downloaded → QFR-9000.exe，
                    // Node 版 dlFactHit）：下载按钮在页面里只 emitFact，不发 dispatch。
                    return downloadedByFact(id, a.path("data").path("display_path").asString(""));
                }
                return surfacedAt > 0 && surfacedAt <= now;
            }
            default -> {
                return true;
            }
        }
    }

    /**
     * 客户端自己发的下载事实（`qfr.downloaded`、`cult.zip.downloaded` 等）→ 放出对应文件。
     * Node 版 `dlFactHit`：fact stem 与文件 id/文件名归一化后互相包含即命中。
     */
    private boolean downloadedByFact(String fileId, String displayPath) {
        String name = displayPath.contains("/")
                ? displayPath.substring(displayPath.lastIndexOf('/') + 1) : displayPath;
        String normName = dlNorm(name);
        String normId = dlNorm(fileId);
        for (String fact : knownFacts) {
            if (!(fact.endsWith(".downloaded") || fact.endsWith(".download"))) {
                continue;
            }
            String stem = fact.substring(0, fact.lastIndexOf('.'));
            String key = dlNorm(stem);
            if (key.length() < 3) {
                continue;
            }
            if (normName.length() >= 4 && (normName.contains(key) || key.contains(normName))) {
                return true;
            }
            if (normId.length() >= 4 && normId.contains(key)) {
                return true;
            }
        }
        return false;
    }

    /** Node 版 `dlNorm`：小写、去扩展名、只留字母数字。 */
    private static String dlNorm(String s) {
        if (s == null) {
            return "";
        }
        return s.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\.[a-z0-9]{2,5}$", "")
                .replaceAll("[^a-z0-9]+", "");
    }

    /**
     * 下载命令记账（Node 版 `DOWNLOADED`）：`download/save/export` 类命令里带的 id/文件名，
     * 直接文件命中，或按文件名匹配到 file 工件。下载目录只放下载过的（官方语义）。
     */
    private void recordDownload(JsonNode cmd) {
        if (cmd == null || !cmd.isObject()) {
            return;
        }
        String type = cmd.path("type").asString("");
        if (!type.matches(".*(download|save|export).*")) {
            return;
        }
        java.util.List<String> values = new java.util.ArrayList<>();
        for (String key : new String[]{"id", "fileId", "lookup_key", "name", "filename", "path"}) {
            String value = cmd.path(key).asString("");
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        if (values.isEmpty()) {
            return;
        }
        for (JsonNode artifact : store().list("file", null)) {
            String fid = artifact.path("id").asString("");
            String displayPath = artifact.path("data").path("display_path").asString("");
            String name = displayPath.contains("/")
                    ? displayPath.substring(displayPath.lastIndexOf('/') + 1) : displayPath;
            for (String value : values) {
                if (value.equals(fid) || (!name.isBlank() && (value.equals(name) || value.endsWith(name)))) {
                    downloadedFiles.add(fid);
                }
            }
        }
        log.debug("arcade: 记录下载 {}（已下载 {} 个文件）", values, downloadedFiles.size());
    }

    /** `manifold.artifacts.fetch`：`{artifactType, lookup_key}` → `{ok, artifact}` / `{ok:false,status:404}`。 */
    private ObjectNode fetchResponse(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        String type = payload == null ? "" : payload.path("artifactType").asString("");
        String lookupKey = payload == null ? "" : payload.path("lookup_key").asString("");
        if (type.isBlank() || lookupKey.isBlank()) {
            root.put("ok", false);
            root.put("status", 404);
            root.put("body", "artifactType and lookup_key are required");
            return root;
        }
        JsonNode artifact = store().fetch(type, lookupKey);
        if (artifact == null) {
            root.put("ok", false);
            root.put("status", 404);
            return root;
        }
        root.put("ok", true);
        root.set("artifact", withBountyMark(artifact));
        return root;
    }

    /**
     * `manifold.command.request`：本地实现的两类命令。
     *
     * <ul>
     *   <li>{@code client.emitFact}：等价于一条 dispatch 的 emitFact：真正记账的是
     *       {@code observeUpstreamFrame}。</li>
     *   <li>{@code signal.recover} / {@code signal.login}：Signal 的账号恢复与登录。
     *       恢复码来自世界包里的 `文稿/账户恢复码.txt`（{@code file.recovery_keys}）；
     *       登录成功由前端自己 emit {@code signal.login} 事实（{@code signal_daniel.unlocked}），
     *       这里只负责回执 —— 不代替前端推进剧情。</li>
     * </ul>
     *
     * <p>其它命令（如 `signal.daniel.verify`）本地没有实现，**明确回 ok:false**，
     * 不假装成功 —— 让调用方走自己的失败分支，比回一个空 result 更难排查。
     */
    private ObjectNode commandResponse(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        String command = payload == null ? "" : payload.path("command").asString("");
        if (command.isBlank()) {
            root.put("ok", false);
            root.put("error", "command is required");
            return root;
        }
        if ("client.emitFact".equals(command)) {
            String factId = payload.path("payload").path("factId").asString("");
            if (factId.isBlank()) {
                root.put("ok", false);
                root.put("error", "payload.factId is required");
                return root;
            }
            // 【G18】前端走的是 manifold.command.request（event 帧），不经 observeUpstreamFrame，
            // 只在上面 ack 一句"queued" 是不会记账的 —— 存档里永远没有这个 fact，
            // 于是「下载」目录里看不到刚下载的论文。这里直接交给会话记账：
            // onFactInLoop 会 emit fact、推 StoryBeats，并经 syncFacts 广播刷新工件可见性。
            if (observer != null) {
                observer.acceptServerFact(factId);
            }
            root.put("ok", true);
            root.putObject("result").put("queued", true);
            return root;
        }
        if ("concord.login.submit".equals(command)) {
            return concordLogin(payload);
        }
        if ("nori.say".equals(command)) {
            return noriSay(payload);
        }
        if ("signal.recover".equals(command)) {
            return signalRecover(payload);
        }
        if ("idle.sync".equals(command)) {
            // 算力小游戏每次同步都带上限；归档区恢复按它逐份放出来（Node 版同款）。
            setMaxCompute(payload.path("payload"));
            root.put("ok", true);
            root.putObject("result").put("ok", true);
            return root;
        }
        if ("signal.login".equals(command)) {
            return signalLogin(payload);
        }
        if ("signal.daniel.verify".equals(command)) {
            return signalDanVerify(payload);
        }
        if ("vault.unlock".equals(command)) {
            return vaultUnlock(payload);
        }
        if (command.startsWith("nas.")) {
            // 终端 ssh 剧情（nas.connect / nas.list / nas.read / nas.download）：
            // 旧 Node 的 handleNas 搬过来；不认识的子命令返回 null，走下面的未实现分支。
            ObjectNode answer = nasCommand(command.substring(4), payload.path("payload"));
            if (answer != null) {
                return answer;
            }
        }
        log.debug("arcade: 未实现的本地命令 {}（回 ok:false）", command);
        root.put("ok", false);
        root.put("error", "local backend does not implement command: " + command);
        return root;
    }

    // ── concord 后台登录（Q95）─────────────────────────────────────────────────

    /** concord 登录页要求的密码（来源：NoriOSNew/_arch/106 文档的录像考古，Day 77 日记）。 */
    static final String CONCORD_ADMIN_PASSWORD = "xiaoyu1123";

    /**
     * 处理 {@code concord.login.submit}（浏览器页面 `https://concord-clinic.med/login` 的登录表单）。
     *
     * <p>密码对：写 {@code jack.backend_access}（登录页自己也订阅这个 fact），
     * 回 {@code result {ok:true, redirect:"/admin"}} —— 页面据此 `window.arcade.navigate('/admin')`。
     * 密码错：与 nas.* 一样把业务失败放在 {@code result.ok=false}，页面显示「密码不正确」。
     *
     * <p>注意：世界包里没有 concord 的 /admin 页面（Q95），登录成功也只会跳到不存在的页面。
     */
    private ObjectNode concordLogin(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        String password = payload == null ? "" : payload.path("payload").path("password").asString("");
        if (!CONCORD_ADMIN_PASSWORD.equals(password)) {
            root.put("ok", true);
            root.putObject("result").put("ok", false);
            return root;
        }
        if (observer != null) {
            observer.acceptServerFact("jack.backend_access");
        }
        root.put("ok", true);
        root.putObject("result").put("ok", true).put("redirect", "/admin");
        return root;
    }

    // ── 寒月（韩越）的家用 NAS：终端 ssh 剧情（旧 Node handleNas 的 Java 版）─────────────

    /**
     * 处理 {@code nas.connect / nas.list / nas.read / nas.download}。
     *
     * <p>返回形状对齐前端命令桥：外层 {@code {ok:true, result:{...}}}，
     * 业务失败（连接被拒、路径不存在、二进制不能 cat）放在 {@code result.ok=false} 里 ——
     * 前端 {@code F()} 读的是 result.ok，不是外层 ok。
     *
     * <p>连通 / 下载成功都走 {@code observer.acceptServerFact} 记账：onFactInLoop 会 emit fact、
     * 推 StoryBeats，并经 syncFacts 广播刷新工件可见性（与 G18 的 client.emitFact 同一路径）。
     *
     * <p>不认识子命令返回 null，由调用方回 "does not implement"（不假装成功）。
     */
    private ObjectNode nasCommand(String sub, JsonNode payload) {
        JsonNode p = payload == null ? MAPPER.createObjectNode() : payload;
        ObjectNode result = MAPPER.createObjectNode();
        switch (sub) {
            case "connect" -> {
                String host = firstNonBlank(p, "host", "target");
                if (!NasSimulator.hostAllowed(host)) {
                    result.put("ok", false);
                    result.put("error", "连接被拒绝");
                    break;
                }
                result.put("ok", true);
                result.put("motd", NasSimulator.MOTD);
                // 连通事实：旧 Node 只在第一次成功连接时补一条 nas.connected。
                if (observer != null && !knownFacts.contains(NasSimulator.CONNECTED_FACT)) {
                    observer.acceptServerFact(NasSimulator.CONNECTED_FACT);
                }
            }
            case "list" -> {
                String path = NasSimulator.resolve(firstNonBlank(p, "path", "dir", "target", "cwd"));
                if (!NasSimulator.exists(path)) {
                    result.put("ok", false);
                    result.put("error", "ls: " + path + ": No such file or directory");
                    break;
                }
                result.put("ok", true);
                ArrayNode arr = result.putArray("entries");
                for (NasSimulator.Entry e : NasSimulator.dirEntries(path)) {
                    arr.addObject().put("name", e.name()).put("kind", e.kind());
                }
            }
            case "read" -> {
                String path = NasSimulator.resolve(firstNonBlank(p, "path", "dir", "target", "cwd"));
                NasSimulator.File f = NasSimulator.file(path);
                if (f == null) {
                    result.put("ok", false);
                    result.put("error", "cat: " + path + ": No such file or directory");
                } else if (f.binary()) {
                    result.put("ok", false);
                    result.put("error", "cat: " + path + ": binary file, 请用 download");
                } else {
                    result.put("ok", true);
                    result.put("text", f.text());
                }
            }
            case "download" -> {
                String path = NasSimulator.resolve(firstNonBlank(p, "path", "dir", "target", "cwd"));
                NasSimulator.File f = NasSimulator.file(path);
                if (f == null || !f.binary()) {
                    result.put("ok", false);
                    result.put("error", "找不到可下载的文件：" + path);
                    break;
                }
                if (f.error() != null) {
                    result.put("ok", false);
                    result.put("error", f.error() + ": " + path);
                    break;
                }
                String fact = f.downloadFact();
                String fileId = f.fileId();
                boolean already = (fact != null && knownFacts.contains(fact))
                        || (fileId != null && downloadedFiles.contains(fileId));
                result.put("ok", true);
                result.put("filename", NasSimulator.base(path));
                if (fact != null) {
                    result.put("downloadFact", fact);
                }
                result.put("already", already);
                if (fileId != null) {
                    downloadedFiles.add(fileId);
                }
                // 下载事实走会话记账：onFactInLoop 会 emit fact、推 StoryBeats、syncFacts 广播刷新工件。
                if (observer != null && fact != null) {
                    observer.acceptServerFact(fact);
                }
            }
            default -> {
                return null;
            }
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.put("ok", true);
        root.set("result", result);
        return root;
    }

    /** 旧 Node 的 {@code p.path || p.dir || p.target || p.cwd || ''}：按顺序取第一个非空字符串。 */
    private static String firstNonBlank(JsonNode p, String... keys) {
        for (String k : keys) {
            JsonNode v = p.path(k);
            if (v.isString() && !v.asString().isBlank()) {
                return v.asString();
            }
        }
        return "";
    }

    // ── 省钱喵（bounty）：提交页面/文件 → dirt 事实 + 可提交标记 ──────────────

    /** 省钱喵可提交的网页：url 含关键字 → dirt 事实（Node 版 BOUNTY_MATERIAL / Rust bounty_submit）。 */
    private static final String[][] BOUNTY_URL_FACTS = {
        {"frank_mercer48", "dirt.frank"},
        {"mags_cole", "dirt.maggie"},
        {"jackwhite", "dirt.jack"},
    };

    /** 省钱喵可提交的 PDF：file 工件 id / display_path 关键字 → dirt 事实。 */
    private static final String[][] BOUNTY_FILE_FACTS = {
        {"daniel_retraction", "dirt.daniel"},
        {"撤稿往来", "dirt.daniel"},
        {"hanyue_consent", "dirt.hanyue_ssh"},
        {"deep-dive-consent", "dirt.hanyue_ssh"},
        {"futurum_aleph_obs", "dirt.futurum_aleph_obs"},
        {"aleph-obs", "dirt.futurum_aleph_obs"},
    };

    /** 省钱喵可识别的页面标记（Node 版 MARK_DIV 原文）：页内脚本见到它就上报「可提交」。 */
    private static final String BOUNTY_MARK = "<div data-arcade-submit id=\"arcade-bounty-slot\" "
            + "style=\"min-height:52vh;display:flex;align-items:center;justify-content:center;margin:24px 0;"
            + "border:1px dashed #c9d3e2;border-radius:12px;color:#7b8798;"
            + "font:14px/1.8 system-ui,-apple-system,sans-serif\">"
            + "这里有可兑换的优惠凭据 · 省钱喵可识别</div>";

    /** 省钱喵标记关键字（Node 版 BOUNTY_MATERIAL）。 */
    private static final String[] BOUNTY_MATERIAL = {
        "frank_mercer48", "mags_cole", "daniel_retraction", "撤稿往来",
        "futurum_aleph_obs", "aleph-obs", "hanyue_consent", "deep-dive-consent",
    };

    /**
     * `manifold.bounty.submit`：省钱喵提交页面/文件 → 发 dirt 事实（Rust `bounty_submit` 语义）。
     * 门控：knownFacts 里没有 `bounty.ext_installed` 时一律不认（玩家还没装扩展）。
     */
    private ObjectNode bountySubmit(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        if (!knownFacts.contains("bounty.ext_installed")) {
            root.put("ok", false);
            return root;
        }
        JsonNode p = payload == null ? MAPPER.createObjectNode() : payload;
        String fileId = p.path("fileId").asString("").trim();
        String url = p.path("url").asString("").trim().toLowerCase();
        String fact = null;
        if (!fileId.isEmpty()) {
            fact = bountyFileFact(fileId);
        }
        if (fact == null && !url.isEmpty() && bountyPageKnown(url)) {
            for (String[] g : BOUNTY_URL_FACTS) {
                if (url.contains(g[0])) {
                    fact = g[1];
                    break;
                }
            }
        }
        if (fact == null) {
            root.put("ok", false);
            return root;
        }
        if (observer != null && !knownFacts.contains(fact)) {
            observer.acceptServerFact(fact);
        }
        root.put("ok", true);
        root.put("fact", fact);
        log.info("arcade: 省钱喵提交 → {}（{}）", fact, fileId.isEmpty() ? url : fileId);
        return root;
    }

    /** fileId 按 file 工件的 id / display_path 匹配 dirt 事实（大小写不敏感）。 */
    private String bountyFileFact(String fileId) {
        String hay = fileId.toLowerCase();
        for (JsonNode artifact : store().list("file", null)) {
            String id = artifact.path("id").asString("");
            String path = artifact.path("data").path("display_path").asString("");
            String name = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
            if (id.equalsIgnoreCase(fileId) || path.equalsIgnoreCase(fileId) || name.equalsIgnoreCase(fileId)
                    || hay.contains(id.toLowerCase())) {
                for (String[] g : BOUNTY_FILE_FACTS) {
                    if (id.toLowerCase().contains(g[0])) {
                        return g[1];
                    }
                }
            }
        }
        for (String[] g : BOUNTY_FILE_FACTS) {
            if (hay.contains(g[0])) {
                return g[1];
            }
        }
        return null;
    }

    /** url 必须对应世界包里真实存在的 browser_page（去尾斜杠、大小写不敏感；Rust 同款）。 */
    private boolean bountyPageKnown(String url) {
        String norm = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        for (JsonNode page : store().list("browser_page", null)) {
            String u = page.path("data").path("url").asString("").trim().toLowerCase();
            if (u.endsWith("/")) {
                u = u.substring(0, u.length() - 1);
            }
            if (u.equals(norm)) {
                return true;
            }
        }
        return false;
    }

    /** 是不是省钱喵可识别的页面（Node 版 isBountyPage：关键字任一命中，或 pulse/忆链里的 frank、麦吉）。 */
    private static boolean isBountyPage(String id, String url) {
        String hay = (id + " " + url).toLowerCase();
        for (String k : BOUNTY_MATERIAL) {
            if (hay.contains(k)) {
                return true;
            }
        }
        return (hay.contains("pulse.social") || hay.contains("memorachain.xyz"))
                && (hay.contains("frank_mercer48") || hay.contains("mags_cole"));
    }

    /**
     * 给 browser_page 工件补上省钱喵标记（Node 版 markBody）：拷贝后改 `data.body_html`，
     * 不动 Store 里的共享节点；非 browser_page / 非目标页 / 已有标记时原样返回。
     */
    private static JsonNode withBountyMark(JsonNode artifact) {
        if (artifact == null || !"browser_page".equals(artifact.path("type").asString(""))
                || !artifact.isObject() || !artifact.path("data").isObject()) {
            return artifact;
        }
        ObjectNode data = (ObjectNode) artifact.get("data");
        String html = data.path("body_html").asString("");
        if (html.isEmpty() || !isBountyPage(artifact.path("id").asString(""), data.path("url").asString(""))
                || html.contains("data-arcade-submit")) {
            return artifact;
        }
        int at = html.toLowerCase().lastIndexOf("</body>");
        String marked = at >= 0 ? html.substring(0, at) + BOUNTY_MARK + html.substring(at) : html + BOUNTY_MARK;
        ObjectNode copy = ((ObjectNode) artifact).deepCopy();
        ((ObjectNode) copy.get("data")).put("body_html", marked);
        return copy;
    }

    /** 世界包：Signal 的恢复码与临时密码都从它读（`variables.signalTempPassword`）。 */
    private volatile net.siniplise.noriosbackend.content.WorldPack worldPack;

    /** Signal 登录成功要补发的事实（官方由服务端发；本地没有上游，直接记账）。 */
    private static final String SIGNAL_UNLOCKED_FACT = "signal_daniel.unlocked";

    /**
     * 开局不收件闸门的邮件：这三封官方从第一天就躺在收件箱里（Node 版 `STATIC_MAIL`）。
     * 第一封《【安全通告】弗图姆服务端口检测到未授权 AI 实例》（`mail.advisory`）已移出：
     * 它原来开局即静默可见，前端基线把它吞掉、永远不弹通知；现在改由 StoryBeats 在
     * `session.ready` 后 5s 发 `mail.advisory.unlocked`，让冷开场演出期间到达、进入游戏后
     * 以 notification_06 播一次（Q82，用户 m09186/m09202）。
     * 其余邮件一律只认 `<id>.unlocked` 事实 —— 按 `surfacedAt` 时间轴放行会让通关邮件
     * 在开局就漏进来（Node 版 2026-09-25/27 已经踩过两次）。
     */
    private static final java.util.Set<String> STATIC_MAIL = java.util.Set.of(
            "mail.acq_strategic", "mail.researcher_decline", "mail.journalist_apology");

    /**
     * 被锁的文件 → 解锁它的事实（Node 版 `LOCKED_FILE`）。
     * `文稿/账户恢复码.txt` 在书页密码解开之前不出现，哪怕它在「文稿」目录里。
     */
    private static final java.util.Map<String, String> LOCKED_FILE = java.util.Map.of(
            "file.recovery_keys", "bookcipher.solved");

    /** Signal 登录成功那一刻（毫秒，0=未登录）。解锁批次内的短信立刻可见（Node `SIG_UNLOCK_BATCH`）。 */
    private volatile long signalUnlockBatch;

    /**
     * 「玩家点了下载」的 fact → 文件 id（前端 `downloads-xYYIzO4D.js` 的映射表 + Node 版 FILE_DL 硬编码）。
     *
     * <p>下载是玩家操作，不是时间轴：页面里的下载按钮 emit 一条 `*.downloaded`，
     * 服务端收到就把对应文件放进「下载」目录。**不要按 fact 严格门控**——玩家点了
     * 就该看见文件（ARG 语义）；这张表只是把 fact 名字对到文件 id。
     */
    private static final java.util.Map<String, java.util.List<String>> DOWNLOAD_FACT_FILES = java.util.Map.of(
            "qfr.downloaded", java.util.List.of("file.qfr_exe"),
            "paper.downloaded", java.util.List.of("file.paper_pdf"),
            "daniel.retraction.downloaded", java.util.List.of("file.daniel_retraction"),
            "download.hanyue_consent", java.util.List.of("file.hanyue_consent"),
            "ftclr.downloaded", java.util.List.of("file.ft_clr_311"),
            "futurum.doc1.downloaded", java.util.List.of("file.futurum_si_eval"),
            "futurum.doc2.downloaded", java.util.List.of("file.futurum_aleph_obs"),
            "futurum.doc3.downloaded", java.util.List.of("file.futurum_unk"));

    /**
     * 算力上限（Node 版 `MAX_COMPUTE`）：`-1` = 还没收到过 `idle.sync`。
     *
     * <p>归档区密封卷的恢复是「装了 QFR-9000 之后，按算力阈值逐份恢复」：
     * 阈值没到之前正文剥掉，客户端按 `cipher` + `threshold` 显示「加密（未破解）」和进度。
     * 只认客户端上报的值（idle 小游戏 `idle.sync`），不拿世界包里的通关值——
     * 否则开局就满足所有阈值，归档区会一次性全开（Node 版 2026-09-26 踩过）。
     */
    private volatile double maxCompute = -1;
    /**
     * 当前算力（不是「本局最高」）：注入脚本 nori-render-fix.js 在 idle.sync 帧里补的
     * {@code compute}。maxComputeThisRun 会从浏览器 localStorage 继承旧账号/旧局的高值
     * （用户 m06341/m06381/m06403：算力只有 2 却弹算力信、新号误解锁 10 个归档文件），
     * 所以「抵达上限」与归档恢复阈值都以当前算力为准；旧客户端没带 compute 时才回退。
     */
    private volatile double currentCompute = -1;

    /** 密封卷恢复节流（Node 版 `RECOVER_LAST`，1500ms）。 */
    private volatile long recoverLast;

    /**
     * 质疑揭示后的静默截止时刻（Q74）。蛋糕对决的质疑揭示动画由前端串起来（翻牌 + 3s 停留，
     * 旧 `Pacer.AFTER_REVEAL_MS` 下限 11.5s）；不论质疑是玩家发起还是她发起，下一拍都要等满。
     */
    private volatile long revealHoldUntil;

    /** 密封卷：文件 id → {恢复事实, 算力阈值}（Node 版 `FILE_GATE`）。懒构建，第一次用到时读世界包。 */
    private Map<String, Gate> sealedGates;

    /** 玩家下载过的文件（Node 版 `DOWNLOADED`）：下载目录「下载过才出现」。 */
    private final java.util.Set<String> downloadedFiles = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 一条密封卷的恢复条件：`fact`（官方 `recover.*`）或 `threshold`（算力到阈值且装了 QFR）。 */
    private record Gate(String fact, Double threshold) {
    }

    /**
     * 封印卷口令（Node 版 `VAULT_KEYS` 原样搬）：
     * 书页密码是诗里的名字（欧律狄刻），宇宙真相.zip 是播客里的六位数字，封印是灯塔词。
     * 比对走 {@link #normKey}（小写、去标点），与客户端提交前自己做的归一化一致。
     */
    private static final java.util.Map<String, java.util.List<String>> VAULT_KEYS = java.util.Map.of(
            "bookcipher", java.util.List.of("欧律狄刻", "欧律狄克", "eurydice", "euridice", "eurydike"),
            "cult", java.util.List.of("978208"),
            "seal", java.util.List.of("pharos", "法罗斯"));

    /** 解开封印卷后官方会发的事实（Node 版 `VAULT_FACT`）。 */
    private static final java.util.Map<String, String> VAULT_FACT = java.util.Map.of(
            "bookcipher", "bookcipher.solved", "cult", "cult.unpacked", "seal", "arg.seal_released");

    /**
     * `signal.recover`：校验恢复码 → 下发世界包里的临时密码。
     *
     * <p>恢复码是 `文稿/账户恢复码.txt` 的 `--- 消息 ---` 段（`XXXX-XXXX-XXXX-XXXX`），
     * 归一化后按 16 位大写与 {@link net.siniplise.noriosbackend.content.WorldPack#recoveryCodes()}
     * 比对；临时密码是包里的 `variables.signalTempPassword`（`sig-xxxx-xxxx`），
     * 不是本地随机生成 —— 本地产的密码在登录时必然对不上。
     */
    private ObjectNode signalRecover(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        net.siniplise.noriosbackend.content.WorldPack pack = this.worldPack;
        if (pack == null || !pack.loaded() || pack.tempPassword().isEmpty()) {
            root.put("ok", false);
            root.put("error", "invalid recovery code");
            return root;
        }
        String code = normalizeCode(payload.path("payload").path("recoveryCode").asString(""));
        String dashed = code.length() == 16 ? code.replaceAll("(.{4})(?=.)", "$1-") : code;
        if (code.length() != 16 || !pack.recoveryCodes().contains(dashed)) {
            root.put("ok", false);
            root.put("error", "invalid recovery code");
            return root;
        }
        root.put("ok", true);
        ObjectNode result = root.putObject("result");
        result.put("ok", true);
        result.put("tempPassword", pack.tempPassword());
        return root;
    }

    /**
     * `signal.login`：账号非空 + 密码等于世界包里的临时密码（大小写不敏感，同 Node 版）。
     *
     * <p>成功后若 `signal_daniel.unlocked` 还没发生过，由本地补发这条事实
     * （官方是服务端发；本地模式没有上游）。前端只有这样才会把丹尼尔线程放到 messenger。
     */
    private ObjectNode signalLogin(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        net.siniplise.noriosbackend.content.WorldPack pack = this.worldPack;
        String username = payload.path("payload").path("username").asString("").strip();
        String password = payload.path("payload").path("password").asString("").strip();
        String expected = pack == null ? "" : pack.tempPassword();
        if (username.isEmpty() || expected.isEmpty() || !expected.equalsIgnoreCase(password)) {
            root.put("ok", false);
            return root;
        }
        var runtime = this.observer;
        // 用 knownFacts 判断是否已发过：factsSnapshot() 只能在会话 loop 上读，
        // 这里是 WS receive 线程，直接调用会触发 LifecycleMachine 的线程断言并断连。
        if (runtime != null && !knownFacts.contains(SIGNAL_UNLOCKED_FACT)) {
            runtime.acceptServerFact(SIGNAL_UNLOCKED_FACT);
        }
        // 解锁批次不在这里赋值：可见性直接用 WorldPack.sigUnlockBatch()（包里最小 surfacedAt + 5 分钟，
        // 与 Node 版一致）。旧代码在这里写 System.currentTimeMillis() 会把所有信号消息当批内放行（G19）。
        root.put("ok", true);
        root.putObject("result").put("ok", true).put("username", username);
        return root;
    }

    // ── 丹尼尔身份核验（Node `handleDanVerify`）────────────────────────

    /** 三题答案（Node `VFY_STEPS` 原样）：问题 + 归一化后可接受的答案（逗号分隔）。 */
    private static final String[][] VFY_STEPS = {
            { "1/3 我的主人在弗图姆登记的姓氏？", "里夫,reeve,丹尼尔里夫,danielreeve" },
            { "2/3 我的主人在长大的地方？", "阿什福德,ashford,阿什福德郡" },
            { "3/3 我的主人养的那只猫，是什么品种？", "美国短毛猫,美短,银虎斑,虎斑,americanshorthair" },
    };
    private static final String VFY_DONE =
            "核验通过，主人托付的文件已解密，见下方附件——点按即可下载保存。";
    private static final String VFY_WRONG = "回答不正确。请再试一次。";

    /** 核验状态（Node `VFY`）：按世界 id 隔离，切世界自动重来。 */
    private int vfyStep;
    private boolean vfyStarted;
    private boolean vfyDone;
    private String vfyWorldId = "";

    /**
     * `signal.daniel.verify`：丹尼尔托管文件的身份核验（三题问答）。
     *
     * <p>空答案 = 打开线程时恢复当前题目（进行中才回）；`/verify` = 开始/重来；
     * 答案命中当前题 = 进下一题；答完第三题补发 `daniel.evidence_unlocked`
     * （官方由服务端发，本地没有上游）。文案与 Node 版逐字一致。
     */
    private ObjectNode signalDanVerify(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        String answer = payload.path("payload").path("answer").asString("");
        String normalized = normKey(answer);
        if (vfyWorldId == null || !vfyWorldId.equals(worldId())) {
            vfyStep = 0;
            vfyStarted = false;
            vfyDone = false;
            vfyWorldId = worldId();
        }
        java.util.List<String> reply = new java.util.ArrayList<>();
        if (normalized.isEmpty()) {
            if (vfyStarted && !vfyDone) {
                reply.add(question());
            }
        } else if ("verify".equals(normalized)) {
            if (!vfyStarted || vfyDone) {
                vfyStep = 0;
                vfyStarted = false;
                vfyDone = false;
            }
            vfyStarted = true;
            if (observer != null && !knownFacts.contains("daniel.verify.started")) {
                observer.acceptServerFact("daniel.verify.started");
            }
            reply.add(question());
        } else {
            int index = matchStep(normalized);
            if (index != vfyStep) {
                reply.add(VFY_WRONG);
                reply.add(question());
            } else if (vfyStep < VFY_STEPS.length - 1) {
                vfyStep += 1;
                reply.add("通过。");
                reply.add(question());
            } else {
                vfyStep = VFY_STEPS.length;
                vfyDone = true;
                reply.add(VFY_DONE);
                if (observer != null && !knownFacts.contains("daniel.evidence_unlocked")) {
                    observer.acceptServerFact("daniel.evidence_unlocked");
                }
            }
        }
        root.put("ok", true);
        ObjectNode result = root.putObject("result");
        ArrayNode arr = result.putArray("reply");
        for (String line : reply) {
            arr.add(line);
        }
        return root;
    }

    private String question() {
        int i = Math.min(vfyStep, VFY_STEPS.length - 1);
        return VFY_STEPS[i][0];
    }

    private static int matchStep(String normalized) {
        for (int i = 0; i < VFY_STEPS.length; i++) {
            for (String key : VFY_STEPS[i][1].split(",")) {
                if (normKey(key).equals(normalized)) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 恢复码归一化：去掉 `-`/空格等非字母数字，统一大写。 */
    private static String normalizeCode(String raw) {
        return raw.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT);
    }

    // ── 芯片通道（manifold.chip.*）────────────────────────────

    /** 芯片容量与每格冷却：取 4174 `sanitizeChip()` 的兜底值（5 格 / 5 分钟一格）。 */
    private static final int CHIP_CAPACITY = 5;

    private static final long CHIP_COOL_EVERY_MS = 300_000L;

    /** 装配补丁表（`persona/chip.json` 读到就叫，读不到就别叫 —— 空表 = 一律不接管）。 */
    public void attachChips(ChipCatalog catalog) {
        this.chips = catalog != null ? catalog : ChipCatalog.empty();
    }

    /** 芯片 `gate.once` 已触发过的键（内存集合；对齐老 Node 的 CHIP_ONCE，不落存档）。 */
    private final Set<String> chipOnce = ConcurrentHashMap.newKeySet();

    /** `manifold.chip.scan` 的 requestId 去重（对齐老 Node 的 CHIP_DONE，>200 清空）。 */
    private final Set<String> chipDone = ConcurrentHashMap.newKeySet();

    /** 芯片台词进语音队列的序号（qid = chip_<n>）。 */
    private final java.util.concurrent.atomic.AtomicLong chipLineSeq =
            new java.util.concurrent.atomic.AtomicLong();

    /** 她的芯片回应（/nori-chip）；null = 没接人格层（humanized_display 条目不会说话）。 */
    private volatile java.util.function.Function<ChipAsk, ChatReply> chipAnswerer;

    /** 芯片固定台词写记忆（/nori-scriptline）；null = 不写。 */
    private volatile Consumer<ChipMemory> chipMemorySink;

    /**
     * `manifold.chip.scan`：`{appId, windowType, contentKey, title?}` → `{kind, text}`。
     *
     * <p>text 只可能来自补丁表的 `display` / `display_stages`：官方读数由 4174 本地 exe 产出，
     * 删掉 4174 后没有来源；`humanized_display` 是给 LLM 的转述（会走 `/nori-chip`，不上屏）；
     * 世界包正文也不该整段塞进 OSD 那个小窗。所以「命中」= 键存在**且有可上屏读数**。
     *
     * <p>Q72：命中（gate 过）后还要按老 Node `chipRoute` 让 Nori 接话 —— 固定台词
     * （`fixed_chat` / `fixed`）直接上屏并写记忆；否则有 `humanized_display` 才走
     * `/nori-chip`。接话是另一条通道（chat 卡带的 `agentMessage`），读数回包与否不影响它。
     *
     * @return 要回给前端的 payload；{@code null} = 不接管（调用方不回帧）
     */
    private ObjectNode chipScan(JsonNode payload, String requestId) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        String appId = payload.path("appId").asString("").strip();
        String contentKey = payload.path("contentKey").asString("").strip();
        if (appId.isEmpty() || contentKey.isEmpty()) {
            // 前端 schema 是 .strict() 且这两个字段 min(1)，畸形帧不该出现；真来了也别抛。
            log.debug("arcade: chip.scan 缺 appId/contentKey（appId={}, contentKey={}），不接管",
                    appId, contentKey);
            return null;
        }
        if (requestId != null && !requestId.isEmpty()) {
            if (chipDone.size() > 200) {
                chipDone.clear();
            }
            if (!chipDone.add(requestId)) {
                return null;
            }
        }
        ChipCatalog.Hit hit = chips.hit(chipKeys(appId, contentKey), knownFacts);
        if (hit == null) {
            return null;
        }
        if (ChipCatalog.gateOnce(hit.entry()) && chipOnce.contains(ChipCatalog.onceKey(hit.entry()))) {
            // gate.once 已经说过一次了：不接管读数、也不再让她接话。
            return null;
        }
        scheduleChipReact(hit, payload.path("title").asString("").strip());
        if (hit.readout() == null || hit.readout().isEmpty()) {
            // 只有 fixed_chat / humanized_display 的条目：没有可上屏读数，但 Nori 仍要接话。
            return null;
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.put("kind", "readout");
        result.put("text", hit.readout());
        return result;
    }

    /** 补丁表命中后异步让她接话（LLM 是阻塞调用，不能卡 WS 线程）。 */
    private void scheduleChipReact(ChipCatalog.Hit hit, String title) {
        Runnable task = () -> {
            try {
                chipReact(hit, title);
            } catch (RuntimeException e) {
                log.warn("chip: 回应失败（旁路） key={}: {}", hit.key(), e.toString());
            }
        };
        if (agentRunner != null) {
            agentRunner.accept(task);
        } else {
            task.run();
        }
    }

    /**
     * 老 Node `chipRoute` 的 Java 版：① 固定台词优先（不调 LLM，改走记忆写入）；
     * ② 否则 `humanized_display` → `/nori-chip` → 上屏；③ 两者都没有 = 官方读数透传，
     * 不说话、不写记忆。
     */
    private void chipReact(ChipCatalog.Hit hit, String title) {
        JsonNode entry = hit.entry();
        boolean once = ChipCatalog.gateOnce(entry);
        String onceKey = ChipCatalog.onceKey(entry);
        List<String> fixed = ChipCatalog.fixedChat(entry);
        if (!fixed.isEmpty()) {
            String mood = safeEmotion(ChipCatalog.mood(entry, 0));
            log.info("chip: 固定台词 key={} lines={} mood={}", hit.key(), fixed.size(), mood);
            for (int i = 0; i < fixed.size(); i++) {
                chipSpeak(fixed.get(i), safeEmotion(ChipCatalog.mood(entry, i)));
            }
            if (once && onceKey != null && !onceKey.isEmpty()) {
                chipOnce.add(onceKey);
            }
            chipRemember(hit.key(), mood, fixed);
            return;
        }
        String bodyText = ChipCatalog.humanizedDisplay(entry);
        if (bodyText.isEmpty()) {
            log.debug("chip: 无正文 key={} -> 官方读数透传（不写记忆、不说话）", hit.key());
            return;
        }
        var answerer = chipAnswerer;
        if (answerer == null) {
            log.debug("chip: 未接 /nori-chip（key={}），不说话", hit.key());
            return;
        }
        String safeTitle = title == null ? "" : title;
        String memo = ChipCatalog.workingMemory(entry);
        if (memo.isEmpty()) {
            memo = "扫了《" + (safeTitle.isEmpty() ? "一个窗口" : safeTitle) + "》。";
        }
        if (memo.length() > 80) {
            memo = memo.substring(0, 80);
        }
        ChatReply reply = answerer.apply(new ChipAsk("authored", safeTitle, memo, bodyText));
        if (reply == null || reply.text() == null || reply.text().strip().isEmpty()) {
            return;
        }
        chipSpeak(reply.text().strip(), safeEmotion(reply.emotion()));
        if (once && onceKey != null && !onceKey.isEmpty()) {
            chipOnce.add(onceKey);
        }
    }

    /** 芯片的一句台词：先排进语音队列（/nori-line 取走合成），再作为 agentMessage 上 chat 卡带。 */
    private void chipSpeak(String text, String emotion) {
        String t = text == null ? "" : text.strip();
        if (t.isEmpty()) {
            return;
        }
        String emo = safeEmotion(emotion);
        if (observer != null) {
            try {
                observer.enqueue(new SpeechQueue.Line("chip_" + chipLineSeq.incrementAndGet(), 0, 1, t, emo));
            } catch (RuntimeException e) {
                log.warn("chip: 语音入队失败（旁路）: {}", e.toString());
            }
        }
        pushGameLine(t);
    }

    /** 固定台词写记忆：POST /nori-scriptline 的 Java 直调（beat=chip:<key 去掉前缀>，≤40 字，≤12 行）。 */
    private void chipRemember(String key, String emotion, List<String> lines) {
        Consumer<ChipMemory> sink = chipMemorySink;
        if (sink == null || lines == null || lines.isEmpty()) {
            return;
        }
        String rest = key == null ? "" : key.replaceFirst("^[a-z][a-z0-9_]*:", "");
        String beat = "chip:" + rest;
        if (beat.length() > 40) {
            beat = beat.substring(0, 40);
        }
        List<String> capped = lines.size() > 12 ? List.copyOf(lines.subList(0, 12)) : List.copyOf(lines);
        try {
            sink.accept(new ChipMemory(beat, safeEmotion(emotion), capped));
        } catch (RuntimeException e) {
            log.warn("chip: 记忆写入失败（旁路）: {}", e.toString());
        }
    }

    /** 情绪只能是 ChatEngine 认的那几个（前端 schema 会校验），不认识的就退回 neutral。 */
    private static String safeEmotion(String emotion) {
        if (emotion == null || emotion.isEmpty()) {
            return "neutral";
        }
        return ChatEngine.EMOTIONS.contains(emotion) ? emotion : "neutral";
    }

    /**
     * 候选键：主键 + （浏览器页）pageId 短键。
     *
     * <p>浏览器上行的 `contentKey` 是 `page:<完整 URL>`，而 chip.json 那半边是人写的短键
     * （`browser:browser.buckonair.episode.aleph-pro.aleph-pro`）。URL → pageId 只能问世界包要，
     * 查不到就只留主键（不猜）。
     */
    private List<String> chipKeys(String appId, String contentKey) {
        List<String> keys = new ArrayList<>(2);
        keys.add(ChipCatalog.key(appId, contentKey));
        if (contentKey.startsWith("page:")) {
            String url = contentKey.substring("page:".length());
            JsonNode page = store().fetch("browser_page", url);
            String pageId = page == null ? "" : page.path("id").asString("");
            if (!pageId.isEmpty()) {
                keys.add(ChipCatalog.key(appId, pageId));
            }
        }
        return keys;
    }

    /**
     * `manifold.chip.status`：`{}` → `{capacity, heat, coolEveryMs, serverNowMs}`。
     *
     * <p>它和 `manifold.chip.status.changed` 共用同一套 **strict** schema（多一个键前端就抛
     * Zod 错，见 HANDOFF.md §2.7「多一个 scanCount 就抛错」），所以这里只放这 4 个。
     *
     * <p>heat 从 `manifold.web` 的 `variables.chip.heat` 读（本地模式没有消耗点，恒 0 ⇒ 满格）。
     * **不给 `nextCoolAtMs`**：本地既不扣充能也不恢复，给了就等于倒计时到一个假时刻。
     */
    private ObjectNode chipStatus() {
        JsonNode chip = manifoldState(knownFacts).path("variables").path("chip");
        int heat = Math.max(0, Math.min(CHIP_CAPACITY, chip.path("heat").asInt(0)));
        ObjectNode root = MAPPER.createObjectNode();
        root.put("capacity", CHIP_CAPACITY);
        root.put("heat", heat);
        root.put("coolEveryMs", CHIP_COOL_EVERY_MS);
        root.put("serverNowMs", System.currentTimeMillis());
        return root;
    }

    /**
     * 世界服务回包（event 帧）。
     *
     * <p>必须带 {@code worldId}：前端 WS 接收入口按 {@code serverMessageSchema} 校验
     * （{@code {worldId: z.string(), type, channel, ...}.strict()}），缺了它整帧会被
     * {@code [arcade/client] Dropping invalid server message} 丢掉，表现是
     * {@code manifold.artifacts.request timed out after 5000ms}（2026-12-05 定位）。
     */
    private ObjectNode eventFrame(String channel, String cartridgeId, String requestId, ObjectNode payload) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
        frame.put("worldId", worldId());
        frame.put("channel", channel);
        frame.put("cartridgeId", cartridgeId);
        if (requestId != null && !requestId.isEmpty()) {
            frame.put("requestId", requestId);
        }
        frame.set("payload", payload);
        return frame;
    }

    // ── facts 下发（B1/B2）──────────────────────────────────

    /** 世界包 → store；没配世界包时给空 store（通道照常应答）。 */
    private net.siniplise.noriosbackend.content.ArtifactStore store() {
        net.siniplise.noriosbackend.content.ArtifactStore current = artifacts;
        return current != null ? current : net.siniplise.noriosbackend.content.ArtifactStore.empty(worldId());
    }

    /** 装配工件通道（世界包加载成功时由 `GatewayWebSocketConfig` 调）。 */
    public void attachArtifacts(net.siniplise.noriosbackend.content.WorldPack pack) {
        this.worldPack = pack;
        attachArtifacts(net.siniplise.noriosbackend.content.ArtifactStore.from(pack, worldId()));
    }

    public void attachArtifacts(net.siniplise.noriosbackend.content.ArtifactStore store) {
        this.artifacts = store;
    }

    /**
     * 异步对齐一次会话事实（B1/B2）。
     *
     * <p>为什么异步：{@code SessionRuntime.snapshot()} 只允许在会话 loop 线程上读，
     * 而这里是 WS 的 receive 线程 —— 同步 `.join()` 会互相等死。
     *
     * <p>为什么合并：一帧客户端消息可能触发多条事实，连续刷新会产出多次
     * {@code runtime_transition}（版本号乱跳、前端白白重取）。
     */
    void requestFactsRefresh() {
        if (observer == null) {
            return;
        }
        if (!factsRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            observer.snapshot().whenComplete((snap, err) -> {
                factsRefreshInFlight.set(false);
                if (err != null) {
                    log.debug("arcade: 读会话事实失败（不影响协议）: {}", err.toString());
                    return;
                }
                if (snap == null || snap.facts() == null) {
                    return;
                }
                try {
                    syncFacts(snap.facts());
                } catch (RuntimeException e) {
                    log.warn("arcade: facts 同步失败（不影响协议）: {}", e.toString());
                }
            });
        } catch (RuntimeException e) {
            factsRefreshInFlight.set(false);
            log.debug("arcade: 提交事实刷新失败: {}", e.toString());
        }
    }

    private static Set<String> factsInState(JsonNode state) {
        Set<String> out = new TreeSet<>();
        JsonNode factsNode = state.path("facts");
        if (factsNode.isObject()) {
            for (Map.Entry<String, JsonNode> e : factsNode.properties()) {
                if (e.getValue().asBoolean(false)) {
                    out.add(e.getKey());
                }
            }
        }
        return out;
    }

    /**
     * facts 投影同步（{@link #syncFacts}）所用 transition 的 cmd 类型。
     *
     * <p>不能写 {@code system.setState}：Nori.Web 桌面壳的 onTransition（qbe）把
     * {@code cmd.type === "system.setState"} 当成剧情跳转，会递增 {@code Fh.jumpEpoch}；
     * 桌面壳内层 Fragment 以 jumpEpoch 作 key，于是整壳重挂载——boot-shroud 重播（整屏黑一下）、
     * app-install-runtime 的安装运行时 aGe 被重置后首次同步就把 system.repaired 判成已下载，
     * dock 上的安装进度条/弹跳/红点全被跳过（见 docs/OPEN_QUESTIONS.md Q65）。
     * facts 同步不是跳转，用中性类型，让前端走 onTransition 的普通刷新分支
     * （facts store replace + artifacts.invalidated）。
     */
    static final String FACTS_SYNC_CMD = "system.syncFacts";

    /**
     * 把会话事实投影进 `manifold.web` 的 state，产出真实的 transition（B2）。
     *
     * <p>前端只认两件事：
     * ① {@code transition.events} 里有 {@code factEmitted}/{@code factRetracted}
     *    ⇒ 才重取 facts Set（`Cw(E)` 读 `state.facts`）；
     * ② {@code manifold.facts.changed.changedArtifactTypes} ⇒ 按类型重拉工件。
     * 所以 patch + event + 通知帧一个都不能少。
     *
     * <p>包可见：测试直接喂事实集合，不用起完整 SessionRuntime。
     */

    void syncFacts(Set<String> facts) {
        CartridgeRuntime runtime = mounted.get("manifold.web");
        if (runtime == null) {
            return;
        }
        Set<String> next = new TreeSet<>(facts == null ? Set.of() : facts);
        synchronized (commitLock) {
            // G22：比的是 state 里真实生效的 facts，不是 knownFacts 那个副本。
            // 两者错开过就再也修不回来（syncFacts 早退、前端永远空 facts）。
            Set<String> prev = factsInState(runtime.state());
            if (prev.equals(next)) {
                knownFacts = next;
                return;
            }
            ObjectNode newState = runtime.state().deepCopy();
            ObjectNode factsNode = newState.putObject("facts");
            for (String fact : next) {
                factsNode.put(fact, true);
            }
            List<String> emitted = new ArrayList<>();
            List<String> retracted = new ArrayList<>();
            for (String fact : next) {
                if (!prev.contains(fact)) {
                    emitted.add(fact);
                }
            }
            for (String fact : prev) {
                if (!next.contains(fact)) {
                    retracted.add(fact);
                }
            }
            ArrayNode events = MAPPER.createArrayNode();
            for (String fact : emitted) {
                ObjectNode event = events.addObject();
                event.put("type", "factEmitted");
                event.put("fact", fact);
            }
            for (String fact : retracted) {
                ObjectNode event = events.addObject();
                event.put("type", "factRetracted");
                event.put("fact", fact);
            }
            ObjectNode cmd = MAPPER.createObjectNode();
            cmd.put("type", FACTS_SYNC_CMD);
            CartridgeRuntime.Commit commit = runtime.commitState("system", cmd, newState, events);
            knownFacts = next;
            if (!commit.committed()) {
                return;
            }
            broadcast(transitionMessage("manifold.web", commit));
            broadcast(fenceMessage("manifold.web", runtime));
            // 不再广播 facts.changed：前端每收到一帧就按类型/全量重拉工件，
            // 每步剧情都重拉一次，邮件/文件窗口就跟着闪一下（2026-12-05 实机反馈）。
            // 只在工件可见性可能变化时发 invalidated，让前端定向重拉——Node 版也是这么做的。
            List<String> changedTypes = changedArtifactTypes(emitted, retracted);
            if (!changedTypes.isEmpty()) {
                broadcast(artifactInvalidatedMessage(changedTypes));
            }
            log.debug("arcade: facts 同步 v{}（+{} -{}，共 {}）",
                    commit.version(), emitted.size(), retracted.size(), next.size());
        }
        // 事实变化后顺手对一遍密封卷：qfr.installed 刚到的这一轮就能把到阈值的放出来。
        runRecovery();
    }

    /** `manifold.facts.changed`：客户端拿它决定要不要按类型重拉工件。 */
    private ObjectNode factsChangedMessage(List<String> emitted, List<String> retracted, Set<String> snapshot) {
        ObjectNode payload = MAPPER.createObjectNode();
        ArrayNode em = payload.putArray("emitted");
        emitted.forEach(em::add);
        ArrayNode re = payload.putArray("retracted");
        retracted.forEach(re::add);
        ObjectNode snap = payload.putObject("snapshot");
        for (String fact : snapshot) {
            snap.put(fact, true);
        }
        LinkedHashSet<String> types = new LinkedHashSet<>();
        for (String fact : emitted) {
            types.addAll(net.siniplise.noriosbackend.content.ArtifactHooks.artifactTypesFor(fact));
        }
        for (String fact : retracted) {
            types.addAll(net.siniplise.noriosbackend.content.ArtifactHooks.artifactTypesFor(fact));
        }
        if (!types.isEmpty()) {
            ArrayNode arr = payload.putArray("changedArtifactTypes");
            types.forEach(arr::add);
        }
        return eventFrame("manifold.facts.changed", "manifold.web", "", payload);
    }

    /** 把事实变化翻译成受影响的工件类型（facts.changed 的 changedArtifactTypes 同一来源，外加本地补表）。 */
    private static List<String> changedArtifactTypes(List<String> emitted, List<String> retracted) {
        LinkedHashSet<String> types = new LinkedHashSet<>();
        for (String fact : emitted) {
            types.addAll(artifactTypesForFact(fact));
        }
        for (String fact : retracted) {
            types.addAll(artifactTypesForFact(fact));
        }
        return List.copyOf(types);
    }

    /**
     * 一个事实会改变哪些工件类型的可见性。
     * 前缀规则之外，Node 版还有一张显式的 `ART_SIGNAL_HOOK` 表（解锁卷、死信、系统修复、教团压缩包），
     * 这里照搬成 {@link #EXTRA_ARTIFACT_TYPES}。
     */
    private static Set<String> artifactTypesForFact(String fact) {
        java.util.Set<String> types = new LinkedHashSet<>(
                net.siniplise.noriosbackend.content.ArtifactHooks.artifactTypesFor(fact));
        java.util.Set<String> extra = EXTRA_ARTIFACT_TYPES.get(fact);
        if (extra != null) {
            types.addAll(extra);
        }
        return types;
    }

    /** 前缀规则覆盖不到的事实 → 受影响的工件类型（Node `ART_SIGNAL_HOOK`）。 */
    private static final java.util.Map<String, java.util.Set<String>> EXTRA_ARTIFACT_TYPES = java.util.Map.of(
            "bookcipher.solved", java.util.Set.of("file"),
            "cult.unpacked", java.util.Set.of("file"),
            "arg.memory.start", java.util.Set.of("file"),
            "daniel.deadman.delivered", java.util.Set.of("signal_thread"),
            "signal_daniel.unlocked", java.util.Set.of("signal_thread", "signal_message"),
            "cult.zip.downloaded", java.util.Set.of("app"),
            "system.repaired", java.util.Set.of("app"));

    /** `manifold.artifacts.invalidated{reason}`：前端收到后重拉工件（payload schema `{reason:string}`）。 */
    private ObjectNode artifactInvalidatedMessage(List<String> types) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("reason", String.join(",", types));
        return eventFrame("manifold.artifacts.invalidated", "manifold.web", "", payload);
    }

    void mount(JsonNode node, Consumer<String> reply) {
        String cartridgeId = node.path("cartridgeId").asString("");
        String requestId = node.path("requestId").asString("");
        CartridgeRuntime runtime = mounted.get(cartridgeId);
        String transition;
        if (runtime != null) {
            transition = "already_mounted";
        } else {
            CartridgeEngine engine = registry.engine(cartridgeId);
            if (engine != null) {
                runtime = CartridgeRuntime.of(engine);
                mounted.put(cartridgeId, runtime);
                transition = "created";
            } else {
                // ★★ 未注册状态机的卡带：**不能给空对象 `{}`**（2026-11-15 修）。
                //
                //   前端每个卡带的 StartScreen/GameScreen 都会**无保护**读
                //   `state.settings.xxx`（cakeduel 那次就是 `o.settings.difficulty`，
                //   缺了直接抛 `Cannot read properties of undefined` ⇒ 整个窗口
                //   变成"内容加载失败"，看起来像后端挂了，实际只是少一个字段）。
                //
                //   ⇒ 给 golden 里 `cartridge_mounted` 的**真实形状**，
                //     只把 `gameState` / `game` 保持 null（= 还没开局，前端停在 start 屏）。
                //     给半成品的 game 反而更糟：它会去渲染牌桌然后崩。
                ObjectNode seed = initialStateFor(cartridgeId);
                if (seed.isEmpty()) {
                    log.warn("arcade: 卡带 {} 没有已知的初始 state 形状 —— "
                            + "前端可能停在空白界面（补形状请照 golden 的 cartridge_mounted）", cartridgeId);
                } else {
                    log.info("arcade: 挂载未实现状态机的卡带 {} —— 给最小合法 state（不要空对象）",
                            cartridgeId);
                }
                runtime = CartridgeRuntime.stateless(cartridgeId, seed);
                mounted.put(cartridgeId, runtime);
                transition = "created";
            }
        }
        broadcast(mountedMsg(cartridgeId, "", transition, false));
        reply.accept(mountedMsg(cartridgeId, requestId, transition, true).toString());
    }

    void unmount(JsonNode node, Consumer<String> reply) {
        String cartridgeId = node.path("cartridgeId").asString("");
        String requestId = node.path("requestId").asString("");
        if (!"chat".equals(cartridgeId)) {
            mounted.remove(cartridgeId);
            ObjectNode unmounted = MAPPER.createObjectNode();
            unmounted.put("type", "cartridge_unmounted");
            unmounted.put("worldId", worldId());
            unmounted.put("cartridgeId", cartridgeId);
            broadcast(unmounted);
        }
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "cartridge_unmounted_ack");
        ack.put("worldId", worldId());
        ack.put("cartridgeId", cartridgeId);
        ack.put("requestId", requestId);
        reply.accept(ack.toString());
    }

    // ── dispatch：真执行 + 广播 ──────────────────────────────

    void handleDispatch(JsonNode node, Consumer<String> reply) {
        String cartridgeId = node.path("cartridgeId").asString("");
        String requestId = node.path("requestId").asString("");
        String actor = node.path("actor").asString("player");
        JsonNode cmd = node.get("cmd");
        CartridgeRuntime runtime = mounted.get(cartridgeId);
        if (runtime == null) {
            reply.accept(dispatchFailure(cartridgeId, requestId, 0,
                    "Cartridge is not mounted", "dispatch_error").toString());
            return;
        }
        // expectedHeadVersion：前端带乐观锁。对不上就拒绝并回当前快照，让前端重新同步
        // （上游是静默丢弃 —— 那会变成"她为什么不动"的谜，我们不学）。
        if (node.has("expectedHeadVersion")) {
            long expected = node.path("expectedHeadVersion").asLong();
            if (expected != runtime.headVersion()) {
                ObjectNode failure = dispatchFailure(cartridgeId, requestId, runtime.headVersion(),
                        "Version mismatch: expected " + expected + ", head is " + runtime.headVersion(),
                        "version_mismatch");
                ArrayNode runtimes = failure.putArray("runtimes");
                runtimes.add(runtime.snapshot());
                log.info("arcade: {} dispatch {} version_mismatch expected={} head={}", cartridgeId,
                        cmd == null ? "" : cmd.path("type").asString(""), expected, runtime.headVersion());
                reply.accept(failure.toString());
                return;
            }
        }
        // 算力小游戏：前端用 dispatch 发 `idle.sync`（不是卡带命令）。只更新算力上限并回
        // `{prestige}`，不交给引擎 —— 引擎对未知 cmd 会抛 CommandRejected，前端就一直"没变化"。
        if (cmd != null && "idle.sync".equals(cmd.path("type").asString(""))) {
            setMaxCompute(cmd);
            ObjectNode result = MAPPER.createObjectNode();
            if (cmd.path("prestige").isObject()) {
                result.set("prestige", ((ObjectNode) cmd.path("prestige")).deepCopy());
            } else {
                ObjectNode prestige = result.putObject("prestige");
                prestige.put("maxCompute", Math.max(maxCompute, cmd.path("maxCompute").asDouble(0)));
                prestige.put("shards", cmd.path("shards").asDouble(0));
                prestige.put("abdications", cmd.path("abdications").asDouble(0));
                prestige.put("gemPowerUnlocked", cmd.path("gemPowerUnlocked").asBoolean(false));
                prestige.putArray("heritagesUnlocked");
            }
            reply.accept(dispatchSuccess(cartridgeId, requestId, runtime.headVersion(), true, result).toString());
            return;
        }
        CartridgeRuntime.Commit commit;
        ArrayNode collected = MAPPER.createArrayNode();
        // 提交与广播放在同一把锁里：facts 同步可能同时在另一条线程上提交
        // `manifold.web`，两者若交错，前端会先收到 v2 再收到 v1（版本回退/丢 patch）。
        synchronized (commitLock) {
            try {
                commit = runtime.dispatch(actor, cmd);
                // 笔画不进 state（commit 是 committed:false 的空 ack），所以必须在
                // "引擎认了这条命令"之后、committed 判断之外单独攒下来，
                // 否则她下一拍看图时永远是一张白纸。
                notePainting(cartridgeId, cmd);
            } catch (CommandRejected rejected) {
                reply.accept(dispatchFailure(cartridgeId, requestId, runtime.headVersion(),
                        rejected.getMessage(), "command_rejected").toString());
                return;
            } catch (RuntimeException e) {
                log.error("arcade: {} dispatch 内部错误: {}", cartridgeId, e.toString());
                reply.accept(dispatchFailure(cartridgeId, requestId, runtime.headVersion(),
                        "Local runtime dispatch error", "dispatch_error").toString());
                return;
            }
            // 顺序与 upstream 一致：先广播 transition + fence，再回 ack。
            // 这一轮（他这一步 + 她随后的几步）的事件按顺序收进 collected，最后合成一份战报。
            if (commit.committed()) {
                broadcast(transitionMessage(cartridgeId, commit));
                // 质疑揭示（Q93）：fence 交给前端的 head 过渡来推 —— CakeDuelController 要等
                // 横幅/暂停/翻牌前奏播完才发 advance_visibility_fence；这里提前广播 fence 会让
                // 视图过渡在 prePresentedByVersion 登记前直接同步到新 state，牌被收回、翻牌无牌可翻。
                boolean challengeReveal = hasEvent(commit.transition(), "challenge_made");
                if (!challengeReveal) {
                    broadcast(fenceMessage(cartridgeId, runtime));
                }
                copyEvents(commit.transition(), collected);
                // 质疑揭示：玩家自己发起的质疑也要让前端把翻牌动画播完（Q74）
                if (challengeReveal) {
                    revealHoldUntil = System.currentTimeMillis() + ArcadePacer.AFTER_REVEAL_MS;
                }
            }
        }
        reply.accept(dispatchSuccess(cartridgeId, requestId, runtime.headVersion(),
                commit.committed(), commit.result()).toString());
        // 你画我猜（Q74）：笔画命令本身不推进 state（committed:false），所以不能等
        // “commit 后叫她走”；她该不该看图由停笔去抖决定（旧 Node picKick）。
        if ("pictionary".equals(cartridgeId) && cmd != null
                && "submitStrokeBatch".equals(cmd.path("type").asString(""))) {
            schedulePictionaryGuess(cartridgeId);
        }
        if ("chat".equals(cartridgeId) && cmd != null) {
            String cmdType = cmd.path("type").asString("");
            if ("audioStarted".equals(cmdType) || "audioDone".equals(cmdType)) {
                JsonNode st = runtime.snapshot().path("state");
                String opId = cmd.path("operationId").asString("");
                JsonNode op = st.path("operations").path(opId);
                log.info("chat: ack {} block={} committed={} actor={} op={} knownOps={} opFound={} started={} presented={} pendingStarted={} pendingPresented={} mode={}",
                        cmdType, cmd.path("blockId").asInt(-1), commit.committed(), actor,
                        opId, collectFieldNames(st.path("operations")),
                        op.isObject(),
                        op.path("startedThrough").asInt(-99), op.path("presentedThrough").asInt(-99),
                        op.path("pendingStarted").toString(), op.path("pendingPresented").toString(),
                        st.path("presentationMode").asString("?"));
            }
        }
        if (commit.committed()) {
            final CartridgeRuntime target = runtime;
            final ArrayNode events = collected;
            agentRunner.accept(() -> {
                try {
                    runAgentTurns(cartridgeId, events);
                } catch (ArcadeAgentException e) {
                    // 不吞：完整现场进日志，同时让前端知道她这步没走成（而不是静默卡住）
                    log.error("arcade: 她的回合中断 —— {}", e.scene(), e);
                    broadcast(agentErrorFrame(cartridgeId, e));
                } finally {
                    appendReport(cartridgeId, target, events);
                }
            });
        }
        // 聊天卡带：玩家消息已经落进 state，她的回复交给后台线程（LLM 是阻塞调用）。
        if ("chat".equals(cartridgeId)
                && "playerMessage".equals(cmd.path("type").asString(""))) {
            String text = cmd.path("text").asString("");
            // Q72：聊天里提到 Pharos / 法罗斯 也算口令（老 Node maybePharos，独立于有没有接 LLM）。
            maybePharos(text);
            if (chatReply != null) {
                agentRunner.accept(() -> runChatReply(text));
            }
        }
    }

    private static String collectFieldNames(JsonNode obj) {
        StringBuilder sb = new StringBuilder("[");
        for (Map.Entry<String, JsonNode> entry : obj.properties()) {
            if (sb.length() > 1) sb.append(", ");
            sb.append(entry.getKey());
        }
        return sb.append("]").toString();
    }

    // ── 聊天里的 Pharos 口令（Q72，对齐老 Node maybePharos）──────────

    /** Pharos 口令事实（老 Node `addFact('arg.seal_released','chat.passphrase')`）。 */
    private static final String PHAROS_FACT = "arg.seal_released";

    /** 老 Node 的 1200 ms 延迟：等玩家这条聊天帧落定再记事实。 */
    private static final long PHAROS_DELAY_MS = 1200L;

    private volatile long pharosDelayMs = PHAROS_DELAY_MS;

    /** 正在延迟里的口令文本（同一句连发只排一次）。 */
    private final Set<String> pharosPending = ConcurrentHashMap.newKeySet();

    /** 服务端事实落账渠道；默认走 {@link SessionRuntime#acceptServerFact}，测试可替换。 */
    private volatile Consumer<String> factSink;

    /** 测试用：把 Pharos 延迟调短（生产固定 1200 ms）。 */
    void setPharosDelayMs(long ms) {
        this.pharosDelayMs = Math.max(0L, ms);
    }

    /**
     * Q72：聊天里提到 Pharos / 法罗斯 也算口令 —— 对齐老 Node `maybePharos`：
     * 还没有 `arg.seal_released` 时，延迟 1200 ms 记上它。**只记事实，不造台词**：
     * 台词表里 `arg_seal_released` 的 `lines=[]` 是老端「只记不说」的设计，
     * 之后 Nori 上屏的话由对话 LLM 基于记忆自己说。
     *
     * <p>去重两层：`knownFacts`（事实已到就不再排期）+ `pharosPending`（同一句连发只排一次）。
     * 延迟到期时再比一次 `knownFacts` 引用：期间换账号 / 重置世界（`resetFacts` 换掉集合）
     * 就作废，不会把上一局的「Pharos 已说」漏进新账号。
     */
    void maybePharos(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        if (!lower.contains("pharos") && !lower.contains("法罗斯")) {
            return;
        }
        if (knownFacts.contains(PHAROS_FACT)) {
            return;
        }
        if (!pharosPending.add(lower)) {
            return;
        }
        final Set<String> factsAtSchedule = knownFacts;
        final long delay = pharosDelayMs;
        try {
            CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(() -> {
                try {
                    if (knownFacts != factsAtSchedule || knownFacts.contains(PHAROS_FACT)) {
                        return;
                    }
                    acceptFact(PHAROS_FACT);
                    log.info("arcade: chat.passphrase → {}（聊天里提到 Pharos）", PHAROS_FACT);
                } finally {
                    pharosPending.remove(lower);
                }
            });
        } catch (RuntimeException e) {
            pharosPending.remove(lower);
            log.warn("arcade: Pharos 延迟任务排期失败: {}", e.toString());
        }
    }

    /** 记一个服务端事实：优先用注入的 sink，缺省走会话（并在落地后刷新 facts 投影）。 */
    private void acceptFact(String factId) {
        Consumer<String> sink = factSink;
        if (sink != null) {
            sink.accept(factId);
            return;
        }
        if (observer == null) {
            return;
        }
        observer.acceptServerFact(factId).whenComplete((v, err) -> {
            if (err != null) {
                log.warn("arcade: 记事实 {} 失败: {}", factId, err.toString());
                return;
            }
            requestFactsRefresh();
        });
    }

    /** Q69：终端里 Nori 主动说一句（破坏性命令被拦下时的台词）的序号。 */
    private final java.util.concurrent.atomic.AtomicLong noriSaySeq =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Q69：终端 {@code nori.say} —— 让 Nori 在自己的渠道（chat 卡带气泡 + 语音队列）说一句。
     *
     * <p>台词由终端脚本给（{@code payload.text}），空串忽略、超过 200 字截断；情绪固定 neutral。
     * 返回 {@code {ok:true, result:{spoken: true|false}}}，{@code spoken=false} 表示 chat 卡带
     * 没挂载（台词仍会进语音队列）。
     */
    private ObjectNode noriSay(JsonNode payload) {
        String text = payload == null ? "" : payload.path("payload").path("text").asString("");
        String t = text == null ? "" : text.strip();
        if (t.length() > 200) {
            t = t.substring(0, 200);
        }
        boolean spoken = false;
        if (!t.isEmpty()) {
            if (observer != null) {
                try {
                    observer.enqueue(new SpeechQueue.Line(
                            "nori_say_" + noriSaySeq.incrementAndGet(), 0, 1, t, "neutral"));
                } catch (RuntimeException e) {
                    log.warn("nori.say: 语音入队失败（旁路）: {}", e.toString());
                }
            }
            spoken = pushGameLine(t);
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.put("ok", true);
        root.putObject("result").put("spoken", spoken);
        return root;
    }

    /**
     * Q72：让一句台词上 chat 卡带（老 Node `pushGameLineRaw` → `AGENT_CHAT_PUSH` →
     * `pushAgentChatRaw`）。
     *
     * <p>条件对齐老 Node：text 非空、`from !== 'chat'`、非 ui。Java 侧的调用点是剧情台词
     * （{@code SessionRuntime.deliver}）与芯片回应（{@code chipSpeak}），都不是 chat LLM 的回复
     * （那走 {@code runChatReply} 自己的分块推流），所以不会重复。文本超过 500 字截断
     * （老 Node `t.slice(0,500)`）。
     *
     * @return 是否真的提交进 chat 卡带（没挂载 / 被拒返回 false）
     */
    public boolean pushGameLine(String text) {
        String t = text == null ? "" : text.strip();
        if (t.isEmpty()) {
            return false;
        }
        if (t.length() > 500) {
            t = t.substring(0, 500);
        }
        CartridgeRuntime runtime = mounted.get(ChatEngine.ID);
        if (runtime == null) {
            return false;
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "agentMessage");
        cmd.put("text", t);
        CartridgeRuntime.Commit commit = chatDispatch(runtime, cmd);
        if (commit == null || !commit.committed()) {
            return false;
        }
        log.info("arcade: AGENTCHAT → 原版气泡（{} 字）", t.length());
        return true;
    }

    /** 一次回复最多拆成几块（前端聊天面板只留最近 3 条，太多会把玩家消息挤掉）。 */
    private static final int CHAT_MAX_BLOCKS = 6;

    /** 句末标点（保留在句尾；省略号/连续点号也算一句）。 */
    private static final Pattern CHAT_SENTENCE_END =
            Pattern.compile("[。！？!?]+[”’」』）)]?|[.…]{2,}");

    /**
     * 异步生成她的聊天回复：后台线程调人格层 LLM（阻塞），回来后拆成数块走
     * chat 卡带的新状态机 —— 逐块 ingestBlock，再逐块推语音帧；文字由
     * audioStarted / audioDone 游标逐句揭示，没语音时按字长给可读的停顿。
     */
    private void runChatReply(String text) {
        ChatReply reply;
        try {
            reply = chatReply.apply(text);
        } catch (RuntimeException e) {
            log.warn("chat: 回复失败（{}）", e.toString());
            return;
        }
        String replyText = reply == null ? null : reply.text();
        if (replyText == null || replyText.isBlank()) {
            log.warn("chat: 人格层没有给出文本，跳过");
            return;
        }
        String emotion = reply.emotion() == null ? "" : reply.emotion().trim();
        if (!ChatEngine.EMOTIONS.contains(emotion)) {
            emotion = "neutral";
        }
        CartridgeRuntime runtime = mounted.get(ChatEngine.ID);
        if (runtime == null) {
            log.warn("chat: 卡带未挂载，回复丢弃");
            return;
        }
        List<String> blocks = splitReplyBlocks(replyText);
        UUID operationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        String opId = operationId.toString();
        String msgId = messageId.toString();

        // 1) 操作开始
        ObjectNode started = MAPPER.createObjectNode();
        started.put("type", "operationStarted");
        started.put("operationId", opId);
        if (chatDispatch(runtime, started) == null) {
            return;
        }

        // 2) 逐块入块（audio 模式下先挂着，等前端 audioStarted 才揭出来）
        for (int i = 0; i < blocks.size(); i++) {
            ObjectNode ingest = MAPPER.createObjectNode();
            ingest.put("type", "ingestBlock");
            ingest.put("operationId", opId);
            ingest.put("messageId", msgId);
            ingest.put("blockId", i);
            ingest.put("content", blocks.get(i));
            ingest.put("blockType", "text");
            ingest.put("isSpeech", true);
            ingest.put("emotion", emotion);
            if (chatDispatch(runtime, ingest) == null) {
                return;
            }
        }

        // 3) 操作完成（turn 进 presenting，等游标逐块揭示）
        ObjectNode completed = MAPPER.createObjectNode();
        completed.put("type", "operationCompleted");
        completed.put("operationId", opId);
        completed.put("outcome", "completed");
        chatDispatch(runtime, completed);

        // 4) 语音帧在后台逐块合成并推给媒体通道；主线程不等整条回复合成完，
        //    每块一推出去就按前端回执推进游标（首句立刻能显示，不必等后面几块 TTS）
        List<Integer> framesKnown = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<List<Integer>> pushed = null;
        if (observer != null) {
            try {
                pushed = observer.speakChatBlocks(blocks, operationId, messageId,
                        SpeechFramer.DEFAULT_GAP_MS, (blockId, count) -> {
                            synchronized (framesKnown) {
                                while (framesKnown.size() <= blockId) {
                                    framesKnown.add(0);
                                }
                                framesKnown.set(blockId, count);
                            }
                        });
            } catch (RuntimeException e) {
                log.warn("chat: 语音推帧启动失败（{}），退回纯文字节奏", e.toString());
            }
        }

        // 5) 推进播放游标：
        //    · 有语音帧 → 等前端 audioStarted / audioDone（超时兜底强制推进）
        //    · 该块没有语音帧，或第一块迟迟等不到回执（前端不放音）→ 整条改按字长停顿
        long firstAt = System.currentTimeMillis();
        boolean textPacing = false;
        for (int i = 0; i < blocks.size(); i++) {
            if (!textPacing) {
                int fi = framesAt(framesKnown, i);
                if (fi < 0) {
                    long waitUntil = System.currentTimeMillis() + 8000;
                    while ((fi = framesAt(framesKnown, i)) < 0
                            && System.currentTimeMillis() < waitUntil) {
                        if (!sleepMillis(80)) {
                            return;
                        }
                    }
                }
                if (fi <= 0) {
                    // 这 8 秒内没合成出帧（无媒体连接 / 合成失败）→ 文字节奏
                    textPacing = true;
                } else {
                    long beforeMs = 0;
                    for (int j = 0; j < i; j++) {
                        int fj = framesAt(framesKnown, j);
                        if (fj > 0) {
                            beforeMs += fj * 180L;
                        }
                    }
                    long startedDeadline = System.currentTimeMillis() + beforeMs + 3500;
                    while (chatProgress(runtime, opId, "startedThrough") < i) {
                        if (System.currentTimeMillis() > startedDeadline) {
                            break;
                        }
                        if (!sleepMillis(80)) {
                            return;
                        }
                    }
                    if (chatProgress(runtime, opId, "startedThrough") < i) {
                        if (i == 0) {
                            // 第一句有音频帧却一直没等到前端 audioStarted：前端没在放音
                            log.info("chat: 第一块 {}ms 内没等到前端 audioStarted，改用文字节奏", 3500);
                            textPacing = true;
                        } else {
                            log.warn("chat: 第 {} 块没等到前端 audioStarted，强制推进", i + 1);
                            chatAudioCursor(runtime, opId, "audioStarted", i);
                            chatAudioCursor(runtime, opId, "audioDone", i);
                            continue;
                        }
                    } else {
                        long dur = fi * 180L;
                        long doneDeadline = System.currentTimeMillis() + dur + 4000;
                        while (chatProgress(runtime, opId, "presentedThrough") < i) {
                            if (System.currentTimeMillis() > doneDeadline) {
                                chatAudioCursor(runtime, opId, "audioDone", i);
                                break;
                            }
                            if (!sleepMillis(80)) {
                                return;
                            }
                        }
                        continue;
                    }
                }
            }
            // 文字节奏：停一下再算「开始」，按字长停完再算「播完」
            if (!sleepMillis(i == 0 ? 450 : 220)) {
                return;
            }
            chatAudioCursor(runtime, opId, "audioStarted", i);
            long pause = Math.min(2600, 420 + 46L * blocks.get(i).length());
            if (!sleepMillis(pause)) {
                return;
            }
            chatAudioCursor(runtime, opId, "audioDone", i);
        }
        if (pushed != null) {
            try {
                pushed.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("chat: 语音推帧未在 30s 内收尾（{}）", e.toString());
            }
        }
        long waited = System.currentTimeMillis() - firstAt;
        boolean hasAudio = framesKnown.stream().anyMatch(n -> n != null && n > 0);

        // 6) 收束 turn（回到 idle）
        ObjectNode settled = MAPPER.createObjectNode();
        settled.put("type", "operationSettled");
        settled.put("operationId", opId);
        settled.put("outcome", "completed");
        chatDispatch(runtime, settled);
        log.info("chat: 她的回复 {} 字，{} 块，语音={}", replyText.length(), blocks.size(),
                hasAudio ? "有" : "无");
    }

    /**
     * 把一条回复拆成若干块：先按段落、再按句末标点切；太短的碎句并进前一句，
     * 超过 {@link #CHAT_MAX_BLOCKS} 块的余下内容并到最后一块。
     */
    static List<String> splitReplyBlocks(String reply) {
        List<String> sentences = new ArrayList<>();
        for (String paragraph : reply.split("\\R+")) {
            String p = paragraph.trim();
            if (p.isEmpty()) {
                continue;
            }
            java.util.regex.Matcher m = CHAT_SENTENCE_END.matcher(p);
            int from = 0;
            while (m.find()) {
                int end = m.end();
                String s = p.substring(from, end).trim();
                if (!s.isEmpty()) {
                    sentences.add(s);
                }
                from = end;
            }
            if (from < p.length()) {
                String tail = p.substring(from).trim();
                if (!tail.isEmpty()) {
                    sentences.add(tail);
                }
            }
        }
        if (sentences.isEmpty()) {
            return List.of(reply.trim());
        }
        List<String> merged = new ArrayList<>();
        for (String s : sentences) {
            if (!merged.isEmpty()
                    && (s.length() < 6 || merged.get(merged.size() - 1).length() < 6)) {
                merged.set(merged.size() - 1, merged.get(merged.size() - 1) + s);
            } else {
                merged.add(s);
            }
        }
        if (merged.size() <= CHAT_MAX_BLOCKS) {
            return merged;
        }
        List<String> capped = new ArrayList<>(merged.subList(0, CHAT_MAX_BLOCKS - 1));
        capped.add(String.join("", merged.subList(CHAT_MAX_BLOCKS - 1, merged.size())));
        return capped;
    }

    /** 在 commitLock 里提交一条 chat 卡带命令；提交成功就广播 transition + fence。被拒返回 null。 */
    private CartridgeRuntime.Commit chatDispatch(CartridgeRuntime runtime, ObjectNode cmd) {
        CartridgeRuntime.Commit commit;
        synchronized (commitLock) {
            try {
                commit = runtime.dispatch("agent", cmd);
            } catch (CartridgeEngine.CommandRejected rejected) {
                log.warn("chat: {} 被拒（{}）", cmd.path("type").asString(""), rejected.getMessage());
                return null;
            }
            if (commit.committed()) {
                broadcast(transitionMessage(ChatEngine.ID, commit));
                broadcast(fenceMessage(ChatEngine.ID, runtime));
            }
        }
        return commit;
    }

    /** 已推出去的第 i 块帧数；还没合成出来返回 -1。 */
    private static int framesAt(List<Integer> framesKnown, int i) {
        synchronized (framesKnown) {
            return i < framesKnown.size() && framesKnown.get(i) != null ? framesKnown.get(i) : -1;
        }
    }

    /** chat 卡带里某个 operation 的游标（startedThrough / presentedThrough），没有则 -1。 */
    private int chatProgress(CartridgeRuntime runtime, String opId, String field) {
        return runtime.snapshot().path("state").path("operations").path(opId).path(field).asInt(-1);
    }

    /** 替前端补一条 audioStarted / audioDone（已经推进过就是空操作）。 */
    private void chatAudioCursor(CartridgeRuntime runtime, String opId, String type, int blockId) {
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", type);
        cmd.put("operationId", opId);
        cmd.put("blockId", blockId);
        chatDispatch(runtime, cmd);
    }

    private static boolean sleepMillis(long ms) {
        if (ms <= 0) {
            return true;
        }
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 记下玩家这一步对画布的影响 —— 本地模式下笔画只走服务端、不进 state，
     * 不在这里攒一份，她猜的时候就"看不见画"。
     *
     * <ul>
     *   <li>{@code submitStrokeBatch} —— 攒笔画（上限见 {@link PaintingCache}）；</li>
     *   <li>{@code startSession} / {@code startNextRound} / {@code noriRedraw} —— 清空，
     *       旧墨迹作废（Node 的 {@code noriRedraw} 语义就是"重画"）。</li>
     * </ul>
     */
    private void notePainting(String cartridgeId, JsonNode cmd) {
        if (cmd == null || !"pictionary".equals(cartridgeId)) {
            return;
        }
        switch (cmd.path("type").asString("")) {
            case "submitStrokeBatch" -> paintings.observe(cartridgeId, cmd);
            case "startSession", "startNextRound", "noriRedraw" -> paintings.clear(cartridgeId);
            default -> { }
        }
    }

    /**
     * 你画我猜：她猜出的词落地后判「水母」超限手势（对照旧 Node picTick 的 fireGesture('gesture.pictionary')，问题 Q88）。
     *
     * <p>事件的 guess 是我们自己发上去的回声，所以在**我们发出去**的那个词上判
     * （{@link net.siniplise.noriosbackend.game.GestureJudge#pictionaryGuess} 判据：精确等于「水母」，猜错也算）。
     * 手势是会话线程的资产，转发到 SessionRuntime 的 loop 上执行。
     */
    void notePictionaryGuess(String cartridgeId, JsonNode command, CartridgeRuntime.Commit commit) {
        if (observer == null || commit == null || !commit.committed()
                || !"pictionary".equals(cartridgeId)) {
            return;
        }
        if (!"submitGuess".equals(command.path("type").asString(""))) {
            return;
        }
        String text = command.path("text").asString("");
        if (text.isEmpty()) {
            return;
        }
        observer.pictionaryGuessLanded(text);
    }

    /**
     * 你画我猜：玩家停笔后叫她看图（Q74）。
     *
     * <p>对齐旧 Node nori_game.js 的 picKick/picTick：每来一批笔画重置定时器，停笔
     * {@link ArcadePacer#PIC_DEBOUNCE_MS} 后才真正跑她的回合。缺了这一步，玩家画完
     * 她永远不动（submitStrokeBatch 不改 state，原来只靠 commit.committed() 才触发她的回合）。
     */
    private void schedulePictionaryGuess(String cartridgeId) {
        if ("off".equals(agentMode) || agentRunner == null) {
            return;
        }
        long token = picKickSeq.incrementAndGet();
        PIC_TIMER.schedule(() -> {
            if (picKickSeq.get() != token) {
                return;   // 期间又来了新笔画：等玩家真正停笔
            }
            CartridgeRuntime runtime = mounted.get(cartridgeId);
            if (runtime == null || !pictionaryAwaitingNoriGuess(runtime.state())) {
                return;   // 轮次没停在她猜（她画/玩家猜/轮已结束），不用叫
            }
            ArrayNode collected = MAPPER.createArrayNode();
            agentRunner.accept(() -> {
                try {
                    runAgentTurns(cartridgeId, collected);
                } catch (ArcadeAgentException e) {
                    log.error("arcade: 她的回合中断 —— {}", e.scene(), e);
                    broadcast(agentErrorFrame(cartridgeId, e));
                } finally {
                    CartridgeRuntime target = mounted.get(cartridgeId);
                    if (target != null) {
                        appendReport(cartridgeId, target, collected);
                    }
                }
            });
        }, ArcadePacer.PIC_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /** 你画我猜：局面是否停在“轮到她猜”（回合进行中、这一轮还在 active、猜者是 agent）。 */
    static boolean pictionaryAwaitingNoriGuess(JsonNode state) {
        JsonNode game = pictionaryGame(state);
        if (game == null || !"PLAYING".equals(game.path("phase").asString(""))) {
            return false;
        }
        JsonNode round = game.get("round");
        if (round == null || !round.isObject()
                || !"active".equals(round.path("status").asString(""))) {
            return false;
        }
        return "agent".equals(round.path("roles").path("guesser").asString(""));
    }

    /**
     * 你画我猜：轮已结束（solved/skipped）但整局还在 PLAYING ⇒ 该她发 startNextRound。
     *
     * <p>golden/20261030-174825 的 ws.jsonl（seq 1492、1529、1618）里，轮与轮之间是
     * actor:agent, cmd:{type:startNextRound} 推进的；前端只显示倒计时，不 dispatch。
     * 没有这一步，一轮画完就永远停在 round.status=skipped/solved。
     */
    static JsonNode pictionaryNextRoundCommand(String cartridgeId, JsonNode state) {
        if (!"pictionary".equals(cartridgeId)) {
            return null;
        }
        JsonNode game = pictionaryGame(state);
        if (game == null || !"PLAYING".equals(game.path("phase").asString(""))) {
            return null;
        }
        JsonNode round = game.get("round");
        if (round == null || !round.isObject()
                || "active".equals(round.path("status").asString(""))) {
            return null;
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "startNextRound");
        cmd.put("atMs", System.currentTimeMillis());
        return cmd;
    }

    /** 你画我猜的 gameState（PictionaryEngine 的状态是 {settings, gameState}）。 */
    private static JsonNode pictionaryGame(JsonNode state) {
        if (state == null || !state.isObject()) {
            return null;
        }
        JsonNode game = state.get("gameState");
        return game != null && game.isObject() ? game : null;
    }

    /** 把一份 transition 里的 events 追加进本轮收集器（没有 events 就什么都不做）。 */
    private static void copyEvents(JsonNode transition, ArrayNode into) {
        JsonNode events = transition == null ? null : transition.get("events");
        if (events == null || !events.isArray()) {
            return;
        }
        for (JsonNode event : events) {
            into.add(event);
        }
    }

    /**
     * 攒这一局的事件；<b>只有局终才出一条战报</b>。
     *
     * <p>为什么不在每一步都出：早先按 dispatch 出，一局能落 29 条 JSONL、每条只有一个 line，
     * headVersion 还来回重复。Node 版（{@code nori_game.js#finishTurn}）就是整局一条，
     * 所以这里也按整局攒。
     *
     * @param ended 本次事件里是否出现终局事件（见 {@link #endsGame}）
     */
    private void appendReport(String cartridgeId, CartridgeRuntime runtime, ArrayNode events) {
        ArrayNode acc = reportEvents.computeIfAbsent(cartridgeId, k -> MAPPER.createArrayNode());
        for (JsonNode event : events) {
            acc.add(event);
        }
        if (!endsGame(events)) {
            return;
        }
        ArrayNode snapshot = acc.deepCopy();
        reportEvents.remove(cartridgeId);

        net.siniplise.noriosbackend.arcade.report.GameReport report;
        try {
            report = net.siniplise.noriosbackend.arcade.report.GameReportFactory
                    .build(cartridgeId, worldId(), runtime.headVersion(), snapshot);
            reportLog.append(report);
        } catch (RuntimeException e) {
            log.warn("arcade: 战报生成失败（{}）: {}", cartridgeId, e.toString());
            return;
        }
        if (commentator == null || report.empty() || !commentator.configured()) {
            return;
        }
        // 点评是旁路：异步发出去，失败只 warn。对局已经提交完了，不该被这句话拖住。
        commentator.comment(report).subscribe(
                line -> broadcastComment(cartridgeId, line),
                err -> log.warn("arcade: 战报点评失败（{}）: {}", cartridgeId, err.toString()));
    }

    /** 这四个是四套引擎各自的终局事件名（引擎里写死，别再发明第五个）。 */
    private static boolean endsGame(ArrayNode events) {
        if (events == null) {
            return false;
        }
        for (JsonNode event : events) {
            String type = event.path("type").asString("");
            if ("game_over".equals(type) || "game_ended".equals(type)
                    || "game_outcome".equals(type) || "session_finished".equals(type)) {
                return true;
            }
        }
        return false;
    }

    /** 她说的一句话（战报点评）。前端按 {@code type:agent_line} 渲染成对话气泡即可。 */
    private void broadcastComment(String cartridgeId, String line) {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("type", "agent_line");
        message.put("worldId", worldId());
        message.put("cartridgeId", cartridgeId);
        message.put("source", "report");
        message.put("text", line);
        log.info("arcade: 她说（战报）—— {}", line);
        broadcast(message);
    }

    /**
     * Q89：codenames 在 llm 模式下她给的提示词若不合法，派发前换成兜底词（见
     * {@link CodenamesEngine#repairClueCommand}）。不合法提示词原本会让 dispatch 抛
     * {@code Clue rejected}，在 llm 模式下就是整局卡死。
     */
    private JsonNode repairCodenamesClue(String cartridgeId, CartridgeRuntime runtime, JsonNode command) {
        if (!"codenames".equals(cartridgeId) || command == null) {
            return command;
        }
        if (!"submitClue".equals(command.path("type").asString(""))) {
            return command;
        }
        if (!(runtime.engine() instanceof CodenamesEngine engine)) {
            return command;
        }
        JsonNode repaired = engine.repairClueCommand(runtime.state(), command);
        if (repaired == null) {
            return command;
        }
        log.warn("arcade: codenames 她的提示词不合法（{}）→ 换成兜底词重发",
                command.path("clue").path("word").asString(command.path("word").asString("")));
        return repaired;
    }

    /**
     * Q90：你画我猜里她给出一个本轮已经猜过的词（通常是同一个错词）。
     *
     * <p>旧 Node 的 {@code picTick} 在发命令前 {@code if ((p.guesses || []).includes(guess)) return;}，
     * 重复词不会发给引擎。Java 的同步回合循环在每次新笔画后都会再问她，没有这层过滤时
     * 她会把同一个错词连发多次（最多 MAX_AGENT_STEPS 次）。返回 {@code null} 让回合自然停下，
     * 等玩家画下一笔再问。
     */
    JsonNode dropDuplicatePictionaryGuess(String cartridgeId, CartridgeRuntime runtime, JsonNode command) {
        if (command == null || !"pictionary".equals(cartridgeId)) {
            return command;
        }
        if (!"submitGuess".equals(command.path("type").asString(""))) {
            return command;
        }
        String guess = command.path("text").asString("").trim();
        if (guess.isEmpty() || !PictionaryEngine.isDuplicateGuess(runtime.state(), guess)) {
            return command;
        }
        log.debug("arcade: pictionary 她又要猜「{}」（本轮已猜过）→ 跳过", guess);
        return null;
    }

    /**
     * 她的回合：由 {@code nori.arcade.agent} 决定谁来做决定。
     *
     * <p>{@code rules} = 确定性规则 AI（旧行为，显式对照用）；
     * {@code llm} = 注入的 {@link ArcadeAgentBrain}（默认）；
     * {@code off} = 不自动走。
     *
     * <p>参考实现是"每步一个异步 task + pacing 延迟"；本地单机同步走完更简单，
     * 代价是动画节奏由前端自己串。每步仍然**单独**发一条 runtime_transition，
     * 保证前端看到的版本序列是连续的。
     */
    private void runAgentTurns(String cartridgeId, ArrayNode collected) {
        if ("off".equals(agentMode)) {
            return;
        }
        synchronized (agentLock) {
            long turnStart = System.currentTimeMillis();
            if (!awaitRevealHold(cartridgeId)) {
                return;
            }
            for (int step = 0; step < MAX_AGENT_STEPS; step++) {
                if (!awaitRevealHold(cartridgeId)) {
                    return;
                }
                CartridgeRuntime runtime = mounted.get(cartridgeId);
                if (runtime == null || !runtime.hasEngine()) {
                    return;
                }
                CartridgeEngine engine = runtime.engine();
                // 你画我猜（Q74）：轮与轮之间由她发 startNextRound（golden 里 actor:agent），
                // 前端只显示倒计时、不 dispatch；否则一轮结束就永远停在 skipped/solved。
                JsonNode nextRound = pictionaryNextRoundCommand(cartridgeId, runtime.state());
                boolean autoNextRound = nextRound != null;
                JsonNode command = autoNextRound ? nextRound : decide(cartridgeId, step, runtime, engine);
                if (!autoNextRound) {
                    // Q89：codenames 的 llm 提示词可能违规（棋盘词 / 数字 / 字位提示 / 空格…），
                    // 引擎会抛 Clue rejected → 整局卡住。发之前先校验并换成兜底词。
                    command = repairCodenamesClue(cartridgeId, runtime, command);
                    // Q90：你画我猜里她在同一轮重复猜同一个词 —— 旧 Node 直接不发，这里同样拦掉。
                    command = dropDuplicatePictionaryGuess(cartridgeId, runtime, command);
                }
                if (autoNextRound && !pauseQuietly(
                        ArcadePacer.PIC_NEXT_ROUND_MS, cartridgeId, "下一轮")) {
                    return;
                }
                // 节奏闸门（Q74）：从"轮到她"算起至少等最短思考时间，别秒回
                if (command != null && !autoNextRound && !pauseQuietly(
                        ArcadePacer.waitMs(ArcadePacer.thinkMs(cartridgeId),
                                System.currentTimeMillis() - turnStart),
                        cartridgeId, "思考")) {
                    return;
                }
                CartridgeRuntime.Commit commit = null;
                if (command != null) {
                    try {
                        commit = runtime.dispatch("agent", command);
                        notePainting(cartridgeId, command);
                        notePictionaryGuess(cartridgeId, command, commit);
                    } catch (CommandRejected rejected) {
                        log.warn("arcade: {} 她的动作被拒（{}）", cartridgeId, rejected.getMessage());
                        if (!"rules".equals(agentMode)
                                && !inCodenamesTutorial(cartridgeId, runtime.state())) {
                            // 大脑给了一条引擎不认的命令：这是要修的 bug，不是"她不想动"
                            throw new ArcadeAgentException(cartridgeId, step, runtime.headVersion(),
                                    ArcadeAgentException.summarize(runtime.state()),
                                    "大脑给的命令被引擎拒绝: " + rejected.getMessage(), rejected);
                        }
                    } catch (RuntimeException e) {
                        log.error("arcade: {} 她的动作内部错误", cartridgeId, e);
                        return;
                    }
                }
                if (commit == null || !commit.committed()) {
                    // 只有 rules 模式才允许"替她走"。
                    //
                    // llm 模式下走到这里只有一种情况：planner 说这一步轮不到她。
                    // 那时候拿 recoveryCommand 兜一步，等于让规则 AI 冒充她的决策 ——
                    // 界面上像"她会下期"，日志里查不到任何异常，正是最该杜绝的静默降级。
                    if (!"rules".equals(agentMode)) {
                        return;
                    }
                    JsonNode recovery = engine.recoveryCommand(runtime.state());
                    if (recovery == null) {
                        return;
                    }
                    try {
                        commit = runtime.dispatch("agent", recovery);
                        notePainting(cartridgeId, recovery);
                    } catch (RuntimeException e) {
                        log.warn("arcade: {} 兜底 pass 也被拒，停止自动走: {}", cartridgeId, e.toString());
                        return;
                    }
                    if (!commit.committed()) {
                        return;
                    }
                }
                broadcast(transitionMessage(cartridgeId, commit));
                // 质疑揭示（Q93）：同玩家里，fence 由前端 head 过渡播完后自己推。
                boolean challenged = hasEvent(commit.transition(), "challenge_made");
                if (!challenged) {
                    broadcast(fenceMessage(cartridgeId, runtime));
                }
                copyEvents(commit.transition(), collected);

                // 节奏闸门（Q74）：质疑揭示后静默等前端动画播完；其余步间一条一条发
                if (autoNextRound) {
                    // 新一轮开始了：思考时间从这一刻重新算（否则 thinkMs 早已被上一轮耗完）
                    turnStart = System.currentTimeMillis();
                }
                if (challenged) {
                    revealHoldUntil = System.currentTimeMillis() + ArcadePacer.AFTER_REVEAL_MS;
                }
                long wait = challenged ? ArcadePacer.AFTER_REVEAL_MS
                        : (step + 1 < MAX_AGENT_STEPS ? ArcadePacer.STEP_MS : 0);
                if (!pauseQuietly(wait, cartridgeId, challenged ? "质疑揭示" : "步间")) {
                    return;
                }
            }
            log.warn("arcade: {} 她的回合连续走了 {} 步仍未交回，停止（agent 模式={}）",
                    cartridgeId, MAX_AGENT_STEPS, agentMode);
        }
    }

    /** 森林寻宝教程态（state.tutorial 为对象）：教程脚本固定，不走大脑。 */
    static boolean inCodenamesTutorial(String cartridgeId, JsonNode state) {
        if (!"codenames".equals(cartridgeId) || state == null) {
            return false;
        }
        JsonNode tutorial = state.get("tutorial");
        return tutorial != null && tutorial.isObject();
    }

    /** 这一步该做什么：规则 / 大脑二选一；出错时抛 {@link ArcadeAgentException}，绝不静默降级。 */
    private JsonNode decide(String cartridgeId, int step, CartridgeRuntime runtime,
                            CartridgeEngine engine) {
        // 森林寻宝教程（Q74）：教程脚本是固定流程，LLM 不可能猜中每一步；
        // 教程态直接由引擎的 agentCommand 驱动（哪怕 agentMode=llm），普通对局仍走大脑。
        if ("rules".equals(agentMode) || inCodenamesTutorial(cartridgeId, runtime.state())) {
            try {
                return engine.agentCommand(runtime.state());
            } catch (RuntimeException e) {
                log.warn("arcade: {} 她的规则决策出错，停止自动走: {}", cartridgeId, e.toString());
                return null;
            }
        }
        if (brain == null) {
            throw new ArcadeAgentException(cartridgeId, step, runtime.headVersion(),
                    ArcadeAgentException.summarize(runtime.state()),
                    "nori.arcade.agent=llm 但没有注入 ArcadeAgentBrain —— 本地卡带还没有大脑。"
                    + "接上之前用 -Dnori.arcade.agent=rules 对照，或 =off 完全不自动走");
        }
        try {
            // 本地单机：这一步同步等结果。接内嵌 LLM 后改成回到 loop 的异步链（S3）。
            java.util.Optional<JsonNode> decided = brain
                    .nextCommand(cartridgeId, runtime.state(), paintings.pngBytes(cartridgeId))
                    .map(java.util.Optional::of)
                    .defaultIfEmpty(java.util.Optional.empty())
                    .toFuture()
                    .join();
            return decided.orElse(null);
        } catch (java.util.concurrent.CompletionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new ArcadeAgentException(cartridgeId, step, runtime.headVersion(),
                    ArcadeAgentException.summarize(runtime.state()),
                    "大脑（" + brain.getClass().getSimpleName() + "）调用失败: " + cause, cause);
        } catch (RuntimeException e) {
            throw new ArcadeAgentException(cartridgeId, step, runtime.headVersion(),
                    ArcadeAgentException.summarize(runtime.state()),
                    "大脑调用异常: " + e, e);
        }
    }

    /** 节奏闸门：睡 ms 毫秒；被中断返回 false（调用方停止自动走）。 */
    private static boolean pauseQuietly(long ms, String cartridgeId, String phase) {
        if (ms <= 0) {
            return true;
        }
        log.debug("arcade: {} {}等待 {}ms（节奏闸门）", cartridgeId, phase, ms);
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("arcade: {} 节奏等待被中断（{}）", cartridgeId, phase);
            return false;
        }
    }

    /**
     * transition 的 events 里是否有该类型事件（如蛋糕对决的 challenge_made）。
     * 引擎事件包在 {@code {type:"engine", event:{...}}} 里（前端 dF 也是这么解的），两种都认。
     */
    static boolean hasEvent(JsonNode transition, String type) {
        JsonNode events = transition == null ? null : transition.get("events");
        if (events == null || !events.isArray()) {
            return false;
        }
        for (JsonNode event : events) {
            String t = event.path("type").asString("");
            if (type.equals(t)) {
                return true;
            }
            if ("engine".equals(t) && type.equals(event.path("event").path("type").asString(""))) {
                return true;
            }
        }
        return false;
    }

    /** 等质疑揭示静默期满（Q74）；被中断返回 false。 */
    private boolean awaitRevealHold(String cartridgeId) {
        long left = revealHoldUntil - System.currentTimeMillis();
        if (left <= 0) {
            return true;
        }
        return pauseQuietly(left, cartridgeId, "质疑揭示");
    }

    /** 她这步失败的前端通知：带卡带、版本、原因，界面能显示"她卡住了"而不是装死。 */
    private ObjectNode agentErrorFrame(String cartridgeId, ArcadeAgentException e) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "error");
        node.put("code", "agent_error");
        node.put("message", e.getMessage());
        node.put("worldId", worldId());
        node.put("cartridgeId", cartridgeId);
        node.put("headVersion", e.headVersion());
        node.put("step", e.step());
        return node;
    }

    // ── visibility fence ─────────────────────────────────────

    void handleFence(JsonNode node, Consumer<String> reply) {
        String cartridgeId = node.path("cartridgeId").asString("");
        String requestId = node.path("requestId").asString("");
        long version = node.path("version").asLong(0);
        CartridgeRuntime runtime = mounted.get(cartridgeId);
        if (runtime == null) {
            ObjectNode error = MAPPER.createObjectNode();
            error.put("type", "error");
            error.put("code", "cartridge_not_mounted");
            error.put("message", "Cartridge is not mounted");
            error.put("worldId", worldId());
            error.put("cartridgeId", cartridgeId);
            error.put("requestId", requestId);
            reply.accept(error.toString());
            return;
        }
        runtime.advanceVisible(version);
        broadcast(fenceMessage(cartridgeId, runtime));
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "visibility_fence_advanced_ack");
        ack.put("worldId", worldId());
        ack.put("cartridgeId", cartridgeId);
        ack.put("visibilityFenceId", runtime.fenceId());
        ack.put("visibleVersion", runtime.visibleVersion());
        ack.put("headVersion", runtime.headVersion());
        ack.put("requestId", requestId);
        reply.accept(ack.toString());
    }

    // ── 报文构造 ─────────────────────────────────────────────

    ObjectNode worldJoined(String mediaGrant) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "world_joined");
        ObjectNode world = root.putObject("world");
        world.put("worldId", worldId());
        ArrayNode list = world.putArray("mountedCartridges");
        for (CartridgeRuntime runtime : mounted.values()) {
            ObjectNode mountedCartridge = list.addObject();
            mountedCartridge.put("cartridgeId", runtime.cartridgeId());
            ArrayNode runtimes = mountedCartridge.putArray("runtimes");
            runtimes.add(runtime.snapshot());
        }
        ObjectNode session = root.putObject("session");
        session.put("isAdmin", true);
        session.put("mediaGrant", mediaGrant);
        return root;
    }

    ObjectNode mountedMsg(String cartridgeId, String requestId, String transition, boolean withRequestId) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", withRequestId ? "cartridge_mounted_ack" : "cartridge_mounted");
        root.put("worldId", worldId());
        root.put("cartridgeId", cartridgeId);
        if (withRequestId) {
            root.put("requestId", requestId);
        }
        root.put("transition", transition);
        ArrayNode runtimes = root.putArray("runtimes");
        CartridgeRuntime runtime = mounted.get(cartridgeId);
        if (runtime != null) {
            runtimes.add(runtime.snapshot());
        }
        return root;
    }

    private ObjectNode transitionMessage(String cartridgeId, CartridgeRuntime.Commit commit) {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("type", "runtime_transition");
        message.put("worldId", worldId());
        message.put("cartridgeId", cartridgeId);
        message.put("version", commit.version());
        message.set("transition", commit.transition());
        return message;
    }

    private ObjectNode fenceMessage(String cartridgeId, CartridgeRuntime runtime) {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("type", "visibility_fence_advanced");
        message.put("worldId", worldId());
        message.put("cartridgeId", cartridgeId);
        message.put("visibilityFenceId", runtime.fenceId());
        message.put("visibleVersion", runtime.visibleVersion());
        message.put("headVersion", runtime.headVersion());
        return message;
    }

    ObjectNode dispatchSuccess(String cartridgeId, String requestId, long headVersion,
                               boolean committed, ObjectNode result) {
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "dispatch_ack");
        ack.put("worldId", worldId());
        ack.put("cartridgeId", cartridgeId);
        ack.put("requestId", requestId);
        ack.put("success", true);
        ack.put("committed", committed);
        ack.put("headVersion", headVersion);
        if (committed) {
            ack.put("committedVersion", headVersion);
        }
        if (result != null) {
            ack.set("result", result);
        }
        return ack;
    }

    ObjectNode dispatchFailure(String cartridgeId, String requestId, long headVersion,
                               String error, String errorCode) {
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "dispatch_ack");
        ack.put("worldId", worldId());
        ack.put("cartridgeId", cartridgeId);
        ack.put("requestId", requestId);
        ack.put("success", false);
        ack.put("headVersion", headVersion);
        ack.put("error", error);
        ack.put("errorCode", errorCode);
        return ack;
    }

    /** 心跳回执。{@code serverId} 照 golden 写死（客户端不解析，但契约里是这个名字）。 */
    static ObjectNode pong() {
        ObjectNode pong = MAPPER.createObjectNode();
        pong.put("type", "pong");
        pong.put("serverId", "nori-local-arcade");
        pong.put("now", System.currentTimeMillis());
        return pong;
    }

    /** 可见性护栏归属；保留给测试与外部调用（运行时内部用的是同一个映射）。 */
    static String fenceIdFor(String cartridgeId) {
        return CartridgeRuntime.fenceFor(cartridgeId);
    }

    /**
     * 出站帧的唯一出口：先喂会话观察者（生命周期 + 超限手势），再写进连接。
     *
     * <p>Q91：退役旧 Node 代理后，原来由 {@code ArcadeWebSocketProxy} 调的下行旁路
     * {@code SessionRuntime.observeFrame} 断了链——{@code world_joined} / {@code cartridge_mounted} /
     * {@code runtime_transition} / {@code cartridge_unmounted} 都不再被会话层看见，
     * 四枚超限手势剩三枚永不触发、换局也不收尾。这里把每个出站帧接回观察者，
     * 覆盖 {@link #broadcast} 和逐连接回执两条路径；多连接重复观察由手势去重与生命周期幂等吸收。
     */
    void deliver(String text, Consumer<String> sink) {
        if (observer != null && text != null) {
            try {
                observer.observeFrame(text);
            } catch (RuntimeException e) {
                // 观察失败绝不能影响发送（观察是旁路）
                log.warn("arcade: 下行帧观察失败（不影响发送）: {}", e.toString());
            }
        }
        sink.accept(text);
    }

    private void broadcast(ObjectNode message) {
        String text = message.toString();
        for (Consumer<String> outbox : outboxes) {
            outbox.accept(text);
        }
    }

    // ── 初始世界（没有状态机的两个卡带）──────────────────────

    /**
     * 桌面卡带的初始状态。
     *
     * <p>{@code facts} 为空 = 什么都没解锁。这是**合法的新世界**，不是缺数据：
     * 邮件、文件、浏览器都挂在 facts 后面，没解锁就不该出现。
     *
     * <p>{@code variables} 里的键必须给：前端读它们时不判空
     * （`chip.heat`、`gameStats`、`idle.*` 之类），缺了会直接抛。
     */
    static ObjectNode manifoldState() {
        return manifoldState(Set.of());
    }

    /**
     * 桌面卡带的初始状态，{@code facts} 由调用方给（B1）。
     *
     * <p>构造时还读不到会话（{@code SessionRuntime.snapshot()} 是异步的），所以先给空集；
     * 连接建立后由 {@link #requestFactsRefresh()} 补成真实集合。
     */
    static ObjectNode manifoldState(Set<String> facts) {
        ObjectNode st = MAPPER.createObjectNode();
        ObjectNode factsNode = st.putObject("facts");
        for (String fact : new TreeSet<>(facts == null ? Set.of() : facts)) {
            factsNode.put(fact, true);
        }
        ObjectNode vars = st.putObject("variables");
        vars.put("signalTempPassword", "sig-000-00");
        vars.put("signalSeed", "wi_" + LocalArcadeController.newWorldId());
        vars.put("danielVerifyStep", 0);
        ObjectNode stats = vars.putObject("gameStats");
        for (String game : new String[]{"pictionary", "codenames", "chess"}) {
            ObjectNode entry = stats.putObject(game);
            entry.put("plays", 0);
            entry.put("wins", 0);
            entry.put("losses", 0);
            entry.put("draws", 0);
        }
        ObjectNode chip = vars.putObject("chip");
        chip.put("heat", 0);
        chip.put("coolAnchorMs", System.currentTimeMillis());
        vars.putArray("chipScans");
        vars.put("playerChatCount", 0);
        ObjectNode idle = vars.putObject("idle");
        idle.put("maxCompute", 0);
        idle.put("shards", 0);
        idle.put("abdications", 0);
        idle.put("gemPowerUnlocked", false);
        idle.putArray("heritagesUnlocked");
        return st;
    }

    // ── 未实现状态机的卡带：最小合法 state ────────────────────

    /**
     * 未注册 {@link CartridgeEngine} 的卡带，mount 时该给什么 state。
     *
     * <h2>形状从哪来的</h2>
     * <b>不是猜的</b>：全部取自 {@code golden/*}{@code /ws.jsonl} 里真实的
     * {@code cartridge_mounted.runtimes[0].state}。chess 与 pictionary 各有一条实测记录。
     *
     * <h2>为什么不能返回空对象</h2>
     * 前端读 {@code state.settings.*} 时**不判空**。cakeduel 那次踩过：
     * 空 state ⇒ `Cannot read properties of undefined (reading 'difficulty')`
     * ⇒ 整个游戏窗"内容加载失败"。
     *
     * <h2>为什么 {@code gameState}/{@code game} 必须是 null</h2>
     * null = 还没开局，前端停在难度/开始屏。给一个半成品对局它反而会去渲染牌桌然后崩。
     *
     * @return 已知形状的 state；不认识的卡带返回空对象（调用方会 warn）
     */
    ObjectNode initialStateFor(String cartridgeId) {
        return switch (cartridgeId) {
            // 桌面/聊天重挂载时也要给完整形状：`{}` 会让前端读 `state.facts` 时崩，
            // 而且重新挂载本不该把变量与已解锁事实清空。
            case "manifold.web" -> manifoldState(knownFacts);
            case "chat" -> new ChatEngine().initialState();
            case "chess" -> chessIdle();
            case "pictionary" -> pictionaryIdle();
            case "codenames" -> codenamesIdle();
            default -> MAPPER.createObjectNode();
        };
    }

    /** golden 实测：`settings={playerSide:white, difficulty:casual, locale:en}` + 4 个 null。 */
    private static ObjectNode chessIdle() {
        ObjectNode st = MAPPER.createObjectNode();
        ObjectNode settings = st.putObject("settings");
        settings.put("playerSide", "white");
        settings.put("difficulty", "casual");
        settings.put("locale", "zh-CN");   // golden 是 en（录制环境），我们是中文界面
        st.putNull("gameState");
        st.putNull("drawOffer");
        st.putNull("takebackRequest");
        st.putNull("tutorial");
        st.putNull("debugScenarioId");
        st.putNull("debugScenario");
        return st;
    }

    /** golden 实测：`settings={sessionDurationMs:180000, inferenceMode:fast, locale}`. */
    private static ObjectNode pictionaryIdle() {
        ObjectNode st = MAPPER.createObjectNode();
        ObjectNode settings = st.putObject("settings");
        settings.put("sessionDurationMs", 180000);
        settings.put("inferenceMode", "fast");
        settings.put("locale", "zh-CN");
        st.putNull("gameState");
        return st;
    }

    /**
     * codenames —— <b>没有 golden 依据</b>（录制那次没人玩过这个卡带）。
     *
     * <p>所以这里只放**结构性**字段（`gameState: null` + `locale`），
     * 不放任何猜测出来的难度/时长：猜错了会让 StartScreen 显示一个不存在的选项，
     * 比"没有默认值"更容易误导。
     *
     * <p>★ 待办：真机进一次森林寻宝，抓 `cartridge_mounted` 的 state 回来补全这里。
     * 它的 StartScreen（`StartScreen-DLxN1cEa.js`）实测**不读 state**（只有主题色），
     * 所以暂时不会因此崩。
     */
    private static ObjectNode codenamesIdle() {
        ObjectNode st = MAPPER.createObjectNode();
        ObjectNode settings = st.putObject("settings");
        settings.put("locale", "zh-CN");
        st.putNull("gameState");
        return st;
    }

    private static String randomGrant() {
        byte[] raw = new byte[24];
        new java.security.SecureRandom().nextBytes(raw);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * 媒体通道：把浏览器连接注册到 {@link net.siniplise.noriosbackend.gateway.MediaHub}，
     * 聊天回复/台词的 PCM 帧从这里推给前端播放。
     *
     * <p>只读入站：客户端关掉时 `receive()` 自然完成，连接随之收掉并解绑。
     * 不要用 `Mono.never()` —— 那会让连接挂着不释放（客户端已走、服务端还以为在）。
     */
    public static class Media implements WebSocketHandler {
        private final net.siniplise.noriosbackend.gateway.MediaHub hub;

        public Media(net.siniplise.noriosbackend.gateway.MediaHub hub) {
            this.hub = hub;
        }

        @Override
        public Mono<Void> handle(WebSocketSession session) {
            log.debug("arcade: 本地媒体通道接入 {}", session.getId());
            if (hub == null) {
                return session.receive()
                        .then()
                        .doFinally(s -> log.debug("arcade: 本地媒体通道断开 {}", session.getId()));
            }
            MediaSink sink = hub.register(session);
            return session.receive()
                    .then()
                    .doFinally(s -> {
                        hub.close(sink);
                        log.debug("arcade: 本地媒体通道断开 {}", session.getId());
                    });
        }
    }
}
