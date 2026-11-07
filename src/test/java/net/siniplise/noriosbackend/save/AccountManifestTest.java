package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 账号索引（{@code data/manifest.json}）。
 *
 * <p>钉的四件事：**邮件是键且要规范化**、**反查要能拿到邮件**、
 * **索引坏了不能把服务带崩**、**重建索引不能丢掉"已归档"**。
 */
class AccountManifestTest {

    @Test
    @DisplayName("写入后能按邮件和 uuid 双向查到")
    void upsertAndLookup(@TempDir Path dir) {
        var m = new AccountManifest(dir);
        String uuid = AccountIds.newUuid();

        m.upsert("Nori.Fan@Example.COM", uuid, "2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z");

        assertThat(m.byEmail("nori.fan@example.com")).get()
                .satisfies(e -> {
                    assertThat(e.uuid()).isEqualTo(uuid);
                    assertThat(e.email()).as("统一存小写，免得同一人两条").isEqualTo("nori.fan@example.com");
                    assertThat(e.active()).isTrue();
                });
        assertThat(m.byUuid(uuid)).get()
                .satisfies(e -> assertThat(e.email()).isEqualTo("nori.fan@example.com"));
        assertThat(Files.isRegularFile(dir.resolve("manifest.json"))).isTrue();
    }

    @Test
    @DisplayName("重新登录不改开户时间，只更新最近活动")
    void upsertKeepsCreatedAt(@TempDir Path dir) {
        var m = new AccountManifest(dir);
        String uuid = AccountIds.newUuid();
        m.upsert("a@b.co", uuid, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z");
        m.upsert("a@b.co", uuid, "2030-01-01T00:00:00Z", "2026-02-02T00:00:00Z");

        assertThat(m.byEmail("a@b.co")).get()
                .satisfies(e -> {
                    assertThat(e.createdAt()).isEqualTo("2026-01-01T00:00:00Z");
                    assertThat(e.lastSeenAt()).isEqualTo("2026-02-02T00:00:00Z");
                });
    }

    @Test
    @DisplayName("落盘后换一个实例还能读回来（不是只存在内存里）")
    void persistsAcrossInstances(@TempDir Path dir) {
        String uuid = AccountIds.newUuid();
        new AccountManifest(dir).upsert("keep@me.co", uuid, "c", "l");

        var again = new AccountManifest(dir);
        assertThat(again.byEmail("keep@me.co")).get()
                .satisfies(e -> assertThat(e.uuid()).isEqualTo(uuid));
    }

    @Test
    @DisplayName("★ 索引文件坏了：不抛异常，按空索引继续")
    void corruptFileDoesNotThrow(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("manifest.json"), "{ 这不是 JSON");

        var m = new AccountManifest(dir);

        assertThat(m.size()).isZero();
        assertThat(m.byEmail("a@b.co")).isEmpty();
    }

    @Test
    @DisplayName("重建索引：把已归档的条目留下来（不能因为目录搬走了就忘掉这个人）")
    void reindexKeepsArchived(@TempDir Path dir) {
        var m = new AccountManifest(dir);
        String gone = AccountIds.newUuid();
        String live = AccountIds.newUuid();
        m.upsert("gone@x.co", gone, "c1", "l1");
        m.markArchived(gone);
        m.upsert("live@x.co", live, "c2", "l2");

        int n = m.reindex(List.of(
                new AccountManifest.Entry("live@x.co", live, "c2", "l3", "active", null)));

        assertThat(n).isEqualTo(2);
        assertThat(m.byEmail("gone@x.co")).get()
                .satisfies(e -> {
                    assertThat(e.uuid()).isEqualTo(gone);
                    assertThat(e.active()).isFalse();
                });
        assertThat(m.byEmail("live@x.co")).get()
                .satisfies(e -> assertThat(e.lastSeenAt()).isEqualTo("l3"));
    }

    @Test
    @DisplayName("同一 uuid 被另一封邮件占用时，撤掉旧条目（反查不能指向别人）")
    void uuidReassigned(@TempDir Path dir) {
        var m = new AccountManifest(dir);
        String uuid = AccountIds.newUuid();
        m.upsert("first@x.co", uuid, "c", "l");
        m.upsert("second@x.co", uuid, "c", "l");

        assertThat(m.byUuid(uuid)).get()
                .satisfies(e -> assertThat(e.email()).isEqualTo("second@x.co"));
        assertThat(m.size()).isEqualTo(1);
    }
}
