package net.siniplise.noriosbackend.save;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.auth.AccountAuth;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 当前登录账号的存档：存 / 读 / 备份 / 删除。
 *
 * <h2>为什么每个端点都要再查一次 cookie</h2>
 * `LoginGate` 只拦 HTTP 入口，WebSocket 那条通道没拦（见那个类的说明）。
 * 所以"谁在存这份档"必须由每个写端点自己确认——**不能假设调用方一定过了闸门**。
 * 少这一道，绕过登录的人就能把进度写到别人名下。
 *
 * <h2>一个账号一份档</h2>
 * 这里没有槽位号：账号即槽位。要"同一个人的多个进度"是另一个需求
 * （现有的 {@code /api/admin/saves/{slot}} 还在，那是给排障/测试用的）。
 *
 * <h2>不含记忆</h2>
 * 按用户 2026-11-01 的决定：**存档只带 world 与 fact**，记忆仍归人格服务（25503）统一持有。
 * 所以这里不复制 {@code nori_llm_state.json}——
 * 也就意味着"换个邮箱登录"仍然是同一个她，只是游戏进度不同。要改成按账号隔离记忆，
 * 必须先给 25503 加一个"导入 state"的入口（现在没有）。
 */
@RestController
@RequestMapping("/api/saves")
public class AccountSaveController {

    private static final Logger log = LoggerFactory.getLogger(AccountSaveController.class);

    private final AccountStore store;
    private final SessionRuntime session;
    private final ConfigLoader.Loaded loaded;

    public AccountSaveController(AccountStore store, SessionRuntime session, ConfigLoader.Loaded loaded) {
        this.store = store;
        this.session = session;
        this.loaded = loaded;
    }

    /** 概览：这份账号有没有档、最近备份有哪些。 */
    @GetMapping
    public Mono<ResponseEntity<Map<String, Object>>> info(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(unauthorized());
        }
        AccountStore.Profile p = who.get();
        SaveGame game = store.save(p.uuid()).orElse(null);
        Map<String, Object> body = base(p);
        body.put("save", summarize(game));
        body.put("backups", store.backups(p.uuid()));
        return Mono.just(ResponseEntity.ok(body));
    }

    /** 把当前会话存进这个账号。 */
    @PostMapping
    public Mono<ResponseEntity<Map<String, Object>>> save(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(unauthorized());
        }
        AccountStore.Profile p = who.get();
        return Mono.fromFuture(session.snapshot()).flatMap(life -> Mono
                .fromFuture(session.scriptSnapshot())
                .flatMap(script -> Mono.fromFuture(session.speechSnapshot())
                .map(speech -> {
                    SaveGame game = build(life, script, speech, p.uuid());
                    store.putSave(p.uuid(), game);
                    log.info("save: 账号 {} 已存档（phase={} facts={}）",
                            p.email(), life.phase(), life.facts().size());
                    Map<String, Object> body = base(p);
                    body.put("ok", true);
                    body.put("save", summarize(game));
                    return ResponseEntity.ok(body);
                })));
    }

    /** 从账号读档，恢复进当前会话。 */
    @PostMapping("/load")
    public Mono<ResponseEntity<Map<String, Object>>> load(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(unauthorized());
        }
        AccountStore.Profile p = who.get();
        var game = store.save(p.uuid());
        if (game.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "这个账号还没有存档")));
        }
        return Mono.fromFuture(session.restoreFrom(game.get()))
                // ★ 必须 thenReturn 而不是 map：restoreFrom 返回的是 CompletableFuture<Void>，
                //   完成值是 null，而 `Mono.fromFuture` 遇到 null 会变成**空完成**
                //   ⇒ 客户端拿到 200 + 空 body，看起来像"读了但什么都没发生"。
                .thenReturn(game.get())
                .map(saved -> {
                    Map<String, Object> body = base(p);
                    body.put("ok", true);
                    body.put("save", summarize(saved));
                    log.info("save: 账号 {} 已读档（savedAt={}）", p.email(), saved.savedAt());
                    return ResponseEntity.ok(body);
                });
    }

    /** 手工备份一份（不覆盖现有档）。 */
    @PostMapping("/backup")
    public Mono<ResponseEntity<Map<String, Object>>> backup(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(unauthorized());
        }
        AccountStore.Profile p = who.get();
        AccountStore.OpOk r = store.backup(p.uuid());
        Map<String, Object> body = base(p);
        body.put("ok", r.ok());
        body.put("message", r.message());
        body.put("backups", store.backups(p.uuid()));
        return Mono.just(r.ok() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body));
    }

    /** 删除这个账号的存档（**先复制一份到 _bak/deleted/**，见 AccountStore）。 */
    @PostMapping("/delete")
    public Mono<ResponseEntity<Map<String, Object>>> delete(ServerWebExchange exchange) {
        var who = AccountAuth.who(exchange, store);
        if (who.isEmpty()) {
            return Mono.just(unauthorized());
        }
        AccountStore.Profile p = who.get();
        AccountStore.OpOk r = store.deleteSave(p.uuid());
        Map<String, Object> body = base(p);
        body.put("ok", r.ok());
        body.put("message", r.message());
        return Mono.just(r.ok() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body));
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    private SaveGame build(net.siniplise.noriosbackend.lifecycle.LifecycleMachine.Snapshot life,
                           net.siniplise.noriosbackend.store.ScriptStateSnapshot script,
                           SaveGame.Speech speech,
                           String uuid) {
        return SaveGame.of(1, "0.1.0-SNAPSHOT",
                loaded.config().upstreams().gameExe(), "unknown", "Nori.Web.noai.exe",
                new SaveGame.Session(life.phase(), life.cartridge(), life.ended(),
                        life.seq(), List.copyOf(life.facts())),
                SaveGame.Script.from(script),
                speech,
                // E9：人格/记忆由本进程按账户持有（accounts/<uuid>/persona/state.json），存档里只留指针
                new SaveGame.PersonaRef("in-process", "",
                        "记忆归本进程人格（按账户）持有，本存档只含 world 与 fact",
                        store.profile(uuid).map(AccountStore.Profile::memoryId).orElse(null)));
    }

    private static Map<String, Object> base(AccountStore.Profile p) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", Map.of("email", p.email(), "uuid", p.uuid(), "slug", p.slug()));
        return body;
    }

    private static Map<String, Object> summarize(SaveGame game) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("exists", game != null);
        if (game != null) {
            m.put("savedAt", game.savedAt());
            m.put("phase", game.session().phase());
            m.put("cartridge", game.session().cartridge());
            m.put("facts", game.session().facts().size());
            m.put("schema", game.schemaVersion());
        }
        return m;
    }

    private static ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(401).body(Map.of("ok", false, "error", "未登录"));
    }
}
