package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 账号 = 一个邮件 = 一个 uuid 目录 = 一份存档。
 *
 * <p>钉的五件事：**同一封邮件的各种写法必须落到同一个账号**、
 * **目录名必须是 uuid 而不是邮件派生串**、**没有存档时不能假装有**、
 * **归档/删除都必须留下能找回的副本**、**归档后 uuid 不能变**。
 */
class AccountStoreTest {

    private static SaveGame sample() {
        return SaveGame.of(1, "test", "http://127.0.0.1:4174", "unknown", "Nori.Web.noai.exe",
                new SaveGame.Session("joined", "chess", false, 7L,
                        List.of("session.ready", "boot.completed", "virus.cleared")),
                new SaveGame.Script(java.util.Map.of("s1_desktop", 1L), java.util.Map.of(), java.util.Set.of()),
                new SaveGame.Speech(List.of(), 0),
                new SaveGame.PersonaRef("http://127.0.0.1:25503", "", "记忆归 25503", null));
    }

    @Test
    @DisplayName("第一次登录即开户：目录名是 uuid，profile 里同时留可读 slug")
    void ensureCreatesAccount(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("nori.fan@example.com");

        assertThat(p.email()).isEqualTo("nori.fan@example.com");
        assertThat(AccountIds.isUuid(p.uuid())).as("目录名必须是 32 位十六进制").isTrue();
        assertThat(p.slug()).as("slug 只为可读性保留").isEqualTo("nori-fan-example-com");
        assertThat(Files.isDirectory(dir.resolve("accounts").resolve(p.uuid()))).isTrue();
        assertThat(Files.isRegularFile(
                dir.resolve("accounts").resolve(p.uuid()).resolve("profile.json"))).isTrue();
        assertThat(p.memoryId()).as("记忆 id 收敛成 uuid").isEqualTo(p.uuid());
    }

    @Test
    @DisplayName("★ 大小写/空白变体是同一个账号（不能因 A@b 与 a@b 建两份档）")
    void caseVariantsSameAccount(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile a = store.ensure("Someone@Example.COM");
        AccountStore.Profile b = store.ensure("  someone@example.com  ");

        assertThat(b.uuid()).isEqualTo(a.uuid());
        assertThat(store.list()).hasSize(1);
    }

    @Test
    @DisplayName("再登录一次会刷新 lastSeenAt，但不重复建账号、不改 uid")
    void touchExists(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile first = store.ensure("a@b.co");
        Thread.sleep(5);
        AccountStore.Profile second = store.ensure("a@b.co");

        assertThat(second.uuid()).isEqualTo(first.uuid());
        assertThat(second.createdAt()).isEqualTo(first.createdAt());
        assertThat(second.lastSeenAt()).isNotEqualTo(first.lastSeenAt());
    }

    @Test
    @DisplayName("★ 两封都能规整成同一 slug 的邮件，也必须各得一个 uuid（旧实现的撞车问题）")
    void similarEmailsGetDistinctUuids(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile first = store.ensure("a.b@c.de");
        AccountStore.Profile second = store.ensure("a+b@c.de");

        assertThat(first.slug()).as("slug 可以撞，无所谓").isEqualTo(second.slug());
        assertThat(second.uuid()).as("uuid 一定不撞").isNotEqualTo(first.uuid());
        assertThat(store.list()).hasSize(2);
        assertThat(store.profileByEmail("a.b@c.de").orElseThrow().uuid()).isEqualTo(first.uuid());
        assertThat(store.profileByEmail("a+b@c.de").orElseThrow().uuid()).isEqualTo(second.uuid());
    }

    @Test
    @DisplayName("索引里能按邮件反查到 uuid（登录热路径）")
    void manifestLookup(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("Look.Me@Example.com");

        assertThat(store.manifest().byEmail("look.me@example.com")).get()
                .satisfies(e -> assertThat(e.uuid()).isEqualTo(p.uuid()));
        assertThat(store.manifest().byUuid(p.uuid())).get()
                .satisfies(e -> assertThat(e.email()).isEqualTo("look.me@example.com"));
        assertThat(Files.isRegularFile(dir.resolve("manifest.json"))).isTrue();
    }

    @Test
    @DisplayName("没有存档时：save() 空、列表里 hasSave=false（不能假装有）")
    void noSaveYet(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");

        assertThat(store.save(p.uuid())).isEmpty();
        assertThat(store.list()).singleElement()
                .satisfies(a -> {
                    assertThat(a.hasSave()).isFalse();
                    assertThat(a.bytes()).isZero();
                    assertThat(a.facts()).isZero();
                    assertThat(a.memoryBytes()).isZero();
                    assertThat(a.archived()).isFalse();
                });
    }

    @Test
    @DisplayName("存档往返：写进去能原样读出来（facts 顺序保持）")
    void saveRoundTrip(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.uuid(), sample());

