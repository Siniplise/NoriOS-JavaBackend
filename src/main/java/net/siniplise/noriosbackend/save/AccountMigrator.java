package net.siniplise.noriosbackend.save;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 老布局（{@code accounts/<slug>/} + {@code data/memory/<id>/}）→ 新布局的**一次性**迁移。
 *
 * <h2>为什么必须"先备份、再搬、可重入"</h2>
 * 这一步动的是真数据（存档 + 记忆），而且是 move 不是 copy —— 一旦中途断电，
 * 只做了一半的目录树会比原样更难收拾。所以：
 * <ul>
 *   <li>第一步把整个 {@code accounts/} 与 {@code memory/} **复制**到
 *       {@code _bak/pre-uuid-<时间戳>/}，回滚 = 复制回去 + 删 {@code manifest.json}；</li>
 *   <li>每个账号的搬迁是幂等的：目标目录已存在就跳过，所以崩溃后重跑不会重复搬；</li>
 *   <li>任何单个账号失败只记 warning 继续下一个 —— 一个坏 profile 不该让其余账号都迁不了。</li>
 * </ul>
 *
 * <h2>为什么 uuid 优先取老的 {@code memoryId}</h2>
 * {@code memoryId} 本来就是 32 位无横线十六进制（{@link AccountIds#newUuid()} 的同形），
 * 拿它当 uuid 就能让 {@code data/memory/<id>/} **原地不动就对上号**，少一次改名。
 * 只有在它不存在、不合法、或已经被别的目录占用时才新生成。
 */
@Component
public class AccountMigrator {

    private static final Logger log = LoggerFactory.getLogger(AccountMigrator.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private static final String MEMORY = "memory";

    private final AccountStore store;

    @Autowired
    public AccountMigrator(AccountStore store) {
        this.store = store;
    }

    /** 一个账号的搬迁计划（dry-run 时给人看，apply 时照着做）。 */
    public record Plan(String email, String from, String to, String memoryFrom, String note) {
    }

    /** 结果。{@code applied=false} 且 {@code plans} 空 ⇒ 不需要迁移。 */
    public record Report(boolean applied, boolean needed, String backup, List<Plan> plans,
                         List<String> warnings) {
    }

    // ── 判定 ───────────────────────────────────────────────────────────────

    /** 现在这套数据要不要迁。 */
    public boolean needed() {
        return !legacyDirs().isEmpty() || !externalMemoryDirs().isEmpty();
    }

    /** 名字不是 uuid 的账号目录（即老布局）。 */
    private List<Path> legacyDirs() {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(store.root())) {
            dirs.filter(Files::isDirectory)
                    .filter(d -> !AccountIds.isUuid(d.getFileName().toString()))
                    .forEach(out::add);
        } catch (IOException e) {
            log.warn("save: 迁移检查时列账号目录失败: {}", e.toString());
        }
        out.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return out;
    }

    /** 还留在旧 {@code data/memory/} 下的记忆目录。 */
    private List<Path> externalMemoryDirs() {
        Path legacy = legacyMemoryRoot();
        if (!Files.isDirectory(legacy)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(legacy)) {
            return dirs.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private Path legacyMemoryRoot() {
        return store.dataRoot().resolve(MEMORY);
    }

    // ── 执行 ───────────────────────────────────────────────────────────────

    /** 只看不改。 */
    public Report dryRun() {
        return run(false);
    }

    /** 真搬（先备份）。 */
    public Report apply() {
        return run(true);
    }

    private Report run(boolean apply) {
        List<String> warnings = new ArrayList<>();
        List<Path> legacy = legacyDirs();
        List<Path> external = externalMemoryDirs();
        if (legacy.isEmpty() && external.isEmpty()) {
            return new Report(false, false, null, List.of(), warnings);
        }

        String backup = null;
        if (apply) {
            backup = backupEverything();
            if (backup == null) {
                // 备份失败就不搬。宁可这次不迁，也不能在没有回滚点的情况下动数据。
                return new Report(false, true, null, List.of(),
                        List.of("备份失败 ⇒ 已中止迁移（数据未改动）"));
            }
        }

        List<Plan> plans = new ArrayList<>();
        for (Path dir : legacy) {
            migrateOne(dir, apply, plans, warnings);
        }

        if (apply) {
            // uuid 目录已经对、但记忆还在外面的（上次迁到一半的痕迹）
            adoptExternalMemory(plans, warnings);
            sweepOrphans(warnings);
            removeEmptyLegacyMemoryRoot();
            int n = store.reindex();
            log.info("save: 账号布局迁移完成（{} 个账号，备份在 {}）", n, backup);
        }
        return new Report(apply, true, backup, plans, warnings);
    }

    private void migrateOne(Path dir, boolean apply, List<Plan> plans, List<String> warnings) {
        String legacyName = dir.getFileName().toString();
        Optional<AccountStore.Profile> read = store.profile(legacyName);
        if (read.isEmpty()) {
            warnings.add("跳过 " + legacyName + "：profile.json 读不出来（数据原样保留）");
            return;
        }
        AccountStore.Profile p = read.get();

        String uuid = pickUuid(p);
        String memoryFrom = null;
        Path oldMemory = p.memoryId() == null || p.memoryId().isBlank()
                ? null : legacyMemoryRoot().resolve(p.memoryId());
        if (oldMemory != null && Files.isDirectory(oldMemory)) {
            memoryFrom = oldMemory.toString();
        }

        plans.add(new Plan(p.email(), legacyName, uuid, memoryFrom,
                memoryFrom == null ? "目录改名 + 补 uuid" : "目录改名 + 记忆搬进账号目录"));

        if (!apply) {
            return;
        }
        try {
            Path target = store.dirOf(uuid);
            Files.move(dir, target, StandardCopyOption.ATOMIC_MOVE);

            if (memoryFrom != null) {
                moveMemoryInto(oldMemory, target, warnings);
            }

            // 重写 profile：uuid 落地、memoryId 收敛成 uuid、旧目录名留作可读别名
            AccountStore.Profile migrated = new AccountStore.Profile(p.email(), uuid, legacyName,
                    p.createdAt(), p.lastSeenAt(), uuid, p.worldEpoch());
            store.writeProfile(target, migrated);
            log.info("save: 迁移账号 {}：{} → {}（{}）", p.email(), legacyName, uuid,
                    memoryFrom == null ? "无记忆" : "带记忆");
        } catch (IOException | RuntimeException e) {
            warnings.add("迁移 " + legacyName + " 失败：" + e);
            log.error("save: 迁移账号 {} 失败（其余账号继续）", legacyName, e);
        }
    }

    /** uuid 目录已经在，但 {@code data/memory/<uuid>/} 还没搬进去。 */
    private void adoptExternalMemory(List<Plan> plans, List<String> warnings) {
        for (Path mem : externalMemoryDirs()) {
            String id = mem.getFileName().toString();
            Path accountDir = store.dirOf(id);
            if (!Files.isDirectory(accountDir)) {
                continue;   // 孤儿，留给 sweepOrphans
            }
            plans.add(new Plan(id, id, id, mem.toString(), "只把记忆搬进账号目录"));
            moveMemoryInto(mem, accountDir, warnings);
        }
    }

    /** 搬记忆：目标里已有记忆就**不覆盖**（旧的可能才是真的，别拿它去盖）。 */
    private void moveMemoryInto(Path memoryDir, Path accountDir, List<String> warnings) {
        Path target = accountDir.resolve(MEMORY);
        try {
            if (Files.exists(target)) {
                warnings.add("账号 " + accountDir.getFileName() + " 已有 memory/，旧记忆保留在 "
                        + memoryDir + "（未覆盖）");
                return;
            }
            Files.move(memoryDir, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            warnings.add("搬记忆失败 " + memoryDir + "：" + e.getMessage());
            log.error("save: 搬记忆失败 {}", memoryDir, e);
        }
    }

    /** 剩下的记忆目录找不到主人 ⇒ 挪到 {@code _bak/orphan-memory/}，比直接删安全。 */
    private void sweepOrphans(List<String> warnings) {
        List<Path> left = externalMemoryDirs();
        if (left.isEmpty()) {
            return;
        }
        Path orphanRoot = store.dataRoot().resolve("_bak").resolve("orphan-memory");
        for (Path mem : left) {
            try {
                Files.createDirectories(orphanRoot);
                Files.move(mem, orphanRoot.resolve(mem.getFileName().toString()),
                        StandardCopyOption.REPLACE_EXISTING);
                warnings.add("孤儿记忆 " + mem.getFileName() + " 找不到对应账号 ⇒ 移到 " + orphanRoot);
            } catch (IOException e) {
                warnings.add("移走孤儿记忆失败 " + mem + "：" + e.getMessage());
            }
        }
    }

    /**
     * 旧记忆根搬空之后把它删掉。
     *
     * <p>留着空目录是有害的：下次排查的人会以为"记忆还在这儿"，而去 {@code accounts/} 里
     * 找不到时又会怀疑迁移没做全。空目录没有任何信息量。
     */
    private void removeEmptyLegacyMemoryRoot() {
        Path legacy = legacyMemoryRoot();
        if (!Files.isDirectory(legacy)) {
            return;
        }
        try (Stream<Path> kids = Files.list(legacy)) {
            if (kids.findAny().isEmpty()) {
                Files.delete(legacy);
                log.info("save: 旧记忆根已空 ⇒ 删除 {}", legacy.toAbsolutePath());
            }
        } catch (IOException e) {
            log.debug("save: 删空记忆根失败（不影响迁移）: {}", e.toString());
        }
    }

    /** 挑一个可用的 uuid：优先老 memoryId，其次新生成；撞到已有目录就换。 */
    private String pickUuid(AccountStore.Profile p) {
        String candidate = p.memoryId();
        if (AccountIds.isUuid(candidate) && !Files.exists(store.dirOf(candidate))) {
            return candidate;
        }
        String uuid = AccountIds.newUuid();
        while (Files.exists(store.dirOf(uuid))) {
            uuid = AccountIds.newUuid();
        }
        return uuid;
    }

    // ── 备份 ───────────────────────────────────────────────────────────────

    /**
     * 全量复制到 {@code _bak/pre-uuid-<ts>/}。
     *
     * @return 备份目录；失败返回 null（调用方必须据此中止）
     */
    private String backupEverything() {
        Path target = store.dataRoot().resolve("_bak")
                .resolve("pre-uuid-" + LocalDateTime.now().format(STAMP));
        try {
            Path accountsCopy = target.resolve("accounts");
            copyTree(store.root(), accountsCopy);
            Path memory = legacyMemoryRoot();
            if (Files.isDirectory(memory)) {
                copyTree(memory, target.resolve(MEMORY));
            }
            log.info("save: 迁移前已备份 → {}", target.toAbsolutePath());
            return target.toString();
        } catch (IOException e) {
            log.error("save: 迁移前备份失败（已中止迁移）", e);
            return null;
        }
    }

    private void copyTree(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path src : walk.toList()) {
                Path dst = to.resolve(from.relativize(src).toString());
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Path parent = dst.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * 启动时自动迁（默认开）。
     *
     * <p>为什么不默认关：不迁的话升级后打开页面会看到"一个账号都没有"，
     * 第一反应必然是数据丢了。自动迁移 + 明确日志 + 全量备份是三者里最不容易被误解的组合。
     * 需要手动控制时加 {@code -Dnori.accounts.migrate=off}（此时只 warning，不迁）。
     */
    @Component
    public static class Boot implements org.springframework.boot.ApplicationRunner {

        private final AccountMigrator migrator;
        private final AccountStore store;

        public Boot(AccountMigrator migrator, AccountStore store) {
            this.migrator = migrator;
            this.store = store;
        }

        @Override
        public void run(org.springframework.boot.ApplicationArguments args) {
            boolean off = "off".equalsIgnoreCase(System.getProperty("nori.accounts.migrate", "auto"));
            if (!migrator.needed()) {
                // 即使不需要迁，也重建一次索引：manifest 可能丢过、或被人手改过
                store.reindex();
                return;
            }
            if (off) {
                log.warn("save: 检测到老的账号布局，但 -Dnori.accounts.migrate=off ⇒ 不迁移"
                        + "（老布局仍可读，账号目录名暂时是 slug）");
                return;
            }
            var report = migrator.apply();
            report.warnings().forEach(w -> log.warn("save: 迁移提示 {}", w));
            log.info("save: 迁移结果 {} 个账号，备份 {}", report.plans().size(), report.backup());
        }
    }

    /** 手动排障用：把 dry-run 结果转成人读文本（管理端/脚本可以照抄）。 */
    public static String describe(Report r) {
        if (!r.needed()) {
            return "不需要迁移：没有老布局目录。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(r.applied() ? "已执行" : "计划（未执行）").append("，备份：")
                .append(r.backup() == null ? "（dry-run 不备份）" : r.backup()).append('\n');
        for (Plan p : r.plans()) {
            sb.append("  ").append(p.from()).append(" → ").append(p.to())
                    .append("  ").append(p.email());
            if (p.memoryFrom() != null) {
                sb.append("  记忆: ").append(p.memoryFrom());
            }
            sb.append('\n');
        }
        for (String w : r.warnings()) {
            sb.append("  ! ").append(w).append('\n');
        }
        return sb.toString();
    }

}
