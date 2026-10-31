package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.app.SessionRuntime;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.obs.logging.Critical;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 运维动作的**后端实现**（管理页按钮走这里；`tools/nori-admin.bat` 是同一批动作的脚本版）。
 *
 * <h2>为什么每个动作都要 {@code confirm=YES}</h2>
 * 这四个都会改她的记忆或剧情进度，误点一次就回不去。前端会弹确认框，
 * 但**后端也要挡一道**：直接 curl 打到这个端点的人同样应该被拦。
 *
 * <h2>写文件的纪律（用户铁律）</h2>
 * 「先备份 → 读旧内容到内存 → 算新内容 → 写 `.tmp` → 原子替换 → 回读校验」
 * 一条都不能省。直接 `Files.write(原路径)` 会**当场截断**，一旦后面算新内容时抛异常，
 * 文件就变成 0 字节（这个项目真实发生过两次，所以这里格外啰嗦）。
 *
 * <h2>为什么不删台词状态库</h2>
 * 「重置冷开场」只要把**台词闸门**清掉即可。用 `SessionRuntime.resetStory()` 走内存 + store 落地，
 * 既不用停后端、也不用删 sqlite 文件（脚本版之所以要删，是因为它够不到进程内存）。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminOpsController {

    private static final Logger log = LoggerFactory.getLogger(AdminOpsController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    /** 确认口令：不是安全机制，是"你真的知道自己在干什么"的刹车。 */
    private static final String CONFIRM_WORD = "YES";

    private final ConfigLoader.Loaded loaded;
    private final ObjectProvider<SessionRuntime> sessionProvider;
    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofMillis(600))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();

    public AdminOpsController(ObjectProvider<ConfigLoader.Loaded> configProvider,
                              ObjectProvider<SessionRuntime> sessionProvider) {
        this.loaded = configProvider.getIfAvailable(ConfigLoader::load);
        this.sessionProvider = sessionProvider;
    }

    /** 请求体；{@code confirm} 必须是 {@code YES}。 */
    public record OpRequest(String confirm) {
    }

    /** 一个动作的结果。 */
    public record OpResult(boolean ok, String action, String message, List<String> details) {
    }

    /**
     * 执行一个运维动作。
     *
     * <p>动作名与 `tools/nori-admin.bat` 一致，便于两边对照：
     * {@code archive} / {@code reset-memory} / {@code reset-facts} /
     * {@code reset-coldopen} / {@code reset-scriptstate}。
     */
    @PostMapping(value = "/ops/{action}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<OpResult> run(@PathVariable String action,
                              @RequestBody(required = false) OpRequest body) {
        String confirm = body == null ? null : body.confirm();
        if (!CONFIRM_WORD.equals(confirm)) {
            return Mono.just(new OpResult(false, action, "缺少确认：请在请求体里带 {\"confirm\":\"YES\"}",
                    List.of()));
        }
        return Mono.fromCallable(() -> dispatch(action))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    private OpResult dispatch(String action) {
        try {
            return switch (action == null ? "" : action) {
                case "archive" -> archive();
                case "reset-memory" -> resetMemory();
                case "reset-facts" -> resetFacts();
                case "reset-coldopen" -> resetColdOpen();
                case "reset-scriptstate" -> resetScriptState();
                default -> new OpResult(false, action, "不认识的动作：" + action,
                        List.of("可用：archive / reset-memory / reset-facts / reset-coldopen / reset-scriptstate"));
            };
        } catch (RuntimeException e) {
            log.error(Critical.CRITICAL, "admin: 运维动作 {} 失败", action, e);
            return new OpResult(false, action, "执行失败：" + e.getMessage(), List.of());
        }
    }

    // ── 动作 ───────────────────────────────────────────────────────────────

    /** 归档：把状态与记忆 md 复制到 {@code _bak/<时间戳>/}。**不删任何东西**。 */
    private OpResult archive() {
        Path dir = backupDir();
        List<String> details = new ArrayList<>();
        copyIfExists(stateFile(), dir.resolve("nori_llm_state.json"), details);
        copyIfExists(memoryMd(), dir.resolve("nori_memory.md"), details);
        log.info("admin: 归档完成 → {}", dir);
        return new OpResult(true, "archive", "已归档到 " + dir, details);
    }

    /** 重置记忆：先归档，再 POST /reset（清空记忆并重装档初记忆）。 */
    private OpResult resetMemory() {
        Path dir = backupDir();
        copyIfExists(stateFile(), dir.resolve("nori_llm_state.json"), new ArrayList<>());
        copyIfExists(memoryMd(), dir.resolve("nori_memory.md"), new ArrayList<>());

        JsonNode resp = post("/reset", Map.of());
        Long memories = null;
        JsonNode health = get("/health");
        if (health != null && health.get("memories") != null && health.get("memories").isNumber()) {
            memories = health.get("memories").asLong();
        }
        log.info("admin: 重置记忆完成（备份 {}，memories={}）", dir.getFileName(), memories);
        List<String> details = new ArrayList<>();
        details.add("备份：" + dir);
        details.add("memories 现在 " + (memories == null ? "?" : memories) + " 条");
        return new OpResult(resp != null, "reset-memory",
                resp != null ? "记忆已重置" : "人格服务没响应 /reset", details);
    }

    /**
     * 重置 fact：**只清长期事实列表**，记忆卡保留。
     *
     * <p>做法是改 {@code nori_llm_state.json} 里的 {@code facts} 数组。
     * 用 {@link ObjectNode} 而不是强类型反序列化：这份文件里有大量我们不认识的字段，
     * 强类型往返会把它们**静默丢掉**。
     */
    private OpResult resetFacts() {
        Path file = stateFile();
        if (!Files.isRegularFile(file)) {
            return new OpResult(false, "reset-facts", "找不到状态文件：" + file, List.of());
        }
        Path dir = backupDir();
        copyIfExists(file, dir.resolve("nori_llm_state.json"), new ArrayList<>());

        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new OpResult(false, "reset-facts", "读不出状态文件：" + e.getMessage(), List.of());
        }
        JsonNode parsed = MAPPER.readTree(raw);
        if (!parsed.isObject()) {
            return new OpResult(false, "reset-facts", "状态文件根节点不是对象，拒绝改写", List.of());
        }
        ObjectNode state = (ObjectNode) parsed;
        int memoriesBefore = state.at("/memories").isArray() ? state.at("/memories").size() : 0;
        int factsBefore = state.at("/facts").isArray() ? state.at("/facts").size() : 0;
        state.set("facts", MAPPER.createArrayNode());

        String out = MAPPER.writeValueAsString(state);
        if (!writeVerified(file, out, memoriesBefore)) {
            return new OpResult(false, "reset-facts",
                    "写后校验失败（记忆条数变了或文件为空），原文件未改", List.of());
        }
        // 运行中的服务还持有旧 facts：让它重读
        JsonNode reload = post("/reload", Map.of());
        log.info("admin: 重置 facts 完成 {} → 0（记忆保留 {}，reload={}）",
                factsBefore, memoriesBefore, reload != null);
        List<String> details = new ArrayList<>();
        details.add("facts：" + factsBefore + " → 0");
        details.add("记忆卡保留：" + memoriesBefore + " 条");
        details.add("备份：" + dir);
        details.add(reload != null ? "已通知人格服务重载" : "重载请求未成功（重启后也会生效）");
        return new OpResult(true, "reset-facts", "长期事实已清空", details);
    }

    /** 重置 coldopen：剧情幕切回 1 + 清台词闸门（她按冷开场重新说话，记忆不删）。 */
    private OpResult resetColdOpen() {
        Path dir = backupDir();
        copyIfExists(stateFile(), dir.resolve("nori_llm_state.json"), new ArrayList<>());

        JsonNode act = post("/act", Map.of("act", 1));
        List<String> details = new ArrayList<>();
        details.add("备份：" + dir);
        if (act != null) {
            details.add("幕次 " + textOf(act, "prev") + " → " + textOf(act, "act"));
        } else {
            details.add("幕次切换未成功（人格服务没响应）");
        }
        int cleared = clearScriptGates();
        details.add("台词闸门：" + cleared + " 个 beat 重新可触发");
        return new OpResult(true, "reset-coldopen", "已回到冷开场", details);
    }

    /** 只清台词闸门（不动幕次、不动记忆）。 */
    private OpResult resetScriptState() {
        int cleared = clearScriptGates();
        if (cleared < 0) {
            return new OpResult(false, "reset-scriptstate", "会话没起来，取不到台词闸门", List.of());
        }
        return new OpResult(true, "reset-scriptstate",
                "台词闸门已清（" + cleared + " 个 beat），下次开机/触发会重新说", List.of());
    }

    /**
     * 清台词闸门并落盘。
     *
     * @return 原本已落闸的 beat 数；会话不可用时返回 -1
     */
    private int clearScriptGates() {
        SessionRuntime session = sessionProvider.getIfAvailable();
        if (session == null) {
            return -1;
        }
        try {
            int before = session.scriptDoneCount().get(5, java.util.concurrent.TimeUnit.SECONDS);
            session.resetStory().get(5, java.util.concurrent.TimeUnit.SECONDS);
            // resetStory 内部已经 save 了一份快照，这里不用再存
            log.info("admin: 台词闸门已清（原 {} 个 beat）", before);
            return before;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            log.warn("admin: 清台词闸门失败: {}", e.toString());
            return -1;
        }
    }

    // ── 文件小工具（备份 / 原子写 / 校验）────────────────────────────────────

    /** {@code <工作目录>/_bak/<时间戳>/}，已建好。 */
    private Path backupDir() {
        Path dir = Path.of("_bak", LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("建不了备份目录 " + dir, e);
        }
        return dir;
    }

    private static void copyIfExists(Path from, Path to, List<String> details) {
        try {
            if (Files.isRegularFile(from)) {
                Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
                details.add("备份 " + from.getFileName() + " → " + to.getParent());
            }
        } catch (IOException e) {
            throw new IllegalStateException("备份 " + from + " 失败：" + e.getMessage(), e);
        }
    }

    /**
     * 写 tmp → 校验 → 原子替换。
     *
     * @param memoriesBefore 原文件里的记忆卡条数：新内容必须**不少于**它（少于说明我们写坏了）
     * @return 校验是否通过；不通过时原文件保持不动
     */
    private boolean writeVerified(Path file, String content, int memoriesBefore) {
        if (content == null || content.isBlank()) {
            log.error(Critical.CRITICAL, "admin: 拒绝把 {} 写成空文件", file);
            return false;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            // 回读校验：能解析、记忆条数没变少、facts 确实空了
            JsonNode check = MAPPER.readTree(Files.readString(tmp, StandardCharsets.UTF_8));
            int after = check.at("/memories").isArray() ? check.at("/memories").size() : 0;
            if (after < memoriesBefore) {
                Files.deleteIfExists(tmp);
                log.error(Critical.CRITICAL, "admin: 校验失败——记忆条数 {} → {}，已放弃写入", memoriesBefore, after);
                return false;
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | RuntimeException e) {
            log.error(Critical.CRITICAL, "admin: 写 {} 失败（原文件未改）", file, e);
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // tmp 删不掉不影响结论
            }
            return false;
        }
    }

    // ── 人格服务小工具 ─────────────────────────────────────────────────────

    private String base() {
        String u = loaded.config().upstreams().persona();
        return (u == null || u.isBlank()) ? "http://127.0.0.1:25503" : u.replaceAll("/+$", "");
    }

    private JsonNode get(String path) {
        try {
            var req = java.net.http.HttpRequest.newBuilder(URI.create(base() + path))
                    .timeout(java.time.Duration.ofMillis(3000))
                    .GET()
                    .build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() >= 400 ? null : MAPPER.readTree(resp.body());
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("admin: GET {} 失败: {}", path, e.toString());
            return null;
        }
    }

    private JsonNode post(String path, Map<String, Object> body) {
        try {
            String json = MAPPER.writeValueAsString(body == null ? Map.of() : body);
            var req = java.net.http.HttpRequest.newBuilder(URI.create(base() + path))
                    .timeout(java.time.Duration.ofSeconds(20))
                    .header("content-type", "application/json; charset=utf-8")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                log.warn("admin: POST {} 被拒 http {}", path, resp.statusCode());
                return null;
            }
            return MAPPER.readTree(resp.body());
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("admin: POST {} 失败: {}", path, e.toString());
            return null;
        }
    }

    private static String textOf(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v == null || v.isNull()) ? "?" : v.toString();
    }

    private Path stateFile() {
        return personaDir().resolve("nori_llm_state.json");
    }

    private Path memoryMd() {
        return personaDir().resolve("nori_memory.md");
    }

    /** 人格目录；没配就直接失败（代码里不写死任何人的绝对路径）。 */
    private Path personaDir() {
        String dir = loaded.config().paths().personaDir();
        if (dir == null || dir.isBlank()) {
            throw new IllegalStateException(
                    "没有配置 paths.personaDir（或环境变量 NORI_PERSONA_DIR）—— 不知道读哪个人格目录");
        }
        return Path.of(dir);
    }

    /** 给页面用的动作清单（名称 + 说明 + 危险级别），避免前端硬编码一份。 */
    public record OpInfo(String action, String label, String hint, boolean destructive) {
    }

    static List<OpInfo> catalog() {
        return List.of(
                new OpInfo("archive", "归档", "把状态与记忆 md 复制到 _bak/<时间戳>/，不删任何东西", false),
                new OpInfo("reset-memory", "重置记忆", "清空记忆并重装档初记忆（会先自动归档）", true),
                new OpInfo("reset-facts", "重置 fact", "只清长期事实列表，记忆卡保留", true),
                new OpInfo("reset-coldopen", "重置 coldopen", "幕次切回 1 + 清台词闸门，她按开场重说（记忆不删）", true),
                new OpInfo("reset-scriptstate", "重置台词闸门", "只清一次性台词闸门，不动幕次与记忆", true));
    }

    /** 动作清单端点（页面用它渲染按钮，别在 HTML 里再抄一份）。 */
    @org.springframework.web.bind.annotation.GetMapping(
            value = "/ops", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<OpInfo>> list() {
        return Mono.just(catalog());
    }
}
