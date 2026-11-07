package net.siniplise.noriosbackend.save;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 账号 = 一个邮件地址 = 一份存档。
 *
 * <h2>为什么按账号分目录，而不是给槽位加个 owner 字段</h2>
 * 槽位是"同一个人的几个进度"。而这里一个邮件就是**一个人**：他进来只能看到自己的那一份。
 * 分目录之后，"删账号的存档"就是删自己目录里的文件，不会误删别人的；
 * 归档也是整个目录挪走，不需要在同一个文件里做标记位。
 *
 * <pre>
 * data/accounts/
 *   &lt;slug&gt;/
 *     profile.json            {email, slug, createdAt, lastSeenAt}   ← 唯一记录真实邮件的地方
 *     save.json               SaveGame（structure 与槽位存档同一个版本号体系）
 *     save.bak.json           上一次写入前的自动备份（覆盖式，只留一份）
 *     backups/save-&lt;ts&gt;.json  手工"备份"出的快照（可多份）
 * </pre>
 *
 * <h2>目录名为什么不是邮件</h2>
 * 邮件里有 `@`、`+`、大小写，还要考虑 Windows 不允许的字符与大小写不敏感的文件系统
 * （`A@b.co` 与 `a@b.co` 会撞到同一个目录）。所以目录名用**规整化的 slug**，
 * 真实邮件只写在 `profile.json` 里；撞车时给 slug 补一段哈希后缀。
 *
 * <h2>写盘纪律</h2>
 * 与槽位存档一致：**tmp + ATOMIC_MOVE**，覆盖前先留 `save.bak.json`。
 * 半个 JSON 的存档比没有存档更糟——读的时候才发现。
 */
@Component
public class AccountStore {

    private static final Logger log = LoggerFactory.getLogger(AccountStore.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private static final String PROFILE = "profile.json";
    private static final String SAVE = "save.json";
    private static final String SAVE_BAK = "save.bak.json";
    private static final String BACKUPS = "backups";
    /** 归档区：与账号目录同级（{@code data/accounts} ⇒ {@code data/_bak/accounts}）。 */
    private static final String ARCHIVE_DIR = "_bak";

    private final Path root;

    @org.springframework.beans.factory.annotation.Autowired
    public AccountStore(ObjectProvider<ConfigLoader.Loaded> configProvider) {
        this(Path.of(configProvider.getIfAvailable(ConfigLoader::load).config().save().dir())
                .resolveSibling("accounts"));
    }

    public AccountStore(Path root) {
        this.root = root;
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("建不了账号目录: " + root, e);
        }
        log.info("save: 账号目录 {}", root.toAbsolutePath());
    }

    /**
     * 账号档案。{@code email} 是唯一可信的原始邮件（目录名只是 slug）。
     *
     * <p>{@code memoryId} 是**记忆的身份证**：记忆快照存在 {@code data/memory/<memoryId>/}。
     * 为什么不直接拿 slug 当记忆目录名：slug 会变（换邮箱、改名），
     * 而记忆要能跟着人走；一个账号将来挂多个周目时，也要能有多份记忆。
     * 老档案没有这个字段（JSON 里缺）⇒ 读到 null 时由 {@link AccountStore#ensure} 补一个。
     */
    public record Profile(String email, String slug, String createdAt, String lastSeenAt,
                          String memoryId) {

        Profile touch() {
            return new Profile(email, slug, createdAt, Instant.now().toString(), memoryId);
        }

        /** 缺 memoryId 时补一个新的（幂等：有就原样返回）。 */
        Profile withMemoryId(String id) {
            return new Profile(email, slug, createdAt, lastSeenAt,
                    (memoryId == null || memoryId.isBlank()) ? id : memoryId);
        }
    }

    /** 列表要给管理页看的东西。 */
    public record AccountInfo(String email, String slug, String createdAt, String lastSeenAt,
                              boolean hasSave, String savedAt, String phase, int facts,
                              long bytes, int backups) {
    }

    /** 一次操作的结果（给页面直接显示）。 */
    public record OpOk(boolean ok, String message, Object extra) {
        public static OpOk fail(String message) {
            return new OpOk(false, message, null);
        }
    }

    // ── 账号 ───────────────────────────────────────────────────────────────

