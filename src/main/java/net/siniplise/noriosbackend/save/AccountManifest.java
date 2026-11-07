package net.siniplise.noriosbackend.save;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 账号索引：{@code data/manifest.json}，内容是「邮件 → uuid」。
 *
 * <h2>它解决什么问题</h2>
 * 账号目录改成 uuid 命名之后，登录拿到的是一封邮件，落到磁盘要知道是哪个目录。
 * 没有索引就只能 {@code Files.list} 扫一遍、逐个读 {@code profile.json} 比邮件——
 * 账号越多越慢，而且管理页列 10 个人要开 10 个文件。有了索引，登录是 O(1)。
 *
 * <h2>★ 它只是索引，不是真相</h2>
 * 真相永远是 {@code accounts/<uuid>/profile.json}（目录在，人就在）。
 * manifest 与目录不一致时**一律以目录为准**，用 {@link #reindex(List)} 重建。
 *
 * <p>这条必须记住，原因很具体：manifest 是单文件、会被并发写、可能被手改、
 * 可能因为断电丢最后一次写入。如果把它当权威数据源，那么这几种情况下
 * 用户会"登录进去发现存档没了"——而其实磁盘上的东西好好地在那儿。
 *
 * <h2>写盘纪律</h2>
 * {@code tmp + ATOMIC_MOVE}，且**任何失败都只 log，不抛**：索引写不进去不该让登录 500。
 * 抛出去的结果是"整个服务不可用"，而实际情况只是"索引暂时不准，下次 reindex 会补回来"。
 */
@Component
public class AccountManifest {

    private static final Logger log = LoggerFactory.getLogger(AccountManifest.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String FILE = "manifest.json";

    /** 当前结构版本。加字段不涨版本；改语义才涨。 */
    public static final int CURRENT_SCHEMA = 1;

    /** 一条账号索引。 */
    public record Entry(String email, String uuid, String createdAt, String lastSeenAt,
                        String status, String legacySlug) {

        /** 是否仍在用（归档过的是 {@code archived}）。 */
        public boolean active() {
            return !"archived".equalsIgnoreCase(status);
        }

        Entry touch(String at) {
            return new Entry(email, uuid, createdAt, at, status, legacySlug);
        }

        Entry withStatus(String newStatus) {
            return new Entry(email, uuid, createdAt, lastSeenAt, newStatus, legacySlug);
        }
    }

    /** 落盘的形状（顶层就这三个键，方便人打开看）。 */
    public record Snapshot(int schemaVersion, String updatedAt, Map<String, Entry> accounts) {
    }

    private final Path file;
    private final Object lock = new Object();

    /** 内存索引：键是规范化邮件。整体替换，不在原表上改（读的人不加锁）。 */
    private volatile Map<String, Entry> byEmail = Map.of();
    /** uuid → 邮件。与 {@link #byEmail} 同步重建，量很小（几十条）。 */
    private volatile Map<String, String> uuidToEmail = Map.of();

    /**
     * 装配用。
     *
     * <p>★ 两个构造器必须给这个标 {@code @Autowired}：{@code AccountStore} 也有两个构造器，
     * 同类问题在这个项目里已经炸过两次上下文（看着像"全崩"，其实只是 Spring 不知道用哪个）。
     */
    @Autowired
    public AccountManifest(org.springframework.beans.factory.ObjectProvider<ConfigLoader.Loaded> provider) {
        this(dataRootOf(provider.getIfAvailable(ConfigLoader::load)));
    }

    /** 直接给 data 根（{@code data/}），manifest 就放在它下面。测试用这个。 */
    public AccountManifest(Path dataRoot) {
        this.file = dataRoot.resolve(FILE);
        load();
        log.info("save: 账号索引 {}（{} 条）", file.toAbsolutePath(), byEmail.size());
    }

    static Path dataRootOf(ConfigLoader.Loaded loaded) {
        Path saveDir = Path.of(loaded.config().save().dir());
        Path parent = saveDir.getParent();
        return parent == null ? Path.of(".") : parent;
    }

    public Path file() {
        return file;
    }

    // ── 读 ─────────────────────────────────────────────────────────────────

    public Optional<Entry> byEmail(String email) {
        String key = AccountIds.normalizeEmail(email);
        return key.isEmpty() ? Optional.empty() : Optional.ofNullable(byEmail.get(key));
    }

    public Optional<Entry> byUuid(String uuid) {
        if (uuid == null || uuid.isBlank()) {
            return Optional.empty();
        }
        String email = uuidToEmail.get(uuid);
        return email == null ? Optional.empty() : Optional.ofNullable(byEmail.get(email));
    }

    /** 所有条目（最近活动倒序；管理页直接吃）。 */
    public List<Entry> all() {
        List<Entry> out = new ArrayList<>(byEmail.values());
        out.sort(Comparator.comparing(Entry::lastSeenAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    public int size() {
        return byEmail.size();
    }

    // ── 写 ─────────────────────────────────────────────────────────────────

    /**
     * 写入 / 更新一条。
     *
     * <p>{@code createdAt} 以**已存在的为准**：重新登录不该改开户时间。
     */
    public Entry upsert(String email, String uuid, String createdAt, String lastSeenAt) {
        String key = AccountIds.normalizeEmail(email);
        if (key.isEmpty() || uuid == null || uuid.isBlank()) {
            return null;
        }
        synchronized (lock) {
            Entry old = byEmail.get(key);
            String created = (old != null && old.createdAt() != null) ? old.createdAt() : createdAt;
            String status = old != null && old.status() != null ? old.status() : "active";
            String legacy = old != null && old.legacySlug() != null ? old.legacySlug() : null;
            Entry e = new Entry(key, uuid, created, lastSeenAt, status, legacy);
            Map<String, Entry> next = new LinkedHashMap<>(byEmail);
            // 同一 uuid 被另一封邮件占着 = 索引坏了。撤掉旧的那条，否则反查会指向别人。
            next.entrySet().removeIf(kv -> kv.getValue().uuid().equals(uuid) && !kv.getKey().equals(key));
            next.put(key, e);
            publish(next);
            return e;
        }
    }

    /** 刷新最近活动时间（登录时每条请求都可能调，只在内容真的变了才落盘）。 */
    public void touch(String uuid, String at) {
        synchronized (lock) {
            String email = uuidToEmail.get(uuid);
            if (email == null) {
                return;
            }
            Entry old = byEmail.get(email);
            if (old == null || at == null || at.equals(old.lastSeenAt())) {
                return;
            }
            Map<String, Entry> next = new LinkedHashMap<>(byEmail);
            next.put(email, old.touch(at));
            publish(next);
        }
    }

    /**
     * 归档标记。**uuid 一定要留着**。
     *
     * <p>不留的后果非常隐蔽：用户下次登录会拿到一个新 uuid，旧目录再也对不上人，
     * 而页面上看起来只是"进度没了"——那种沉默的数据丢失最难追。
     */
    public void markArchived(String uuid) {
        setStatus(uuid, "archived");
    }

    public void markActive(String uuid) {
        setStatus(uuid, "active");
    }

    private void setStatus(String uuid, String status) {
        synchronized (lock) {
            String email = uuidToEmail.get(uuid);
            if (email == null) {
                return;
            }
            Entry old = byEmail.get(email);
            if (old == null || status.equals(old.status())) {
                return;
            }
            Map<String, Entry> next = new LinkedHashMap<>(byEmail);
            next.put(email, old.withStatus(status));
            publish(next);
        }
    }

    /** 记下迁移前的目录名（只为排障留痕；运行期不用）。 */
    public void legacySlug(String uuid, String slug) {
        synchronized (lock) {
            String email = uuidToEmail.get(uuid);
            if (email == null) {
                return;
            }
            Entry old = byEmail.get(email);
            if (old == null || (slug != null && slug.equals(old.legacySlug()))) {
                return;
            }
            Map<String, Entry> next = new LinkedHashMap<>(byEmail);
            next.put(email, new Entry(old.email(), old.uuid(), old.createdAt(), old.lastSeenAt(),
                    old.status(), slug));
            publish(next);
        }
    }

    /**
     * 按目录里的实际情况重建索引。
     *
     * @param discovered 从各账号目录读出来的条目（邮件 + uuid + 时间）
     * @return 重建后的条数
     */
    public int reindex(List<Entry> discovered) {
        synchronized (lock) {
            Map<String, Entry> next = new LinkedHashMap<>();
            // ★ 先保留"已归档但目录已被搬走"的条目：它们扫不到，但绝对不是"这人不存在了"。
            //   丢掉的话，归档过的账号下次登录会拿到一个全新 uuid，旧副本永远对不上人。
            byEmail.forEach((k, v) -> {
                if (!v.active()) {
                    next.put(k, v);
                }
            });
            for (Entry e : discovered) {
                String key = AccountIds.normalizeEmail(e.email());
                if (key.isEmpty() || e.uuid() == null || e.uuid().isBlank()) {
                    continue;
                }
                Entry old = byEmail.get(key);
                // 已有条目保留 status / createdAt：重建不该把"已归档"变回"在用"
                Entry merged = old == null ? e
                        : new Entry(key, e.uuid(),
                                old.createdAt() != null ? old.createdAt() : e.createdAt(),
                                e.lastSeenAt() != null ? e.lastSeenAt() : old.lastSeenAt(),
                                old.status(), e.legacySlug() != null ? e.legacySlug() : old.legacySlug());
                next.put(key, merged);
            }
            publish(next);
            return next.size();
        }
    }

    /** 重新从磁盘读（手动改了 manifest 或从备份恢复之后用）。 */
    public void reload() {
        load();
    }

    // ── 落盘 ───────────────────────────────────────────────────────────────

    /** 换掉内存表并写盘。调用方必须已持有 {@link #lock}。 */
    private void publish(Map<String, Entry> next) {
        Map<String, String> reverse = new LinkedHashMap<>();
        for (Entry e : next.values()) {
            reverse.put(e.uuid(), e.email());
        }
        byEmail = Map.copyOf(next);
        uuidToEmail = Map.copyOf(reverse);
        write(next);
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            byEmail = Map.of();
            uuidToEmail = Map.of();
            return;
        }
        try {
            Snapshot s = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), Snapshot.class);
            Map<String, Entry> map = new LinkedHashMap<>();
            Map<String, String> reverse = new LinkedHashMap<>();
            if (s != null && s.accounts() != null) {
                s.accounts().forEach((k, v) -> {
                    if (v == null || v.uuid() == null || v.uuid().isBlank()) {
                        return;
                    }
                    String key = AccountIds.normalizeEmail(v.email() == null ? k : v.email());
                    if (key.isEmpty()) {
                        return;
                    }
                    Entry e = new Entry(key, v.uuid(), v.createdAt(), v.lastSeenAt(),
                            v.status() == null ? "active" : v.status(), v.legacySlug());
                    map.put(key, e);
                    reverse.put(e.uuid(), key);
                });
            }
            byEmail = Map.copyOf(map);
            uuidToEmail = Map.copyOf(reverse);
        } catch (IOException | JacksonException e) {
            // 坏索引不等于坏数据：清空内存表，等调用方 reindex（或下次登录扫目录）补回来
            log.warn("save: 账号索引读不出来（按空索引继续，等 reindex）: {}", e.toString());
            byEmail = Map.of();
            uuidToEmail = Map.of();
        }
    }

    private void write(Map<String, Entry> snapshot) {
        try {
            Map<String, Entry> ordered = new LinkedHashMap<>(snapshot);
            Snapshot s = new Snapshot(CURRENT_SCHEMA, Instant.now().toString(), ordered);
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(s), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            // 见类注释：索引写失败只记日志。真相是目录，reindex 能补。
            log.error("save: 写账号索引失败 {}（不影响账号本身）: {}", file, e.toString());
        }
    }

}
