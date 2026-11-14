package net.siniplise.noriosbackend.arcade;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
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
 * 全部来自 `golden/*&#47;ws.jsonl` 的真实帧（2026-10-31 录制），不是猜的。
 * 开机握手顺序（抓包确认）：
 * <pre>
 *   c2s {"type":"open_my_web_world","locale":"zh-CN"}
 *   s2c {"type":"world_joined","world":{worldId,mountedCartridges},"session":{isAdmin,mediaGrant}}
 *   c2s {"type":"open_media","grant":"..."}                    ← 走 /media 那条通道
 *   c2s {"type":"mount_cartridge","cartridgeId":"manifold.web","requestId":"..."}
 *   s2c {"type":"cartridge_mounted",worldId,cartridgeId,transition,runtimes:[{visibilityFenceId,headVersion,visibleVersion,state}]}
 *   s2c {"type":"cartridge_mounted_ack", 同上 + requestId}
 *   c2s {"type":"ping"}  →  s2c {"type":"pong","serverId":...,"now":&lt;ms&gt;}
 * </pre>
 *
 * <h2>为什么先只做到"能进界面"</h2>
 * 完整 arcade 服务端还要处理 dispatch、事件广播、四个卡带的状态机。
 * 这一步的目标是**让页面不再卡在 logo**：世界能连上、桌面能渲染。
 * 因此状态给的是**合法的空世界**（facts 为空 = 什么都没解锁），
 * 而不是伪造一份假进度 —— 假进度会让后续排查建立在谎话上。
 *
 * <h2>设计约束</h2>
 * <ul>
 *   <li><b>世界状态放在实例上，而 handler 是单例</b>：{@code GatewayWebSocketConfig} 的映射里
 *       只 {@code new} 一次，所以**所有连接共享同一个世界**（这正是上游语义：同一世界可重连、
 *       可同时开多个标签页）。反过来说，{@code mounted} 必须用并发容器，
 *       不能假设"只有一条连接在改它"。</li>
 *   <li><b>不认识的类型不抛错</b>：只记 debug 然后忽略。抛错会直接断连，
 *       而前端断连后是重连风暴 —— 比"少做一件事"糟得多。</li>
 *   <li><b>pong 必须回</b>：前端靠它判活；不回会被当成死连接。</li>
 * </ul>
 */
