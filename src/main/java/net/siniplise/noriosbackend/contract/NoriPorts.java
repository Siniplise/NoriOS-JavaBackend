package net.siniplise.noriosbackend.contract;

/**
 * 端口表（出厂默认值 + 已知占用表）。
 *
 * <h2>端口由来</h2>
 * <ul>
 *   <li>4183 Java 入口（默认）：旧 Node 栈占着 4173 时换的空档，沿用至今。</li>
 *   <li>4184 管理端默认端口。</li>
 *   <li>4180 冻结探针上报口，前端脚本里写死，别占。</li>
 *   <li>4199 清档入口，前端脚本注释里写死，别占。</li>
 * </ul>
 * 旧 Node 时代的 4173 反代、4174 游戏本体、8880 TTS 桥、25503 人格服务都已退役（2026-12-25），
 * 不再有对应常量。
 *
 * <h2>配置来源（重要）</h2>
 * 这里只是「出厂默认值 + 已知占用表」，用来给 {@code resources/config/nori-backend.json}
 * 和测试对齐。<b>实际生效的端口不从这里读</b>：唯一事实来源是
 * {@link net.siniplise.noriosbackend.config.NoriConfig#ports()}，由
 * {@link net.siniplise.noriosbackend.config.ConfigLoader} 合并「外部 JSON + 环境变量」后得到。
 * 两处各自解析会让「改了配置却不生效」，属于必须避免的重复。
 */
public final class NoriPorts {

    /** Java 入口默认端口。 */
    public static final int GAME_DEFAULT = 4183;

    /** 管理端默认端口（存档 / 记忆 / 人格 / TTS / 端口映射），前端不感知。 */
    public static final int ADMIN_DEFAULT = 4184;

    /** 冻结探针上报口，前端脚本里写死，别占。 */
    public static final int FREEZE_PROBE = 4180;

    /** 清档入口，前端脚本注释里写死，别占。 */
    public static final int FRESH_START = 4199;

    private NoriPorts() {
        throw new AssertionError("no instances");
    }
}
