package net.siniplise.noriosbackend.arcade;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 自己实现 arcade 的两个**开机握手端点**，不再转给上游 exe。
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

    /** 已签发的票（ticket → 签发时刻）。带上限，防止长时间运行后无限增长。 */
    private final Map<String, Long> tickets = new ConcurrentHashMap<>();

    private static final int MAX_TICKETS = 4096;

    public LocalArcadeController() {
        log.info("arcade: 本地 arcade 模式已启用（ticket / entry-status 由我们自己应答）");
    }

    /**
     * 签发 WS 票。
     *
     * <p>为什么还要记账而不是随便返回一个常量：票会进子协议
     * （{@code arcade.v1, ticket.<票>}），上游若校验就必须是真签发的；
     * 我们自己的 WS 也会核一次，顺手挡住乱连。
     * 内容用随机串而非 JWT：前端不解析，没必要引入签名依赖。
     */
    @PostMapping(path = "/api/arcade/ws-ticket", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, String>> ticket() {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        if (tickets.size() >= MAX_TICKETS) {
            // 简单清理：按时间丢掉最旧的一半。票本身很短命（连接建立后就不再需要），
            // 这里只是防止长期运行的进程把内存慢慢吃掉。
            long cutoff = System.currentTimeMillis() - 10 * 60_000L;
            tickets.entrySet().removeIf(e -> e.getValue() < cutoff);
        }
        tickets.put(ticket, System.currentTimeMillis());
        log.debug("arcade: 签发票 {}…", ticket.substring(0, 8));
        return Mono.just(Map.of("ticket", ticket));
    }

    /** 核销一张票（一次性）。 */
    public boolean consume(String ticket) {
        return ticket != null && tickets.remove(ticket) != null;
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

    /** 给世界分配 id（每进程一个，重连不变）。 */
    static String newWorldId() {
        return UUID.randomUUID().toString();
    }
}
