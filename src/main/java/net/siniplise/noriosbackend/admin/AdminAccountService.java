package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.save.AccountStore;
import net.siniplise.noriosbackend.save.SaveGame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 管理页的账号/世界数据汇总：只读详情 + 按账号抹除。
 *
 * <p>页面上的「账户」「世界」两块都从这里取数，避免前端自己拼 {@code data/accounts/...}
 * 的文件细节（版本一改就显示错）。
 */
@Component
public class AdminAccountService {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountService.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final AccountStore store;
    private final SessionRuntime session;

    public AdminAccountService(AccountStore store,
                               ObjectProvider<SessionRuntime> sessionProvider) {
        this.store = store;
        this.session = sessionProvider.getIfAvailable();
    }

    /** 账号列表（管理页表格）：在原有存档摘要上补 worldId / worldEpoch / 活动锁。 */
    public List<Map<String, Object>> list() {
        String current = session == null ? null : session.activeAccount();
        return store.list().stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("email", a.email());
            m.put("uuid", a.uuid());
            m.put("slug", a.slug());
            m.put("createdAt", a.createdAt());
            m.put("lastSeenAt", a.lastSeenAt());
            m.put("hasSave", a.hasSave());
            m.put("savedAt", a.savedAt());
            m.put("phase", a.phase());
            m.put("facts", a.facts());
            m.put("bytes", a.bytes());
            m.put("backups", a.backups());
            m.put("memoryBytes", a.memoryBytes());
            m.put("archived", a.archived());
            AccountStore.Profile p = store.profile(a.uuid()).orElse(null);
            m.put("worldId", p == null ? null : p.worldId());
            m.put("worldEpoch", p == null ? null : p.worldEpoch());
            m.put("personaExists", java.nio.file.Files.isRegularFile(store.personaStateFile(a.uuid())));
            m.put("personaBytes", sizeOf(store.personaStateFile(a.uuid())));
            m.put("worldBytes", a.bytes());
            m.put("active", a.uuid().equals(current));
            m.put("locked", current != null && !a.uuid().equals(current));
            return m;
        }).toList();
    }

    /** 单个账号详情：档案 + 世界存档摘要 + 人格摘要 + 备份。 */
    public Optional<Map<String, Object>> detail(String id) {
        Optional<AccountStore.Profile> found = store.profile(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccountStore.Profile p = found.get();
        String current = session == null ? null : session.activeAccount();
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("email", p.email());
        profile.put("uuid", p.uuid());
        profile.put("slug", p.slug());
        profile.put("createdAt", p.createdAt());
        profile.put("lastSeenAt", p.lastSeenAt());
        profile.put("memoryId", p.memoryId());
        profile.put("worldEpoch", p.worldEpoch());
        body.put("profile", profile);
        body.put("world", Map.of("id", p.worldId(), "epoch", p.worldEpoch()));
        body.put("active", p.uuid().equals(current));

        Map<String, Object> save = new LinkedHashMap<>();
        Optional<SaveGame> game = store.save(id);
        save.put("exists", game.isPresent());
        game.ifPresent(g -> {
            save.put("savedAt", g.savedAt());
            var s = g.session();
            save.put("phase", s == null ? null : s.phase());
            save.put("cartridgeId", s == null ? null : s.cartridge());
            save.put("ended", s == null ? null : s.ended());
            save.put("seq", s == null ? null : s.seq());
            save.put("facts", s == null ? List.of() : s.facts());
            save.put("script", g.script() == null ? null : g.script().toSnapshot());
            save.put("pendingSpeech", g.speech() == null ? 0 : g.speech().pending().size());
        });
        try {
            save.put("bytes", Files.size(store.dirOf(id).resolve("save.json")));
        } catch (IOException e) {
            save.put("bytes", 0L);
        }
        body.put("save", save);

        body.put("persona", personaSummary(store.personaStateFile(id)));
        body.put("backups", store.backups(id));
        List<Map<String, Object>> files = new ArrayList<>();
        addFile(files, "profile.json", store.dirOf(id).resolve("profile.json"));
        addFile(files, "persona/state.json", store.personaStateFile(id));
        addFile(files, "save.json", store.dirOf(id).resolve("save.json"));
        addFile(files, "save.bak.json", store.dirOf(id).resolve("save.bak.json"));
        body.put("files", files);
        return Optional.of(body);
    }

    /**
     * 抹除某个账号的世界与人格（账户=世界 1:1，不可恢复）。
     *
     * <p>只允许对**当前活动账号**执行：如果目标不是活动账号而进程里另有账号在用，
     * 由调用方先拦 409；若目标就是活动账号，先 {@code closeWorld}（会先自动存档再卸人格），
     * 再删数据并让 worldEpoch +1。**不自动重开世界**——管理端抹除后需要用户重新登录进 ColdOpen。
     */
    public AccountStore.OpOk eraseMemory(String id) {
        Optional<AccountStore.Profile> found = store.profile(id);
        if (found.isEmpty()) {
            return AccountStore.OpOk.fail("没有这个账号");
        }
        String current = session == null ? null : session.activeAccount();
        if (current != null && !current.equals(id)) {
            return AccountStore.OpOk.fail("另一个账号（" + current + "）正在使用，请先解除活动账户");
        }
        if (current != null && current.equals(id)) {
            try {
                session.closeWorld().get(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return AccountStore.OpOk.fail("关闭当前世界被中断，未抹除");
            } catch (Exception e) {
                return AccountStore.OpOk.fail("关闭当前世界失败，未抹除：" + e.getMessage());
            }
        }
        AccountStore.Profile after = store.eraseWorldData(id);
        log.warn("admin: 已抹除账号 {} 的世界与人格，worldEpoch → {}", id, after.worldEpoch());
        return new AccountStore.OpOk(true,
                "已抹除 " + after.email() + " 的世界状态、剧情 fact、人格记忆与备份；worldEpoch → "
                        + after.worldEpoch() + "（重新登录进入 ColdOpen）",
                Map.of("worldId", after.worldId(), "worldEpoch", after.worldEpoch()));
    }

    private Map<String, Object> personaSummary(Path stateFile) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean present = Files.isRegularFile(stateFile);
        out.put("exists", present);
        long bytes = 0;
        if (present) {
            try {
                bytes = Files.size(stateFile);
                JsonNode root = MAPPER.readTree(Files.readString(stateFile));
                JsonNode persona = root.path("persona");
                out.put("mood", persona.path("mood").asString(""));
                out.put("trust", persona.path("trust").asDouble(0));
                out.put("intimacy", persona.path("intimacy").asDouble(0));
                out.put("turns", root.path("turns").asInt(0));
                out.put("act", root.path("act").asInt(0));
                out.put("memories", root.path("memories").size());
                out.put("personaFacts", root.path("facts").size());
                out.put("card", root.path("card").asString(""));
                out.put("lastAt", root.path("lastAt").asLong(0));
            } catch (Exception e) {
                out.put("error", "读取人格状态失败：" + e.getMessage());
            }
        }
        out.put("bytes", bytes);
        return out;
    }

    private static long sizeOf(Path path) {
        try {
            return java.nio.file.Files.isRegularFile(path) ? java.nio.file.Files.size(path) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void addFile(List<Map<String, Object>> files, String name, Path path) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("exists", Files.isRegularFile(path));
        try {
            m.put("bytes", Files.isRegularFile(path) ? Files.size(path) : 0L);
        } catch (IOException e) {
            m.put("bytes", 0L);
        }
        files.add(m);
    }
}
