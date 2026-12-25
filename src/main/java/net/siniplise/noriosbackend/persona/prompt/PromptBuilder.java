package net.siniplise.noriosbackend.persona.prompt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.siniplise.noriosbackend.persona.memory.Hit;
import net.siniplise.noriosbackend.persona.memory.Retriever;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 每轮把 state 拼成**一条** system 消息（{@code n_llm.js:567-587} 的 {@code buildPrompt}）。
 *
 * <h2>为什么整条 system 要由 state 重建，而不是"在请求里追加"</h2>
 * 源注释记录过一次实事故：枢纽往请求末尾追加的 system 消息如果不被读走，
 * 会被整体丢弃（她说"看不到"）。所以这里**完全重建** messages，只取 {@code userText}，
 * 需要的外部情境（hubState）显式拼进重建出来的 sys —— 不依赖上游还留着什么。
 *
 * <h2>块顺序就是权重</h2>
 * 越靠后越贴近用户消息、指令权重越高：
 * <pre>
 * 标准记忆 → 印象 → 人格状态 → 此刻想起的事 → 最近对话 → hubState
 *          → CONTRACT → STYLE → 人格原文 → ANCHOR → 他此刻说的话
 * </pre>
 * 状态块（自造、每轮变）放前面，人格原文与身份锚点放最后 ——
 * 这样"她此刻有点不安"压不过"她是谁"。改顺序等于改她的行为，不要凭审美调整。
 *
 * <p>空块（{@code null} 或空串）整块丢掉，块之间固定两个换行 —— 与
 * {@code [].filter(Boolean).join('\n\n')} 等价。</p>
 */
public final class PromptBuilder {

    private static final Logger log = LoggerFactory.getLogger(PromptBuilder.class);

    /** 与 {@link PromptBlocks} 共用的节点工厂。 */
    static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 人格原文的默认相对路径（{@code prompts/public/personality_prompt.md}）。 */
    private static final List<String> PERSONA_NEW = List.of("prompts", "public", "personality_prompt.md");

    /** legacy 对照用的人格原文（源里刻意**不**作自动回退，只在开关下生效）。 */
    private static final String PERSONA_LEGACY_FILE = "Nori System Prompt V4.4.md";

    private final PersonaState state;
    private final Retriever retriever;
    private final PersonaSource persona;
    private final String player;

    private PromptBuilder(PersonaState state, Retriever retriever, PersonaSource persona, String player) {
        this.state = state;
        this.retriever = retriever;
        this.persona = persona;
        this.player = player;
    }

    /**
     * 按目录 + 环境变量装配。
     *
     * @param state      当前 state
     * @param personaDir Node 侧 {@code persona/} 目录
     */
    public static PromptBuilder create(PersonaState state, Path personaDir) {
        return create(state, personaDir, new Retriever(state), PromptText.PLAYER, legacyPersonaFromEnv());
    }

    /** 单测用：显式给检索器、玩家名与 legacy 开关，不读环境变量。 */
    public static PromptBuilder create(PersonaState state, Path personaDir, Retriever retriever,
                                       String player, boolean legacyPersona) {
        String name = player == null || player.isBlank() ? "Siniplise" : player;
        PersonaSource src = loadPersona(personaDir, legacyPersona, name);
        return new PromptBuilder(state, retriever, src, name);
    }

