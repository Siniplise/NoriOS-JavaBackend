package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.obs.logging.Critical;
import net.siniplise.noriosbackend.persona.prompt.StandardMemory;
import net.siniplise.noriosbackend.save.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 管理页的「Nori 现状」面板 —— `nori_peek.bat` 的网页版。
 *
 * <p>回答一个具体问题：<b>她现在是谁、她此刻记得什么、每轮大概要往 prompt 里塞多少字。</b>
 *
 * <h2>数据来源与优先级</h2>
 * <ol>
 *   <li><b>当前活动账户的 {@code accounts/<uuid>/persona/state.json}</b> —— 账户 × 世界 1:1 之后，
 *       这才是正在生效的那份人格；</li>
 *   <li>人格目录里的文件 —— 只在配置了 {@code paths.personaDir} 时才读，用来回答
 *       "她在读哪份人格 / 标准记忆有多少字"（这些不在 state 里）；</li>
 *   <li>都没有（未登录 / 账户还没有对话）⇒ 相关字段返回 {@code null}，页面显示"未登录"或空态，**不编造**。</li>
 * </ol>
 *
 * <h2>为什么不把整份 {@code /state} 直接转给页面</h2>
 * {@code links} 有几百条（实测 732），整份 JSON 会到几百 KB，
 * 而面板真正要看的是"记忆卡 / 事实 / 当前上下文"。所以在这里按需裁剪：
 * {@code links} 只给条数，{@code working} 只给最近 10 条。
 *
 * <h2>为什么文件读取放在 boundedElastic</h2>
 * 这几个都是阻塞 IO。WebFlux 的事件循环线程上做文件 IO 会把整个应用卡住
 * （包括正在转发的 WS 帧）。所有阻塞动作都丢到 boundedElastic。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminPeekController {

    private static final Logger log = LoggerFactory.getLogger(AdminPeekController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** {@code n_llm.log} 里那条"实际加载了哪份人格"。与 `nori_peek.js` 同一个正则。 */
    private static final Pattern PERSONA_LOADED =
            Pattern.compile("\\[\\d\\d:\\d\\d:\\d\\d] persona loaded (.+?) (\\d+) chars");

    /** {@code n_llm.js} 里的 CONTRACT 模板串。非贪婪跨行。 */
    private static final Pattern CONTRACT = Pattern.compile("const CONTRACT = `([\\s\\S]*?)`;");

    /** 读文件上限：日志可能几百 MB，只读尾部。 */
    private static final int TAIL_BYTES = 512 * 1024;

    /** 记忆卡最多带几条（默认最近 40；面板自己还要显示"共 N 条"）。 */
    private static final int MAX_MEMORIES = 40;
    /** 事实最多带几条。 */
    private static final int MAX_FACTS = 40;
    /** 最近上下文最多带几条。 */
    private static final int MAX_WORKING = 10;

    private final ConfigLoader.Loaded loaded;
    private final AccountStore store;
    private final SessionRuntime session;
    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofMillis(600))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();

    public AdminPeekController(ObjectProvider<ConfigLoader.Loaded> configProvider,
                               ObjectProvider<AccountStore> storeProvider,
                               ObjectProvider<SessionRuntime> sessionProvider) {
        this.loaded = configProvider.getIfAvailable(ConfigLoader::load);
        this.store = storeProvider.getIfAvailable();
        this.session = sessionProvider.getIfAvailable();
    }

    /** 面板要的全部数据（一次取完，避免页面连打四个请求）。 */
    @GetMapping(value = "/peek", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Peek> peek() {
        return Mono.fromCallable(this::collect)
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.error(Critical.CRITICAL, "admin: 读取 Nori 现状失败（面板会显示为空）", e);
                    return Mono.just(new Peek(System.currentTimeMillis(), false, null, null,
                            null, null, 0, null, null, 0, null, 0,
                            "读取异常：" + e.getClass().getSimpleName()));
                });
    }

    private Peek collect() {
        // 数据源：当前活动账户的 persona/state.json（账户 × 世界 1:1）。
        // 25503 的 /state 只对应旧全局人格，已经不再代表某个账户，这里不再访问。
        String uuid = session == null ? null : session.activeAccount();
        Path accountState = null;
        JsonNode state = null;
        if (uuid != null && store != null) {
            accountState = store.personaStateFile(uuid);
            if (Files.isRegularFile(accountState)) {
                state = readJson(accountState);
            }
        }
        boolean up = state != null;
        JsonNode health = up ? synthesizeHealth(state) : null;

        String dirConfig = loaded.config().paths().personaDir();
        Path dir = (dirConfig == null || dirConfig.isBlank()) ? null : Path.of(dirConfig);
        String note;
        if (uuid == null) {
            note = "当前没有活动账户（未登录）。人格状态按账户存放（accounts/<uuid>/persona/state.json），登录后这里会直接显示该账户的数据。";
        } else if (state == null) {
            note = "活动账户 " + uuid + " 还没有人格状态文件（" + accountState + "）；玩家首次对话后会自动生成。";
        } else {
            note = "数据来源：账户人格文件 " + accountState + "（不再读取 25503 /state）。";
        }
        if (dir == null) {
            note += " 未配置 paths.personaDir（或环境变量 NORI_PERSONA_DIR）⇒ 只看账户人格，"
                    + "「她在读哪份人格 / 标准记忆多少字」读不到。";
        } else if (!Files.isDirectory(dir)) {
            note += " paths.personaDir 指向的目录不存在：" + dir + " ⇒ 只显示账户人格状态。";
            dir = null;
        }

        PersonaSlot slot = dir == null ? PersonaSlot.EMPTY : readPersonaSlot(dir);
        int act = state == null ? 0 : state.path("act").asInt(0);
        String standardFile = (dir == null || state == null) ? null
                : StandardMemory.fromEnv(dir).standardFileFor(act).getFileName().toString();
        long standardChars = 0;
        if (dir != null && standardFile != null) {
            Path f = dir.resolve("prompts").resolve("public").resolve(standardFile);
            if (!Files.isRegularFile(f)) {
                f = dir.resolve(standardFile);
            }
            standardChars = stripStandard(readText(f)).length();
        }
        String contract = dir == null ? null : readContract(dir);

        return new Peek(
                System.currentTimeMillis(),
                up,
                up ? health : null,
                trim(state),
                dir == null ? null : dir.toString(),
                slot.file(),
                slot.chars(),
                slot.via(),
                standardFile,
                standardChars,
                contract,
                contract == null ? 0 : countItems(contract),
                note);
    }

    private JsonNode synthesizeHealth(JsonNode state) {
        var out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("source", "account-persona");
        String model = loaded.config().llm().model();
        out.put("model", model == null || model.isBlank() ? "—" : model.trim());
        out.put("turns", state.path("turns").asLong(0));
        out.put("act", state.path("act").asInt(0));
        out.put("memories", sizeOf(state.get("memories")));
        out.put("links", sizeOf(state.get("links")));
        return out;
    }

    private static JsonNode readJson(Path file) {
        try {
            return MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            log.error(Critical.CRITICAL, "admin: 读取账户人格文件失败 " + file, e);
            return null;
        }
    }

    // ── 线上 ──────────────────────────────────────────────────────────────

    private JsonNode getJson(String url) {
        try {
            var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofMillis(1500))
                    .GET()
                    .build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                return null;
            }
            return MAPPER.readTree(resp.body());
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("admin: 读 {} 失败: {}", url, e.toString());
            return null;
        }
    }

    /** `/state` 裁剪：量大又不看的字段换成计数。 */
    private static JsonNode trim(JsonNode state) {
        if (state == null || !state.isObject()) {
            return null;
        }
        var out = MAPPER.createObjectNode();
        for (String k : List.of("turns", "act", "persona", "card", "digest",
                "valence", "arousal", "lastAt", "_lastHits")) {
            JsonNode v = state.get(k);
            if (v != null && !v.isNull()) {
                out.set(k, v.deepCopy());
            }
        }
        out.put("linksCount", sizeOf(state.get("links")));
        out.put("memoriesCount", sizeOf(state.get("memories")));
        out.put("factsCount", sizeOf(state.get("facts")));

        out.set("memories", last(state.get("memories"), MAX_MEMORIES));
        out.set("facts", last(state.get("facts"), MAX_FACTS));
        out.set("working", last(state.get("working"), MAX_WORKING));
        return out;
    }

    private static int sizeOf(JsonNode n) {
        return (n != null && (n.isArray() || n.isObject())) ? n.size() : 0;
    }

    /** 取数组的**末尾** n 条（记忆是新的一直往后追加，前面的是旧的）。 */
    private static JsonNode last(JsonNode arr, int n) {
        if (arr == null || !arr.isArray()) {
            return MAPPER.createArrayNode();
        }
        var out = MAPPER.createArrayNode();
        int from = Math.max(0, arr.size() - n);
        for (int i = from; i < arr.size(); i++) {
            out.add(arr.get(i).deepCopy());
        }
        return out;
    }

    // ── 人格目录 ──────────────────────────────────────────────────────────

    /** 正在生效的人格槽位。 */
    private record PersonaSlot(String file, long chars, String via) {
        static final PersonaSlot EMPTY = new PersonaSlot(null, 0, null);
    }

    /**
     * 从 {@code nori_llm.log} 尾部找最后一条 {@code persona loaded …}。
     *
     * <p>为什么不直接按文件名猜：人格可能有好几个候选文件，**只有日志知道现在跑的是哪一份**。
     * 猜错的话面板会显示一份她其实没在用的提示词，比不显示更糟。
     */
    private static PersonaSlot readPersonaSlot(Path dir) {
        Path logFile = dir.resolve("nori_llm.log");
        String log = readTail(logFile);
        if (log.isEmpty()) {
            return PersonaSlot.EMPTY;
        }
        Matcher m = PERSONA_LOADED.matcher(log);
        String file = null;
        long chars = 0;
        while (m.find()) {
            file = m.group(1).trim();
            try {
                chars = Long.parseLong(m.group(2));
            } catch (NumberFormatException e) {
                chars = 0;
            }
        }
        return file == null ? PersonaSlot.EMPTY : new PersonaSlot(file, chars, "nori_llm.log");
    }

    /** 常驻约束模板（从 `n_llm.js` 里抽，与 `nori_peek.js` 同一做法）。抽不到就 null。 */
    private static String readContract(Path dir) {
        String src = new String(readText(dir.resolve("n_llm.js")));
        if (src.isEmpty()) {
            return null;
        }
        Matcher m = CONTRACT.matcher(src);
        return m.find() ? m.group(1).trim() : null;
    }

    /** CONTRACT 里有几条编号约束（`1. ` 开头的行数）。 */
    private static int countItems(String body) {
        int n = 0;
        for (String line : body.split("\n")) {
            if (line.stripLeading().matches("^\\d+\\.\\s.*")) {
                n++;
            }
        }
        return n;
    }

    /** 标准记忆的"注入规则"：丢 `>` 说明行与一级标题，二~六级标题只去掉 `#` 标记。 */
    private static String stripStandard(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : raw.replace("\uFEFF", "").split("\r?\n")) {
            String l = line;
            if (l.stripLeading().startsWith(">") || l.startsWith("# ")) {
                continue;
            }
            l = l.replaceFirst("^#{2,6}\\s+", "");
            sb.append(l).append('\n');
        }
        return sb.toString().strip();
    }

    private static String readText(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return "";
            }
            // 只读小文件：n_llm.js 几十 KB、标准记忆几 KB，超过 2MB 一定不是我们要的东西
            if (Files.size(file) > 2L * 1024 * 1024) {
                return "";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** 只读日志尾部 N 字节（日志可能几百 MB）。 */
    private static String readTail(Path file) {
        try (var in = Files.newInputStream(file)) {
            long size = Files.size(file);
            long skip = Math.max(0, size - TAIL_BYTES);
            in.skipNBytes(skip);
            byte[] buf = in.readAllBytes();
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String textOrNull(JsonNode n) {
        return (n == null || n.isNull() || !n.isString()) ? null : n.asString();
    }

    /**
     * 面板数据。
     *
     * @param personaUp    25503 是否在线
     * @param health       `/health` 原文（很小，直接给）
     * @param state        裁剪过的 `/state`（见 {@link #trim}）
     * @param personaDir   实际使用的人格目录；null = 未配置
     * @param personaFile  正在生效的人格文件（来自日志）
     * @param standardFile 线上当前用的标准记忆文件名
     * @param standardChars 按注入规则剥离后的字数（比原文件小，那才是真正进 prompt 的量）
     * @param contract     常驻约束模板全文
     * @param contractItems 其中编号约束条数
     * @param note         给页面看的说明（缺配置/目录不存在时非空）
     */
    public record Peek(long at, boolean personaUp, JsonNode health, JsonNode state,
                       String personaDir, String personaFile, long personaChars, String personaVia,
                       String standardFile, long standardChars, String contract, int contractItems,
                       String note) {
    }
}
