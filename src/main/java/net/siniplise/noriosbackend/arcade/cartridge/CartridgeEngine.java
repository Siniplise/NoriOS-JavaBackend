package net.siniplise.noriosbackend.arcade.cartridge;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一个卡带的**服务端权威状态机**：初始 state、执行指令、下一手是谁。
 *
 * <h2>为什么和 {@code mod.CartridgePlugin} 分开</h2>
 * {@code CartridgePlugin} 是给 driver/大脑用的"该怎么想"三件套
 * （observe / toCommands / turnPolicy），输入是**局面**、输出是给 LLM 的文本与协议指令。
 * 这个接口是**服务端引擎**：拥有 state、执行 dispatch、产出 patches/events。
 * 两者输入输出完全不同，硬塞进一个接口会让 mod 作者同时背两套语义。
 *
 * <p>以后要让 mod 也能加"能真打的卡带"，把 {@code CartridgePlugin} 与这个接口
 * 组合在同一个实现类里即可（{@code NoriMod} 里注册），不需要改本接口。
 *
 * <h2>线程模型</h2>
 * 纯函数：{@code reduce} 不修改传入的 state，返回新 state。
 * 调用方（{@link net.siniplise.noriosbackend.arcade.CartridgeRuntime}）负责版本号、
 * JSON-Pointer patch 计算与广播。
 */
public interface CartridgeEngine {

    /** 卡带 id（与前端 `cartridgeId` 一致）。 */
    String cartridgeId();

    /** 新世界/新挂载时的初始 state（形状必须与前端 schema 对齐）。 */
    ObjectNode initialState();

    /**
     * 执行一条指令。
     *
     * @param state 当前权威 state（**只读**，实现内部自行 deepCopy）
     * @param actor 发起者：{@code "player"} 或 {@code "agent"}
     * @param cmd   前端/大脑给的指令对象（含 {@code type}）
     * @return 新 state + 回执 result + engine 事件
     * @throws CommandRejected 指令非法（对应协议 `command_rejected`）
     */
    ApplyResult reduce(JsonNode state, String actor, JsonNode cmd);

    /**
     * 她（agent）在当前局面下该发什么指令；{@code null} = 不该她动/局面结束。
     *
     * <p>本地模式没有外接大脑时，服务端靠它自动走完她的回合（见 HANDOFF §11）。
     */
    default JsonNode agentCommand(JsonNode state) {
        return null;
    }

    /** 兜底动作：轮到她但 {@link #agentCommand} 给不出/被拒时用（通常是 pass）。 */
    default JsonNode recoveryCommand(JsonNode state) {
        return null;
    }

    /** 当前该行动的玩家下标；-1 = 没人该动（仅供状态机内部与日志使用）。 */
    default int actingIndex(JsonNode state) {
        return -1;
    }

    /** 一次 reduce 的结果。事件是**未包装 version/index** 的原始事件。 */
    record ApplyResult(ObjectNode state, ObjectNode result, ArrayNode events) {
    }

    /** 指令被规则拒绝。消息会原样进 `dispatch_ack.error`。 */
    final class CommandRejected extends RuntimeException {
        public CommandRejected(String message) {
            super(message);
        }
    }
}
