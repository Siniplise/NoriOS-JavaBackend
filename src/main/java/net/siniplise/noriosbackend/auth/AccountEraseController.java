package net.siniplise.noriosbackend.auth;

import java.util.Map;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.save.AccountStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 账户级操作：目前只有「抹除 Nori 的记忆」的 HTTP 兜底入口。
 *
 * <p>游戏内「重置系统」走 WS 的 {@code reset_my_web_world}；这里给脚本/排障用，
 * 两边调的是同一个 {@link SessionRuntime#eraseWorld(String)}。
 *
 * <p>只能抹除**当前活动账号**：否则 A 的 cookie 可以在 B 活动期间把 B 的世界删掉。
 */
@RestController
@RequestMapping("/api/account")
public class AccountEraseController {

    private static final String REASON = "抹除 Nori 的记忆（HTTP）";

    private final ObjectProvider<AccountStore> storeProvider;
    private final ObjectProvider<SessionRuntime> sessionProvider;

    public AccountEraseController(ObjectProvider<AccountStore> storeProvider,
                                  ObjectProvider<SessionRuntime> sessionProvider) {
        this.storeProvider = storeProvider;
        this.sessionProvider = sessionProvider;
    }

    @PostMapping("/erase")
    public Mono<ResponseEntity<Map<String, Object>>> erase(ServerWebExchange exchange) {
        AccountStore store = storeProvider.getIfAvailable();
        SessionRuntime session = sessionProvider.getIfAvailable();
        if (store == null || session == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "code", "not_ready", "message", "账号或会话还没就绪")));
        }
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "code", "unauthenticated", "message", "请先登录")));
        }
        String uuid = who.get().uuid();
        String active = session.activeAccount();
        if (!uuid.equals(active)) {
            return Mono.just(ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("ok", false, "code", "ACCOUNT_IN_USE", "message", "当前登录的不是活动账号，请重新登录后再试")));
        }
        return Mono.fromCompletionStage(session.eraseWorld(REASON))
                .map(worldId -> ResponseEntity.ok(Map.<String, Object>of("ok", true, "worldId", worldId)))
                .onErrorResume(e -> Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("ok", false, "code", "erase_failed",
                                "message", e.getMessage() == null ? e.toString() : e.getMessage()))));
    }
}
