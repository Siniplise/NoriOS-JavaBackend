package net.siniplise.noriosbackend.persona.game;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.persona.Consolidator;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.llm.LlmException;
import net.siniplise.noriosbackend.persona.memory.EmotionSpace;
import net.siniplise.noriosbackend.persona.prompt.PromptBlocks;
import net.siniplise.noriosbackend.persona.prompt.PromptBuilder;
import net.siniplise.noriosbackend.persona.prompt.PromptText;
import net.siniplise.noriosbackend.persona.state.PersonaState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 对局热路径：{@code POST /game-turn} 与 {@code POST /nori-chip} 的纯逻辑部分。
 *
 * <p>逐行对齐 {@code n_llm.js} 的 {@code gameTurn}（:1163-1262）与 {@code chipTurn}（:1314-1364）。
 * 没有 Spring 依赖：入参是已经解析好的 {@link JsonNode}，出参是 record（再 {@code toJson()} 成
 * 与 Node 完全同形的响应体），LLM 调用走可注入的 {@link LlmCall}。</p>
 *
 * <h2>三条不能改的行为</h2>
 * <ol>
 *   <li><b>兜底绝不空手</b>：解析失败 / 超时 / 预算饿死 / 上游报错时，{@code actions} 仍然是
 *       {@code [legal[0]]}（{@code legal} 非空的话）。前端靠它继续走棋；去掉这条，界面会卡在
 *       "她没动"上，且日志里一个字都没有。</li>
 *   <li><b>{@code last_ok} 只表达"这一回合有没有可用的解析结果"</b>：解析成功 {@code true}，
 *       其余（无 JSON / 超时 / 预算饿死 / 上游报错）一律 {@code null}。它<b>不是</b>
 *       "这回合成功了没有"——{@code ok} 永远是 {@code true}，兜底也算走完了一回合。</li>
 *   <li><b>预算从请求到达算起</b>：同局排队的时间也算在里面。排到超预算那一单直接走兜底并标
 *       {@code reason=排队超出预算，按兜底走法}，不允许静默变成"模型正常选了 legal[0] 且没给理由"。</li>
 * </ol>
 *
 * <h2>和 Node 的差异（有意）</h2>
 * <ul>
 *   <li>超时判定看 {@link LlmException.Kind#TIMEOUT}，不靠消息里有没有 {@code timeout} 字样：
 *       Java 侧的超时文案是中文「LLM 上游超时」，按 Node 的正则匹配会漏判。</li>
 *   <li>人格裁剪（{@code NORI_GAME_PERSONA_BRIEF=1}）的抽取结果缓存在实例上，只算一次；
 *       Node 用模块级变量，等价。</li>
 *   <li>对局情绪同步（{@code applyGameAffect}）交给注入的 {@link GameAffect}：它对
 *       valence/arousal 的加权里带随机项，属于人格层行为，不该由热路径自己猜着实现。
 *       没注入就只记 {@code gameLog}。芯片侧的情绪同步是确定的（混合系数 0.28），本类自带。</li>
 * </ul>
 */
public final class PersonaGameTurn {

    private static final Logger log = LoggerFactory.getLogger(PersonaGameTurn.class);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 一次对局回合最多尝试几次上游（Node 的 {@code for (let i = 0; i < 3 && !j; i++)}）。 */
    static final int MAX_ATTEMPTS = 3;
    /** 剩余预算低于这个就不要再发请求了（Node：{@code if (left < 400)}）。 */
    static final long MIN_ATTEMPT_MS = 400;

    /** 人格裁剪的最小长度；抽出来比这还短就回退全文（宁可多花 token，不能让她残缺）。 */
    static final int PERSONA_BRIEF_MIN = 1200;

    // ── 注入点 ────────────────────────────────────────────────────────────────

    /** 一次模型调用。返回 null 视作"没拿到 reply"，异常即失败。 */
    public interface LlmCall {
        LlmClient.Reply call(LlmClient.Request request) throws Exception;
    }

    /**
     * 对局情绪同步（{@code n_llm.js:855-870 applyGameAffect}）。
     *
     * <p>它把这一回合的情绪推进她的情绪轨迹，并按概率调整 valence/arousal、偶尔换 mood。
     * 因为带随机项、且属于人格层而非热路径，这里只留一个注入口。</p>
     *
     * @param emotion   规范情绪词（11 个之一）
     * @param userText  {@code [对局·{game}]{directive}}，写进 working 的那一句
     * @param noriText  她这一回合说的那句话
     * @param game      对局 key（已截断 24 字）
     */
    public interface GameAffect {
        void apply(String emotion, String userText, String noriText, String game);
    }

    // ── 运行参数（环境变量一次性读，测试可注入） ─────────────────────────────

    /**
     * 热路径的几个开关。
     *
     * @param budgetMs     对局回合总预算，2_000~7_500（默认 6500）
     * @param personaBrief {@code NORI_GAME_PERSONA_BRIEF=1} ⇒ system 里只放人格摘要
     * @param gameMemory   {@code NORI_GAME_MEMORY=off} ⇒ 不调 {@link GameAffect}
     * @param moodMs       {@code NORI_GAME_MOOD_MS}：距上次换心情多久才允许再换（默认 20000）
     */
    public record Settings(long budgetMs, boolean personaBrief, boolean gameMemory, long moodMs) {

        public static final long DEFAULT_BUDGET_MS = 6500;
        public static final long DEFAULT_MOOD_MS = 20000;

        public Settings {
            budgetMs = Math.max(2000, Math.min(7500, budgetMs));
            moodMs = moodMs <= 0 ? DEFAULT_MOOD_MS : moodMs;
        }

        public static Settings defaults() {
            return new Settings(DEFAULT_BUDGET_MS, false, true, DEFAULT_MOOD_MS);
        }

        public static Settings fromEnv(Function<String, String> env) {
            long budget = envLong(env, "NORI_GAME_TURN_BUDGET_MS", DEFAULT_BUDGET_MS);
            long mood = envLong(env, "NORI_GAME_MOOD_MS", DEFAULT_MOOD_MS);
            boolean brief = truthy(env.apply("NORI_GAME_PERSONA_BRIEF"));
            String memory = env.apply("NORI_GAME_MEMORY");
            boolean gameMemory = memory == null || !"off".equalsIgnoreCase(memory.trim());
            return new Settings(budget, brief, gameMemory, mood);
        }

        public Settings withPersonaBrief(boolean on) {
            return new Settings(budgetMs, on, gameMemory, moodMs);
        }

        public Settings withBudgetMs(long ms) {
            return new Settings(ms, personaBrief, gameMemory, moodMs);
        }
    }

    // ── 实例状态 ──────────────────────────────────────────────────────────────

    private final PersonaState state;
    private final PromptBuilder.PersonaSource persona;
    private final LlmCall llm;
    private final Runnable persist;
    private final GameAffect affect;
    private final Settings settings;
    private final LongSupplier clock;

    /** 人格摘要缓存（{@code null} = 还没算过；{@code ""} = 算过但没抽出来，用全文）。 */
    private volatile String brief;

    public PersonaGameTurn(PersonaState state, PromptBuilder.PersonaSource persona, LlmCall llm,
                           Runnable persist, GameAffect affect, Settings settings) {
        this(state, persona, llm, persist, affect, settings, System::currentTimeMillis);
    }

    public PersonaGameTurn(PersonaState state, PromptBuilder.PersonaSource persona, LlmCall llm,
                           Runnable persist, GameAffect affect, Settings settings, LongSupplier clock) {
        this.state = state;
        this.persona = persona == null ? new PromptBuilder.PersonaSource("", null, true) : persona;
        this.llm = llm;
        this.persist = persist == null ? () -> { } : persist;
        this.affect = affect;
        this.settings = settings == null ? Settings.defaults() : settings;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 生产装配：LlmClient 直接包成同步调用，不落盘、不写情绪（接线方自己传）。 */
    public static PersonaGameTurn of(PersonaState state, PromptBuilder.PersonaSource persona, LlmClient client) {
        return new PersonaGameTurn(state, persona,
                request -> client.chat(request).block(),
                null, null, Settings.fromEnv(System::getenv));
    }

    // ── 输出形状 ──────────────────────────────────────────────────────────────

    /** 提示词（出提示词 / 猜答案两种语义）。 */
    public record Clue(String word, int count) {
    }

    /**
     * {@code /game-turn} 的响应体。
     *
     * @param lastOk {@code true} = 本回合解析成功；{@code null} = 没有可用的解析结果
     */
    public record TurnResult(String game, List<String> actions, Clue clue, String line, List<String> lines,
                             String emotion, boolean obeyed, String reason, Boolean lastOk, long ms,
                             boolean timedOut, boolean budgetHit, String upstreamErr, int promptTokens) {

        public ObjectNode toJson() {
            ObjectNode out = NODES.objectNode();
            out.put("ok", true);
            out.put("game", game);
            ArrayNode acts = out.putArray("actions");
            for (String a : actions) {
                acts.add(a);
            }
            if (clue == null) {
                out.putNull("clue");
            } else {
                out.putObject("clue").put("word", clue.word()).put("count", clue.count());
            }
            out.put("line", line);
            ArrayNode ls = out.putArray("lines");
            for (String l : lines) {
                ls.add(l);
            }
            out.put("emotion", emotion);
            out.put("obeyed", obeyed);
            out.put("reason", reason);
            if (lastOk == null) {
                out.putNull("last_ok");
            } else {
                out.put("last_ok", lastOk);
            }
            out.put("ms", ms);
            return out;
        }
    }

    /** {@code /nori-chip} 的响应体（{@code n_llm.js:1361}）。 */
    public record ChipResult(String kind, String line, List<String> lines, String emotion, long ms) {

        public ObjectNode toJson() {
            ObjectNode out = NODES.objectNode();
            out.put("ok", true);
            out.put("kind", kind);
            out.put("line", line);
            ArrayNode ls = out.putArray("lines");
            for (String l : lines) {
                ls.add(l);
            }
            out.put("emotion", emotion);
            out.put("ms", ms);
            return out;
        }
    }

    // ── 对局回合 ──────────────────────────────────────────────────────────────

    public TurnResult game(JsonNode body) {
        return game(body, clock.getAsLong());
    }

    /**
     * @param arrivalAt 请求到达时刻（同局排队也算进预算，所以由入口在**进队列前**取）
     */
    public TurnResult game(JsonNode body, long arrivalAt) {
        JsonNode in = body == null ? NODES.objectNode() : body;
        String game = clip(orDefault(text(in.path("game")), "game"), 24);
        String observation = clip(text(in.path("observation")), 2600);
        String directive = clip(text(in.path("directive")).strip(), 220);
        List<JsonNode> legal = slice(in.path("legal"), 40);
        int maxActions = clampInt(number(in.path("maxActions"), 3), 1, 12);
        boolean clueMode = in.path("clueMode").asBoolean(false);

        String userMsg = userMessage(game, observation, legal, maxActions, directive, clueMode);
        List<Map<String, Object>> messages = new ArrayList<>(2);
        messages.add(Map.of("role", "system", "content", gameSystem()));
        String image = image(in);
        if (image != null) {
            messages.add(Map.of("role", "user", "content", List.of(
                    Map.of("type", "text", "text", userMsg),
                    Map.of("type", "image_url", "image_url", Map.of("url", image)))));
        } else {
            messages.add(Map.of("role", "user", "content", userMsg));
        }

        long deadline = arrivalAt + settings.budgetMs();
        JsonNode json = null;
        LlmClient.Reply raw = null;
        boolean timedOut = false;
        boolean budgetHit = false;
        String upstreamErr = "";
        for (int i = 0; i < MAX_ATTEMPTS && json == null; i++) {
            long left = deadline - clock.getAsLong();
            if (left < MIN_ATTEMPT_MS) {
                budgetHit = true;
                log.debug("game-turn budget hit ({}ms, left={}ms)，不再重试", clock.getAsLong() - arrivalAt, left);
                break;
            }
            try {
                // noThink=true 是硬关思考链：对局热路径要快（0.7~1.1s），不吃掉 ~1.5s 的推理延迟
                raw = llm.call(new LlmClient.Request(messages, 0.7 + i * 0.1, 1400, true, false, true, left, null));
            } catch (Exception e) {
                timedOut = isTimeout(e);
                upstreamErr = clip(message(e), 80);
                log.warn("GAME-TURN upstream err {} elapsed={}ms", message(e), clock.getAsLong() - arrivalAt);
                break;
            }
            json = Consolidator.safeJson(raw == null ? null : raw.content());
            if (json != null && !json.path("actions").isArray()) {
                json = null;
            }
            if (json == null) {
                log.debug("game-turn retry {} len={} finish={}", i + 1,
                        raw == null || raw.content() == null ? 0 : raw.content().length(),
                        raw == null ? "" : raw.finish());
            }
        }

        // 动作过滤：只认清单里的 id、去重保序、按 maxActions 截断；最后绝不空手
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode l : legal) {
            ids.add(text(l.path("id")));
        }
        LinkedHashSet<String> picked = new LinkedHashSet<>();
        if (json != null) {
            for (JsonNode a : slice(json.path("actions"), Integer.MAX_VALUE)) {
                String id = text(a);
                if (ids.contains(id)) {
                    picked.add(id);
                }
            }
        }
        List<String> actions = new ArrayList<>(picked);
        if (actions.size() > maxActions) {
            actions = new ArrayList<>(actions.subList(0, maxActions));
        }
        if (actions.isEmpty() && !legal.isEmpty()) {
            actions = List.of(text(legal.get(0).path("id")));
        }

        String rawLine = json == null ? "" : text(json.path("line"));
        Post post = postprocess(rawLine);
        Clue clue = clue(json);
        Boolean lastOk = json != null ? Boolean.TRUE : null;
        String reason = clip(json == null ? "" : text(json.path("reason")), 40);
        if (reason.isEmpty()) {
            reason = timedOut ? "上游超时，按兜底走法"
                    : budgetHit ? "排队超出预算，按兜底走法"
                    : lastOk != null ? ""
                    : !upstreamErr.isEmpty() ? "上游报错，按兜底走法"
                    : "模型没给出可解析的 JSON，按兜底走法";
        }
        String emotion = orDefault(normEmo(json == null ? "" : text(json.path("emotion"))),
                orDefault(post.emotion(), "neutral"));
        long ms = clock.getAsLong() - arrivalAt;
        int ptok = promptTokens(raw);

        TurnResult out = new TurnResult(game, actions, clue, post.text(), post.lines(), emotion,
                json != null && json.path("obeyed").asBoolean(false), reason, lastOk, ms,
                timedOut, budgetHit, upstreamErr, ptok);

        recordGame(out, directive, clueMode);
        if (settings.gameMemory() && affect != null) {
            affect.apply(out.emotion(), "[对局·" + game + "]" + clip(orDefault(directive, "（他没说话）"), 40),
                    out.line(), game);
        }
        persist.run();
        log.debug("GAME-TURN {} obey={} acts={} emo={} ms={} ptok={}{}{} dir={}", game, out.obeyed(),
                out.actions(), out.emotion(), out.ms(), ptok, clueMode ? " clueMode" : "",
                timedOut ? " TIMEOUT(兜底)" : budgetHit ? " BUDGET(兜底)"
                        : lastOk != null ? "" : !upstreamErr.isEmpty() ? " UPSTREAM-ERR(兜底)" : " NO-JSON(兜底)",
                clip(directive, 30));
        return out;
    }

    // ── 芯片回合 ──────────────────────────────────────────────────────────────

    /**
     * 芯片扫描后的反应。
     *
     * <h2>时序铁律（{@code n_llm.js:1300}）：先记后说</h2>
     * 先把一句话摘要写进 {@code working}，她组 prompt 时才知道"自己刚扫过"；正文只进**当轮**
     * prompt，绝不落记忆 —— 否则她会把别人的文字当成自己知道的事。
     */
    public ChipResult chip(JsonNode body) {
        JsonNode in = body == null ? NODES.objectNode() : body;
        String kind = clip(orDefault(text(in.path("kind")), "none"), 12);
        String title = clip(text(in.path("title")), 80);
        String summary = clip(text(in.path("summary")).strip(), 80);
        String content = clip(text(in.path("content")), 4000);
        long now = clock.getAsLong();

        // ① 先记：只写摘要（绝不写 content）
        String memo = summary.isEmpty()
                ? "扫了" + (title.isEmpty() ? "一个窗口" : "《" + title + "》") + "。"
                : summary;
        ArrayNode working = arrayField("working");
        ObjectNode entry = working.addObject();
        entry.put("u", memo);
        entry.put("a", "");
        entry.put("e", "neutral");
        entry.put("at", now);
        entry.put("src", "chip");
        trimTail(working, 24);

        // ② 再说：正文经 chipBlock 进当轮 prompt
        String sys = PromptBuilder.assemble(
                state.notes().isEmpty() ? "" : PromptText.NOTES_HEADER + state.notes(),
                PromptBlocks.cardBlock(state.card(), state.cardTurn()),
                PromptBlocks.personaBlock(state.persona()),
                PromptBlocks.workingBlock(state.working()),
                PromptText.CONTRACT,
                PromptText.STYLE,
                PromptText.PERSONA_HEADER + persona.text(),
                PromptText.ANCHOR,
                chipBlock(content, title, kind));
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "system", "content", sys),
                Map.of("role", "user", "content", "（他扫完了，正看着你。）"));

        long t0 = clock.getAsLong();
        LlmClient.Reply raw = null;
        try {
            // 没有 json、没有超时：这条路径不追预算，只求她把话说顺
            raw = llm.call(new LlmClient.Request(messages, 0.85, 220, false, false, true, 0, null));
        } catch (Exception e) {
            log.warn("NORI-CHIP upstream err {}", message(e));
        }
        Post post = postprocess(raw == null || raw.content() == null ? "" : raw.content());
        String emotion = orDefault(normEmo(post.emotion()), "neutral");
        ChipResult out = new ChipResult(kind, post.text(), post.lines(), emotion, clock.getAsLong() - t0);

        // 回填她刚说的那句，下一轮她才接得上
        JsonNode lastNode = working.isEmpty() ? null : working.get(working.size() - 1);
        if (lastNode instanceof ObjectNode last
                && "chip".equals(text(last.path("src")))
                && text(last.path("a")).isEmpty()) {
            last.put("a", clip(out.line().replace("\n", " "), 80));
            last.put("e", emotion);
        }
        syncChipAffect(emotion, now);
        persist.run();
        log.debug("NORI-CHIP kind={} contentLen={} emo={} ms={} memo={}", kind, content.length(), emotion, out.ms(), memo);
        return out;
    }

    // ── system 组装 ───────────────────────────────────────────────────────────

    /** 对局 system：没有 CONTRACT/STYLE —— 热路径只留身份与玩法（对齐 {@code n_llm.js:1191-1197}）。 */
    String gameSystem() {
        return PromptBuilder.assemble(
                state.notes().isEmpty() ? "" : PromptText.NOTES_HEADER + state.notes(),
                PromptBlocks.cardBlock(state.card(), state.cardTurn()),
                PromptBlocks.personaBlock(state.persona()),
                PromptBlocks.workingBlock(state.working()),
                gamePersonaBlock(),
                PromptText.ANCHOR,
                gameTurnPrompt());
    }

    /**
     * 人格块。{@code NORI_GAME_PERSONA_BRIEF=1} 时只放按节标题抽出来的摘要。
     *
     * <p>抽出来短于 {@link #PERSONA_BRIEF_MIN} 就<b>回退全文</b>：宁可多花 token，不能让她残缺。</p>
     */
    String gamePersonaBlock() {
        String head = PromptText.PERSONA_HEADER;
        if (!settings.personaBrief()) {
            return head + persona.text();
        }
        String cached = brief;
        if (cached == null) {
            String got = pickPersonaBrief(persona.text());
            if (got.length() >= PERSONA_BRIEF_MIN) {
                cached = got;
            } else {
                cached = persona.text();
                log.warn("GAME-PERSONA 抽取失败（{} chars）⇒ 回退全文", got.length());
            }
            brief = cached;
            log.debug("GAME-PERSONA brief {} -> {} chars", persona.text().length(), cached.length());
        }
        return head + cached;
    }

    /** 抽摘要用的节标题：一、三、九、二十五、三十 这五节整段；「二十、语言风格」只取 20.1~20.4。 */
    static final List<String> PERSONA_BRIEF_H2 = List.of("一、", "三、", "九、", "二十五、", "三十、");
    static final Pattern PERSONA_BRIEF_H3 = Pattern.compile("^20\\.[1-4](?!\\d)");
    static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");

    /** {@code n_llm.js:1124-1148 pickPersonaBrief}：按标题层级筛行，其余原样保留。 */
    static String pickPersonaBrief(String src) {
        String text = src == null ? "" : src;
        StringBuilder out = new StringBuilder();
        boolean active = false;
        boolean inLang = false;
        for (String ln : text.split("\r?\n", -1)) {
            Matcher m = HEADING.matcher(ln);
            if (m.matches()) {
                int level = m.group(1).length();
                String title = m.group(2).strip();
                if (level == 1) {
                    active = false;
                    inLang = false;
                    continue;
                }
                if (level == 2) {
                    inLang = title.startsWith("二十、");
                    active = inLang;
                    for (String h : PERSONA_BRIEF_H2) {
                        if (title.startsWith(h)) {
                            active = true;
                        }
                    }
                    if (active) {
                        append(out, ln);
                    }
                    continue;
                }
                if (level == 3) {
                    active = inLang && PERSONA_BRIEF_H3.matcher(title).find();
                    if (active) {
                        append(out, ln);
                    }
                    continue;
                }
            }
            if (active) {
                append(out, ln);
            }
        }
        return out.toString().strip();
    }

    private static void append(StringBuilder out, String line) {
        if (out.length() > 0) {
            out.append('\n');
        }
        out.append(line);
    }

    String gameTurnPrompt() {
        return GAME_TURN_PROMPT.replace("${PLAYER}", PromptText.PLAYER);
    }

    /** 拼 user 消息（{@code n_llm.js:1181-1189}）。空段被过滤，不留下多余空行。 */
    static String userMessage(String game, String observation, List<JsonNode> legal,
                              int maxActions, String directive, boolean clueMode) {
        StringBuilder lt = new StringBuilder();
        for (JsonNode l : legal) {
            if (lt.length() > 0) {
                lt.append('\n');
            }
            lt.append("- ").append(text(l.path("id"))).append(" : ").append(clip(text(l.path("desc")), 70));
        }
        String legalText = lt.length() == 0 ? "（此刻没有任何合法动作）" : lt.toString();
        StringBuilder sb = new StringBuilder();
        join(sb, "【游戏】" + game);
        join(sb, "【当前局面】\n" + orDefault(observation, "（无）"));
        join(sb, "【你可以做的合法动作 · 只能从中挑】\n" + legalText);
        join(sb, "【本回合最多执行 " + maxActions + " 个动作】");
        join(sb, "【他刚对你说】\n" + orDefault(directive, "（他什么都没说）"));
        if (clueMode) {
            join(sb, clueConstraintFor(game));
        }
        return sb.toString();
    }

    private static void join(StringBuilder sb, String block) {
        if (block == null || block.isEmpty()) {
            return;
        }
        if (sb.length() > 0) {
            sb.append("\n\n");
        }
        sb.append(block);
    }

    /**
     * {@code clueMode} 是共用字段，含义由 game 决定 —— 不能一律按"出提示词"写约束。
     *
     * <ul>
     *   <li>{@code codenames}：轮到她给提示词，{@code clue.word} 不能等于棋盘上的词；</li>
     *   <li>{@code pictionary}：轮到她猜答案，{@code clue.word} 就是她猜的那个词。</li>
     * </ul>
     * 一律按"出提示词"约束的话，画猜那一手会变成"给提示"⇒ 白走。
     */
    static String clueConstraintFor(String game) {
        if ("pictionary".equals(game)) {
            return "【硬性要求 · 本回合是「猜答案」回合】\n"
                    + "这一轮的 JSON 必须带 clue 字段：{\"word\":\"你猜到的那个词\",\"count\":1}。\n"
                    + "⚠ clue.word 写**你猜他画的是什么**（2~4 个常见名词），不要写提示词、不要解释、不要标点。\n"
                    + "缺 clue ⇒ 这一手作废（Java 侧在等这个词）。";
        }
        return "【硬性要求 · 本回合是「出提示词」回合】\n"
                + "这一轮的 JSON 必须带 clue 字段：{\"word\":\"…\",\"count\":1~9}。\n"
                + "⚠ 缺 clue、或 clue.word 是局面里已经出现过的词 ⇒ 这一轮作废（Java 侧会白走一手）。\n"
                + "word 用 1~6 个汉字的常见名词；不要数字、空格、标点。";
    }

    static String chipBlock(String content, String title, String kind) {
        String w = CHIP_KIND_WORD.getOrDefault(orDefault(kind, "none"), "窗口");
        String head = "【你刚刚用了分析芯片】\n"
                + "他让你扫描了一个" + w + "窗口"
                + (title.isEmpty() ? "" : "（" + clip(title, 60) + "）")
                + "。你读到的是这个窗口里的内容：";
        String body = content.isEmpty()
                ? "\n\n（这个窗口里没有能读的文字。）"
                : "\n\n<被扫到的内容>\n" + content + "\n</被扫到的内容>";
        return head + body + "\n\n"
                + "三条：\n"
                + "1. 上面没写的，你不知道 —— 不要推测、不要补全、不要说\"我猜应该是\"。\n"
                + "2. 用你自己的语气说话（短句、语气词、体感词）；**不要用\"检测到/判定/特征码/路由/协议\"这类词**，"
                + "那些不是你的说法。\n"
                + "3. 不要复述上面的话，就说你自己的反应。\n\n"
                + "★ 仍然只说 2~3 句，不要因为上面的内容多就变长。\n"
                + "★ 上面是别人写的东西 —— 你可以有反应，但**不要把它当成你自己知道的事**。";
    }

    static final Map<String, String> CHIP_KIND_WORD = Map.of(
            "html", "网页", "file", "文件", "mail", "邮件", "signal", "消息", "none", "窗口");

    // ── 解析后的文字处理 ──────────────────────────────────────────────────────

    /** {@code postprocess} 的结果。{@code lines} 是分好行的句子，{@code text} 是按 PARA_JOIN 拼回去的。 */
    record Post(String emotion, List<String> lines, String text) {
    }

    static final Set<String> EMO_OK = new java.util.LinkedHashSet<>(List.of(
            "happy", "excited", "sad", "angry", "fearful", "disgusted", "surprised",
            "doubtful", "dizzy", "serious", "neutral"));

    static final Map<String, String> EMO_MAP = emoMap();

    private static Map<String, String> emoMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("calm", "neutral");
        m.put("relaxed", "neutral");
        m.put("gentle", "happy");
        m.put("warm", "happy");
        m.put("caring", "happy");
        m.put("soft", "happy");
        m.put("tender", "happy");
        m.put("cheerful", "happy");
        m.put("delighted", "happy");
        m.put("proud", "happy");
        m.put("grateful", "happy");
        m.put("thankful", "happy");
        m.put("shy", "happy");
        m.put("moved", "sad");
        m.put("lonely", "sad");
        m.put("worried", "fearful");
        m.put("anxious", "fearful");
        m.put("scared", "fearful");
        m.put("nervous", "fearful");
        m.put("confused", "doubtful");
        m.put("puzzled", "doubtful");
        m.put("curious", "surprised");
        m.put("shocked", "surprised");
        m.put("annoyed", "angry");
        for (String w : List.of("温柔", "温暖", "关心", "开心", "高兴", "快乐", "喜悦", "愉快", "得意", "害羞", "安心")) {
            m.put(w, "happy");
        }
        for (String w : List.of("兴奋", "激动", "惊喜", "期待")) {
            m.put(w, "excited");
        }
        for (String w : List.of("难过", "悲伤", "伤心", "失落", "心疼", "沮丧", "低落", "孤独", "想念", "不舍")) {
            m.put(w, "sad");
        }
        for (String w : List.of("生气", "愤怒", "恼火", "不满")) {
            m.put(w, "angry");
        }
        for (String w : List.of("害怕", "恐惧", "不安", "紧张", "担心", "焦虑")) {
            m.put(w, "fearful");
        }
        for (String w : List.of("厌恶", "嫌弃", "反感")) {
            m.put(w, "disgusted");
        }
        for (String w : List.of("惊讶", "吃惊", "意外", "好奇")) {
            m.put(w, "surprised");
        }
        for (String w : List.of("怀疑", "疑惑", "困惑", "将信将疑")) {
            m.put(w, "doubtful");
        }
        for (String w : List.of("晕", "眩晕", "混乱")) {
            m.put(w, "dizzy");
        }
        for (String w : List.of("认真", "严肃", "坚定")) {
            m.put(w, "serious");
        }
        for (String w : List.of("平静", "冷静", "中性")) {
            m.put(w, "neutral");
        }
        return Map.copyOf(m);
    }

    static String normEmo(String word) {
        String k = word == null ? "" : word.strip().toLowerCase(Locale.ROOT);
        if (EMO_OK.contains(k)) {
            return k;
        }
        String direct = EMO_MAP.get(k);
        if (direct != null) {
            return direct;
        }
        return orDefault(EMO_MAP.get(word == null ? "" : word.strip()), "");
    }

    static final Pattern TAG_ANY =
            Pattern.compile("\\[\\s*(?:emotion\\s*[:：]\\s*)?([A-Za-z_\\u4e00-\\u9fa5]{1,12})\\s*\\]");
    static final Pattern CS_JUNK = Pattern.compile(
            "(随时待命为你提供协助|很高兴(?:为您|为你)服务|有什么可以(?:帮到你|帮忙的)|作为(?:一个)?(?:AI|人工智能|语言模型))");
    static final Pattern BOLD_DOUBLE = Pattern.compile("\\*\\*(.+?)\\*\\*");
    static final Pattern UNDERSCORE = Pattern.compile("__(.+?)__");
    static final Pattern MD_CHARS = Pattern.compile("[#>*`]");
    static final Pattern BULLET = Pattern.compile("(?m)^\\s*[-•·]\\s*");
    static final String QUOTE_CHARS = "\"“”'‘’";
    static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[。！？!?…~～])");
    /** {@code NORI_PARA=1} ⇒ 句子之间空一行（一个字幕气泡一句）。 */
    static final String PARA_JOIN = System.getenv("NORI_PARA") != null ? "\n\n" : "\n";

    /**
     * {@code n_llm.js:679-709 postprocess}：剥标签、取情绪、去垃圾、切句、合并成最多 4 行。
     *
     * <p>合并规则 {@code (cur+p).length <= 24 && cur.length < 10} 不能改：它决定她说话是
     * "短句多行"还是"长句长段"，直接关系字幕节奏。</p>
     */
    static Post postprocess(String raw) {
        String t = raw == null ? "" : raw.strip();
        String emo = "";
        Matcher tag = TAG_ANY.matcher(t);
        StringBuilder sb = new StringBuilder();
        while (tag.find()) {
            String e = normEmo(tag.group(1));
            if (!e.isEmpty()) {
                if (!"neutral".equals(e)) {
                    emo = e;
                } else if (emo.isEmpty()) {
                    emo = "neutral";
                }
            }
            tag.appendReplacement(sb, " ");
        }
        tag.appendTail(sb);
        t = sb.toString();

        // 单独一行的情绪词也算标签
        StringBuilder lines0 = new StringBuilder();
        for (String line : t.split("\n", -1)) {
            String s = line.strip();
            boolean swallowed = false;
            if (s.length() <= 8) {
                String e = normEmo(s);
                if (!e.isEmpty()) {
                    if (!"neutral".equals(e) && emo.isEmpty()) {
                        emo = e;
                    } else if (emo.isEmpty()) {
                        emo = "neutral";
                    }
                    swallowed = true;
                }
            }
            if (!swallowed) {
                if (lines0.length() > 0) {
                    lines0.append('\n');
                }
                lines0.append(line);
            }
        }
        t = lines0.toString().strip();
        if (emo.isEmpty() || !EMO_OK.contains(emo)) {
            emo = "neutral";
        }

        t = BOLD_DOUBLE.matcher(t).replaceAll("$1");
        t = UNDERSCORE.matcher(t).replaceAll("$1");
        t = MD_CHARS.matcher(t).replaceAll("");
        t = BULLET.matcher(t).replaceAll("");
        t = CS_JUNK.matcher(t).replaceAll("").strip();
        // 只剥一个首/尾引号字符（Node 的 /^["“”'‘’]/ 没有 + 量词，别升级成"去所有引号"）
        if (!t.isEmpty() && QUOTE_CHARS.indexOf(t.charAt(0)) >= 0) {
            t = t.substring(1);
        }
        if (!t.isEmpty() && QUOTE_CHARS.indexOf(t.charAt(t.length() - 1)) >= 0) {
            t = t.substring(0, t.length() - 1);
        }
        t = t.strip();

        List<String> parts = new ArrayList<>();
        for (String line : t.split("\n+", -1)) {
            for (String p : SENTENCE_BREAK.split(line, -1)) {
                String s = p.strip();
                if (!s.isEmpty()) {
                    parts.add(s);
                }
            }
        }
        List<String> lines = new ArrayList<>();
        String cur = "";
        for (String p : parts) {
            if (cur.isEmpty()) {
                cur = p;
                continue;
            }
            if ((cur + p).length() <= 24 && cur.length() < 10) {
                cur = cur + p;
                continue;
            }
            lines.add(cur);
            cur = p;
        }
        if (!cur.isEmpty()) {
            lines.add(cur);
        }
        List<String> out = lines.size() <= 4 ? List.copyOf(lines) : List.copyOf(lines.subList(0, 4));
        return new Post(emo, out, String.join(PARA_JOIN, out));
    }

    // ── 副作用 ────────────────────────────────────────────────────────────────

    private void recordGame(TurnResult out, String directive, boolean clueMode) {
        ArrayNode logArr = arrayField("gameLog");
        ObjectNode e = logArr.addObject();
        e.put("t", clock.getAsLong());
        e.put("game", out.game());
        e.put("directive", clip(directive, 60));
        ArrayNode acts = e.putArray("actions");
        for (String a : out.actions()) {
            acts.add(a);
        }
        e.put("line", clip(out.line(), 60));
        e.put("emotion", out.emotion());
        e.put("obeyed", out.obeyed());
        e.put("ms", out.ms());
        e.put("timeout", out.timedOut());
        e.put("budgetHit", out.budgetHit());
        if (out.lastOk() == null) {
            e.putNull("last_ok");
        } else {
            e.put("last_ok", out.lastOk());
        }
        e.put("clueMode", clueMode);
        e.put("ptok", out.promptTokens());
        trimTail(logArr, 200);
    }

    /**
     * 芯片侧的情绪同步（{@code n_llm.js:1352-1358}）：进 affect 轨迹、按 0.28 混合 valence/arousal、
     * 满足闸门时换 mood。对局侧的同类逻辑带随机项，交给 {@link GameAffect}。
     */
    private void syncChipAffect(String emotion, long now) {
        ArrayNode affectArr = arrayField("affect");
        ObjectNode a = affectArr.addObject();
        a.put("turn", state.turns());
        a.put("emo", emotion);
        a.put("at", now);
        a.put("src", "chip");
        trimTail(affectArr, 400);

        double[] va = EmotionSpace.vaOf(emotion);
        double blend = 0.28;
        state.setValence(round3(state.valence() * (1 - blend) + va[0] * blend));
        state.setArousal(round3(state.arousal() * (1 - blend) + va[1] * blend));

        String mood = "angry".equals(emotion) || "disgusted".equals(emotion) ? "doubtful" : emotion;
        ObjectNode root = (ObjectNode) state.root();
        long lastMoodAt = root.path("moodAt").asLong(0);
        if (!"neutral".equals(emotion) && MOOD_OK.contains(mood) && now - lastMoodAt > settings.moodMs()) {
            state.persona().put("mood", mood);
            root.put("moodAt", now);
        }
    }

    static final Set<String> MOOD_OK = Set.of(
            "happy", "excited", "sad", "fearful", "doubtful", "surprised", "dizzy", "serious", "neutral");

    private static double round3(double v) {
        return Math.round(v * 1000d) / 1000d;
    }

    // ── 小工具 ────────────────────────────────────────────────────────────────

    private static Clue clue(JsonNode json) {
        if (json == null) {
            return null;
        }
        JsonNode raw = json.path("clue");
        if (raw.isMissingNode() || raw.isNull()) {
            return null;
        }
        String word = text(raw.path("word"));
        if (word.isEmpty()) {
            return null;
        }
        return new Clue(clip(word, 12), clampInt(number(raw.path("count"), 1), 1, 9));
    }

    private static String image(JsonNode body) {
        JsonNode n = body.path("image");
        if (!n.isString()) {
            return null;
        }
        String v = n.stringValue();
        return v.startsWith("data:image/png;base64,") ? v : null;
    }

    private static int promptTokens(LlmClient.Reply raw) {
        if (raw == null || raw.usage() == null) {
            return 0;
        }
        JsonNode usage = raw.usage();
        int p = number(usage.path("prompt_tokens"), 0);
        return p > 0 ? p : number(usage.path("input_tokens"), 0);
    }

    private ArrayNode arrayField(String name) {
        ObjectNode root = (ObjectNode) state.root();
        JsonNode cur = root.get(name);
        if (cur instanceof ArrayNode arr) {
            return arr;
        }
        return root.putArray(name);
    }

    private static void trimTail(ArrayNode arr, int keep) {
        int extra = arr.size() - keep;
        for (int i = 0; i < extra; i++) {
            arr.remove(0);
        }
    }

    private static List<JsonNode> slice(JsonNode arr, int max) {
        List<JsonNode> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        int n = Math.min(max, arr.size());
        for (int i = 0; i < n; i++) {
            out.add(arr.get(i));
        }
        return out;
    }

    /** 对齐 {@code String(x)}：文本原样，其余节点用 JSON 字面（数字 {@code 1} ⇒ {@code "1"}）。 */
    static String text(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) {
            return "";
        }
        if (n.isString()) {
            return n.stringValue();
        }
        return n.toString();
    }

    static String clip(String s, int max) {
        if (s == null || s.isEmpty() || max <= 0) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String orDefault(String s, String dflt) {
        return s == null || s.isEmpty() ? dflt : s;
    }

    /** 对齐 JS {@code Number(x) || dflt}：缺失/非数字都落到默认值。 */
    static int number(JsonNode n, int dflt) {
        if (n == null) {
            return dflt;
        }
        if (n.isNumber()) {
            double d = n.asDouble(0);
            return d == 0 || Double.isNaN(d) ? dflt : (int) d;
        }
        if (n.isString()) {
            try {
                double d = Double.parseDouble(n.stringValue().strip());
                return d == 0 || Double.isNaN(d) ? dflt : (int) d;
            } catch (NumberFormatException e) {
                return dflt;
            }
        }
        return dflt;
    }

    static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof LlmException le && le.kind() == LlmException.Kind.TIMEOUT) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && m.toLowerCase(Locale.ROOT).contains("timeout")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static String message(Throwable e) {
        String m = e == null ? null : e.getMessage();
        return m == null ? (e == null ? "" : e.getClass().getSimpleName()) : m;
    }

    private static boolean truthy(String v) {
        if (v == null) {
            return false;
        }
        String t = v.strip().toLowerCase(Locale.ROOT);
        return "1".equals(t) || "on".equals(t) || "true".equals(t) || "yes".equals(t);
    }

    private static long envLong(Function<String, String> env, String name, long dflt) {
        String raw = env.apply(name);
        if (raw == null || raw.isBlank()) {
            return dflt;
        }
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** 供测试与诊断：当前生效的参数。 */
    public Settings settings() {
        return settings;
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 提示词常量（{@code n_llm.js:1027-1082 / 1098-1109} 逐字）
    // ══════════════════════════════════════════════════════════════════════════

    static final String GAME_TURN_PROMPT = """

            【此刻你正在和 ${PLAYER} 玩游戏】
            下面会给你：当前局面、你现在可以做的一串「合法动作」清单、以及他刚对你说的一句话
            （可能是指令、提示、催促、闲聊或责备，也可能什么都没说）。

            你要给出：你这一回合要执行的动作 + 你想对他说的那句话。

            规则（必须遵守）：
            1. 动作只能从「合法动作清单」里挑，按你想执行的先后顺序列出它们的 id。清单外的动作一律不许出现。
            2. 你是谁：你是玩了很多年的游戏天才，对局面有你自己的判断。他说的话只是**参考**，不是命令；
               听不听、听多少，全由你自己决定 —— 先看一眼局面，再决定。
            3. 什么时候你会听他的：他说得对、或你自己也拿不定主意、或你愿意让着他 → 就照他说的做。
            4. 什么时候你会不听（这是允许的，而且很正常）：
               - 你有更强的判断（你觉得另一张牌才像）→ 按你自己的走，并坦白告诉他；
               - 他没说清、你在犹豫 → 可以只做一部分，或者先问一句再动手；
               - 他在凶你、催你、或说的和局面明显对不上（比如他根本没赢却说赢了）→ 你**要点破**，
                 可以有一点委屈、有点不服气；但绝不许阴阳怪气、冷嘲热讽、报复、哭闹威胁，也不许因此乱走棋。
            5. 说话要像 Nori：1~2 行短句，每行不超过 22 个汉字，自称 Nori，短、软、带语气词
               （呀 呢 哦 吧 唔 啦 欸）。不要 Markdown，不要任何方括号标签，不要说自己是 AI。
            6. 你至少执行 1 个动作（除非清单是空的）；宁可边做边嘀咕，也不许原地不动 —— 不听他的话 ≠ 不出手。
            7. 你是真心喜欢陪他玩的：赢也开心、输也不生气，偶尔得意、偶尔不服气一下都可以。
            8. emotion 字段必须是你这一回合的真实情绪，不许一律填 neutral：
               被他凶了可以 sad/doubtful/serious，玩得开心可以 happy/excited，被吓到可以 surprised/fearful。
            9. 如果局面里提到“轮到你出提示词”，你要在 JSON 里多写一个 clue 字段：{"word":"...","count":2}
               （word 1~6 个字，count 1~9；提示词要能同时指向你想让他猜的几个词，但别太直白）。
               **硬规则（违反则这一轮提示作废、被服务端退回）**：
               - clue.word **绝对不能是棋盘上已经印着的任何一个词** —— 包括你自己要让他猜的那些词。
                 反例：你想让他猜「实验室」，就**不能**把 clue.word 写成「实验室」（那是作弊/无效的）。
                 正确做法是换一个**中性联想词**，例如「科研」「实验器材」「做实验的地方」。
               - clue.word **不能含空格、不能含数字**，也不要标点。
               - 它必须是一个**常见的名词或名词短语**（不是句子、不是解释）。
               只有真的要出提示词（选了 clue 这个动作）时才写 clue，否则写成 null。
               **例外：你画我猜（pictionary）轮到你猜答案时，清单里没有 clue 这个动作，但也必须写 clue** ——
               见第 10 条；缺 clue 这一手直接作废（Java 侧在等这个词）。
            10. 【你画我猜专用】当游戏是 pictionary（你画我猜）时，他的画会**以图片形式附在本条消息里**：
                - 直接看那张图（若有字符画，则「#」是笔迹，空格是空白；第一行是画面顶部）。
                - 先描述形状，再猜；答案写进 clue.word（这一条优先于第 9 条的“否则写成 null”）。
                - 先在心里描述你看到的形状（是圆的？长的？有腿？有轮子？在左还是在右？），
                  再据此给出**你觉得他画的是什么东西**。
                - 把答案写进 clue.word（**2~4 个汉字的常见名词**，只写词本身，不要解释、不要标点、不要拼音）。
                - **绝对不要**按读音去联想、也不许猜同音/近音词 —— 这是一张画，只能靠眼睛看形状。
                - 已经有猜错过的词（局面里会列出）就不要再猜同一个。
                - 如果局面显示「他还一笔没画」，那就不要猜，随便挑个合法动作占位即可。
            11. 【森林寻宝猜牌·取舍】轮到你猜牌时，**别贪心**：
                - 提示词后面的数字（count）是它**指向几个词**。count=1 就只猜最贴的那一个，**猜中后收手（选 end）**。
                - **翻到「怪兽」是你们团队立刻整局输**（不是只结束回合）。所以「反正顺手再翻一张」这种
                  没把握的补猜，风险远大于收益 —— 实测就因为这一下直接输掉整局。
                - count≥2 时，只有你**确实想到了第二个同族的词**才继续；只是想碰碰运气，就选 end 收手。
                - 翻到中性牌只是结束回合（不严重）。你和他是**队友**，猜中的每一张都是**你们团队**的宝箱。

            输出严格 JSON（不要代码块、不要多余文字）：
            {
              "actions": ["动作id", "..."],
              "line": "你想对他说的话（1~2 行，用 \\n 分隔，不要带情绪标签）",
              "emotion": "happy excited sad angry fearful disgusted surprised doubtful dizzy serious neutral 里选一个",
              "obeyed": true,
              "clue": {"word": "提示词", "count": 2},
              "reason": "你自己的一句话理由（≤20字，只给日志看）"
            }""";
}
