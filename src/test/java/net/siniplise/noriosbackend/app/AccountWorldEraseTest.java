package net.siniplise.noriosbackend.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.save.AccountStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 账户 × 世界 1:1 的「抹除」语义（S6）：抹掉的是世界 + 人格，账号外壳与 epoch 留下。
 *
 * <p>不启 Spring、不启人格服务：eraseWorld 在 personaService 为空时跳过内存改名，
 * 测的是文件层与 epoch 真的动了。
 */
class AccountWorldEraseTest {

    @Test
    @DisplayName("eraseWorld：persona/save 删除、epoch +1、账号仍可登录（activeAccount 保留）")
    void eraseWorldKeepsAccountButWipesWorld(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile profile = store.ensure("erase@example.com");
        String uuid = profile.uuid();
        assertThat(profile.worldEpoch()).isEqualTo(1);

        SessionRuntime runtime = new SessionRuntime("erase-test");
        try {
            runtime.attachAccounts(store);
            runtime.openWorld(uuid).get(5, TimeUnit.SECONDS);

            Path persona = store.personaStateFile(uuid);
            Files.createDirectories(persona.getParent());
            Files.writeString(persona, "{}");
            Files.writeString(store.dirOf(uuid).resolve("save.json"), "{\"schemaVersion\":1}");

            String worldId = runtime.eraseWorld("测试抹除").get(5, TimeUnit.SECONDS);

            assertThat(worldId).isEqualTo(profile.worldId());
            assertThat(runtime.activeAccount()).isEqualTo(uuid);
            assertThat(store.profile(uuid)).isPresent();
            assertThat(store.profile(uuid).orElseThrow().worldEpoch()).isEqualTo(2);
            assertThat(Files.exists(persona)).isFalse();
            assertThat(store.save(uuid)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("eraseWorld：未登录直接拒绝，不碰任何账号数据")
    void eraseWorldWithoutAccountIsRejected(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        SessionRuntime runtime = new SessionRuntime("erase-test");
        try {
            runtime.attachAccounts(store);
            assertThatThrownBy(() -> runtime.eraseWorld("测试").get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("未登录");
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("resetPersona：只删人格目录，账号与世界存档/epoch 不动")
    void resetPersonaOnlyRemovesPersona(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile profile = store.ensure("persona@example.com");
        String uuid = profile.uuid();
        Path persona = store.personaStateFile(uuid);
        Files.createDirectories(persona.getParent());
        Files.writeString(persona, "{\"memories\":[]}");

        store.erasePersona(uuid);

        assertThat(Files.exists(persona)).isFalse();
        assertThat(store.profile(uuid)).isPresent();
        assertThat(store.profile(uuid).orElseThrow().worldEpoch()).isEqualTo(1);
    }
}
