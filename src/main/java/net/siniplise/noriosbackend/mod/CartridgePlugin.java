package net.siniplise.noriosbackend.mod;

import tools.jackson.databind.JsonNode;

/**
 * 一个卡带的"该怎么想"三件套。
 *
 * <h2>为什么是这三样</h2>
 * 看 `GameDriverService` 里四个卡带的分支，做的其实是同一件事的三步：
 * <ol>
 *   <li><b>该谁动</b> —— 从局面里算出行动者，和"她"比（{@link TurnPolicy}）</li>
 *   <li><b>该怎么描述</b> —— 把局面翻译成给大脑的观察文本（{@link #observe}）</li>
 *   <li><b>该怎么落子</b> —— 把大脑的选择翻译成协议指令（{@link #toCommands}）</li>
 * </ol>
 * 每个卡带的差别只在这三步的内容，不在骨架。所以接缝就切在这三处。
 *
 * <h2>★ 为什么不把"读局面"也抽象出来</h2>
 * 各卡带的局面结构完全不同（chess 是 FEN、cakeduel 是相位机、codenames 是回合记录），
 * 硬抽一个统一模型只会得到一个谁都装不下的 `Map&lt;String, Object&gt;`。
 * 所以接口收的是**原始 JsonNode**，由各实现自己解析 —— 复杂度留在它该在的地方。
 */
public interface CartridgePlugin {

    /** 卡带 id，必须与上游 `cartridgeId` 一致（如 `cakeduel`）。 */
    String cartridgeId();

    /** 给人看的名字。 */
    default String displayName() {
        return cartridgeId();
    }

    /**
     * 把局面翻译成给大脑看的观察文本。
     *
     * <p>这段话是 LLM 唯一的局面信息源，写得好不好直接决定它下得像不像人。
     * 内置实现的经验：**只说能改变决策的东西**（手牌、比分、相位、对方声明），
     * 不要贴原始 JSON（模型会开始逐字段复述）。
     *
     * @param gameState 上游 {@code runtimes[].state} 里该卡带的那一块
     * @param agentIndex 她是几号玩家
     */
    String observe(JsonNode gameState, int agentIndex);

    /**
     * 把大脑的选择翻译成协议指令（`{type:"play", ...}` 之类）。
     *
     * <p>返回空列表 = "这一步没落到合法动作上"，调用方会记一条日志然后放弃本回合，
     * 不会发半截指令 —— 半截指令会让前端卡在中间态。
     *
     * @param actions 大脑给出的动作意图
     */
    java.util.List<JsonNode> toCommands(java.util.List<String> actions);
}
