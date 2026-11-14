package net.siniplise.noriosbackend.mod;

import java.util.List;

/**
 * NoriForge 的 mod 入口。
 *
 * <h2>这个东西为什么存在</h2>
 * 现阶段卡带逻辑是**硬编码**在 `GameDriverService` 里的：
 * <pre>
 *   if ("chess".equals(cart))      ...
 *   if ("cakeduel".equals(cart))   ...
 *   if ("codenames".equals(cart))  ...
 *   if ("pictionary".equals(cart)) ...
 * </pre>
 * 加一个新玩法就要改驱动核心、重新编译、重新回归全量 —— 这正是"扩展性不够"的具体形态。
 *
 * <p>所以先留一个**明确的接缝**：第三方（含将来的 NoriForge）把自己的 jar 丢进
 * `mods/` 目录，实现这个接口，就能注册新卡带、新剧情、新端点，
 * 不需要碰我们的源码。
 *
 * <h2>★ 设计上刻意克制</h2>
 * <ul>
 *   <li><b>接口只放"必须由外部提供"的东西</b>，不预埋我们猜得到但用不上的钩子。
 *       多一个空方法就多一份要长期兼容的负担。</li>
 *   <li><b>版本显式</b>：{@link #apiVersion()} 不匹配就**拒绝加载并说明原因**，
 *       而不是让一个半兼容的 mod 在运行期搞出难查的错。宁可启动时吵一句。</li>
 *   <li><b>加载失败不影响主程序</b>：一个 mod 写坏了，NoriOS 照常跑，
 *       只在日志和 `/api/admin/mods` 里报出来（见 {@link ModRegistry}）。</li>
 * </ul>
 *
 * <h2>一个 mod 能做什么</h2>
 * 在 {@link #onLoad(ModContext)} 里可以：
 * <ul>
 *   <li>{@link ModContext#registerCartridge} —— 加一个新卡带（新玩法）</li>
 *   <li>{@link ModContext#registerTurnPolicy} —— 改"该谁动"的判定（覆盖内置）</li>
 *   <li>{@link ModContext#staticRoot} —— 声明自带前端资源，由静态托管按前缀发出去</li>
 * </ul>
 *
 * <h2>它现在还不能做什么（诚实记录）</h2>
 * 内置的四个卡带仍走硬编码分支，尚未迁移到这个接口上。
 * 也就是说：**新卡带可以纯靠 mod 加进来，但改内置卡带的行为还不行**。
 * 迁移是后续独立的一步（每迁移一个都要用 golden 帧验等价）。
 */
public interface NoriMod {

    /** 本接口的版本。外部 mod 声明兼容哪个版本；不匹配会被拒绝加载。 */
    String API_VERSION = "1";

    /** 唯一 id，建议 `作者.名字`（如 `nori.forge.demo`）。同名只保留先加载的那个。 */
    String id();

    /** 给人看的名字。 */
    default String name() {
        return id();
    }

    default String version() {
        return "0.0.0";
    }

    /** 本 mod 是按哪个 API 版本写的。默认当前版本。 */
    default String apiVersion() {
        return API_VERSION;
    }

    /**
     * 加载时调用一次。抛异常 ⇒ 本 mod 被标记为失败，其余照常。
     *
     * <p>不要在这里启动线程或读大文件：它跑在启动路径上，慢会拖慢整个服务起来。
     */
    default void onLoad(ModContext context) {
    }

    /** 可选的加载顺序（小的先加载）。默认 0。 */
    default int order() {
        return 0;
    }

    /** 依赖的其他 mod id。缺失时本 mod 不加载（避免宁猜着跑）。 */
    default List<String> requiresMods() {
        return List.of();
    }
}
