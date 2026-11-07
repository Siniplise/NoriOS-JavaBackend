package net.siniplise.noriosbackend.auth;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import net.siniplise.noriosbackend.save.AccountStore;
import org.springframework.http.ResponseCookie;
import org.springframework.web.server.ServerWebExchange;

/**
 * 登录态的读写（一个 cookie 而已，但它决定了"你现在是谁"）。
 *
 * <h2>为什么 cookie 里存 uuid 而不是邮件</h2>
 * cookie 会出现在日志、抓包、浏览器开发者工具里。存 uuid 完全不暴露邮件地址；
 * 真要邮件就从 {@link AccountStore#profile} 反查（那也是唯一可信来源）。
 *
 * <h2>为什么没有 token / 签名</h2>
 * 这是**单机单用户**的本地后端，"登录"解决的是"这份存档是谁的"，
 * 不是"防住互联网上的攻击者"。给人加签名校验只会让本地调试变麻烦，
 * 顺手伪造也无法越过同机同用户的边界。真要联网部署时这套必须重做——
 * 这条限制写在这里，免得以后有人以为它安全。
 */
public final class AccountAuth {

    /** 登录态 cookie 名。 */
    public static final String COOKIE = "nori_account";

    /**
     * 邮件格式：{@code ****@****.****} —— 四段都非空。
     *
     * <p>故意**宽松**：只要 local 非空、域名至少两段、TLD ≥ 2 个字符。
     * 不做 DNS/MX 校验（也不做存在性校验）——用户明确要求"不用验证，输邮件就能进"。
     * 挡住的只是"明显不是邮件"的输入（没有 @、没有点、空白），
     * 否则一个手滑就会建出一堆垃圾账号目录。
     */
    private static final Pattern EMAIL =
            Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9\\-]+(\\.[A-Za-z0-9\\-]+)*\\.[A-Za-z]{2,}$");

    private AccountAuth() {
    }

    /** 输入是不是一个"看起来像邮件"的东西。 */
    public static boolean validEmail(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.strip();
        return s.length() <= 254 && EMAIL.matcher(s).matches();
    }

    /** 规范化：去空白 + 小写（同一封邮件的大小写变体必须落到同一个账号）。 */
    public static String normalize(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 当前请求是谁；没登录 / 账号已被归档时返回 empty。
     *
     * <p><b>两个 cookie 都要认</b>，顺序是"先认官方那个"：
     * <ol>
     *   <li>{@code better-auth.session_token} —— 官方「接入 AlephPro」页登录后种的就是它，
     *       格式 {@code <uuid>.<随机>}；</li>
     *   <li>{@code nori_account} —— 我们早期自建登录页用的（已下线），留着兼容旧标签页。</li>
     * </ol>
     * 只认一个的后果很具体：登录进去了，但 {@code /api/saves} 一直 401
     * —— 因为那边读的是另一个 cookie。
     */
    public static Optional<AccountStore.Profile> who(ServerWebExchange exchange, AccountStore store) {
        var official = exchange.getRequest().getCookies()
                .getFirst(AlephProAuthController.SESSION_COOKIE);
        if (official != null && official.getValue() != null) {
            String token = official.getValue();
            int dot = token.indexOf('.');
            if (dot > 0) {
                var found = store.profile(token.substring(0, dot));
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        var legacy = exchange.getRequest().getCookies().getFirst(COOKIE);
        if (legacy == null || legacy.getValue() == null || legacy.getValue().isBlank()) {
            return Optional.empty();
        }
        return store.profile(legacy.getValue());
    }

    /** 登录成功后要种下的 cookie（值就是 uuid）。 */
    public static ResponseCookie cookie(String uuid) {
        return ResponseCookie.from(COOKIE, uuid)
                .path("/")
                // HttpOnly：注入脚本只做 DOM/WS，不需要读它；JS 读不到就少一条被误用的路
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(java.time.Duration.ofDays(180))
                .build();
    }

    /** 登出（清 cookie）。 */
    public static ResponseCookie clearCookie() {
        return ResponseCookie.from(COOKIE, "")
                .path("/").httpOnly(true).sameSite("Lax").maxAge(0).build();
    }
}