    /**
     * 确保账号存在，并刷新 lastSeenAt。
     *
     * <p>**不存在就创建**：这是"输邮件就能进"的直接后果——
     * 没有注册流程，第一次登录即开户。
     */
    public Profile ensure(String email) {
        String normalized = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        String slug = slugOf(normalized);
        Path dir = root.resolve(slug);
        Optional<Profile> existing = profile(slug);
        if (existing.isPresent()) {
            // 撞车保护：slug 相同但邮件不同（`A@b` 与 `a@b` 之外的极端情况）⇒ 换一个带哈希的目录
            if (!existing.get().email().equalsIgnoreCase(normalized)) {
                slug = slug + "-" + shortHash(normalized);
                dir = root.resolve(slug);
                existing = profile(slug);
            }
            if (existing.isPresent()) {
                Profile touched = existing.get().touch();
                if (touched.memoryId() == null || touched.memoryId().isBlank()) {
                    // 老档案（自动存档/记忆 uuid 之前建的）在这里补齐，保证每个账号都有记忆目录名
                    touched = touched.withMemoryId(newMemoryId());
                    log.info("save: 账号 {} 补建 memoryId={}", touched.email(), touched.memoryId());
                }
                writeJson(dir.resolve(PROFILE), touched);
                return touched;
            }
        }
        Profile created = new Profile(normalized, slug, Instant.now().toString(),
                Instant.now().toString(), newMemoryId());
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("建不了账号目录: " + dir, e);
        }
        writeJson(dir.resolve(PROFILE), created);
        log.info("save: 新账号 {} → {}", normalized, dir.getFileName());
        return created;
    }

    public Optional<Profile> profile(String slug) {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        Path f = root.resolve(slug).resolve(PROFILE);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            Profile p = MAPPER.readValue(Files.readString(f, StandardCharsets.UTF_8), Profile.class);
            return (p == null || p.email() == null) ? Optional.empty() : Optional.of(p);
        } catch (IOException | JacksonException e) {
            log.warn("save: 读账号档案失败 {}: {}", f, e.toString());
            return Optional.empty();
        }
    }

    /** 所有账号（按最近活动倒序，管理页直接用）。 */
    public List<AccountInfo> list() {
        List<AccountInfo> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                String slug = dir.getFileName().toString();
                Profile p = profile(slug).orElse(null);
                if (p == null) {
                    return;   // 没有 profile 的目录不是账号（可能是手工放进来的东西）
                }
                Optional<SaveGame> game = save(slug);
                long bytes = 0;
                try {
                    Path f = dir.resolve(SAVE);
                    if (Files.isRegularFile(f)) {
                        bytes = Files.size(f);
                    }
                } catch (IOException ignored) {
                    bytes = 0;
                }
                out.add(new AccountInfo(p.email(), slug, p.createdAt(), p.lastSeenAt(),
                        game.isPresent(),
                        game.map(SaveGame::savedAt).orElse(null),
                        game.map(g -> g.session().phase()).orElse(null),
                        game.map(g -> g.session().facts().size()).orElse(0),
                        bytes, backups(slug).size()));
            });
        } catch (IOException e) {
            log.error("save: 列账号目录失败: {}", e.toString());
        }
        out.sort(Comparator.comparing(AccountInfo::lastSeenAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    // ── 存档 ───────────────────────────────────────────────────────────────

    public Optional<SaveGame> save(String slug) {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        Path f = root.resolve(slug).resolve(SAVE);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            SaveGame game = MAPPER.readValue(Files.readString(f, StandardCharsets.UTF_8), SaveGame.class);
            if (game == null || !game.readableByThisVersion()) {
                log.warn("save: 账号 {} 的存档版本不认识", slug);
                return Optional.empty();
            }
            return Optional.of(game);
        } catch (IOException | JacksonException e) {
            log.error("save: 读账号 {} 的存档失败（返回空，不阻断列表）: {}", slug, e.toString());
            return Optional.empty();
        }
    }

    /** 写入存档（tmp + 原子替换；覆盖前留 {@code save.bak.json}）。 */
    public void putSave(String slug, SaveGame game) {
        Path dir = root.resolve(slug);
        Path target = dir.resolve(SAVE);
        Path tmp = dir.resolve("save.tmp");
        try {
            Files.createDirectories(dir);
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(game),
                    StandardCharsets.UTF_8);
            if (Files.isRegularFile(target)) {
                Files.copy(target, dir.resolve(SAVE_BAK), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            log.info("save: 账号 {} 已存档（{} 字节）", slug, Files.size(target));
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 删不掉 tmp 不影响结论
            }
            throw new IllegalStateException("写账号存档失败: " + target, e);
        }
    }

    /**
     * 手工备份：复制一份带时间戳的快照到 {@code backups/}。
     *
     * <p>与"覆盖前自动留的 {@code save.bak.json}"不是一回事：那个只留一份、随写随替换，
     * 是防"写坏了"；这个是用户主动留的**历史版本**，可以有很多份。
     */
    public OpOk backup(String slug) {
        Path dir = root.resolve(slug);
        Path src = dir.resolve(SAVE);
        if (!Files.isRegularFile(src)) {
            return OpOk.fail("这个账号还没有存档");
        }
        Path backups = dir.resolve(BACKUPS);
        try {
            Files.createDirectories(backups);
            Path dst = backups.resolve("save-" + LocalDateTime.now().format(STAMP) + ".json");
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
            log.info("save: 已备份账号 {} → {}", slug, dst.getFileName());
            return new OpOk(true, "已备份为 " + dst.getFileName(), backups(slug).size());
        } catch (IOException e) {
            return OpOk.fail("备份失败: " + e.getMessage());
        }
    }

    public List<String> backups(String slug) {
        Path backups = root.resolve(slug).resolve(BACKUPS);
        if (!Files.isDirectory(backups)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(backups)) {
            return files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .sorted(Comparator.reverseOrder())
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * 归档：把**整个账号目录**挪到 {@code _bak/accounts/<slug>-<时间戳>/}。
     *
     * <p>归档后他从登录页还能重新进来（账号会重建，但是空档）——这正是"归档"与"删除"的区别：
     * 归档是"收起来"，不是"不要了"。
     */
    public OpOk archive(String slug) {
        Path dir = root.resolve(slug);
        if (!Files.isDirectory(dir)) {
            return OpOk.fail("没有这个账号");
        }
        Path target = archiveRoot().resolve(slug + "-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(target.getParent());
            Files.move(dir, target, StandardCopyOption.ATOMIC_MOVE);
            log.info("save: 账号 {} 已归档 → {}", slug, target);
            return new OpOk(true, "已归档到 " + target, target.toString());
        } catch (IOException e) {
            return OpOk.fail("归档失败（是不是还在写？）: " + e.getMessage());
        }
    }

    /**
     * 删除存档：**先复制一份到备份区，再删** {@code save.json} 与自动备份。
     *
     * <p>为什么不直接 {@code Files.delete}：这个动作在页面上是一个按钮，
     * 误点一次不该让进度彻底消失。留一份在 {@code _bak/} 里，真要找回还有路。
     */
    public OpOk deleteSave(String slug) {
        Path dir = root.resolve(slug);
        Path src = dir.resolve(SAVE);
        if (!Files.isRegularFile(src)) {
            return OpOk.fail("这个账号还没有存档");
        }
        Path target = archiveRoot().resolve("deleted")
                .resolve(slug + "-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(target);
            Files.copy(src, target.resolve(SAVE), StandardCopyOption.REPLACE_EXISTING);
            Files.delete(src);
            Files.deleteIfExists(dir.resolve(SAVE_BAK));
            log.info("save: 账号 {} 的存档已删除（副本留在 {}）", slug, target);
            return new OpOk(true, "存档已删除（副本留在 " + target + "）", target.toString());
        } catch (IOException e) {
            return OpOk.fail("删除失败: " + e.getMessage());
        }
    }

    /** 归档区根：{@code <账号根的兄弟目录>/_bak/accounts}。测试时也跟着 root 走，不会污染仓库。 */
    Path archiveRoot() {
        return root.resolveSibling(ARCHIVE_DIR).resolve("accounts");
    }

    /**
     * 记忆目录名。用**去掉横线的 uuid4**（32 位十六进制）：可读性不重要，
     * 重要的是"不会和别人的撞"以及"换个账号名也不变"。
     */
    static String newMemoryId() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /** 目录名规整化：小写 + 非字母数字折成 `-`。空串兜底成 {@code anon}。 */
    static String slugOf(String email) {
        if (email == null) {
            return "anon";
        }
        String s = email.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+)|(-+$)", "");
        return s.isEmpty() ? "anon" : s;
    }

    /** 撞车时补的后缀：稳定（同一封邮件永远同一串）、够短（不毁目录名可读性）。 */
    static String shortHash(String email) {
        int h = 0x811c9dc5;   // FNV-1a 32 位，与前端那套 bigram 哈希无关，只求稳定
        for (int i = 0; i < email.length(); i++) {
            h ^= email.charAt(i);
            h *= 0x01000193;
        }
        return String.format("%06x", h & 0xffffff);
    }

    private void writeJson(Path file, Object value) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value),
                    StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 同上
            }
            throw new IllegalStateException("写 " + file + " 失败", e);
        }
    }

    /** 账号根目录（测试与排障用）。 */
    public Path root() {
        return root;
    }
}
