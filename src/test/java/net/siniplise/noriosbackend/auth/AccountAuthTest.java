package net.siniplise.noriosbackend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 邮件格式校验。
 *
 * <p>用户的要求只有一句："输邮件就能进，只要求是 {@code ****@****.****}"。
 * 也就是说 **不做任何存在性验证**，但"明显不是邮件"的输入要挡住——
 * 否则一个手滑就会在 `data/accounts/` 下建出一堆垃圾目录，而且每个都变成一个"账号"。
 */
class AccountAuthTest {

    @Test
    @DisplayName("正常邮件通过")
    void acceptsRealEmails() {
        assertThat(AccountAuth.validEmail("a@b.co")).isTrue();
        assertThat(AccountAuth.validEmail("nori.fan+nori@example.com")).isTrue();
        assertThat(AccountAuth.validEmail("someone@mail.example.co.uk")).isTrue();
        assertThat(AccountAuth.validEmail("  a@b.co  ")).as("前后空白应当被容忍").isTrue();
    }

    @Test
    @DisplayName("★ 四段缺一不可：没 @ / 没点 / 域名或 TLD 为空都要拒")
    void rejectsMalformed() {
        assertThat(AccountAuth.validEmail(null)).isFalse();
        assertThat(AccountAuth.validEmail("")).isFalse();
        assertThat(AccountAuth.validEmail("   ")).isFalse();
        assertThat(AccountAuth.validEmail("nori")).as("没有 @").isFalse();
        assertThat(AccountAuth.validEmail("@b.co")).as("local 为空").isFalse();
        assertThat(AccountAuth.validEmail("a@")).as("域名空").isFalse();
        assertThat(AccountAuth.validEmail("a@b")).as("没有点").isFalse();
        assertThat(AccountAuth.validEmail("a@b.")).as("TLD 空").isFalse();
        assertThat(AccountAuth.validEmail("a@.co")).as("域名段空").isFalse();
        assertThat(AccountAuth.validEmail("a b@c.co")).as("含空格").isFalse();
        assertThat(AccountAuth.validEmail("a@b.c")).as("TLD 只有 1 个字符（****@****.**** 要求 4 段）").isFalse();
    }

    @Test
    @DisplayName("超长邮件拒绝（>254），避免建出病态目录名")
    void rejectsTooLong() {
        String longLocal = "a".repeat(250);
        assertThat(AccountAuth.validEmail(longLocal + "@b.co")).isFalse();
    }

    @Test
    @DisplayName("规范化：去空白 + 全小写（大小写变体必须落到同一个账号）")
    void normalizes() {
        assertThat(AccountAuth.normalize("  Someone@Mail.CO.UK ")).isEqualTo("someone@mail.co.uk");
    }
}
