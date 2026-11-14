package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 卡带引擎注册表：{@code cartridgeId → CartridgeEngine}。
 *
 * <p>目前内置 cakeduel。chat/manifold.web 还没有服务端状态机（它们是"只持有状态"的
 * 卡带，dispatch 一律 committed:false）。以后棋盘/猜词/画画要真打时，在这里注册即可，
 * 不需要改 WS 层。
 */
@Component
public class CartridgeRegistry {

    private final Map<String, CartridgeEngine> engines = new LinkedHashMap<>();

    public CartridgeRegistry() {
        register(new CakeduelEngine());
        // 象棋：规则全部复用 game/chess/（Board + MoveGen + San，共 800+ 行），
        // ChessEngine 只负责协议与 state 形状。
        register(new ChessEngine());
    }

    /** @return false = id 已被占用（先注册的优先） */
    public boolean register(CartridgeEngine engine) {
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
