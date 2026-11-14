package net.siniplise.noriosbackend.gateway;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import java.net.URI;
import java.util.List;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.contract.NoriPaths;
import net.siniplise.noriosbackend.speech.MediaSink;
import net.siniplise.noriosbackend.obs.logging.Critical;
import net.siniplise.noriosbackend.obs.logging.FatalGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.WebsocketClientSpec;
import reactor.netty.http.websocket.WebsocketInbound;
import reactor.netty.http.websocket.WebsocketOutbound;

/**
 * Arcade WebSocket 双向代理：`/api/arcade/web/v1`（文本）与 `.../media`（二进制音频）。
 *
 * <h2>三条铁律</h2>
 * <ol>
 *   <li><b>文本帧原样透传</b>：不 parse、不 stringify。前端对字段顺序与未知字段敏感（HANDOFF §2.3）。
 *       这里只在"要不要记日志/喂生命周期"时读一眼，转发的永远是原始字符。</li>
 *   <li><b>子协议必须带上游</b>：客户端请求 `arcade.v1, ticket.<token>`，用
 *       {@link WebsocketClientSpec#protocols} 传。不传 → 上游选了一个我们没请求过的协议 →
 *       "Server sent a subprotocol but none was requested" → 客户端无限重连（实测 75 次）。</li>
 *   <li><b>升级请求不能走 HTTP 反代</b>：见 {@link HttpReverseProxy} 里的 Upgrade 判断。</li>
 * </ol>
 *
 * <h2>为什么按"帧"而不是"字节流"桥接</h2>
 * 媒体通道的语义单位是**帧**（每帧 48 字节头 + PCM）。按字节泵会丢掉帧边界，
 * 一旦上游把两帧合进一个 TCP 段，浏览器侧就再也切不回来。所以下行用
 * {@link WebsocketInbound#receiveFrames()}、上行逐条 {@link WebSocketMessage} 映射成帧。
 *
 * <h2>零拷贝</h2>
 * 当前**复制字节**：Spring 的 payload 是 {@link DataBuffer}，转 Netty 帧时读出来。
 * 代价是每帧一次拷贝（音频帧 11KB，实测可接受）；收益是不会踩"buffer 已回收还在用"（Q6）。
 * 等确认吞吐是瓶颈再换 retain。
 */
