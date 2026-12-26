package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.config.ConfigLoader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 游戏内终端提示符的 user / hostname 配置。
 *
 * <p>存储位置是本机覆盖文件 {@code config/nori-backend.json} 的 {@code terminal} 段
 * （{@code {"terminal": {"user": "...", "hostname": "..."}}}）。该段不属于 NoriConfig 的强类型字段，
 * ConfigLoader 忽略未知字段，所以读写它不影响主配置加载；保存时同文件其余内容原样保留，
 * 并在覆盖前备份成 {@code <文件名>.before-admin-terminal-<yyyyMMdd_HHmmss>}。
 *
 * <ul>
 *   <li>{@code GET /api/terminal/config}：公开只读，终端模块拉取当前 user/hostname（无敏感信息）。</li>
 *   <li>{@code GET /api/admin/terminal/config}：管理页读取当前值 + 默认值。</li>
 *   <li>{@code POST /api/admin/terminal/config}：管理页保存（可只传其中一个字段），热生效（终端下次拉取即用新值）。</li>
 * </ul>
 */
@RestController
public class TerminalConfigController {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    /** user/hostname 允许的字符：字母数字开头，后续允许 . _ -，最长 64。 */
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    /** 系统取不到时的兜底值。 */
    static final String FALLBACK_USER = "nori";
    static final String FALLBACK_HOSTNAME = "norios";

    /** 终端身份：提示符里的 user@hostname。 */
    public record TerminalConfig(String user, String hostname) {}

    private final Path workingFile;
    private final Object lock = new Object();

    @Autowired
    public TerminalConfigController() {
        this(Path.of(ConfigLoader.WORKING_FILE));
    }

    /** 可注入版本（测试用：临时配置文件）。 */
    TerminalConfigController(Path workingFile) {
        this.workingFile = workingFile;
    }

