package net.siniplise.noriosbackend.content;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 工件通道的数据源：按类型取原始工件 JSON，按 world 隔离，带容量上限。
 *
 * <h2>为什么单独一层</h2>
 * {@link WorldPack} 是「事实补偿表」——它只关心 {@code read_fact/download_fact}，
 * 工件本体被丢掉了。客户端（`manifold.artifacts.request/fetch`）要的是完整节点
 * {@code {id,type,data,surfacedAt?}}，所以在这一层把世界包里的原始工件重新索引一遍。
 *
 * <p>本类**不**做事实门控。官方的门控是「服务端只返回已 surface 的工件」，本地没有那条时间轴；
 * 客户端自己按 facts 过滤（`fr(fact)` / `hbe`），先把包里的东西完整给它，
 * 比教它「哪些还不该看见」更接近真实行为，也不会因为漏判把整封信藏掉。
 *
 * <h2>world 隔离</h2>
 * 一个世界一份 store（{@link #worldId()}）：多开/重开世界时工件列表不会串。
 * 世界包本身是只读的，所以共享同一份 {@link WorldPack} 是安全的。
 *
 * <h2>容量上限</h2>
 * 世界包可能被人塞进几万条工件（或指错文件），一次请求全序列化出去会把 WS 打爆。
 * 每个类型留前 {@code maxPerType} 条（按包里顺序，稳定可复现），超出的记 warn 并丢弃。
 */
public final class ArtifactStore {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 每个类型的默认容量。真实包最大的是 {@code browser_pages}=359，留足余量。 */
    public static final int DEFAULT_MAX_PER_TYPE = 1024;

    private final String worldId;
    private final Map<String, List<JsonNode>> byType;
    /** type → (lookup key → 工件)。key 认 id、data.url、包里的 key。 */
    private final Map<String, Map<String, JsonNode>> byKey;
    private final int maxPerType;

    private ArtifactStore(String worldId, Map<String, List<JsonNode>> byType,
                          Map<String, Map<String, JsonNode>> byKey, int maxPerType) {
        this.worldId = worldId;
        this.byType = byType;
        this.byKey = byKey;
        this.maxPerType = maxPerType;
    }

    /** 空 store：世界包没配/没读到时的合法降级（请求一律回 {@code ok:true, artifacts:[]}）。 */
    public static ArtifactStore empty(String worldId) {
        return new ArtifactStore(worldId, Map.of(), Map.of(), DEFAULT_MAX_PER_TYPE);
    }

    public static ArtifactStore from(WorldPack pack, String worldId) {
        return from(pack, worldId, DEFAULT_MAX_PER_TYPE);
    }

    /**
     * 从世界包建索引。
     *
     * @param maxPerType 每个类型最多保留多少条（≤0 表示不限制，仅测试/排障用）
     */
    public static ArtifactStore from(WorldPack pack, String worldId, int maxPerType) {
        if (pack == null) {
            return empty(worldId);
        }
        Map<String, List<JsonNode>> byType = new LinkedHashMap<>();
        Map<String, Map<String, JsonNode>> byKey = new LinkedHashMap<>();
        List<JsonNode> browserRaw = null;
        for (Map.Entry<String, List<JsonNode>> e : pack.artifactsByType().entrySet()) {
            String type = e.getKey();
            if ("browser_page".equals(type)) {
                browserRaw = e.getValue();
            }
            List<JsonNode> out = new ArrayList<>();
            Map<String, JsonNode> keys = new LinkedHashMap<>();
            for (JsonNode raw : e.getValue()) {
                if (maxPerType > 0 && out.size() >= maxPerType) {
                    break;
                }
                JsonNode artifact = exposed(raw);
                out.add(artifact);
                for (String key : lookupKeys(raw)) {
                    keys.putIfAbsent(key, artifact);
                }
            }
            byType.put(type, List.copyOf(out));
            byKey.put(type, Collections.unmodifiableMap(keys));
        }
        // 忆链（MemoraChain）动态页：包里只收了李翔那一张官方页，frank / mags 的
        // 历史快照链接点进去就 404 白屏（G20）。旧 Node 版按 pulse 用户页的帖子
        // 时间线现生成，这里补进 browser_page，查找键照常取 data.url。
        if (browserRaw != null) {
            List<JsonNode> extra = MemoryChainPages.build(browserRaw);
            if (!extra.isEmpty()) {
                List<JsonNode> out = new ArrayList<>(byType.getOrDefault("browser_page", List.of()));
                Map<String, JsonNode> keys = new LinkedHashMap<>(byKey.getOrDefault("browser_page", Map.of()));
                for (JsonNode raw : extra) {
                    if (maxPerType > 0 && out.size() >= maxPerType) {
                        break;
                    }
                    JsonNode artifact = exposed(raw);
                    out.add(artifact);
                    for (String key : lookupKeys(raw)) {
                        keys.putIfAbsent(key, artifact);
                    }
                }
                byType.put("browser_page", List.copyOf(out));
                byKey.put("browser_page", Collections.unmodifiableMap(keys));
            }
        }
        // 「核验」彩蛋页（用户 m08870）：领奖表单提交后跳的 /verify 与它落到的 B 站视频页
        // 世界包里都没有，这里补两张动态 browser_page（详见 EasterEggPages）。
        List<JsonNode> eggs = EasterEggPages.build();
        if (!eggs.isEmpty()) {
            List<JsonNode> out = new ArrayList<>(byType.getOrDefault("browser_page", List.of()));
            Map<String, JsonNode> keys = new LinkedHashMap<>(byKey.getOrDefault("browser_page", Map.of()));
            for (JsonNode raw : eggs) {
                if (maxPerType > 0 && out.size() >= maxPerType) {
                    break;
                }
                if (keys.containsKey(text(raw, "id"))) {
                    continue; // 世界包自己带了这条，不重复注入
                }
                JsonNode artifact = exposed(raw);
                out.add(artifact);
                for (String key : lookupKeys(raw)) {
                    keys.putIfAbsent(key, artifact);
                }
            }
            byType.put("browser_page", List.copyOf(out));
            byKey.put("browser_page", Collections.unmodifiableMap(keys));
        }
        // concord 后台 14 页（Q95，用户 m12564 卡片选 B 方案）：concord.login.submit 登录成功后
        // 跳的 /admin 与它下面的文章列表、12 篇文章，世界包里一张都没有。这里按离线存档的
        // 录像转录补上（详见 ConcordAdminPages）。
        List<JsonNode> concord = ConcordAdminPages.build();
        if (!concord.isEmpty()) {
            List<JsonNode> out = new ArrayList<>(byType.getOrDefault("browser_page", List.of()));
            Map<String, JsonNode> keys = new LinkedHashMap<>(byKey.getOrDefault("browser_page", Map.of()));
            for (JsonNode raw : concord) {
                if (maxPerType > 0 && out.size() >= maxPerType) {
                    break;
                }
                if (keys.containsKey(text(raw, "id"))) {
                    continue; // 世界包自己带了这条，不重复注入
                }
                JsonNode artifact = exposed(raw);
                out.add(artifact);
                for (String key : lookupKeys(raw)) {
                    keys.putIfAbsent(key, artifact);
                }
            }
            byType.put("browser_page", List.copyOf(out));
            byKey.put("browser_page", Collections.unmodifiableMap(keys));
        }
        // 下载目录的本地补文件（旧 Node injectVaultFiles）：世界包里没有「宇宙真相.txt」
        // 和弗图姆云共享的两份 PDF（G18：下载后文件列表看不到）。这里只补工件本体，
        // 可见性仍由 LocalArcadeWebSocket.visibleArtifact 的「下载」事实门控决定。
        List<JsonNode> vaultFiles = VaultFiles.build();
        if (!vaultFiles.isEmpty()) {
            List<JsonNode> out = new ArrayList<>(byType.getOrDefault("file", List.of()));
            Map<String, JsonNode> keys = new LinkedHashMap<>(byKey.getOrDefault("file", Map.of()));
            for (JsonNode raw : vaultFiles) {
                if (maxPerType > 0 && out.size() >= maxPerType) {
                    break;
                }
                if (keys.containsKey(text(raw, "id"))) {
                    continue; // 世界包自己带了这条，不重复注入
                }
                JsonNode artifact = exposed(raw);
                out.add(artifact);
                for (String key : lookupKeys(raw)) {
                    keys.putIfAbsent(key, artifact);
                }
            }
            byType.put("file", List.copyOf(out));
            byKey.put("file", Collections.unmodifiableMap(keys));
        }
        return new ArtifactStore(worldId, Collections.unmodifiableMap(byType),
                Collections.unmodifiableMap(byKey), maxPerType);
    }

    public String worldId() {
        return worldId;
    }

    public int maxPerType() {
        return maxPerType;
    }

    /** 该类型有多少条（截断后）。 */
    public int size(String type) {
        List<JsonNode> list = type == null ? null : byType.get(normalize(type));
        return list == null ? 0 : list.size();
    }

    /**
     * 类型列表；{@code where} 为空时返回该类型全部。
     *
     * <p>{@code where} 是前端 schema 里那个可选过滤（{@code Record<string, scalar|scalar[]>}）：
     * 每个键依次在工件节点顶层与 {@code data} 里找同名值；值相等（或落在数组里）即命中，
     * 多个键是**与**关系。找不到对应字段的工件不算命中。
     */
    public List<JsonNode> list(String type, JsonNode where) {
        List<JsonNode> all = byType.get(normalize(type));
        if (all == null) {
            return List.of();
        }
        if (where == null || !where.isObject() || where.isEmpty()) {
            return all;
        }
        List<JsonNode> hits = new ArrayList<>();
        for (JsonNode artifact : all) {
            if (matches(artifact, where)) {
                hits.add(artifact);
            }
        }
        return List.copyOf(hits);
    }

    /**
     * 按 lookup key 取单件。
     *
     * @return 命中返回工件；没有返回 {@code null}（调用方回 404）
     */
    public JsonNode fetch(String type, String lookupKey) {
        if (lookupKey == null) {
            return null;
        }
        Map<String, JsonNode> keys = byKey.get(normalize(type));
        if (keys == null) {
            return null;
        }
        JsonNode hit = lookupIn(keys, lookupKey);
        if (hit != null) {
            return hit;
        }
        // http ↔ https 互认：世界里的弗图姆云归档是 http 页，页内链接是相对路径，
        // 前端按当前 tab 的 http 地址解析；而包里 file 页只登记了 https 键。
        // 同一台主机、同一路径，换协议再找一次，否则点文件行就 404 白屏。
        String swapped = swapHttpScheme(lookupKey);
        if (swapped != null) {
            return lookupIn(keys, swapped);
        }
        return null;
    }

    /** 单键匹配：原样 → 小写 → 剥 query 各试一次。 */
    private static JsonNode lookupIn(Map<String, JsonNode> keys, String lookupKey) {
        JsonNode hit = keys.get(lookupKey);
        if (hit != null) {
            return hit;
        }
        // 大小写不敏感再试一次：URL 主机名大小写不该决定 404
        hit = keys.get(lookupKey.toLowerCase(Locale.ROOT));
        if (hit != null) {
            return hit;
        }
        // Doodle 搜索这类页面把 query 放在同一个 URL 上（`https://doodle.search/?q=xi`），
        // 页面数据只登记了不带 query 的地址；剥掉 query 再匹配一次，让页面脚本
        // 拿 `window.arcade.url` 自己读 q（官方就是这样渲染搜索结果的）。
        int q = lookupKey.indexOf('?');
        if (q > 0) {
            String base = lookupKey.substring(0, q);
            hit = keys.get(base);
            if (hit == null) {
                hit = keys.get(base.toLowerCase(Locale.ROOT));
            }
        }
        return hit;
    }

    /** http:// ↔ https:// 互换；不是 http(s) 地址返回 null。 */
    private static String swapHttpScheme(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) {
            return "http://" + url.substring("https://".length());
        }
        if (lower.startsWith("http://")) {
            return "https://" + url.substring("http://".length());
        }
        return null;
    }

    /** 端到端可见的类型（有内容的）。 */
    public List<String> types() {
        return List.copyOf(byType.keySet());
    }

    // ───────────────────────── 索引细节 ─────────────────────────

    /**
     * 一条工件的查找键：{@code id}、{@code data.url}、包里的 {@code _lookup}（= 浏览器页 key），
     * 以及 {@code data.key}。都做小写副本，供大小写不敏感兜底。
     */
    private static List<String> lookupKeys(JsonNode raw) {
        List<String> keys = new ArrayList<>(4);
        addKey(keys, text(raw, "id"));
        addKey(keys, text(raw, "_lookup"));
        // 世界包里每页的 aliases（完整 URL 列表），http/https 两种写法都登记
        JsonNode aliases = raw.get("_aliases");
        if (aliases != null && aliases.isArray()) {
            for (JsonNode alias : aliases) {
                if (alias != null && alias.isString()) {
                    addKey(keys, alias.asString());
                }
            }
        }
        JsonNode data = raw.get("data");
        if (data != null && data.isObject()) {
            addKey(keys, text(data, "url"));
            addKey(keys, text(data, "key"));
        }
        return keys;
    }

    private static void addKey(List<String> keys, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (!keys.contains(value)) {
            keys.add(value);
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (!keys.contains(lower)) {
            keys.add(lower);
        }
    }

    /** 去掉内部字段 {@code _lookup}，只留前端 schema 认的四个键。 */
    private static JsonNode exposed(JsonNode raw) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("id", text(raw, "id"));
        out.put("type", text(raw, "type"));
        JsonNode data = raw.get("data");
        out.set("data", data == null ? MAPPER.createObjectNode() : data);
        JsonNode surfacedAt = raw.get("surfacedAt");
        if (surfacedAt != null && surfacedAt.isNumber()) {
            out.set("surfacedAt", surfacedAt);
        }
        return out;
    }

    private static boolean matches(JsonNode artifact, JsonNode where) {
        JsonNode data = artifact.get("data");
        for (Map.Entry<String, JsonNode> e : where.properties()) {
            JsonNode wanted = e.getValue();
            JsonNode actual = artifact.get(e.getKey());
            if (actual == null && data != null && data.isObject()) {
                actual = data.get(e.getKey());
            }
            if (actual == null) {
                return false;
            }
            if (wanted.isArray()) {
                boolean any = false;
                for (JsonNode candidate : wanted.values()) {
                    if (sameValue(actual, candidate)) {
                        any = true;
                        break;
                    }
                }
                if (!any) {
                    return false;
                }
            } else if (!sameValue(actual, wanted)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameValue(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return a.asDouble() == b.asDouble();
        }
        return a.isValueNode() && b.isValueNode() && a.asString().equals(b.asString());
    }

    private static String normalize(String type) {
        return type == null ? "" : type.trim();
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : "";
    }
}
