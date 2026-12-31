package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 管理端口令/会话/脚本令牌的基础语义，不启 Spring、不引 spring-test。
 */
class AdminAuthServiceTest {

    @Test
    @DisplayName("口令校验：对了才过，空白/大小写/缺口令都拒绝")
    void passwordCheck() {
        AdminAuthService auth = new AdminAuthService(" secret ", null, null);
        assertThat(auth.enabled()).isTrue();
        assertThat(auth.checkPassword("secret")).isTrue();
        assertThat(auth.checkPassword(" secret ")).as("构造时 trim，输入不 trim 就对不上").isFalse();
        assertThat(auth.checkPassword("Secret")).isFalse();
        assertThat(auth.checkPassword("")).isFalse();
        assertThat(auth.checkPassword(null)).isFalse();
    }

    @Test
    @DisplayName("未设口令：默认关闭口令验证（G20 管理页免登录）")
    void missingPasswordDisablesAuth() {
        AdminAuthService auth = new AdminAuthService(null, null, null);
        assertThat(auth.enabled()).isFalse();
        assertThat(auth.checkPassword("")).isFalse();
        assertThat(auth.checkPassword(null)).isFalse();
    }

    @Test
    @DisplayName("显式打开且没设口令：仍生成临时口令，不会空口令放行")
    void explicitlyOnWithoutPasswordGeneratesOne() {
        AdminAuthService auth = new AdminAuthService(null, "on", null);
        assertThat(auth.enabled()).isTrue();
        assertThat(auth.checkPassword("")).isFalse();
        assertThat(auth.checkPassword(null)).isFalse();
    }

    @Test
    @DisplayName("会话：签发后可校验、撤销后失效、乱造的 token 不认")
    void sessionLifecycle() {
        AdminAuthService auth = new AdminAuthService("pw", null, null);
        String token = auth.issueSession();
        assertThat(token).isNotBlank();
        assertThat(auth.validSession(token)).isTrue();
        assertThat(auth.expiresAt(token)).isNotNull();
        assertThat(auth.validSession("not-a-session")).isFalse();
        assertThat(auth.validSession(null)).isFalse();
        auth.revoke(token);
        assertThat(auth.validSession(token)).isFalse();
    }

    @Test
    @DisplayName("脚本令牌：与口令独立，没配置就不认")
    void apiToken() {
        AdminAuthService withToken = new AdminAuthService("pw", null, "tok-123");
        assertThat(withToken.validApiToken("tok-123")).isTrue();
        assertThat(withToken.validApiToken("wrong")).isFalse();
        assertThat(withToken.checkPassword("tok-123")).as("令牌不能当口令用").isFalse();

        AdminAuthService noToken = new AdminAuthService("pw", null, null);
        assertThat(noToken.validApiToken("tok-123")).isFalse();
        assertThat(noToken.validApiToken("")).isFalse();
    }

    @Test
    @DisplayName("显式关闭鉴权：NORI_ADMIN_AUTH=off/false/0 都关闭")
    void disabledMode() {
        for (String mode : new String[]{"off", "false", "0", " OFF "}) {
            AdminAuthService auth = new AdminAuthService("pw", mode, "tok");
            assertThat(auth.enabled()).as("mode=%s", mode).isFalse();
            assertThat(auth.checkPassword("pw")).as("关闭后连口令也不认").isFalse();
            assertThat(auth.validApiToken("tok")).isFalse();
        }
    }
}
