package net.siniplise.noriosbackend.arcade.turn;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.siniplise.noriosbackend.game.GameTurnRequest;
import net.siniplise.noriosbackend.game.codenames.CodenamesClueSpec;
import net.siniplise.noriosbackend.game.codenames.CodenamesPosition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 森林寻宝（codenames）的回合翻译器：本地 {@code state} ⇄ 大脑 ⇄ 一条可 dispatch 的指令。
 *
 * <h2>她在这一局里有两副面孔</h2>
 * <ul>
 *   <li><b>给提示词</b>：{@code gameState.whoseTurnToGive == 她这一侧}，且上一轮已经结束
 *       （{@code history} 为空或末条 {@code endedBy != null}）。这一轮若还在进行中就不该再
 *       给一次词——引擎的 {@code submitClue} 只看 {@code whoseTurnToGive}，不看上一轮是否收尾，
 *       重复给词会把 {@code history} 顶掉一条，玩家会莫名其妙少一次猜牌。</li>
 *   <li><b>猜牌</b>：{@code gameState.current == 她这一侧}（本地帧的字段；语义是"刚猜完的人"，
 *       表示这一轮还在她手上）。上游 schema 没有 {@code current}，所以当它缺失时退回
 *       {@code history} 的权威判定：末条未结束且 {@code clueGiver != 她} ⇒ 轮到她猜。
 *       若 {@code clueGiver == 她}，说明她刚给完词、玩家正在猜，绝不能抢。</li>
 * </ul>
 *
 * <h2>侧别在 state 顶层</h2>
 * {@code counterpartSide} = 玩家（actor {@code "player"}），{@code agentSide} = 她
 * （actor {@code "agent"}）。两者都在 {@code gameState} 之外；这里同时接受回落到
 * {@code gameState} 里的同名字段（旧帧见过这种写法），最后再按 {@code A/B} 兜底。
 *
 * <h2>指令形状以引擎为准</h2>
 * <ul>
 *   <li>{@code submitGuess}：{@code {"type":"submitGuess","cell":0..24}}——引擎读的是
 *       <b>格子下标</b>，不是词（{@code CodenamesEngine#submitGuess} 只认 {@code cmd.cell}）；</li>
 *   <li>{@code submitClue}：{@code {"type":"submitClue","word":...,"count":...}}——平铺写法；
 *       引擎的 {@code clueNode} 明确兼容它（真实上游 reducer 用的是 {@code clue:{word,count}}，
 *       这里保留平铺是为了和本地引擎对齐）；</li>
 *   <li>{@code endTurn}：{@code {"type":"endTurn"}}。</li>
 * </ul>
 *
 * <p>接口只允许返回<b>一条</b>指令，所以一次回复里既有翻牌又有收手时，翻牌优先；收手会在
 * 下一次调用里由 {@code CodenamesPosition} 的连猜逻辑接手。
 */
@Component
public class CodenamesTurnPlanner implements TurnPlanner {

    static final String CARTRIDGE_ID = "codenames";

    /** 棋盘固定 5×5；引擎 {@code cellIndex} 的合法范围就是这里的两端。 */
    static final int BOARD_SIZE = 25;

    static final String PHASE_GAME_OVER = "GAME_OVER";

    static final String PHASE_SUDDEN_DEATH = "SUDDEN_DEATH";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Override
    public String cartridgeId() {
        return CARTRIDGE_ID;
    }

    @Override
    public Optional<GameTurnRequest> plan(TurnContext ctx) {
        if (ctx == null) {
            return Optional.empty();
        }
        JsonNode state = ctx.state();
        JsonNode gameState = gameStateOf(state);
        if (gameState == null || !gameState.isObject()) {
            return Optional.empty();
        }

        String phase = TurnContext.text(gameState, "phase");
        if (phase != null) {
            phase = phase.strip();
        }
        if (phase != null && PHASE_GAME_OVER.equalsIgnoreCase(phase)) {
            return Optional.empty();
        }

        String her = sideOf(state, gameState, "agent");
        String player = sideOf(state, gameState, "player");
        if (her == null || player == null) {
            return Optional.empty();
        }
        if (her.equals(player)) {
            // 两侧同号只有一种可能：帧是脏的。不动比乱动安全。
            return Optional.empty();
        }

        // ── 突然死亡：引擎不再接受给词/收手，只接受猜格子 ────────────────────
        // 这条分支必须在 NORMAL 的「给词 / 猜牌」之前：SD 时上一轮早已收尾（turnOpen=false），
        // 落到下面只会永远 empty，她一张都不翻、SD 卡死等玩家（Q86）。
        if (phase != null && PHASE_SUDDEN_DEATH.equalsIgnoreCase(phase)) {
            return planSuddenDeath(gameState, her, ctx);
        }

        JsonNode lastTurn = lastTurn(gameState);
        boolean turnOpen = lastTurn != null && isNull(lastTurn.get("endedBy"));
        boolean canGiveClue = phase == null || "NORMAL".equalsIgnoreCase(phase);
        // 引擎的 submitClue 只在 NORMAL 相位接受；突然死亡时再给词会被直接拒。

        // ── A. 她给提示词 ──────────────────────────────────────────────
        // 上一轮必须已经收尾；否则玩家还在猜，她再给一次词会把这一轮顶掉。
        if (!turnOpen && canGiveClue) {
            String toGive = TurnContext.text(gameState, "whoseTurnToGive");
            if (toGive != null && her.equalsIgnoreCase(toGive.strip())) {
                CodenamesClueSpec spec = CodenamesClueSpec.from(gameState, her);
                if (spec == null) {
                    // 没有可提示的目标（或 key 里找不到她这一侧）：这一轮不用她开口。
                    return Optional.empty();
                }
                return Optional.of(spec.toRequest(ctx.directive()));
            }
        }

        // ── B. 她猜牌 ──────────────────────────────────────────────────
        if (!turnOpen) {
            return Optional.empty();
        }
        if (her.equalsIgnoreCase(text(lastTurn, "clueGiver"))) {
            // 她刚给完词，轮到玩家猜；这局里她没有任何可用动作。
            return Optional.empty();
        }
        if (!looksLikeHerGuess(gameState, her)) {
            return Optional.empty();
        }

        CodenamesPosition position = CodenamesPosition.from(gameState);
        if (!position.hasOpenCells()) {
            // 没有未翻开的格：问她也只会得到空动作。
            return Optional.empty();
        }
        return Optional.of(position.toGuessRequest(clueOf(gameState), ctx.directive()));
    }

    @Override
    public Optional<ObjectNode> toCommand(JsonNode reply) {
        if (reply == null || !reply.isObject()) {
            return Optional.empty();
        }
        if (!TurnContext.bool(reply, "ok", false)) {
            // 大脑自报失败：这一轮就空着，等下一帧再问。
            return Optional.empty();
        }

        JsonNode actions = reply.get("actions");
        boolean hasActions = actions != null && actions.isArray();

        // 翻牌优先：猜牌是这一回合唯一的"推进"动作，收手可以下一帧再补。
        if (hasActions) {
            for (JsonNode action : actions) {
                Integer cell = cellOf(action);
                if (cell != null) {
                    ObjectNode cmd = MAPPER.createObjectNode();
                    cmd.put("type", "submitGuess");
                    cmd.put("cell", cell);
                    return Optional.of(cmd);
                }
            }
        }

        // 给词：clue 字段本身就是动作（给词模式的 legal 只有 id=clue）。
        ObjectNode clue = clueCommand(reply.get("clue"));
        if (clue != null) {
            return Optional.of(clue);
        }

        if (hasActions) {
            for (JsonNode action : actions) {
                if (action != null && action.isString()
                        && "end".equalsIgnoreCase(action.asString().strip())) {
                    ObjectNode cmd = MAPPER.createObjectNode();
                    cmd.put("type", "endTurn");
                    return Optional.of(cmd);
                }
            }
        }

        return Optional.empty();
    }

    // ── C. 突然死亡：她自主猜牌 ─────────────────────────────────────────

    /**
     * 突然死亡（SUDDEN_DEATH）阶段她该翻哪张。
     *
     * <p>旧 Node 由 {@code sdTick}（nori_game.js:660-758）在 SD 阶段自主出手；Java 侧 rules 模式走
     * {@code CodenamesEngine.agentCommand}（:1231），llm 模式走本规划器。修复前 plan() 只认
     * NORMAL 的「给词 / 猜牌」两条路，SD 时上一轮早已收尾（turnOpen=false）⇒ 永远
     * {@code Optional.empty()}，她一张都不翻，SD 卡死等玩家（Q86）。
     *
     * <p>能不能翻与引擎 {@code canGuessInSuddenDeath} 同一判据：key 取<b>对方</b>侧，
     * {@code key[other(her)]} 里还有未解的 AGENT 目标 ⇒ 她还能翻；一个都没有 ⇒ 不出手
     * （旧 Node 的 {@code codexRemaining().myLeft == 0} 即此意，nori_game.js:810-820）。
     */
    private Optional<GameTurnRequest> planSuddenDeath(JsonNode gameState, String her, TurnContext ctx) {
        int myLeft = suddenDeathTargets(gameState, other(her));
        if (myLeft <= 0) {
            return Optional.empty();
        }
        CodenamesPosition position = CodenamesPosition.from(gameState);
        if (!position.hasOpenCells()) {
            return Optional.empty();
        }
        String directive = ctx.directive() == null ? "" : ctx.directive();
        return Optional.of(new GameTurnRequest(
                CARTRIDGE_ID,
                suddenDeathObservation(gameState, position, her, myLeft),
                directive,
                position.suddenDeathLegalOptions(),
                1,
                false,
                null));
    }

    /** 某侧 key 行里还没解开的 AGENT 数（对齐 {@code CodenamesEngine.remainingAgents}）。 */
    static int suddenDeathTargets(JsonNode gameState, String side) {
        if (gameState == null || !gameState.isObject() || side == null) {
            return 0;
        }
        JsonNode key = gameState.get("key");
        JsonNode cells = gameState.get("cells");
        if (key == null || !key.isObject() || cells == null || !cells.isArray()) {
            return 0;
        }
        JsonNode row = key.get(side);
        if (row == null || !row.isArray()) {
            return 0;
        }
        int count = 0;
        int limit = Math.min(row.size(), cells.size());
        for (int i = 0; i < limit; i++) {
            JsonNode mine = row.get(i);
            if (mine == null || !mine.isString() || !"AGENT".equalsIgnoreCase(mine.asString())) {
                continue;
            }
            JsonNode cell = cells.get(i);
            JsonNode solvedBy = cell != null && cell.isObject() ? cell.get("solvedBy") : null;
            if (isNull(solvedBy)) {
                count++;
            }
        }
        return count;
    }

    private static String other(String side) {
        return "A".equalsIgnoreCase(side) ? "B" : "A";
    }

    /** 突然死亡阶段给大脑读的局面（仿旧 Node {@code buildCodenamesSdSpec} 的口径）。 */
    private static String suddenDeathObservation(JsonNode gameState, CodenamesPosition position, String her, int myLeft) {
        int hisLeft = suddenDeathTargets(gameState, her);
        List<CodenamesPosition.Cell> open = position.openCells();
        StringBuilder sb = new StringBuilder();
        sb.append("森林寻宝进入【突然死亡】：双方都**不能再给提示词**，改成各自直接去猜（照之前给过的提示词推测）。\n");
        sb.append("规则：猜中一张宝箱 → **你们团队**得分；**踩到浆果或怪兽 → 你们整局直接输**。每一步都是在赌。\n");
        sb.append("★ 谁还能猜：**你这边还剩宝箱才轮到你翻**；你的份额找齐后就只能说话引导他去找他剩下的。\n");
        sb.append("★ 现在：**你（Nori）这侧还剩 ").append(myLeft).append(" 个**宝箱；他那边还剩 ").append(hisLeft).append(" 个。\n");
        sb.append("还没翻开的词（").append(open.size()).append(" 个）：");
        List<String> words = new ArrayList<>();
        for (CodenamesPosition.Cell c : open) {
            words.add(c.text());
        }
        sb.append(String.join("、", words)).append("。\n");
        String clues = recentClues(gameState, her);
        if (!clues.isEmpty()) {
            sb.append("之前给过的提示词：").append(clues).append("。\n");
        }
        sb.append("**你并不知道哪张能猜中** —— 只能凭提示词和直觉去赌，不许装作知道答案。\n");
        sb.append("从下面的合法动作里挑一个格子（动作 id 形如 cell:N）。");
        return sb.toString();
    }

    /** 最近 8 条给过的提示词（谁给的 + 词 + 个数）。 */
    private static String recentClues(JsonNode gameState, String her) {
        JsonNode history = gameState.get("history");
        if (history == null || !history.isArray() || history.size() == 0) {
            return "";
        }
        List<String> out = new ArrayList<>();
        int from = Math.max(0, history.size() - 8);
        for (int i = from; i < history.size(); i++) {
            JsonNode turn = history.get(i);
            if (turn == null || !turn.isObject()) {
                continue;
            }
            JsonNode clue = turn.get("clue");
            if (clue == null || !clue.isObject()) {
                continue;
            }
            String word = text(clue, "word");
            if (word == null || word.isBlank()) {
                continue;
            }
            String giver = text(turn, "clueGiver");
            String who = giver != null && her != null && her.equalsIgnoreCase(giver.strip()) ? "你" : "他";
            out.add(who + "给过「" + word.strip() + "（" + clueCount(clue.get("count")) + " 个）」");
        }
        return String.join("；", out);
    }

    // ── state 解析 ────────────────────────────────────────────────────

    /**
     * 从外层 state 里找 {@code gameState}。
     *
     * <p>兼容三种喂法：标准 {@code {gameState:{...}}}、{@code {game:{...}}}、以及直接是
     * {@code gameState} 本身（单测和旧帧都这么给过）。
     */
    static JsonNode gameStateOf(JsonNode state) {
        if (state == null || !state.isObject()) {
            return null;
        }
        JsonNode nested = state.get("gameState");
        if (nested != null && nested.isObject()) {
            return nested;
        }
        JsonNode game = state.get("game");
        if (game != null && game.isObject()) {
            return game;
        }
        if (state.has("board") || state.has("whoseTurnToGive") || state.has("history")) {
            return state;
        }
        return null;
    }

    /**
     * 记者的侧别：{@code agent} / {@code player}。
     *
     * <p>顶层优先，其次 {@code gameState} 内同名，最后 A/B 兜底（与引擎默认一致：
     * 玩家 A、她 B）。大小写归一到 {@code A/B}。
     */
    static String sideOf(JsonNode state, JsonNode gameState, String actor) {
        String key = "agent".equals(actor) ? "agentSide" : "counterpartSide";
        String value = TurnContext.text(state, key);
        if (value == null) {
            value = TurnContext.text(gameState, key);
        }
        if (value == null) {
            value = "agent".equals(actor) ? "B" : "A";
        }
        String side = value.strip();
        if (side.isEmpty()) {
            return null;
        }
        return side.toUpperCase(Locale.ROOT);
    }

    /** {@code history} 的末条；没有（或不是对象）时返回 null。 */
    static JsonNode lastTurn(JsonNode gameState) {
        JsonNode history = gameState.get("history");
        if (history == null || !history.isArray() || history.isEmpty()) {
            return null;
        }
        JsonNode last = history.get(history.size() - 1);
        return last != null && last.isObject() ? last : null;
    }

    /**
     * 这一帧是不是轮到她猜。
     *
     * <p>{@code current} 存在时以它为准（任务确认的本地帧字段：等于她 ⇒ 她这回合还没完）；
     * 上游 schema 没有这个字段，缺失时退回 {@code history} 判定——走到这里时末条已经
     * 确认"未结束且不是她给词"，所以就是她猜。
     */
    private static boolean looksLikeHerGuess(JsonNode gameState, String her) {
        String current = TurnContext.text(gameState, "current");
        if (current == null || current.isBlank()) {
            return true;
        }
        return her.equalsIgnoreCase(current.strip());
    }

    /** 提示词：优先 {@code gameState.clue}（本地帧），缺失时回落到 {@code history} 末条。 */
    static CodenamesPosition.Clue clueOf(JsonNode gameState) {
        JsonNode node = gameState.get("clue");
        if (node == null || !node.isObject() || !node.has("word")) {
            JsonNode last = lastTurn(gameState);
            node = last == null ? null : last.get("clue");
        }
        if (node == null || !node.isObject()) {
            return null;
        }
        String word = TurnContext.text(node, "word");
        if (word == null || word.isBlank()) {
            return null;
        }
        return new CodenamesPosition.Clue(word.strip(), clueCount(node.get("count")));
    }

    /** {@code count}：数字直接取；字符串数字解析；"infinity" 与脏值按 1（{@code Clue} 只吃 int）。 */
    private static int clueCount(JsonNode count) {
        if (count == null || count.isNull()) {
            return 1;
        }
        if (count.isNumber()) {
            return Math.max(1, Math.min(9, count.asInt()));
        }
        if (count.isString()) {
            String raw = count.asString().strip();
            if ("infinity".equalsIgnoreCase(raw)) {
                return 1;
            }
            try {
                return Math.max(1, Math.min(9, Integer.parseInt(raw)));
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        return 1;
    }

    private static boolean isNull(JsonNode node) {
        return node == null || node.isNull();
    }

    private static String text(JsonNode node, String field) {
        return TurnContext.text(node, field);
    }

    // ── 回复 → 指令 ───────────────────────────────────────────────────

    /** {@code "cell:N"} → N（0..24）；其余 id 返回 null。 */
    static Integer cellOf(JsonNode action) {
        if (action == null || !action.isString()) {
            return null;
        }
        String id = action.asString().strip();
        if (id.length() <= 5 || !id.regionMatches(true, 0, "cell:", 0, 5)) {
            return null;
        }
        try {
            int cell = Integer.parseInt(id.substring(5).strip());
            return cell >= 0 && cell < BOARD_SIZE ? cell : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** {@code reply.clue} → submitClue；词缺失/空白时返回 null。 */
    private static ObjectNode clueCommand(JsonNode clue) {
        if (clue == null || !clue.isObject()) {
            return null;
        }
        String word = TurnContext.text(clue, "word");
        if (word == null || word.isBlank()) {
            return null;
        }
        ObjectNode cmd = MAPPER.createObjectNode();
        cmd.put("type", "submitClue");
        cmd.put("word", word.strip());
        cmd.put("count", clueCount(clue.get("count")));
        return cmd;
    }
}
