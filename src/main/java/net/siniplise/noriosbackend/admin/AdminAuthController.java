package net.siniplise.noriosbackend.admin;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** 管理端登录 / 登出 / 会话状态。 */
@RestController
@RequestMapping("/api/admin/auth")
public class AdminAuthController {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthController.class);
    private static final int MAX_FAILURES_PER_MINUTE = 5;

    private final AdminAuthService auth;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    public AdminAuthController(AdminAuthService auth) {
        this.auth = auth;
    }

    public record LoginRequest(String password) {
    }

    @GetMapping(value = "/status", produces = "application/json")
    public Mono<Map<String, Object>> status(ServerWebExchange exchange) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authMode", auth.enabled() ? "password" : "off");
        if (!auth.enabled()) {
            body.put("authenticated", true);
            return Mono.just(body);
        }
        String token = AdminAuthFilter.sessionCookie(exchange);
        body.put("authenticated", auth.validSession(token));
        Instant expiresAt = auth.expiresAt(token);
        if (expiresAt != null) {
            body.put("expiresAt", expiresAt.toString());
        }
        return Mono.just(body);
    }

    @PostMapping(value = "/login", produces = "application/json")
    public Mono<ResponseEntity<Map<String, Object>>> login(@RequestBody(required = false) LoginRequest request,
                                                           ServerWebExchange exchange) {
        if (!auth.enabled()) {
            return Mono.just(ResponseEntity.ok(Map.of("ok", true)));
        }
        String ip = clientIp(exchange);
        if (blocked(ip)) {
            return Mono.just(ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("ok", false, "message", "尝试过于频繁，请一分钟后再试")));
        }
        String password = request == null ? null : request.password();
        if (!auth.checkPassword(password)) {
            recordFailure(ip);
            log.warn("admin: 登录失败（来自 {}）", ip);
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "message", "口令不对")));
        }
        clearFailures(ip);
        String token = auth.issueSession();
        ResponseCookie cookie = cookie(token, AdminAuthService.TTL, exchange);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("expiresAt", auth.expiresAt(token).toString());
        log.info("admin: 登录成功（来自 {}）", ip);
        return Mono.just(ResponseEntity.ok().header("Set-Cookie", cookie.toString()).body(body));
    }

    @PostMapping(value = "/logout", produces = "application/json")
    public Mono<ResponseEntity<Map<String, Object>>> logout(ServerWebExchange exchange) {
        String token = AdminAuthFilter.sessionCookie(exchange);
        auth.revoke(token);
        ResponseCookie cookie = cookie("", Duration.ZERO, exchange);
        return Mono.just(ResponseEntity.ok()
                .header("Set-Cookie", cookie.toString())
                .body(Map.of("ok", true)));
    }

    private static ResponseCookie cookie(String value, Duration maxAge, ServerWebExchange exchange) {
        boolean secure = "https".equalsIgnoreCase(exchange.getRequest().getURI().getScheme());
        return ResponseCookie.from(AdminAuthService.COOKIE, value)
                .httpOnly(true)
                .sameSite("Strict")
                .path("/")
                .maxAge(maxAge)
                .secure(secure)
                .build();
    }

    private static String clientIp(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote == null || remote.getAddress() == null
                ? "unknown" : remote.getAddress().getHostAddress();
    }

    private boolean blocked(String ip) {
        Deque<Long> q = failures.get(ip);
        if (q == null) {
            return false;
        }
        synchronized (q) {
            prune(q);
            return q.size() >= MAX_FAILURES_PER_MINUTE;
        }
    }

    private void recordFailure(String ip) {
        Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q);
            q.addLast(System.currentTimeMillis());
        }
    }

    private void clearFailures(String ip) {
        failures.remove(ip);
    }

    private static void prune(Deque<Long> q) {
        long cutoff = System.currentTimeMillis() - 60_000L;
        while (!q.isEmpty() && q.peekFirst() < cutoff) {
            q.removeFirst();
        }
    }
}