    /** 公开只读：终端模块启动时拉取当前 user/hostname。 */
    @GetMapping("/api/terminal/config")
    public Mono<Map<String, Object>> publicView() {
        return Mono.fromCallable(() -> {
            synchronized (lock) {
                return body(read());
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 管理页读取：当前值 + 默认值。 */
    @GetMapping("/api/admin/terminal/config")
    public Mono<Map<String, Object>> adminView() {
        return Mono.fromCallable(() -> {
            synchronized (lock) {
                Map<String, Object> out = body(read());
                out.put("defaults", body(new TerminalConfig(defaultUser(), defaultHostname())));
                return out;
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** 管理页保存：可只传 user 或 hostname 之一；校验失败 400，I/O 失败 500。 */
    @PostMapping("/api/admin/terminal/config")
    public Mono<ResponseEntity<Map<String, Object>>> save(@RequestBody(required = false) JsonNode body) {
        return Mono.fromCallable(() -> doSave(body)).subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<Map<String, Object>> doSave(JsonNode body) {
        synchronized (lock) {
            List<String> errors = new ArrayList<>();
            String userIn = null;
            String hostnameIn = null;
            boolean hasUser = false;
            boolean hasHostname = false;
            if (body == null || !body.isObject()) {
                errors.add("请求体必须是 JSON 对象：{\"user\": \"...\", \"hostname\": \"...\"}");
            } else {
                hasUser = body.has("user");
                hasHostname = body.has("hostname");
                if (hasUser) {
                    userIn = rawText(body.get("user"));
                    validate("user", userIn, errors);
                }
                if (hasHostname) {
                    hostnameIn = rawText(body.get("hostname"));
                    validate("hostname", hostnameIn, errors);
                }
                if (!hasUser && !hasHostname) {
                    errors.add("至少提供 user 或 hostname 之一");
                }
            }
            if (!errors.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", false);
                out.put("errors", errors);
                return ResponseEntity.badRequest().body(out);
            }
            try {
                TerminalConfig current = read();
                TerminalConfig next = new TerminalConfig(
                        hasUser ? userIn : current.user(),
                        hasHostname ? hostnameIn : current.hostname());
                String backup = write(next);
                Map<String, Object> out = body(next);
                out.put("backup", backup);
                return ResponseEntity.ok(out);
            } catch (RuntimeException e) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", false);
                out.put("errors", List.of(rootMessage(e)));
                return ResponseEntity.internalServerError().body(out);
            }
        }
    }

    // ---------------------------------------------------------------- 读/写

    private TerminalConfig read() {
        ObjectNode root = readRoot();
        JsonNode section = root.get("terminal");
        String user = trimmedField(section, "user");
        String hostname = trimmedField(section, "hostname");
        return new TerminalConfig(
                user != null ? user : defaultUser(),
                hostname != null ? hostname : defaultHostname());
    }

    private String write(TerminalConfig config) {
        ObjectNode root = readRoot();
        ObjectNode section;
        JsonNode cur = root.get("terminal");
        if (cur instanceof ObjectNode on) {
            section = on;
        } else {
            section = MAPPER.createObjectNode();
            root.set("terminal", section);
        }
        section.put("user", config.user());
        section.put("hostname", config.hostname());
        String backup = backupExistingFile();
        writeAtomic(root);
        return backup;
    }

    private ObjectNode readRoot() {
        if (!Files.isRegularFile(workingFile)) return MAPPER.createObjectNode();
        try {
            String text = Files.readString(workingFile, StandardCharsets.UTF_8);
            if (text.isBlank()) return MAPPER.createObjectNode();
            JsonNode parsed = MAPPER.readTree(text);
            if (!(parsed instanceof ObjectNode on)) {
                throw new IllegalStateException(workingFile + " 顶层不是 JSON 对象，拒绝覆盖");
            }
            return on;
        } catch (IOException e) {
            throw new UncheckedIOException("读取 " + workingFile + " 失败", e);
        }
    }

    /** 覆盖前备份成同目录 {@code <文件名>.before-admin-terminal-<yyyyMMdd_HHmmss>}（同秒重名加序号）。 */
    private String backupExistingFile() {
        if (!Files.isRegularFile(workingFile)) return null;
        try {
            String base = workingFile.getFileName() + ".before-admin-terminal-" + STAMP.format(LocalDateTime.now());
            Path target = workingFile.resolveSibling(base);
            for (int i = 1; Files.exists(target); i++) {
                target = workingFile.resolveSibling(base + "-" + i);
            }
            Files.copy(workingFile, target, StandardCopyOption.REPLACE_EXISTING);
            return target.toAbsolutePath().toString();
        } catch (IOException e) {
            throw new UncheckedIOException("备份 " + workingFile + " 失败，已中止保存", e);
        }
    }

    private void writeAtomic(ObjectNode merged) {
        try {
            Path dir = workingFile.toAbsolutePath().getParent();
            if (dir != null) Files.createDirectories(dir);
            String text = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(merged) + "\n";
            Path tmp = workingFile.resolveSibling(workingFile.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, workingFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("写入 " + workingFile + " 失败", e);
        }
    }

    // ---------------------------------------------------------------- 辅助

    private static String rawText(JsonNode node) {
        return node != null && node.isString() ? node.asString().trim() : null;
    }

    private static void validate(String field, String value, List<String> errors) {
        if (value == null) {
            errors.add(field + " 必须是字符串");
            return;
        }
        if (value.isEmpty()) {
            errors.add(field + " 不能为空");
            return;
        }
        if (!SAFE_NAME.matcher(value).matches()) {
            errors.add(field + " 只能包含字母、数字与 . _ -，以字母或数字开头，最长 64 个字符");
        }
    }

    private static String trimmedField(JsonNode section, String field) {
        if (section == null || !section.isObject()) return null;
        JsonNode n = section.get(field);
        if (n == null || !n.isString()) return null;
        String s = n.asString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Map<String, Object> body(TerminalConfig c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("user", c.user());
        out.put("hostname", c.hostname());
        return out;
    }

    private static String defaultUser() {
        String u = System.getProperty("user.name");
        return u != null && !u.isBlank() ? u.trim() : FALLBACK_USER;
    }

    private static String defaultHostname() {
        try {
            String h = InetAddress.getLocalHost().getHostName();
            if (h != null && !h.isBlank()) return h.trim();
        } catch (IOException e) {
            // 取不到主机名时退回兜底
        }
        return FALLBACK_HOSTNAME;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }
}
