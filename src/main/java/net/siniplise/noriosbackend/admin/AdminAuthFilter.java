package net.siniplise.noriosbackend.admin;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * 管理接口统一鉴权：{@code /api/admin/**} 默认都要登录，只有认证端点与 {@code /admin} 页面放行。
 *
 * <p>写请求做两道防误伤：要求 {@code X-Requested-With: admin}（脚本通道用 token 时免），
 * 带 {@code Origin} 时校验同源。会话 cookie 本身是 SameSite=Strict。
 */
@Component
public class AdminAuthFilter implements WebFilter, Ordered {

    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/admin/auth/status", "/api/admin/auth/login", "/api/admin/auth/logout");
    private static final Set<HttpMethod> WRITE_METHODS = Set.of(
            HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

    private final AdminAuthService auth;

    public AdminAuthFilter(AdminAuthService auth) {
        this.auth = auth;
    }

    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getURI().getRawPath();
        if (path == null || !(path.equals("/api/admin") || path.startsWith("/api/admin/"))) {
            return chain.filter(exchange);
        }
        if (!auth.enabled() || PUBLIC_PATHS.contains(path)) {
            return chain.filter(exchange);
        }
        boolean tokenAuth = auth.validApiToken(exchange.getRequest().getHeaders()
                .getFirst(AdminAuthService.API_TOKEN_HEADER));
        if (tokenAuth) {
            return chain.filter(exchange);
        }
        String token = sessionCookie(exchange);
        if (auth.validSession(token)) {
            if (WRITE_METHODS.contains(exchange.getRequest().getMethod())
                    && !csrfOk(exchange)) {
                return reject(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "请求缺少管理端的防误触头（X-Requested-With: admin）或来源不对");
            }
            return chain.filter(exchange);
        }
        return reject(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                "需要先登录管理端（口令见启动日志或 NORI_ADMIN_PASSWORD）");
    }

    static String sessionCookie(ServerWebExchange exchange) {
        HttpCookie cookie = exchange.getRequest().getCookies().getFirst(AdminAuthService.COOKIE);
        return cookie == null ? null : cookie.getValue();
    }

    private boolean csrfOk(ServerWebExchange exchange) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        if (!"admin".equalsIgnoreCase(headers.getFirst("X-Requested-With"))) {
            return false;
        }
        String origin = headers.getFirst(HttpHeaders.ORIGIN);
        if (origin == null || origin.isBlank()) {
            return true;   // 非浏览器脚本：cookie 仍要过鉴权
        }
        try {
            URI o = URI.create(origin);
            String host = headers.getFirst(HttpHeaders.HOST);
            if (host == null) {
                return false;
            }
            String expected = o.getScheme() + "://" + host;
            return origin.equalsIgnoreCase(expected)
                    && (o.getHost() != null
                    && o.getHost().equalsIgnoreCase(hostOf(host)));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String hostOf(String hostHeader) {
        String h = hostHeader.toLowerCase(Locale.ROOT);
        int i = h.lastIndexOf(':');
        return i > 0 && !h.contains("]") ? h.substring(0, i) : h;
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status,
                                     String code, String message) {
        var response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"ok\":false,\"code\":\"" + code + "\",\"message\":\"" + message + "\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }
}
