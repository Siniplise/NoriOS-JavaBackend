package net.siniplise.noriosbackend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * 测试用的"外部数据文件"定位。
 *
 * <h2>为什么需要它</h2>
 * 有一批测试要读**游戏发行包里的真实数据**（世界包 {@code live_world_pack.json}、
 * 台词表 {@code nori_script_lines.json}）。这些文件不在本仓库里，也不能进仓库
 * （它们属于发行包，几 MB，且含剧情内容）。
 *
 * <p>原先三处测试各自写死了一条 Windows 绝对路径
 * （{@code C:/Users/sinip/WorkBuddy/NoriOSNew/...}）。工作区搬到 Arch Linux 之后，
 * 这些路径全都不存在 ⇒ 44 个用例被 {@code Assumptions.assumeTrue} 静默跳过。
 * <b>跳过不报错，看起来像"全绿"，但这 44 个等于没验证过</b>——这是最危险的失败方式。
 *
 * <h2>现在怎么找</h2>
 * 按顺序试，第一个存在的就用：
 * <ol>
 *   <li>系统属性 {@code -Dnori.test.worldPack=...} / {@code -Dnori.test.scriptLines=...}</li>
 *   <li>环境变量 {@code NORI_TEST_WORLD_PACK} / {@code NORI_TEST_SCRIPT_LINES}</li>
 *   <li>仓库内相对位置（把发行包数据拷进工作区时用）</li>
 *   <li>历史上那条 Windows 绝对路径（回到 Windows 上跑时仍然命中）</li>
 *   <li>{@code ~} 下的常见位置（Linux 上手动放一份时用）</li>
 * </ol>
 *
 * <p>找不到就返回 empty，由调用方 {@code assumeTrue} 跳过 —— 并且**跳过时要说清怎么补**，
 * 否则下一个人只会看到"SKIPPED"三个字，不知道该干嘛。
 */
public final class TestFixtures {

    /** 世界包的文件名（发行包 {@code iso/backend/data/} 下）。 */
    private static final String WORLD_PACK_NAME = "live_world_pack.json";

    /** 台词表文件名。 */
    private static final String SCRIPT_LINES_NAME = "nori_script_lines.json";

    private TestFixtures() {
    }

    /** 世界包（{@code live_world_pack.json}）。 */
    public static Optional<Path> worldPack() {
        return find("nori.test.worldPack", "NORI_TEST_WORLD_PACK", WORLD_PACK_NAME);
    }

    /** 台词表（{@code nori_script_lines.json}）。 */
    public static Optional<Path> scriptLines() {
        return find("nori.test.scriptLines", "NORI_TEST_SCRIPT_LINES", SCRIPT_LINES_NAME);
    }

    /**
     * 跳过时用的提示语：把"怎么补"写进去。
     *
     * <p>断言消息会出现在测试报告里，所以这里值得啰嗦一点。
     */
    public static String howToFix(String name) {
        return "本机没有 " + name + "，跳过这组用例。补法二选一：\n"
                + "  ① 把发行包数据放到仓库里：" + Path.of("iso", "backend", "data", name) + "\n"
                + "  ② 或用参数指过去：-Dnori.test.worldPack=/path/to/" + name
                + "（台词表用 -Dnori.test.scriptLines=...）";
    }

    private static Optional<Path> find(String sysProp, String envVar, String fileName) {
        // ① 显式指定优先：这是唯一"确定不含糊"的入口
        Path explicit = firstExisting(sysProp(sysProp), sysEnv(envVar));
        if (explicit != null) {
            return Optional.of(explicit);
        }

        // ② 候选位置：仓库内 → 历史 Windows 路径 → ~ 下常见位置
        for (Path candidate : candidates(fileName)) {
            if (candidate != null && Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static List<Path> candidates(String fileName) {
        String home = System.getProperty("user.home", "");
        return List.of(
                // 把发行包拷进工作区时（推荐做法，路径与仓库相对）
                Path.of("iso", "backend", "data", fileName),
                Path.of("iso", fileName),
                // 历史上那条 Windows 路径：回 Windows 上跑时仍然命中，不用改测试
                Path.of("C:/Users/sinip/WorkBuddy/NoriOSNew/iso/backend/data", fileName),
                Path.of("C:/Users/sinip/WorkBuddy/NoriOSNew", fileName),
                // Linux 上手放一份
                Path.of(home, "WorkBuddy", "NoriOSNew", "iso", "backend", "data", fileName),
                Path.of(home, "WorkBuddy", "NoriOSNew", fileName),
                // 工作区实际布局（2026-11 整理后）：台词表在 90_scratch/txt，
                // 运行时副本在 Cleaned_Space_Current 下。少了这两条，真实台词表的
                // 结构自洽用例会一直 SKIP —— 跳过等于没测。
                Path.of(home, "WorkBuddy", "NoriOSNew", "Cleaned_Space_Current", "90_scratch", "txt", fileName),
                Path.of(home, "WorkBuddy", "NoriOSNew", "Cleaned_Space_Current", "01_runtime", "proxy", "backend", fileName));
    }

    private static Path firstExisting(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                Path p = Path.of(v.trim());
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
        }
        return null;
    }

    private static String sysProp(String key) {
        return System.getProperty(key);
    }

    private static String sysEnv(String key) {
        return System.getenv(key);
    }
}
