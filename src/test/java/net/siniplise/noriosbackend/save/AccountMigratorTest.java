package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * 老布局 → uuid 目录的迁移。
 *
 * <p>这一步动的是真数据（move 不是 copy），所以每条性质都必须钉死：
 * **先备份再动**、**uuid 优先复用老 memoryId**、**重跑是 no-op**、**孤儿记忆不能丢**。
 */
class AccountMigratorTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 造一个老布局的账号：{@code accounts/<slug>/profile.json}（四字段，没有 uuid）。 */
    private static void legacyAccount(Path data, String slug, String email, String memoryId,
                                      String createdAt) throws Exception {
        Path dir = data.resolve("accounts").resolve(slug);
        Files.createDirectories(dir);
        String json = "{\"email\":\"" + email + "\",\"slug\":\"" + slug + "\","
                + "\"createdAt\":\"" + createdAt + "\",\"lastSeenAt\":\"" + createdAt + "\""
                + (memoryId == null ? "" : ",\"memoryId\":\"" + memoryId + "\"")
                + "}";
        Files.writeString(dir.resolve("profile.json"), json);
        Files.writeString(dir.resolve("save.json"), "{\"schemaVersion\":2}");
    }

    private static void legacyMemory(Path data, String id, String body) throws Exception {
        Path dir = data.resolve("memory").resolve(id);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("state.json"), body);
    }

    @Test
    @DisplayName("★ 老目录改名成 uuid，记忆搬进账号目录，且**复用老 memoryId 当 uuid**")
    void migratesLegacyLayout(@TempDir Path data) throws Exception {
        String mid = AccountIds.newUuid();
        legacyAccount(data, "a-b-co", "a@b.co", mid, "2026-01-01T00:00:00Z");
        legacyMemory(data, mid, "{\"memories\":[]}");

        var store = new AccountStore(data);
        var migrator = new AccountMigrator(store);
        assertThat(migrator.needed()).isTrue();

        var report = migrator.apply();

        assertThat(report.applied()).isTrue();
        assertThat(report.backup()).as("必须先备份").isNotNull();
        assertThat(Files.isDirectory(Path.of(report.backup()).resolve("accounts").resolve("a-b-co")))
                .as("备份里还是老样子").isTrue();

        Path account = data.resolve("accounts").resolve(mid);
        assertThat(Files.isDirectory(account)).as("目录名换成 uuid（就是老 memoryId）").isTrue();
        assertThat(Files.isRegularFile(account.resolve("memory").resolve("state.json")))
                .as("记忆搬进账号目录").isTrue();
        assertThat(data.resolve("memory")).as("旧记忆根不该还把空的留着").doesNotExist();

        AccountStore.Profile p = store.profile(mid).orElseThrow();
        assertThat(p.email()).isEqualTo("a@b.co");
        assertThat(p.uuid()).isEqualTo(mid);
        assertThat(p.memoryId()).isEqualTo(mid);
        assertThat(store.manifest().byEmail("a@b.co")).get()
                .satisfies(e -> assertThat(e.uuid()).isEqualTo(mid));
    }

    @Test
    @DisplayName("没有 memoryId 的老账号：新生成 uuid 并记进索引（旧 slug 留作可读别名）")
    void legacyWithoutMemoryId(@TempDir Path data) throws Exception {
        legacyAccount(data, "x-y-z", "x@y.z", null, "2026-02-02T00:00:00Z");

        var store = new AccountStore(data);
        var report = new AccountMigrator(store).apply();

        assertThat(report.plans()).hasSize(1);
        String uuid = report.plans().get(0).to();
        assertThat(AccountIds.isUuid(uuid)).isTrue();
        AccountStore.Profile p = store.profile(uuid).orElseThrow();
        assertThat(p.slug()).as("旧目录名保留成人读别名").isEqualTo("x-y-z");
        assertThat(p.memoryId()).isEqualTo(uuid);
    }

    @Test
    @DisplayName("★ 重跑是 no-op：不会把 uuid 目录再搬一次")
    void rerunIsNoop(@TempDir Path data) throws Exception {
        legacyAccount(data, "a-b-co", "a@b.co", null, "2026-01-01T00:00:00Z");
        var store = new AccountStore(data);
        var migrator = new AccountMigrator(store);
        migrator.apply();

        assertThat(migrator.needed()).isFalse();
        var second = migrator.apply();

        assertThat(second.applied()).isFalse();
        assertThat(second.plans()).isEmpty();
        assertThat(store.list()).hasSize(1);
    }

    @Test
    @DisplayName("dry-run：只出计划，一个文件都不动")
    void dryRunDoesNotTouchAnything(@TempDir Path data) throws Exception {
        legacyAccount(data, "a-b-co", "a@b.co", null, "2026-01-01T00:00:00Z");
        var store = new AccountStore(data);

        var report = new AccountMigrator(store).dryRun();

        assertThat(report.needed()).isTrue();
        assertThat(report.applied()).isFalse();
        assertThat(report.backup()).isNull();
        assertThat(report.plans()).hasSize(1);
        assertThat(Files.isDirectory(data.resolve("accounts").resolve("a-b-co"))).isTrue();
        assertThat(data.resolve("_bak")).as("dry-run 不该留下任何东西").doesNotExist();
    }

    @Test
    @DisplayName("★ 孤儿记忆（找不到主人）挪到 _bak/orphan-memory，不删")
    void orphanMemoryIsParked(@TempDir Path data) throws Exception {
        legacyMemory(data, AccountIds.newUuid(), "{\"orphan\":true}");

        var store = new AccountStore(data);
        var report = new AccountMigrator(store).apply();

        assertThat(report.warnings()).anyMatch(w -> w.contains("孤儿"));
        assertThat(data.resolve("_bak").resolve("orphan-memory")).isDirectoryContaining(
                f -> f.getFileName().toString().length() == AccountIds.LENGTH);
    }

    @Test
    @DisplayName("uuid 目录已经在、记忆却还在外面 ⇒ 只把记忆搬进去")
    void adoptsExternalMemory(@TempDir Path data) throws Exception {
        String uuid = AccountIds.newUuid();
        Path account = data.resolve("accounts").resolve(uuid);
        Files.createDirectories(account);
        Files.writeString(account.resolve("profile.json"),
                "{\"email\":\"a@b.co\",\"uuid\":\"" + uuid + "\",\"slug\":\"a-b-co\","
                        + "\"createdAt\":\"c\",\"lastSeenAt\":\"l\",\"memoryId\":\"" + uuid + "\"}");
        legacyMemory(data, uuid, "{\"ok\":1}");

        var store = new AccountStore(data);
        var migrator = new AccountMigrator(store);
        assertThat(migrator.needed()).isTrue();
        migrator.apply();

        assertThat(store.memoryDirOf(uuid).resolve("state.json")).isRegularFile();
        assertThat(data.resolve("memory")).doesNotExist();
        assertThat(store.list()).hasSize(1);
    }

    @Test
    @DisplayName("profile 读不出来的目录：跳过并 warn，数据原样保留")
    void brokenProfileIsSkipped(@TempDir Path data) throws Exception {
        Path dir = data.resolve("accounts").resolve("broken-one");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("profile.json"), "{ 这不是 JSON");

        var store = new AccountStore(data);
        var report = new AccountMigrator(store).apply();

        assertThat(report.warnings()).anyMatch(w -> w.contains("profile.json 读不出来"));
        assertThat(Files.isDirectory(dir)).as("坏数据不能因为迁移被删").isTrue();
    }

    @Test
    @DisplayName("迁移出来的 profile 是合法 JSON（能被同一个 reader 读回）")
    void profileStaysReadable(@TempDir Path data) throws Exception {
        legacyAccount(data, "a-b-co", "a@b.co", null, "2026-01-01T00:00:00Z");
        var store = new AccountStore(data);
        new AccountMigrator(store).apply();

        String uuid = store.list().get(0).uuid();
        String raw = Files.readString(store.dirOf(uuid).resolve("profile.json"));
        var parsed = MAPPER.readValue(raw, AccountStore.Profile.class);
        assertThat(parsed.email()).isEqualTo("a@b.co");
        assertThat(parsed.uuid()).isEqualTo(uuid);
    }
}
