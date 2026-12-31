package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.config.SecretRef;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * 管理页「AI 与语音」配置服务：读当前生效的 LLM/TTS 配置（密钥只报"是否已设"，不回显明文），
 * 校验保存请求后**深合并**写回本机覆盖文件 {@code config/nori-backend.json}（先备份），再交
 * {@link AdminAiConfigController} 把可热改的参数推给正在运行的客户端。
 *
 * <p>字段分两类：{@link #LIVE_FIELDS} 保存后立即生效；{@link #RESTART_FIELDS} 只写进配置文件，
 * 需要重启进程（并发闸门容量、供应商切换、语音桥地址、LLM 路由开关）。
 */
public final class AdminAiConfigService {

    /** 保存即热生效的字段（路径 = 配置文件里的 JSON 路径）。 */
    public static final List<String> LIVE_FIELDS = List.of(
            "llm.baseUrl",
            "llm.model",
            "llm.timeoutMs",
            "secrets.deepseekKeyEnv",
            "tts.provider",
            "tts.timeoutMs",
            "tts.gainPercent",
            "tts.inworld.baseUrl",
            "tts.inworld.model",
            "tts.inworld.voice",
            "tts.inworld.language",
            "tts.inworld.deliveryMode",
            "tts.inworld.speakingRate",
            "tts.inworld.temperature",
            "tts.inworld.keyEnv",
            "tts.bailian.baseUrl",
            "tts.bailian.workspace",
            "tts.bailian.model",
            "tts.bailian.voice",
            "tts.bailian.language",
            "tts.bailian.rate",
            "tts.bailian.pitch",
            "tts.bailian.volume",
            "tts.bailian.instruction",
            "tts.bailian.enableSsml",
            "tts.bailian.markdownFilter",
            "tts.bailian.keyEnv");

    /** 只写配置，重启进程后才生效的字段。 */
    public static final List<String> RESTART_FIELDS = List.of(
            "tts.parallel",
            "tts.gapMs",
            "tts.prefetch",
            "llm.routeEnabled");

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern URL = Pattern.compile("https?://\\S+");

    private final Path workingFile;
    private final Function<String, String> env;
    private final Function<Path, ConfigLoader.Loaded> loader;

    public AdminAiConfigService(Path workingFile, Function<String, String> env,
                                Function<Path, ConfigLoader.Loaded> loader) {
        this.workingFile = workingFile;
        this.env = env;
        this.loader = loader;
    }

    /** 保存结果：fresh = 重新加载后的生效配置；backup 为本次备份文件（首次创建时为 null）。 */
    public record SaveOutcome(ConfigLoader.Loaded effective,
                              List<String> saved,
                              List<String> liveApplied,
                              List<String> restartRequired,
                              List<String> overriddenByEnv,
                              List<String> ignored,
                              String backup) {
    }

    // ---------------------------------------------------------------- 读

    /** 管理页视图：当前生效值 + 密钥是否已设（只给布尔与变量名，绝不回显明文）。 */
    public Map<String, Object> snapshot(ConfigLoader.Loaded loaded) {
        NoriConfig c = loaded.config();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configFile", workingFile.toAbsolutePath().toString());
        out.put("configSource", loaded.source());

        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("baseUrl", c.llm().baseUrl());
        llm.put("model", c.llm().model());
        llm.put("timeoutMs", c.llm().timeoutMs());
        llm.put("routeEnabled", c.llm().routeEnabled());
        out.put("llm", llm);

        Map<String, Object> tts = new LinkedHashMap<>();
        tts.put("provider", c.tts().provider());
        tts.put("parallel", c.tts().parallel());
        tts.put("gapMs", c.tts().gapMs());
        tts.put("prefetch", c.tts().prefetch());
        tts.put("timeoutMs", c.tts().timeoutMs());
        tts.put("gainPercent", c.tts().gainPercent() <= 0 ? 100 : Math.min(c.tts().gainPercent(), 400));
        NoriConfig.Inworld iw = c.tts().inworld();
        Map<String, Object> inworld = new LinkedHashMap<>();
        inworld.put("baseUrl", iw.baseUrl());
        inworld.put("model", iw.model());
        inworld.put("voice", iw.voice());
        inworld.put("language", iw.language());
        inworld.put("deliveryMode", iw.deliveryMode());
        inworld.put("speakingRate", iw.speakingRate());
        inworld.put("temperature", iw.temperature());
        inworld.put("keyEnv", iw.keyEnv());
        tts.put("inworld", inworld);
        NoriConfig.Bailian bl = c.tts().bailian();
        Map<String, Object> bailian = new LinkedHashMap<>();
        bailian.put("baseUrl", bl.baseUrl());
        bailian.put("workspace", bl.workspace());
        bailian.put("model", bl.model());
        bailian.put("voice", bl.voice());
        bailian.put("language", bl.language());
        bailian.put("rate", bl.rate());
        bailian.put("pitch", bl.pitch());
        bailian.put("volume", bl.volume());
        bailian.put("instruction", bl.instruction());
        bailian.put("enableSsml", bl.enableSsml());
        bailian.put("markdownFilter", bl.markdownFilter());
        bailian.put("keyEnv", bl.keyEnv());
        tts.put("bailian", bailian);
        out.put("tts", tts);

        Map<String, Object> keys = new LinkedHashMap<>();
        Map<String, Object> deepseek = new LinkedHashMap<>();
        deepseek.put("env", c.secrets().deepseekKeyEnv());
        deepseek.put("present", SecretRef.isPresent(env, c.secrets().deepseekKeyEnv()));
        keys.put("deepseek", deepseek);
        Map<String, Object> inworldKey = new LinkedHashMap<>();
        inworldKey.put("env", iw.keyEnv());
        inworldKey.put("present", SecretRef.isPresent(env, iw.keyEnv()));
        keys.put("inworld", inworldKey);
        Map<String, Object> bailianKey = new LinkedHashMap<>();
        bailianKey.put("env", bl.keyEnv());
        bailianKey.put("present", SecretRef.isPresent(env, bl.keyEnv()));
        keys.put("bailian", bailianKey);
        out.put("keys", keys);

        out.put("liveFields", LIVE_FIELDS);
        out.put("restartFields", RESTART_FIELDS);
        return out;
    }

    // ---------------------------------------------------------------- 写

    /**
     * 校验并保存。body 只需带要改的字段，例如
     * {@code {"llm":{"model":"deepseek-chat"},"tts":{"voice":"Xinyi","speakingRate":0.95}}}；
     * 其它字段与文件里已有的未知键原样保留。请求里的未知键不报错，只在返回的 ignored 里点名。
     */
    public SaveOutcome save(JsonNode body, ConfigLoader.Loaded current) {
        if (body == null || !body.isObject()) {
            throw new InvalidAiConfigException(List.of("请求体必须是 JSON 对象"));
        }
        ObjectNode file = readWorkingFile();
        ObjectNode merged = file.deepCopy();
        List<String> errors = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        Map<String, String> written = new LinkedHashMap<>();

        for (String section : List.of("llm", "tts", "secrets")) {
            JsonNode secNode = body.get(section);
            if (secNode == null || secNode.isNull()) continue;
            if (!secNode.isObject()) {
                errors.add(section + " 必须是对象");
                continue;
            }
            collectFields(section, "", secNode, merged, written, ignored, errors);
        }
        if (!errors.isEmpty()) throw new InvalidAiConfigException(errors);

        String backupName = backupExistingFile();
        writeAtomic(merged);

        ConfigLoader.Loaded fresh;
        try {
            fresh = loader.apply(workingFile);
        } catch (RuntimeException e) {
            throw new IllegalStateException("配置已写入 " + workingFile
                    + "（备份 " + backupName + "），但重新加载失败：" + e.getMessage(), e);
        }

        List<String> saved = new ArrayList<>(written.keySet());
        List<String> liveApplied = saved.stream().filter(LIVE_FIELDS::contains).toList();
        List<String> restartRequired = saved.stream().filter(RESTART_FIELDS::contains).toList();
        List<String> overridden = new ArrayList<>();
        for (Map.Entry<String, String> w : written.entrySet()) {
            String effective = effectiveValue(fresh, w.getKey());
            if (effective != null && !sameValue(w.getKey(), effective, w.getValue())) {
                overridden.add(w.getKey());
            }
        }
        return new SaveOutcome(fresh, saved, liveApplied, restartRequired, overridden, ignored, backupName);
    }

    /**
     * 把一层 JSON 对象的字段收进 merged：已知路径（LIVE/RESTART）校验后写回；
     * {@code tts.inworld} / {@code tts.bailian} 这类前缀下还有已知字段的对象继续往里递归；
     * 其它键只进 ignored，不报错。
     */
    private void collectFields(String section, String prefix, JsonNode node, ObjectNode merged,
                               Map<String, String> written, List<String> ignored, List<String> errors) {
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String key = e.getKey();
            String path = prefix.isEmpty() ? section + "." + key : section + "." + prefix + "." + key;
            if (LIVE_FIELDS.contains(path) || RESTART_FIELDS.contains(path)) {
                JsonNode normalized = validateAndNormalize(path, e.getValue(), errors);
                if (normalized == null) continue;
                putDeep(merged, path.split("\\."), normalized);
                written.put(path, normalized.asString(""));
                continue;
            }
            if (e.getValue() != null && e.getValue().isObject()
                    && LIVE_FIELDS.stream().anyMatch(f -> f.startsWith(path + "."))) {
                collectFields(section, prefix.isEmpty() ? key : prefix + "." + key,
                        e.getValue(), merged, written, ignored, errors);
                continue;
            }
            ignored.add(path);
        }
    }

    // ---------------------------------------------------------------- 校验

    private JsonNode validateAndNormalize(String path, JsonNode v, List<String> errors) {
        if (v == null || v.isNull()) {
            errors.add(path + " 不能为空");
            return null;
        }
        switch (path) {
            case "llm.model", "tts.inworld.model", "tts.inworld.voice", "tts.inworld.language" -> {
                return stringIn(path, v, 500, false, errors);
            }
            case "tts.bailian.workspace", "tts.bailian.model", "tts.bailian.voice",
                 "tts.bailian.language", "tts.bailian.instruction" -> {
                return stringIn(path, v, 500, true, errors);
            }
            case "llm.baseUrl", "tts.inworld.baseUrl", "tts.bailian.baseUrl" -> {
                if (!v.isString()) {
                    errors.add(path + " 必须是字符串");
                    return null;
                }
                String s = v.asString().trim();
                if (!s.isEmpty() && !URL.matcher(s).matches()) {
                    errors.add(path + " 必须是 http(s) 地址或留空");
                    return null;
                }
                return StringNode.valueOf(s);
            }
            case "secrets.deepseekKeyEnv", "tts.inworld.keyEnv", "tts.bailian.keyEnv" -> {
                if (!v.isString() || !ENV_NAME.matcher(v.asString().trim()).matches()) {
                    errors.add(path + " 必须是环境变量名（字母/数字/下划线，不能以数字开头）");
                    return null;
                }
                return StringNode.valueOf(v.asString().trim());
            }
            case "llm.timeoutMs" -> {
                Integer n = intIn(path, v, 1_000, 600_000, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.timeoutMs" -> {
                Integer n = intIn(path, v, 1_000, 120_000, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.gainPercent" -> {
                Integer n = intIn(path, v, 1, 400, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.parallel" -> {
                Integer n = intIn(path, v, 1, 8, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.gapMs" -> {
                Integer n = intIn(path, v, 0, 5_000, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.bailian.volume" -> {
                Integer n = intIn(path, v, 0, 100, errors);
                return n == null ? null : IntNode.valueOf(n);
            }
            case "tts.inworld.speakingRate" -> {
                Double d = doubleIn(path, v, 0.5, 1.5, errors);
                return d == null ? null : DoubleNode.valueOf(d);
            }
            case "tts.inworld.temperature" -> {
                Double d = doubleIn(path, v, 0.0, 2.0, errors);
                return d == null ? null : DoubleNode.valueOf(d);
            }
            case "tts.bailian.rate", "tts.bailian.pitch" -> {
                Double d = doubleIn(path, v, 0.5, 2.0, errors);
                return d == null ? null : DoubleNode.valueOf(d);
            }
            case "tts.prefetch", "llm.routeEnabled", "tts.bailian.enableSsml",
                 "tts.bailian.markdownFilter" -> {
                Boolean b = boolOf(v);
                if (b == null) {
                    errors.add(path + " 必须是 true/false");
                    return null;
                }
                return BooleanNode.valueOf(b);
            }
            case "tts.provider" -> {
                String s = v.isString() ? v.asString().trim().toLowerCase(Locale.ROOT) : "";
                if (!s.equals("inworld") && !s.equals("bailian")) {
                    errors.add(path + " 只能是 inworld 或 bailian");
                    return null;
                }
                return StringNode.valueOf(s);
            }
            case "tts.inworld.deliveryMode" -> {
                String s = v.isString() ? v.asString().trim().toUpperCase(Locale.ROOT) : "";
                if (!s.equals("STABLE") && !s.equals("BALANCED") && !s.equals("CREATIVE")) {
                    errors.add(path + " 只能是 STABLE / BALANCED / CREATIVE");
                    return null;
                }
                return StringNode.valueOf(s);
            }
            default -> {
                errors.add(path + " 不是可配置字段");
                return null;
            }
        }
    }

    private static StringNode stringIn(String path, JsonNode v, int maxLen, boolean allowBlank,
                                       List<String> errors) {
        if (!v.isString()) {
            errors.add(path + " 必须是字符串");
            return null;
        }
        String s = v.asString().trim();
        if (s.isEmpty() && !allowBlank) {
            errors.add(path + " 不能为空");
            return null;
        }
        if (s.length() > maxLen) {
            errors.add(path + " 不能超过 " + maxLen + " 个字符");
            return null;
        }
        return StringNode.valueOf(s);
    }

    private static Integer intIn(String path, JsonNode v, int min, int max, List<String> errors) {
        Integer n = intOf(v);
        if (n == null) {
            errors.add(path + " 必须是整数");
            return null;
        }
        if (n < min || n > max) {
            errors.add(path + " 必须在 " + min + "–" + max + " 之间");
            return null;
        }
        return n;
    }

    private static Double doubleIn(String path, JsonNode v, double min, double max, List<String> errors) {
        Double d = doubleOf(v);
        if (d == null) {
            errors.add(path + " 必须是数字");
            return null;
        }
        if (d < min || d > max) {
            errors.add(path + " 必须在 " + min + "–" + max + " 之间");
            return null;
        }
        return d;
    }

    private static Integer intOf(JsonNode v) {
        if (v.isNumber()) return v.asInt();
        if (v.isString()) {
            try {
                return Integer.parseInt(v.asString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static Double doubleOf(JsonNode v) {
        if (v.isNumber()) return v.asDouble();
        if (v.isString()) {
            try {
                return Double.parseDouble(v.asString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static Boolean boolOf(JsonNode v) {
        if (v.isBoolean()) return v.asBoolean();
        if (v.isString()) {
            String s = v.asString().trim().toLowerCase(Locale.ROOT);
            if (s.equals("true") || s.equals("on") || s.equals("1")) return true;
            if (s.equals("false") || s.equals("off") || s.equals("0")) return false;
        }
        return null;
    }

    // ---------------------------------------------------------------- 生效值比对

    /** 从重新加载后的配置里读某个字段的实际生效值（去掉环境变量覆盖的歧义用）。 */
    private static String effectiveValue(ConfigLoader.Loaded loaded, String path) {
        NoriConfig c = loaded.config();
        NoriConfig.Inworld iw = c.tts().inworld();
        NoriConfig.Bailian bl = c.tts().bailian();
        return switch (path) {
            case "llm.baseUrl" -> c.llm().baseUrl();
            case "llm.model" -> c.llm().model();
            case "llm.timeoutMs" -> String.valueOf(c.llm().timeoutMs());
            case "llm.routeEnabled" -> String.valueOf(c.llm().routeEnabled());
            case "secrets.deepseekKeyEnv" -> c.secrets().deepseekKeyEnv();
            case "tts.provider" -> c.tts().provider();
            case "tts.timeoutMs" -> String.valueOf(c.tts().timeoutMs());
            case "tts.gainPercent" -> String.valueOf(c.tts().gainPercent() <= 0 ? 100 : c.tts().gainPercent());
            case "tts.parallel" -> String.valueOf(c.tts().parallel());
            case "tts.gapMs" -> String.valueOf(c.tts().gapMs());
            case "tts.prefetch" -> String.valueOf(c.tts().prefetch());
            case "tts.inworld.baseUrl" -> iw.baseUrl();
            case "tts.inworld.model" -> iw.model();
            case "tts.inworld.voice" -> iw.voice();
            case "tts.inworld.language" -> iw.language();
            case "tts.inworld.deliveryMode" -> iw.deliveryMode();
            case "tts.inworld.speakingRate" -> String.valueOf(iw.speakingRate());
            case "tts.inworld.temperature" -> String.valueOf(iw.temperature());
            case "tts.inworld.keyEnv" -> iw.keyEnv();
            case "tts.bailian.baseUrl" -> bl.baseUrl();
            case "tts.bailian.workspace" -> bl.workspace();
            case "tts.bailian.model" -> bl.model();
            case "tts.bailian.voice" -> bl.voice();
            case "tts.bailian.language" -> bl.language();
            case "tts.bailian.rate" -> String.valueOf(bl.rate());
            case "tts.bailian.pitch" -> String.valueOf(bl.pitch());
            case "tts.bailian.volume" -> String.valueOf(bl.volume());
            case "tts.bailian.instruction" -> bl.instruction();
            case "tts.bailian.enableSsml" -> String.valueOf(bl.enableSsml());
            case "tts.bailian.markdownFilter" -> String.valueOf(bl.markdownFilter());
            case "tts.bailian.keyEnv" -> bl.keyEnv();
            default -> null;
        };
    }

    private static boolean sameValue(String path, String a, String b) {
        String x = a == null ? "" : a.trim();
        String y = b == null ? "" : b.trim();
        if (path.endsWith("BaseUrl") || path.endsWith("baseUrl")) {
            x = x.replaceAll("/+$", "");
            y = y.replaceAll("/+$", "");
        }
        return x.equals(y);
    }

    // ---------------------------------------------------------------- 文件读写

    private ObjectNode readWorkingFile() {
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

    /** 覆盖前先备份成同目录 {@code <文件名>.before-admin-ai-<yyyyMMdd_HHmmss>}（同秒重名加序号）。 */
    private String backupExistingFile() {
        if (!Files.isRegularFile(workingFile)) return null;
        try {
            String base = workingFile.getFileName() + ".before-admin-ai-" + STAMP.format(LocalDateTime.now());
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

    private static void putDeep(ObjectNode root, String[] path, JsonNode value) {
        ObjectNode cur = root;
        for (int i = 0; i < path.length - 1; i++) {
            JsonNode next = cur.get(path[i]);
            ObjectNode obj;
            if (next instanceof ObjectNode on) {
                obj = on;
            } else {
                obj = MAPPER.createObjectNode();
                cur.set(path[i], obj);
            }
            cur = obj;
        }
        cur.set(path[path.length - 1], value);
    }
}
