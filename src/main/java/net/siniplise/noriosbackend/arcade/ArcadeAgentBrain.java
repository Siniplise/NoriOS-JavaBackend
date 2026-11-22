package net.siniplise.noriosbackend.arcade;

import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * 本地卡带模式下「她怎么走」的大脑。
 *
 * <h2>为什么单独一个接口，不复用 {@code game.GameBrain}</h2>
 * {@code GameBrain} 的契约是「帧流驱动 → 问 25503 → 回上游发指令」，它的
 * {@code GameTurnRequest} 里带着上游 frame 才有的上下文。本地卡带没有上游，
 * 手里只有一份 state；这里要的是最小形状：**给卡带 id + 局面，换一条命令**。
 *
 * <p>保持最小还带来一个好处：规则 AI、25503 转发、将来内嵌的本地 LLM，
 * 三者都能实现这一个接口，切换不用改调用方。
 *
 * <h2>错误语义</h2>
 * 失败一律 {@link Mono#error}，**不返回 null 冒充"没有动作"**。两类必须能分开：
 * <ul>
 *   <li>{@code Mono.empty()} —— 局面不需要她动（例如还没轮到她）；</li>
 *   <li>{@code Mono.error} —— 大脑坏了（超时/网络/JSON 解析不了/没注入），
 *       调用方要抛 {@link ArcadeAgentException} 并留详细日志。</li>
 * </ul>
 * 混成一个以后，"她为什么不动"会变成查不出原因的谜。
 */
public interface ArcadeAgentBrain {

    /**
     * 问一次。
     *
     * @param cartridgeId 卡带 id（cakeduel / chess / pictionary / codenames）
     * @param state       当前局面（引擎的 state，只读）
     * @return 一条可直接 dispatch 的命令；不需要她动时 {@code Mono.empty()}
     */
    Mono<JsonNode> nextCommand(String cartridgeId, JsonNode state);

    /**
     * 带画面地问一次（你画我猜她需要看图）。
     *
     * <p>默认实现直接忽略 {@code image} 交给两参版本 —— 这样规则 AI、转发实现都不用改。
     * 只有真正会看图的大脑（{@code LocalGameBrain}）覆盖它。
     *
     * @param image 裸 PNG 字节（不带 {@code data:} 前缀）；{@code null} 表示这一步没有画面
     */
    default Mono<JsonNode> nextCommand(String cartridgeId, JsonNode state, byte[] image) {
        return nextCommand(cartridgeId, state);
    }

    /** 把规则 AI 包成这个接口——供 {@code nori.arcade.agent=rules} 的对照模式使用。 */
    static ArcadeAgentBrain rules(CartridgeEngine engine) {
        return (cartridgeId, state) -> Mono.justOrEmpty(engine.agentCommand(state));
    }
}
