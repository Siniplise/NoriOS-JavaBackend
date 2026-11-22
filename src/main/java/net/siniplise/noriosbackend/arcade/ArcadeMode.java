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
 * <h2>两个开关，两层优先级</h2>
 * <ol>
 *   <li>{@code -Dnori.arcade.local} / {@code NORI_ARCADE_LOCAL}（既有，最高优先）：
 *       {@code on|true|1} 强制本地，{@code off|false|0} 强制转发。</li>
 *   <li>没设上面那个时，才看 {@code -Dnori.arcade.probe} / {@code NORI_ARCADE_PROBE}：
 *       要不要探上游。</li>
 * </ol>
 * <table border="1">
 *   <tr><th>probe 值</th><th>行为</th><th>用途</th></tr>
 *   <tr><td>{@code off}（默认）</td><td>不探测，直接本地</td><td>4174 已停（当前日常）</td></tr>
 *   <tr><td>{@code auto}</td><td>TCP 探测 {@code upstreams.gameExe}：通就转发，不通就本地</td>
 *       <td>过渡期，两边都可能起时</td></tr>
 *   <tr><td>{@code on}</td><td>探测且要求通；不通 = 配置错误，启动失败并点名“4174 未就绪”</td>
 *       <td>回归验证反代路径</td></tr>
 * </table>
 *
 * <h2>★ 为什么默认 off（2026-11-22 的第二次修正）</h2>
 * 2026-11-15 把默认改成“自动探测”，是为了修“忘传参数 ⇒ 页面永远停在 logo 转圈”；
 * 那之后 4174 实际已经不随服务启动，于是每次启动都白等一轮探测，
 * 日志还只说“连不上”，分不清这是<b>预期</b>还是<b>配置错了</b>。
 * 所以把“探不探”显式化：默认 {@code off} 直接本地，想保留旧行为就 {@code auto}。
 * 旧开关 {@code nori.arcade.local} 的语义一字未改，仍然可以越过这里强制选边。
 *
 * <h2>为什么用 TCP 连接探测而不是 HTTP</h2>
 * 只要端口有东西在听，就说明 exe 活着。HTTP 探测要多等一个有超时的请求，
 * 而且 exe 的某些路径可能故意不回（比如需要登录态）。
 * TCP 连得通 + 显式失败，判据简单、不会因为业务路径变化而误判。
 *
 * <h2>探测失败的代价</h2>
 * {@code auto} 下最多多等 {@link #PROBE_TIMEOUT_MS} 毫秒（本机 localhost 实测 &lt; 5ms）；
 * {@code on} 下不把失败吞掉，而是让启动失败——这正是“配置错误要立刻看见”的意思。
 */
@Component
public class ArcadeMode {

    private static final Logger log = LoggerFactory.getLogger(ArcadeMode.class);

    /** TCP 探测超时。本机 localhost 正常 &lt; 5ms；300ms 足够容忍刚起的进程，又不拖启动。 */
    private static final int PROBE_TIMEOUT_MS = 300;

    /** 探测开关取值。默认 {@code off}：不探、直接本地。 */
    private enum Probe {
        OFF,
        AUTO,
        ON
    }

    private final boolean local;

    /** 决策依据，日志里要打出来（否则“为什么走了这条路”又要靠猜）。 */
    private final String reason;

    public ArcadeMode(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        // ① 既有开关优先：显式 on/off 直接定生死，不再看探测开关。
        String localRaw = readSwitch("nori.arcade.local", "NORI_ARCADE_LOCAL");

        Probe probe = null;
        boolean decidedLocal;
        String decidedReason;

        if (isOn(localRaw)) {
            decidedLocal = true;
            decidedReason = "显式指定 on（NORI_ARCADE_LOCAL）";
        } else if (isOff(localRaw)) {
            decidedLocal = false;
            decidedReason = "显式指定 off（NORI_ARCADE_LOCAL）";
        } else {
            // ② 没有显式选边：由探测开关决定“本地还是先问上游”。
            probe = parseProbe(readSwitch("nori.arcade.probe", "NORI_ARCADE_PROBE"));

            if (probe == Probe.OFF) {
                // 不探测。默认路径：4174 本来就没起，没必要每次启动都白等一轮。
                decidedLocal = true;
                decidedReason = "未探测上游（NORI_ARCADE_PROBE=off）";
            } else {
                String upstream = upstreamOf(configProvider);
                String target = describe(upstream);
                long startedAt = System.nanoTime();
                boolean reachable = isReachable(upstream);
                long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

                if (reachable) {
                    decidedLocal = false;
                    decidedReason = (probe == Probe.ON ? "NORI_ARCADE_PROBE=on：" : "自动探测：")
                            + "上游 " + target + " 在线（TCP " + PROBE_TIMEOUT_MS + "ms，耗时 "
                            + elapsedMs + "ms）";
                } else if (probe == Probe.ON) {
                    // on 的语义是“必须能转发”：探不通就是配置错误，别静默退回本地。
                    throw new IllegalStateException("arcade: 4174 未就绪 —— NORI_ARCADE_PROBE=on"
                            + " 要求上游可用，但 " + target + " 连不上（TCP " + PROBE_TIMEOUT_MS
                            + "ms 内无应答，耗时 " + elapsedMs + "ms）。"
                            + "请先启动 4174，或把 NORI_ARCADE_PROBE 改成 auto/off。");
                } else {
                    decidedLocal = true;
                    decidedReason = "自动探测：上游 " + target + " 连不上（TCP "
                            + PROBE_TIMEOUT_MS + "ms，耗时 " + elapsedMs + "ms）";
                }
            }
        }

        this.local = decidedLocal;
        this.reason = decidedReason;

        if (probe == Probe.OFF) {
            // 这一行是“4174 本来就没起”的显式声明：运维不用再猜为什么进了本地模式。
            log.info("arcade: 未探测上游，按本地实现启动（NORI_ARCADE_PROBE=off）");
        } else {
            log.info("arcade: {}（{}）{}", local ? "本地实现" : "转发上游", reason,
                    local ? "；要强制转发加 -Dnori.arcade.local=off"
                            : "；要强制本地加 -Dnori.arcade.local=on");
        }
    }

    /** true = 我们自己应答；false = 转发给上游 exe。 */
    public boolean isLocal() {
        return local;
    }

    /** 判定依据（管理端/测试用）。 */
    public String reason() {
        return reason;
    }

    /** 系统属性优先，其次环境变量；都没有就是空串（与既有 nori.arcade.local 的读法一致）。 */
    private static String readSwitch(String property, String env) {
        String raw = System.getProperty(property);
        if (raw == null) {
            raw = System.getenv(env);
        }
        return raw == null ? "" : raw.trim();
    }

    private static boolean isOn(String raw) {
        return "on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw) || "1".equals(raw);
    }

    private static boolean isOff(String raw) {
        return "off".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw) || "0".equals(raw);
    }

    /** 认不出的值按默认 off 处理，但要吼一声（静默生效不了比报错更难查）。 */
    private static Probe parseProbe(String raw) {
        if (raw.isEmpty() || "off".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw)
                || "0".equals(raw)) {
            return Probe.OFF;
        }
        if ("auto".equalsIgnoreCase(raw)) {
            return Probe.AUTO;
        }
        if ("on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw) || "1".equals(raw)) {
            return Probe.ON;
        }
        log.warn("arcade: 无法识别 NORI_ARCADE_PROBE={}（可选 on|off|auto），按默认 off 处理", raw);
        return Probe.OFF;
    }

    private static String describe(String upstreamUrl) {
        return upstreamUrl == null || upstreamUrl.isBlank()
                ? "(upstreams.gameExe 未配置)" : upstreamUrl;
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

    /** 只探“端口有人在听”，不发业务请求。 */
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
