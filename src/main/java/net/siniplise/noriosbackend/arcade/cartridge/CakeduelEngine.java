package net.siniplise.noriosbackend.arcade.cartridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import net.siniplise.noriosbackend.game.cakeduel.CakeduelRules;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 蛋糕对决（cakeduel）的**服务端权威状态机**。
 *
 * <h2>真值来源（不是猜的）</h2>
 * <ol>
 *   <li>{@code golden/20261031-035029/ws.jsonl}：Python 后端（响应头 `server: uvicorn`）的真实帧。
 *       cakeduel 挂载 state、startGame 的 cmd、runtime_transition 的完整 patches/events 都在里面。</li>
 *   <li>参考实现 {@code NoriLocalMaster/rust/.../cartridges/cakeduel.rs}（同作者的 Rust 重写，
 *       带 Python→Rust parity 夹具 {@code tests/fixtures/reducer_transcripts/cakeduel.json}）。
 *       本项目按用户要求**自己写 Java**，语义对齐它，不搬代码。</li>
 *   <li>现有 {@link CakeduelRules}（JS 版规则移植）：复用它的
 *       {@link CakeduelRules#actingIndex} 与卡牌元数据表，避免两套"谁该动"。</li>
 * </ol>
 *
 * <h2>与前端/Python 的约定</h2>
 * <ul>
 *   <li>state 原样下发（golden 里 cardList 是完整牌名、settings/config 带 seed）——
 *       不抄 Rust 新版那套"隐藏牌面/发客户 id"的投影：录制里那版前端就是要原样 state。</li>
 *   <li>指令：{@code startGame / reset / play{action} / debugLoadScenario / debugSetDealtCardGuarantee}；
 *       {@code action.type ∈ {claim, pass, challenge, concede}}。</li>
 *   <li>版本/patch/广播由 {@link net.siniplise.noriosbackend.arcade.CartridgeRuntime} 负责。</li>
 * </ul>
 */
public final class CakeduelEngine implements CartridgeEngine {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final List<String> BASE_CARDS = List.of(
            "soldier", "soldier", "soldier", "soldier", "soldier",
            "archer", "archer", "archer", "archer",
            "defender", "defender", "defender", "defender",
            "wizard", "wizard", "wizard",
            "scientist", "scientist", "scientist",
            "wolfy");

    private static final List<String> SPECIAL_CARDS = List.of(
            "assassin", "scout", "summoner", "quartermaster", "oracle",
            "priest", "angel", "baacrates", "agent_u", "pierrot");

    private static final Set<String> DIFFICULTIES = Set.of("soldier", "wizard", "assassin");

    /** 每局的 seed 来源。生产用墙钟（与 golden 的 `gameId=cakeduel_<ms>` 一致），测试可注入。 */
    private final LongSupplier clock;

    public CakeduelEngine() {
        this(System::currentTimeMillis);
    }

    public CakeduelEngine(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public String cartridgeId() {
        return "cakeduel";
    }

    @Override
    public ObjectNode initialState() {
        ObjectNode state = MAPPER.createObjectNode();
        state.putNull("config");
        state.putNull("game");
        ObjectNode settings = state.putObject("settings");
        settings.put("difficulty", "soldier");
        settings.put("roundsToWin", 3);
        settings.put("seed", 20260127);
        state.putNull("tutorial");
        state.putNull("lastError");
        state.putNull("debugScenarioId");
        state.putNull("debugScenario");
        return state;
    }

    @Override
    public ApplyResult reduce(JsonNode stateNode, String actor, JsonNode cmd) {
        ObjectNode state = (ObjectNode) stateNode.deepCopy();
        String type = text(cmd, "type");
        if (type == null) {
            throw new CommandRejected("cmd.type is required");
        }
        ArrayNode events = MAPPER.createArrayNode();
        ObjectNode result;
        switch (type) {
            case "startGame" -> result = startGame(state, actor, cmd, events);
            case "reset" -> result = reset(state, actor);
            case "debugLoadScenario" -> result = debugLoadScenario(state, actor, cmd, events);
            case "debugSetDealtCardGuarantee" -> result = debugOnly(state, actor);
            case "play" -> result = play(state, actor, cmd, events);
            default -> throw new CommandRejected("Unknown Cake Duel command: " + type);
        }
        return new ApplyResult(state, result, events);
    }

    // ── 指令实现 ──────────────────────────────────────────────

    private ObjectNode startGame(ObjectNode state, String actor, JsonNode cmd, ArrayNode events) {
        if (!"player".equals(actor) && !"agent".equals(actor)) {
            throw new CommandRejected("Unknown actor");
        }
        JsonNode current = state.get("game");
        if ("agent".equals(actor) && current != null && current.isObject()
                && (current.get("gameEnded") == null || current.get("gameEnded").isNull())) {
            throw new CommandRejected("A duel is already in progress — only the player may start a new one");
        }
        String difficulty;
        if (cmd.has("difficulty")) {
            difficulty = textOrNull(cmd.get("difficulty"));
        } else {
            JsonNode settings = state.get("settings");
            JsonNode configured = (settings != null && settings.isObject()) ? settings.get("difficulty") : null;
            difficulty = configured == null ? "soldier" : textOrNull(configured);
        }
        if (difficulty == null || !DIFFICULTIES.contains(difficulty)) {
            throw new CommandRejected("difficulty must be soldier, wizard, or assassin");
        }
        // golden：gameId 与 seed 是同一个毫秒时间戳（Python 版行为）。测试可注入固定时钟复现。
        long seed = clock.getAsLong();
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("difficulty", difficulty);
        settings.put("roundsToWin", 3);
        settings.put("seed", seed);
        ObjectNode config = MAPPER.createObjectNode();
        config.put("gameId", "cakeduel_" + seed);
        config.put("seed", seed);
        config.put("roundsToWin", 3);
        config.set("baseCardList", strings(BASE_CARDS));
        config.set("specialCardList", strings(SPECIAL_CARDS));
        config.put("specialCardsToAdd", 0);

        ObjectNode game = MAPPER.createObjectNode();
        game.put("frame", 0);
        game.put("lastEventId", 0);
        game.put("phase", "attack");
        game.put("lastAttackPassed", false);
        game.putNull("gameEnded");
        game.putArray("deck");
        game.putArray("discard");
        game.putNull("attackingClaim");
        game.putNull("blockingClaim");
        ArrayNode players = game.putArray("players");
        for (int i = 0; i < 2; i++) {
            ObjectNode player = players.addObject();
            player.putArray("hand");
            player.put("handLimit", 4);
            player.putArray("claimBlacklist");
            player.put("cakes", i == 0 ? 3 : 4);
            player.putNull("lastAttackingClaim");
        }
        game.putArray("boutWinners");
        game.put("attackerIndex", 0);
        game.putArray("nextAttackerIndexOverride");
        game.putArray("pickPhaseEffects");
        game.set("cardList", strings(BASE_CARDS));
        game.set("config", config);

        ObjectNode started = MAPPER.createObjectNode();
        started.put("type", "game_started");
        started.set("cardList", strings(BASE_CARDS));
        started.set("config", config.deepCopy());
        engineEvent(events, started);
        startBout(game, events, seed);

        state.set("settings", settings);
        state.set("config", config);
        state.set("game", game);
        if ("tutorial".equals(text(cmd, "mode"))) {
            ObjectNode tutorial = state.putObject("tutorial");
            tutorial.put("step", "free_play");
        } else {
            state.putNull("tutorial");
        }
        state.putNull("lastError");
        state.putNull("debugScenarioId");
        state.putNull("debugScenario");
        return success();
    }

    private ObjectNode reset(ObjectNode state, String actor) {
        if (!"player".equals(actor)) {
            throw new CommandRejected("Only player may reset");
        }
        for (String key : List.of("config", "game", "tutorial", "lastError",
                "debugScenarioId", "debugScenario")) {
            state.putNull(key);
        }
        return success();
    }

    private ObjectNode debugLoadScenario(ObjectNode state, String actor, JsonNode cmd, ArrayNode events) {
        if (!"player".equals(actor)) {
            throw new CommandRejected("Only player may load debug scenarios");
        }
        String scenarioId = text(cmd, "scenarioId");
        if (scenarioId == null) {
            throw new CommandRejected("scenarioId is required");
        }
        ObjectNode scenario = debugScenario(scenarioId);
        state.put("debugScenarioId", scenarioId);
        state.set("debugScenario", scenario);
        ObjectNode loaded = MAPPER.createObjectNode();
        loaded.put("type", "debug_scenario_loaded");
        loaded.put("scenarioId", scenarioId);
        events.add(loaded);
        return success();
    }

    private ObjectNode debugOnly(ObjectNode state, String actor) {
        if (!"player".equals(actor)) {
            throw new CommandRejected("Only player may use debug controls");
        }
        return success();
    }

    private ObjectNode play(ObjectNode state, String actor, JsonNode cmd, ArrayNode events) {
        JsonNode gameNode = state.get("game");
        if (gameNode == null || !gameNode.isObject()) {
            throw new CommandRejected("Game not started");
        }
        ObjectNode game = (ObjectNode) gameNode.deepCopy();
        JsonNode ended = game.get("gameEnded");
        if (ended != null && !ended.isNull()) {
            throw new CommandRejected("Game already ended");
        }
        long seed = longOr(state.path("settings").path("seed"), 1);
        applyAction(game, actor, cmd.get("action"), events, seed);
        addNoriTells(game, events, seed);
        JsonNode winner = game.path("gameEnded").path("winner");
        if (winner.isNumber()) {
            ObjectNode outcome = MAPPER.createObjectNode();
            outcome.put("type", "game_outcome");
            outcome.put("outcome", winner.asLong() == 0 ? "win" : "loss");
            events.add(outcome);
        }
        state.set("game", game);
        state.putNull("lastError");
        return success();
    }

    // ── 动作 ──────────────────────────────────────────────────

    private static void applyAction(ObjectNode game, String actor, JsonNode action,
                                    ArrayNode events, long seed) {
        String kind = text(action, "type");
        if (kind == null || kind.isEmpty()) {
            throw new CommandRejected("action.type is required");
        }
        int player = playerIndex(actor);
        if (player != phasingPlayer(game)) {
            throw new CommandRejected("Not the phasing player's turn");
        }
        ArrayNode legal = legalActions(game);
        boolean allowed = false;
        for (JsonNode item : legal) {
            if (kind.equals(text(item, "type"))) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            throw new CommandRejected("Illegal action: " + kind);
        }
        switch (kind) {
            case "claim" -> makeClaim(game, player, action, events);
            case "pass" -> resolvePass(game, events, seed);
            case "challenge" -> resolveChallenge(game, events, seed);
            case "concede" -> {
                int current = phasingPlayer(game);
                ObjectNode made = MAPPER.createObjectNode();
                made.put("type", "concede_made");
                made.put("player", current);
                engineEvent(events, made);
                finishGame(game, 1 - current, events);
            }
            default -> throw new CommandRejected("Unsupported action: " + kind);
        }
        game.put("frame", longOr(game.get("frame"), 0) + 1);
    }

    private static void resolvePass(ObjectNode game, ArrayNode events, long seed) {
        int current = phasingPlayer(game);
        ObjectNode passed = MAPPER.createObjectNode();
        passed.put("type", "pass_made");
        passed.put("player", current);
        engineEvent(events, passed);

        JsonNode attackingClaim = game.get("attackingClaim");
        if (attackingClaim == null || attackingClaim.isNull()) {
            if (boolOr(game.get("lastAttackPassed"), false)) {
                long a = longOr(playerNode(game, 0).get("cakes"), 0);
                long b = longOr(playerNode(game, 1).get("cakes"), 0);
                endBout(game, a > b ? 0 : 1, events, seed);
                return;
            }
            game.put("lastAttackPassed", true);
            advanceAttacker(game, events);
            return;
        }
        game.put("lastAttackPassed", false);
        String attackName = text(attackingClaim, "claim");
        if (attackName == null) {
            attackName = "";
        }
        Integer damage = attackDamage(attackName);
        if (damage == null) {
            throw new CommandRejected("Attacking claim is not an attacker");
        }
        long attackLen = arraySize(attackingClaim.get("cardIds"));
        long effective = attackLen;
        JsonNode blockingClaim = game.get("blockingClaim");
        if (blockingClaim != null && !blockingClaim.isNull()) {
            String blockName = text(blockingClaim, "claim");
            if (blockName == null || !blocks(blockName).equals(cardType(attackName))) {
                throw new CommandRejected("Blocking claim is incompatible");
            }
            effective = Math.max(0, effective - arraySize(blockingClaim.get("cardIds")));
        }
        int attacker = attackerIndex(game);
        for (long i = 0; i < effective; i++) {
            transferCakes(game, 1 - attacker, attacker, damage, events);
        }
        discardClaims(game, events);
        for (int p = 0; p < 2; p++) {
            if (longOr(playerNode(game, p).get("cakes"), 0) == 0) {
                endBout(game, 1 - p, events, seed);
                return;
            }
        }
        advanceAttacker(game, events);
    }

    private static void resolveChallenge(ObjectNode game, ArrayNode events, long seed) {
        JsonNode blocking = game.get("blockingClaim");
        JsonNode claim = (blocking != null && !blocking.isNull()) ? blocking : game.get("attackingClaim");
        if (claim == null || claim.isNull()) {
            throw new CommandRejected("No claim to challenge");
        }
        int challenger = phasingPlayer(game);
        String claimed = text(claim, "claim");
        if (claimed == null) {
            claimed = "";
        }
        ArrayNode revealed = MAPPER.createArrayNode();
        boolean success = false;
        for (long cardId : longList(claim.get("cardIds"))) {
            ObjectNode card = MAPPER.createObjectNode();
            card.put("cardId", cardId);
            card.put("cardName", cardName(game, cardId));
            revealed.add(card);
            if (!claimed.equals(card.get("cardName").asString())) {
                // 官方规则：必须是**每一张**都真才算真；一张真牌盖不住一张诈。
                success = true;
            }
        }
        ObjectNode made = MAPPER.createObjectNode();
        made.put("type", "challenge_made");
        made.put("challenger", challenger);
        made.put("claimedCard", claimed);
        made.put("success", success);
        made.set("revealedCards", revealed);
        engineEvent(events, made);
        endBout(game, success ? challenger : 1 - challenger, events, seed);
    }

    private static void makeClaim(ObjectNode game, int player, JsonNode action, ArrayNode events) {
        List<Long> nums = longList(action.get("handIndices"));
        if (nums.isEmpty() || !action.get("handIndices").isArray() || !allIntegral(action.get("handIndices"))) {
            throw new CommandRejected("claim requires non-empty handIndices");
        }
        if (new LinkedHashSet<>(nums).size() != nums.size()) {
            throw new CommandRejected("Cannot claim the same card twice");
        }
        String claim = text(action, "claim");
        if (claim == null) {
            claim = "";
        }
        String phase = text(game, "phase");
        if (phase == null) {
            phase = "";
        }
        if (!claimOptions(game, phase).contains(claim)) {
            throw new CommandRejected("Claiming card type is not allowed");
        }
        List<Long> hand = longList(playerNode(game, player).get("hand"));
        List<Long> cardIds = new ArrayList<>();
        for (long index : nums) {
            if (index < 0 || index >= hand.size()) {
                throw new CommandRejected("Played card is not in hand");
            }
            cardIds.add(hand.get((int) index));
        }
        List<Integer> drop = new ArrayList<>();
        for (long index : nums) {
            drop.add((int) index);
        }
        drop.sort(Collections.reverseOrder());
        for (int index : drop) {
            hand.remove(index);
        }
        ObjectNode playerNode = playerNode(game, player);
        playerNode.set("hand", numbers(hand));
        ObjectNode claimed = MAPPER.createObjectNode();
        claimed.put("claim", claim);
        claimed.set("cardIds", numbers(cardIds));
        JsonNode attacking = game.get("attackingClaim");
        String pile;
        if (attacking == null || attacking.isNull()) {
            game.set("attackingClaim", claimed);
            playerNode.put("lastAttackingClaim", claim);
            pile = "attack_pile";
            game.put("phase", "block");
        } else {
            JsonNode blocking = game.get("blockingClaim");
            if (blocking != null && !blocking.isNull()) {
                throw new CommandRejected("Both claims are already set");
            }
            game.set("blockingClaim", claimed);
            pile = "block_pile";
            game.put("phase", "review");
        }
        ObjectNode made = MAPPER.createObjectNode();
        made.put("type", "claim_made");
        made.put("pile", pile);
        made.put("player", player);
        made.put("claim", claim);
        made.set("cardIds", numbers(cardIds));
        engineEvent(events, made);
        ObjectNode changed = MAPPER.createObjectNode();
        changed.put("type", "phase_changed");
        changed.put("player", phasingPlayer(game));
        changed.put("phase", text(game, "phase"));
        engineEvent(events, changed);
    }

    // ── 局面流转 ─────────────────────────────────────────────

    private static void endBout(ObjectNode game, int winner, ArrayNode events, long seed) {
        ArrayNode winners = (ArrayNode) game.get("boutWinners");
        winners.add(winner);
        ObjectNode ended = MAPPER.createObjectNode();
        ended.put("type", "bout_ended");
        ended.put("winner", winner);
        engineEvent(events, ended);
        long rounds = longOr(game.path("config").path("roundsToWin"), 3);
        long wins = 0;
        for (JsonNode w : winners) {
            if (w.isNumber() && w.asLong() == winner) {
                wins++;
            }
        }
        if (wins >= rounds) {
            finishGame(game, winner, events);
        } else {
            startBout(game, events, seed + wins);
        }
    }

    private static void finishGame(ObjectNode game, int winner, ArrayNode events) {
        ObjectNode ended = game.putObject("gameEnded");
        ended.put("winner", winner);
        ObjectNode event = MAPPER.createObjectNode();
        event.put("type", "game_ended");
        event.put("winner", winner);
        engineEvent(events, event);
    }

    private static void startBout(ObjectNode game, ArrayNode events, long seed) {
        int len = arraySize(game.get("cardList"));
        List<Integer> deck = new ArrayList<>();
        for (int i = 0; i < len; i++) {
            deck.add(i);
        }
        // 与 upstream 一样：整副牌 0..n-1 全洗，再发满手牌。非加密随机（本地单机）。
        Collections.shuffle(deck, new Random(seed));
        game.set("deck", numbers(deck));
        ObjectNode shuffled = MAPPER.createObjectNode();
        shuffled.put("type", "deck_shuffled");
        shuffled.set("cardIds", numbers(deck));
        engineEvent(events, shuffled);

        game.put("lastAttackPassed", false);
        game.set("discard", MAPPER.createArrayNode());
        game.putNull("attackingClaim");
        game.putNull("blockingClaim");
        game.set("nextAttackerIndexOverride", MAPPER.createArrayNode());
        game.set("pickPhaseEffects", MAPPER.createArrayNode());
        for (int p = 0; p < 2; p++) {
            ObjectNode player = playerNode(game, p);
            player.set("hand", MAPPER.createArrayNode());
            player.put("handLimit", 4);
            player.set("claimBlacklist", MAPPER.createArrayNode());
            player.putNull("lastAttackingClaim");
        }
        ArrayNode boutWinners = (ArrayNode) game.get("boutWinners");
        Long winner = null;
        if (!boutWinners.isEmpty()) {
            JsonNode last = boutWinners.get(boutWinners.size() - 1);
            if (last.isNumber()) {
                winner = last.asLong();
            }
        }
        int attacker = (winner != null && winner == 0) ? 1 : 0;
        game.put("attackerIndex", attacker);
        playerNode(game, attacker).put("cakes", 3);
        playerNode(game, 1 - attacker).put("cakes", 4);
        game.put("phase", "attack");

        ObjectNode started = MAPPER.createObjectNode();
        started.put("type", "bout_started");
        started.put("attackerIndex", attacker);
        ArrayNode cakesAfter = started.putArray("cakesAfter");
        cakesAfter.add(longOr(playerNode(game, 0).get("cakes"), 0));
        cakesAfter.add(longOr(playerNode(game, 1).get("cakes"), 0));
        engineEvent(events, started);
        ObjectNode changed = MAPPER.createObjectNode();
        changed.put("type", "phase_changed");
        changed.put("player", attacker);
        changed.put("phase", "attack");
        engineEvent(events, changed);
        drawToLimits(game, events);
    }

    private static void advanceAttacker(ObjectNode game, ArrayNode events) {
        ArrayNode overrides = (ArrayNode) game.get("nextAttackerIndexOverride");
        Long override = null;
        if (overrides != null && !overrides.isEmpty()) {
            JsonNode first = overrides.get(0);
            if (first.isNumber()) {
                override = first.asLong();
            }
            overrides.remove(0);
        }
        if (override != null && (override == 0 || override == 1)) {
            game.put("attackerIndex", override);
        } else {
            game.put("attackerIndex", 1 - attackerIndexOr(game, 1));
        }
        game.put("phase", "attack");
        ObjectNode changed = MAPPER.createObjectNode();
        changed.put("type", "phase_changed");
        changed.put("player", longOr(game.get("attackerIndex"), 0));
        changed.put("phase", "attack");
        engineEvent(events, changed);
        drawToLimits(game, events);
    }

    private static void drawToLimits(ObjectNode game, ArrayNode events) {
        for (int p = 0; p < 2; p++) {
            ObjectNode player = playerNode(game, p);
            long limit = longOr(player.get("handLimit"), 4);
            long handLen = arraySize(player.get("hand"));
            long needed = Math.max(0, limit - handLen);
            if (needed == 0) {
                continue;
            }
            List<Long> deck = longList(game.get("deck"));
            long take = Math.min(needed, deck.size());
            List<Long> cards = new ArrayList<>(deck.subList(0, (int) take));
            deck = new ArrayList<>(deck.subList((int) take, deck.size()));
            game.set("deck", numbers(deck));
            List<Long> hand = longList(player.get("hand"));
            hand.addAll(cards);
            player.set("hand", numbers(hand));
            if (!cards.isEmpty()) {
                ObjectNode drawn = MAPPER.createObjectNode();
                drawn.put("type", "card_drawn");
                drawn.put("zone", "deck");
                drawn.set("cardIds", numbers(cards));
                drawn.put("player", p);
                engineEvent(events, drawn);
            }
        }
    }

    private static void transferCakes(ObjectNode game, int from, int to, long amount, ArrayNode events) {
        ObjectNode source = playerNode(game, from);
        long have = longOr(source.get("cakes"), 0);
        long actual = Math.max(0, Math.min(amount, have));
        if (actual <= 0) {
            return;
        }
        source.put("cakes", have - actual);
        ObjectNode dest = playerNode(game, to);
        dest.put("cakes", longOr(dest.get("cakes"), 0) + actual);
        ObjectNode event = MAPPER.createObjectNode();
        event.put("type", "cakes_transferred");
        event.put("from", from);
        event.put("to", to);
        event.put("amount", actual);
        ArrayNode after = event.putArray("cakesAfter");
        after.add(longOr(playerNode(game, 0).get("cakes"), 0));
        after.add(longOr(playerNode(game, 1).get("cakes"), 0));
        engineEvent(events, event);
    }

    private static void discardClaims(ObjectNode game, ArrayNode events) {
        String[][] piles = {{"attackingClaim", "attack_pile"}, {"blockingClaim", "block_pile"}};
        for (String[] entry : piles) {
            JsonNode claim = game.get(entry[0]);
            if (claim == null || claim.isNull()) {
                continue;
            }
            List<Long> ids = longList(claim.get("cardIds"));
            if (ids.isEmpty() && claim.get("cardIds") == null) {
                continue;
            }
            ArrayNode discard = (ArrayNode) game.get("discard");
            for (long id : ids) {
                discard.add(id);
            }
            ObjectNode discarded = MAPPER.createObjectNode();
            discarded.put("type", "card_discarded");
            discarded.set("cardIds", numbers(ids));
            discarded.put("zone", entry[1]);
            engineEvent(events, discarded);
            game.putNull(entry[0]);
        }
    }

    // ── 规则查询（与前端/服务端共享语义）────────────────────

    /** 当前该谁行动。复用 driver 侧已移植好的判定，避免两套"谁该动"。 */
    @Override
    public int actingIndex(JsonNode state) {
        JsonNode game = state.get("game");
        return (game == null || !game.isObject()) ? -1 : CakeduelRules.actingIndex(game);
    }

    /** `attack/block/review/pick` 的行动者；非法局面拒绝。 */
    static int phasingPlayer(JsonNode game) {
        String phase = text(game, "phase");
        if (phase == null) {
            throw new CommandRejected("Invalid game phase");
        }
        return switch (phase) {
            case "attack", "review" -> attackerIndex(game);
            case "block" -> 1 - attackerIndex(game);
            case "pick" -> {
                JsonNode effects = game.path("pickPhaseEffects");
                JsonNode first = effects.isArray() && !effects.isEmpty() ? effects.get(0) : null;
                JsonNode player = first == null ? null : first.get("player");
                if (player == null || !player.isIntegralNumber()
                        || player.asLong() < 0 || player.asLong() > 1) {
                    throw new CommandRejected("Invalid game phase");
                }
                yield (int) player.asLong();
            }
            default -> throw new CommandRejected("Invalid game phase");
        };
    }

    private static int attackerIndex(JsonNode game) {
        JsonNode attacker = game.get("attackerIndex");
        if (attacker == null || !attacker.isIntegralNumber()
                || attacker.asLong() < 0 || attacker.asLong() > 1) {
            throw new CommandRejected("Invalid attacker index");
        }
        return (int) attacker.asLong();
    }

    private static int attackerIndexOr(JsonNode game, int fallback) {
        try {
            return attackerIndex(game);
        } catch (CommandRejected e) {
            return fallback;
        }
    }

    static String cardName(JsonNode game, long cardId) {
        JsonNode list = game.get("cardList");
        if (list == null || !list.isArray() || cardId < 0 || cardId >= list.size()) {
            throw new CommandRejected("Invalid card reference");
        }
        JsonNode name = list.get((int) cardId);
        if (name == null || !name.isTextual()) {
            throw new CommandRejected("Invalid card reference");
        }
        return name.asString();
    }

    private static String cardType(String name) {
        if (name == null) {
            return "";
        }
        return switch (name) {
            case "soldier", "archer" -> "physical";
            case "wizard" -> "magical";
            case "defender", "scientist" -> "blocker";
            case "wolfy" -> "unclaimable";
            default -> "";
        };
    }

    private static Integer attackDamage(String name) {
        return switch (name) {
            case "soldier", "archer" -> 1;
            case "wizard" -> 2;
            default -> null;
        };
    }

    /** 能格挡哪种伤害；不能格挡返回 null。 */
    private static String blocks(String name) {
        return switch (name) {
            case "defender" -> "physical";
            case "scientist" -> "magical";
            default -> null;
        };
    }

    private static List<String> claimOptions(JsonNode game, String phase) {
        List<String> names = new ArrayList<>();
        JsonNode cardList = game.get("cardList");
        if (cardList != null && cardList.isArray()) {
            for (JsonNode item : cardList) {
                if (item.isTextual() && !names.contains(item.asString())) {
                    names.add(item.asString());
                }
            }
        }
        int attacker;
        try {
            attacker = attackerIndex(game);
        } catch (CommandRejected e) {
            return List.of();
        }
        if ("attack".equals(phase)) {
            List<String> blacklist = stringList(playerNode(game, attacker).get("claimBlacklist"));
            List<String> allowed = new ArrayList<>();
            for (String name : names) {
                String type = cardType(name);
                if (("physical".equals(type) || "magical".equals(type)) && !blacklist.contains(name)) {
                    allowed.add(name);
                }
            }
            return allowed;
        }
        if ("block".equals(phase)) {
            JsonNode attacking = game.get("attackingClaim");
            String attack = (attacking == null || !attacking.isObject()) ? null : text(attacking, "claim");
            if (attack == null) {
                return List.of();
            }
            String attackType = cardType(attack);
            int defender = 1 - attacker;
            List<String> blacklist = stringList(playerNode(game, defender).get("claimBlacklist"));
            List<String> allowed = new ArrayList<>();
            for (String name : List.of("defender", "scientist")) {
                if (attackType.equals(blocks(name)) && !blacklist.contains(name)) {
                    allowed.add(name);
                }
            }
            return allowed;
        }
        return List.of();
    }

    static ArrayNode legalActions(JsonNode game) {
        JsonNode ended = game.get("gameEnded");
        if (ended != null && !ended.isNull()) {
            return MAPPER.createArrayNode();
        }
        int player = phasingPlayer(game);
        List<Long> hand = longList(playerNode(game, player).get("hand"));
        String phase = text(game, "phase");
        if (phase == null) {
            phase = "";
        }
        List<String> options = claimOptions(game, phase);
        ArrayNode result = MAPPER.createArrayNode();
        if (("attack".equals(phase) || "block".equals(phase)) && !hand.isEmpty() && !options.isEmpty()) {
            ObjectNode claim = MAPPER.createObjectNode();
            claim.put("type", "claim");
            ArrayNode indices = claim.putArray("availableHandIndices");
            for (int i = 0; i < hand.size(); i++) {
                indices.add(i);
            }
            claim.set("claimFrom", strings(options));
            result.add(claim);
        }
        if ("attack".equals(phase)) {
            result.add(action("pass"));
            result.add(action("concede"));
        } else if ("block".equals(phase) || "review".equals(phase)) {
            result.add(action("pass"));
            result.add(action("challenge"));
            result.add(action("concede"));
        }
        return result;
    }

    // ── 她（agent）的决策 ────────────────────────────────────

    enum Difficulty {
        /** 简单：不诈、一次只宣称一张、只质疑能证明是假的。 */
        SOLDIER,
        /** 普通：必要时诈；只剩最后一张时质疑。 */
        WIZARD,
        /** 困难：叠真牌打伤害，用垃圾牌诈最合理的牌名，按张数算账。 */
        ASSASSIN
    }

    /** 普通难度下"存疑"的阈值：未见的牌只剩一张时，对方必须正好握着它。 */
    private static final int DOUBTFUL_COPIES = 1;

    private static Difficulty difficulty(JsonNode state) {
        String level = text(state.path("settings"), "difficulty");
        if ("soldier".equals(level)) {
            return Difficulty.SOLDIER;
        }
        if ("assassin".equals(level)) {
            return Difficulty.ASSASSIN;
        }
        return Difficulty.WIZARD;
    }

    @Override
    public JsonNode agentCommand(JsonNode state) {
        JsonNode game = state.get("game");
        if (game == null || !game.isObject()) {
            return null;
        }
        JsonNode ended = game.get("gameEnded");
        if (ended != null && !ended.isNull()) {
            return null;
        }
        if (phasingPlayer(game) != 1) {
            return null;
        }
        Difficulty level = difficulty(state);
        ArrayNode legal = legalActions(game);
        JsonNode challenge = playCommand("challenge");
        Odds odds = can(legal, "challenge") ? claimOdds(game) : null;
        if (odds != null && odds.played() > odds.unaccounted()) {
            return challenge;
        }
        JsonNode claim = findAction(legal, "claim");
        if (claim != null) {
            List<String> options = stringList(claim.get("claimFrom"));
            JsonNode command = chooseClaim(game, options, level);
            if (command != null) {
                return command;
            }
        }
        boolean doubtful = odds != null && switch (level) {
            case SOLDIER -> false;
            case WIZARD -> odds.unaccounted() <= DOUBTFUL_COPIES;
            case ASSASSIN -> odds.unaccounted() <= Math.max(odds.played(), DOUBTFUL_COPIES);
        };
        if (doubtful) {
            return challenge;
        }
        return can(legal, "pass") ? playCommand("pass") : null;
    }

    @Override
    public JsonNode recoveryCommand(JsonNode state) {
        JsonNode game = state.get("game");
        if (game == null || !game.isObject()) {
            return null;
        }
        JsonNode ended = game.get("gameEnded");
        if (ended != null && pythonTruthy(ended)) {
            return null;
        }
        String phase = text(game, "phase");
        if (phase == null) {
            return null;
        }
        JsonNode attacker = game.get("attackerIndex");
        boolean agentTurn = switch (phase) {
            case "attack", "review" -> pythonEqualsInt(attacker, 1);
            case "block" -> pythonEqualsInt(attacker, 0);
            default -> false;
        };
        return agentTurn ? playCommand("pass") : null;
    }

    private record Odds(int played, int unaccounted) {
    }

    private static Odds claimOdds(JsonNode game) {
        JsonNode pendingBlock = game.get("blockingClaim");
        JsonNode pendingAttack = game.get("attackingClaim");
        JsonNode claim;
        JsonNode ownClaim;
        if (pendingBlock != null && !pendingBlock.isNull()) {
            claim = pendingBlock;
            ownClaim = (pendingAttack != null && !pendingAttack.isNull()) ? pendingAttack : null;
        } else if (pendingAttack != null && !pendingAttack.isNull()) {
            claim = pendingAttack;
            ownClaim = null;
        } else {
            return null;
        }
        String name = text(claim, "claim");
        JsonNode cardIds = claim.get("cardIds");
        if (name == null || cardIds == null || !cardIds.isArray()) {
            return null;
        }
        int played = Math.max(1, cardIds.size());
        JsonNode cardList = game.get("cardList");
        if (cardList == null || !cardList.isArray()) {
            return null;
        }
        int copies = 0;
        for (JsonNode card : cardList) {
            if (card.isTextual() && name.equals(card.asString())) {
                copies++;
            }
        }
        List<Long> heldIds = new ArrayList<>(longList(playerNode(game, 1).get("hand")));
        if (ownClaim != null) {
            heldIds.addAll(longList(ownClaim.get("cardIds")));
        }
        int held = 0;
        for (long id : heldIds) {
            try {
                if (name.equals(cardName(game, id))) {
                    held++;
                }
            } catch (CommandRejected ignored) {
                // 坏 id 就当没看见（与参考实现一致：只数能确认的）
            }
        }
        return new Odds(played, Math.max(0, copies - held));
    }

    private static JsonNode chooseClaim(JsonNode game, List<String> options, Difficulty level) {
        List<Long> hand = longList(playerNode(game, 1).get("hand"));
        List<String> names = new ArrayList<>();
        for (long id : hand) {
            try {
                names.add(cardName(game, id));
            } catch (CommandRejected e) {
                names.add(null);
            }
        }
        if (level == Difficulty.ASSASSIN) {
            String best = null;
            int bestCount = 0;
            int bestDamage = 0;
            for (String option : options) {
                List<Integer> indices = indicesOf(names, option);
                if (indices.isEmpty()) {
                    continue;
                }
                int damage = attackDamage(option) == null ? 1 : attackDamage(option);
                int count = indices.size();
                if (best == null || (long) count * damage > (long) bestCount * bestDamage
                        || ((long) count * damage == (long) bestCount * bestDamage && damage >= bestDamage)) {
                    best = option;
                    bestCount = count;
                    bestDamage = damage;
                }
            }
            if (best != null) {
                return claimCommand(indicesOf(names, best), best);
            }
        } else {
            for (int i = 0; i < names.size(); i++) {
                String name = names.get(i);
                if (name != null && options.contains(name)) {
                    return claimCommand(List.of(i), name);
                }
            }
        }
        if (hand.isEmpty()) {
            return null;
        }
        return switch (level) {
            case SOLDIER -> null;
            case WIZARD -> options.isEmpty() ? null : claimCommand(List.of(0), options.get(0));
            case ASSASSIN -> {
                int junk = names.indexOf("wolfy");
                if (junk < 0) {
                    for (int i = 0; i < names.size(); i++) {
                        String type = cardType(names.get(i));
                        if (!"physical".equals(type) && !"magical".equals(type)) {
                            junk = i;
                            break;
                        }
                    }
                }
                if (junk < 0) {
                    junk = 0;
                }
                String best = null;
                int bestCopies = -1;
                for (int order = 0; order < options.size(); order++) {
                    String option = options.get(order);
                    int copies = 0;
                    JsonNode cardList = game.get("cardList");
                    if (cardList != null && cardList.isArray()) {
                        for (JsonNode card : cardList) {
                            if (card.isTextual() && option.equals(card.asString())) {
                                copies++;
                            }
                        }
                    }
                    copies = Math.max(0, copies - indicesOf(names, option).size());
                    // 同分时保留先出现的（对应 Rust `max_by_key` 的稳定行为）
                    if (copies > bestCopies) {
                        bestCopies = copies;
                        best = option;
                    }
                }
                yield best == null ? null : claimCommand(List.of(junk), best);
            }
        };
    }

    private static List<Integer> indicesOf(List<String> names, String name) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            if (name.equals(names.get(i))) {
                out.add(i);
            }
        }
        return out;
    }

    private static JsonNode claimCommand(List<Integer> indices, String name) {
        ObjectNode command = MAPPER.createObjectNode();
        command.put("type", "play");
        ObjectNode action = command.putObject("action");
        action.put("type", "claim");
        ArrayNode ids = action.putArray("handIndices");
        for (int index : indices) {
            ids.add(index);
        }
        action.put("claim", name);
        return command;
    }

    private static JsonNode playCommand(String actionType) {
        ObjectNode command = MAPPER.createObjectNode();
        command.put("type", "play");
        ObjectNode action = command.putObject("action");
        action.put("type", actionType);
        return command;
    }

    private static JsonNode findAction(JsonNode legal, String type) {
        if (legal == null || !legal.isArray()) {
            return null;
        }
        for (JsonNode item : legal) {
            if (type.equals(text(item, "type"))) {
                return item;
            }
        }
        return null;
    }

    private static boolean can(JsonNode legal, String type) {
        return findAction(legal, type) != null;
    }

    private static boolean pythonTruthy(JsonNode value) {
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.asDouble() != 0.0;
        }
        if (value.isTextual()) {
            return !value.asString().isEmpty();
        }
        return !value.isEmpty();
    }

    private static boolean pythonEqualsInt(JsonNode value, int expected) {
        if (value == null) {
            return false;
        }
        if (value.isIntegralNumber()) {
            return value.asLong() == expected;
        }
        if (value.isFloatingPointNumber()) {
            return value.asDouble() == (double) expected;
        }
        return value.isBoolean() && (value.asBoolean() ? 1 : 0) == expected;
    }

    // ── Nori 的"神色"（tell）────────────────────────────────

    /** claim_made by agent 时按"是否诈"的概率给出 confident/nervous/none。 */
    private static void addNoriTells(ObjectNode game, ArrayNode events, long seed) {
        long frame = longOr(game.get("frame"), 0);
        for (int index = 0; index < events.size(); index++) {
            JsonNode envelope = events.get(index);
            JsonNode event = envelope.get("event");
            if (event == null || !event.isObject()
                    || !"claim_made".equals(text(event, "type"))
                    || !pythonEqualsInt(event.get("player"), 1)) {
                continue;
            }
            String claim = text(event, "claim");
            if (claim == null) {
                claim = "";
            }
            boolean bluff = false;
            for (long cardId : longList(event.get("cardIds"))) {
                try {
                    if (!claim.equals(cardName(game, cardId))) {
                        bluff = true;
                    }
                } catch (CommandRejected ignored) {
                    bluff = true;
                }
            }
            double confident = bluff ? 0.15 : 0.25;
            double nervous = bluff ? 0.25 : 0.15;
            double roll = new Random(mix(seed, 0x7e11L, frame + index)).nextDouble();
            String tell = roll < confident ? "confident" : roll < confident + nervous ? "nervous" : "none";
            ((ObjectNode) event).put("tell", tell);
        }
    }

    /** SplitMix64 风格混合（与参考实现同构，用于派生互不相关的随机流）。 */
    private static long mix(long seed, long salt, long value) {
        long z = seed ^ Long.rotateLeft(salt, 32) ^ value * 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    // ── debug 场景（对照夹具用）──────────────────────────────

    private static ObjectNode debugScenario(String scenarioId) {
        List<String> playerHand;
        List<String> opponentHand;
        List<String> attackPile;
        List<String> blockPile;
        List<String> deckTop;
        int deckCount;
        int discardCount;
        switch (scenarioId) {
            case "attack-phase" -> {
                playerHand = List.of("archer", "scientist", "soldier", "archer", "wizard");
                opponentHand = List.of("archer", "soldier", "wizard");
                attackPile = List.of("archer", "archer");
                blockPile = List.of();
                deckTop = List.of("soldier", "wizard", "archer", "scientist");
                deckCount = 12;
                discardCount = 3;
            }
            case "block-phase" -> {
                playerHand = List.of("soldier", "wizard", "archer");
                opponentHand = List.of("archer", "scientist", "soldier", "wizard");
                attackPile = List.of("archer", "archer");
                blockPile = List.of("soldier", "soldier");
                deckTop = List.of("wizard", "archer", "scientist", "soldier");
                deckCount = 8;
                discardCount = 5;
            }
            case "stacked" -> {
                playerHand = List.of("archer", "archer", "archer", "soldier", "soldier", "wizard", "scientist");
                opponentHand = List.of("archer", "soldier", "wizard", "scientist", "archer");
                attackPile = List.of("archer", "archer", "archer");
                blockPile = List.of("soldier", "soldier", "soldier");
                deckTop = List.of("wizard", "scientist", "archer", "soldier");
                deckCount = 4;
                discardCount = 10;
            }
            case "empty" -> {
                playerHand = List.of();
                opponentHand = List.of();
                attackPile = List.of();
                blockPile = List.of();
                deckTop = List.of();
                deckCount = 0;
                discardCount = 0;
            }
            default -> throw new CommandRejected("Unknown Cake Duel debug scenario");
        }
        ObjectNode scenario = MAPPER.createObjectNode();
        int[] nextId = {1000};
        scenario.set("playerHand", entities(playerHand, nextId));
        scenario.set("opponentHand", entities(opponentHand, nextId));
        scenario.set("attackPile", entities(attackPile, nextId));
        scenario.set("blockPile", entities(blockPile, nextId));
        scenario.set("deckTop", entities(deckTop, nextId));
        scenario.put("deckCount", deckCount);
        scenario.put("discardCount", discardCount);
        return scenario;
    }

    private static ArrayNode entities(List<String> names, int[] nextId) {
        ArrayNode array = MAPPER.createArrayNode();
        for (String name : names) {
            ObjectNode entity = array.addObject();
            entity.put("entityId", nextId[0]++);
            entity.put("name", name);
        }
        return array;
    }

    // ── 小工具 ────────────────────────────────────────────────

    private static void engineEvent(ArrayNode events, ObjectNode event) {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("type", "engine");
        envelope.set("event", event);
        events.add(envelope);
    }

    private static ObjectNode success() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("success", true);
        return result;
    }

    private static ObjectNode action(String type) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", type);
        return node;
    }

    private static ObjectNode playerNode(JsonNode game, int index) {
        JsonNode players = game.get("players");
        if (players == null || !players.isArray() || index < 0 || index >= players.size()) {
            throw new CommandRejected("Invalid player index");
        }
        JsonNode player = players.get(index);
        if (player == null || !player.isObject()) {
            throw new CommandRejected("Invalid player state");
        }
        return (ObjectNode) player;
    }

    private static int playerIndex(String actor) {
        if ("player".equals(actor)) {
            return 0;
        }
        if ("agent".equals(actor)) {
            return 1;
        }
        throw new CommandRejected("Unknown actor");
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        return textOrNull(value);
    }

    private static String textOrNull(JsonNode value) {
        return (value == null || !value.isTextual()) ? null : value.asString();
    }

    private static long longOr(JsonNode value, long fallback) {
        return (value == null || !value.isNumber()) ? fallback : value.asLong();
    }

    private static boolean boolOr(JsonNode value, boolean fallback) {
        return (value == null || !value.isBoolean()) ? fallback : value.asBoolean();
    }

    private static int arraySize(JsonNode value) {
        return (value == null || !value.isArray()) ? 0 : value.size();
    }

    private static boolean allIntegral(JsonNode array) {
        if (array == null || !array.isArray()) {
            return false;
        }
        for (JsonNode item : array) {
            if (!item.isIntegralNumber()) {
                return false;
            }
        }
        return true;
    }

    private static List<Long> longList(JsonNode value) {
        if (value == null || !value.isArray()) {
            return new ArrayList<>();
        }
        List<Long> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (item.isIntegralNumber()) {
                out.add(item.asLong());
            }
        }
        return out;
    }

    private static List<String> stringList(JsonNode value) {
        if (value == null || !value.isArray()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (item.isTextual()) {
                out.add(item.asString());
            }
        }
        return out;
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode array = MAPPER.createArrayNode();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static ArrayNode numbers(List<? extends Number> values) {
        ArrayNode array = MAPPER.createArrayNode();
        for (Number value : values) {
            array.add(value.longValue());
        }
        return array;
    }
}
