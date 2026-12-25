package net.siniplise.noriosbackend.persona;

import java.io.IOException;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.memory.EmotionSpace;
import net.siniplise.noriosbackend.persona.memory.MemoryCards;
import net.siniplise.noriosbackend.persona.prompt.PromptBuilder;
import net.siniplise.noriosbackend.persona.prompt.StandardMemory;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import net.siniplise.noriosbackend.persona.state.PersonaStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一轮对话的编排：{@code n_llm.js:1564-1723}（{@code POST /v1/chat/completions}）的 Java 移植。
 *
 * <h2>它负责什么</h2>
 * <ol>
 *   <li>从请求里取最后一条 user 文本、{@code body.model}、枢纽情境（{@code 【NoriOS 系统状态} /
 *       {@code 【NoriOS 对局记录} 的 system 消息）；</li>
 *   <li>{@link PromptBuilder#build(String, String)} 重建成一条 system，交给 {@link LlmClient}；</li>
 *   <li>失败重试三次（temperature 0.85 / 0.90 / 0.95，间隔 500ms），再把回复过一遍
 *       {@link #postprocess(String)}：剥掉情绪标签、按句切块、限 4 行；</li>
 *   <li>写人格状态（turns / working / affect / gameLog / lastAt / gameMood / log）并落盘；</li>
 *   <li>回复离开关键路径之后，交给 {@link Consolidator} 整理记忆。</li>
 * </ol>
 *
 * <h2>战报（{@code isReport}）为什么单独一条路</h2>
 * 「游戏战报」是机器文本，不是玩家在说话。它<b>不能</b>驱动印象卡与关系数值 —— 源事故
 * B-023「把你当对手」就是机器文本整张重写了印象卡。所以：
 * <ul>
 *   <li>system 末尾追加「这是游戏内的战报，不是玩家在跟你聊天」；</li>
 *   <li>working / affect 标 {@code src:'report'}，只写 {@code gameLog}，并轻量混合情绪坐标
 *       （{@code valence/arousal} 乘 0.22），不碰 trust / intimacy；</li>
 *   <li>记忆整理走 90s 限流。</li>
 * </ul>
 *
 * <h2>线程</h2>
 * 所有状态读写都在 {@code lock} 里。回复生成（几秒）也占着锁 —— 单机单玩家，
 * 用「串行」换「不写坏 427KB 的状态文件」是划算的：Node 侧是单线程事件循环，
 * 本来也不会同时改两轮的状态。
 */
@Service
public class PersonaService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PersonaService.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 战报的文本指纹（与 {@link Consolidator#REPORT_MARK} 同一个）。 */
    public static final String REPORT_MARK = "【NoriOS战报";

    /**
     * 任务书要求把「对局记录」也当战报处理。
     *
     * <p>Node 只在 {@code userText} 上判 {@link #REPORT_MARK}；{@code 【NoriOS 对局记录}
     * 在 Node 里是 <b>system</b> 消息的枢纽标记。这里是刻意的超集：万一拼接器把它当成
     * user 消息发下来，也不能让她把机器记录当玩家的话来回应。</p>
     */
    public static final String HUB_RECORD_MARK = "【NoriOS 对局记录";

    /** 枢纽状态标记（{@code n_llm.js:599}，注意 NoriOS 后面有空格）。 */
    public static final List<String> HUB_MARKS = List.of("【NoriOS 系统状态", HUB_RECORD_MARK);

    static final String DEFAULT_MODEL = "deepseek-flash";
    private static final String STATE_FILE_NAME = "nori_llm_state.json";

    /** 与 Node 一致的请求温度阶梯。 */
    private static final double TEMP_BASE = 0.85;
    private static final double TEMP_STEP = 0.05;
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BACKOFF_MS = 500;

    private static final int MAX_LINES = 4;
    private static final int MAX_WORKING = 24;
    private static final int MAX_AFFECT = 400;
    private static final int MAX_GAME_LOG = 200;
    private static final int MAX_LOG = 200;
    private static final int MAX_HUB_LOG = 120;

    /** 战报记忆整理限流（{@code NORI_GAME_CONSOLIDATE_MS}，默认 90s）。 */
    static final long GAME_CONSOLIDATE_MS = envLong("NORI_GAME_CONSOLIDATE_MS", 90_000);

    /** 对局增量摘要写进 working 的限流：60s（{@code n_llm.js:1642}）。 */
    private static final long HUB_WORK_RATE_MS = 60_000;

    /** {@code NORI_HUB_STATE=off} 关掉枢纽情境。 */
    static final boolean HUB_ON = !matches(env("NORI_HUB_STATE", "on"), "off|0|no|false");

    /** {@code NORI_GAME_MEMORY=off} 关掉“战报也进工作记忆/情绪轨迹”。 */
    static final boolean GAME_MEMORY = !"off".equals(env("NORI_GAME_MEMORY", ""));

    /** {@code NORI_PARA} 非空 ⇒ 段间空行（一个段落 = 一个聊天气泡）。 */
    static final String PARA_JOIN = env("NORI_PARA", null) != null ? "\n\n" : "\n";

    /** {@code NORI_SEGMENT}：off / auto（默认）/ always。 */
    static final String SEGMENT_MODE = env("NORI_SEGMENT", "auto").toLowerCase(Locale.ROOT);

    /** 战报时追加在 system 末尾的那句（{@code n_llm.js:1601} 原文）。 */
    static final String REPORT_NOTICE =
            "\n\n【这是游戏内的战报，不是玩家在跟你聊天】用一两句说说你自己的想法或心情就好，"
                    + "别复述战报内容，别写成报告。";

    private static final Pattern CS_JUNK = Pattern.compile(
            "(随时待命为你提供协助|很高兴(为您|为你)服务|有什么可以(帮到你|帮忙的)|作为(一个)?(AI|人工智能|语言模型))");

    private static final Set<String> EMO_OK = Set.of(
            "happy", "excited", "sad", "angry", "fearful", "disgusted",
            "surprised", "doubtful", "dizzy", "serious", "neutral");

    private static final Map<String, String> EMO_MAP = emoMap();

    private static final Pattern TAG_ANY = Pattern.compile(
            "\\[\\s*(?:emotion\\s*[:：]\\s*)?([A-Za-z_\\u4e00-\\u9fa5]{1,12})\\s*\\]");

    private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*");
    private static final Pattern UNDERSCORE = Pattern.compile("__(.+?)__");
    private static final Pattern MARKUP = Pattern.compile("[#>*`]");
    private static final Pattern BULLET = Pattern.compile("^\\s*[-•·]\\s*", Pattern.MULTILINE);
    private static final Pattern LINE_BREAK = Pattern.compile("\n+");

    /** 句末标点之后切开（JS 的 lookbehind）。 */
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[。！？!?…~～])");
    private static final Pattern SENTENCE_END_SEG = Pattern.compile("(?<=[。！？!?…~～；;])");

    /** 分段指令（{@code n_llm.js:780-784} 原文）：只改排版，一个字都不许增删。 */
    static final String SEGMENT_PROMPT = "你的任务只是改写排版：把下面这段话切成适合“一句一句念出来”的小段。\n"
            + "规则：\n"
            + "1. 只切分，**一个字都不能增删改**（标点可保留原样），不要解释、不要编号、不要加标题。\n"
            + "2. 每段 6~18 个字；在语义自然的地方断开；最多切 4 段。\n"
            + "3. 输出严格 JSON：{\"segments\":[\"第一段\",\"第二段\"]}";

    /** 分段的“拼回去必须一致”比较前要忽略的字符（{@code n_llm.js:882}）。 */
    private static final Pattern STRIP_FOR_COMPARE =
            Pattern.compile("[\\s。，、！？…~～；;,.!?]");

    private final Object lock = new Object();
    private final LongSupplier clock;
    private final Executor consolidatePool;

    private final Path personaDir;
    /** 管理页热改 llm.model 后会重设，所以不是 final。 */
    private volatile String modelName;
    private final PersonaStore store;
    /** 随账户重建：人格切换后 prompt/consolidator 必须指向新账户的 PersonaState。 */
    private volatile PromptBuilder prompt;
    private volatile Consolidator consolidator;
    private final LlmCall llm;
    private final java.util.function.BooleanSupplier configured;
    private final ExecutorService ownedPool;

    private long lastGameConsolidateAt;
    private long lastHubWorkAt;
    private long lastHubN;

    /** 一次模型调用；生产实现是 {@code client.chat(req).block()}。 */
    @FunctionalInterface
    public interface LlmCall {
        LlmClient.Reply call(LlmClient.Request request) throws Exception;
    }

    /** 一轮的结果（控制器只取 {@link #content()} 等几个字段）。 */
    public record ChatReply(
            String content,
            String text,
            String emotion,
            List<String> lines,
            String finish,
            JsonNode usage,
            boolean report,
            int turn,
            String model,
            long createdAtMs) {
    }

    /** 过完 postprocess 的回复。 */
    public record Processed(String emotion, List<String> lines, String text) {
    }

    /** 这一轮答不出来（key 没配 / 上游连挂三次 / 空回复）。控制器会翻成 Node 的兜底气泡。 */
    public static class PersonaChatException extends RuntimeException {
        public PersonaChatException(String message) {
            super(message);
        }

        public PersonaChatException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ── 装配 ───────────────────────────────────────────────────────────────

    /** 生产装配：人格目录空 ⇒ 只报错、不落任何盘（fresh 机器的默认配置就是空）。 */
    @Autowired
    public PersonaService(ObjectProvider<ConfigLoader.Loaded> configProvider,
                          ObjectProvider<PersonaStore> storeProvider,
                          ObjectProvider<LlmClient> llmProvider) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        String dir = loaded == null ? null : loaded.config().paths().personaDir();
        this.personaDir = dir == null || dir.isBlank() ? null : Path.of(dir.trim());
        this.modelName = loaded == null || loaded.config().llm().model() == null
                || loaded.config().llm().model().isBlank()
                ? DEFAULT_MODEL : loaded.config().llm().model().trim();
        this.clock = System::currentTimeMillis;
        this.ownedPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "persona-consolidate");
            t.setDaemon(true);
            return t;
        });
        this.consolidatePool = ownedPool;

        if (personaDir == null) {
            log.warn("persona: 未配置 paths.personaDir（或 NORI_PERSONA_DIR）—— "
                    + "/v1/chat/completions 会返回明确错误，不会伪造人格回复");
            this.store = null;
            this.prompt = null;
            this.consolidator = null;
            this.llm = null;
            this.configured = () -> false;
            return;
        }
        // 共享实例优先（PersonaConfig 出的唯一 store / llm）；没有才自建。
        // 账户=世界 重设计：启动未登录，store 必须保持未绑定（不读全局 nori_llm_state.json）；
        // 真正的人格在 openWorld → switchAccount(账户人格文件) 时才载入。
        PersonaStore shared = storeProvider.getIfAvailable();
        LlmClient provided = llmProvider.getIfAvailable();
        final LlmClient client = provided != null ? provided : new LlmClient(loaded);
        this.store = shared != null ? shared : new PersonaStore();
        PersonaState state = store.state();   // 未绑定 ⇒ 临时 fresh 占位
        this.prompt = PromptBuilder.create(state, personaDir);
        this.consolidator = Consolidator.create(state, client, store::save);
        this.llm = req -> client.chat(req).block();
        this.configured = client::configured;
        log.info("persona: 启动未绑定账户；登录后按账户加载人格（dir={}） model={} configured={}",
                personaDir, modelName, client.configured());
    }

    /** 单测装配：时钟、执行器、模型调用都可注入。 */
    public PersonaService(Path stateFile, Path personaDir, LlmCall llm,
                          java.util.function.BooleanSupplier configured,
                          LongSupplier clock, Executor consolidatePool) {
        this.personaDir = personaDir;
        this.modelName = DEFAULT_MODEL;
        this.clock = clock;
        this.ownedPool = null;
        this.consolidatePool = consolidatePool;
        this.store = new PersonaStore(stateFile, 0);
        PersonaState state = store.load();
        this.prompt = PromptBuilder.create(state, personaDir);
        this.llm = llm;
        this.configured = configured;
        this.consolidator = new Consolidator(state, llm::call, store::save, clock, () -> 0.5);
    }

    // ── 账户切换 ───────────────────────────────────────────────────────────

    /**
     * 切到某个账户的人格文件（登录 / 读档时调）。
     *
     * <p>顺序：先等上一账户排队的记忆合并跑完（它们绑的是旧 state）→ 锁内 rebind（旧数据先落盘）→
     * load 新账户 → 重建 prompt / consolidator，保证这两者永远指向当前账户的 PersonaState。
     */
    public void switchAccount(Path stateFile) {
        if (store == null || stateFile == null) {
            return;
        }
        drainConsolidate();
        synchronized (lock) {
            store.rebind(stateFile);
            PersonaState state = store.load();
            // 标准记忆（notes）不随账户存档走：新账号 / 空 notes 的账号登录后要补上，
            // 否则 prompt 里【你本来就记得的事】整块为空（失忆）
            if (personaDir != null) {
                StandardMemory.fromEnv(personaDir).load(state, state.act());
                store.save();
                store.flush();
            }
            this.prompt = PromptBuilder.create(state, personaDir);
            this.consolidator = new Consolidator(state, llm::call, store::save, clock, () -> 0.5);
        }
        log.info("persona: 已切换账户人格 -> {}", stateFile);
    }

    /**
     * 管理端改完提示词文件后热重载（不重启、不重新登录）。
     *
     * <p>重新读 standard_memory.md 写进当前账号 notes，并重建 prompt / consolidator。
     * 当前没有绑定的账号（未登录 / 已登出）时返回 false —— 不偷偷写临时占位状态。
     *
     * @return true = 已重载当前人格；false = 没有活动账号或没配置人格目录
     */
    public boolean reloadPrompts() {
        if (store == null || personaDir == null) {
            return false;
        }
        drainConsolidate();
        synchronized (lock) {
            if (!store.isBound()) {
                return false;
            }
            PersonaState state = store.state();
            StandardMemory.fromEnv(personaDir).load(state, state.act());
            store.save();
            store.flush();
            this.prompt = PromptBuilder.create(state, personaDir);
            this.consolidator = new Consolidator(state, llm::call, store::save, clock, () -> 0.5);
        }
        log.info("persona: 已热重载提示词（当前账号）");
        return true;
    }

    /** 卸下当前账户人格（登出 / 关世界）：落盘后解绑，内存回临时 fresh 占位。 */
    public void unload() {
        if (store == null) {
            return;
        }
        drainConsolidate();
        synchronized (lock) {
            store.unload();
            PersonaState fresh = store.state();   // 解绑后是临时 fresh
            this.prompt = PromptBuilder.create(fresh, personaDir);
            this.consolidator = new Consolidator(fresh, llm::call, store::save, clock, () -> 0.5);
        }
        log.info("persona: 已卸下账户人格（登出）");
    }

    /**
     * 清空当前账号的长期事实列表（管理端 reset-facts 用），记忆卡保留。
     *
     * @return {清前的事实条数, 保留的记忆卡条数}
     */
    public int[] clearFacts() {
        ensureReady();
        synchronized (lock) {
            PersonaState state = store.state();
            int before = state.facts().size();
            state.facts().removeAll();
            store.save();
            store.flush();
            return new int[]{before, state.memories().size()};
        }
    }

    /**
     * 把当前账号的幕次切到 act（管理端 reset-coldopen 用）。
     *
     * @return {原幕次, 新幕次}
     */
    public int[] setAct(int act) {
        ensureReady();
        synchronized (lock) {
            PersonaState state = store.state();
            int prev = state.act();
            state.setAct(act);
            store.save();
            store.flush();
            return new int[]{prev, act};
        }
    }

    /**
     * 等 consolidatePool 里已排队的任务跑完（barrier）。必须在 synchronized(lock) 之外调。
     *
     * <p>只对自持的串行池（{@link #ownedPool}）等：只有它保证「提交进去的任务一定按序执行完」。
     * 构造器注入的 Executor 可能是测试里的「丢弃式」池（只收下不执行），往它塞 barrier 永远不会
     * 完成，白等满 30 秒超时 —— 那种池里本来也没有要排空的合并任务。
     */
    private void drainConsolidate() {
        Executor pool = consolidatePool;
        if (pool == null || ownedPool == null || pool != ownedPool) {
            return;
        }
        java.util.concurrent.CompletableFuture<Void> barrier = new java.util.concurrent.CompletableFuture<>();
        try {
            pool.execute(() -> barrier.complete(null));
        } catch (RuntimeException e) {
            return;   // 线程池已关（close 之后），没什么可等的
        }
        try {
            barrier.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("persona: 等记忆合并排空超时/被中断: {}", e.toString());
        }
    }

    // ── 对外 ───────────────────────────────────────────────────────────────

    /**
     * 在人格锁内执行一段同步写操作（E9：进程内 scriptline / 切幕 / game-note 走这里）。
     *
     * <p>和 {@link #chat} 用同一把锁：写盘不会撞上正在拼 prompt / 正在改同一份 state 的对话。
     * 调用方不要在本方法里再调 {@link #drainConsolidate()} 或任何再进锁的东西（不可重入）。
     */
    public <T> T locked(java.util.function.Supplier<T> fn) {
        synchronized (lock) {
            return fn.get();
        }
    }

    /** 当前人格状态（只读视图；{@code /state} 之类以后可以复用）。 */
    public PersonaState state() {
        ensureReady();
        return store.state();
    }

    /** {@code /v1/models} 里报的默认模型名（= 配置的 {@code llm.model}）。 */
    public String modelName() {
        return modelName;
    }

    /** 管理页热改 {@code llm.model} 后同步默认模型名（只影响之后发起的对话）。 */
    public void reloadModelName(String model) {
        this.modelName = model == null || model.isBlank() ? DEFAULT_MODEL : model.trim();
    }

    /** {@code n_llm.js} 的默认模型，供 {@code /v1/models} 的第二条别名用。 */
    public static String defaultModel() {
        return DEFAULT_MODEL;
    }

    /** 同步落盘（{@code POST /flush}），返回她记得多少条。 */
    public int flush() {
        ensureReady();
        synchronized (lock) {
            store.flush();
            return store.state().memories().size();
        }
    }

    /**
     * 跑一轮对话。
     *
     * @param body OpenAI 请求体（{@code messages} / {@code model} / {@code nori_meta} 都从这里读）
     * @throws PersonaChatException key 没配、上游连挂三次、或三次都拿不到可说的文本
     */
    public ChatReply chat(JsonNode body) {
        ensureReady();
        JsonNode root = body == null || body.isNull() ? NODES.objectNode() : body;
        JsonNode messagesNode = root.path("messages");
        String userText = lastUserText(messagesNode);
        boolean isReport = isReport(userText);
        String requestedModel = textOr(root, "model", modelName);
        String hubState = pickHubState(messagesNode);

        synchronized (lock) {
            PersonaState state = store.state();
            PromptBuilder.Built built = prompt.build(userText, hubState);
            List<Map<String, Object>> messages = new ArrayList<>(built.messages());
            if (isReport) {
                messages.get(0).put("content", messages.get(0).get("content") + REPORT_NOTICE);
            }

            Attempt attempt = generate(messages);
            Processed pp = maybeSegment(attempt.processed());
            String content = "[emotion:" + pp.emotion() + "]\n" + pp.text();

            int turn = state.turns() + 1;
            state.setTurns(turn);
            long now = clock.getAsLong();

            writeHubMemory(root.path("nori_meta"), hubState, userText, pp, isReport, now);

            if (!isReport) {
                addWorking(state, userText, pp, now, null);
                addAffect(state, turn, pp.emotion(), now, null);
            } else {
                ArrayNode gameLog = array(state, "gameLog");
                ObjectNode row = gameLog.addObject();
                row.put("at", now);
                row.put("out", slice(pp.text().replace("\n", " "), 160));
                trimTail(gameLog, MAX_GAME_LOG);
                if (GAME_MEMORY) {
                    addWorking(state, userText, pp, now, "report");
                    addAffect(state, turn, pp.emotion(), now, "report");
                    double[] va = EmotionSpace.vaOf(pp.emotion());
                    double blend = 0.22;
                    state.setValence(round3(state.valence() * (1 - blend) + va[0] * blend));
                    state.setArousal(round3(state.arousal() * (1 - blend) + va[1] * blend));
                    ObjectNode mood = object(state, "gameMood");
                    mood.put("emo", pp.emotion());
                    mood.put("game", "");
                    mood.put("at", now);
                }
            }

            state.touchLastAt(now);
            if (!isReport || GAME_MEMORY) {
                MemoryCards.rememberCard(state);
            }
            store.save();

            // Node 在 save() 之后才 push 这一条 ⇒ 本轮日志要等下一次 save 才落盘。照抄。
            ObjectNode logRow = array(state, "log").addObject();
            logRow.put("t", now);
            logRow.put("user", slice(userText, 80));
            logRow.put("out", content);
            logRow.put("emo", pp.emotion());
            logRow.put("trust", trust(state));
            logRow.put("at", now);
            trimTail(array(state, "log"), MAX_LOG);

            log.debug("TURN {} user={} emo={} lines={} mem={} ms={}",
                    turn, slice(userText, 40), pp.emotion(), pp.lines().size(),
                    state.memories().size(), clock.getAsLong() - now);
            log.debug("   out={}", content.replace("\n", " / "));

            scheduleConsolidate(isReport, userText, pp, now);

            return new ChatReply(content, pp.text(), pp.emotion(), pp.lines(),
                    attempt.finish(), attempt.usage(), isReport, turn, requestedModel, now);
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (lock) {
            if (store != null) {
                store.close();
            }
        }
        if (ownedPool != null) {
            ownedPool.shutdownNow();
        }
    }

    // ── 生成 ───────────────────────────────────────────────────────────────

    private record Attempt(Processed processed, String finish, JsonNode usage) {
    }

    /**
     * 三次机会。规则与 Node 一致：
     * <ul>
     *   <li>有文本且 {@code finish!='length'} ⇒ 立刻采用；</li>
     *   <li>有文本但被截断 ⇒ 先留着，继续试，拿不到更好的就用它；</li>
     *   <li>没文本 ⇒ 继续试；三次都没有 ⇒ 抛错（<b>不返回空</b>，空回复会被当成“她不想说话”）。</li>
     * </ul>
     */
    private Attempt generate(List<Map<String, Object>> messages) {
        if (!configured.getAsBoolean()) {
            throw new PersonaChatException(
                    "LLM 未配置密钥（secrets.deepseekKeyEnv 或 <personaDir>/_local_key.txt）——"
                            + " 这一轮无法生成回复");
        }
        Attempt fallback = null;
        Exception failure = null;
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            LlmClient.Reply reply;
            try {
                reply = llm.call(LlmClient.Request.chat(messages)
                        .withTemperature(TEMP_BASE + i * TEMP_STEP));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PersonaChatException("被中断：这一轮没有生成回复", e);
            } catch (Exception e) {
                failure = e;
                log.warn("CHAT 第 {} 次调用失败：{}", i + 1, e.toString());
                if (i < MAX_ATTEMPTS - 1) {
                    sleep();
                }
                continue;
            }
            Processed cand = postprocess(reply.content());
            if (!cand.text().isEmpty() && !"length".equals(reply.finish())) {
                return new Attempt(cand, reply.finish(), reply.usage());
            }
            if (!cand.text().isEmpty() && fallback == null) {
                fallback = new Attempt(cand, reply.finish(), reply.usage());
            }
            log.debug("CHAT 第 {} 次重试 finish={} textLen={}", i + 1, reply.finish(),
                    cand.text().length());
        }
        if (fallback != null) {
            return fallback;
        }
        throw new PersonaChatException("empty reply after retries", failure);
    }

    /** 分段（{@code n_llm.js:1617-1625}）：需要时再发一次 LLM，把回复切成“一句一句念”的小段。 */
    private Processed maybeSegment(Processed pp) {
        if (pp.text().isEmpty()) {
            return pp;
        }
        List<String> pre = new ArrayList<>();
        for (String line : LINE_BREAK.split(pp.text())) {
            String s = line.strip();
            if (!s.isEmpty()) {
                pre.add(s);
            }
        }
        boolean want = "always".equals(SEGMENT_MODE) || ("auto".equals(SEGMENT_MODE) && needsSegment(pre));
        if (!want) {
            return pp;
        }
        List<String> segs = segment(pp.text());
        if (segs.isEmpty()) {
            return pp;
        }
        return new Processed(pp.emotion(), segs, String.join(PARA_JOIN, segs));
    }

    /**
     * 语义分段（{@code n_llm.js:874-888}）。
     *
     * <p>为什么值得多花一次调用：切点在语义上，念出来才像人说话；标点切分只能保证
     * 不切错字。校验也一样严 —— 拼回去必须与原文（忽略空白与标点）逐字相同，否则
     * 直接退回 {@link #fallbackSegments}，绝不接受模型改写正文。</p>
     */
    private List<String> segment(String text) {
        String clean = text == null ? "" : text.strip();
        if (clean.isEmpty()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> messages = new ArrayList<>(2);
            messages.add(Map.of("role", "system", "content", SEGMENT_PROMPT));
            messages.add(Map.of("role", "user", "content", clean));
            LlmClient.Reply reply = llm.call(
                    new LlmClient.Request(messages, 0.2, 1200, true, false, false, 0, null));
            JsonNode json = Consolidator.safeJson(reply == null ? null : reply.content());
            if (json != null && json.path("segments").isArray()) {
                List<String> segs = new ArrayList<>();
                for (JsonNode seg : json.path("segments")) {
                    String s = seg.asString("").strip();
                    if (!s.isEmpty()) {
                        segs.add(s);
                    }
                }
                if (!segs.isEmpty()) {
                    if (STRIP_FOR_COMPARE.matcher(String.join("", segs)).replaceAll("")
                            .equals(STRIP_FOR_COMPARE.matcher(clean).replaceAll(""))) {
                        return segs.size() <= MAX_LINES ? segs : new ArrayList<>(segs.subList(0, MAX_LINES));
                    }
                    log.warn("SEGMENT 拼回去与原文不一致，退回本地切分");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("SEGMENT 被中断，退回本地切分");
        } catch (Exception e) {
            log.warn("SEGMENT 调用失败：{}，退回本地切分", e.toString());
        }
        return fallbackSegments(clean);
    }

    /** {@code needsSegment}：已经切得挺好就不再动。 */
    static boolean needsSegment(List<String> lines) {
        if (lines.isEmpty()) {
            return false;
        }
        if (lines.size() > MAX_LINES) {
            return true;
        }
        for (String line : lines) {
            if (line.length() > 24) {
                return true;
            }
        }
        return lines.size() == 1 && lines.get(0).length() > 14;
    }

    static List<String> fallbackSegments(String text) {
        List<String> parts = new ArrayList<>();
        for (String line : LINE_BREAK.split(text == null ? "" : text)) {
            for (String p : SENTENCE_END_SEG.split(line)) {
                String s = p.strip();
                if (!s.isEmpty()) {
                    parts.add(s);
                }
            }
        }
        List<String> out = new ArrayList<>();
        String cur = "";
        for (String p : parts) {
            if (cur.isEmpty()) {
                cur = p;
                continue;
            }
            if (cur.length() < 8 || (cur + p).length() <= 16) {
                cur += p;
                continue;
            }
            out.add(cur);
            cur = p;
        }
        if (!cur.isEmpty()) {
            out.add(cur);
        }
        return out.size() <= MAX_LINES ? out : new ArrayList<>(out.subList(0, MAX_LINES));
    }

    // ── postprocess（n_llm.js:679-709） ─────────────────────────────────────

    /**
     * 把模型原文变成「情绪标签 + 最多四句」。
     *
     * <p>顺序是有讲究的：先剥标签（否则 {@code [happy]} 会被当成正文念出来），再丢掉
     * “整行只有一个情绪词”的行，然后才做 markdown 清洗与断句 —— 反过来的话
     * {@code **开心**} 会被拆成两个词，情绪就丢了。</p>
     */
    public static Processed postprocess(String raw) {
        String t = raw == null ? "" : raw.strip();
        String emo = "";

        Matcher tag = TAG_ANY.matcher(t);
        StringBuilder stripped = new StringBuilder();
        while (tag.find()) {
            String e = normEmo(tag.group(1));
            if (!e.isEmpty()) {
                if (!"neutral".equals(e)) {
                    emo = e;
                } else if (emo.isEmpty()) {
                    emo = "neutral";
                }
            }
            tag.appendReplacement(stripped, " ");
        }
        tag.appendTail(stripped);
        t = stripped.toString();

        StringBuilder lines = new StringBuilder();
        String[] rawLines = t.split("\n", -1);
        for (int i = 0; i < rawLines.length; i++) {
            String s = rawLines[i].strip();
            if (s.length() <= 8) {
                String e = normEmo(s);
                if (!e.isEmpty()) {
                    if (!"neutral".equals(e) && emo.isEmpty()) {
                        emo = e;
                    } else if (emo.isEmpty()) {
                        emo = "neutral";
                    }
                    continue;
                }
            }
            if (i > 0) {
                lines.append('\n');
            }
            lines.append(rawLines[i]);
        }
        t = lines.toString().strip();

        if (emo.isEmpty()) {
            emo = "neutral";
        }
        if (!EMO_OK.contains(emo)) {
            emo = "neutral";
        }

        t = BOLD.matcher(t).replaceAll("$1");
        t = UNDERSCORE.matcher(t).replaceAll("$1");
        t = MARKUP.matcher(t).replaceAll("");
        t = BULLET.matcher(t).replaceAll("");
        t = CS_JUNK.matcher(t).replaceAll("").strip();
        t = stripQuotes(t).strip();

        List<String> parts = new ArrayList<>();
        for (String line : LINE_BREAK.split(t)) {
            for (String p : SENTENCE_END.split(line)) {
                String s = p.strip();
                if (!s.isEmpty()) {
                    parts.add(s);
                }
            }
        }
        List<String> out = new ArrayList<>();
        String cur = "";
        for (String p : parts) {
            if (cur.isEmpty()) {
                cur = p;
                continue;
            }
            if ((cur + p).length() <= 24 && cur.length() < 10) {
                cur += p;
                continue;
            }
            out.add(cur);
            cur = p;
        }
        if (!cur.isEmpty()) {
            out.add(cur);
        }
        List<String> capped = out.size() <= MAX_LINES ? out : new ArrayList<>(out.subList(0, MAX_LINES));
        return new Processed(emo, capped, String.join(PARA_JOIN, capped));
    }

    /** {@code ^["“”'‘’]} 与 {@code ["“”'‘’]$} 各删一个字符。 */
    private static String stripQuotes(String s) {
        String out = s;
        if (!out.isEmpty() && "\"“”'‘’".indexOf(out.charAt(0)) >= 0) {
            out = out.substring(1);
        }
        if (!out.isEmpty() && "\"“”'‘’".indexOf(out.charAt(out.length() - 1)) >= 0) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    static String normEmo(String word) {
        String w = word == null ? "" : word.strip();
        String key = w.toLowerCase(Locale.ROOT);
        if (EMO_OK.contains(key)) {
            return key;
        }
        String mapped = EMO_MAP.get(key);
        if (mapped == null) {
            mapped = EMO_MAP.get(w);
        }
        return mapped == null ? "" : mapped;
    }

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
        String[][] zh = {
                {"温柔", "happy"}, {"温暖", "happy"}, {"关心", "happy"}, {"开心", "happy"},
                {"高兴", "happy"}, {"快乐", "happy"}, {"喜悦", "happy"}, {"愉快", "happy"},
                {"得意", "happy"}, {"害羞", "happy"}, {"安心", "happy"},
                {"兴奋", "excited"}, {"激动", "excited"}, {"惊喜", "excited"}, {"期待", "excited"},
                {"难过", "sad"}, {"悲伤", "sad"}, {"伤心", "sad"}, {"失落", "sad"},
                {"心疼", "sad"}, {"沮丧", "sad"}, {"低落", "sad"}, {"孤独", "sad"},
                {"想念", "sad"}, {"不舍", "sad"},
                {"生气", "angry"}, {"愤怒", "angry"}, {"恼火", "angry"}, {"不满", "angry"},
                {"害怕", "fearful"}, {"恐惧", "fearful"}, {"不安", "fearful"}, {"紧张", "fearful"},
                {"担心", "fearful"}, {"焦虑", "fearful"},
                {"厌恶", "disgusted"}, {"嫌弃", "disgusted"}, {"反感", "disgusted"},
                {"惊讶", "surprised"}, {"吃惊", "surprised"}, {"意外", "surprised"}, {"好奇", "surprised"},
                {"怀疑", "doubtful"}, {"疑惑", "doubtful"}, {"困惑", "doubtful"}, {"将信将疑", "doubtful"},
                {"晕", "dizzy"}, {"眩晕", "dizzy"}, {"混乱", "dizzy"},
                {"认真", "serious"}, {"严肃", "serious"}, {"坚定", "serious"},
                {"平静", "neutral"}, {"冷静", "neutral"}, {"中性", "neutral"},
        };
        for (String[] pair : zh) {
            m.put(pair[0], pair[1]);
        }
        return Map.copyOf(m);
    }

    // ── 请求解析（n_llm.js:1568-1576, 599-611） ────────────────────────────

    static String lastUserText(JsonNode messages) {
        if (messages == null || !messages.isArray()) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode m = messages.get(i);
            if (m == null || !m.isObject()) {
                continue;
            }
            if ("user".equals(m.path("role").asString(""))) {
                return m.path("content").asString("").strip();
            }
        }
        return "";
    }

    /** 枢纽追加在 messages 末尾的当前情境；{@code NORI_HUB_STATE=off} 时恒空。 */
    static String pickHubState(JsonNode messages) {
        if (!HUB_ON) {
            return "";
        }
        if (!HUB_ON || messages == null || !messages.isArray()) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode m = messages.get(i);
            if (m == null || !m.isObject()) {
                continue;
            }
            if (!"system".equals(m.path("role").asString(""))) {
                continue;
            }
            JsonNode content = m.get("content");
            if (content == null || !content.isString()) {
                continue;
            }
            String text = content.asString("");
            for (String mark : HUB_MARKS) {
                if (text.contains(mark)) {
                    return text.strip();
                }
            }
        }
        return "";
    }

    static boolean isReport(String userText) {
        if (userText == null) {
            return false;
        }
        return userText.startsWith(REPORT_MARK) || userText.startsWith(HUB_RECORD_MARK);
    }

    // ── 状态写入 ───────────────────────────────────────────────────────────

    /** {@code n_llm.js:1629-1668} 的 hub 路由：只把「对局增量摘要」写进 working，限 60s。 */
    private void writeHubMemory(JsonNode meta, String hubState, String userText, Processed pp,
                                boolean isReport, long now) {
        PersonaState state = store.state();
        boolean haveMeta = meta != null && meta.isObject();
        String brief = haveMeta ? meta.path("brief").asString("").strip() : "";
        double n = haveMeta ? EmotionSpace.jsNumber(meta.get("n")) : 0;
        double delta = haveMeta ? EmotionSpace.jsNumber(meta.get("delta")) : 0;

        boolean nChanged = !Double.isNaN(n) && n > 0 && n != (double) lastHubN;
        boolean rateOk = now - lastHubWorkAt > HUB_WORK_RATE_MS;
        if (HUB_ON && !brief.isEmpty() && nChanged && rateOk && !isReport) {
            JsonNode games = meta.path("games");
            String game = games.isArray() && !games.isEmpty() ? games.get(0).asString("") : "";
            ObjectNode row = array(state, "working").addObject();
            row.put("u", "[对局·" + (game.isEmpty() ? "游戏" : game) + "]");
            row.put("a", slice(brief, 100));
            row.put("e", pp.emotion());
            row.put("at", now);
            row.put("src", "hub");
            trimTail(array(state, "working"), MAX_WORKING);
            lastHubN = (long) n;
            lastHubWorkAt = now;
            log.debug("HUB write working n={} delta={} :: {}", n, delta, slice(brief, 60));
        }
        if (HUB_ON && !hubState.isEmpty() && !isReport) {
            ObjectNode row = array(state, "hubLog").addObject();
            row.put("at", now);
            row.put("seq", haveMeta ? meta.path("seq").asLong(0) : 0);
            row.put("delta", Double.isNaN(delta) ? 0 : delta);
            JsonNode kinds = haveMeta ? meta.path("kinds") : null;
            ArrayNode kindsOut = row.putArray("kinds");
            if (kinds != null && kinds.isArray()) {
                int max = Math.min(6, kinds.size());
                for (int i = 0; i < max; i++) {
                    kindsOut.add(kinds.get(i).asString(""));
                }
            }
            row.put("bytes", hubState.length());
            row.put("text", slice(hubState.replaceAll("\\s+", " "), 240));
            trimTail(array(state, "hubLog"), MAX_HUB_LOG);
        }
    }

    private static void addWorking(PersonaState state, String userText, Processed pp, long now,
                                   String src) {
        ObjectNode row = array(state, "working").addObject();
        row.put("u", slice(userText, 80));
        row.put("a", slice(pp.text().replace("\n", " "), 80));
        row.put("e", pp.emotion());
        row.put("at", now);
        if (src != null) {
            row.put("src", src);
        }
        trimTail(array(state, "working"), MAX_WORKING);
    }

    private static void addAffect(PersonaState state, int turn, String emo, long now, String src) {
        ObjectNode row = array(state, "affect").addObject();
        row.put("turn", turn);
        row.put("emo", emo);
        row.put("at", now);
        if (src != null) {
            row.put("src", src);
        }
        trimTail(array(state, "affect"), MAX_AFFECT);
    }

    private void scheduleConsolidate(boolean isReport, String userText, Processed pp, long now) {
        if (!isReport) {
            submitConsolidate(userText, pp, null);
            return;
        }
        if (!GAME_MEMORY) {
            return;
        }
        if (now - lastGameConsolidateAt < GAME_CONSOLIDATE_MS) {
            return;
        }
        lastGameConsolidateAt = now;
        submitConsolidate(userText, pp, "report");
        log.debug("GAME-MEMORY consolidate (report) mem={}", store.state().memories().size());
    }

    private void submitConsolidate(String userText, Processed pp, String source) {
        if (consolidator == null) {
            return;
        }
        consolidatePool.execute(() -> {
            synchronized (lock) {
                try {
                    consolidator.consolidate(userText, pp.text(), pp.emotion(), source);
                } catch (RuntimeException e) {
                    // Consolidator 自己已经吞了模型错误；这里只防它没预料到的空指针之类
                    log.warn("CONSOLIDATE 线程异常：{}", e.toString());
                }
            }
        });
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    private void ensureReady() {
        if (store == null || prompt == null || consolidator == null) {
            throw new PersonaChatException(
                    "paths.personaDir（或环境变量 NORI_PERSONA_DIR）没有配置 ——"
                            + " 不知道读哪个人格目录，不能凭空答话");
        }
    }

    private static ObjectNode object(PersonaState state, String name) {
        JsonNode existing = state.root().get(name);
        if (existing instanceof ObjectNode obj) {
            return obj;
        }
        ObjectNode created = NODES.objectNode();
        ((ObjectNode) state.root()).set(name, created);
        return created;
    }

    private static ArrayNode array(PersonaState state, String name) {
        JsonNode existing = state.root().get(name);
        if (existing instanceof ArrayNode arr) {
            return arr;
        }
        ArrayNode created = NODES.arrayNode();
        ((ObjectNode) state.root()).set(name, created);
        return created;
    }

    private static void trimTail(ArrayNode array, int max) {
        while (array.size() > max) {
            array.remove(0);
        }
    }

    private static double trust(PersonaState state) {
        JsonNode node = state.persona().get("trust");
        double v = EmotionSpace.jsNumber(node);
        return Double.isNaN(v) ? 0 : v;
    }

    /** {@code Number(x.toFixed(3))} 的十进制版本。 */
    private static double round3(double v) {
        return BigDecimal.valueOf(v).setScale(3, RoundingMode.HALF_UP).doubleValue();
    }

    /** {@code String.prototype.slice(0, max)}：按 UTF-16 单元截断，与 JS 一致。 */
    static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String textOr(JsonNode root, String field, String fallback) {
        JsonNode node = root.get(field);
        if (node == null || !node.isString() || node.asString("").isBlank()) {
            return fallback;
        }
        return node.asString("").trim();
    }

    private static void sleep() {
        try {
            Thread.sleep(RETRY_BACKOFF_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static long envLong(String name, long fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean matches(String value, String regex) {
        return value != null && Pattern.compile("^(" + regex + ")$", Pattern.CASE_INSENSITIVE)
                .matcher(value).matches();
    }
}
