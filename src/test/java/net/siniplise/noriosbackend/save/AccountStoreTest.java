package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 账号 = 一个邮件 = 一份存档。
 *
 * <p>钉的三件事：**同一封邮件的各种写法必须落到同一个账号**、
 * **没有存档时不能假装有**、**归档/删除都必须留下能找回的副本**。
 */
class AccountStoreTest {

    private static SaveGame sample(Path unused) {
        return SaveGame.of(1, "test", "http://127.0.0.1:4174", "unknown", "Nori.Web.noai.exe",
                new SaveGame.Session("joined", "chess", false, 7L,
                        List.of("session.ready", "boot.completed", "virus.cleared")),
                new SaveGame.Script(java.util.Map.of("s1_desktop", 1L), java.util.Map.of(), java.util.Set.of()),
                new SaveGame.Speech(List.of(), 0),
                new SaveGame.PersonaRef("http://127.0.0.1:25503", "", "记忆归 25503", null));
    }

    @Test
    @DisplayName("第一次登录即开户：目录 + profile 都建好，slug 可读")
    void ensureCreatesAccount(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("nori.fan@example.com");

        assertThat(p.email()).isEqualTo("nori.fan@example.com");
        assertThat(p.slug()).isEqualTo("nori-fan-example-com");
        assertThat(Files.isDirectory(dir.resolve(p.slug()))).isTrue();
        assertThat(Files.isRegularFile(dir.resolve(p.slug()).resolve("profile.json"))).isTrue();
    }

    @Test
    @DisplayName("★ 大小写/空白变体是同一个账号（不能因 A@b 与 a@b 建两份档）")
    void caseVariantsSameAccount(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile a = store.ensure("Someone@Example.COM");
        AccountStore.Profile b = store.ensure("  someone@example.com  ");

        assertThat(b.slug()).isEqualTo(a.slug());
        assertThat(store.list()).hasSize(1);
    }

    @Test
    @DisplayName("再登录一次会刷新 lastSeenAt，但不重复建账号")
    void touchExists(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile first = store.ensure("a@b.co");
        Thread.sleep(5);
        AccountStore.Profile second = store.ensure("a@b.co");

        assertThat(second.slug()).isEqualTo(first.slug());
        assertThat(second.createdAt()).isEqualTo(first.createdAt());
        assertThat(second.lastSeenAt()).isNotEqualTo(first.lastSeenAt());
    }

    @Test
    @DisplayName("没有存档时：save() 空、列表里 hasSave=false（不能假装有）")
    void noSaveYet(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");

        assertThat(store.save(p.slug())).isEmpty();
        assertThat(store.list()).singleElement()
                .satisfies(a -> {
                    assertThat(a.hasSave()).isFalse();
                    assertThat(a.bytes()).isZero();
                    assertThat(a.facts()).isZero();
                });
    }

    @Test
    @DisplayName("存档往返：写进去能原样读出来（facts 顺序保持）")
    void saveRoundTrip(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.slug(), sample(dir));

        SaveGame back = store.save(p.slug()).orElseThrow();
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
        store.putSave(p.slug(), sample(dir));

        assertThat(store.backup(p.slug()).ok()).isTrue();
        Thread.sleep(1100);   // 备份名带秒级时间戳，隔开一秒才有两份
        assertThat(store.backup(p.slug()).ok()).isTrue();

        assertThat(store.backups(p.slug())).hasSize(2);
        assertThat(store.save(p.slug())).as("当前存档还在").isPresent();
    }

    @Test
    @DisplayName("没有存档时备份要明确失败（不是静默建一个空备份）")
    void backupWithoutSaveFails(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        assertThat(store.backup(p.slug()).ok()).isFalse();
        assertThat(store.backups(p.slug())).isEmpty();
    }

    @Test
    @DisplayName("★ 删除：存档没了，但 _bak 里留着副本")
    void deleteKeepsCopy(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.slug(), sample(dir));

        assertThat(store.deleteSave(p.slug()).ok()).isTrue();
        assertThat(store.save(p.slug())).isEmpty();
        assertThat(Files.isRegularFile(dir.resolve(p.slug()).resolve("save.json"))).isFalse();

        assertThat(store.archiveRoot().resolve("deleted")).as("副本必须留下来")
                .isDirectoryContaining(f -> f.getFileName().toString().startsWith(p.slug()));
    }

    @Test
    @DisplayName("★ 归档：整个账号目录挪走（列表里消失），_bak 里能找到")
    void archiveMovesDirectory(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        store.putSave(p.slug(), sample(dir));

        assertThat(store.archive(p.slug()).ok()).isTrue();
        assertThat(store.list()).as("归档后不再出现在账号列表").isEmpty();
        assertThat(Files.isDirectory(dir.resolve(p.slug()))).isFalse();
        assertThat(store.archiveRoot()).isDirectoryContaining(
                f -> f.getFileName().toString().startsWith(p.slug()));
    }

    @Test
    @DisplayName("slug 规整化：非字母数字折成 -，首尾不留 -，空串兜底 anon")
    void slugRules() {
        assertThat(AccountStore.slugOf("a@b.co")).isEqualTo("a-b-co");
        assertThat(AccountStore.slugOf("Nori.Fan+1@Example.COM")).isEqualTo("nori-fan-1-example-com");
        assertThat(AccountStore.slugOf("--weird--@x.y")).isEqualTo("weird-x-y");
        assertThat(AccountStore.slugOf("")).isEqualTo("anon");
        assertThat(AccountStore.slugOf("!!!")).isEqualTo("anon");
    }

    @Test
    @DisplayName("slug 撞车（不同邮件算出同一个目录名）时补哈希后缀，不覆盖别人的档")
    void slugCollisionGetsHash(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        // `a+b@c.de` 与 `a.b@c.de` 都可以规整成 a-b-c-de
        AccountStore.Profile first = store.ensure("a.b@c.de");
        AccountStore.Profile second = store.ensure("a+b@c.de");

        assertThat(second.slug()).as("第二封邮件必须换一个目录").isNotEqualTo(first.slug());
        assertThat(second.slug()).startsWith("a-b-c-de-");
        assertThat(store.list()).hasSize(2);
        assertThat(store.profile(first.slug()).orElseThrow().email()).isEqualTo("a.b@c.de");
        assertThat(store.profile(second.slug()).orElseThrow().email()).isEqualTo("a+b@c.de");
    }

    @Test
    @DisplayName("坏档不阻断列表（读坏了只影响那一行）")
    void corruptSaveIsSkipped(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("a@b.co");
        Files.writeString(dir.resolve(p.slug()).resolve("save.json"), "{ 这不是 JSON");

        assertThat(store.save(p.slug())).isEmpty();
        assertThat(store.list()).as("账号本身还在，只是没存档").hasSize(1);
        assertThat(store.list().get(0).hasSave()).isFalse();
    }
}
