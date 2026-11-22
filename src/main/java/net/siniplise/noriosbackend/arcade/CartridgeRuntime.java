package net.siniplise.noriosbackend.arcade;

import java.util.Iterator;
import java.util.Map;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine;
import net.siniplise.noriosbackend.arcade.cartridge.CartridgeEngine.CommandRejected;
import net.siniplise.noriosbackend.arcade.cartridge.JsonDiffs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一个已挂载卡带的**权威运行时**：state + 版本号 + 提交（commit）语义。
 *
 * <h2>对齐哪份实现</h2>
 * 语义照 upstream 的 `Cartridge`（Rust 参考实现 / Python 原型）：
 * <ul>
 *   <li>版本从 0 开始；每次**真正改变状态**才 +1；</li>
 *   <li>{@code patches} 只做**顶层** diff（见 {@link JsonDiffs}），前端按 JSON-Pointer apply；</li>
 *   <li>{@code transition = {actor, cmd, patches, events}}；events 逐条补 {@code version/index}；</li>
 *   <li>patch 与 events 都为空 ⇒ {@code committed:false}（合法："收到了、局面没变"）。</li>
 * </ul>
 *
 * <p>golden 里能直接核对：cakeduel 挂载时 `headVersion/visibleVersion = 0`，
 * startGame 后 transition 的 `version = 1`、patches 依次是 `/config`、`/game`、`/settings`。
 *
 * <h2>不是所有卡带都有引擎</h2>
 * 目前只有 cakeduel 有服务端状态机。chat / manifold.web 仍是"只持有状态"的运行时
 * （dispatch 一律回 committed:false）——绝不假装执行，避免把假进度写进世界。
 */
public final class CartridgeRuntime {

