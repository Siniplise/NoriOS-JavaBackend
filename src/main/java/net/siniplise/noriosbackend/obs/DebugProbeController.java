package net.siniplise.noriosbackend.obs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.contract.NoriPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * {@code POST /nori-debug} —— 页面自述通道（"用户此刻看到什么"）。
 *
 * <h2>它从哪来</h2>
 * 前端 {@code nori-chat-fix.js} 里带了一个本地探针：**每当可见聊天气泡的文字变化**，
 * 就把一份紧凑快照 POST 到这里，好让反代日志能对上"用户看到的"和"实际发出的"。
 * 它不改任何状态。
 *
 * <h2>为什么必须实现</h2>
 * 反代把 {@link NoriPaths#DEBUG} 划成了自有端点，不实现就是 404：
 * 探针每次文字变化都会打一条失败请求，控制台噪音大，而且**这一路诊断信息就丢了**——
 * 排查"她说的和屏幕显示的不一样"时，它是唯一的证据来源。
 *
 * <h2>怎么记录</h2>
 * 只记前 800 字（快照可能很长），保留最近 10 条给 {@code GET} 看。
 * 用 INFO 而不是 DEBUG：这个探针的频率跟着聊天变化走，不会刷屏；
 * 而且它存在的意义就是"事后能翻到"。
 */
@RestController
public class DebugProbeController {

    private static final Logger log = LoggerFactory.getLogger(DebugProbeController.class);

    /** 单条快照最多记这么多字（超了截断，避免一条把日志撑爆）。 */
    private static final int MAX_CHARS = 800;

    /** 保留最近几条。 */
    private static final int KEEP = 10;

    private static final List<Map<String, Object>> RECENT =
            java.util.Collections.synchronizedList(new ArrayList<>());

    /**
     * 收一份快照。
     *
     * <p>用 {@code byte[]} 收再自己转字符串：这个探针的 body 结构不固定（它可能改格式），
     * 强类型反序列化会在前端一改字段时就 400，而这条链路"能收下并记下来"比"字段正确"更重要。
     */
    @PostMapping(value = NoriPaths.DEBUG, produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> report(@RequestBody(required = false) byte[] raw) {
        String text = raw == null ? "" : new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        String brief = text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) + "…" : text;

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", java.time.Instant.now().toString());
        row.put("chars", text.length());
        row.put("body", brief);
        RECENT.add(row);
        while (RECENT.size() > KEEP) {
            RECENT.remove(0);
        }
        log.debug("debug: 页面快照 {} 字 | {}", text.length(), brief.replace('\n', ' '));
        return Mono.just(Map.of("ok", true));
    }

    /** 最近几条（排障时直接 pull）。 */
    @GetMapping(value = NoriPaths.DEBUG, produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<Map<String, Object>>> recent() {
        synchronized (RECENT) {
            return Mono.just(List.copyOf(RECENT));
        }
    }
}
