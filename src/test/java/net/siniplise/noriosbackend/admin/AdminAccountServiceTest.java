package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.save.AccountStore;
import net.siniplise.noriosbackend.save.SaveGame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 管理页的账号汇总（列表 / 详情 / 按账号抹除）不启 Spring，只喂临时目录。
 */
class AdminAccountServiceTest {

    private static SaveGame sample() {
        return SaveGame.of(1, "test", "http://127.0.0.1:4174", "unknown", "Nori.Web.noai.exe",
                new SaveGame.Session("joined", "chess", false, 7L,
                        List.of("session.ready", "boot.completed", "virus.cleared")),
                new SaveGame.Script(Map.of("s1_desktop", 1L), Map.of(), java.util.Set.of()),
                new SaveGame.Speech(List.of(), 0),
                new SaveGame.PersonaRef("", "", "自动存档", null));
    }

    private static ObjectProvider<SessionRuntime> provider(SessionRuntime runtime) {
        return new ObjectProvider<>() {
            @Override public SessionRuntime getObject() { return runtime; }
            @Override public SessionRuntime getObject(Object... args) { return runtime; }
            @Override public SessionRuntime getIfAvailable() { return runtime; }
            @Override public SessionRuntime getIfUnique() { return runtime; }
            @Override public Iterator<SessionRuntime> iterator() { return List.of(runtime).iterator(); }
        };
    }

    @Test
    @DisplayName("列表与详情：worldId/epoch、存档 facts、人格摘要都从账户目录读出来")
    void listAndDetailSummarizeAccount(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile p = store.ensure("detail@example.com");
        store.putSave(p.uuid(), sample());
        Path persona = store.personaStateFile(p.uuid());
        Files.createDirectories(persona.getParent());
        Files.writeString(persona, "{\"turns\":3,\"act\":2,"
                + "\"persona\":{\"trust\":0.5,\"intimacy\":0.2,\"mood\":\"neutral\"},"
                + "\"memories\":[{},{}],\"facts\":[{}],\"card\":\"印象\",\"lastAt\":123}");
        AdminAccountService service = new AdminAccountService(store, provider(null));

        List<Map<String, Object>> list = service.list();
        assertThat(list).hasSize(1);
        Map<String, Object> row = list.get(0);
        assertThat(row.get("worldId")).isEqualTo("w-" + p.uuid());
        assertThat(row.get("worldEpoch")).isEqualTo(1);
        assertThat(row.get("personaExists")).isEqualTo(true);
        assertThat((Long) row.get("personaBytes")).isPositive();
        assertThat(row.get("hasSave")).isEqualTo(true);

        Map<String, Object> detail = service.detail(p.uuid()).orElseThrow();
        assertThat(((Map<?, ?>) detail.get("profile")).get("email")).isEqualTo("detail@example.com");
        assertThat(((Map<?, ?>) detail.get("world")).get("id")).isEqualTo("w-" + p.uuid());
        Map<?, ?> save = (Map<?, ?>) detail.get("save");
        assertThat(save.get("phase")).isEqualTo("joined");
        assertThat(save.get("cartridgeId")).isEqualTo("chess");
        @SuppressWarnings("unchecked")
        List<String> facts = (List<String>) save.get("facts");
        assertThat(facts).containsExactly("session.ready", "boot.completed", "virus.cleared");
        Map<?, ?> personaOut = (Map<?, ?>) detail.get("persona");
        assertThat(personaOut.get("mood")).isEqualTo("neutral");
        assertThat(personaOut.get("turns")).isEqualTo(3);
        assertThat(personaOut.get("memories")).isEqualTo(2);
        assertThat(personaOut.get("personaFacts")).isEqualTo(1);
        assertThat(service.detail("no-such-uuid")).isEmpty();
    }

    @Test
    @DisplayName("抹除：活动账号先关世界再删档、epoch+1；另一个活动账号时拒绝")
    void eraseOnlyActiveAccount(@TempDir Path dir) throws Exception {
        AccountStore store = new AccountStore(dir);
        AccountStore.Profile a = store.ensure("a@example.com");
        AccountStore.Profile b = store.ensure("b@example.com");
        store.putSave(a.uuid(), sample());
        Path persona = store.personaStateFile(a.uuid());
        Files.createDirectories(persona.getParent());
        Files.writeString(persona, "{}");
        SessionRuntime runtime = new SessionRuntime("admin-test");
        try {
            runtime.attachAccounts(store);
            runtime.openWorld(a.uuid()).get(5, TimeUnit.SECONDS);
            AdminAccountService service = new AdminAccountService(store, provider(runtime));

            List<Map<String, Object>> rows = service.list();
            Map<String, Object> rowA = rows.stream().filter(r -> a.uuid().equals(r.get("uuid"))).findFirst().orElseThrow();
            Map<String, Object> rowB = rows.stream().filter(r -> b.uuid().equals(r.get("uuid"))).findFirst().orElseThrow();
            assertThat(rowA.get("active")).isEqualTo(true);
            assertThat(rowB.get("locked")).isEqualTo(true);

            AccountStore.OpOk refused = service.eraseMemory(b.uuid());
            assertThat(refused.ok()).isFalse();
            assertThat(refused.message()).contains("正在使用");
            assertThat(store.save(b.uuid())).isEmpty();

            AccountStore.OpOk erased = service.eraseMemory(a.uuid());
            assertThat(erased.ok()).isTrue();
            assertThat(runtime.activeAccount()).isNull();
            assertThat(store.profile(a.uuid()).orElseThrow().worldEpoch()).isEqualTo(2);
            assertThat(store.save(a.uuid())).isEmpty();
            assertThat(Files.exists(persona)).isFalse();
        } finally {
            runtime.close();
        }
    }

    @Test
    @DisplayName("没有 SessionRuntime 时也能列出账号（不报 NPE）")
    void listWorksWithoutSession(@TempDir Path dir) {
        AccountStore store = new AccountStore(dir);
        store.ensure("solo@example.com");
        AdminAccountService service = new AdminAccountService(store, provider(null));
        assertThat(service.list()).hasSize(1);
        assertThat(service.list().get(0).get("active")).isEqualTo(false);
    }
}
