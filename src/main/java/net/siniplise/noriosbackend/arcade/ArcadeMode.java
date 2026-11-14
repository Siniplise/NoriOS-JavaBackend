package net.siniplise.noriosbackend.arcade;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * arcade 是否由我们自己应答（而不是转发给上游 exe）。
 *
 * <h2>为什么做成开关且默认关</h2>
 * 这是"脱离发行包"的**分界线**：
 * <ul>
 *   <li>{@code off}（默认）：一切照旧，全部转发给 4174。行为和改造前完全一致。</li>
 *   <li>{@code on}：`ws-ticket` / `entry-status` / WS 主通道由 {@link LocalArcadeWebSocket} 应答。</li>
 * </ul>
 * 默认关是为了**能一条参数回滚**：本地实现万一某项不对，
 * 加 `-Dnori.arcade.local=off` 重启就回到旧路径，不用改代码、不用回滚 jar。
 *
 * <p>这几天反复踩的教训：任何"接管"都要留一个**秒级可逆**的开关。
 * 静态托管也是这么做的（`paths.staticRoot` 留空即回退）。
 */
@Component
public class ArcadeMode {

    private static final Logger log = LoggerFactory.getLogger(ArcadeMode.class);

    private final boolean local;

    public ArcadeMode() {
        String raw = System.getProperty("nori.arcade.local",
                System.getenv().getOrDefault("NORI_ARCADE_LOCAL", "off"));
        this.local = "on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw)
                || "1".equalsIgnoreCase(raw);
        log.info("arcade: 模式 = {}（{}）", local ? "本地实现" : "转发上游",
                local ? "-Dnori.arcade.local=off 可回退" : "-Dnori.arcade.local=on 可接管");
    }

    /** true = 我们自己应答；false = 转发给上游 exe。 */
    public boolean isLocal() {
        return local;
    }
}
