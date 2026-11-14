package net.siniplise.noriosbackend.mod;

import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * mod 在加载期能用的东西。
 *
 * <p>刻意只给"注册"能力，不给"读取运行时状态"的能力：
 * 后者的时机（什么时候调度、哪个线程）mod 作者不可能知道，
 * 给了就会有人拿它去抢跑，最后变成只有某个 mod 能工作的局面。
 * 真要读状态，走 HTTP 端点（自己注册一个）。
 */
public interface ModContext {

    /** 本 mod 的 id，日志里用它定位问题。 */
    String modId();

    /** 这个 mod 的 jar 所在目录（自带资源从这里找）。 */
    Path originDir();

    /**
     * 注册一个卡带实现。
     *
     * @return {@code false} 表示 id 已被别的 mod（或内置）占用，本次注册被忽略
     */
    boolean registerCartridge(CartridgePlugin cartridge);

    /**
     * 注册"该谁动"的判定策略，按卡带 id 覆盖内置。
     *
     * <p>为什么单独拆出来：这是最容易出错、也最常需要改的一处
     * （今天卡死的几个根因全都落在这条判定链上）。让它可以被替换，
     * 意味着修判定不必改编译主程序。
     *
     * @return {@code false} 表示已被占用
     */
    boolean registerTurnPolicy(String cartridgeId, TurnPolicy policy);

    /**
     * 声明本 mod 自带的前端资源目录。
     *
     * <p>挂到 `/_mods/{modId}/` 下，由 {@code LocalStaticHandler} 发出去。
     * 只允许放在这个前缀里 —— 不能占用 `/assets/` 之类的位置，
     * 否则两个 mod 会互相覆盖文件。
     */
    void serveStaticFrom(Path dir);

    /** 是否已有同名注册（给 mod 作者做幂等用）。 */
    boolean hasCartridge(String cartridgeId);

    /** 已注册的卡带 id（只读快照）。 */
    List<String> cartridges();
}
