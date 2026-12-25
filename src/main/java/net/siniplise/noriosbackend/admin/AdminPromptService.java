package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 管理页提示词编辑器：列出 prompts/public 下受管的提示词文件、读取、保存（保存前备份）。
 *
 * <p>只认白名单里的文件名，不接受任意路径；保存走 tmp + 原子替换，旧文件先复制成
 * {@code <文件名>.before-admin-prompt-<时间戳>}（就放在同目录）。
 */
public class AdminPromptService {

    /** 单个提示词文件上限，防止把整个上下文撑爆。 */
    public static final long MAX_BYTES = 2L * 1024 * 1024;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final DateTimeFormatter MODIFIED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    /** 受管提示词文件规格；active = 当前 Java 的提示词拼装是否真的加载它。 */
    public record Spec(String name, String role, boolean active, String note) {}

    /** 白名单：顺序即界面上的展示顺序。 */
    private static final List<Spec> SPECS = List.of(
            new Spec("personality_prompt.md", "人格原文", true, "每轮拼进 system（PromptBuilder.PERSONA_NEW）"),
            new Spec("standard_memory.md", "标准记忆", true, "清洗后写进当前账号 notes（【你本来就记得的事】）"),
            new Spec("game.md", "游戏规则", false, "当前 Java 提示词拼装未加载此文件，保存不影响对话"),
            new Spec("world.md", "世界观", false, "当前 Java 提示词拼装未加载此文件，保存不影响对话"),
            new Spec("world_lore_spoiler.md", "世界观（剧透）", false, "当前 Java 提示词拼装未加载此文件，保存不影响对话"));

    public record PromptInfo(String name, String role, boolean active, String note, boolean exists,
                             long bytes, String modifiedAt) {}

    public record ReadResult(PromptInfo info, String content) {}

    public record SaveResult(PromptInfo info, String backup, long bytes) {}

    public List<PromptInfo> files(Path personaDir) {
        List<PromptInfo> out = new ArrayList<>();
        for (Spec spec : SPECS) {
            Path file = fileOf(personaDir, spec.name());
            out.add(infoOf(spec, file));
        }
        return out;
    }

    public ReadResult read(Path personaDir, String name) throws IOException {
        Spec spec = specOf(name);
        Path file = fileOf(personaDir, spec.name());
        if (!Files.isRegularFile(file)) {
            throw new java.nio.file.NoSuchFileException(file.toString());
        }
        return new ReadResult(infoOf(spec, file), Files.readString(file, StandardCharsets.UTF_8));
    }

    public SaveResult save(Path personaDir, String name, String content) throws IOException {
        Spec spec = specOf(name);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("内容超过上限 " + (MAX_BYTES / 1024) + " KB");
        }
        Path file = fileOf(personaDir, spec.name());
        Files.createDirectories(file.getParent());
        String backup = null;
        if (Files.isRegularFile(file)) {
            // 同一秒内连续保存时不能覆盖上一份备份：时间戳冲突就追加 -2、-3……
            String stamp = LocalDateTime.now().format(STAMP);
            Path bak = file.resolveSibling(file.getFileName() + ".before-admin-prompt-" + stamp);
            for (int seq = 2; Files.exists(bak); seq++) {
                bak = file.resolveSibling(file.getFileName() + ".before-admin-prompt-" + stamp + "-" + seq);
            }
            Files.copy(file, bak, StandardCopyOption.COPY_ATTRIBUTES);
            backup = bak.toString();
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return new SaveResult(infoOf(spec, file), backup, bytes.length);
    }

    private static Spec specOf(String name) {
        for (Spec spec : SPECS) {
            if (spec.name().equals(name)) {
                return spec;
            }
        }
        throw new IllegalArgumentException("未知的提示词文件：" + name);
    }

    private static Path fileOf(Path personaDir, String name) {
        Path dir = personaDir.resolve("prompts").resolve("public").normalize();
        Path file = dir.resolve(name).normalize();
        if (!file.startsWith(dir)) {
            throw new IllegalArgumentException("非法的提示词文件名：" + name);
        }
        return file;
    }

    private static PromptInfo infoOf(Spec spec, Path file) {
        boolean exists = Files.isRegularFile(file);
        long bytes = 0;
        String modifiedAt = null;
        if (exists) {
            try {
                bytes = Files.size(file);
                modifiedAt = MODIFIED.format(Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()));
            } catch (IOException ignored) {
                // 读不到元信息就按空处理，列表中仍会显示文件存在
            }
        }
        return new PromptInfo(spec.name(), spec.role(), spec.active(), spec.note(), exists, bytes, modifiedAt);
    }
}
