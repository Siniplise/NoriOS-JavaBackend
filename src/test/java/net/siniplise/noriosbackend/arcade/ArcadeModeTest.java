package net.siniplise.noriosbackend.arcade;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 上游可达性探测。
 *
 * <h2>为什么这条值得单独测</h2>
 * 「自动探测」现在**是默认路径**（2026-11-15 起）。它判错的后果不是"慢一点"，
 * 而是直接回到最初那个坑：
 * <pre>
 *   探测说"上游可用" → 走转发 → 4174 其实没起 → ws-ticket 502
 *   → 页面永远停在 logo 转圈，日志只有 reconnect_scheduled
 * </pre>
 * 所以两个方向都要钉：真有人在听 ⇒ true；没人听 ⇒ false。
 *
 * <p>不用 mock：起一个真实的 {@link ServerSocket} 占用端口再关掉。
 * 这是这条逻辑唯一需要验证的东西，真连接比 mock 可信。
 */
class ArcadeModeTest {

    @Test
    @DisplayName("★ 端口有人监听 ⇒ 判定可达（走转发）")
    void reachableWhenPortOpen() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            assertThat(ArcadeMode.isReachable("http://127.0.0.1:" + port))
                    .as("有人在听就是可达").isTrue();
        }
    }

    @Test
    @DisplayName("★★ 端口没人监听 ⇒ 判定不可达（走本地）—— 这是最容易判错的方向")
    void unreachableWhenPortClosed() throws Exception {
        int port;
        try (ServerSocket tmp = new ServerSocket(0)) {
            port = tmp.getLocalPort();
        } // 关掉，端口随即空出来
        assertThat(ArcadeMode.isReachable("http://127.0.0.1:" + port))
                .as("关掉的端口必须判不可达，否则 4174 没起时又会 502")
                .isFalse();
    }

    @Test
    @DisplayName("配置缺失/非法 ⇒ 判不可达，不抛（宁可自己扛）")
    void badInputIsUnreachable() {
        assertThat(ArcadeMode.isReachable(null)).isFalse();
        assertThat(ArcadeMode.isReachable("")).isFalse();
        assertThat(ArcadeMode.isReachable("   ")).isFalse();
        // 非法 URI 不能把启动弄崩
        assertThat(ArcadeMode.isReachable("http://[::bad")).isFalse();
        assertThat(ArcadeMode.isReachable("not-a-url")).isFalse();
    }

    @Test
    @DisplayName("缺端口时按 scheme 补默认端口（不给 host 就判不可达）")
    void defaultPortByScheme() {
        // 只验证"不会抛"，不断言具体可达性（依赖外网不可靠）
        assertThat(ArcadeMode.isReachable("http://")).isFalse();
        assertThat(ArcadeMode.isReachable("https://")).isFalse();
    }

    @Test
    @DisplayName("探测不会卡住：目标不可达时也在超时内返回")
    void doesNotHang() {
        long t0 = System.nanoTime();
        // 127.0.0.1 上大概率没这个端口（1 号端口需要 root 且通常无服务）
        ArcadeMode.isReachable("http://127.0.0.1:1");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms)
                .as("探测必须快速返回（启动路径上不能拖）")
                .isLessThan(3000);
    }
}
