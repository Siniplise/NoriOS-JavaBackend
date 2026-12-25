package net.siniplise.noriosbackend.auth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.siniplise.noriosbackend.obs.logging.Critical;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 客户端自述通道：让**页面自己说**它现在长什么样。
 *
 * <h2>为什么需要它</h2>
 * 改那个「接入 AlephPro」页面靠的是 DOM 选择器，而这一层**服务端看不见**：
 * 我只能 curl 到 HTML 和 JS 产物，看不到"React 跑完之后页面上到底有几个按钮、文案是什么"。
 * 上一版就是在这里翻车的——选择器猜错，Google 按钮还在、验证码流程照走。
 *
 * <p>所以注入脚本会在启动/打补丁时 POST 一次「我看到了什么」，
 * 这里只做两件事：写日志 + 留最近 20 条给管理端看。**不参与任何业务判断**。
 *
 * <h2>为什么不做鉴权</h2>
 * 它只写诊断信息，且只在本机 4183 上暴露。给它加鉴权只会让"登录页都还没进去时"
 * 没法自证——那正是最需要它的时刻。
 */
@RestController
@RequestMapping("/api/auth/client-probe")
public class ClientProbeController {

    private static final Logger log = LoggerFactory.getLogger(ClientProbeController.class);

    /** 只留最近这些条（够了：一次刷新通常一两条）。 */
    private static final int KEEP = 20;

    private static final List<Map<String, Object>> RECENT =
            java.util.Collections.synchronizedList(new ArrayList<>());

    /** 页面报上来的东西；字段全可选（脚本可能只报一部分）。 */
    public record Probe(String stage, Boolean gateFound, Boolean gateVisible,
                        List<String> buttons, Boolean googleHidden, Boolean patched,
                        String buttonText, String url, String note) {
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> report(@RequestBody(required = false) Probe probe) {
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", java.time.Instant.now().toString());
            if (probe != null) {
                row.put("stage", probe.stage());
                row.put("gateFound", probe.gateFound());
                row.put("gateVisible", probe.gateVisible());
                row.put("buttons", probe.buttons());
                row.put("googleHidden", probe.googleHidden());
                row.put("patched", probe.patched());
                row.put("buttonText", probe.buttonText());
                row.put("url", probe.url());
                row.put("note", probe.note());
            }
            RECENT.add(row);
            while (RECENT.size() > KEEP) {
                RECENT.remove(0);
            }
            log.debug("auth: 页面自述 stage={} gate={}/{} buttons={} googleHidden={} patched={} btn=「{}」",
                    row.get("stage"), row.get("gateFound"), row.get("gateVisible"),
                    row.get("buttons"), row.get("googleHidden"), row.get("patched"),
                    row.get("buttonText"));
        } catch (RuntimeException e) {
            log.error(Critical.CRITICAL, "auth: 页面自述处理失败（不影响页面）", e);
        }
        return Mono.just(Map.of("ok", true));
    }

    /** 给排障看：最近一次页面自述。 */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<List<Map<String, Object>>> recent() {
        synchronized (RECENT) {
            return Mono.just(List.copyOf(RECENT));
        }
    }
}
