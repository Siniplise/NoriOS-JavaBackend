package net.siniplise.noriosbackend.arcade.turn;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.game.cakeduel.CakeduelPosition;
import net.siniplise.noriosbackend.game.cakeduel.CakeduelRules;
import net.siniplise.noriosbackend.game.driver.GameStatePatcher;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 蛋糕对决的回合翻译器：本地 {@code state} → 问大脑的请求；大脑回复 → {@code play} 指令。
 *
 * <p>只做<b>翻译</b>：合法动作、observation、id → action 的映射全部交给
 * {@link CakeduelPosition}（与 JS 侧 {@code nori_game.js#buildCakeduel} 对齐过的那份），
 * 这里再拼一遍只会多出一份会漂移的副本。
 *
 * <h2>局面在 {@code state.game}，不在顶层</h2>
 * 与象棋不同，蛋糕对决的 runtime state 是
 * {@code {config, game, settings, tutorial, lastError}} —— 局面在 {@code game} 这一层
 * （2026-11-14 抓包实测，见 {@link GameStatePatcher#stateKeys()}）。
 * 只认 {@code state.gameState} 的话它永远是空的 ⇒ 她一整局不动。
 * 这里用同一份键名清单，并且额外接受"已经平铺好的局面"，测试与手工调用都不用先包一层。
 *
 * <h2>"轮到她"的判据（照抄 {@code GameDriverService} 的 cakeduel 分支）</h2>
 * <ol>
 *   <li>{@link CakeduelRules#currentForAgent} 从 {@code phase + attackerIndex} 推出
 *       {@code phase} 与 {@code actor}；</li>
 *   <li>{@link CakeduelRules.Phase#isAgentTurn()}：{@code actor == CakeduelRules.AGENT_INDEX}
 *       且这一轮还没结束（{@code bout_end} / {@code actor < 0} 都不算）；</li>
 *   <li>{@link CakeduelPosition#from} 的 {@code agentIndex} 用 {@code CakeduelRules.AGENT_INDEX}。</li>
 * </ol>
 * <b>注意 {@code actor} 不等于 {@code attackerIndex}</b>：{@code block} 相位要在被攻击方那边格挡，
 * {@code pick} 相位看 {@code pickPhaseEffects[0].player} —— 这些 {@code actingIndex} 已经算好了。
 *
 * <p>驱动层还有一道"质疑揭示动画静默窗口"（{@code challenge_made} → {@code cakeHoldUntil}），
 * 那是<b>帧时序</b>状态：它来自 transition.events，不在 {@code gameState} 里。
 * planner 只拿到局面，无法也不该复刻它；等待由投递层负责，
 * 到点后会拿最新局面再问一次 —— 所以这里只判局面。
 *
 * <h2>命令的形状</h2>
 * {@code {"type":"play","action":{...}}}，{@code action} 是<b>对象</b>
 * （{@code CakeduelEngine#applyAction} 读的是 {@code cmd.get("action").get("type")}）：
 * <pre>
 *   claim → {"action":{"type":"claim","handIndices":[i],"claim":"soldier"}}
 *   pick  → {"action":{"type":"pick","pickIndices":[i]}}
 *   pass / challenge / concede → {"action":{"type":"pass"}} …
 * </pre>
 * 这些形状由 {@link CakeduelPosition#toCommands} 产出，这里直接复用。
 *
 * <p>大脑回的 {@code actions} 是<b>合法动作 id</b>：{@code claim:i} / {@code pick:i} /
 * {@code pass} / {@code challenge} / {@code concede}（不是 {@code "attack"} 这种相位名）。
 * 一次只取第一个合法 id —— 引擎一次只推进一拍。
 */
@Component
public class CakeduelTurnPlanner implements TurnPlanner {

    static final String CARTRIDGE_ID = "cakeduel";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * 上一次 {@link #plan} 用的局面。
     *
     * <p>为什么需要：{@link #toCommand} 只拿得到 reply，而 {@code claim:i} 里的 {@code i}
     * 只是手牌下标，要翻成引擎认的 {@code claim} 牌名必须看那份手牌
     * （{@code CakeduelEngine#makeClaim} 会用 {@code claimOptions(...).contains(claim)} 校验）。
     * 同一回合里 {@code plan → 问大脑 → toCommand} 共用这一份快照，与
     * {@code GameDriverService#onCardReply} 传 {@code pos} 是同一个做法。
     *
     * <p>{@code volatile}：{@code toCommand} 跑在 reactor 的回调线程上，不保证与 {@code plan} 同线程。
     * 单卡带单 runtime，回合之间不会重叠；万一局面在思考期间推进了，过期的 claim 会被引擎按
     * "牌不在手牌/不可宣称"拒掉，不会静默打错牌。
     */
    private volatile CakeduelPosition lastPosition;

    @Override
    public String cartridgeId() {
        return CARTRIDGE_ID;
    }

    @Override
    public Optional<GameTurnRequest> plan(TurnContext ctx) {
        Optional<CakeduelPosition> pos = positionOf(ctx == null ? null : ctx.state());
        if (pos.isEmpty()) {
            // 轮不到她：清掉快照，免得下一个回合的 toCommand 拿旧手牌去翻 claim
            lastPosition = null;
            return Optional.empty();
        }
        CakeduelPosition position = pos.get();
        lastPosition = position;
        return Optional.of(position.toRequest(ctx.directive()));
    }

    @Override
    public Optional<ObjectNode> toCommand(JsonNode reply) {
        if (reply == null || !reply.isObject()) {
            return Optional.empty();
        }
        // ok 不为 true 是"她没答上来"，不是"她选择不动"：两种都不发指令，
        // 但前者调用方要记一笔（见 TurnPlanner 的契约）。
        if (!TurnContext.bool(reply, "ok", false)) {
            return Optional.empty();
        }
        List<String> ids = actionIds(reply.get("actions"));
        if (ids.isEmpty()) {
            return Optional.empty();
        }

        CakeduelPosition pos = lastPosition;
        if (pos == null) {
            // 没先 plan 过 ⇒ 不知道她的手牌。这时只有"不需要手牌"的动作还能发；
            // 用一份空局面做过滤最保守：claim/pick 会被丢掉，pass/concede 留着。
            pos = CakeduelPosition.from(MAPPER.createObjectNode(), null, CakeduelRules.AGENT_INDEX);
        }
        List<Map<String, Object>> cmds = pos.toCommands(ids);
        if (cmds.isEmpty()) {
            return Optional.empty();
        }
        JsonNode cmd = MAPPER.valueToTree(cmds.get(0));
        return cmd instanceof ObjectNode obj ? Optional.of(obj) : Optional.empty();
    }

    // ── 判定（包内可见，测试直接钉这几条口径）───────────────────────────

    /**
     * 从完整 runtime state 里取出蛋糕对决的局面。
     *
     * <p>先按 {@link GameStatePatcher#stateKeys()} 找 {@code gameState}/{@code game}；
     * 找不到再看是不是已经平铺好的局面（有 {@code phase} 或 {@code players}）。
     * 空对象不算局面 —— 挂载时上游会给一个空壳，把它当局面问会白花一次推理。
     */
    static Optional<JsonNode> gameOf(JsonNode state) {
        if (state == null || !state.isObject()) {
            return Optional.empty();
        }
        for (String key : GameStatePatcher.stateKeys()) {
            JsonNode game = state.get(key);
            if (game != null && game.isObject() && !game.isEmpty()) {
                return Optional.of(game);
            }
        }
        if (state.has("phase") || state.has("players")) {
            return Optional.of(state);
        }
        return Optional.empty();
    }

    /**
     * 现在轮到她了吗？是就给出该用的相位。
     *
     * @param gameState <b>局面本身</b>（{@code state.game} 那一层），不是完整 runtime state
     */
    static Optional<CakeduelRules.Phase> agentPhase(JsonNode gameState) {
        CakeduelRules.Phase phase = CakeduelRules.currentForAgent(gameState);
        if (phase == null || !phase.isAgentTurn()) {
            return Optional.empty();
        }
        return Optional.of(phase);
    }

    /**
     * 完整 state → 她这一步该用的局面；轮不到她 / 局面不完整时 {@code empty}。
     *
     * <p>这就是 {@link #plan} 的全部判定，抽出来是为了能在测试里绕开 LLM 直接钉。
     */
    static Optional<CakeduelPosition> positionOf(JsonNode state) {
        Optional<JsonNode> game = gameOf(state);
        if (game.isEmpty()) {
            return Optional.empty();
        }
        return agentPhase(game.get())
                .map(phase -> CakeduelPosition.from(game.get(), phase, CakeduelRules.AGENT_INDEX));
    }

    private static List<String> actionIds(JsonNode actions) {
        if (actions == null || !actions.isArray() || actions.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode item : actions) {
            // 非字符串（模型偶尔给对象）直接跳过：asString() 对容器会抛
            if (item != null && item.isString() && !item.asString().isBlank()) {
                ids.add(item.asString());
            }
        }
        return ids;
    }
}
