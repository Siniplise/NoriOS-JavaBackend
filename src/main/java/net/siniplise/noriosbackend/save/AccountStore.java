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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 账号 = 一个邮件 = 一个 uuid 目录 = 一份存档。
 *
 * <h2>为什么要用 uuid 当目录名</h2>
 * 之前目录名是邮件规整化后的 slug（{@code siniplise-tst-163-com}）。三个毛病：
 * <ul>
 *   <li>可读性其实没用 —— 没人能从 {@code si-t1-futurum-com} 认出这是谁；</li>
 *   <li>要维护撞车逻辑：{@code a.b@c.de} 与 {@code a+b@c.de} 会规整成同一个目录名，
 *       还得补一段 FNV 哈希；而 Windows / macOS 文件系统大小写不敏感，又得再防一层；</li>
 *   <li>账号一改名（换邮箱）就等于换了个人，记忆跟不过去。</li>
 * </ul>
 * 换成 32 位随机十六进制之后，这三点全部消失：不撞、无大小写问题、与邮件解耦。
 *
 * <h2>一个目录装全部资产</h2>
 * <pre>
 * data/
 *   manifest.json                  「邮件 → uuid」索引（见 {@link AccountManifest}）
 *   accounts/&lt;uuid&gt;/
 *     profile.json                 {email, uuid, slug, createdAt, lastSeenAt, memoryId, worldEpoch}
 *     persona/state.json           她的人格状态（人格记忆、情绪、印象卡都在这）
 *     save.json                    world 状态 + fact + 台词闸门 + 窗口布局
 *     save.bak.json                上一次写入前的副本（只留一份，防写坏）
 *     backups/save-&lt;ts&gt;.json       手工历史版本（可多份）
 *     memory/                      旧方案的人格记忆快照（已退场，只等清理）
 * </pre>
 *
 * <p>账户 × 世界 1:1：{@code worldId = "w-" + uuid}，{@code worldEpoch} 新建为 1、每次
 * 「抹除 Nori 的记忆」+1（见 {@link #eraseWorldData(String)}）。
 * 记忆放在账号目录**里面**，是这样之后"归档"只搬一个目录。分开放的时候，
 * 归档要同时动两处，任一处漏掉就是"账号在、记忆丢了"。
 *
 * <h2>写盘纪律</h2>
 * 与槽位存档一致：**tmp + ATOMIC_MOVE**，覆盖前先留 {@code save.bak.json}。
 * 半个 JSON 的存档比没有存档更糟——读的时候才发现。
 */
@Component
public class AccountStore {

    private static final Logger log = LoggerFactory.getLogger(AccountStore.class);
    // 老 profile.json 没有 worldEpoch：Jackson 3 默认把缺失的 int 映射成 null 会直接报错。
    // 关掉“原始类型拒绝 null”，让它反序列化成 0，再由 Profile 构造器归一为 1。
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private static final String PROFILE = "profile.json";
    private static final String SAVE = "save.json";
    private static final String SAVE_BAK = "save.bak.json";
    private static final String BACKUPS = "backups";
    private static final String MEMORY = "memory";
    private static final String PERSONA = "persona";
    private static final String STATE = "state.json";
    /** 归档区：与账号目录同级（{@code data/accounts} ⇒ {@code data/_bak/accounts}）。 */
    private static final String ARCHIVE_DIR = "_bak";

    private final Path dataRoot;
    private final Path root;
    private final AccountManifest manifest;

    /**
     * 装配用。
     *
     * <p>★ 必须标 {@code @Autowired}：这个类有两个构造器，不标的话 Spring 不知道用哪个，
     * 整个上下文起不来（表现像"全都崩了"，实际只是选不出构造器）。同类问题踩过两次。
     */
    @Autowired
    public AccountStore(org.springframework.beans.factory.ObjectProvider<ConfigLoader.Loaded> provider) {
        this(dataRootOf(provider.getIfAvailable(ConfigLoader::load)));
    }

    /** 给 data 根（{@code data/}）；内部自己建索引。测试用这个。 */
    public AccountStore(Path dataRoot) {
        this(dataRoot, new AccountManifest(dataRoot));
    }

    /** 显式注入索引（Spring 里由容器给同一个实例；测试里可以塞一个预置好的）。 */
    public AccountStore(Path dataRoot, AccountManifest manifest) {
        this.dataRoot = dataRoot;
        this.root = dataRoot.resolve("accounts");
        this.manifest = manifest;
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("建不了账号目录: " + root, e);
        }
        log.info("save: 账号目录 {}（{} 个）", root.toAbsolutePath(), countAccountDirs());
    }

    public static Path dataRootOf(ConfigLoader.Loaded loaded) {
        return AccountManifest.dataRootOf(loaded);
    }

    /**
     * 账号档案。{@code email} 是唯一可信的原始邮件（目录名只是 uuid）。
     *
     * <p>{@code uuid} 就是目录名；{@code slug} 只为可读性保留（迁移前的旧目录名、
     * 或新算出来的规整化邮件），运行期不用它定位。
     *
     * <p>{@code memoryId} 指向 {@code <uuid>/memory/} 下的快照。现在它等于 uuid；
     * 留这个字段是为了将来"一个账号挂多个周目"时能把某一份存档指向另一份记忆，
     * 而不是给每个账号换一个 uuid（那会让"记忆跟着人走"重新失效）。
     */
    public record Profile(String email, String uuid, String slug, String createdAt,
                          String lastSeenAt, String memoryId, int worldEpoch) {

        /** 老 profile.json 没有 worldEpoch（Jackson 给 0）⇒ 一律归一为 1。 */
        public Profile {
            if (worldEpoch < 1) {
                worldEpoch = 1;
            }
        }

        /** 这个账户的世界代号：同一账号固定，抹除只加 epoch、不改 worldId。 */
        public String worldId() {
            return "w-" + uuid;
        }

        /** 世界状态代号：worldId + epoch，抹除后变。 */
        public String worldStamp() {
            return worldId() + "@" + worldEpoch;
        }

        Profile touch() {
            return new Profile(email, uuid, slug, createdAt, Instant.now().toString(), memoryId,
                    worldEpoch);
        }

        Profile withMemoryId(String id) {
            return new Profile(email, uuid, slug, createdAt, lastSeenAt,
                    (memoryId == null || memoryId.isBlank()) ? id : memoryId, worldEpoch);
        }

        /** 补 uuid（老档案里没有这个字段）。 */
        Profile withIdentity(String newUuid, String newSlug) {
            return new Profile(email,
                    (uuid == null || uuid.isBlank()) ? newUuid : uuid,
                    (slug == null || slug.isBlank()) ? newSlug : slug,
                    createdAt, lastSeenAt, memoryId, worldEpoch);
        }

        Profile withWorldEpoch(int epoch) {
            return new Profile(email, uuid, slug, createdAt, lastSeenAt, memoryId, epoch);
        }
    }

    /** 列表要给管理页看的东西。 */
    public record AccountInfo(String email, String uuid, String slug, String createdAt,
                              String lastSeenAt, boolean hasSave, String savedAt, String phase,
                              int facts, long bytes, int backups, long memoryBytes,
                              boolean archived) {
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
     * <p>**不存在就创建**：这是"输邮件就能进"的直接后果——没有注册流程，第一次登录即开户。
     *
     * <p>三种情况都要能落对地方：
     * <ol>
     *   <li>索引里有、目录也在 ⇒ 正常回去；</li>
     *   <li>索引里有、目录不在 ⇒ 用**同一个 uuid** 重建空目录（归档过或被人手工删了）。
     *       换新 uuid 会让归档副本永远对不上人；</li>
     *   <li>索引里没有 ⇒ 先扫目录（索引可能丢了），还找不到才新建。</li>
     * </ol>
     */
    public Profile ensure(String email) {
        String normalized = AccountIds.normalizeEmail(email);
        var entry = manifest.byEmail(normalized);
        if (entry.isPresent()) {
            String uuid = entry.get().uuid();
            if (Files.isDirectory(dirOf(uuid))) {
                return adopt(uuid, normalized, entry.get().createdAt());
            }
            log.info("save: 账号 {} 的目录不在（归档过？）⇒ 用原 uuid {} 重建空目录",
                    normalized, uuid);
            Profile created = create(normalized, uuid);
            manifest.markActive(uuid);
            return created;
        }

        // 索引没记录：可能 manifest 丢了/坏了。扫一遍目录再决定要不要新建。
        var found = scanByEmail(normalized);
        if (found.isPresent()) {
            Profile p = found.get();
            log.info("save: 索引里没有 {}，但目录 {} 里找到了 ⇒ 补登记", normalized, p.uuid());
            manifest.upsert(normalized, p.uuid(), p.createdAt(), p.lastSeenAt());
            return adopt(p.uuid(), normalized, p.createdAt());
        }

        return create(normalized, AccountIds.newUuid());
    }

    /** 把已存在的目录认下来：补字段、刷新时间、更新索引。 */
    private Profile adopt(String uuid, String email, String fallbackCreatedAt) {
        Path dir = dirOf(uuid);
        Profile p = profile(uuid).orElseGet(() -> {
            // 目录在但 profile 坏了/丢了：按目录名重建一份，至少别让人进不去
            log.warn("save: 账号目录 {} 里没有可读的 profile.json ⇒ 重建", dir);
            Profile rebuilt = new Profile(email, uuid, slugOf(email),
                    fallbackCreatedAt == null ? Instant.now().toString() : fallbackCreatedAt,
                    Instant.now().toString(), uuid, 1);
            writeJson(dir.resolve(PROFILE), rebuilt);
            return rebuilt;
        });
        Profile fixed = p.withIdentity(uuid, slugOf(email)).withMemoryId(uuid).touch();
        writeJson(dir.resolve(PROFILE), fixed);
        manifest.upsert(email, uuid, fixed.createdAt(), fixed.lastSeenAt());
        return fixed;
    }

    /** 新建目录 + profile + 索引。 */
    private Profile create(String email, String uuid) {
        Path dir = dirOf(uuid);
        String now = Instant.now().toString();
        Profile created = new Profile(email, uuid, slugOf(email), now, now, uuid, 1);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("建不了账号目录: " + dir, e);
        }
        writeJson(dir.resolve(PROFILE), created);
        manifest.upsert(email, uuid, now, now);
        log.info("save: 新账号 {} → {}", email, uuid);
        return created;
    }

    /** 按 id（uuid；也兼容迁移前的旧 slug）读档案。 */
    public Optional<Profile> profile(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        Path f = dirOf(id).resolve(PROFILE);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            Profile p = MAPPER.readValue(Files.readString(f, StandardCharsets.UTF_8), Profile.class);
            if (p == null || p.email() == null) {
                return Optional.empty();
            }
            // 老档案缺 uuid ⇒ 目录名就是 uuid（迁移后一定如此）
            return Optional.of(p.withIdentity(id, slugOf(p.email())));
        } catch (IOException | JacksonException e) {
            log.warn("save: 读账号档案失败 {}: {}", f, e.toString());
            return Optional.empty();
        }
    }

    /** 按邮件读（先查索引，再扫目录）。 */
    public Optional<Profile> profileByEmail(String email) {
        String normalized = AccountIds.normalizeEmail(email);
        var entry = manifest.byEmail(normalized);
        if (entry.isPresent()) {
            var p = profile(entry.get().uuid());
            if (p.isPresent()) {
                return p;
            }
        }
        return scanByEmail(normalized);
    }

    /** 扫目录找邮件（索引丢失时的兜底；账号数量级是几十，直接读）。 */
    private Optional<Profile> scanByEmail(String normalized) {
        try (Stream<Path> dirs = Files.list(root)) {
            return dirs.filter(Files::isDirectory)
                    .map(d -> profile(d.getFileName().toString()))
                    .flatMap(Optional::stream)
                    .filter(p -> normalized.equals(AccountIds.normalizeEmail(p.email())))
                    .findFirst();
        } catch (IOException e) {
            log.warn("save: 扫账号目录失败: {}", e.toString());
            return Optional.empty();
        }
    }

    /** 所有账号（最近活动倒序，管理页直接用）。以**目录**为准，索引只提供归档状态。 */
    public List<AccountInfo> list() {
        List<AccountInfo> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                String id = dir.getFileName().toString();
                Profile p = profile(id).orElse(null);
                if (p == null) {
                    return;   // 没有 profile 的目录不是账号（可能是手工放进来的东西）
                }
                Optional<SaveGame> game = save(id);
                long bytes = sizeOf(dir.resolve(SAVE));
                long memoryBytes = sizeOf(dir.resolve(MEMORY).resolve("state.json"));
                boolean archived = manifest.byUuid(id).map(e -> !e.active()).orElse(false);
                out.add(new AccountInfo(p.email(), id, p.slug(), p.createdAt(), p.lastSeenAt(),
                        game.isPresent(),
                        game.map(SaveGame::savedAt).orElse(null),
                        game.map(g -> g.session() == null ? null : g.session().phase()).orElse(null),
                        game.map(g -> g.session() == null ? 0 : g.session().facts().size()).orElse(0),
                        bytes, backups(id).size(), memoryBytes, archived));
            });
        } catch (IOException e) {
            log.error("save: 列账号目录失败: {}", e.toString());
        }
        out.sort(Comparator.comparing(AccountInfo::lastSeenAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /** 按目录实际情况重建索引（启动时、索引坏了、手工搬过目录之后都用它）。 */
    public int reindex() {
        List<AccountManifest.Entry> found = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).forEach(d -> {
                String id = d.getFileName().toString();
                profile(id).ifPresent(p -> found.add(new AccountManifest.Entry(
                        p.email(), id, p.createdAt(), p.lastSeenAt(), "active", p.slug())));
            });
        } catch (IOException e) {
            log.warn("save: 重建索引时扫目录失败: {}", e.toString());
        }
        return manifest.reindex(found);
    }

    // ── 存档 ───────────────────────────────────────────────────────────────

    public Optional<SaveGame> save(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        Path f = dirOf(id).resolve(SAVE);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            SaveGame game = MAPPER.readValue(Files.readString(f, StandardCharsets.UTF_8), SaveGame.class);
            if (game == null || !game.readableByThisVersion()) {
                log.warn("save: 账号 {} 的存档版本不认识", id);
                return Optional.empty();
            }
            return Optional.of(game);
        } catch (IOException | JacksonException e) {
            log.error("save: 读账号 {} 的存档失败（返回空，不阻断列表）: {}", id, e.toString());
            return Optional.empty();
        }
    }

    /** 写入存档（tmp + 原子替换；覆盖前留 {@code save.bak.json}）。 */
    public void putSave(String id, SaveGame game) {
        Path dir = dirOf(id);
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
            log.info("save: 账号 {} 已存档（{} 字节）", id, Files.size(target));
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
    public OpOk backup(String id) {
        Path dir = dirOf(id);
        Path src = dir.resolve(SAVE);
        if (!Files.isRegularFile(src)) {
            return OpOk.fail("这个账号还没有存档");
        }
        Path backups = dir.resolve(BACKUPS);
        try {
            Files.createDirectories(backups);
            Path dst = backups.resolve("save-" + LocalDateTime.now().format(STAMP) + ".json");
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
            log.info("save: 已备份账号 {} → {}", id, dst.getFileName());
            return new OpOk(true, "已备份为 " + dst.getFileName(), backups(id).size());
        } catch (IOException e) {
            return OpOk.fail("备份失败: " + e.getMessage());
        }
    }

    public List<String> backups(String id) {
        Path backups = dirOf(id).resolve(BACKUPS);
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
     * 归档：把**整个账号目录**（含记忆）挪到 {@code _bak/accounts/<uuid>-<时间戳>/}。
     *
     * <p>归档后他从登录页还能重新进来（账号会用**同一个 uuid** 重建空目录）——这正是
     * "归档"与"删除"的区别：归档是"收起来"，不是"不要了"。
     *
     * <p>★ 必须同时把索引标成 archived。不标记的话，下次登录会因为"索引里没有"而当成新账号，
     * 旧副本就再也对不上人了（而页面上看起来只是"进度没了"）。
     */
    public OpOk archive(String id) {
        Path dir = dirOf(id);
        if (!Files.isDirectory(dir)) {
            return OpOk.fail("没有这个账号");
        }
        Path target = archiveRoot().resolve(id + "-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(target.getParent());
            Files.move(dir, target, StandardCopyOption.ATOMIC_MOVE);
            manifest.markArchived(id);
            log.info("save: 账号 {} 已归档 → {}", id, target);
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
     *
     * <p><b>不动记忆</b>：删的是"游戏进度"，不是"她记得你"。记忆有单独的入口
     * （管理端的 reset-memory），混在一起会让人误以为按一下就把人清空了。
     */
    public OpOk deleteSave(String id) {
        Path dir = dirOf(id);
        Path src = dir.resolve(SAVE);
        if (!Files.isRegularFile(src)) {
            return OpOk.fail("这个账号还没有存档");
        }
        Path target = archiveRoot().resolve("deleted")
                .resolve(id + "-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(target);
            Files.copy(src, target.resolve(SAVE), StandardCopyOption.REPLACE_EXISTING);
            Files.delete(src);
            Files.deleteIfExists(dir.resolve(SAVE_BAK));
            log.info("save: 账号 {} 的存档已删除（副本留在 {}）", id, target);
            return new OpOk(true, "存档已删除（副本留在 " + target + "）", target.toString());
        } catch (IOException e) {
            return OpOk.fail("删除失败: " + e.getMessage());
        }
    }

    // ── 路径 ───────────────────────────────────────────────────────────────

    /** 账号目录。{@code id} 是 uuid；迁移前的老目录名也走这里（同一个方法）。 */
    public Path dirOf(String id) {
        return root.resolve(id);
    }

    /** 记忆目录（在账号目录里面，所以归档只搬一次）。 */
    public Path memoryDirOf(String id) {
        return dirOf(id).resolve(MEMORY);
    }

    /** 人格状态目录（{@code <uuid>/persona/}）。 */
    public Path personaDirOf(String id) {
        return dirOf(id).resolve(PERSONA);
    }

    /** 人格状态文件（{@code <uuid>/persona/state.json}）。 */
    public Path personaStateFile(String id) {
        return personaDirOf(id).resolve(STATE);
    }

    /**
     * 只抹除这个账户的人格（记忆 / 情绪 / 印象卡 / 长期事实），保留世界存档与 worldEpoch。
     *
     * <p>管理端「重置记忆」用：她忘记聊天内容，但世界进度还在。
     */
    public void erasePersona(String id) {
        deleteTree(personaDirOf(id));
        log.info("save: 已抹除账号 {} 的人格（世界存档保留）", id);
    }

    /**
     * 抹除这个账户的世界与人格（保留 Account 外壳：email/uuid/slug/createdAt/worldEpoch）。
     *
     * <p>删 {@code persona/}、{@code save.json}、{@code save.bak.json}、{@code backups/}、
     * 旧 {@code memory/}；{@code worldEpoch + 1}，写回 profile。**不保留备份** ——
     * 前端文案写明「抹除，无法恢复」。
     *
     * @return 更新后的档案（epoch 已 +1）
     */
    public Profile eraseWorldData(String id) {
        Profile p = profile(id).orElseThrow(
                () -> new IllegalStateException("没有这个账号: " + id));
        Path dir = dirOf(id);
        deleteTree(personaDirOf(id));
        deleteTree(dir.resolve(BACKUPS));
        deleteTree(memoryDirOf(id));
        try {
            Files.deleteIfExists(dir.resolve(SAVE));
            Files.deleteIfExists(dir.resolve(SAVE_BAK));
        } catch (IOException e) {
            throw new IllegalStateException("抹除存档失败: " + dir, e);
        }
        Profile next = p.withWorldEpoch(p.worldEpoch() + 1);
        writeJson(dir.resolve(PROFILE), next);
        log.info("save: 已抹除账号 {} 的世界与人格（epoch {} → {}）",
                id, p.worldEpoch(), next.worldEpoch());
        return next;
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new IllegalStateException("删不掉 " + dir, e);
        }
    }

    /** 归档区根：{@code <账号根的兄弟目录>/_bak/accounts}。测试时也跟着走，不会污染仓库。 */
    Path archiveRoot() {
        return root.resolveSibling(ARCHIVE_DIR).resolve("accounts");
    }

    /** 数据根（{@code data/}）。迁移需要它来定位旧记忆目录。 */
    public Path dataRoot() {
        return dataRoot;
    }

    /** 账号根目录（测试与排障用）。 */
    public Path root() {
        return root;
    }

    public AccountManifest manifest() {
        return manifest;
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    /**
     * 可读别名（写进 profile.json 的 {@code slug}）。
     *
     * <p>**不再用于定位目录**，只为人看日志/看文件时能猜出这是谁。所以它撞车也没关系
     * ——两个账号的 slug 一样，目录仍然是两个 uuid。
     */
    static String slugOf(String email) {
        if (email == null) {
            return "anon";
        }
        String s = email.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+)|(-+$)", "");
        return s.isEmpty() ? "anon" : s;
    }

    private long countAccountDirs() {
        try (Stream<Path> dirs = Files.list(root)) {
            return dirs.filter(Files::isDirectory).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long sizeOf(Path f) {
        try {
            return Files.isRegularFile(f) ? Files.size(f) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    /** 写 profile.json（迁移器要用；不暴露通用的写任意文件能力）。 */
    void writeProfile(Path dir, Profile p) {
        writeJson(dir.resolve(PROFILE), p);
    }

    private void writeJson(Path file, Object value) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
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
}
