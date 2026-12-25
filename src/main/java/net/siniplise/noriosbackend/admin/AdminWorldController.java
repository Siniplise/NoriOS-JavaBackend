package net.siniplise.noriosbackend.admin;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.save.AccountStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** 当前活动账号的世界概览：页面顶部与「世界」视图用。没有活动账户返回 {@code {active:null}}。 */
@RestController
@RequestMapping("/api/admin/world")
public class AdminWorldController {

    private final ObjectProvider<SessionRuntime> sessionProvider;
    private final ObjectProvider<AccountStore> storeProvider;
    private final AdminAccountService service;

    public AdminWorldController(ObjectProvider<SessionRuntime> sessionProvider,
                                ObjectProvider<AccountStore> storeProvider,
                                AdminAccountService service) {
        this.sessionProvider = sessionProvider;
        this.storeProvider = storeProvider;
        this.service = service;
    }

    @GetMapping(value = "/overview", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> overview() {
        return Mono.fromCallable(() -> {
            SessionRuntime session = sessionProvider.getIfAvailable();
            AccountStore store = storeProvider.getIfAvailable();
            String uuid = session == null ? null : session.activeAccount();
            Map<String, Object> body = new LinkedHashMap<>();
            if (uuid == null || store == null) {
                body.put("active", null);
                return body;
            }
            Optional<Map<String, Object>> detail = service.detail(uuid);
            if (detail.isEmpty()) {
                body.put("active", null);
                return body;
            }
            Map<String, Object> d = detail.get();
            AccountStore.Profile p = store.profile(uuid).orElse(null);
            Map<String, Object> active = new LinkedHashMap<>();
            active.put("uuid", uuid);
            active.put("email", p == null ? null : p.email());
            active.put("worldId", p == null ? null : p.worldId());
            active.put("worldEpoch", p == null ? null : p.worldEpoch());
            active.put("lastSeenAt", p == null ? null : p.lastSeenAt());
            active.put("save", d.get("save"));
            active.put("persona", d.get("persona"));
            Object backups = d.get("backups");
            active.put("backups", backups instanceof java.util.Collection<?> c ? c.size() : 0);
            body.put("active", active);
            return body;
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }
}
