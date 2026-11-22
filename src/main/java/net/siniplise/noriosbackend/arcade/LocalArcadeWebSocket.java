package net.siniplise.noriosbackend.arcade;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.CommandRejected;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeRegistry;
import net.siniplise.noriosbackend.arcade.turn.PaintingCache;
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
    private final String worldId = LocalArcadeController.newWorldId();

    /**
     * 剧情的旁路观察者（{@code SessionRuntime}）。
     *
     * <h2>为什么必须在这里调</h2>
     * 转发模式下，{@code ArcadeWebSocketProxy} 会把每条上行帧交给
     * {@code session.observeUpstreamFrame(...)} —— 剧情钩子（{@code client.emitFact}）、
     * 我画你猜的笔画、森林寻宝的提示词都靠它记账。
     *
     * <p><b>本地模式下这条链断了</b>（我们自己应答，不经过代理）⇒ 前端上报
     * {@code boot.completed} 却没人接 ⇒ 冷开场不播、{@code /nori-line} 永远是空的
     * ⇒ 观感就是"Nori 一句话都不说"，而且**日志里没有任何错误**，极难归因。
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
        mounted.put("chat", CartridgeRuntime.stateless("chat", chatState()));
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        log.info("arcade: 本地 WS 接入 {}", session.getId());
        final String mediaGrant = randomGrant();

        // 出站用 Sinks 而不是多次调 send()：send() 只能调用一次（第二次抛 "already sent"），
        // 而一个连接上要发很多条响应（含广播）。
        final Sinks.Many<WebSocketMessage> out = Sinks.many().unicast().onBackpressureBuffer();
        final Consumer<String> outbox = text -> {
            try {
                out.tryEmitNext(session.textMessage(text));
            } catch (RuntimeException e) {
                log.debug("arcade: 向 {} 写出失败（连接可能已关）: {}", session.getId(), e.toString());
            }
        };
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
            log.info("arcade: 本地 WS 断开 {}", session.getId());
        });
    }

    /** 谁先结束就收整条连接，并取消另一边。语义与 `ArcadeWebSocketProxy#firstTermination` 一致。 */
    private static Mono<Void> firstTermination(Mono<Void> a, Mono<Void> b) {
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

    private void dispatch(String text, String mediaGrant, Consumer<String> reply) {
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
                reply.accept(worldJoined(mediaGrant).toString());
                // 连接建好后立刻把会话事实投影进来：world_joined 里的 facts 可能还是空的
                // （快照是异步读的），随后的 runtime_transition 会补上。
                requestFactsRefresh();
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
            case "manifold.artifacts.fetch" -> reply.accept(
                    eventFrame("manifold.artifacts.fetch.response", cartridgeId, requestId,
                            fetchResponse(payload)).toString());
            case "manifold.command.request" -> reply.accept(
                    eventFrame("manifold.command.response", cartridgeId, requestId,
                            commandResponse(payload)).toString());
            case "manifold.chip.scan" -> {
                ObjectNode result = chipScan(payload);
                if (result == null) {
                    // 表里没有这条键 / 阶段未到 / 只有骨架 —— **不接管**。
                    // 这里没有「官方读数」可以透传（本地模式没有 4174 的 exe），
                    // 编一句 text 会把前端从 chip.scan_failed 换成一个假读数，更糟。
                    log.debug("arcade: chip.scan 未命中补丁表（contentKey={}），不接管",
                            payload == null ? "?" : payload.path("contentKey").asString("?"));
                } else {
                    reply.accept(eventFrame("manifold.chip.scan.result", cartridgeId, requestId, result)
                            .toString());
                }
            }
            case "manifold.chip.status" -> reply.accept(
                    eventFrame("manifold.chip.status.result", cartridgeId, requestId, chipStatus())
                            .toString());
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
        List<JsonNode> list = store().list(type, payload.get("where"));
        ArrayNode arr = root.putArray("artifacts");
        for (JsonNode artifact : list) {
            arr.add(artifact);
        }
        root.put("ok", true);
        return root;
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
        root.set("artifact", artifact);
        return root;
    }

    /**
     * `manifold.command.request`：本地只有 `client.emitFact` 是真实可执行的
     * （它等价于一条 dispatch 的 emitFact：真正记账的是 {@code observeUpstreamFrame}）。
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
            root.put("ok", true);
            root.putObject("result").put("queued", true);
            return root;
        }
        log.debug("arcade: 未实现的本地命令 {}（回 ok:false）", command);
        root.put("ok", false);
        root.put("error", "local backend does not implement command: " + command);
        return root;
    }

    // ── 芯片通道（manifold.chip.*）────────────────────────────

    /** 芯片容量与每格冷却：取 4174 `sanitizeChip()` 的兜底值（5 格 / 5 分钟一格）。 */
    private static final int CHIP_CAPACITY = 5;

    private static final long CHIP_COOL_EVERY_MS = 300_000L;

    /** 装配补丁表（`persona/chip.json` 读到就叫，读不到就别叫 —— 空表 = 一律不接管）。 */
    public void attachChips(ChipCatalog catalog) {
        this.chips = catalog != null ? catalog : ChipCatalog.empty();
    }

    /**
     * `manifold.chip.scan`：`{appId, windowType, contentKey, title?}` → `{kind, text}`。
     *
     * <p>text 只可能来自补丁表的 `display` / `display_stages`：官方读数由 4174 本地 exe 产出，
     * 删掉 4174 后没有来源；`humanized_display` 是给 LLM 的转述（会走 `/nori-chip`，不上屏）；
     * 世界包正文也不该整段塞进 OSD 那个小窗。所以「命中」= 键存在**且有可上屏读数**。
     *
     * @return 要回给前端的 payload；{@code null} = 不接管（调用方不回帧）
     */
    private ObjectNode chipScan(JsonNode payload) {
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
        ChipCatalog.Scan scan = chips.resolve(chipKeys(appId, contentKey), knownFacts);
        if (scan == null) {
            return null;
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.put("kind", "readout");
        result.put("text", scan.text());
        return result;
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

    private ObjectNode eventFrame(String channel, String cartridgeId, String requestId, ObjectNode payload) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("type", "event");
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
        return current != null ? current : net.siniplise.noriosbackend.content.ArtifactStore.empty(worldId);
    }

    /** 装配工件通道（世界包加载成功时由 `GatewayWebSocketConfig` 调）。 */
    public void attachArtifacts(net.siniplise.noriosbackend.content.WorldPack pack) {
        attachArtifacts(net.siniplise.noriosbackend.content.ArtifactStore.from(pack, worldId));
    }

    public void attachArtifacts(net.siniplise.noriosbackend.content.ArtifactStore store) {
        this.artifacts = store;
    }

    /** 本运行时的 worldId（工件 store 按它隔离）。 */
    public String worldId() {
        return worldId;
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
            Set<String> prev = knownFacts;
            if (prev.equals(next)) {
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
            cmd.put("type", "system.setState");
            CartridgeRuntime.Commit commit = runtime.commitState("system", cmd, newState, events);
            knownFacts = next;
            if (!commit.committed()) {
                return;
            }
            broadcast(transitionMessage("manifold.web", commit));
            broadcast(fenceMessage("manifold.web", runtime));
            broadcast(factsChangedMessage(emitted, retracted, next));
            log.debug("arcade: facts 同步 v{}（+{} -{}，共 {}）",
                    commit.version(), emitted.size(), retracted.size(), next.size());
        }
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
            unmounted.put("worldId", worldId);
            unmounted.put("cartridgeId", cartridgeId);
            broadcast(unmounted);
        }
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "cartridge_unmounted_ack");
        ack.put("worldId", worldId);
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
                reply.accept(failure.toString());
                return;
            }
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
                broadcast(fenceMessage(cartridgeId, runtime));
                copyEvents(commit.transition(), collected);
            }
        }
        reply.accept(dispatchSuccess(cartridgeId, requestId, runtime.headVersion(),
                commit.committed(), commit.result()).toString());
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
                    .build(cartridgeId, worldId, runtime.headVersion(), snapshot);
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
        message.put("worldId", worldId);
        message.put("cartridgeId", cartridgeId);
        message.put("source", "report");
        message.put("text", line);
        log.info("arcade: 她说（战报）—— {}", line);
        broadcast(message);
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
            for (int step = 0; step < MAX_AGENT_STEPS; step++) {
                CartridgeRuntime runtime = mounted.get(cartridgeId);
                if (runtime == null || !runtime.hasEngine()) {
                    return;
                }
                CartridgeEngine engine = runtime.engine();
                JsonNode command = decide(cartridgeId, step, runtime, engine);
                CartridgeRuntime.Commit commit = null;
                if (command != null) {
                    try {
                        commit = runtime.dispatch("agent", command);
                    } catch (CommandRejected rejected) {
                        log.warn("arcade: {} 她的动作被拒（{}）", cartridgeId, rejected.getMessage());
                        if (!"rules".equals(agentMode)) {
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
                    } catch (RuntimeException e) {
                        log.warn("arcade: {} 兜底 pass 也被拒，停止自动走: {}", cartridgeId, e.toString());
                        return;
                    }
                    if (!commit.committed()) {
                        return;
                    }
                }
                broadcast(transitionMessage(cartridgeId, commit));
                broadcast(fenceMessage(cartridgeId, runtime));
                copyEvents(commit.transition(), collected);
            }
            log.warn("arcade: {} 她的回合连续走了 {} 步仍未交回，停止（agent 模式={}）",
                    cartridgeId, MAX_AGENT_STEPS, agentMode);
        }
    }

    /** 这一步该做什么：规则 / 大脑二选一；出错时抛 {@link ArcadeAgentException}，绝不静默降级。 */
    private JsonNode decide(String cartridgeId, int step, CartridgeRuntime runtime,
                            CartridgeEngine engine) {
        if ("rules".equals(agentMode)) {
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

    /** 她这步失败的前端通知：带卡带、版本、原因，界面能显示"她卡住了"而不是装死。 */
    private ObjectNode agentErrorFrame(String cartridgeId, ArcadeAgentException e) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "error");
        node.put("code", "agent_error");
        node.put("message", e.getMessage());
        node.put("worldId", worldId);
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
            error.put("worldId", worldId);
            error.put("cartridgeId", cartridgeId);
            error.put("requestId", requestId);
            reply.accept(error.toString());
            return;
        }
        runtime.advanceVisible(version);
        broadcast(fenceMessage(cartridgeId, runtime));
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "visibility_fence_advanced_ack");
        ack.put("worldId", worldId);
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
        world.put("worldId", worldId);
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
        root.put("worldId", worldId);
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
        message.put("worldId", worldId);
        message.put("cartridgeId", cartridgeId);
        message.put("version", commit.version());
        message.set("transition", commit.transition());
        return message;
    }

    private ObjectNode fenceMessage(String cartridgeId, CartridgeRuntime runtime) {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("type", "visibility_fence_advanced");
        message.put("worldId", worldId);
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
        ack.put("worldId", worldId);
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
        ack.put("worldId", worldId);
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
            case "chat" -> chatState();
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

    /** 对话卡带的初始状态：一条消息都没有，纯静音。 */
    static ObjectNode chatState() {
        ObjectNode st = MAPPER.createObjectNode();
        st.putObject("operations");
        st.put("nextMessageId", 1);
        ObjectNode turn = st.putObject("turn");
        turn.put("phase", "idle");
        st.put("presentationMode", "audio");
        st.putArray("lines");
        return st;
    }

    private static String randomGrant() {
        byte[] raw = new byte[24];
        new java.security.SecureRandom().nextBytes(raw);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * 媒体通道：接受连接，但不推服务端音频。
     *
     * <p>只读入站：客户端关掉时 `receive()` 自然完成，连接随之收掉。
     * 不要用 `Mono.never()` —— 那会让连接挂着不释放（客户端已走、服务端还以为在）。
     */
    public static class Media implements WebSocketHandler {
        @Override
        public Mono<Void> handle(WebSocketSession session) {
            log.info("arcade: 本地媒体通道接入 {}", session.getId());
            return session.receive()
                    .then()
                    .doFinally(s -> log.info("arcade: 本地媒体通道断开 {}", session.getId()));
        }
    }
}
