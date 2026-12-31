package net.siniplise.noriosbackend.arcade;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * `persona/chip.json` 的只读投影：把一次「分析芯片」从键解析到一条**能上屏的读数**。
 *
 * <p>为什么需要它：转发模式下 `manifold.chip.scan.result` 的 `{kind,text}` 是 4174
 * 本地 exe 产出的；本地模式没有那个进程，于是文本没有来源。这里用补丁表里人工写好的
 * {@code display} / {@code display_stages} 顶上 —— 表里没写读数的条目就**没有**可上屏文本，
 * 调用方必须不接管，而不是编一句。
 *
 * <p>表形状（{@code _readme} 是给维护者看的，运行时不读）：
 * <pre>{@code
 * {"_readme": [...], "chip": {
 *   "nori:self": {"display": "检测到主控实例；核心完整", "mood": "happy",
 *                 "humanized_display": "…给 LLM 的转述，不上屏…"},
 *   "browser:browser.x": {"gate": {"when": ["virus.cleared"]},
 *                         "display_stages": [{"text": "首段"},
 *                                            {"when": ["cult.zip.downloaded"], "text": "推进后"}]}
 * }}
 * }</pre>
 *
 * <p>键规则：`appId + ':' + contentKey 去掉自身命名空间`（`page:` / `file:` / `vault:` /
 * `signal:` / `app:`），与 Node 版 `rest = ck.replace(/^[a-z][a-z0-9_]*:/, '')` 一致；
 * 键尾 `*` 是通配前缀，精确键优先（同 nori_proxy 的查表顺序）。
 */
public final class ChipCatalog {

