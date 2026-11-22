package net.siniplise.noriosbackend.persona.state;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 人格状态 {@code nori_llm_state.json} 的 Java 承载。
 *
 * <h2>为什么不是一堆 record 字段</h2>
 * 这份 state 是 Node 侧写的、且字段还在演化（v2 里已经有 25 个顶层键）。
 * 用强类型 record 会在遇到新字段时**静默丢数据**——读进来、写回去，凭空少一截。
 * 所以这里只做"一层薄包装 + 未知字段原样保留"，语义等价于 JS 的
 * {@code S = Object.assign(fresh(), old)}。
 *
 * <h2>默认值必须和 {@code fresh()} 逐字段一致</h2>
 * 源：{@code n_llm.js:146-155}。合并规则也照抄：**只有 {@code v === 2} 才合并**，
 * 其它版本一律当新档（旧档结构不同，硬合并会写出半新半旧的 state）。
 */
public final class PersonaState {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ObjectNode root;

    private PersonaState(ObjectNode root) {
        this.root = root;
    }

    /** 与 {@code n_llm.js#fresh()} 逐字段对齐。 */
    public static PersonaState fresh() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("v", 2);
        node.put("turns", 0);
        node.put("act", 0);          // 0 = 未切幕，用通用标准记忆

        ObjectNode persona = node.putObject("persona");
        persona.put("trust", 0.35);
        persona.put("intimacy", 0.15);
        persona.put("curiosity", 0.75);
        persona.put("fear", 0.10);
        persona.put("suspicion", 0.12);
        persona.put("mood", "neutral");
        persona.put("goal", "看看眼前这个人想做什么");

        node.put("valence", 0.0);
        node.put("arousal", 0.35);
        node.putArray("memories");
        node.putArray("links");
        node.putArray("facts");
        node.putArray("affect");
        node.putArray("working");
        node.putArray("log");
        node.put("notes", "");
        node.put("card", "");
        node.put("cardTurn", 0);
        node.put("digest", "");
        node.put("digestTurn", 0);
        node.put("seeded", false);
        node.put("lastAt", 0);
        node.put("createdAt", System.currentTimeMillis());
        node.putArray("gameLog");
        return new PersonaState(node);
    }

    /**
     * 从磁盘内容还原：{@code v==2} 才在 {@link #fresh()} 之上覆盖；否则当新档。
     *
     * <p>与 JS 的 {@code S = Object.assign(fresh(), old)} 等价：浅合并，旧档里
     * fresh 没有的键也会被带进来（比如 {@code gameMood}、{@code moodAt}）。
     */
    public static PersonaState from(JsonNode old) {
        if (old == null || !old.isObject() || old.path("v").asInt(0) != 2) {
            return fresh();
        }
        ObjectNode merged = fresh().root;
        old.properties().forEach(entry -> merged.set(entry.getKey(), entry.getValue()));
        return new PersonaState(merged);
    }

    /** 只读视图；调用方要改就通过下面几个 setter，避免绕过"改完要 save"。 */
    public JsonNode root() {
        return root;
    }

    public int turns() {
        return root.path("turns").asInt(0);
    }

    public int act() {
        return root.path("act").asInt(0);
    }

    public double valence() {
        return root.path("valence").asDouble(0.0);
    }

    public double arousal() {
        return root.path("arousal").asDouble(0.35);
    }

    public ArrayNode memories() {
        JsonNode node = root.path("memories");
        return node instanceof ArrayNode array ? array : root.putArray("memories");
    }

    public ArrayNode links() {
        JsonNode node = root.path("links");
        return node instanceof ArrayNode array ? array : root.putArray("links");
    }

    public ArrayNode facts() {
        JsonNode node = root.path("facts");
        return node instanceof ArrayNode array ? array : root.putArray("facts");
    }

    public ArrayNode working() {
        JsonNode node = root.path("working");
        return node instanceof ArrayNode array ? array : root.putArray("working");
    }

    public ArrayNode affect() {
        JsonNode node = root.path("affect");
        return node instanceof ArrayNode array ? array : root.putArray("affect");
    }

    /**
     * 人格数值节点（trust / intimacy / curiosity / fear / suspicion / mood / goal）。
     *
     * <p>返回**可写**节点：{@code applyPersonaDelta()} 和 mood/goal 更新都在这上面做。
     * 直接改它不会触发落盘 —— 改完必须由调用方 {@code store.save()}，
     * 这是 PersonaStore 的既定契约（它按脏标记合并写，不靠字段级监听）。</p>
     */
    public ObjectNode persona() {
        JsonNode node = root.path("persona");
        return node instanceof ObjectNode obj ? obj : root.putObject("persona");
    }

    public String notes() {
        return root.path("notes").asString("");
    }

    public PersonaState setNotes(String notes) {
        root.put("notes", notes == null ? "" : notes);
        return this;
    }

    /** 对"眼前这个人"的动态印象卡正文。 */
    public String card() {
        return root.path("card").asString("");
    }

    public PersonaState setCard(String card) {
        root.put("card", card == null ? "" : card);
        return this;
    }

    public int cardTurn() {
        return root.path("cardTurn").asInt(0);
    }

    public PersonaState setCardTurn(int turn) {
        root.put("cardTurn", turn);
        return this;
    }

    /** 远期记忆摘要（每轮由抽取结果重写，≤150 字）。 */
    public String digest() {
        return root.path("digest").asString("");
    }

    public PersonaState setDigest(String digest) {
        root.put("digest", digest == null ? "" : digest);
        return this;
    }

    public int digestTurn() {
        return root.path("digestTurn").asInt(0);
    }

    public PersonaState setDigestTurn(int turn) {
        root.put("digestTurn", turn);
        return this;
    }

    public PersonaState setValence(double v) {
        root.put("valence", v);
        return this;
    }

    public PersonaState setArousal(double a) {
        root.put("arousal", a);
        return this;
    }

    /**
     * 上一轮召回结果（{@code _lastHits}）。
     *
     * <p>它会**持久化进 state**（源实现就是这样）：跨进程重启后 {@code rememberCard()}
     * 仍然能给"上一轮真正被用过的那几张卡"加访问计数，否则每次重启都会漏一次。</p>
     */
    public JsonNode lastHits() {
        return root.path("_lastHits");
    }

    /** 整表替换（连边超过上限时按权重裁剪用）。 */
    public PersonaState setLinks(ArrayNode links) {
        root.set("links", links);
        return this;
    }

    public PersonaState setLastHits(ArrayNode hits) {
        root.set("_lastHits", hits);
        return this;
    }

    public PersonaState setTurns(int turns) {
        root.put("turns", turns);
        return this;
    }

    public PersonaState setAct(int act) {
        root.put("act", act);
        return this;
    }

    public PersonaState touchLastAt(long epochMs) {
        root.put("lastAt", epochMs);
        return this;
    }

    public String toJson() {
        return root.toString();
    }
}
