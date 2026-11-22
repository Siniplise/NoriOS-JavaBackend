package net.siniplise.noriosbackend.persona;

import java.util.List;

import net.siniplise.noriosbackend.persona.memory.Embedder;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 固定夹具：与 {@code /tmp/js_ref.mjs} 里喂给 {@code n_llm.js} 的那份 state 完全同构。
 *
 * <h2>为什么要把夹具钉得这么死</h2>
 * 记忆检索的结果是**一串浮点数**，随便造几条数据只能证明"能跑"，
 * 证明不了"和 Node 侧一样"。这里五张卡、三条边、固定的 {@code at} 与情绪值，
 * 是从源 JS 里跑出来的同一份输入 —— 对应的期望值（score / sem / emo / kwh、
 * 连边权重、文本块）都是 Node 实跑结果，见 {@code docs/PERSONA_JAVA_PORT.md §8}。
 *
 * <p>时间固定为 {@link #FIX_NOW}，随机数固定为 {@link #FIX_RANDOM}：
 * 源实现的 {@code retrieve()} 有一项 {@code random()*0.1} 的时间抖动，
 * 不钉死就永远复现不了分数。</p>
 *
 * <p>注意：真实 state 有 62 张卡、1500 条边，这里刻意只用 5 张 ——
 * 单元测试要能一眼看出"哪条分数为什么是那个值"。</p>
 */
public final class PromptFixtures {

    /** 夹具里的"现在"（毫秒）。取一个远离真实时间的固定值，避免与卡片 at 之外的时钟耦合。 */
    public static final long FIX_NOW = 1_794_700_000_000L;

    /** 夹具里的随机数（源 {@code Math.random()}）。 */
    public static final double FIX_RANDOM = 0.5;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private PromptFixtures() {
    }

    /** 极简 JSON 字面量：测试里写死"模型返回了什么"比链式建节点直观。 */
    public static JsonNode json(String text) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(text);
    }

    /** 五张记忆卡 + 三条边 + 完整 persona 的 state。 */
    public static PersonaState state() {
        PersonaState s = PersonaState.fresh();
        s.setTurns(7)
                .setValence(0.3)
                .setArousal(0.4)
                .setNotes("（标准记忆正文）")
                .setCard("你是陪我一起玩游戏的人。")
                .setCardTurn(6)
                .setDigest("他问我在忙什么；我说在数夜光藻。");

        ObjectNode p = s.persona();
        p.put("trust", 0.451);
        p.put("intimacy", 0.298);
        p.put("curiosity", 0.786);
        p.put("fear", 0.084);
        p.put("suspicion", 0.104);
        p.put("mood", "happy");
        p.put("goal", "听他说他在忙什么");

        ArrayNode mem = s.memories();
        mem.add(memory("m1", FIX_NOW - 2 * 86_400_000L, "他今天在忙什么，我说要等他",
                List.of("在忙工作", "会回来"), 0.3, 0.5, List.of("期待"), 0.7, null, 3));
        mem.add(memory("m2", FIX_NOW - 40 * 86_400_000L, "我叫他别走，他拍了拍我的头",
                List.of("摸头", "没有走"), 0.6, 0.4, List.of("安心"), 0.9,
                NODES.objectNode().put("kind", "script").put("beat", "touch_head"), 4));
        mem.add(memory("m3", FIX_NOW - 86_400_000L, "他输了棋有点不开心",
                List.of("下棋", "输了"), -0.4, 0.6, List.of("担心"), 0.6, null, 5));
        mem.add(memory("m4", FIX_NOW - 10 * 86_400_000L, "夜光藻像水母一样飘",
                List.of("水母", "夜光藻"), 0.2, 0.35, List.of(), 0.5, null, 6));
        mem.add(memory("m5", FIX_NOW - 100 * 86_400_000L, "他说他叫Siniplise",
                List.of("名字"), 0.0, 0.35, List.of(), 0.8, null, 2));

        ArrayNode links = s.links();
        links.add(edge("m2", "m1", "emotion_cluster", 0.8));
        links.add(edge("m3", "m2", "related", 0.4));
        links.add(edge("m4", "m1", "causal", 0.25));
        return s;
    }

    /** 空记忆的 state（用来验证"一片空白"的分支）。 */
    public static PersonaState emptyState() {
        PersonaState s = PersonaState.fresh();
        s.setTurns(0).setValence(0.0).setArousal(0.35);
        return s;
    }

    /**
     * 造一张卡片。{@code emb} 与源实现同法算出：
     * {@code emb(summary + ' ' + facts.join(' '))}。
     */
    public static ObjectNode memory(String id, long at, String summary, List<String> facts,
                                    double noriV, double noriA, List<String> labels,
                                    double importance, JsonNode arg, int turn) {
        ObjectNode c = NODES.objectNode();
        c.put("id", id);
        c.put("turn", turn);
        c.put("at", at);
        c.put("summary", summary);
        ArrayNode f = c.putArray("facts");
        facts.forEach(f::add);

        ObjectNode nori = c.putObject("nori");
        nori.put("v", noriV);
        nori.put("a", noriA);
        ArrayNode lb = nori.putArray("labels");
        labels.forEach(lb::add);

        ObjectNode player = c.putObject("player");
        player.put("v", 0.0);
        player.put("a", 0.35);
        player.putArray("labels");

        c.putObject("d");
        c.putArray("entities");
        c.put("importance", importance);
        c.put("access", 0);
        if (arg == null) {
            c.putNull("arg");
        } else {
            c.set("arg", arg);
        }
        ArrayNode emb = c.putArray("emb");
        for (float x : Embedder.emb(summary + " " + String.join(" ", facts))) {
            emb.add((double) x);
        }
        return c;
    }

    /** 一条边。 */
    public static ObjectNode edge(String a, String b, String type, double w) {
        ObjectNode e = NODES.objectNode();
        e.put("a", a);
        e.put("b", b);
        e.put("type", type);
        e.put("w", w);
        return e;
    }
}