    private static final Logger log = LoggerFactory.getLogger(ChipCatalog.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 命名空间前缀：小写字母开头的一小段 + 冒号。只去**自身**那一个（`app:terminal` → `terminal`）。 */
    private static final Pattern NS_PREFIX = Pattern.compile("^[a-z][a-z0-9_]*:");

    private static final ChipCatalog EMPTY = new ChipCatalog(Map.of(), null);

    /** 一条命中：{@code text} 是唯一会上屏的东西（前缀「【分析芯片】」由前端加）。 */
    public record Scan(String key, String text) {
    }

    /**
     * 一次查表命中（gate.when 已通过），但**不要求有读数**。
     *
     * <p>给芯片路由用：{@code fixed_chat} / {@code humanized_display} 的条目即使没有
     * {@code display}，Nori 也得照着补丁表说话；而官方读数这一路照旧只看 {@code readout}。
     * {@code readout} 为空串 = 没有可上屏的官方读数（调用方不接管读数，但可以让她说话）。
     */
    public record Hit(String key, JsonNode entry, String readout) {
    }

    private final Map<String, JsonNode> entries;
    /** 以 `*` 结尾的键，按前缀长度降序 —— 长前缀先匹配，避免 `preview:*` 抢走更具体的键。 */
    private final List<String> wildcards;
    private final Path source;

    private ChipCatalog(Map<String, JsonNode> entries, Path source) {
        this.entries = entries;
        this.source = source;
        List<String> wild = new ArrayList<>();
        for (String key : entries.keySet()) {
            if (key.endsWith("*")) {
                wild.add(key);
            }
        }
        wild.sort((a, b) -> Integer.compare(b.length(), a.length()));
        this.wildcards = List.copyOf(wild);
    }

    /** 空表：所有扫描都不接管（没配 `paths.personaDir` / 没有 chip.json 时的正常状态）。 */
    public static ChipCatalog empty() {
        return EMPTY;
    }

    /**
     * 读 `chip.json`。文件不存在、JSON 坏了、没有 `chip` 表 —— 一律退回空表并留一条 warn，
     * 不抛：芯片是可选玩法，不能让一个补丁表把 arcade 通道带崩。
     */
    public static ChipCatalog load(Path file) {
        if (file == null) {
            return EMPTY;
        }
        if (!Files.isRegularFile(file)) {
            log.warn("chip: 没有找到补丁表 {}（芯片扫描将一律不接管）", file);
            return EMPTY;
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readString(file));
            JsonNode chip = root == null ? null : root.get("chip");
            if (chip == null || !chip.isObject()) {
                log.warn("chip: {} 里没有 chip 表（顶层应为 {{_readme, chip}}），芯片扫描不接管", file);
                return EMPTY;
            }
            Map<String, JsonNode> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : chip.properties()) {
                map.put(e.getKey(), e.getValue());
            }
            log.info("chip: 补丁表已装载 {} 条（{}），其中带读数 {} 条",
                    map.size(), file, withReadout(map));
            return new ChipCatalog(Map.copyOf(map), file);
        } catch (Exception e) {
            log.warn("chip: 补丁表读取失败 {}：{}（芯片扫描不接管）", file, e.toString());
            return EMPTY;
        }
    }

    public int size() {
        return entries.size();
    }

    public Path source() {
        return source;
    }

    /**
     * 键推导：`appId + ':' + contentKey 去掉自身命名空间`。
     *
     * <p>例：`browser` + `page:browser.x` → `browser:browser.x`；`files` + `file:file.a`
     * → `files:file.a`；`terminal` + `app:terminal` → `terminal:terminal`；
     * `nori` + `nori:self` → `nori:self`（`nori:` 被剥掉，等号两边正好对得上）。
     */
    public static String key(String appId, String contentKey) {
        String ck = contentKey == null ? "" : contentKey.strip();
        String rest = NS_PREFIX.matcher(ck).replaceFirst("");
        String app = appId == null ? "" : appId.strip();
        return app.isEmpty() ? rest : app + ":" + rest;
    }

    /**
     * 按候选键查表并求值。
     *
     * @param candidates 主键在前，备用键（如浏览器 pageId 短键）在后
     * @param facts      当前会话事实（{@code gate.when} / 段落 {@code when} 用它判断阶段）
     * @return 命中且有可上屏读数的结果；{@code null} = 不接管（没这个键 / 阶段未到 / 只有骨架）
     */
    public Scan resolve(List<String> candidates, Set<String> facts) {
        Hit hit = hit(candidates, facts);
        if (hit == null || hit.readout().isEmpty()) {
            // 89 条里 87 条只有 _title/_note 骨架 —— 键存在但没有读数可给，同样不接管。
            return null;
        }
        return new Scan(hit.key(), hit.readout());
    }

    /**
     * 查表命中：精确键优先、gate.when 全满足即返回条目，**不要求有读数**。
     *
     * <p>与 {@link #resolve} 的区别只在"有没有可上屏读数"：{@code resolve} 是读数通道
     * （没有读数就不接管），{@code hit} 是补丁表通道（没有读数仍可能让她说
     * {@code fixed_chat} / {@code humanized_display}）。
     *
     * @return {@code null} = 没这个键 / 阶段未到（与 nori_proxy 的 chipGateOk 一致）
     */
    public Hit hit(List<String> candidates, Set<String> facts) {
        if (entries.isEmpty() || candidates == null || candidates.isEmpty()) {
            return null;
        }
        String hit = hitKey(candidates);
        if (hit == null) {
            return null;
        }
        JsonNode entry = entries.get(hit);
        if (entry == null || !entry.isObject()) {
            return null;
        }
        if (!gateOk(entry.get("gate"), facts)) {
            // gate.when 没全满足：整条不接管（等阶段推进）。
            return null;
        }
        return new Hit(hit, entry, displayFor(entry, facts));
    }

    /** 精确键优先，再按前缀长度降序走通配。 */
    private String hitKey(List<String> candidates) {
        for (String candidate : candidates) {
            if (candidate != null && entries.containsKey(candidate)) {
                return candidate;
            }
        }
        for (String wildcard : wildcards) {
            String prefix = wildcard.substring(0, wildcard.length() - 1);
            for (String candidate : candidates) {
                if (candidate != null && candidate.startsWith(prefix)) {
                    return wildcard;
                }
            }
        }
        return null;
    }

    /** `gate.when` 全满足才放行；没有 gate 等于恒放行（`gate.once` 本地无持久化，不实现）。 */
    private static boolean gateOk(JsonNode gate, Set<String> facts) {
        if (gate == null || !gate.isObject()) {
            return true;
        }
        return whenOk(gate.get("when"), facts);
    }

    private static boolean whenOk(JsonNode when, Set<String> facts) {
        if (when == null || !when.isArray()) {
            return true;
        }
        for (JsonNode fact : when) {
            String id = fact.asString("");
            if (!id.isEmpty() && (facts == null || !facts.contains(id))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 读数：`display_stages` 里**最后一个 when 满足的段**胜（没写 when 的段恒满足），
     * 没有阶段才退回静态 `display`。顺序即推进顺序，见 chip.json 的 `_readme`。
     */
    private static String displayFor(JsonNode entry, Set<String> facts) {
        String picked = "";
        JsonNode stages = entry.get("display_stages");
        if (stages != null && stages.isArray()) {
            for (JsonNode stage : stages) {
                if (!whenOk(stage.get("when"), facts)) {
                    continue;
                }
                String text = stage.path("text").asString("").strip();
                if (!text.isEmpty()) {
                    picked = text;
                }
            }
        }
        if (picked.isEmpty()) {
            picked = entry.path("display").asString("").strip();
        }
        return picked;
    }

    // ── 补丁表里的"她怎么说"（给芯片路由用；字段名与 chip.json / nori_proxy 一致） ──────

    /**
     * 固定台词：`fixed_chat` 优先，其次 `fixed`（老 Node：`entry.fixed_chat || entry.fixed`）。
     * 逐项 strip、去空 —— 空串不能上屏。字符串也接受（当成一条）。
     */
    public static List<String> fixedChat(JsonNode entry) {
        if (entry == null) {
            return List.of();
        }
        List<String> fixed = stringList(entry.get("fixed_chat"));
        if (!fixed.isEmpty()) {
            return fixed;
        }
        return stringList(entry.get("fixed"));
    }

    /** 逐句情绪：`mood` 是字符串就用它，是数组就按台词下标取；缺省 `neutral`。 */
    public static String mood(JsonNode entry, int index) {
        JsonNode mood = entry == null ? null : entry.get("mood");
        if (mood != null && mood.isArray()) {
            if (index >= 0 && index < mood.size()) {
                String s = mood.get(index).asString("").strip();
                if (!s.isEmpty()) {
                    return s;
                }
            }
            return "neutral";
        }
        String s = mood == null ? "" : mood.asString("").strip();
        return s.isEmpty() ? "neutral" : s;
    }

    /** 给 LLM 的转述（**不上屏**）：有它才走 /nori-chip 让 Nori 说一句。 */
    public static String humanizedDisplay(JsonNode entry) {
        return entry == null ? "" : entry.path("humanized_display").asString("").strip();
    }

    /** `memory.working`：芯片写记忆时的工作摘要（缺省由调用方拼「扫了《…》。」）。 */
    public static String workingMemory(JsonNode entry) {
        return entry == null ? "" : entry.path("memory").path("working").asString("").strip();
    }

    /** `gate.once`：同一张芯片卡只触发一次（本地只在内存里记，老 Node 的 CHIP_ONCE 同口径）。 */
    public static boolean gateOnce(JsonNode entry) {
        return entry != null && entry.path("gate").path("once").asBoolean(false);
    }

    /** `gate.once` 的去重键：`id`，否则固定台词首句前 24 字（与 nori_proxy 的 chipOnceKey 一致）。 */
    public static String onceKey(JsonNode entry) {
        String id = entry == null ? "" : entry.path("id").asString("").strip();
        if (!id.isEmpty()) {
            return id;
        }
        List<String> fixed = fixedChat(entry);
        if (!fixed.isEmpty()) {
            String first = fixed.get(0);
            return first.length() <= 24 ? first : first.substring(0, 24);
        }
        return "";
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String s = item.asString("").strip();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        } else {
            String s = node.asString("").strip();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private static int withReadout(Map<String, JsonNode> map) {
        int count = 0;
        for (JsonNode entry : map.values()) {
            if (!entry.path("display").asString("").isBlank()) {
                count++;
                continue;
            }
            JsonNode stages = entry.get("display_stages");
            if (stages != null && stages.isArray()) {
                for (JsonNode stage : stages) {
                    if (!stage.path("text").asString("").isBlank()) {
                        count++;
                        break;
                    }
                }
            }
        }
        return count;
    }
}
