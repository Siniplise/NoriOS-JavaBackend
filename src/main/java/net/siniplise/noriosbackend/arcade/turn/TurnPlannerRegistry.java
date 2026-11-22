package net.siniplise.noriosbackend.arcade.turn;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 卡带 → 回合翻译器。没注册的卡带就是"她还不会玩这个"，不是错误。
 *
 * <p>用 Spring 收集所有 {@link TurnPlanner} 实现；也可以在测试里直接
 * {@code new TurnPlannerRegistry(List.of(new ChessTurnPlanner()))}。
 * 同一个 cartridgeId 注册两次会<b>直接抛</b>——静默覆盖会让"我改了个 planner 怎么没生效"
 * 变成一次漫长的排查。
 */
@Component
public class TurnPlannerRegistry {

    private final Map<String, TurnPlanner> byCartridge = new HashMap<>();

    public TurnPlannerRegistry(List<TurnPlanner> planners) {
        for (TurnPlanner p : planners) {
            TurnPlanner prev = byCartridge.put(p.cartridgeId(), p);
            if (prev != null) {
                throw new IllegalStateException(
                        "卡带 " + p.cartridgeId() + " 注册了两个回合翻译器：" + prev.getClass().getName()
                                + " 与 " + p.getClass().getName());
            }
        }
    }

    public Optional<TurnPlanner> find(String cartridgeId) {
        return cartridgeId == null ? Optional.empty() : Optional.ofNullable(byCartridge.get(cartridgeId));
    }

    /** 已注册的卡带，按 id 排序（日志与诊断用）。 */
    public List<String> cartridges() {
        return byCartridge.keySet().stream().sorted().toList();
    }

    public boolean supports(String cartridgeId) {
        return byCartridge.containsKey(cartridgeId);
    }
}