        SaveGame back = store.save(p.uuid()).orElseThrow();
        assertThat(back.schemaVersion()).isEqualTo(SaveGame.CURRENT_SCHEMA);
        assertThat(back.session().phase()).isEqualTo("joined");
        assertThat(back.session().facts()).containsExactly(
                "session.ready", "boot.completed", "virus.cleared");
        assertThat(store.list()).singleElement()
                .satisfies(a -> {
                    assertThat(a.hasSave()).isTrue();
                    assertThat(a.facts()).isEqualTo(3);
                    assertThat(a.bytes()).isPositive();
                });
    }

    @Test
    @DisplayName("备份：多份快照累加，且不动当前存档")
    void backupAccumulates(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.uuid(), sample());

        assertThat(store.backup(p.uuid()).ok()).isTrue();
        Thread.sleep(1100);   // 备份名带秒级时间戳，隔开一秒才有两份
        assertThat(store.backup(p.uuid()).ok()).isTrue();

        assertThat(store.backups(p.uuid())).hasSize(2);
        assertThat(store.save(p.uuid())).as("当前存档还在").isPresent();
    }

    @Test
    @DisplayName("没有存档时备份要明确失败（不是静默建一个空备份）")
    void backupWithoutSaveFails(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        assertThat(store.backup(p.uuid()).ok()).isFalse();
        assertThat(store.backups(p.uuid())).isEmpty();
    }

    @Test
    @DisplayName("★ 删除：存档没了，但 _bak 里留着副本；记忆不动")
    void deleteKeepsCopy(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.uuid(), sample());

        assertThat(store.deleteSave(p.uuid()).ok()).isTrue();
        assertThat(store.save(p.uuid())).isEmpty();
        assertThat(Files.isRegularFile(store.dirOf(p.uuid()).resolve("save.json"))).isFalse();
        assertThat(Files.isDirectory(store.dirOf(p.uuid()))).as("账号目录本身要留着").isTrue();

        assertThat(store.archiveRoot().resolve("deleted")).as("副本必须留下来")
                .isDirectoryContaining(f -> f.getFileName().toString().startsWith(p.uuid()));
    }

    @Test
    @DisplayName("★ 归档：整个账号目录挪走，但**再登录要拿回同一个 uuid**")
    void archiveMovesDirectoryButKeepsUuid(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.uuid(), sample());

        assertThat(store.archive(p.uuid()).ok()).isTrue();
        assertThat(store.list()).as("归档后不再出现在账号列表").isEmpty();
        assertThat(Files.isDirectory(store.dirOf(p.uuid()))).isFalse();
        assertThat(store.archiveRoot()).isDirectoryContaining(
                f -> f.getFileName().toString().startsWith(p.uuid()));

        AccountStore.Profile again = store.ensure("a@b.co");
        assertThat(again.uuid()).as("★ 换 uuid 的话归档副本就永远找不回来了").isEqualTo(p.uuid());
        assertThat(store.save(again.uuid())).as("重建的是空档").isEmpty();
    }

    @Test
    @DisplayName("slug 规整化（只为可读性，不再决定目录名）")
    void slugRules() {
        assertThat(AccountStore.slugOf("a@b.co")).isEqualTo("a-b-co");
        assertThat(AccountStore.slugOf("Nori.Fan+1@Example.COM")).isEqualTo("nori-fan-1-example-com");
        assertThat(AccountStore.slugOf("--weird--@x.y")).isEqualTo("weird-x-y");
        assertThat(AccountStore.slugOf("")).isEqualTo("anon");
        assertThat(AccountStore.slugOf("!!!")).isEqualTo("anon");
    }

    @Test
    @DisplayName("坏档不阻断列表（读坏了只影响那一行）")
    void corruptSaveIsSkipped(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        Files.writeString(store.dirOf(p.uuid()).resolve("save.json"), "{ 这不是 JSON");

        assertThat(store.save(p.uuid())).isEmpty();
        assertThat(store.list()).as("账号本身还在，只是没存档").hasSize(1);
        assertThat(store.list().get(0).hasSave()).isFalse();
    }

    @Test
    @DisplayName("索引丢了也能靠扫目录找回账号（manifest 不是真相）")
    void worksWithoutManifest(@TempDir Path dir) throws Exception {
        AccountStore first = new AccountStore(dir);
        AccountStore.Profile p = first.ensure("lost@index.co");
        Files.deleteIfExists(dir.resolve("manifest.json"));

        AccountStore restarted = new AccountStore(dir);
        AccountStore.Profile again = restarted.ensure("lost@index.co");

        assertThat(again.uuid()).as("不能因为索引丢了就当成新账号").isEqualTo(p.uuid());
        assertThat(restarted.manifest().byEmail("lost@index.co")).isPresent();
    }
}
