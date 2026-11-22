package net.siniplise.noriosbackend.persona.prompt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 标准记忆的读取与清洗（{@code n_llm.js:260-318}）。
 *
 * <h2>"标准记忆"是什么</h2>
 * 它是 Nori **从第一分钟就成立**的那部分记忆（她是谁、喜欢什么、这个世界的基本规则），
 * 由人写成 markdown，每轮拼进 prompt 的 {@code notes} 槽。
 * 它<b>不随剧情推进</b> —— 剧情带来的新记忆走 fact 增量（{@code beat.memory}）+ 记忆卡，
 * 这条边界是 2026-10-07 定的（源注释：切 act 的价值已由 fact 增量承担）。
 * 所以默认路径下 {@code act} 是无关变量，一份 {@code standard_memory.md} 用到底。
 *
 * <h2>清洗规则为什么长这样</h2>
 * 原文是给人看的 markdown，直接塞进 prompt 会带来两种噪声：
 * <ul>
 *   <li>{@code > 说明行}是写给维护者的话（"这里只写她从第一分钟就知道的事"），
 *       她会当成自己的记忆读进去 —— 必须丢；</li>
 *   <li>二级及以下标题（{@code ## 【关于自己】}）承载**分类**，整行丢掉会让条目失去归属，
 *       所以她读到一堆没有归属的碎条目。⇒ 去 {@code #} 标记、留标题文字。</li>
 * </ul>
 * 一级标题（{@code # Nori 的记忆}）是文档标题，不是给她的，直接丢。
 *
 * <h2>回滚开关</h2>
 * {@code NORI_STANDARD_SRC=legacy} 时回到"按 act 切 6 份"的老行为。
 * 这是对照/回滚用的旁路，不是默认路径 —— 默认永远一份底座。
 */
public final class StandardMemory {

    private static final Logger log = LoggerFactory.getLogger(StandardMemory.class);

    /** 默认（脱离态）文件名，位于 {@code prompts/public/} 下。 */
    public static final String PUBLIC_FILE = "standard_memory.md";

    /** legacy 通用回退文件（未映射的 act 用它）。 */
    public static final String LEGACY_FALLBACK = "nori_standard_memory.md";

    /** legacy 的 act → 文件名映射（源里 4/7/10/11 暂沿用 v2，材料待补）。 */
    private static final Map<Integer, String> LEGACY_FILES = Map.of(
            1, "nori_standard_memory_game_edition_v1.md",
            2, "nori_standard_memory_game_edition_v2.md",
            4, "nori_standard_memory_game_edition_v2.md",
            7, "nori_standard_memory_game_edition_v2.md",
            10, "nori_standard_memory_game_edition_v2.md",
            11, "nori_standard_memory_game_edition_v2.md");

    private final Path personaDir;
    private final boolean legacy;

    /**
     * @param personaDir Node 侧 {@code persona/} 目录（legacy 分片就放在它根下）
     * @param legacy     是否走 {@code NORI_STANDARD_SRC=legacy} 旁路
     */
    public StandardMemory(Path personaDir, boolean legacy) {
        this.personaDir = personaDir;
        this.legacy = legacy;
    }

    /** 按环境变量决定 legacy 与否（{@code NORI_STANDARD_SRC}）。 */
    public static StandardMemory fromEnv(Path personaDir) {
        String raw = System.getenv("NORI_STANDARD_SRC");
        boolean legacy = raw != null && "legacy".equals(raw.trim().toLowerCase(Locale.ROOT));
        return new StandardMemory(personaDir, legacy);
    }

    /** act 对应的标准记忆文件（{@code standardFileFor}）。 */
    public Path standardFileFor(int act) {
        if (!legacy) {
            return personaDir.resolve("prompts").resolve("public").resolve(PUBLIC_FILE);
        }
        if (act != 0) {
            String name = LEGACY_FILES.get(act);
            if (name != null) {
                return personaDir.resolve(name);
            }
        }
        return personaDir.resolve(LEGACY_FALLBACK);
    }

    /** 用 state 自己的 {@code act} 重新加载（{@code loadStandard()} 不传参的语义）。 */
    public int load(PersonaState state) {
        return load(state, null);
    }

    /**
     * 读标准记忆进 {@code state.notes}，返回写入后 {@code notes} 的长度。
     *
     * <p>三段行为照抄源实现：</p>
     * <ul>
     *   <li>{@code act == null} ⇒ 用 state 里的 {@code act}；显式传值 ⇒ 用传进来的（{@code /act} 端点）；</li>
     *   <li>文件内容与现有 {@code notes} 相同 ⇒ **不写**（避免每轮触发一次 state 变更和一次落盘）；</li>
     *   <li>读文件失败 ⇒ 只记日志、保留原 {@code notes}，返回原长度 —— 标准记忆缺失不该让这一轮崩掉。</li>
     * </ul>
     */
    public int load(PersonaState state, Integer act) {
        int useAct = act == null ? state.act() : act;
        Path file = standardFileFor(useAct);
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            String body = cleanBody(raw);
            String current = state.notes();
            if (!body.isEmpty() && !body.equals(current)) {
                state.setNotes(body);
                log.info("standard memory loaded act={} {} {} chars",
                        useAct == 0 ? "-" : useAct, file.getFileName(), body.length());
            } else if (!body.isEmpty()) {
                log.debug("standard memory unchanged act={} {} chars", useAct == 0 ? "-" : useAct, body.length());
            }
            return state.notes().length();
        } catch (IOException e) {
            log.warn("standard memory missing: {} (act={})", e.getMessage(), useAct == 0 ? "-" : useAct);
            return state.notes().length();
        }
    }

    /**
     * markdown → 给她的正文（{@code n_llm.js:310-313} 的纯函数部分）。
     *
     * <p>顺序不能调换：先按行过滤（说明行、一级标题），再对剩下每行去二~六级标题标记，
     * 最后才压空行。先压空行会让"只含 {@code >} 的段落"残留空段。</p>
     */
    public static String cleanBody(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
        t = t.trim();
        StringBuilder out = new StringBuilder(t.length());
        for (String line : t.split("\r?\n")) {
            if (line.matches("^\\s*>.*") || line.matches("^#\\s.*")) {
                continue; // 维护者说明 / 文档标题
            }
            out.append(line.replaceFirst("^#{2,6}\\s+", "")).append('\n');
        }
        String joined = out.toString().replaceAll("\\n{3,}", "\n\n");
        return joined.trim();
    }

    /** 便于测试与诊断：当前会读的那个文件。 */
    public Path currentFile(PersonaState state) {
        return standardFileFor(state.act());
    }

    /** 读文件列表（诊断用，不含内容）。 */
    public List<Path> candidates() {
        return List.of(standardFileFor(0));
    }
}
