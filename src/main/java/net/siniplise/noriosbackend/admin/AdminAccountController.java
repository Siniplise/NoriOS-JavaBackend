package net.siniplise.noriosbackend.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.save.AccountMigrator;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 管理页的「账号与存档」：列出所有账号（邮件 + uuid），以及对**某一份**存档做备份 / 归档 / 删除。
 *
 * <h2>路径参数是 uuid，不是邮件</h2>
 * 目录名就是 uuid，这是唯一稳定的标识（邮件可以改、slug 可以撞）。
 * 页面上把 uuid 显示成短串，鼠标悬停看全串——排障时最有用的就是它，
 * 因为可以直接拿去 {@code data/accounts/<uuid>/} 里翻文件。
 *
 * <h2>三个动作的区别（页面上的三个按钮就是它们）</h2>
 * <table border="1">
 *   <caption>语义</caption>
 *   <tr><th>动作</th><th>做什么</th><th>能找回吗</th></tr>
 *   <tr><td>备份 backup</td>
 *       <td>把当前 {@code save.json} 复制成 {@code backups/save-<ts>.json}</td>
 *       <td>能，且可以有很多份</td></tr>
 *   <tr><td>归档 archive</td>
 *       <td>把**整个账号目录**（含记忆）挪到 {@code _bak/accounts/<uuid>-<ts>/}</td>
 *       <td>能；列表里消失，再登录会用**同一个 uuid** 重建空档</td></tr>
 *   <tr><td>删除 delete</td>
 *       <td>复制一份到 {@code _bak/accounts/deleted/} 之后删掉 {@code save.json}</td>
 *       <td>能（副本还在），但列表里那份进度没有了；**记忆不动**</td></tr>
 * </table>
 *
 * <p><b>为什么"删除"也要先复制</b>：这是页面上的一个按钮，误点一次不该让进度彻底消失。
 * 真正的"删干净"应该由人去 {@code _bak/} 里手动清——那种操作不该有一个一键入口。
 *
 * <h2>为什么不复用 {@code /api/admin/ops}</h2>
 * 那条是"对她本人"的动作（重置记忆/幕次）。这里是"对某一个账号的存档"，
 * 需要 id 参数、且作用对象是文件而不是她的人格状态。混在一起会让两个按钮组互相看不懂。
 */
@RestController
@RequestMapping("/api/admin/accounts")
public class AdminAccountController {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountController.class);

    private final AccountStore store;
    private final AccountMigrator migrator;

    public AdminAccountController(AccountStore store, AccountMigrator migrator) {
        this.store = store;
        this.migrator = migrator;
    }

    /** 所有账号（管理页表格）。 */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<AccountStore.AccountInfo>> list() {
        return Mono.just(store.list());
    }

    /** 某个账号的备份列表。 */
    @GetMapping(value = "/{id}/backups", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> backups(@PathVariable String id) {
        return Mono.just(Map.of("uuid", id, "backups", store.backups(id)));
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
            AccountStore.OpOk r = switch (action == null ? "" : action) {
                case "backup" -> store.backup(id);
                case "archive" -> store.archive(id);
                case "delete" -> store.deleteSave(id);
                default -> AccountStore.OpOk.fail("不认识的动作：" + action
                        + "（可用：backup / archive / delete）");
            };
            log.info("admin: 账号 {} 执行 {} → {}（{}）", id, action, r.ok(), r.message());
            Map<String, Object> body = Map.of("ok", r.ok(), "message", r.message());
            return r.ok() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    /**
     * 老布局迁移：{@code ?dry=1} 只看计划（默认），{@code dry=0} 真搬（会先全量备份）。
     *
     * <p>启动时已经会自动迁（见 {@code AccountMigrator.Boot}），这个端点是为了
     * ① 在迁之前先看一眼计划；② 启动参数关了自动迁移时手动补。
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
