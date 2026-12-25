package net.siniplise.noriosbackend.persona.web;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.memory.MemoryCards;
import net.siniplise.noriosbackend.persona.prompt.StandardMemory;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import net.siniplise.noriosbackend.persona.state.PersonaStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * 人格状态的「状态 / 运维」端点，路径与返回形状沿袭已退役的旧人格服务（{@code n_llm.js:1364-1570}）。
 *
 * <h2>这批端点是干什么的</h2>
 * 它们不是给玩家看的，是给 {@code /api/admin/*}（运维面板）与 {@code LocalPersonaClient}（进程内调用）
 * 看的：读整份 state、切幕、重置、重载标准记忆、把 LLM 输出切成分句。
 * 所以返回体的字段名<b>一个都不能改</b> —— {@code AdminOpsController} 直接按
 * {@code memories / act / prev / notesLen} 取值。
 *
 * <h2>三个与源实现有意不同的地方（都在报告里列了）</h2>
 * <ol>
 *   <li><b>坏请求体返回 400</b>：Node 侧 {@code JSON.parse} 失败一律 {@code catch {}} 成
 *       {@code {}}，于是 {@code /act} 收到半截 JSON 会**静默切到第 0 幕**。这里改成
 *       {@code 400 {ok:false,error:"bad-json"}}，宁可让运维看到错误。</li>
 *   <li><b>写端点补 {@code flush()}</b>：{@code /act} {@code /reset} {@code /seed} {@code /reload}
 *       在 Node 里只 {@code save()}（500ms 合并写），进程被 kill 时改动会丢。这几个是低频运维动作，
 *       直接同步落盘；{@code /nori-scriptline} 与 {@code /game-note} 是热路径，保持合并写。</li>
 *   <li><b>{@code /reload} 连 state 一起重读</b>：Node 只重读标准记忆，但
 *       {@code AdminOpsController.resetFacts()} 改完 {@code nori_llm_state.json} 再 POST {@code /reload}
 *       期望的是"重读 facts"。这里先 flush 再 load，两种意图都满足。</li>
 * </ol>
 *
 * <h2>状态从哪来</h2>
 * 优先用容器里的 {@link PersonaStore} bean（{@code PersonaService} 建的那个），
 * 没有就自建一个并告警 —— 两份内存态会互相覆盖，所以生产上必须共用。
 *
 * <h2>线程</h2>
 * 运维端点单次请求做的是「读 264KB JSON + 写一个 md」，同步执行即可；
 * 只有 {@code /segment} 要等 LLM，返回 {@link Mono}。
 */
@RestController
public class PersonaStateController {

    private static final Logger log = LoggerFactory.getLogger(PersonaStateController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 契约字符串：前端/脚本按它判断"这是人格服务"。照抄，别改成 norios-backend。 */
    private static final String SERVICE = "nori-persona-proxy";

    /** state 格式版本（{@code PersonaState.from()} 只认 2）。 */
    private static final int STATE_VERSION = 2;

    private static final String STATE_FILE = "nori_llm_state.json";
    private static final String MEMORY_MD = "nori_memory.md";
    private static final String SEED_FILE = "nori_seed_memories.json";

    private static final int MAX_GAME_LOG = 200;
    private static final int MAX_WORKING = 24;

    /** {@code /hub-echo} 里 {@code marks} 的两条前缀（源：{@code HUB_MARKS}）。 */
    private static final String[] HUB_MARKS = {"【NoriOS 系统状态", "【NoriOS 对局记录"};

    /**
     * 分段系统提示词，逐字照抄 {@code n_llm.js:780-785}。
     *
     * <p>改一个字都可能让"切出来接不上"变多，所以不做任何措辞优化。</p>
     */
    private static final String SEGMENT_PROMPT = """
            你的任务只是改写排版：把下面这段话切成适合“一句一句念出来”的小段。
            规则：
            1. 只切分，**一个字都不能增删改**（标点可保留原样），不要解释、不要编号、不要加标题。
            2. 每段 6~18 个字；在语义自然的地方断开；最多切 4 段。
            3. 输出严格 JSON：{"segments":["第一段","第二段"]}""";

    /** 兜底范围上下限（{@code P_MIN / P_MAX}），只用于 {@code nori_memory.md} 的展示行。 */
    private static final double[] P_MIN = {0.15, 0.05, 0.40, 0.0, 0.0};
    private static final double[] P_MAX = {0.92, 0.85, 0.90, 0.50, 0.40};

    private static final DateTimeFormatter MD_TIME =
            DateTimeFormatter.ofPattern("yyyy/M/d HH:mm:ss", Locale.CHINA);

    // 构造期一次性定好，之后不再改；不标 final 是因为装配统一走 init()（两个构造器共用）
    private Path personaDir;
    private PersonaStore store;
    private StandardMemory standard;
    private LlmClient llm;
    private String up;
    private String model;
    private boolean hubOn;

    /** 见 {@link HubEcho}：Java 侧暂时没有 hub 数据源，所以它停在启动基线。 */
    private final HubEcho hubEcho = new HubEcho();

    /**
     * 生产装配。
     *
     * <p>{@link PersonaStore} 与 {@link LlmClient} 都<b>不是</b>容器里的既定 bean
     * （前者由 PersonaService 持有，后者在 Gateway 里手工 new）。用 {@code getIfUnique()}
     * 而不是 {@code getIfAvailable()}：多候选时前者返回 null，后者抛异常 —— 装配不该因为
     * 多注册了一个诊断 bean 就拒绝启动。</p>
     */
    @Autowired
    public PersonaStateController(ObjectProvider<ConfigLoader.Loaded> configProvider,
                                  ObjectProvider<PersonaStore> storeProvider,
                                  ObjectProvider<LlmClient> llmProvider) {
        ConfigLoader.Loaded loaded = configProvider.getIfAvailable(ConfigLoader::load);
        String rawDir = loaded.config().paths().personaDir();
        Path dir = (rawDir == null || rawDir.isBlank()) ? null : Path.of(rawDir);

        PersonaStore store = storeProvider.getIfUnique();
        if (store == null) {
            Path stateFile = stateFileFor(dir);
            store = new PersonaStore(stateFile);
            log.warn("persona-state: 容器里没有 PersonaStore bean，自建了一个（{}）。"
                    + "若 PersonaService 也自己 new 一个，两份内存态会互相覆盖 —— 生产必须共用一个 bean。",
                    stateFile.toAbsolutePath());
        }

        LlmClient client = llmProvider.getIfUnique();
        if (client == null) {
            // LlmClient 构造只读一次 key 文件、不打网络请求，成本可以接受
            client = new LlmClient(loaded);
        }
        init(dir, store, client, loaded.config().llm().baseUrl(), loaded.config().llm().model());
    }

    /** 测试与手工装配用。{@code llm} 可以是 {@code null}（{@code /segment} 直接走兜底切分）。 */
    PersonaStateController(Path personaDir, PersonaStore store, LlmClient llm, String up, String model) {
        init(personaDir, store, llm, up, model);
    }

    private void init(Path personaDir, PersonaStore store, LlmClient llm, String up, String model) {
        this.personaDir = personaDir;
        this.store = store;
        this.llm = llm;
        this.standard = personaDir == null ? null : StandardMemory.fromEnv(personaDir);
        this.up = up == null ? "" : up;
        this.model = model == null ? "" : model;
        String hubRaw = System.getenv("NORI_HUB_STATE");
        this.hubOn = hubRaw == null || hubRaw.isEmpty()
                || !hubRaw.trim().matches("(?i)off|0|no|false");
        // 源实现：启动时 cardBefore = cardNow = 当前指纹。之后每次 hub 命中才更新 cardNow。
        String fingerprint = fingerprint(store.state());
        hubEcho.cardBefore = fingerprint;
        hubEcho.cardNow = fingerprint;
        log.info("persona-state: {} 个端点就绪（personaDir={}, hub={}, llm={}）",
                13, personaDir == null ? "未配置" : personaDir, hubOn ? "on" : "off",
                llm == null ? "未注入" : (llm.configured() ? "已配 key" : "无 key"));
    }

    private static Path stateFileFor(Path personaDir) {
        return personaDir != null
                ? personaDir.resolve(STATE_FILE)
                // 没配 paths.personaDir 时的降级位置：不碰用户家目录，也不和 Node 的存档混在一起
                : Path.of("data", "persona").resolve(STATE_FILE);
    }

    // ══════════════════════════════════════════════════════════════════════
    // GET
    // ══════════════════════════════════════════════════════════════════════

    /**
     * {@code GET /health}：只报"她活着、脑子多大"，不带明细。
     *
     * <p>形状照抄 {@code n_llm.js:1371}；{@code memories} 是**数量**而不是数组
     * （{@code AdminOpsController} 就是按数字取的）。整份 state 在 {@code /state}。</p>
     */
    @GetMapping("/health")
    public JsonNode health() {
        PersonaState state = store.state();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("service", SERVICE);
        out.put("v", STATE_VERSION);
        out.put("up", up);
        out.put("model", model);
        out.put("turns", state.turns());
        out.put("act", state.act());
        out.put("stdFile", standardFileName(state.act()));
        out.put("memories", state.memories().size());
        out.put("links", state.links().size());
        out.put("recalls", totalRecalls(state));
        out.put("notesLen", state.notes().length());
        out.set("persona", state.persona());
        out.put("card", state.card());
        out.put("digest", state.digest());
        return out;
    }

    /** {@code GET /state}：整份 state 原样（{@code n_llm.js:1377}）。 */
    @GetMapping("/state")
    public JsonNode state() {
        return store.state().root();
    }

    /**
     * {@code GET /memories}：记忆卡 + 连边 + 语义事实（{@code n_llm.js:1379}）。
     *
     * <p>{@code q}/{@code query} 是本移植**新增**的过滤（源实现不支持，任务要求）。
     * 不传参时返回全量，形状与 Node 完全一致；传了只筛 {@code memories}，
     * {@code links} 与 {@code facts} 原样返回 —— 连边按 id 引用卡片，只筛一半会让关系悬空。</p>
     */
    @GetMapping("/memories")
    public JsonNode memories(@RequestParam(name = "q", required = false) String q,
                             @RequestParam(name = "query", required = false) String query) {
        PersonaState state = store.state();
        String needle = firstNonBlank(q, query);
        ArrayNode cards = state.memories();

        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode selected = MAPPER.createArrayNode();
        for (JsonNode card : cards) {
            if (needle == null || cardMatches(card, needle)) {
                selected.add(card);
            }
        }
        out.set("memories", selected);
        out.set("links", state.links());
        out.set("facts", state.facts());
        return out;
    }

    /** {@code GET /log}：三轮日志（{@code n_llm.js:1380}）。 */
    @GetMapping("/log")
    public JsonNode log() {
        PersonaState state = store.state();
        ObjectNode out = MAPPER.createObjectNode();
        out.set("log", stateArr(state, "log"));
        out.set("gameLog", stateArr(state, "gameLog"));
        out.set("hubLog", stateArr(state, "hubLog"));
        return out;
    }

    /**
     * {@code GET /hub-echo}：hub 注入是否真的改到了她的印象卡。
     *
     * <p>⚠ chat 现已由 Java 的 {@code PersonaChatController} 应答（旧的转发控制器已随旧人格服务退役），
     * 但 hub 解析结果还没有喂给 {@link #hubEchoState()}：{@code echo} 停在启动基线，
     * {@code cardChanged} 恒 {@code false}、{@code clean} 恒 {@code true}。
     * 把 hub 解析结果喂给 {@link #hubEchoState()} 即可让这个端点变真。</p>
     */
    @GetMapping("/hub-echo")
    public JsonNode hubEcho() {
        PersonaState state = store.state();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("on", hubOn);
        ArrayNode marks = MAPPER.createArrayNode();
        for (String mark : HUB_MARKS) {
            marks.add(mark);
        }
        out.set("marks", marks);
        String before = hubEcho.cardBefore;
        String now = hubEcho.cardNow;
        boolean both = !before.isEmpty() && !now.isEmpty();
        out.set("echo", hubEcho.snapshot(both && !before.equals(now), both && before.equals(now)));
        out.set("hubLogTail", tail(stateArr(state, "hubLog"), 5));
        out.set("workingTail", tail(state.working(), 4));
        out.put("card", state.card());
        out.put("digest", state.digest());
        return out;
    }

    /**
     * {@code GET /segment?text=…}：把一段话切成适合朗读的小段（{@code n_llm.js:1378/874}）。
     *
     * <p>先让 LLM 只改排版（不许增删字），校验"拼回去与原文相同"；
     * 不匹配、模型胡写、没配 key、超时，一律落到 {@link #fallbackSegments}。
     * 上层（TTS）要的是"总能拿到段"，而不是"偶尔拿到 500"。</p>
     */
    @GetMapping("/segment")
    public Mono<JsonNode> segment(@RequestParam(name = "text", required = false) String text) {
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) {
            return Mono.just(segmentArr(List.of()));
        }
        return segmentsOf(clean).map(this::segmentArr);
    }

    // ══════════════════════════════════════════════════════════════════════
    // POST
    // ══════════════════════════════════════════════════════════════════════

    /**
     * {@code POST /act}：切幕 + 重读该幕的标准记忆（{@code n_llm.js:1468}）。
     *
     * <p>{@code act} 先 clamp 到 0..99 再落盘；{@code prev} 是切之前的值
     * （{@code AdminOpsController} 的"回到冷开场"就是拿它显示 "3 → 1"）。</p>
     */
    @PostMapping("/act")
    public ResponseEntity<JsonNode> act(@RequestBody(required = false) byte[] raw) {
        ObjectNode body = parseBody(raw);
        if (body == null) {
            return badJson("act");
        }
        PersonaState state = store.state();
        int prev = state.act();
        int act = clampInt(jsNumberOr(body.get("act"), 0), 0, 99, 0);
        state.setAct(act);
        int notesLen = loadStandard(state, act);
        persist(true);
        writeMemoryMd();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("act", act);
        out.put("prev", prev);
        out.put("notesLen", notesLen);
        out.put("file", standardFileName(act));
        log.info("persona-state: /act {} → {}（notes {} 字）", prev, act, notesLen);
        return ok(out);
    }

    /**
     * {@code POST /reload}：重读标准记忆（{@code n_llm.js:1372}）。
     *
     * <p>比源实现多做一步：先 {@code load()} 重读 state 文件，再 loadStandard ——
     * {@code AdminOpsController.resetFacts()} 是"外部改文件 → POST /reload"，源实现只重读
     * 标准记忆，那条链路其实一直没生效。</p>
     *
     * <p>⚠ 重读会<b>丢弃内存里尚未落盘的改动</b>（合并窗口最多 500ms）。
     * 这里刻意不先 flush：先写回等于把外部刚改的文件又覆盖掉，正是要修的那个问题。</p>
     */
    @PostMapping("/reload")
    public ResponseEntity<JsonNode> reload() {
        store.load();
        PersonaState state = store.state();
        int notesLen = loadStandard(state, null);
        persist(true);
        writeMemoryMd();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("notesLen", notesLen);
        log.info("persona-state: /reload → notes {} 字", notesLen);
        return ok(out);
    }

    /**
     * {@code POST /flush}：把合并窗口里排着的写盘立刻落下去（{@code n_llm.js:1374}）。
     *
     * <p>不在任务书列的 12 个端点里，但 {@code PERSONA_PATHS} 白名单包含它 ——
     * 不实现就是"白名单放行、控制器 404"。源实现就一句 {@code flushSave()}。</p>
     */
    @PostMapping("/flush")
    public ResponseEntity<JsonNode> flush() {
        store.save();
        store.flush();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("memories", store.state().memories().size());
        log.info("persona-state: /flush 已同步落盘");
        return ok(out);
    }

    /**
     * {@code POST /reset}：回到新档并重装档初记忆（{@code n_llm.js:1562}）。
     *
     * <p>Node 是 {@code S = fresh()} 直接换引用；Java 的 {@link PersonaStore} 不暴露
     * "换 state"，所以**就地**把根节点的键全删了再拷 fresh 的键 —— 引用不变，
     * store 的脏标记与 {@code lastWrittenJson} 比较照旧生效。</p>
     */
    @PostMapping("/reset")
    public ResponseEntity<JsonNode> reset() {
        PersonaState state = store.state();
        replaceWithFresh(state);
        int seeded = seedCanon(state);
        persist(true);
        writeMemoryMd();
        log.info("persona-state: /reset（重装档初记忆 {} 条）", seeded);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        return ok(out);
    }

    /**
     * {@code POST /seed}：把 {@code nori_seed_memories.json} 追加成记忆卡（{@code n_llm.js:1563}）。
     *
     * <p>不判重 —— 源实现也不判。连点两次就会有两份，这是既有行为，不在移植里"修"。</p>
     */
    @PostMapping("/seed")
    public ResponseEntity<JsonNode> seed() {
        PersonaState state = store.state();
        int added = seedInitial(state);
        persist(true);
        writeMemoryMd();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("added", added);
        out.put("memories", state.memories().size());
        log.info("persona-state: /seed → +{}（共 {} 条）", added, state.memories().size());
        return ok(out);
    }

    /**
     * {@code POST /game-note}：对局被打断时留一条"她没说完"的记录（{@code n_llm.js:1438}）。
     *
     * <p>两个副作用：{@code gameLog} 记日志（保留 200 条），{@code working} 记一条
     * {@code [对局·…]} 的工作记忆（保留 24 条，受 {@code NORI_GAME_MEMORY=off} 关闭）。
     * 工作记忆会进下一轮 prompt，所以它是"她记得刚才被打断"的唯一来源。</p>
     */
    @PostMapping("/game-note")
    public ResponseEntity<JsonNode> gameNote(@RequestBody(required = false) byte[] raw) {
        ObjectNode body = parseBody(raw);
        if (body == null) {
            return badJson("game-note");
        }
        String game = slice(textOf(body.get("game")), 24);
        double dropped = Math.max(0, Math.min(99, jsNumberOr(body.get("dropped"), 0)));
        String who = game.isEmpty() ? "游戏" : game;
        String note = "（他退出「" + who + "」时，Nori 还有 " + jsNum(dropped) + " 句没说完就被打断了）";

        PersonaState state = store.state();
        long now = System.currentTimeMillis();

        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("at", now);
        entry.put("src", "speech-truncated");
        entry.put("game", game);
        entry.put("dropped", dropped);
        entry.put("out", note);
        appendCapped(arrayOf(state, "gameLog"), entry, MAX_GAME_LOG);

        boolean gameMemory = !"off".equals(System.getenv("NORI_GAME_MEMORY"));
        if (gameMemory) {
            ObjectNode work = MAPPER.createObjectNode();
            work.put("u", "[对局·" + who + "]");
            work.put("a", slice(note, 100));
            work.put("e", "neutral");
            work.put("at", now);
            work.put("src", "truncated");
            appendCapped(state.working(), work, MAX_WORKING);
        }
        persist(false);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("game", game);
        out.put("dropped", dropped);
        out.put("working", gameMemory);
        out.put("gameLogLen", arrayOf(state, "gameLog").size());
        log.debug("persona-state: /game-note game={} dropped={} working={}", game, jsNum(dropped), gameMemory);
        return ok(out);
    }

    /**
     * {@code POST /nori-scriptline}：剧本台词入库（{@code n_llm.js:1488}）。
     *
     * <p>这是三个写端点里唯一同时碰两条记忆通路的：
     * <ul>
     *   <li>{@code transient=true}（重复播放的台词）只进 {@code gameLog}，不进 prompt；</li>
     *   <li>非 transient 进 {@code working}，并且建一张长期记忆卡（{@code noriTag="script"}）。</li>
     * </ul>
     * 两句都没有（既无 lines 也无 memory）时返回 {@code ok:false, reason:"no-content"}，
     * 但 HTTP 仍是 200 —— 调用方（{@code LocalPersonaClient}）按 {@code ok} 判，不看状态码。</p>
     */
    @PostMapping("/nori-scriptline")
    public ResponseEntity<JsonNode> scriptLine(@RequestBody(required = false) byte[] raw) {
        ObjectNode body = parseBody(raw);
        if (body == null) {
            return badJson("nori-scriptline");
        }
        String beat = slice(textOf(body.get("beat")), 40);
        String emotion = slice(textOf(body.get("emotion"), "neutral"), 16);
        List<String> lines = scriptLines(body.get("lines"));
        String memory = slice(textOf(body.get("memory")).replaceAll("\\s+", " ").trim(), 120);
        boolean transientOnly = truthy(body.get("transient"));

        if (lines.isEmpty() && memory.isEmpty()) {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", false);
            out.put("reason", "no-content");
            log.debug("persona-state: /nori-scriptline 空内容（beat={}）", beat);
            return ok(out);
        }

        PersonaState state = store.state();
        long now = System.currentTimeMillis();

        for (String line : lines) {
            ObjectNode entry = MAPPER.createObjectNode();
            entry.put("at", now);
            entry.put("src", "script");
            entry.put("beat", beat);
            entry.put("out", line);
            appendCapped(arrayOf(state, "gameLog"), entry, MAX_GAME_LOG);
        }
        if (!transientOnly) {
            for (String line : lines) {
                ObjectNode work = MAPPER.createObjectNode();
                work.put("u", "【剧情·" + beat + "】");
                work.put("a", line);
                work.put("e", emotion);
                work.put("at", now);
                work.put("src", "script");
                appendCapped(state.working(), work, MAX_WORKING);
            }
            if (lines.isEmpty() && !memory.isEmpty()) {
                ObjectNode work = MAPPER.createObjectNode();
                work.put("u", "【经历】" + beat);
                work.put("a", memory);
                work.put("e", emotion);
                work.put("at", now);
                work.put("src", "mem");
                appendCapped(state.working(), work, MAX_WORKING);
            }
        }

        int memAdded = 0;
        if (!transientOnly) {
            // 源实现整段包在 try/catch 里：建卡失败只记日志，台词已经进了 working，不能因为
            // 一个嵌入算错就把整条路径回滚
            try {
                String summary = !memory.isEmpty()
                        ? memory
                        : slice("[剧情] " + String.join(" ", lines), 100);
                List<String> facts = new ArrayList<>();
                for (String line : lines) {
                    facts.add(slice(line, 30));
                }
                Double rawImportance = numericOrNull(body.get("importance"));
                double importance = rawImportance != null
                        ? clamp(rawImportance, 0, 1)
                        : (memory.isEmpty() ? 0.9 : 0.8);
                ObjectNode arg = MAPPER.createObjectNode();
                arg.put("kind", "script");
                arg.put("beat", beat);
                MemoryCards.CardSpec spec = MemoryCards.CardSpec.of(summary)
                        .withFacts(facts)
                        .withImportance(importance)
                        .withNori(StringNode.valueOf(emotion), "script")
                        .withEntities(List.of(beat))
                        .withArg(arg);
                ObjectNode card = MemoryCards.mkCard(state, spec, now, Math.random());
                state.memories().add(card);
                try {
                    MemoryCards.linkCards(state, card);
                } catch (RuntimeException e) {
                    log.warn("persona-state: /nori-scriptline linkCards 失败（卡已入库）: {}", e.toString());
                }
                memAdded = 1;
            } catch (RuntimeException e) {
                log.warn("persona-state: /nori-scriptline 建卡失败: {}", e.toString());
            }
        }
        persist(false);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("beat", beat);
        out.put("lines", lines.size());
        out.put("memory", memory.length());
        out.put("working", state.working().size());
        out.put("memAdded", memAdded);
        out.put("act", state.act());
        log.debug("persona-state: /nori-scriptline beat={} lines={} mem={} transient={} memAdded={}",
                beat, lines.size(), memory.length(), transientOnly, memAdded);
        return ok(out);
    }

    // ══════════════════════════════════════════════════════════════════════
    // 内部：状态与落盘
    // ══════════════════════════════════════════════════════════════════════

    /** 需要跳过合并窗口的写点用它（{@code /act} {@code /reset} {@code /seed} {@code /reload}）。 */
    private void persist(boolean immediately) {
        store.save();
        if (immediately) {
            store.flush();
        }
    }

    /** {@code loadStandard(act)}；没配 personaDir 时退化成"什么都不做，返回现有长度"。 */
    private int loadStandard(PersonaState state, Integer act) {
        if (standard == null) {
            log.warn("persona-state: 没配 paths.personaDir，跳过标准记忆加载");
            return state.notes().length();
        }
        return standard.load(state, act);
    }

    /** {@code /health} 与 {@code /act} 返回体里的 {@code stdFile}（只有文件名）。 */
    private String standardFileName(int act) {
        if (standard == null) {
            return "";
        }
        return standard.standardFileFor(act).getFileName().toString();
    }

    /**
     * 就地换成 {@link PersonaState#fresh()}：删光键再拷。
     *
     * <p>不能直接 {@code state = fresh()} —— store 持有的是旧引用，换了之后所有读都还是旧档。
     * 也不能删文件再 load：那会走 .bak 回退，把刚删掉的旧记忆又读回来。</p>
     */
    private static void replaceWithFresh(PersonaState state) {
        ObjectNode root = (ObjectNode) state.root();
        ObjectNode fresh = (ObjectNode) PersonaState.fresh().root();
        List<String> keys = new ArrayList<>();
        root.properties().forEach(entry -> keys.add(entry.getKey()));
        keys.forEach(root::remove);
        fresh.properties().forEach(entry -> root.set(entry.getKey(), entry.getValue()));
    }

    /**
     * {@code seedCanon()}：新档第一次启动时"装档初记忆"。
     *
     * <p>幂等靠 {@code state.seeded}：{@code /reset} 换出的 fresh 里它是 false，
     * 所以重置会重装；常驻服务不会每轮重装。</p>
     */
    private int seedCanon(PersonaState state) {
        ObjectNode root = (ObjectNode) state.root();
        if (root.path("seeded").asBoolean(false)) {
            return 0;
        }
        root.put("seeded", true);
        int notesLen = loadStandard(state, null);
        int added = seedInitial(state);
        log.info("persona-state: seedCanon notes={} 字，档初记忆 {} 条", notesLen, added);
        return added;
    }

    /**
     * {@code seedInitial()}：读 {@code nori_seed_memories.json} 逐条建卡。
     *
     * <p>读不出来就返回 0（源实现同样静默）—— 缺这个文件不该让启动失败。</p>
     */
    private int seedInitial(PersonaState state) {
        if (personaDir == null) {
            return 0;
        }
        Path file = personaDir.resolve(SEED_FILE);
        if (!Files.isRegularFile(file)) {
            log.info("persona-state: 没有 {}，跳过档初记忆", file);
            return 0;
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("persona-state: 读 {} 失败: {}", file, e.toString());
            return 0;
        }
        if (parsed == null || !parsed.isArray()) {
            log.warn("persona-state: {} 不是 JSON 数组，跳过", file);
            return 0;
        }
        long now = System.currentTimeMillis();
        int added = 0;
        for (JsonNode item : parsed) {
            if (item == null || !item.isObject()) {
                continue;
            }
            String summary = textOf(item.get("summary"));
            if (summary.isEmpty()) {
                continue;
            }
            Double importance = item.get("importance") == null || item.get("importance").isNull()
                    ? 0.6 : item.get("importance").asDouble(0.6);
            MemoryCards.CardSpec spec = MemoryCards.CardSpec.of(summary)
                    .withFacts(stringList(item.get("facts")))
                    .withImportance(importance)
                    .withTurn(0)
                    .withNori(item.get("nori"), null)
                    .withPlayer(item.get("player"))
                    .withEntities(stringList(item.get("entities")))
                    .withArg(item.get("arg"));
            try {
                ObjectNode card = MemoryCards.mkCard(state, spec, now, Math.random());
                state.memories().add(card);
                MemoryCards.linkCards(state, card);
                added++;
            } catch (RuntimeException e) {
                log.warn("persona-state: 档初记忆建卡失败（{}）: {}", summary, e.toString());
            }
        }
        return added;
    }

    /**
     * {@code writeMemoryMd()}：把 state 渲染成给人看的 {@code nori_memory.md}。
     *
     * <p>纯诊断产物，不参与任何一轮对话，写失败也只记 debug —— 源实现是空 catch。</p>
     */
    private void writeMemoryMd() {
        if (personaDir == null) {
            return;
        }
        PersonaState state = store.state();
        ObjectNode persona = state.persona();
        List<String> lines = new ArrayList<>();
        lines.add("# Nori 的记忆（自动生成，仅供查看）");
        lines.add("");
        lines.add("更新时间：" + MD_TIME.format(LocalDateTime.now()));
        lines.add("轮次：" + state.turns());
        lines.add("");
        lines.add("## 人格状态");
        lines.add("- 信任 " + fixed2(persona.path("trust").asDouble(0.35))
                + " ｜ 亲密 " + fixed2(persona.path("intimacy").asDouble(0.15))
                + " ｜ 好奇 " + fixed2(persona.path("curiosity").asDouble(0.75))
                + " ｜ 不安 " + fixed2(persona.path("fear").asDouble(0.10))
                + " ｜ 怀疑 " + fixed2(persona.path("suspicion").asDouble(0.12)));
        lines.add("- 心情：" + persona.path("mood").asString("neutral")
                + " ｜ 目标：" + persona.path("goal").asString(""));
        lines.add("- 兜底范围：信任 " + jsNum(P_MIN[0]) + "~" + jsNum(P_MAX[0])
                + " ｜ 亲密 " + jsNum(P_MIN[1]) + "~" + jsNum(P_MAX[1])
                + " ｜ 好奇 " + jsNum(P_MIN[2]) + "~" + jsNum(P_MAX[2])
                + " ｜ 不安 ≤" + jsNum(P_MAX[3])
                + " ｜ 怀疑 ≤" + jsNum(P_MAX[4]) + "（负面会自动回落）");
        lines.add("- 累计检索次数：" + totalRecalls(state));
        lines.add("");
        lines.add("## 动态印象卡（每轮重新生成）");
        lines.add(state.card().isEmpty() ? "（还没有）" : state.card());
        lines.add("");
        lines.add("## 标准记忆（固定知识，" + state.notes().length() + " 字）");
        lines.add(state.notes().isEmpty() ? "（未加载）" : state.notes());
        lines.add("");
        lines.add("## 远期记忆摘要");
        lines.add(state.digest().isEmpty() ? "（还没有）" : state.digest());
        lines.add("");
        lines.add("## 记忆卡片（最近 40 条，按时间倒序）");

        List<JsonNode> cards = toList(state.memories());
        int from = Math.max(0, cards.size() - 40);
        for (int i = cards.size() - 1; i >= from; i--) {
            JsonNode card = cards.get(i);
            List<String> facts = stringList(card.get("facts"));
            lines.add("- [" + card.path("turn").asInt(0) + "] " + textOf(card.get("summary")) + "  "
                    + String.join("、", facts) + "  (重要度 "
                    + jsNum(card.path("importance").asDouble(0.5)) + "，想起过 "
                    + card.path("access").asInt(0) + " 次)");
        }

        lines.add("");
        lines.add("## 语义事实");
        List<JsonNode> facts = toList(state.facts());
        for (int i = Math.max(0, facts.size() - 40); i < facts.size(); i++) {
            lines.add("- " + textOf(facts.get(i).get("text")));
        }

        List<JsonNode> links = toList(state.links());
        lines.add("");
        lines.add("## 情感图（边数 " + links.size() + "）");
        Map<String, String> summaryById = new LinkedHashMap<>();
        for (JsonNode card : cards) {
            summaryById.put(textOf(card.get("id")), textOf(card.get("summary")));
        }
        for (int i = Math.max(0, links.size() - 25); i < links.size(); i++) {
            JsonNode link = links.get(i);
            String a = textOf(link.get("a"));
            String b = textOf(link.get("b"));
            lines.add("- (" + textOf(link.get("type")) + " " + jsNum(link.path("w").asDouble(0)) + ") "
                    + summaryById.getOrDefault(a, a) + " ↔ " + summaryById.getOrDefault(b, b));
        }

        try {
            Files.writeString(personaDir.resolve(MEMORY_MD), String.join("\n", lines), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("persona-state: 写 {} 失败: {}", MEMORY_MD, e.toString());
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 内部：分段
    // ══════════════════════════════════════════════════════════════════════

    private Mono<List<String>> segmentsOf(String clean) {
        if (llm == null) {
            return Mono.just(fallbackSegments(clean));
        }
        List<Map<String, Object>> messages = List.of(
                message("system", SEGMENT_PROMPT),
                message("user", clean));
        LlmClient.Request request = new LlmClient.Request(messages, 0.2, 1200, true, false, false, 0, null);
        return llm.chat(request)
                .map(reply -> {
                    JsonNode parsed = safeJson(reply.content());
                    JsonNode node = parsed == null ? null : parsed.get("segments");
                    if (node != null && node.isArray() && !node.isEmpty()) {
                        List<String> segs = new ArrayList<>();
                        for (JsonNode item : node) {
                            String text = item.asString("").trim();
                            if (!text.isEmpty()) {
                                segs.add(text);
                            }
                        }
                        if (!segs.isEmpty() && stripAll(String.join("", segs)).equals(stripAll(clean))) {
                            return segs.size() > 4 ? new ArrayList<>(segs.subList(0, 4)) : segs;
                        }
                        log.info("persona-state: /segment 拼回去对不上，走兜底切分");
                    }
                    return fallbackSegments(clean);
                })
                .onErrorResume(e -> {
                    log.warn("persona-state: /segment LLM 失败，走兜底切分: {}", e.toString());
                    return Mono.just(fallbackSegments(clean));
                });
    }

    /**
     * {@code fallbackSegments}：不靠模型的切分（{@code n_llm.js:824}）。
     *
     * <p>先按硬换行切，再按句末标点切，然后贪心合并：当前段不足 8 字、
     * 或并进去不超过 16 字，就继续并。最多 4 段 —— 超过就不再切，
     * 让第 4 段自己变长（宁可长，也不要碎成 10 段念不上气）。</p>
     */
    private static List<String> fallbackSegments(String text) {
        List<String> parts = new ArrayList<>();
        for (String line : text.split("\n+")) {
            for (String piece : line.split("(?<=[。！？!?…~～；;])")) {
                String trimmed = piece.trim();
                if (!trimmed.isEmpty()) {
                    parts.add(trimmed);
                }
            }
        }
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String part : parts) {
            if (current.length() == 0) {
                current.append(part);
                continue;
            }
            if (current.length() < 8 || current.length() + part.length() <= 16) {
                current.append(part);
                continue;
            }
            out.add(current.toString());
            current.setLength(0);
            current.append(part);
        }
        if (current.length() > 0) {
            out.add(current.toString());
        }
        return out.size() > 4 ? new ArrayList<>(out.subList(0, 4)) : out;
    }

    private JsonNode segmentArr(List<String> segs) {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode arr = out.putArray("segments");
        segs.forEach(arr::add);
        return out;
    }

    /** 与 JS 的 {@code replace(/[\s。，、！？…~～；;,.!?]/g, '')} 同集。 */
    private static String stripAll(String s) {
        return s.replaceAll("[\\s。，、！？…~～；;,.!?]", "");
    }

    /** 贪婪取第一个 {@code {} 到最后一个 {@code }}（源：{@code safeJson}）。 */
    private static JsonNode safeJson(String raw) {
        if (raw == null) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return MAPPER.readTree(raw.substring(start, end + 1));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("role", role);
        map.put("content", content);
        return map;
    }

    // ══════════════════════════════════════════════════════════════════════
    // 内部：JSON / 数值 / 字符串小工具（都按 JS 语义对齐）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 解析请求体：空体当 {@code {}}，语法错返回 {@code null}（调用方转 400）。
     *
     * <p>解析成功但不是对象（数组、数字、字符串）时也当 {@code {}} —— JS 里
     * {@code JSON.parse("[1]").game} 就是 {@code undefined}，不会抛。</p>
     */
    private static ObjectNode parseBody(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return MAPPER.createObjectNode();
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            return node instanceof ObjectNode object ? object : MAPPER.createObjectNode();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ResponseEntity<JsonNode> ok(JsonNode body) {
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<JsonNode> badJson(String endpoint) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", false);
        out.put("error", "bad-json");
        log.warn("persona-state: /{} 请求体不是合法 JSON，已拒绝（源实现会静默当成空对象）", endpoint);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(out);
    }

    /** JS 的 {@code String(v)}；{@code undefined}/{@code null} 给空串（源实现带默认值调用）。 */
    private static String textOf(JsonNode node) {
        return textOf(node, "");
    }

    private static String textOf(JsonNode node, String fallback) {
        if (node == null || node.isNull()) {
            return fallback;
        }
        return node.asString(fallback);
    }

    /** {@code Number(x) || fallback}：NaN 与 0 都落到 fallback。 */
    private static double jsNumberOr(JsonNode node, double fallback) {
        Double v = numericOrNull(node);
        return (v == null || v == 0) ? fallback : v;
    }

    /** {@code Number(x)} 的可空版本：{@code null} = NaN（NaN 在源实现里一律走缺省）。 */
    private static Double numericOrNull(JsonNode node) {
        if (node == null) {
            return null;                       // 字段不存在 → Number(undefined) = NaN
        }
        if (node.isNull()) {
            return 0.0;                        // Number(null) === 0
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isBoolean()) {
            return node.asBoolean() ? 1.0 : 0.0;
        }
        if (node.isString()) {
            String text = node.asString("").trim();
            if (text.isEmpty()) {
                return 0.0;                    // Number("") === 0
            }
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException e) {
                return null;                   // Number("abc") = NaN
            }
        }
        // 数组/对象在 JS 里有各自的强制转换规则，真实调用方不会这么传；当"没给"处理并留个记号
        return null;
    }

    /** JS 的 {@code !!x}。 */
    private static boolean truthy(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.asDouble() != 0;
        }
        if (node.isString()) {
            return !node.asString("").isEmpty();
        }
        if (node.isArray() || node.isObject()) {
            return !node.isEmpty();
        }
        return false;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(double value, int min, int max, int fallback) {
        if (Double.isNaN(value)) {
            return fallback;
        }
        return (int) Math.max(min, Math.min(max, Math.floor(value)));
    }

    /** JS {@code String#slice}：按 UTF-16 code unit 截断，不补省略号。 */
    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            out.add(textOf(item));
        }
        return out;
    }

    /** {@code lines}：只要字符串、去空、最多 12 条，逐条把换行压成空格再截 120。 */
    private static List<String> scriptLines(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode item : node) {
            if (!item.isString()) {
                continue;
            }
            String text = item.asString("");
            if (text.trim().isEmpty()) {
                continue;
            }
            out.add(slice(text.replace("\n", " "), 120));
            if (out.size() >= 12) {
                break;
            }
        }
        return out;
    }

    private static List<JsonNode> toList(ArrayNode array) {
        List<JsonNode> out = new ArrayList<>(array.size());
        array.forEach(out::add);
        return out;
    }

    private static ArrayNode tail(ArrayNode array, int count) {
        ArrayNode out = MAPPER.createArrayNode();
        int from = Math.max(0, array.size() - count);
        for (int i = from; i < array.size(); i++) {
            out.add(array.get(i));
        }
        return out;
    }

    /** 只读视图：字段缺失时给一个游离的空数组（不写回 state）。 */
    private static ArrayNode stateArr(PersonaState state, String field) {
        JsonNode node = state.root().path(field);
        return node instanceof ArrayNode array ? array : MAPPER.createArrayNode();
    }

    /** 可写视图：字段缺失时就地补一个数组再返回（{@code S.gameLog || []} 的写回版）。 */
    private static ArrayNode arrayOf(PersonaState state, String field) {
        JsonNode node = state.root().path(field);
        if (node instanceof ArrayNode array) {
            return array;
        }
        return ((ObjectNode) state.root()).putArray(field);
    }

    private static void appendCapped(ArrayNode array, JsonNode item, int max) {
        array.add(item);
        while (array.size() > max) {
            array.remove(0);
        }
    }

    private static int totalRecalls(PersonaState state) {
        int sum = 0;
        for (JsonNode card : state.memories()) {
            sum += card.path("access").asInt(0);
        }
        return sum;
    }

    /** {@code memories} 的关键字过滤：summary / facts / entities 任意一处包含即可。 */
    private static boolean cardMatches(JsonNode card, String needle) {
        String lower = needle.toLowerCase(Locale.ROOT);
        if (textOf(card.get("summary")).toLowerCase(Locale.ROOT).contains(lower)) {
            return true;
        }
        for (String fact : stringList(card.get("facts"))) {
            if (fact.toLowerCase(Locale.ROOT).contains(lower)) {
                return true;
            }
        }
        for (String entity : stringList(card.get("entities"))) {
            if (entity.toLowerCase(Locale.ROOT).contains(lower)) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }

    /** JS {@code Number#toFixed(2)}。 */
    private static String fixed2(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /** JS 里 {@code '' + number}：整数不带 {@code .0}。 */
    private static String jsNum(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }

    /** {@code cardFingerprint()}：{@code md5(card + '|' + digest)} 的前 12 位。 */
    private static String fingerprint(PersonaState state) {
        String source = state.card() + "|" + state.digest();
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    /** 供未来的 chat lane 接线：hub 命中时更新它，{@code /hub-echo} 就是真的了。 */
    public HubEcho hubEchoState() {
        return hubEcho;
    }

    /**
     * {@code HUB_ECHO} 的 Java 承载（{@code n_llm.js:1200-1240} 的初值）。
     *
     * <p>字段名与嵌套结构逐一对齐，因为这个端点的全部价值就是"把 Node 那边的读数搬过来对比"。</p>
     */
    public static final class HubEcho {

        private volatile String cardBefore = "";
        private volatile String cardNow = "";

        private HubEcho() {
        }

        private ObjectNode snapshot(boolean cardChanged, boolean clean) {
            ObjectNode echo = MAPPER.createObjectNode();
            echo.put("enabled", true);
            echo.put("seen", 0);
            echo.put("lastAt", 0);
            echo.put("lastSeq", 0);
            echo.put("lastBytes", 0);
            echo.put("lastSource", "none");
            echo.putArray("lastKinds");
            echo.put("lastBrief", "");
            echo.put("lastPreview", "");
            echo.putNull("lastMeta");
            echo.put("lastN", 0);
            echo.put("lastWorkAt", 0);

            ObjectNode routed = echo.putObject("routed");
            routed.put("prompt", 0);
            routed.put("working", 0);
            routed.put("gameLog", 0);
            routed.put("card", 0);
            routed.put("consolidate", 0);

            ObjectNode totals = echo.putObject("totals");
            totals.put("working", 0);
            totals.put("gameLog", 0);
            totals.put("cardWrites", 0);
            totals.put("consolidate", 0);

            echo.put("cardBefore", cardBefore);
            echo.put("cardNow", cardNow);
            echo.put("cardChanged", cardChanged);
            echo.put("clean", clean);
            return echo;
        }
    }
}
