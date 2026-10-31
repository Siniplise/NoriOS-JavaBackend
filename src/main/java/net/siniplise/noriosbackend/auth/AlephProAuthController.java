package net.siniplise.noriosbackend.auth;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 那个「接入 AlephPro」页面的**后端**——把官方的邮件验证码流程换成了直接接入。
 *
 * <h2>为什么要实现 better-auth 的这几个接口</h2>
 * 官方前端用的是 better-auth 的 email-OTP 插件，页面里写死了这几个路径
 * （从 `iso/public/assets/*.js` 里扒出来的，不是猜的）：
 *
 * <pre>
 * POST /api/auth/email-otp/send-verification-otp   {email, type}
 * POST /api/auth/sign-in/email-otp                 {email, otp}
 * GET  /api/auth/get-session                       → {session, user} 或 null
 * POST /api/auth/sign-out
 * </pre>
 *
 * 前端判断"是否已登录"只看 `get-session`。所以只要这几个接口按 better-auth 的形状回答，
 * **页面本身不用改**就能进得去；本地 exe 之所以卡在"验证码发送失败"，
 * 就是因为它背后根本没有发信服务。
 *
 * <h2>为什么"不验证"也要走这两个接口</h2>
 * 直接把验证码步骤删掉（改 React 状态机）要动压缩后的产物，风险高；
 * 而"发码接口返回成功 + 登录接口接受任何 6 位码"这两件事在协议层就等价于
 * "输邮箱直接进"，页面侧只需要把按钮文案和 Google 那一栏处理掉（见注入脚本）。
 *
 * <h2>会话怎么表示</h2>
 * token = {@code <slug>.<随机>}，校验时只看 slug 对应的账号还在不在。
 * 没有签名、没有过期时间——这是**单机本地**后端，加签名只会在调试时添麻烦。
 * 真联网部署必须换成真正的凭据体系（同 {@link AccountAuth} 的说明）。
 */
@RestController
@RequestMapping("/api/auth")
public class AlephProAuthController {

    private static final Logger log = LoggerFactory.getLogger(AlephProAuthController.class);

    /** better-auth 默认的会话 cookie 名（前端按 `*.session_token` 识别）。 */
    public static final String SESSION_COOKIE = "better-auth.session_token";

    private final AccountStore store;

    public AlephProAuthController(AccountStore store) {
        this.store = store;
    }

    /** 发码请求。{@code type} 官方会带（sign-in / email-verification），这里不看。 */
    public record SendOtp(String email, String type) {
    }

    /** 登录请求。{@code otp} 收下但不校验（"不用验证"就是这个意思）。 */
    public record SignIn(String email, String otp) {
    }

