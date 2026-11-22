package net.siniplise.noriosbackend.persona.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import net.siniplise.noriosbackend.persona.PromptFixtures;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 标准记忆的清洗与加载。
 *
 * <h2>清洗规则不是"格式化"，是"别让她读到不该读的东西"</h2>
 * {@code >} 开头的行是写给维护者的（"这里只写她从第一分钟就知道的事"），
 * 混进去她会当成自己的记忆；{@code ## 【关于自己】} 这类标题去掉 {@code #} 但保留文字，
 * 否则条目失去归属、变成一堆没头没尾的碎片。
 *
 * <h2>为什么"内容没变就不写"要测</h2>
 * 这个函数每轮都被调；每次都写会每轮触发一次 state 变更与一次落盘
 * （500ms 合并窗口被持续刷新，state 文件在对话中一直重写，也会让外部 diff 变噪）。
 */
class StandardMemoryTest {

    @Test
    @DisplayName("cleanBody：丢维护者说明行与一级标题，二~六级标题去标记留文字，空行压成一个")
    void cleanBodyDropsNoise() {
        String raw = "\uFEFF# Nori 的记忆\n"
                + "\n"
                + "> 这份文件只写她从第一分钟就知道的事。\n"
                + "> 不要写剧情。\n"
                + "\n"
                + "## 【你本来就记得的事 · 关于自己】\n"
                + "- 你叫 Nori。\n"
                + "- 你住在蓝色数字空间。\n"
                + "\n"
                + "\n"
                + "### 【喜欢的东西】\n"
                + "- 喜欢水母。\n";

        String body = StandardMemory.cleanBody(raw);

        assertThat(body).isEqualTo(
                "【你本来就记得的事 · 关于自己】\n"
                        + "- 你叫 Nori。\n"
                        + "- 你住在蓝色数字空间。\n\n"
                        + "【喜欢的东西】\n"
                        + "- 喜欢水母。");
        assertThat(body).doesNotContain(">").doesNotContain("# ").doesNotContain("这份文件只写");
    }

    @Test
    @DisplayName("cleanBody：空输入与全噪声输入都返回空串（调用方据此跳过写 notes）")
    void cleanBodyEmpty() {
        assertThat(StandardMemory.cleanBody("")).isEmpty();
        assertThat(StandardMemory.cleanBody(null)).isEmpty();
        assertThat(StandardMemory.cleanBody("> 只有说明\n# 只有标题")).isEmpty();
    }

    @Test
    @DisplayName("standardFileFor：默认一份底座；legacy 按 act 分片，未映射落回通用文件")
    void standardFileForPaths() {
        Path dir = Path.of("/persona");
        StandardMemory modern = new StandardMemory(dir, false);
        assertThat(modern.standardFileFor(0))
                .isEqualTo(dir.resolve("prompts").resolve("public").resolve("standard_memory.md"));
        // 默认路径下 act 是无关变量：切幕不改文件
        assertThat(modern.standardFileFor(11)).isEqualTo(modern.standardFileFor(0));

        StandardMemory legacy = new StandardMemory(dir, true);
        assertThat(legacy.standardFileFor(1).getFileName().toString())
                .isEqualTo("nori_standard_memory_game_edition_v1.md");
        assertThat(legacy.standardFileFor(4).getFileName().toString())
                .isEqualTo("nori_standard_memory_game_edition_v2.md");
        assertThat(legacy.standardFileFor(3).getFileName().toString())
                .isEqualTo("nori_standard_memory.md");
    }

    @Test
    @DisplayName("load：读到正文就写进 notes，返回写入后的长度")
    void loadWritesNotes(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("prompts").resolve("public").resolve("standard_memory.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "# 标题\n## 【关于自己】\n- 你叫 Nori。\n", StandardCharsets.UTF_8);

        StandardMemory sm = new StandardMemory(dir, false);
        PersonaState s = PromptFixtures.emptyState();
        int len = sm.load(s);

        assertThat(s.notes()).isEqualTo("【关于自己】\n- 你叫 Nori。");
        assertThat(len).isEqualTo(s.notes().length());
    }

    @Test
    @DisplayName("load：文件缺失时保留原 notes 并返回原长度（不让标准记忆缺失打断这一轮）")
    void loadKeepsNotesWhenFileMissing(@TempDir Path dir) {
        PersonaState s = PromptFixtures.emptyState();
        s.setNotes("原来的记忆");

        int len = new StandardMemory(dir, false).load(s);

        assertThat(s.notes()).isEqualTo("原来的记忆");
        assertThat(len).isEqualTo("原来的记忆".length());
    }

    @Test
    @DisplayName("load(act)：显式 act 覆盖 state.act，且不改变 state 里的 act 本身")
    void loadWithExplicitAct(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("nori_standard_memory_game_edition_v1.md"),
                "- 第一幕的记忆\n", StandardCharsets.UTF_8);
        PersonaState s = PromptFixtures.emptyState();
        s.setAct(0);

        int len = new StandardMemory(dir, true).load(s, 1);

        assertThat(s.notes()).isEqualTo("- 第一幕的记忆");
        assertThat(len).isPositive();
        assertThat(s.act()).isZero();
    }

    @Test
    @DisplayName("load：正文相同也不重复写（同值 setNotes 不产生可观察变化，但长度必须一致）")
    void loadIsStable(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("prompts").resolve("public").resolve("standard_memory.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "## 【关于自己】\n- 你叫 Nori。", StandardCharsets.UTF_8);
        StandardMemory sm = new StandardMemory(dir, false);
        PersonaState s = PromptFixtures.emptyState();

        int first = sm.load(s);
        String after = s.notes();
        int second = sm.load(s);

        assertThat(second).isEqualTo(first);
        assertThat(s.notes()).isEqualTo(after);
    }
}
