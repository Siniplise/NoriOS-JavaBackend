package net.siniplise.noriosbackend.mod;

import tools.jackson.databind.JsonNode;

/**
 * "现在该谁动"的判定。
 *
 * <h2>为什么这一条值得单独做扩展点</h2>
 * 2026-11-15 那天排查"她不动 / 前端僵住"，最后落到的根因有四个，**三个都在这条链上**：
 * <ul>
 *   <li>`phase=attack` 时行动者是 `attackerIndex`，但 `block` 相位是**被攻击方**
 *       —— 一开始按 attackerIndex 判，整局反向；</li>
 *   <li>揭示动画期间帧还是旧的 ⇒ 按旧帧判出"轮到她"⇒ 抢跑 ⇒ 死锁；</li>
 *   <li>前端 `isMyTurn` 与我们算出的一致才算"能操作"，不一致时两边都不动。</li>
 * </ul>
 * 意味着：**这是最常需要改、也最容易改错的一处**。让它可替换，
 * 修起来就不必重新编译主程序、不必回归全量。
 *
 * <h2>实现注意</h2>
 * 纯函数：只读 {@code gameState}，不要读全局状态、不要打日志（每帧都调）。
 * 返回 {@code null} 表示"这个局面里没人该动"（如结算中、游戏已结束）。
 */
@FunctionalInterface
public interface TurnPolicy {

    /**
     * @param gameState 上游该卡带的局面块
     * @return 该行动玩家的下标；没人在等则为 {@code null}
     */
    Integer actingIndex(JsonNode gameState);
}
