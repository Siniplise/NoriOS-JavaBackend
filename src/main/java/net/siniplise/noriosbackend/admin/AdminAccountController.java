package net.siniplise.noriosbackend.admin;

import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 管理页的「账号与存档」：列出所有邮箱，以及对**某一份**存档做备份 / 归档 / 删除。
 *
 * <h2>三个动作的区别（页面上的三个按钮就是它们）</h2>
 * <table border="1">
 *   <caption>语义</caption>
 *   <tr><th>动作</th><th>做什么</th><th>能找回吗</th></tr>
 *   <tr><td>备份 backup</td>
 *       <td>把当前 {@code save.json} 复制成 {@code backups/save-<ts>.json}</td>
 *       <td>能，且可以有很多份</td></tr>
 *   <tr><td>归档 archive</td>
 *       <td>把**整个账号目录**挪到 {@code _bak/accounts/<slug>-<ts>/}</td>
 *       <td>能；但账号会从列表消失（回来时是空档）</td></tr>
 *   <tr><td>删除 delete</td>
 *       <td>复制一份到 {@code _bak/accounts/deleted/} 之后删掉 {@code save.json}</td>
 *       <td>能（副本还在），但列表里那份进度没有了</td></tr>
 * </table>
 *
 * <p><b>为什么"删除"也要先复制</b>：这是页面上的一个按钮，误点一次不该让进度彻底消失。
 * 真正的"删干净"应该由人去 `_bak/` 里手动清——那种操作不该有一个一键入口。
 *
 * <h2>为什么不复用 {@code /api/admin/ops}</h2>
 * 那条是"对她本人"的动作（重置记忆/幕次）。这里是"对某一个账号的存档"，
 * 需要 slug 参数、且作用对象是文件而不是她的人格状态。混在一起会让两个按钮组互相看不懂。
 */
@RestController
@RequestMapping("/api/admin/accounts")
public class AdminAccountController {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountController.class);

    private final AccountStore store;

    public AdminAccountController(AccountStore store) {
        this.store = store;
    }

    /** 所有账号（管理页表格）。 */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<AccountStore.AccountInfo>> list() {
        return Mono.just(store.list());
    }

    /** 某个账号的备份列表。 */
    @GetMapping(value = "/{slug}/backups", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> backups(@PathVariable String slug) {
        return Mono.just(Map.of("slug", slug, "backups", store.backups(slug)));
    }

    /**
     * 对某份存档执行 backup / archive / delete。
     *
     * @return {@code {ok, message, extra}}
     */
    @PostMapping(value = "/{slug}/{action}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> act(@PathVariable String slug,
                                                         @PathVariable String action) {
        return Mono.fromCallable(() -> {
            AccountStore.OpOk r = switch (action == null ? "" : action) {
                case "backup" -> store.backup(slug);
                case "archive" -> store.archive(slug);
                case "delete" -> store.deleteSave(slug);
                default -> AccountStore.OpOk.fail("不认识的动作：" + action
                        + "（可用：backup / archive / delete）");
            };
            log.info("admin: 账号 {} 执行 {} → {}（{}）", slug, action, r.ok(), r.message());
            Map<String, Object> body = Map.of("ok", r.ok(), "message", r.message());
            return r.ok() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }
}
