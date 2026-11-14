package net.siniplise.noriosbackend.admin;

import java.util.Map;
import net.siniplise.noriosbackend.mod.ModRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * mod 状态查询。
 *
 * <h2>为什么必须有这个端点</h2>
 * mod 是"可选组件"，加载失败时我们**故意不中断启动**（见 {@link ModRegistry}）。
 * 但"不中断"如果不配一个"能看见失败"的入口，就变成了"静默失效"——
 * 用户装了个 mod 没生效，却以为程序有问题，开始从头查。
 *
 * <p>所以：失败一定要能被看见，而且要能一眼看出**是哪一步失败**
 * （版本不匹配 / 缺依赖 / onLoad 抛异常 / jar 里没声明实现）。
 */
@RestController
@RequestMapping("/api/admin/mods")
public class AdminModsController {

    private final ModRegistry mods;

    public AdminModsController(ModRegistry mods) {
        this.mods = mods;
    }

    @GetMapping
    public Mono<Map<String, Object>> list() {
        return Mono.just(mods.snapshot());
    }
}
