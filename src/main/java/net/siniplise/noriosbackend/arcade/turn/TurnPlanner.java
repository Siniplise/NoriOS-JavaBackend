package net.siniplise.noriosbackend.arcade.turn;

import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一个卡带的"回合翻译器"：本地局面 → 问大脑的请求；大脑回复 → 她能 dispatch 的命令。
 *
 * <h2>为什么不直接复用 {@code GameDriverService}</h2>
 * 那个类是<b>帧流驱动</b>：它从上游 websocket 的帧里猜出局面，再决定要不要问大脑。
 * 本地运行时里没有上游帧，局面就在手上（{@code CartridgeRuntime.state()}），
 * 所以只借它的<b>翻译</b>部分（{@code *Position.toRequest}），不借它的驱动部分。
 *
 * <h2>两个方法的契约</h2>
 * <ul>
 *   <li>{@link #plan} 返回 {@code empty} = <b>现在不轮到她</b>（比如象棋轮到他走、
 *       寻宝轮到他给提示词）。这不是错误，调用方据此静默返回。</li>
 *   <li>{@link #toCommand} 返回 {@code empty} = 大脑说了话但<b>没有可执行动作</b>
 *       （比如她说"我在想"）。也不是错误。</li>
 * </ul>
 * 真正的失败用异常表达：大脑裂了抛 {@code ArcadeAgentException}，
 * planner 自己算不出局面就抛 {@code IllegalArgumentException} 带一句人话。
 */
public interface TurnPlanner {

    /** 卡带 id，与 {@code CartridgeRegistry} 一致。 */
    String cartridgeId();

    /** 现在轮到她了吗？是就给出请求。 */
    Optional<GameTurnRequest> plan(TurnContext ctx);

    /**
     * 把大脑的回复转成一条命令。
     *
     * @param reply {@code /game-turn} 的原始响应（含 {@code actions}/{@code clue}）
     * @return 可直接交给 {@code CartridgeRuntime.dispatch("agent", cmd)} 的命令；
     *         没有可执行动作时 {@code empty}
     */
    Optional<ObjectNode> toCommand(JsonNode reply);
}