    private static final Logger log = LoggerFactory.getLogger(CartridgeRuntime.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 一次 dispatch 的提交结果。{@code transition} 为 null 表示没提交。 */
    public record Commit(boolean committed, long version, ObjectNode transition, ObjectNode result) {
    }

    private final String cartridgeId;
    private final String fenceId;
    /** 可为 null：该卡带还没有服务端状态机。 */
    private final CartridgeEngine engine;

    private ObjectNode state;
    private long headVersion;
    private long visibleVersion;

    private CartridgeRuntime(String cartridgeId, String fenceId, CartridgeEngine engine, ObjectNode state) {
        this.cartridgeId = cartridgeId;
        this.fenceId = fenceId;
        this.engine = engine;
        this.state = state;
    }

    /** 没有状态机的卡带（chat / manifold.web / 未实现卡带）：只持有状态。 */
    public static CartridgeRuntime stateless(String cartridgeId, ObjectNode state) {
        return new CartridgeRuntime(cartridgeId, fenceFor(cartridgeId), null, state);
    }

    /** 有权威状态机的卡带：从引擎的初始 state 起。 */
    public static CartridgeRuntime of(CartridgeEngine engine) {
        return new CartridgeRuntime(engine.cartridgeId(), fenceFor(engine.cartridgeId()),
                engine, engine.initialState());
    }

    /** 可见性护栏：{@code manifold.web} 是 player，其余是 ui（golden 实测）。 */
    public static String fenceFor(String cartridgeId) {
        return "manifold.web".equals(cartridgeId) ? "player" : "ui";
    }

    public String cartridgeId() {
        return cartridgeId;
    }

    public String fenceId() {
        return fenceId;
    }

    public boolean hasEngine() {
        return engine != null;
    }

    public CartridgeEngine engine() {
        return engine;
    }

    public ObjectNode state() {
        return state;
    }

    public long headVersion() {
        return headVersion;
    }

    public long visibleVersion() {
        return visibleVersion;
    }

    /** 前端快照：`{visibilityFenceId, headVersion, visibleVersion, state}`。 */
    public synchronized ObjectNode snapshot() {
        ObjectNode runtime = MAPPER.createObjectNode();
        runtime.put("visibilityFenceId", fenceId);
        runtime.put("headVersion", headVersion);
        runtime.put("visibleVersion", visibleVersion);
        runtime.set("state", state.deepCopy());
        return runtime;
    }

    /** 客户端 advance_visibility_fence：只会向前，且不超过 head。 */
    public synchronized void advanceVisible(long requestedVersion) {
        visibleVersion = Math.max(visibleVersion, Math.min(requestedVersion, headVersion));
    }

    /**
     * 执行一条 dispatch。
     *
     * <p>没有引擎 ⇒ 永远 {@code committed:false}（不伪造执行）。
     *
     * @throws CommandRejected 规则拒绝（调用方回 `command_rejected`）
     */
    public synchronized Commit dispatch(String actor, JsonNode cmd) {
        if (engine == null) {
            return new Commit(false, headVersion, null, MAPPER.createObjectNode());
        }
        JsonNode type = cmd.get("type");
        if (type == null || !type.isTextual()) {
            throw new CommandRejected("cmd.type is required");
        }
        CartridgeEngine.ApplyResult reduced = engine.reduce(state, actor, cmd);
        ArrayNode events = reduced.events();
        for (JsonNode event : events) {
            JsonNode eventType = event.get("type");
            if (eventType == null || !eventType.isTextual() || eventType.asString().isEmpty()) {
                throw new CommandRejected("transition event requires a type");
            }
        }
        ArrayNode patches = JsonDiffs.topLevelPatch(state, reduced.state());
        if (patches.isEmpty() && events.isEmpty()) {
            return new Commit(false, headVersion, null, reduced.result());
        }
        long version = headVersion + 1;
        for (int i = 0; i < events.size(); i++) {
            ObjectNode envelope = (ObjectNode) events.get(i);
            envelope.put("version", version);
            envelope.put("index", i);
        }
        ObjectNode transition = MAPPER.createObjectNode();
        transition.put("actor", actor);
        transition.set("cmd", cmd);
        transition.set("patches", patches);
        transition.set("events", events);
        state = reduced.state();
        headVersion = version;
        visibleVersion = version;
        log.debug("arcade: {} 提交 v{}（patches={}，events={}）",
                cartridgeId, version, patches.size(), events.size());
        return new Commit(true, version, transition, reduced.result());
    }

    /**
     * **无引擎卡带**的权威状态更新：后端自己就是这份 state 的权威（`manifold.web` 用）。
     *
     * <p>`manifold.web` 的状态不是游戏局面，而是「会话事实的投影」——facts 只在会话里变，
     * 由 {@code SessionRuntime} 记账，这里把它同步成卡带 state 并产出**真实** transition：
     * {@code patches} 走同一套 {@link JsonDiffs#topLevelPatch}，{@code events} 由调用方给
     * （`factEmitted` / `factRetracted`），版本号 +1，前端 `onTransition` 才会重取 facts。
     *
     * <p>与 {@link #dispatch} 的区别：这里不经过 {@link CartridgeEngine}，也不执行客户端命令 ——
     * 只用于「后端已经知道新状态」的推送，绝不替客户端伪造执行。
     *
     * @param events 可为 null；元素会被补上 `version/index`（与引擎路径一致）
     */
    public synchronized Commit commitState(String actor, ObjectNode cmd, ObjectNode newState, ArrayNode events) {
        if (newState == null) {
            throw new CommandRejected("newState is required");
        }
        ArrayNode patches = JsonDiffs.topLevelPatch(state, newState);
        ArrayNode evs = events == null ? MAPPER.createArrayNode() : events;
        if (patches.isEmpty() && evs.isEmpty()) {
            return new Commit(false, headVersion, null, null);
        }
        long version = headVersion + 1;
        for (int i = 0; i < evs.size(); i++) {
            JsonNode event = evs.get(i);
            if (!event.isObject()) {
                throw new CommandRejected("transition event must be an object");
            }
            ObjectNode envelope = (ObjectNode) event;
            envelope.put("version", version);
            envelope.put("index", i);
        }
        ObjectNode transition = MAPPER.createObjectNode();
        transition.put("actor", actor == null ? "system" : actor);
        if (cmd != null) {
            transition.set("cmd", cmd);
        } else {
            ObjectNode synthetic = MAPPER.createObjectNode();
            synthetic.put("type", "system.setState");
            transition.set("cmd", synthetic);
        }
        transition.set("patches", patches);
        transition.set("events", evs);
        state = newState;
        headVersion = version;
        visibleVersion = version;
        log.debug("arcade: {} 直接提交 v{}（patches={}，events={}）",
                cartridgeId, version, patches.size(), evs.size());
        return new Commit(true, version, transition, null);
    }

    /** 测试用：直接设置版本（不要在生产路径用）。 */
    void resetVersionsForTest(long head) {
        this.headVersion = head;
        this.visibleVersion = head;
    }

    /** 事件里可能有未包装的 object；这里保留一个取 key 集合的小工具给测试用。 */
    static java.util.Set<String> keysOf(JsonNode node) {
        java.util.Set<String> keys = new java.util.TreeSet<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = node.properties().iterator(); it.hasNext(); ) {
            keys.add(it.next().getKey());
        }
        return keys;
    }
}
