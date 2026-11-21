package net.siniplise.noriosbackend.arcade.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 战报落盘：每局每回合追加一行 JSON（JSONL），不是拼好的中文。
 *
 * <h2>为什么是 JSONL 而不是 battle.log</h2>
 * Node 版写的是 {@code [ISO] game\ttext}——一行里正文和元数据混在一起，正文还可能带制表符和换行。
 * 事后想统计"她一共猜中几次"，只能再写一遍解析器，而且解析器一旦和拼装处不一致就静默出错。
 *
 * <p>这里一行一个 {@link GameReport#toJson()}，字段是字段，{@code kind}/{@code outcome}
 * 都是可枚举的。要人读就把 {@link GameReport#toPromptText()} 打到应用日志里（这里也打了）。
 *
 * <h2>失败绝不影响对局</h2>
 * 盘满、目录只读、文件被占用——都只 {@code warn}。战报是旁路，不是对局的一部分。
 */
public final class GameReportLog {

    private static final Logger log = LoggerFactory.getLogger(GameReportLog.class);

    /** 默认路径：构建目录内，不会污染工作区，也不会被 git 看见。 */
    public static final String DEFAULT_PATH = "build/arcade-reports/game-report.jsonl";

    private final Path file;
    private final Object lock = new Object();

    private GameReportLog(Path file) {
        this.file = file;
    }

    /**
     * @param spec {@code off} / {@code 0} / {@code no} ⇒ 不落盘；空 ⇒ 默认路径；其余当文件路径
     */
    public static GameReportLog of(String spec) {
        if (spec != null && !spec.isBlank()) {
            String s = spec.trim();
            if ("off".equalsIgnoreCase(s) || "0".equals(s) || "no".equalsIgnoreCase(s)
                    || "false".equalsIgnoreCase(s)) {
                return new GameReportLog(null);
            }
            return new GameReportLog(Path.of(s));
        }
        return new GameReportLog(Path.of(DEFAULT_PATH));
    }

    public boolean enabled() {
        return file != null;
    }

    public Path file() {
        return file;
    }

    /** 追加一条。空战报（没有条目）不写，避免刷一堆空行。 */
    public void append(GameReport report) {
        if (report == null || report.empty()) {
            return;
        }
        log.info("arcade 战报 [{} v{}] {}", report.cartridgeId(), report.headVersion(),
                report.toPromptText());
        if (file == null) {
            return;
        }
        String line = report.toJson().toString() + System.lineSeparator();
        synchronized (lock) {
            try {
                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                        StandardOpenOption.WRITE);
            } catch (IOException e) {
                // 只报一次级别低的警告：战报写不进去是运维问题，不能让玩家看到"对局崩了"
                log.warn("arcade 战报写盘失败（{}）: {}", file, e.toString());
            }
        }
    }
}