    /**
     * 发码：**不发信**，直接回成功。
     *
     * <p>回 body 里带一句 {@code devHint}，方便排障时一眼看出这是代理在应答——
     * 真发过信的话不可能有这个字段。
     */
    @PostMapping("/email-otp/send-verification-otp")
    public Mono<ResponseEntity<Map<String, Object>>> sendOtp(@RequestBody(required = false) SendOtp body) {
        String email = AccountAuth.normalize(body == null ? null : body.email());
        if (!AccountAuth.validEmail(email)) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of(
                    "code", "INVALID_EMAIL",
                    "message", "请输入有效的邮箱地址")));
        }
        store.ensure(email);
        log.info("auth: 发码请求 {} ⇒ 直接放行（不发信）", email);
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("success", true);
        ok.put("devHint", "nori-backend: 不发信，任何 6 位验证码都可用");
        return Mono.just(ResponseEntity.ok(ok));
    }

    /**
     * 登录：任何 6 位验证码都接受（甚至不看验证码），种会话 cookie。
     *
     * <p>返回体是 better-auth 的形状 `{token, user}`；前端拿它缓存到 localStorage，
     * 真正的登录态仍以 cookie 为准（{@link #getSession}）。
     */
    @PostMapping("/sign-in/email-otp")
    public Mono<ResponseEntity<Map<String, Object>>> signIn(@RequestBody(required = false) SignIn body) {
        String email = AccountAuth.normalize(body == null ? null : body.email());
        if (!AccountAuth.validEmail(email)) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of(
                    "code", "INVALID_EMAIL",
                    "message", "请输入有效的邮箱地址")));
        }
        AccountStore.Profile profile = store.ensure(email);
        String token = newToken(profile.slug());
        log.info("auth: 接入 {}（token={}…）", email, token.substring(0, Math.min(12, token.length())));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("user", userOf(profile));
        return Mono.just(ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(token).toString())
                .body(out));
    }

    /**
     * 前端唯一的"我登录了吗"判据。未登录返回 **JSON 字面量 {@code null}**。
     *
     * <p>三个都不能错：
     * <ul>
     *   <li>状态码必须 200 —— better-auth 客户端把非 2xx 当**错误**，
     *       页面会渲染成"网络错误，请重试"，而不是"未登录"；</li>
     *   <li>body 必须是字面量 {@code null}，不能是空 body（客户端要 `JSON.parse` 它）；</li>
     *   <li>不能是字符串 {@code "null"}（带引号就是另一个东西了）。
     *       所以未登录这一支直接写原始字节，不交给消息转换器。</li>
     * </ul>
     */
    @GetMapping("/get-session")
    public Mono<Void> getSession(ServerWebExchange exchange) {
        var out = exchange.getResponse();
        out.setStatusCode(org.springframework.http.HttpStatus.OK);
        out.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        Optional<AccountStore.Profile> who = who(exchange);
        String json;
        if (who.isEmpty()) {
            json = "null";
        } else {
            AccountStore.Profile p = who.get();
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("id", "s_" + Integer.toHexString(p.slug().hashCode()));
            session.put("token", tokenOf(exchange));
            session.put("userId", "u_" + p.slug());
            session.put("expiresAt", Instant.now().plusSeconds(86400L * 180).toString());
            session.put("createdAt", p.createdAt());
            session.put("updatedAt", p.lastSeenAt());
            session.put("ipAddress", null);
            session.put("userAgent", null);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("session", session);
            body.put("user", userOf(p));
            json = toJson(body);
        }
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return out.writeWith(Mono.just(out.bufferFactory().wrap(bytes)));
    }

    /** 极小的 JSON 序列化口（只为上面那一个响应；用项目里统一的 Jackson 3）。 */
    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (RuntimeException e) {
            throw new IllegalStateException("序列化会话失败", e);
        }
    }

    private static final tools.jackson.databind.json.JsonMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    /** 退出：只清 cookie，不动存档。 */
    @PostMapping("/sign-out")
    public Mono<ResponseEntity<Map<String, Object>>> signOut() {
        return Mono.just(ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expiredCookie().toString())
                .body(Map.of("success", true)));
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    private static Map<String, Object> userOf(AccountStore.Profile p) {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", "u_" + p.slug());
        user.put("email", p.email());
        user.put("emailVerified", true);   // 不验证 ⇒ 直接算已验证，否则前端可能又拦一道
        user.put("name", p.email());
        user.put("createdAt", p.createdAt());
        user.put("updatedAt", p.lastSeenAt());
        return user;
    }

    private static String newToken(String slug) {
        return slug + "." + UUID.randomUUID().toString().replace("-", "");
    }

    private static String tokenOf(ServerWebExchange exchange) {
        var cookie = exchange.getRequest().getCookies().getFirst(SESSION_COOKIE);
        return cookie == null ? "" : cookie.getValue();
    }

    /** 当前请求属于哪个账号：token 的 `<slug>.` 前缀必须对应一个存在的账号。 */
    private Optional<AccountStore.Profile> who(ServerWebExchange exchange) {
        String token = tokenOf(exchange);
        int dot = token.indexOf('.');
        if (dot <= 0) {
            return Optional.empty();
        }
        return store.profile(token.substring(0, dot));
    }

    /** 清 cookie 用：同名、值空、立即过期。 */
    static org.springframework.http.ResponseCookie expiredCookie() {
        return org.springframework.http.ResponseCookie.from(SESSION_COOKIE, "")
                .path("/").httpOnly(true).sameSite("Lax")
                .maxAge(java.time.Duration.ZERO)
                .build();
    }

    /** 会话 cookie：HttpOnly + Lax，路径 `/`。 */
    static org.springframework.http.ResponseCookie sessionCookie(String token) {
        return org.springframework.http.ResponseCookie.from(SESSION_COOKIE, token)
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(java.time.Duration.ofDays(180))
                .build();
    }
}
