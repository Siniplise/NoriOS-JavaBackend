package net.siniplise.noriosbackend.app;

import java.nio.file.Files;
import java.nio.file.Path;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.chat.ChatGate;
import net.siniplise.noriosbackend.gateway.MediaHub;
import net.siniplise.noriosbackend.persona.PersonaClient;
import net.siniplise.noriosbackend.store.ScriptStateStore;
import net.siniplise.noriosbackend.script.ScriptTable;
import net.siniplise.noriosbackend.tts.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 会话运行时的容器装配。
 *
 * <p>当前是**单会话**（本地单用户，一个游戏窗口）。多会话要改的地方集中在这里：
 * 把单例换成 `Map<sessionId, SessionRuntime>` + 过期回收，其余代码不用动——
 * 所有业务都通过 SessionRuntime 的方法进去，没有全局可变状态。
 */
@Configuration
public class SessionConfig {

    private static final Logger log = LoggerFactory.getLogger(SessionConfig.class);

    /**
     * 台词表：从配置里的 {@code script.linesFile} 读。
     *
     * <p>读不到**不阻断启动**——但在日志里喊一声。理由：台词是内容，用户可能正在改；
     * 让整个后端因为一个 JSON 语法错误起不来，代价太大。空表的表现是「她不主动说话」，
     * 配合这条 WARN 足够定位。
     */
    @Bean
    public ScriptTable scriptTable(ConfigLoader.Loaded loaded) {
        String configured = loaded.config().script().linesFile();
        Path file = Path.of(configured);
        if (!Files.isRegularFile(file)) {
            // ★ 跨平台迁移最常见的坑，值得单独一句话：
            //   `C:/Users/x/...` 在 Windows 上是绝对路径，在 Linux/macOS 上却是**相对路径**
            //   （没有以 / 开头）⇒ Path.of 认为它是相对的 ⇒ 跟工作目录拼在一起，
            //   日志里出现 `.../NoriOS-JavaBackend/C:/Users/...` 这种一看就怪的路径。
            //   只报"文件不存在"会让人去查"是不是文件名写错了"，而真正要改的是盘符。
            if (looksLikeWindowsAbsolute(configured) && !isWindows()) {
                log.warn("script: 台词表路径是 Windows 绝对路径，但当前系统不是 Windows —— "
                        + "它会被当成相对路径拼到工作目录下。请把 config/nori-backend.json 里的 "
                        + "script.linesFile 改成本机绝对路径（或相对仓库根的路径）。原值：{}", configured);
            }
            log.warn("script: 台词表不存在 {}，台词系统以空表运行（不会主动说话）", file.toAbsolutePath());
            return ScriptTable.empty();
        }
        try {
            return ScriptTable.load(file);
        } catch (RuntimeException e) {
            log.error("script: 台词表解析失败 {}，以空表运行: {}", file, e.toString());
            return ScriptTable.empty();
        }
    }

    /** 形如 {@code C:/x} 或 {@code C:\x}（单字母盘符 + 冒号）。 */
    private static boolean looksLikeWindowsAbsolute(String p) {
        return p != null && p.length() >= 3
                && Character.isLetter(p.charAt(0))
                && p.charAt(1) == ':'
                && (p.charAt(2) == '/' || p.charAt(2) == '\\');
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    @Bean
    public ChatGate chatGate(ScriptTable table) {
        return new ChatGate(table);
    }

    /**
     * 世界包：工件通道（{@code manifold.artifacts.*}）与内容层补偿共用同一份索引。
     *
     * <p>以前它只在 {@link #sessionRuntime} 内部 new 一次，WS 拿不到 ——
     * 于是本地模式没有任何工件可发。做成 bean 后两个装配点共享同一份解析结果
     * （12 MB 的包不值得读两遍）。
     *
     * <p>没配 {@code paths.worldPack} 或读失败时返回空包（{@link WorldPack#loaded()} 为 false），
     * 不阻断启动。
     */
    @Bean
    public net.siniplise.noriosbackend.content.WorldPack worldPack(ConfigLoader.Loaded loaded) {
        String packPath = loaded.config().paths().worldPack();
        if (packPath == null || packPath.isBlank()) {
            return new net.siniplise.noriosbackend.content.WorldPack(null);
        }
        return new net.siniplise.noriosbackend.content.WorldPack(java.nio.file.Path.of(packPath));
    }

    @Bean
    public SessionRuntime sessionRuntime(TtsClient tts, MediaHub media, ScriptTable table,
                                         PersonaClient persona, ScriptStateStore scriptStore,
                                         net.siniplise.noriosbackend.persona.PersonaService personaService,
                                         net.siniplise.noriosbackend.gateway.UpstreamChannels upstream,
                                         net.siniplise.noriosbackend.game.GameBrain gameBrain,
                                         ConfigLoader.Loaded loaded,
                                         net.siniplise.noriosbackend.save.AccountStore accounts,
                                         net.siniplise.noriosbackend.save.MemoryStore memories,
                                         net.siniplise.noriosbackend.content.WorldPack pack) {
        // 账户=世界 重设计：台词闸门随账户的 save.json 走（restoreInLoop 恢复、autosave 落盘），
        // 不再读写全局 data/nori-memory.db —— 那个 sqlite 是所有账户共享的，会串档；
        // 启动未登录时也不该把上一个账户的闸门读出来。所以这里传 null（scriptStore 单元测试照旧直接注入）。
        SessionRuntime runtime = new SessionRuntime("main", tts, media, table, persona, null,
                upstream, gameBrain);
        var script = loaded.config().script();
        runtime.configureScript(script.resetOnNewRun(), script.runResetCooldownMs());
        // 自动存档靠它：登录接口写 activeAccount，这里给"往哪写"的能力
        runtime.attachAccounts(accounts);
        runtime.attachMemories(memories);
        // 人格状态按账户 load/unload（登录 → switchAccount；登出 → unload）
        runtime.attachPersonaService(personaService);
        // 内容层：工件失效通知 + 归档卷恢复。世界包没配就等于这两件事不做（不报错）
        if (pack.loaded()) {
            runtime.attachContent(new net.siniplise.noriosbackend.content.ArtifactHooks(pack));
        }
        return runtime;
    }
}
