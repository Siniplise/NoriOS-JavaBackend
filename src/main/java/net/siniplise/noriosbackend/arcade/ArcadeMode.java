package net.siniplise.noriosbackend.arcade;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * arcade 由谁应答：我们自己，还是转发给上游 exe。
 *
 * <h2>三种模式（{@code -Dnori.arcade.local} 或环境变量 {@code NORI_ARCADE_LOCAL}）</h2>
 * <table border="1">
 *   <tr><th>值</th><th>行为</th><th>用途</th></tr>
 *   <tr><td>{@code on}</td><td>强制本地实现</td><td>确认要脱离 exe 时</td></tr>
 *   <tr><td>{@code off}</td><td>强制转发上游</td><td>要拿上游的完整玩法时</td></tr>
 *   <tr><td>不设（默认）</td><td><b>自动探测</b>：上游能连就转发，连不上就本地</td><td>日常</td></tr>
 * </table>
 *
 * <h2>★ 为什么要"自动"（2026-11-15 的教训）</h2>
 * 最初只有 on/off，默认 off。结果：
 * <ul>
 *   <li>4174 没开时，页面永远停在 logo 转圈（`ws-ticket` / `entry-status` 502），
 *       而日志里只有 `reconnect_scheduled`，看不出原因；</li>
 *   <li>更糟的是"开关没生效"这件事本身很难发现 —— IDEA 有 4 个运行配置，
 *       改了其中一个、跑的却是另一个，日志里也不会说"你没传参数"。</li>
 * </ul>
 * 让人去记住"必须加这个参数"是不现实的（我自己就漏过一次）。
 * 所以默认改成**探测**：能不能连上游这件事，机器比人清楚。
 *
 * <h2>为什么用 TCP 连接探测而不是 HTTP</h2>
 * 只要端口有东西在听，就说明 exe 活着。HTTP 探测要多等一个有超时的请求，
 * 而且 exe 的某些路径可能故意不回（比如需要登录态）。
 * TCP 连得通 + 显式失败，判据简单、不会因为业务路径变化而误判。
 *
 * <h2>探测失败的代价</h2>
 * 启动时多等最多 {@link #PROBE_TIMEOUT_MS} 毫秒。本机 localhost 实测 < 5ms。
 * 这个代价换来"永不因为忘传参数而卡死"，很划算。
 */
@Component
public class ArcadeMode {

    private static final Logger log = LoggerFactory.getLogger(ArcadeMode.class);

    /** 探测超时。本机 localhost 正常 < 5ms；给 800ms 足够容忍慢一刻的进程启动。 */
    private static final int PROBE_TIMEOUT_MS = 800;

    private final boolean local;

    /** 决策依据，日志里要打出来（否则"为什么走了这条路"又要靠猜）。 */
    private final String reason;

    public ArcadeMode(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        String raw = System.getProperty("nori.arcade.local",
                System.getenv().getOrDefault("NORI_ARCADE_LOCAL", "")).trim();

        if ("on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw) || "1".equals(raw)) {
            this.local = true;
            this.reason = "显式指定 on";
        } else if ("off".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw)
                || "0".equals(raw)) {
            this.local = false;
            this.reason = "显式指定 off";
        } else {
            // 自动：上游连得上就交给它（能打完整局），连不上就我们自己扛
            String upstream = upstreamOf(configProvider);
            boolean reachable = isReachable(upstream);
            this.local = !reachable;
            this.reason = reachable
                    ? "自动探测：上游 " + upstream + " 在线"
                    : "自动探测：上游 " + upstream + " 连不上";
        }

        log.info("arcade: {}（{}）{}", local ? "本地实现" : "转发上游", reason,
                local ? "；要强制转发加 -Dnori.arcade.local=off" : "；要强制本地加 -Dnori.arcade.local=on");
    }

    /** true = 我们自己应答；false = 转发给上游 exe。 */
    public boolean isLocal() {
        return local;
    }

    /** 判定依据（管理端/测试用）。 */
    public String reason() {
        return reason;
    }

    private static String upstreamOf(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        try {
            ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
            if (loaded != null && loaded.config() != null
                    && loaded.config().upstreams() != null) {
                String url = loaded.config().upstreams().gameExe();
                if (url != null && !url.isBlank()) {
                    return url;
                }
            }
        } catch (RuntimeException e) {
            log.debug("arcade: 读不到上游配置，按连不上处理: {}", e.toString());
        }
        return null;
    }

    /** 只探"端口有人在听"，不发业务请求。 */
    static boolean isReachable(String upstreamUrl) {
        if (upstreamUrl == null || upstreamUrl.isBlank()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(upstreamUrl);
        } catch (RuntimeException e) {
            return false;
        }
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null) {
            return false;
        }
        if (port < 0) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), PROBE_TIMEOUT_MS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
