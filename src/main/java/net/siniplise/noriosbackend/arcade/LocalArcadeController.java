package net.siniplise.noriosbackend.arcade;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 自己实现 arcade 的**开机握手端点**（老 Node 的 exe 时代已结束，这里是唯一实现）。
 *
 * <h2>为什么必须自己实现</h2>
 * 前端开机序列是（顺序固定，抓包得到）：
 * <pre>
 *   POST /api/arcade/ws-ticket   → { ticket: "..." }        ← 拿 WS 子协议里的票
 *   GET  /api/entry-status       → { status: "ok" }          ← 判断"能不能进"
 *   WS   /api/arcade/web/v1      → 用 ticket.&lt;票&gt; 子协议连上去
 * </pre>
 * 只要前两个是 502，页面就永远停在 logo 页那个转圈 ——
 * 既不报错也不前进，症状极难归因（2026-11-15 实测：卡在 logo，
 * 控制台只有 `[arcade/client] reconnect_scheduled`）。
 *
 * <h2>契约（从 bundle 里读出来的，不是猜的）</h2>
 * <ul>
 *   <li><b>ticket</b>：前端只校验 {@code typeof ticket === "string" && ticket} 非空，
 *       内容它不解析（原样塞进子协议 {@code ticket.<ticket>}）。</li>
 *   <li><b>entry-status</b>：前端 {@code status === "ok"} ⇒ 放行；
 *       其它值走"gated"分支（会显示一条 message 并反复轮询）。
 *       所以健康时必须回 <b>ok</b>。</li>
 * </ul>
 */
@RestController
public class LocalArcadeController {

    private static final Logger log = LoggerFactory.getLogger(LocalArcadeController.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    public LocalArcadeController() {
        // 现在只有本地一条路，启动时说一句"已接管"即可（一次性装配日志）。
        log.info("arcade: 本地实现已接管（ticket / entry-status / WS 由我们自己应答）");
    }

    /**
     * 签发 WS 票。
     *
     * <p>前端只要求是**非空字符串**（原样塞进子协议 {@code ticket.<票>}，内容不解析），
     * 所以不需要 JWT/签名，随机串就够。
     *
     * <p>也**不做服务端记账/核销**：本地单用户，WS 握手并不校验票；
     * 之前那版为"以后可能校验"存了一张 Map，属于假实现（该逻辑从没被调用），已删。
     * 哪天真要校验，应该在 WS 握手处按 sessionId 绑一次，而不是在这里攒票。
     */
    @PostMapping(path = "/api/arcade/ws-ticket", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, String>> ticket() {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        log.debug("arcade: 签发票 {}…", ticket.substring(0, 8));
        return Mono.just(Map.of("ticket", ticket));
    }

    /**
     * 入口状态。
     *
     * <p>前端把 {@code status} 当开关：{@code "ok"} 才继续，
     * 其它值会当成"被闸住"（显示 message 并持续轮询）。
     * 本地模式下我们**没有**上游那套"维护中/排队"的概念，所以恒为 ok。
     */
    @GetMapping(path = "/api/entry-status", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, String>> entryStatus() {
        return Mono.just(Map.of("status", "ok"));
    }

    /**
     * 落地页 Convex 客户端的入口状态查询。
     *
     * <p>登录页用 ConvexHttpClient 查 {@code entryStatus:getEntryStatus}，POST 到
     * {@code /api/query}，读返回的 {@code mode}。不接管的话这个请求会走到 404，
     * 页面每 30 秒重试一次并在控制台留错。
     *
     * <p>本地实现没有维护中/排队，恒回 {@code open}；Convex 响应形状是
     * {@code {"status":"success","value":{...}}}（见 http_client 的 debug 分支）。
     */
    @PostMapping(path = "/api/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> query() {
        return Mono.just(Map.<String, Object>of(
                "status", "success",
                "value", Map.of("mode", "open")));
    }

    /** 给世界分配 id（每进程一个，重连不变）。 */
    static String newWorldId() {
        return UUID.randomUUID().toString();
    }
}