public class LocalArcadeWebSocket implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(LocalArcadeWebSocket.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * 新世界各运行时的初始版本号。
     *
     * <p>golden 里两种都出现过：新世界是 {@code 0/0}，推进过一次的世界是 {@code 1/1}
     * （2026-10-31 第二轮录制就是 1/1，chat 甚至是 23/23 —— 版本由上游按世界单调递增）。
     * 所以我们固定给 1 是**合法形状**，不是猜的；关键是三处（world_joined /
     * cartridge_mounted / dispatch_ack）必须报同一个值，否则客户端会认为有未收到的推进。
     */
    private static final int INITIAL_VERSION = 1;

    private final String worldId = LocalArcadeController.newWorldId();

    /** 已挂载的卡带 → 状态。目前两个：manifold.web（桌面）、chat（对话）。
     *  用并发容器：handler 是单例，多连接会并发读写（见类注释的设计约束）。 */
    private final Map<String, ObjectNode> mounted = new ConcurrentHashMap<>();

    public LocalArcadeWebSocket() {
        // 出生就带着这两个卡带，与 upstream 真实行为一致（golden 的 world_joined 里就有）
        mounted.put("manifold.web", manifoldState());
        mounted.put("chat", chatState());
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        log.info("arcade: 本地 WS 接入 {}", session.getId());
        final String mediaGrant = randomGrant();

        // 出站用 Sinks 而不是多次调 send()：send() 只能调用一次（第二次抛 "already sent"），
        // 而一个连接上要发很多条响应。
        final Sinks.Many<WebSocketMessage> out = Sinks.many().unicast().onBackpressureBuffer();

        final Mono<Void> send = session.send(out.asFlux());
        final Mono<Void> recv = session.receive()
                .doOnNext(msg -> {
                    if (msg.getType() != WebSocketMessage.Type.TEXT) {
                        return;   // 文本通道里不该有二进制帧：忽略，不断连
                    }
                    dispatch(msg.getPayloadAsText(), mediaGrant,
                            m -> out.tryEmitNext(session.textMessage(m)));
                })
                .then()
                .doFinally(signal -> out.tryEmitComplete());

        // ★ 这里刻意**不**用 `Mono.when`（它在别处害过一次：等待"两个都完成"）。
        //   本处 recv 的 doFinally 必然会 complete sink ⇒ send 也会完成，
        //   所以 when 恰好能落地；但依赖这种隐式链太脆，显式取先结束的那个更清楚。
        return firstTermination(send, recv);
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

    // ── 消息分发 ─────────────────────────────────────────────

    private void dispatch(String text, String mediaGrant, Consumer<String> reply) {
        JsonNode node;
        try {
            node = MAPPER.readTree(text);
        } catch (RuntimeException e) {
            log.debug("arcade: 收到非 JSON 帧，忽略（len={}）", text == null ? 0 : text.length());
            return;
        }
        String type = node.path("type").asString("");
        switch (type) {
            case "open_my_web_world" -> reply.accept(worldJoined(mediaGrant).toString());
            case "mount_cartridge" -> {
                String cid = node.path("cartridgeId").asString("");
                String reqId = node.path("requestId").asString("");
                ObjectNode state = mounted.get(cid);
                boolean alreadyMounted = state != null;
                if (!alreadyMounted) {
                    // 没预置过的卡带：给一份**最小合法 state**，而不是空对象。
                    // 空对象会让前端读 `settings.difficulty` 时抛
                    // "Cannot read properties of undefined"，整窗显示"内容加载失败"（实测）。
                    state = initialStateFor(cid);
                    if (state == null) {
                        log.info("arcade: 挂载未知卡带 {} —— 回空 state（前端会显示空界面）", cid);
                        state = MAPPER.createObjectNode();
                    } else {
                        mounted.put(cid, state);
                    }
                }
                // golden：world_joined 里已有的两条是 "already_mounted"，
                // 第一次挂载的游戏（pictionary 记录）是 "created"。别一律写死。
                String transition = alreadyMounted ? "already_mounted" : "created";
                reply.accept(mountedMsg(cid, reqId, state, transition, false).toString());
                reply.accept(mountedMsg(cid, reqId, state, transition, true).toString());
            }
            case "unmount_cartridge" -> {
                String cid = node.path("cartridgeId").asString("");
                mounted.remove(cid);
                ObjectNode out = MAPPER.createObjectNode();
                out.put("type", "cartridge_unmounted");
                out.put("worldId", worldId);
                out.put("cartridgeId", cid);
                out.put("requestId", node.path("requestId").asString(""));
                reply.accept(out.toString());
            }
            case "ping" -> reply.accept(pong().toString());
            case "open_media" -> {
                // 媒体通道是独立 WS；这条只在主通道上表示"我要开音频"。
                // 我们暂不下发服务端音频帧，回一条 ack 表态即可。
                ObjectNode ack = MAPPER.createObjectNode();
                ack.put("type", "media_opened");
                reply.accept(ack.toString());
            }
            case "dispatch" -> dispatchAck(node, reply);
            case "event" -> {
                // 上行 fact（剧情推进靠它）。多数 channel 上游也不回执，所以不回。
                // 但必须留日志：否则"剧情不动"时无从判断是前端没发还是我们没接。
                log.debug("arcade: 上行 event channel={}", node.path("channel").asString("?"));
            }
            default -> log.debug("arcade: 未处理的消息类型 {}（忽略，不断连）", type);
        }
    }

    /**
     * dispatch 的回执。
     *
     * <p><b>形状必须扁平</b>（照 golden 里的真实帧，2026-11-15 踩过）：
     * <pre>
     * {"type":"dispatch_ack","worldId","cartridgeId","requestId",
     *  "success":true,"committed":false,"headVersion":23,"result":{...}}
     * </pre>
     * 我一开始把 success/committed 嵌进一个 {@code ack} 子对象里，
     * 结果客户端 Zod 校验直接拒收（`invalid_union / path:["success"]`），
     * 然后**超时重发三次**、最后 `dispatch_ack_lost`，表现为游戏窗口"加载失败"。
     * 客户端代码里读的是 `n.ack.success` —— 那个 `ack` 是它自己在传输层包的一层，
     * **不是协议里的字段**。这个坑只有对着 golden 帧才看得出来。
     *
     * <p>我们**还没执行指令**（那需要卡带状态机），所以回
     * {@code success:true / committed:false} —— 语义是"收到了、但局面没变"。
     * 比回 {@code success:false} 好：后者会让前端弹"操作被拒绝"，
     * 而"没变化"是合法状态。
     *
     * <p>{@code headVersion} 报当前头版本（{@link #INITIAL_VERSION}）。
     * {@code committedVersion} 只在 {@code committed:true} 时才带 —— golden 里
     * {@code committed:false} 的那一帧确实没有它，多带一个反而与真实形状分叉。
     */
    void dispatchAck(JsonNode node, Consumer<String> reply) {
        ObjectNode ack = MAPPER.createObjectNode();
        ack.put("type", "dispatch_ack");
        ack.put("worldId", worldId);
        ack.put("cartridgeId", node.path("cartridgeId").asString(""));
        ack.put("requestId", node.path("requestId").asString(""));
        ack.put("success", true);
        ack.put("committed", false);
        ack.put("headVersion", INITIAL_VERSION);
        ack.putObject("result");
        reply.accept(ack.toString());
        log.debug("arcade: dispatch 已确认（未执行）cartridge={} cmd={}",
                node.path("cartridgeId").asString("?"),
                node.path("cmd").path("type").asString("?"));
    }

    /** 心跳回执。{@code serverId} 照 golden 写死（客户端不解析，但契约里是这个名字）。 */
    static ObjectNode pong() {
        ObjectNode pong = MAPPER.createObjectNode();
        pong.put("type", "pong");
        pong.put("serverId", "nori-local-arcade");
        pong.put("now", System.currentTimeMillis());
        return pong;
    }

    // ── 报文构造 ─────────────────────────────────────────────

    /**
     * 每个卡带归属的可见性护栏。
     *
     * <p>golden 实测：{@code manifold.web} 是 {@code "player"}，{@code chat}（及游戏卡带）
     * 是 {@code "ui"}。客户端会把它原样放进 {@code advance_visibility_fence} 上行，
     * 所以不能两个卡带都写 {@code "ui"}。
     */
    static String fenceIdFor(String cartridgeId) {
        return "manifold.web".equals(cartridgeId) ? "player" : "ui";
    }

    ObjectNode worldJoined(String mediaGrant) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "world_joined");
        ObjectNode world = root.putObject("world");
        world.put("worldId", worldId);
        ArrayNode list = world.putArray("mountedCartridges");
        for (Map.Entry<String, ObjectNode> e : mounted.entrySet()) {
            ObjectNode mc = list.addObject();
            mc.put("cartridgeId", e.getKey());
            ArrayNode rts = mc.putArray("runtimes");
            ObjectNode rt = rts.addObject();
            rt.put("visibilityFenceId", fenceIdFor(e.getKey()));
            rt.put("headVersion", INITIAL_VERSION);
            rt.put("visibleVersion", INITIAL_VERSION);
            rt.set("state", e.getValue());
        }
        ObjectNode sess = root.putObject("session");
        sess.put("isAdmin", true);
        sess.put("mediaGrant", mediaGrant);
        return root;
    }

    ObjectNode mountedMsg(String cartridgeId, String requestId,
                          ObjectNode state, String transition, boolean withRequestId) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", withRequestId ? "cartridge_mounted_ack" : "cartridge_mounted");
        root.put("worldId", worldId);
        root.put("cartridgeId", cartridgeId);
        if (withRequestId) {
            root.put("requestId", requestId);
        }
        root.put("transition", transition);
        ArrayNode rts = root.putArray("runtimes");
        ObjectNode rt = rts.addObject();
        rt.put("visibilityFenceId", fenceIdFor(cartridgeId));
        rt.put("headVersion", INITIAL_VERSION);
        rt.put("visibleVersion", INITIAL_VERSION);
        rt.set("state", state);
        return root;
    }

    /**
     * 桌面卡带的初始状态。
     *
     * <p>{@code facts} 为空 = 什么都没解锁。这是**合法的新世界**，不是缺数据：
     * 邮件、文件、浏览器页面都挂在 facts 后面，没解锁就不该出现。
     *
     * <p>但 {@code variables} 里的几个键必须给：前端读它们时不判空
     * （`chip.heat`、`gameStats` 之类），缺了会直接抛。形状照抄 golden，值给中性默认。
     *
     * <p>{@code playerChatCount} 与 {@code idle}（闲屏的算力/碎片/遗产）是
     * 2026-11-15 对照 golden 补的：三轮录制的 {@code world_joined} 里都有它们，
     * 而 {@code IdleScreen} 会读 {@code idle.gemPowerUnlocked} 之类。空世界不等于缺字段。
     */
    static ObjectNode manifoldState() {
        ObjectNode st = MAPPER.createObjectNode();
        st.putObject("facts");
        ObjectNode vars = st.putObject("variables");
        vars.put("signalTempPassword", "sig-000-00");
        vars.put("signalSeed", "wi_" + LocalArcadeController.newWorldId());
        vars.put("danielVerifyStep", 0);
        ObjectNode stats = vars.putObject("gameStats");
        for (String g : new String[]{"pictionary", "codenames", "chess"}) {
            ObjectNode s = stats.putObject(g);
            s.put("plays", 0);
            s.put("wins", 0);
            s.put("losses", 0);
            s.put("draws", 0);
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

    /**
     * 各游戏卡带的最小合法初始 state。
     *
     * <h2>为什么"最小"就够</h2>
     * 这一版的目标是**界面能显示**（进到"选难度 / 开始决斗"那一屏），
     * 不是能真打。所以只给前端**读死**的字段，其余留空：
     * <ul>
     *   <li>{@code settings.difficulty} —— `StartScreen` 里
     *       {@code o.settings.difficulty} 是**无保护**读取，缺了直接抛
     *       （实测报错 `Cannot read properties of undefined (reading 'difficulty')`，
     *       整窗显示"窗口内容加载失败"）。</li>
     *   <li>{@code game: null} —— 前端据此判定"还没开局"，停在 start 屏。
     *       给 null 比给一个半成品 game 安全：半成品会让它以为已经开局并去渲染牌桌。</li>
     * </ul>
     *
     * <h2>后续</h2>
     * 真正开局时由 {@code dispatch(开始决斗)} 生成完整 game（见 docs/HANDOFF.md §6）。
     * 那需要卡带状态机，是独立的一步。
     */
    static ObjectNode initialStateFor(String cartridgeId) {
        return switch (cartridgeId) {
            // 难度取值来自 bundle：`Kr(["soldier","wizard","assassin"])`。
            // 只给**确认过**的卡带，其余回 null（空 state）——
            // 猜一个假形状比空着更糟：前端会按假数据渲染出错误的界面。
            case "cakeduel" -> gameStartState("soldier");
            default -> null;
        };
    }

    private static ObjectNode gameStartState(String difficulty) {
        ObjectNode st = MAPPER.createObjectNode();
        st.putNull("game");
        ObjectNode settings = st.putObject("settings");
        settings.put("difficulty", difficulty);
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
