package net.siniplise.noriosbackend.save;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 记忆快照仓库。
 *
 * <p>三条必须钉住的性质：
 * ① 写进去能读出来（且 state 与 meta 都落盘）；
 * ② **取不到人格状态时不许覆盖旧快照** —— 用空记忆盖掉真记忆是最坏的失败方式；
 * ③ 记忆落在**账号目录里面**（{@code accounts/<uuid>/memory/}），归档才只用搬一次。
 */
class MemoryStoreTest {

    @Test
    @DisplayName("写入后 state / meta 都在，字节数与 meta 对得上")
    void writeAndRead(@TempDir Path dir) throws Exception {
        var store = new MemoryStore(dir);
        String json = "{\"memories\":[1,2,3],\"facts\":[]}";

        assertThat(store.writeSnapshot("abc123", "a@b.co", json)).isTrue();
        Path mem = dir.resolve("accounts").resolve("abc123").resolve("memory");
        assertThat(Files.isRegularFile(mem.resolve("state.json"))).isTrue();
        assertThat(Files.isRegularFile(mem.resolve("meta.json"))).isTrue();
        assertThat(dir.resolve("abc123")).as("不能又建一个和 accounts 平级的目录").doesNotExist();

        assertThat(store.readState("abc123")).hasValueSatisfying(v -> assertThat(v).isEqualTo(json));
        assertThat(store.bytesOf("abc123")).isEqualTo(json.getBytes(StandardCharsets.UTF_8).length);
        assertThat(store.metaOf("abc123")).get()
                .satisfies(m -> {
                    assertThat(m.accountSlug()).isEqualTo("a@b.co");
                    assertThat(m.memoryId()).isEqualTo("abc123");
                    assertThat(m.ok()).isTrue();
                });
    }

    @Test
    @DisplayName("★ 取不到人格状态 ⇒ 返回 false，且**不覆盖**已有快照")
    void failedFetchKeepsOldSnapshot(@TempDir Path dir) {
        var store = new MemoryStore(dir, () -> {
            throw new IllegalStateException("人格状态不可用");
        });
        store.writeSnapshot("m1", "a@b.co", "{\"keep\":true}");

        boolean ok = store.snapshot("m1", "a@b.co");

        assertThat(ok).isFalse();
        assertThat(store.readState("m1")).as("旧快照必须还在")
                .hasValueSatisfying(v -> assertThat(v).contains("keep"));
    }

    @Test
    @DisplayName("memoryId 为空 / 没有状态来源 ⇒ 什么都不做（不报错）")
    void noopCases(@TempDir Path dir) {
        var store = new MemoryStore(dir);
        assertThat(store.snapshot(null, "a@b.co")).isFalse();
        assertThat(store.snapshot("m1", "a@b.co")).as("没有状态来源就不能拉").isFalse();
        assertThat(store.writeSnapshot("m1", "a@b.co", "")).isFalse();
        assertThat(store.list()).isEmpty();
    }

    @Test
    @DisplayName("超过上限的记忆拒绝写入（防止把别的东西当记忆存进来）")
    void rejectsOversized(@TempDir Path dir) {
        var store = new MemoryStore(dir);
        String huge = "x".repeat(9 * 1024 * 1024);
        assertThat(store.writeSnapshot("big", "a@b.co", huge)).isFalse();
        assertThat(store.exists("big")).isFalse();
    }

    @Test
    @DisplayName("多个 memoryId 互不干扰（同一账号将来挂多周目靠这个）")
    void multipleMemoryIds(@TempDir Path dir) {
        var store = new MemoryStore(dir);
        store.writeSnapshot("week1", "a@b.co", "{\"n\":1}");
        store.writeSnapshot("week2", "a@b.co", "{\"n\":2}");

        assertThat(store.list()).containsExactly("week1", "week2");
        assertThat(store.readState("week1")).hasValueSatisfying(v -> assertThat(v).contains("\"n\":1"));
        assertThat(store.readState("week2")).hasValueSatisfying(v -> assertThat(v).contains("\"n\":2"));
    }
}
