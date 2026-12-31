package net.siniplise.noriosbackend.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 管理页口令与登录会话。
 *
 * <p>口令来源：环境变量 {@code NORI_ADMIN_PASSWORD}。没设时**随机生成一条并写进日志**
 * （每次重启都变），不会静默放开；确实要在本机免口令使用时显式设置
 * {@code NORI_ADMIN_AUTH=off}。脚本通道可另设 {@code NORI_ADMIN_API_TOKEN}，
 * 用 {@code X-Admin-Token} 头访问 {@code /api/admin/**}。
 *
 * <p>会话只存内存（重启即失效），cookie 为 HttpOnly + SameSite=Strict，TTL 12 小时。
 */
@Component
public class AdminAuthService {

    public static final String COOKIE = "nori_admin_session";
    public static final String API_TOKEN_HEADER = "X-Admin-Token";
    public static final Duration TTL = Duration.ofHours(12);

    private static final Logger log = LoggerFactory.getLogger(AdminAuthService.class);

    private final boolean enabled;
    private final String password;
    private final String apiToken;
    private final Map<String, Instant> sessions = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AdminAuthService(Environment env) {
        this(env.getProperty("NORI_ADMIN_PASSWORD"), env.getProperty("NORI_ADMIN_AUTH"),
                env.getProperty("NORI_ADMIN_API_TOKEN"));
    }

    /**
     * 测试与显式构造用。
     *
     * <p>2026-12-31（G20）：口令验证默认关闭——没设 {@code NORI_ADMIN_PASSWORD} 也没有显式打开
     * （{@code NORI_ADMIN_AUTH=on/password}）时直接放行，管理页无需登录。想启用就设口令，
     * 或设 {@code NORI_ADMIN_AUTH=on}（此时没口令会随机生成一条写日志）。{@code off} 永远强制关闭。
     */
    public AdminAuthService(String password, String authMode, String apiToken) {
        String mode = authMode == null ? "" : authMode.trim();
        String p = trimToNull(password);
        boolean explicitlyOff = mode.equalsIgnoreCase("off") || mode.equalsIgnoreCase("false") || mode.equals("0");
        boolean explicitlyOn = mode.equalsIgnoreCase("on") || mode.equalsIgnoreCase("true") || mode.equals("1")
                || mode.equalsIgnoreCase("password");
        this.enabled = !explicitlyOff && (p != null || explicitlyOn);
        if (this.enabled && p == null) {
            p = randomPassword();
            log.warn("admin: 未设置 NORI_ADMIN_PASSWORD，本次启动生成临时管理口令：{}（重启会变；设置环境变量可固定）", p);
        }
        this.password = p;
        this.apiToken = trimToNull(apiToken);
        if (this.enabled && this.apiToken != null) {
            log.info("admin: 已启用脚本通道（{}）", API_TOKEN_HEADER);
        }
        if (!this.enabled) {
            log.warn("admin: 管理页口令验证已关闭（未设置 NORI_ADMIN_PASSWORD 或 NORI_ADMIN_AUTH=off），管理接口未鉴权（仅限本机使用，别暴露到外网）");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean checkPassword(String input) {
        if (!enabled || password == null || input == null) {
            return false;
        }
        return constantTimeEquals(password, input);
    }

    public boolean validApiToken(String token) {
        if (!enabled || apiToken == null || token == null) {
            return false;
        }
        return constantTimeEquals(apiToken, token);
    }

    /** 新建会话，返回 cookie 值。 */
    public String issueSession() {
        String token = randomToken();
        sessions.entrySet().removeIf(e -> e.getValue().isBefore(Instant.now()));
        sessions.put(token, Instant.now().plus(TTL));
        return token;
    }

    public boolean validSession(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        Instant expiresAt = sessions.get(token);
        if (expiresAt == null) {
            return false;
        }
        if (expiresAt.isBefore(Instant.now())) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    public Instant expiresAt(String token) {
        return token == null ? null : sessions.get(token);
    }

    public void revoke(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomPassword() {
        byte[] bytes = new byte[9];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
