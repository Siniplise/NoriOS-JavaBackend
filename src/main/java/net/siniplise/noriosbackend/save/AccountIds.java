package net.siniplise.noriosbackend.save;

import java.util.Locale;
import java.util.UUID;

/**
 * 账号标识的生成与判定。
 *
 * <h2>为什么单独一个类</h2>
 * {@code newUuid()} 与 {@code isUuid()} 会被 {@link AccountStore}、{@link AccountMigrator}、
 * {@link AccountManifest} 三处用到。散在各个类里写一遍正则，就会出现"这里认 32 位、那里认带横线"
 * 的漂移——一旦漂移，迁移会把自己刚建的目录当成老目录再搬一次。
 *
 * <h2>为什么是 32 位无横线</h2>
 * <ul>
 *   <li>与旧的 {@code memoryId} 同形 ⇒ 迁移时老记忆目录名**可以直接当 uuid 用**，不用改名；</li>
 *   <li>全是 {@code 0-9a-f} ⇒ 不会碰到 Windows 非法字符，也不受文件系统大小写不敏感影响；</li>
 *   <li>128 位随机 ⇒ 不可能撞车，原来那套 {@code slugOf} + {@code shortHash} 撞车逻辑整块删掉。</li>
 * </ul>
 */
public final class AccountIds {

    /** uuid 的字符串长度（32 位无横线十六进制）。 */
    public static final int LENGTH = 32;

    private AccountIds() {
    }

    /** 新账号 id。 */
    public static String newUuid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 是不是一个合法的账号 id。
     *
     * <p>只认**小写** 32 位十六进制。大写也判为不合法是有意的：如果允许大小写混用，
     * 在大小写不敏感的文件系统上（Windows / macOS）`ABC` 与 `abc` 会指向同一个目录，
     * 而 manifest 里会认为是两个人。
     */
    public static boolean isUuid(String s) {
        if (s == null || s.length() != LENGTH) {
            return false;
        }
        for (int i = 0; i < LENGTH; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /** 邮件规范化（去空白 + 小写）。manifest 的键统一用它，避免 `A@B.co` 与 `a@b.co` 两条。 */
    public static String normalizeEmail(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
    }
}
