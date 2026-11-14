package net.siniplise.noriosbackend.gateway;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 剥掉本地 exe 在「分析芯片」报文里多带的字段。
 *
 * <h2>为什么要有这个类（违反"文本帧原样透传"的唯一例外）</h2>
 * {@link ArcadeWebSocketProxy} 的铁律是文本帧原样转发、不 parse 不 stringify。
 * 但这一条在这里必须破例，因为上游（本地 exe）和客户端对**同一个通道**的 schema
 * 不一致，而客户端是 `.strict()` 校验：
 *
 * <pre>
 * 客户端 console：
 *   [arcade/client] Invalid payload for event channel "manifold.chip.status.result":
 *   [{ "code": "unrecognized_keys", "keys": ["scanCount"], "path": [], "message": "Invalid input" }]
 * </pre>
 *
 * 后果不是"少显示一个字段"：监听器抛错 ⇒ 这次请求的 Promise **永不 resolve**
 * ⇒ 界面卡在「解压中」（2026-11-15 用户控制台实测，同一现象在旧 Node 版也踩过）。
 *
 * <h2>为什么是白名单而不是"删掉所有未知字段"</h2>
 * 只处理 3 个 chip 通道，其它一切原样透传。把"清洗"限制在一个可枚举的集合里，
 * 才不会在某天悄悄改掉局面报文从而引发更难查的问题。
 *
 * <h2>schema 依据</h2>
 * 来自旧 Node 版 {@code nori_proxy.js#sanitizeChip}（那边已经在真机上验证过）：
 * <pre>
 *   manifold.chip.status / .status.result / .status.changed:
 *       {capacity>0, heat>=0, coolEveryMs>0, nextCoolAtMs?>0, serverNowMs>0}
 *   manifold.chip.scan.result:
 *       {kind: 'readout'|'unsupported'|'fried', text}
 * </pre>
 */
final class ChipPayloadSanitizer {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 这几个通道走严格 schema，需要清掉多余键。 */
    private static final List<String> STATUS_CHANNELS =
            List.of("manifold.chip.status", "manifold.chip.status.result", "manifold.chip.status.changed");

    private static final String SCAN_RESULT = "manifold.chip.scan.result";

    private static final List<String> STATUS_KEYS =
            List.of("capacity", "heat", "coolEveryMs", "nextCoolAtMs", "serverNowMs");

    private static final List<String> SCAN_KINDS = List.of("readout", "unsupported", "fried");

    /** 便宜的预筛：绝大多数帧不含这个子串，直接跳过，不进 JSON 解析。 */
    private static final String NEEDLE = "manifold.chip.";

    private ChipPayloadSanitizer() {
    }

    /**
     * @return 需要改写时返回新 JSON；不需要（或解析失败）时返回 {@code null}，
     *         调用方据此继续用原来的字符串——**绝不因为清洗失败而丢帧**。
     */
    static String sanitize(String text) {
        if (text == null || text.length() < 32 || !text.contains(NEEDLE)) {
            return null;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (RuntimeException e) {
            return null;   // 不是我们该管的形状（二进制帧被当文本、半包等），原样放行
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        if (!"event".equals(text(root, "type"))) {
            return null;
        }
        String channel = text(root, "channel");
        if (channel == null) {
            return null;
        }
        boolean isStatus = STATUS_CHANNELS.contains(channel);
        boolean isScan = SCAN_RESULT.equals(channel);
        if (!isStatus && !isScan) {
            return null;
        }
        JsonNode payload = root.get("payload");
        if (payload == null || !payload.isObject()) {
            return null;
        }
        ObjectNode p = (ObjectNode) payload;
        boolean dirty = false;

        if (isStatus) {
            for (String key : p.propertyNames().toArray(String[]::new)) {
                if (!STATUS_KEYS.contains(key)) {
                    p.remove(key);
                    dirty = true;
                }
            }
            // 缺字段也要补：schema 要求 capacity>0 / coolEveryMs>0 / serverNowMs>0
            if (!(numberAtLeast(p, "capacity", 1))) {
                p.put("capacity", 5);
                dirty = true;
            }
            if (!numberAtLeast(p, "heat", 0)) {
                p.put("heat", 0);
                dirty = true;
            }
            if (!numberAtLeast(p, "coolEveryMs", 1)) {
                p.put("coolEveryMs", 300_000);
                dirty = true;
            }
            if (p.has("nextCoolAtMs") && !numberAtLeast(p, "nextCoolAtMs", 1)) {
                p.remove("nextCoolAtMs");
                dirty = true;
            }
            if (!numberAtLeast(p, "serverNowMs", 1)) {
                p.put("serverNowMs", System.currentTimeMillis());
                dirty = true;
            }
        } else {
            String kind = text(p, "kind");
            String safeKind = SCAN_KINDS.contains(kind) ? kind : "readout";
            for (String key : p.propertyNames().toArray(String[]::new)) {
                if (!"kind".equals(key) && !"text".equals(key)) {
                    p.remove(key);
                    dirty = true;
                }
            }
            if (!safeKind.equals(kind)) {
                p.put("kind", safeKind);
                dirty = true;
            }
            if (!p.path("text").isString()) {
                JsonNode t = p.get("text");
                p.put("text", t == null || t.isNull() ? "" : t.asString());
                dirty = true;
            }
        }

        if (!dirty) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(root);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean numberAtLeast(ObjectNode p, String field, double min) {
        JsonNode v = p.get(field);
        return v != null && v.isNumber() && v.asDouble() >= min;
    }

    private static String text(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return (v == null || v.isNull() || v.isContainer()) ? null : v.asString();
    }
}
