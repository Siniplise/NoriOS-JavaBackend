package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 管理页提示词服务：白名单、读取、保存前备份、大小限制、路径不越界。 */
class AdminPromptServiceTest {

    @TempDir
    Path dir;

    private final AdminPromptService service = new AdminPromptService();

    private Path publicDir() {
        return dir.resolve("prompts").resolve("public");
    }

    @Test
    @DisplayName("列表只列白名单文件，只有人格原文与标准记忆标记为生效中")
    void filesListsWhitelistAndMarksActiveOnes() throws Exception {
        Files.createDirectories(publicDir());
        Files.writeString(publicDir().resolve("personality_prompt.md"), "人格", StandardCharsets.UTF_8);
        Files.writeString(publicDir().resolve("game.md"), "规则", StandardCharsets.UTF_8);

        List<AdminPromptService.PromptInfo> files = service.files(dir);

        assertThat(files).extracting(AdminPromptService.PromptInfo::name)
                .containsExactly("personality_prompt.md", "standard_memory.md", "game.md",
                        "world.md", "world_lore_spoiler.md");
        assertThat(files).filteredOn(AdminPromptService.PromptInfo::active)
                .extracting(AdminPromptService.PromptInfo::name)
                .containsExactly("personality_prompt.md", "standard_memory.md");
        assertThat(files).filteredOn(AdminPromptService.PromptInfo::exists)
                .extracting(AdminPromptService.PromptInfo::name)
                .containsExactly("personality_prompt.md", "game.md");
    }

    @Test
    @DisplayName("保存先把旧文件备份成 .before-admin-prompt-*，再原子替换；列表随之为新内容")
    void saveBacksUpOldContentThenReplaces() throws Exception {
        Files.createDirectories(publicDir());
        Path target = publicDir().resolve("standard_memory.md");
        Files.writeString(target, "旧记忆", StandardCharsets.UTF_8);

        AdminPromptService.SaveResult saved = service.save(dir, "standard_memory.md", "新记忆");
        String actual = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(actual).isEqualTo("新记忆");
        assertThat(saved.backup()).isNotNull();
        Path backup = Path.of(saved.backup());
        assertThat(backup.getParent()).isEqualTo(publicDir());
        assertThat(backup.getFileName().toString()).startsWith("standard_memory.md.before-admin-prompt-");
        assertThat(Files.readString(backup, StandardCharsets.UTF_8)).isEqualTo("旧记忆");
        assertThat(saved.info().bytes()).isEqualTo("新记忆".getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("首次保存（文件还不存在）不产生备份，并建好目录")
    void saveCreatesMissingFileWithoutBackup() throws Exception {
        AdminPromptService.SaveResult saved = service.save(dir, "personality_prompt.md", "人格");
        assertThat(saved.backup()).isNull();
        assertThat(Files.readString(publicDir().resolve("personality_prompt.md"), StandardCharsets.UTF_8))
                .isEqualTo("人格");
    }

    @Test
    @DisplayName("未知文件名、路径穿越与超过 2MB 的内容都被拒绝")
    void rejectsUnknownTraversalAndOversized() throws Exception {
        Files.createDirectories(publicDir());
        assertThatThrownBy(() -> service.read(dir, "nope.md")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.save(dir, "../evil.md", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.save(dir, "world.md", "x".repeat((int) AdminPromptService.MAX_BYTES + 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("上限");
        assertThat(Files.exists(dir.resolve("prompts").resolve("evil.md"))).isFalse();
    }

    @Test
    @DisplayName("连续两次保存：两份备份都保留，同名时间戳不互相覆盖")
    void backToBackSavesKeepBothBackups() throws Exception {
        Files.createDirectories(publicDir());
        Path target = publicDir().resolve("standard_memory.md");
        Files.writeString(target, "第一版", StandardCharsets.UTF_8);

        AdminPromptService.SaveResult first = service.save(dir, "standard_memory.md", "第二版");
        AdminPromptService.SaveResult second = service.save(dir, "standard_memory.md", "第三版");

        assertThat(first.backup()).isNotNull();
        assertThat(second.backup()).isNotNull().isNotEqualTo(first.backup());
        assertThat(Files.readString(Path.of(first.backup()), StandardCharsets.UTF_8)).isEqualTo("第一版");
        assertThat(Files.readString(Path.of(second.backup()), StandardCharsets.UTF_8)).isEqualTo("第二版");
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("第三版");
    }
}
