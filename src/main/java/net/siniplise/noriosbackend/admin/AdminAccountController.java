package net.siniplise.noriosbackend.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.save.AccountMigrator;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 管理页的「账号与存档」：列出所有账号（邮件 + uuid），查看单个账号详情，
 * 以及对**某一份**存档做备份 / 归档 / 删除 / 抹除记忆。
 *
 * <h2>路径参数是 uuid，不是邮件</h2>
 * 目录名就是 uuid，这是唯一稳定的标识（邮件可以改、slug 可以撞）。
 *
 * <h2>动作的区别（页面上的按钮就是它们）</h2>
 * <table border="1">
 *   <caption>语义</caption>
 *   <tr><th>动作</th><th>做什么</th><th>能找回吗</th></tr>
 *   <tr><td>备份 backup</td>
 *       <td>把当前 {@code save.json} 复制成 {@code backups/save-<ts>.json}</td>
 *       <td>能，且可以有很多份</td></tr>
 *   <tr><td>归档 archive</td>
 *       <td>把**整个账号目录**（含人格）挪到 {@code _bak/accounts/<uuid>-<ts>/}</td>
 *       <td>能；再登录会用**同一个 uuid** 重建空档</td></tr>
 *   <tr><td>删除 delete</td>
 *       <td>复制一份到备份区之后删掉 {@code save.json}</td>
 *       <td>能（副本还在）；**人格与记忆不动**</td></tr>
 *   <tr><td>抹除 erase-memory</td>
 *       <td>删世界状态、剧情 fact、人格记忆、旧记忆快照与备份，worldEpoch +1</td>
 *       <td>**不能**（与游戏内「重置系统」同一动作）</td></tr>
 * </table>
 *
 * <p>{@code archive} / {@code delete} 与 {@code erase-memory} 都不允许在**账号正被使用**时动手：
 * 活动账号的 {@code archive/delete} 直接 409；{@code erase-memory} 只允许对当前活动账号执行
 * （会先关世界再删），进程里另有账号在用则 409。这样避免"文件删了、内存里还在写"。
 *
 * <h2>为什么不复用 {@code /api/admin/ops}</h2>
 * 那条是"对进程里当前世界"的动作；这里是"对某一个账号的存档"，需要 id 参数。
 */
@RestController
@RequestMapping("/api/admin/accounts")
public class AdminAccountController {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountController.class);

    private final AccountStore store;
    private final AccountMigrator migrator;
    private final AdminAccountService service;
    private final net.siniplise.noriosbackend.app.SessionRuntime session;

    public AdminAccountController(AccountStore store, AccountMigrator migrator,
                                  AdminAccountService service,
                                  ObjectProvider<net.siniplise.noriosbackend.app.SessionRuntime> sessionProvider) {
        this.store = store;
        this.migrator = migrator;
        this.service = service;
        this.session = sessionProvider.getIfAvailable();
    }

    /** 抹除请求：必须带确认口令与要抹除的 uuid（防误点/防打错账号）。 */
    public record EraseRequest(String confirm, String confirmUuid) {
    }

    /** 所有账号（管理页表格）。 */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<Map<String, Object>>> list() {
        return Mono.fromCallable(service::list)
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /** 单个账号详情：档案 + 世界存档摘要 + 人格摘要 + 备份 + 文件清单。 */
    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> detail(@PathVariable String id) {
        return Mono.fromCallable(() -> service.detail(id)
                        .map(ResponseEntity::ok)
                        .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("ok", false, "message", "没有这个账号：" + id))))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /** 某个账号的备份列表。 */
    @GetMapping(value = "/{id}/backups", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> backups(@PathVariable String id) {
        return Mono.just(Map.of("uuid", id, "backups", store.backups(id)));
    }

    /**
     * 抹除某个账号的世界与人格（不可恢复）。
     *
     * <p>必须带 {@code {"confirm":"YES","confirmUuid":"<uuid>"}}；两者缺一或 uuid 不匹配都不执行。
     */
    @PostMapping(value = "/{id}/erase-memory", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> eraseMemory(@PathVariable String id,
                                                                 @RequestBody(required = false) EraseRequest request) {
        String confirm = request == null ? null : request.confirm();
        String confirmUuid = request == null ? null : request.confirmUuid();
        if (!"YES".equals(confirm) || !id.equals(confirmUuid)) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(Map.of("ok", false,
                            "message", "缺少确认：请求体需要 {\"confirm\":\"YES\",\"confirmUuid\":\""
                                    + id + "\"}")));
        }
        return Mono.fromCallable(() -> {
            AccountStore.OpOk r = service.eraseMemory(id);
            log.warn("admin: 账号 {} 执行 erase-memory → {}（{}）", id, r.ok(), r.message());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", r.ok());
            body.put("message", r.message());
            if (r.extra() != null) {
                body.put("extra", r.extra());
            }
            if (!r.ok()) {
                boolean conflict = r.message() != null && r.message().contains("正在使用");
                return ResponseEntity.status(conflict ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST).body(body);
            }
            return ResponseEntity.ok(body);
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /**
     * 对某份存档执行 backup / archive / delete。
     *
     * @return {@code {ok, message, extra}}
     */
    @PostMapping(value = "/{id}/{action}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> act(@PathVariable String id,
                                                         @PathVariable String action) {
        return Mono.fromCallable(() -> {
            if (("archive".equals(action) || "delete".equals(action))
                    && session != null && id.equals(session.activeAccount())) {
                Map<String, Object> body = Map.of("ok", false,
                        "message", "这个账号正在使用，先退出登录（或在概览里解除活动账户）再操作");
                return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
            }
            AccountStore.OpOk r = switch (action == null ? "" : action) {
                case "backup" -> store.backup(id);
                case "archive" -> store.archive(id);
                case "delete" -> store.deleteSave(id);
                default -> AccountStore.OpOk.fail("不认识的动作：" + action
                        + "（可用：backup / archive / delete / erase-memory）");
            };
            log.info("admin: 账号 {} 执行 {} → {}（{}）", id, action, r.ok(), r.message());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", r.ok());
            body.put("message", r.message());
            if (r.extra() != null) {
                body.put("extra", r.extra());
            }
            return r.ok() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /**
     * 老布局迁移：{@code ?dry=1} 只看计划（默认），{@code dry=0} 真搬（会先全量备份）。
     */
    @PostMapping(value = "/migrate", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> migrate(@RequestParam(name = "dry", defaultValue = "1") int dry) {
        return Mono.fromCallable(() -> {
            var r = dry == 0 ? migrator.apply() : migrator.dryRun();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("applied", r.applied());
            body.put("needed", r.needed());
            body.put("backup", r.backup());
            body.put("plans", r.plans());
            body.put("warnings", r.warnings());
            body.put("summary", AccountMigrator.describe(r));
            log.info("admin: 迁移请求 dry={} ⇒ 已应用={} 计划 {} 条", dry, r.applied(), r.plans().size());
            return body;
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }
}
