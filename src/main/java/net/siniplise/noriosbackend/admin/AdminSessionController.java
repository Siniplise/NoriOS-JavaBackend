package net.siniplise.noriosbackend.admin;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.save.AccountStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** 当前活动账户：看是谁占着世界、必要时解锁（清会话但不删档）。 */
@RestController
@RequestMapping("/api/admin")
public class AdminSessionController {

    private final ObjectProvider<SessionRuntime> sessionProvider;
    private final ObjectProvider<AccountStore> storeProvider;
    private final ObjectProvider<ConfigLoader.Loaded> configProvider;
    private final Instant startedAt = Instant.now();

    public AdminSessionController(ObjectProvider<SessionRuntime> sessionProvider,
                                  ObjectProvider<AccountStore> storeProvider,
                                  ObjectProvider<ConfigLoader.Loaded> configProvider) {
        this.sessionProvider = sessionProvider;
        this.storeProvider = storeProvider;
        this.configProvider = configProvider;
    }

    /** 活动账号摘要（不含存档内容，详细内容走账户详情）。 */
    public static Map<String, Object> activeSummary(SessionRuntime session, AccountStore store) {
        if (session == null || session.activeAccount() == null) {
            return null;
        }
        String uuid = session.activeAccount();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uuid", uuid);
        m.put("email", store == null ? null : store.profile(uuid).map(AccountStore.Profile::email).orElse(null));
        m.put("worldId", session.activeWorldId());
        m.put("worldEpoch", session.activeWorldEpoch());
        m.put("lastSeenAt", store == null ? null
                : store.profile(uuid).map(AccountStore.Profile::lastSeenAt).orElse(null));
        return m;
    }

    @GetMapping(value = "/session", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> session() {
        SessionRuntime session = sessionProvider.getIfAvailable();
        AccountStore store = storeProvider.getIfAvailable();
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("active", activeSummary(session, store));
        body.put("startedAt", startedAt.toString());
        Map<String, Object> ports = new LinkedHashMap<>();
        if (loaded != null) {
            ports.put("game", loaded.config().ports().game());
            ports.put("admin", loaded.config().ports().admin());
        }
        body.put("ports", ports);
        return Mono.just(body);
    }

    /**
     * 解除活动账户锁：只是关闭当前会话（先自动存档，再清内存世界），**不删存档**。
     * 用于「另一个账号登录被 409 拒绝」时腾位置。
     */
    @PostMapping(value = "/session/unlock", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> unlock() {
        SessionRuntime session = sessionProvider.getIfAvailable();
        AccountStore store = storeProvider.getIfAvailable();
        if (session == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("ok", false, "message", "会话服务没起来")));
        }
        Map<String, Object> was = activeSummary(session, store);
        if (was == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("wasActive", null);
            body.put("message", "当前没有活动账户");
            return Mono.just(ResponseEntity.ok(body));
        }
        return Mono.fromCallable(() -> {
                    session.closeWorld().get(10, TimeUnit.SECONDS);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("ok", true);
                    body.put("wasActive", was);
                    body.put("message", "已解除活动账户（" + was.get("email") + " 的存档已保存）");
                    return ResponseEntity.ok(body);
                })
                .onErrorResume(e -> Mono.just(ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Map.of("ok", false, "message", "解除失败：" + e.getMessage()))))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }
}
