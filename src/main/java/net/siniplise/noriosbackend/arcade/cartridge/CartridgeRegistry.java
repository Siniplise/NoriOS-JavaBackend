package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 卡带引擎注册表：{@code cartridgeId → CartridgeEngine}。
 *
 * <p>目前内置 cakeduel / chess / pictionary / codenames 四个服务端状态机。
 * chat/manifold.web 还没有服务端状态机（它们是"只持有状态"的卡带，dispatch 一律
 * committed:false）。以后新游戏要真打时，在这里注册即可，不需要改 WS 层。
 */
@Component
public class CartridgeRegistry {

    private final Map<String, CartridgeEngine> engines = new LinkedHashMap<>();

    public CartridgeRegistry() {
        // 构造器只走 private 的 put：register 可被子类重写，构造期调用它会提前逃逸 this。
        put(new CakeduelEngine());
        // 象棋：规则全部复用 game/chess/（Board + MoveGen + San，共 800+ 行），
        // ChessEngine 只负责协议与 state 形状。
        put(new ChessEngine());
        // 你画我猜：出题/猜词/轮换/结束，词库 zh/en 各 325 条内嵌，patches 对齐前端 reducer。
        put(new PictionaryEngine());
        // 代号：idle 时 gameState=null（发牌在 startGame），PRNG 与上游不同，
        // 要精确复现上游局面走 restore 命令。
        put(new CodenamesEngine());
    }

    /** @return false = id 已被占用（先注册的优先） */
    public boolean register(CartridgeEngine engine) {
        return put(engine);
    }

    /** 注册的落点：给构造器与 {@link #register} 共用，private 不可覆盖。 */
    private boolean put(CartridgeEngine engine) {
        if (engine == null || engine.cartridgeId() == null || engine.cartridgeId().isBlank()) {
            return false;
        }
        return engines.putIfAbsent(engine.cartridgeId(), engine) == null;
    }

    /** 没实现服务端状态机时返回 null。 */
    public CartridgeEngine engine(String cartridgeId) {
        return cartridgeId == null ? null : engines.get(cartridgeId);
    }

    public boolean has(String cartridgeId) {
        return engine(cartridgeId) != null;
    }

    public Set<String> ids() {
        return Set.copyOf(engines.keySet());
    }
}
