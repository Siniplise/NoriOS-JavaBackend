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
 * token = {@code <uuid>.<随机>}，校验时只看 uuid 对应的账号目录还在不在。
 * 前缀从 slug 换成 uuid 之后，**旧 cookie 一律失效**（需重新登录一次，输邮箱即可）。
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
    private final net.siniplise.noriosbackend.app.SessionRuntime session;

    public AlephProAuthController(AccountStore store,
                                  org.springframework.beans.factory.ObjectProvider<
                                          net.siniplise.noriosbackend.app.SessionRuntime> sessionProvider) {
        this.store = store;
        // 单机单会话：拿不到就算了（纯排障/单测场景不该因为没会话起不来）
        this.session = sessionProvider.getIfAvailable();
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
        // 单活动账号：进程里已经有别的账号在玩时，第二个账号的登录直接拒绝（409）。
        // 先按邮箱找旧账户再判断，避免“被拒绝的登录”在 data/accounts 里留下空壳账号。
        if (session != null) {
            String active = session.activeAccount();
            if (active != null && !store.profileByEmail(email)
                    .map(p -> p.uuid().equals(active)).orElse(false)) {
                return Mono.just(ResponseEntity.status(409).body(Map.of(
                        "code", "ACCOUNT_IN_USE",
                        "message", "已有账户正在使用，请先退出该账户")));
            }
        }
        AccountStore.Profile profile = store.ensure(email);
        String token = newToken(profile.uuid());
        // 告诉会话"现在为谁服务" —— 自动存档据此决定写进哪个账号目录。
        // 没有这一步，存档永远是空的，管理页的「备份/删除」就一直是灰的。
        if (session != null) {
            // 有档就读档、没档就开新局 —— 不再用当前会话的世界覆盖这个账号的旧档。
            try {
                session.openWorld(profile.uuid()).get(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof IllegalStateException) {
                    // 并发登录（两次 sign-in 撞在一起）：openWorld 的账号锁抛出来的
                    return Mono.just(ResponseEntity.status(409).body(Map.of(
                            "code", "ACCOUNT_IN_USE",
                            "message", "已有账户正在使用，请先退出该账户")));
                }
                log.warn("auth: 登录读档/开世界失败（继续按当前世界）: {}", e.toString());
            }
            // 新账号没有档时补一份，免得管理页的备份/删除一直是灰的
            if (store.save(profile.uuid()).isEmpty()) {
                session.autosaveNow("登录").exceptionally(e -> {
                    log.warn("auth: 登录后立即存档失败（不影响登录）: {}", e.toString());
                    return null;
                });
            }
        }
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
        // 别的账号在玩时，这张 cookie 不再算“已登录”：否则 A 的浏览器会显示成已登录，
        // 并触发 openWorld 去顶 B 的世界（单活动账号语义）。
        boolean otherActive = session != null && session.activeAccount() != null
                && who.map(p -> !p.uuid().equals(session.activeAccount())).orElse(false);
        if (who.isEmpty() || otherActive) {
            json = "null";
        } else {
            AccountStore.Profile p = who.get();
            // ★ 这是**每次页面加载都会调**的接口 ⇒ 它才是"这个进程现在为谁服务"的可靠来源。
            //   只在 sign-in 里写 activeAccount 是不够的：重启后端后 cookie 还有效，
            //   但进程不知道是谁 ⇒ 自动存档永远不触发 ⇒ 管理页一直是"无存档"。
            if (session != null && !p.uuid().equals(session.activeAccount())) {
                // 有档读档、没档开新局；这一步以前只写 activeAccount，导致切换账号后世界还是上一个人的。
                session.openWorld(p.uuid()).exceptionally(e -> null);
                // 老账号（自动存档上线之前建的）也顺手补一份，免得备份/删除永远是灰的
                if (store.save(p.uuid()).isEmpty()) {
                    session.autosaveNow("识别到已有登录").exceptionally(e -> null);
                }
            }
            Map<String, Object> sessionObj = new LinkedHashMap<>();
            sessionObj.put("id", "s_" + Integer.toHexString(p.uuid().hashCode()));
            sessionObj.put("token", tokenOf(exchange));
            sessionObj.put("userId", "u_" + p.uuid());
            sessionObj.put("expiresAt", Instant.now().plusSeconds(86400L * 180).toString());
            sessionObj.put("createdAt", p.createdAt());
            sessionObj.put("updatedAt", p.lastSeenAt());
            sessionObj.put("ipAddress", null);
            sessionObj.put("userAgent", null);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("session", sessionObj);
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
    public Mono<ResponseEntity<Map<String, Object>>> signOut(ServerWebExchange exchange) {
        // 登出后不再为任何人自动存档（否则下一个登录的人会拿到上一个人的进度）
        // 只有「这个 cookie 对应的账号正是当前活动账号」才关世界：
        // 否则 B 的浏览器登出会把 A 的世界关掉（单活动账号语义）。
        if (session != null && who(exchange)
                .map(p -> p.uuid().equals(session.activeAccount())).orElse(false)) {
            // 清掉当前账号并把世界重置成空局（存档留在磁盘上）
            session.closeWorld().exceptionally(e -> null);
        }
        return Mono.just(ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expiredCookie().toString())
                .body(Map.of("success", true)));
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    private static Map<String, Object> userOf(AccountStore.Profile p) {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", "u_" + p.uuid());
        user.put("email", p.email());
        user.put("emailVerified", true);   // 不验证 ⇒ 直接算已验证，否则前端可能又拦一道
        user.put("name", p.email());
        user.put("createdAt", p.createdAt());
        user.put("updatedAt", p.lastSeenAt());
        return user;
    }

    private static String newToken(String uuid) {
        return uuid + "." + UUID.randomUUID().toString().replace("-", "");
    }

    private static String tokenOf(ServerWebExchange exchange) {
        var cookie = exchange.getRequest().getCookies().getFirst(SESSION_COOKIE);
        return cookie == null ? "" : cookie.getValue();
    }

    /** 当前请求属于哪个账号：token 的 `<uuid>.` 前缀必须对应一个存在的账号目录。 */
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
