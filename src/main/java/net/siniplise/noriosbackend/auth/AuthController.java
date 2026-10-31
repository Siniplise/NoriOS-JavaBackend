package net.siniplise.noriosbackend.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import net.siniplise.noriosbackend.save.AccountStore;
import net.siniplise.noriosbackend.save.SaveGame;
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
 * 邮件登录（**不验证**：输邮件就进）。
 *
 * <h2>语义</h2>
 * <ul>
 *   <li>第一次用某个邮件登录 ⇒ **自动开户**（没有注册流程）；</li>
 *   <li>同一封邮件再来 ⇒ 回到同一个账号，看到自己那份存档；</li>
 *   <li>登录只决定"你是谁"，不碰存档内容 —— 存档由 {@code /api/saves/*} 显式存/读。</li>
 * </ul>
 *
 * <h2>为什么不做密码</h2>
 * 用户明确要求"不用验证，输邮件就能进，只要求是 {@code ****@****.****}"。
 * 官方那个登录页是"账号 + 密码"（{@code login.accountLabel} / {@code passwordLabel}），
 * 这里**只保留账号那一栏**，视觉沿用官方 gate 的样式（见 {@code static/login.html}）。
 *
 * <p>⚠ 这意味着"知道邮件就能进别人的档"。在单机本地场景下这是可接受的取舍；
 * 一旦要联网部署，这套必须换成真正的凭据校验。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AccountStore store;

    public AuthController(AccountStore store) {
        this.store = store;
    }

    /** 登录请求。 */
    public record LoginRequest(String email) {
    }

    /** 账号视图（给页面用，不含任何内部路径）。 */
    public record AccountView(String email, String createdAt, String lastSeenAt, SaveView save) {
    }

    /** 存档摘要。 */
    public record SaveView(boolean exists, String savedAt, String phase, int facts) {
    }

    /**
     * 登录 / 开户。
     *
     * @return 成功时种 cookie；格式不对返回 400 且**不建目录**（避免垃圾账号）
     */
    @PostMapping("/login")
    public Mono<ResponseEntity<Map<String, Object>>> login(@RequestBody(required = false) LoginRequest body) {
        String raw = body == null ? null : body.email();
        if (!AccountAuth.validEmail(raw)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", "邮箱格式不对，需要形如 name@example.com");
            return Mono.just(ResponseEntity.badRequest().body(err));
        }
        String email = AccountAuth.normalize(raw);
        AccountStore.Profile profile = store.ensure(email);
        SaveGame save = store.save(profile.slug()).orElse(null);

        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("ok", true);
        ok.put("account", view(profile, save));
        log.info("auth: 登录 {}（slug={}，存档={}）", email, profile.slug(), save != null);
        return Mono.just(ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, AccountAuth.cookie(profile.slug()).toString())
                .body(ok));
    }

    /** 登出：清 cookie。**不动存档**。 */
    @PostMapping("/logout")
    public Mono<ResponseEntity<Map<String, Object>>> logout() {
        return Mono.just(ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, AccountAuth.clearCookie().toString())
                .body(Map.of("ok", true)));
    }

    /** 当前登录的是谁（页面加载时先问这个决定要不要跳登录页）。 */
    @GetMapping("/me")
    public Mono<ResponseEntity<Map<String, Object>>> me(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(ResponseEntity.status(401)
                    .body(Map.of("ok", false, "error", "未登录")));
        }
        AccountStore.Profile p = who.get();
        SaveGame save = store.save(p.slug()).orElse(null);
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("ok", true);
        ok.put("account", view(p, save));
        return Mono.just(ResponseEntity.ok(ok));
    }

    private static AccountView view(AccountStore.Profile p, SaveGame save) {
        return new AccountView(p.email(), p.createdAt(), p.lastSeenAt(),
                new SaveView(save != null,
                        save == null ? null : save.savedAt(),
                        save == null ? null : save.session().phase(),
                        save == null ? 0 : save.session().facts().size()));
    }
}