@Component
public class ArcadeWebSocketProxy implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ArcadeWebSocketProxy.class);

    /** 单帧上限：音频块 11KB。留足余量，但不无限大（防内存放大）。 */
    private static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;

    /** WS 连接序号：只用于日志配对"打开/关闭"。 */
    private static final java.util.concurrent.atomic.AtomicLong WS_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /** 当前活跃的 WS 连接数。归零 = 所有客户端都掉了。 */
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_WS =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 活跃 WS 连接数（给管理端点看，用来判断"浏览器是不是全掉了"）。 */
    public static int activeConnections() {
        return ACTIVE_WS.get();
    }

    /** 日志里只留可读部分：ticket token 又长又没用。 */
    private static String shortPath(String path) {
        if (path == null) {
            return "?";
        }
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private final URI upstream;
    private final HttpClient httpClient;
    private final MediaHub mediaHub;
    private final net.siniplise.noriosbackend.app.SessionRuntime session;
    private final UpstreamChannels channels;

    public ArcadeWebSocketProxy(ObjectProvider<ConfigLoader.Loaded> configProvider, MediaHub mediaHub,
                                net.siniplise.noriosbackend.app.SessionRuntime session,
                                UpstreamChannels channels) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        this.upstream = URI.create(loaded.config().upstreams().gameExe());
        this.httpClient = HttpClient.create();
        this.mediaHub = mediaHub;
        this.session = session;
        this.channels = channels;
        log.info("gateway: WS 反代目标 {}", upstream);
    }

    @Override
    public Mono<Void> handle(WebSocketSession browser) {
        HandshakeInfo info = browser.getHandshakeInfo();
        String path = info.getUri().getRawPath()
                + (info.getUri().getRawQuery() == null ? "" : "?" + info.getUri().getRawQuery());
        List<String> protocols = WsHeaders.requestedProtocols(info.getHeaders());

        // ★ 连接生命周期打点（2026-11-15 补）。
        //
        //   起因：用户报"卡死必须 F5"，而日志里**只有"ws: 升级"，没有任何关闭记录**
        //   ⇒ 无法判断"是他那个客户端掉线了"还是"服务端还在推、只是他界面没更新"。
        //   这两种情况的处理完全不同，没有这行日志就只能猜。
        //
        //   为什么用短 id：一个页面会同时开 arcade + media 两条，加上我自己的 headless，
        //   一次刷新就是 4 条。没有 id 就没法把"开"和"关"配上对。
        //   为什么打 active 计数：突然归零 = 全部掉线（服务端问题）；
        //   只少一个 = 单个客户端掉线。
        final String connId = "ws-" + (WS_SEQ.incrementAndGet());
        final int active = ACTIVE_WS.incrementAndGet();
        log.info("ws: 打开 {}（{}，active={}）", connId, shortPath(path), active);

        var spec = WebsocketClientSpec.builder().maxFramePayloadLength(MAX_FRAME_BYTES);
        if (!protocols.isEmpty()) {
            // 注意：reactor-netty 这个 API 收的是**逗号分隔的单个字符串**，不是 varargs
            spec.protocols(String.join(",", protocols));
        }

        // 媒体通道额外登记为"音频出口"：台词合成后由会话线程直接推帧给这个连接。
        // 上游仍然照常转发（上游若也发媒体帧，两边内容不会冲突——实测上游一个都不发）。
        final MediaSink registered = path.startsWith(NoriPaths.WS_MEDIA)
                ? mediaHub.register(browser) : null;

        String upstreamUrl = "ws://" + upstream.getAuthority() + path;
        log.debug("ws: 升级 {} -> {} protocols={}", path, upstreamUrl, protocols);

        return httpClient
                // 注意命名空间：reactor-netty 的 headers 回调给的是 Netty 的 HttpHeaders，
                // 不是 Spring 的；所以逐个 add，不能 addAll(Spring HttpHeaders)
                .headers(h -> WsHeaders.forUpstream(info.getHeaders())
                        .forEach((name, values) -> h.set(name, values)))
                .websocket(spec.build())
                .uri(upstreamUrl)
                .connect()
                .flatMap(conn -> {
                    // Connection.inbound() 的静态类型是 NettyInbound，WS 场景下实际实现是 WebsocketInbound
                    WebsocketInbound inbound = (WebsocketInbound) conn.inbound();
                    WebsocketOutbound outbound = (WebsocketOutbound) conn.outbound();

                    // ── 主动注入通道 ────────────────────────────────────────────────
                    // 用途：超限手势那四枚 fact 必须由代理**主动发一帧**给上游（客户端不发）。
                    // 做法：把注入帧并进**同一个**出站序列（WebsocketOutbound 只接受一个出站流，
                    // 另开一次 sendObject().subscribe() 会与透传的那条打架）。
                    //
                    // ★ 只对业务通道开放：媒体通道发文本帧没有意义，它自己已是音频出口。
                    // ★ 早期这里被判为"不可用"，是因为当时**子协议没回选**——浏览器握手即断，
                    //   纯透传也报 AbortedException。子协议修好后（见 SubProtocolHandshakeService）
                    //   才能公平地评估这个写法。
                    final Sinks.Many<WebSocketFrame> injected = path.startsWith(NoriPaths.WS_MEDIA)
                            ? null
                            : Sinks.many().unicast().onBackpressureBuffer();
                    final UpstreamChannels.Channel channel = injected == null
                            ? null
                            : text -> injected.tryEmitNext(new TextWebSocketFrame(text)).isSuccess();
                    if (channel != null) {
                        channels.register(channel);
                    }

                    Mono<Void> down = browser.send(
                            inbound.receiveFrames()
                                    .handle((frame, sink) -> {
                                        // 旁路观察：只读，不阻塞转发；异常一律吞掉，绝不能影响帧流
                                        if (frame instanceof TextWebSocketFrame text && session != null) {
                                            session.observeFrame(text.text())
                                                    .exceptionally(e -> {
                                                        log.warn("ws: 生命周期观察失败（不影响转发）: {}", e.toString());
                                                        return false;
                                                    });
                                        }
                                        WebSocketMessage message = toBrowserMessage(browser, frame);
                                        if (message != null) {
                                            sink.next(rewriteIfChip(browser, frame, message));
                                        }
                                    }));

                    // 浏览器上行（`browser.receive()` 全流程只订阅这一次）
                    Flux<WebSocketFrame> fromBrowser = browser.receive()
                            .<WebSocketFrame>handle((message, sink) -> {
                                WebSocketFrame frame;
                                try {
                                    frame = toUpstreamFrame(message);
                                } catch (Throwable t) {
                                    log.error(Critical.CRITICAL,
                                            "ws: 上行帧转换失败（这一帧被丢弃，玩家操作可能没生效）", t);
                                    return;
                                }
                                if (frame != null) {
                                    // 旁路观察**上行**文本帧：你画我猜的笔画只在这里出现
                                    // （服务端不回传"这张画长什么样"）。只读，失败不影响转发。
                                    if (frame instanceof TextWebSocketFrame text && session != null) {
                                        FatalGuard.run("ws 上行观察", () -> session.observeUpstreamFrame(text.text()));
                                    }
                                    sink.next(frame);
                                }
                            });
                    // 单源 = 浏览器上行；有注入时把两条并成一条（merge 保持各自内部顺序）
                    Flux<WebSocketFrame> toUpstream = injected == null
                            ? fromBrowser
                            : Flux.merge(fromBrowser, injected.asFlux());

                    // sendObject 负责把 WebSocketFrame 交给 WS 编码器；send() 只收 ByteBuf，不能用
                    Mono<Void> up = outbound.sendObject(toUpstream).then();
                    // ★★ 这里必须是"**任一方向结束就收整条连接**"（2026-11-15 真机修）。
                    //
                    //   原来写的是 `Mono.when(down, up)`，而 `Mono.when` 的语义是
                    //   "**两个都**完成" —— 和上面那句注释的意思**正好相反**。后果很致命：
                    //
                    //     上游关掉它那一侧 ⇒ down 完成，但 up 还挂着（浏览器不一定会立刻发东西）
                    //       ⇒ Mono.when 永不触发 ⇒ conn.dispose() 永不执行
                    //       ⇒ **浏览器那一侧一直挂着**，它以为连接还活着
                    //     客户端的重连逻辑第一句是"transport 状态是 open 就 return"
                    //       ⇒ 它永远不重连
                    //     ⇒ 界面冻结在最后一帧，只能 F5
                    //
                    //   这就是"卡死必须刷新"的真因：不是某个判断算错，而是
                    //   **之后所有状态都收不到了**。比 driver 侧那些问题更靠底层。
                    //
                    //   为什么不用 `Mono.firstWithSignal`：对 `Mono<Void>` 来说"空完成"
                    //   不算它认的信号，会一路等到全部完成 —— 又回到原样。
                    //   为什么不用 `Flux.merge(...).next()` 直接收：那样会把上游的**错误**
                    //   当成正常完成吞掉，`onErrorResume` 就再也收不到、日志也不会报。
                    Mono<Void> eitherDone = firstTermination(down, up);
                    return eitherDone.doFinally(signal -> {
                        if (channel != null) {
                            channels.unregister(channel);
                            injected.tryEmitComplete();
                        }
                        conn.dispose();
                    });
                })
                // ★ 关闭日志与计数只放在**最外层**：它连"连上游就失败"的情况也覆盖。
                //   原先写在内层 doFinally 里，一旦 connect 失败（还没进 flatMap）就永远不会执行
                //   ⇒ ACTIVE_WS 只增不减 ⇒ 这个指标几小时后就没意义了。
                .doFinally(signal -> {
                    if (registered != null) {
                        mediaHub.close(registered);
                    }
                    log.info("ws: 关闭 {}（{}，signal={}，active={}）",
                            connId, shortPath(path), signal, ACTIVE_WS.decrementAndGet());
                })
                .onErrorResume(error -> {
                    log.error("ws: 连上游失败 {}: {}", upstreamUrl, error.toString());
                    return browser.close();
                });
    }

    /**
     * 两个方向谁先结束就结束整条连接，**并显式取消另一个方向**。
     *
     * <h2>为什么不能直接写 {@code Mono.when(a, b)}</h2>
     * {@code when} 的语义是"**两个都**完成"。而 WS 代理要的是"**任一**方向结束就收连接"。
     * 写反的后果不是慢一点，而是**永久挂住**：
     * <pre>
     *   上游关掉自己那侧 ⇒ down 完成，up 还挂着（浏览器不一定会立刻再发东西）
     *     ⇒ when 永不触发 ⇒ conn.dispose() 不执行
     *     ⇒ 浏览器那侧看起来还活着 ⇒ 它不会重连（客户端的第一句就是"open 就 return"）
     *     ⇒ 界面冻结在最后一帧，只能 F5
     * </pre>
     * 这就是 2026-11-15 用户说的"卡死必须刷新"的真因 —— 比 driver 层那些问题更靠底层：
     * 之后所有状态都收不到了。
     *
     * <h2>为什么也不直接用 {@code Flux.merge(..).next()}</h2>
     * <ul>
     *   <li>{@code Mono<Void>} 的"空完成"不是 {@code firstWithSignal} 认的信号，
     *       会等到全部完成 —— 等于没修。</li>
     *   <li>{@code materialize().next()} 能抓到完成，但会把**错误**变成普通数据项 ⇒
     *       错误被当成"正常结束"吞掉，{@code onErrorResume} 收不到、
     *       日志里再也没有"连上游失败"。</li>
     *   <li>实测：{@code merge(...).next()} 完成后，**另一侧的订阅并没有被取消**
     *       （用 {@code doOnCancel} 挂了标志，500ms 内一直是 false）。
     *       对长连接来说这不该留着 —— 所以这里显式持有两个 {@link Disposable}。</li>
     * </ul>
     *
     * <p>所以：用一个 {@link Sinks.One} 收第一个结束信号（错误照原样转发），
     * 在它结束时把两个方向的订阅都 dispose 掉。写成 {@code Mono.defer} 是为了保持惰性
     * ——方法被调用时不该有副作用，只有真正被订阅时才连上去。
     */
    static Mono<Void> firstTermination(Mono<Void> a, Mono<Void> b) {
        return Mono.defer(() -> {
            Sinks.One<Void> first = Sinks.one();
            // 注意 next 用空 lambda 而不是 null：Reactor 对 null consumer 的处理不稳定
            Disposable da = a.subscribe(v -> { }, first::tryEmitError, first::tryEmitEmpty);
            Disposable db = b.subscribe(v -> { }, first::tryEmitError, first::tryEmitEmpty);
            return first.asMono().doFinally(signal -> {
                // 谁先结束就把另一个也收掉，不留半开订阅
                da.dispose();
                db.dispose();
            });
        });
    }

    /**
     * 浏览器 → 上游。
     *
     * <p>控制帧（ping/pong）不转发：它们是**这一跳**的保活语义，跨跳转发会让两端的心跳互相打架；
     * 业务层本来就有 JSON `ping`（golden 里 48 次），不依赖 WS 层心跳。
     */
    private WebSocketFrame toUpstreamFrame(WebSocketMessage message) {
        return switch (message.getType()) {
            case TEXT -> new TextWebSocketFrame(message.getPayloadAsText());
            case BINARY -> new BinaryWebSocketFrame(Unpooled.wrappedBuffer(readBytes(message.getPayload())));
            default -> null;
        };
    }

    /** 上游 → 浏览器；同样是文本/二进制。 */
    private WebSocketMessage toBrowserMessage(WebSocketSession browser, WebSocketFrame frame) {
        if (frame instanceof TextWebSocketFrame text) {
            return browser.textMessage(text.text());
        }
        if (frame instanceof BinaryWebSocketFrame binary) {
            byte[] bytes = new byte[binary.content().readableBytes()];
            binary.content().getBytes(binary.content().readerIndex(), bytes);
            return browser.binaryMessage(factory -> factory.wrap(bytes));
        }
        return null;
    }

    /**
     * 下行文本帧的**唯一**改写点：分析芯片报文要剥掉上游多带的字段。
     *
     * <p>这是对"文本帧原样透传"这条铁律的**白名单例外**，理由见 {@link ChipPayloadSanitizer}：
     * 客户端 `.strict()` 校验，多一个 `scanCount` 就会抛错并让请求 Promise 永不 resolve
     * （实测表现为卡在「解压中」）。除这三个 chip 通道外，其余帧一个字节都不改。
     *
     * <p><b>为什么在字符串层面换，而不是新建一个 frame</b>：帧的 {@code content()} 是引用计数的
     * ByteBuf，自己 new 一个 TextWebSocketFrame 就要负责释放旧的那个；一旦漏了就是内存泄漏，
     * 而这种泄漏在音频长连接上极难定位。换字符串没有这个风险。
     */
    private WebSocketMessage rewriteIfChip(WebSocketSession browser, WebSocketFrame frame,
                                           WebSocketMessage original) {
        if (!(frame instanceof TextWebSocketFrame text) || original == null) {
            return original;
        }
        try {
            String washed = ChipPayloadSanitizer.sanitize(text.text());
            if (washed == null) {
                return original;
            }
            log.debug("ws: 清洗芯片报文（剥掉客户端 schema 不认的字段）");
            return browser.textMessage(washed);
        } catch (RuntimeException e) {
            // 清洗失败绝不能丢帧：宁可让客户端报它自己的错，也不能让帧消失
            log.warn("ws: 芯片报文清洗失败，改为原样转发: {}", e.toString());
            return original;
        }
    }

    private static byte[] readBytes(DataBuffer buffer) {
        byte[] bytes = new byte[buffer.readableByteCount()];
        buffer.read(bytes);
        return bytes;
    }

    /** 供测试：把一串消息按 UTF-8 编成帧，用于验证"不改写"这条约束。 */
    static Flux<WebSocketFrame> textFrames(String... texts) {
        return Flux.fromArray(texts).map(TextWebSocketFrame::new);
    }
}