    /** {@code NORI_PERSONA_SRC=legacy} ⇒ 退回 V4.4（对照用，不是默认）。 */
    public static boolean legacyPersonaFromEnv() {
        String raw = System.getenv("NORI_PERSONA_SRC");
        return raw != null && "legacy".equals(raw.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 读人格原文。
     *
     * <p>默认路径缺失时**不回退** V4.4（源里 2026-10-16 的那条决定）：
     * 自动回退会让人以为"脱离"已经完成，其实一直在跑单体提示词。
     * 缺了就只留兜底句，且日志必须是 {@code error} 级别 —— 这条告警一旦被忽略，
     * 线上跑的就是一个小得多的 Nori。</p>
     */
    public static PersonaSource loadPersona(Path personaDir, boolean legacy, String player) {
        Path file = legacy
                ? personaDir.resolve(PERSONA_LEGACY_FILE)
                : personaDir.resolve(String.join("/", PERSONA_NEW));
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (!text.isBlank()) {
                log.info("persona loaded {} {} chars", file, text.length());
                return new PersonaSource(text, file, false);
            }
            log.error("persona 文件为空：{}", file);
        } catch (IOException e) {
            log.error("★★ persona 缺失（{}）—— 已脱离 V4.4，**不回退旧文件**；现在只用兜底句。请检查 {}",
                    e.getClass().getSimpleName(), file);
        }
        return new PersonaSource(PromptText.personaFallback(player), file, true);
    }

    /** 人格原文来源（是否用了兜底，供 /state 与日志判断"她现在是不是只有一句话的人格"）。 */
    public record PersonaSource(String text, Path file, boolean fallback) {
    }

    /**
     * 一轮的拼装结果。
     *
     * @param system    最终 system 正文
     * @param retrieval 本轮召回（调用方可能还要记日志或做 access 计数）
     */
    public record Built(String system, Retriever.Retrieval retrieval) {

        /** 直接交给 {@code LlmClient} 的消息列表：只有一条 system。 */
        public List<Map<String, Object>> messages() {
            List<Map<String, Object>> msgs = new ArrayList<>(1);
            Map<String, Object> sys = new LinkedHashMap<>();
            sys.put("role", "system");
            sys.put("content", system);
            msgs.add(sys);
            return msgs;
        }
    }

    /**
     * 拼这一轮的 system。
     *
     * <p>副作用有两个，都是源行为：召回结果写回 {@code state._lastHits}
     * （供生成成功后的 {@code rememberCard()} 用），以及召回日志一行。</p>
     */
    public Built build(String userText, String hubState) {
        Retriever.Retrieval retrieval = retriever.retrieve(userText);
        state.setLastHits(toLastHits(retrieval.hits()));
        if (!retrieval.hits().isEmpty()) {
            log.debug("RECALL {}+{} :: {}", retrieval.hits().size(), retrieval.expand().size(),
                    retrieval.ids());
        }
        String system = assemble(
                state.notes().isEmpty() ? null : PromptText.NOTES_HEADER + state.notes(),
                PromptBlocks.cardBlock(state.card(), state.cardTurn()),
                PromptBlocks.personaBlock(state.persona()),
                PromptBlocks.memoryBlock(retrieval.hits(), retrieval.expand(), state.digest()),
                PromptBlocks.workingBlock(state.working()),
                hubState,
                PromptText.CONTRACT,
                PromptText.STYLE,
                PromptText.PERSONA_HEADER + persona.text(),
                PromptText.ANCHOR,
                PromptText.USER_HEADER + userText);
        return new Built(system, retrieval);
    }

    /** 便利方法：只要消息列表。 */
    public List<Map<String, Object>> buildMessages(String userText, String hubState) {
        return build(userText, hubState).messages();
    }

    /**
     * 按固定顺序拼块（{@code n_llm.js:577-585} 的语义）。
     *
     * <p>单独抽出来是为了能单测"顺序 + 空块过滤"，不必造一整套 state。
     * {@link Map} 的哈希序无关，这里用位置参数，调用顺序就是输出顺序。</p>
     */
    public static String assemble(String... blocks) {
        List<String> kept = new ArrayList<>(blocks.length);
        for (String b : blocks) {
            if (b != null && !b.isEmpty()) {
                kept.add(b);
            }
        }
        return String.join("\n\n", kept);
    }

    /**
     * 召回结果 → {@code _lastHits}（字段顺序照抄：{@code m, score, sem, emo, kwh}）。
     *
     * <p>{@code m} 存的是**引用**而不是副本，与 JS 运行时一致：
     * {@code rememberCard()} 加 access 时要改到 memories 里那张真卡。</p>
     */
    static ArrayNode toLastHits(List<Hit> hits) {
        ArrayNode arr = NODES.arrayNode();
        for (Hit h : hits) {
            ObjectNode item = arr.addObject();
            item.set("m", h.card());
            item.put("score", h.score());
            item.put("sem", h.sem());
            item.put("emo", h.emo());
            item.put("kwh", h.kwh());
        }
        return arr;
    }

    /** 人格原文（含兜底）文本，供 /state 与调试端点用。 */
    public PersonaSource persona() {
        return persona;
    }

    /** 玩家名（可能来自 {@code NORI_PLAYER}）。 */
    public String player() {
        return player;
    }

    /** 当前检索器（{@code /memories?q=} 这类只读端点会直接复用它）。 */
    public Retriever retriever() {
        return retriever;
    }

    /** 诊断：块名 → 字符数，用来发现"某块忽然空了"。 */
    public static Map<String, Integer> sizes(String... named) {
        Map<String, Integer> out = new HashMap<>();
        for (int i = 0; i + 1 < named.length; i += 2) {
            out.put(named[i], named[i + 1] == null ? 0 : named[i + 1].length());
        }
        return out;
    }
}
