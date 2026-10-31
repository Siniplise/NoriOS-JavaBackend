package net.siniplise.noriosbackend.auth;

import java.net.URI;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * 登录闸门：**未登录访问游戏入口一律 302 到 `/login`**。
 *
 * <h2>为什么拦在 HTTP 入口而不是拦「读档」按钮</h2>
 * "每个邮件一个存档"只有在**进游戏之前**就知道你是谁才有意义。
 * 如果等点了读档才问，玩家已经在那局里玩了一会儿，然后存档落到别人名下——
 * 那是丢档的最快路径。
 *
 * <h2>放行清单（少一条都会把页面自己关在门外）</h2>
 * <ul>
 *   <li>{@code /login}、{@code /login.html} —— 登录页本身；</li>
 *   <li>{@code /api/auth/**} —— 登录/登出/我是谁；</li>
 *   <li>{@code /admin}、{@code /api/admin/**} —— 管理台（它自己有账号视角，不需要游戏登录）；</li>
 *   <li>{@code /error} —— Boot 的错误页，拦了会变成 302 死循环；</li>
 *   <li>图标类（{@code /favicon.ico}、{@code /icon.png}）—— 拦了只是控制台噪音。</li>
 * </ul>
 *
 * <h2>顺序</h2>
 * 必须排在 {@code HttpReverseProxy}（{@code LOWEST_PRECEDENCE}）**之前**，
 * 否则请求已经被转给上游 exe，302 就没机会发出去了。
 *
 * <h2>它挡不住什么</h2>
 * WebSocket 通道是另一个 handler（{@code ArcadeWebSocketProxy}），这里不拦。
 * 也就是说"懂协议的人"仍能绕过登录直接连游戏。
 * 但存档读写（{@code /api/saves/**}）**每一个都校验 cookie**，所以
 * 绕过去也只能玩，不能把进度写到别人名下。
 */
@Component
public class LoginGate implements WebFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(LoginGate.class);

    /** 登录页路径。 */
    public static final String LOGIN_PATH = "/login";

    /**
     * 开关：{@code --nori.auth.gate=off} 或 {@code -Dnori.auth.gate=off} 关掉闸门。
     *
     * <p>为什么需要它：那些**只测反代/控制器的集成测试**会在没有 cookie 的情况下直接请求
     * `/`、`/nori-touch`，闸门会把它们全变成 302，看起来像"反代坏了"。
     * 关掉比在每个测试里伪造一个登录态更诚实——它们验的本来就不是登录。
     *
     * <p>生产环境**不要关**：关掉就等于"知道端口就能进"。默认是开的。
     */
    private final boolean enabled;

    private final AccountStore store;

    public LoginGate(AccountStore store, org.springframework.core.env.Environment env) {
        this.store = store;
        this.enabled = !"off".equalsIgnoreCase(env.getProperty("nori.auth.gate", "on"));
        if (!enabled) {
            log.warn("auth: 登录闸门已关闭（nori.auth.gate=off）—— 谁都能直接进游戏");
        }
    }

    @Override
    public int getOrder() {
        // 比反代早：反代是 LOWEST_PRECEDENCE，这里要抢在它前面把未登录的挡下来
        return Ordered.LOWEST_PRECEDENCE - 100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!enabled) {
            return chain.filter(exchange);
        }
        String path = exchange.getRequest().getURI().getRawPath();
        if (isPublic(path)) {
            return chain.filter(exchange);
        }
        if (AccountAuth.who(exchange, store).isPresent()) {
            return chain.filter(exchange);
        }
        // 带上原路径：登录完直接回到他本来想去的页面（含 query）
        String next = exchange.getRequest().getURI().getRawPath();
        String query = exchange.getRequest().getURI().getRawQuery();
        String target = LOGIN_PATH + "?next=" + uriEncode(query == null ? next : next + "?" + query);
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FOUND);
        response.getHeaders().setLocation(URI.create(target));
        log.debug("auth: 未登录访问 {} ⇒ 跳登录页", path);
        return response.setComplete();
    }

    private static boolean isPublic(String path) {
        if (path == null) {
            return false;
        }
        return path.equals(LOGIN_PATH)
                || path.equals("/login.html")
                || path.startsWith("/api/auth")
                || path.equals("/admin")
                || path.startsWith("/admin/")
                || path.startsWith("/api/admin")
                || path.equals("/error")
                || path.equals("/favicon.ico")
                || path.equals("/icon.png");
    }

    /** 只编码会让 URL 解析歧义的那几个字符；不用 URLEncoder（它会把 `/` 也编成 %2F）。 */
    private static String uriEncode(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c == ' ' || c == '?' || c == '&' || c == '#' || c == '+' || c > 127) {
                sb.append(String.format("%%%02X", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
