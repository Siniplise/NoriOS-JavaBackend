package net.siniplise.noriosbackend.persona.web;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.siniplise.noriosbackend.chat.ChatGate;
import net.siniplise.noriosbackend.chat.ChatRequestView;
import net.siniplise.noriosbackend.contract.NoriPaths;
import net.siniplise.noriosbackend.persona.PersonaService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 人格对话的 HTTP 门面：{@code POST /v1/chat/completions}、{@code GET /v1/models}。
 * 响应体逐字段对齐 {@code n_llm.js:1561-1723}。
 *
 * <h2>为什么这里没有 {@code POST /flush}</h2>
 * 同一个端点已经由 {@code persona/web/PersonaStateController.java:374} 提供（返回体同样是
 * {@code {ok, memories}}，路径也已在 {@code HttpReverseProxy.PERSONA_PATHS} 里）。
 * 两个 {@code @RestController} 映射同一路径 = Spring 启动即 {@code Ambiguous mapping}，
 * 所以 {@code /flush} 只保留在那一边；{@link PersonaService#flush()} 仍由本服务暴露，
 * 需要挪回来时改一行映射即可。
 *
 * <h2>为什么这里是 {@code byte[]} 而不是 DTO</h2>
 * Node 侧对坏请求是<b>宽容</b>的：{@code JSON.parse(raw || '{}')} 失败就当地址里没有 body
 * （{@code msgs = []} ⇒ {@code userText = ''}）。用 {@code @RequestBody JsonNode} 的话，
 * 一个畸形 JSON 会在进入方法之前就被 WebFlux 解码器拒成 400 —— 玩家看到的是
 * 网络错误，而不是她的兜底气泡。所以自己 parse、失败退化成空对象。
 *
 * <h2>{@code stream} 为什么完全不特殊处理</h2>
 * {@code n_llm.js:1564-1723} 从不检查 {@code body.stream}：一律返回一次性 JSON
 * （没有 SSE、没有 {@code data:} 分帧）。这里照抄 —— 假流式（先回 JSON 再假装分块）
 * 只会让客户端更难处理，不如保持与 Node 字节级同样的形状。
 *
 * <h2>★ 旧转发控制器已退役</h2>
 * 曾经与它抢同一路径的旧转发控制器（转发到旧 Node 人格服务）已随旧服务一起删除；
 * 它的摸头/摸尾巴固定台词逻辑（{@code ChatGate}）已并入本类。现在 {@code /v1/*}
 * 只由这里应答，旧的回退开关也已退役（自答恒开）。
 */
@RestController
public class PersonaChatController {

    private static final Logger log = LoggerFactory.getLogger(PersonaChatController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Node 的伪模型条目（{@code n_llm.js:1561} 硬编码的第二条）。 */
    private static final String ALIAS_MODEL = "deepseek-v4-pro";

    private final PersonaService persona;

    /**
     * 摸头/摸尾巴的固定台词闸门。
     *
     * <p>它原本长在已退役的旧转发控制器里：命中就回固定台词、
     * 不花一次 LLM 调用。自答模式接管 {@code /v1/*} 后闸门并入了这里——
     * 玩家说"摸摸头"，她应该还是那句固定的，而不是让模型即兴发挥（WaitingTest H18）。</p>
     */
    private final ChatGate gate;

    @Autowired
    public PersonaChatController(PersonaService persona, ChatGate gate) {
        this.persona = persona;
        this.gate = gate;
    }

    /** 没有台词表时的退化构造（闸门永不命中，一轮对话照常走模型）。 */
    public PersonaChatController(PersonaService persona) {
        this(persona, null);
    }

    /** {@code GET /v1/models}：{@code {object:'list', data:[…]}}，顺序与 Node 一致。 */
    @GetMapping(path = NoriPaths.V1_MODELS)
    public Map<String, Object> models() {
        List<Map<String, Object>> data = new ArrayList<>(2);
        data.add(modelEntry(persona.modelName()));
        data.add(modelEntry(ALIAS_MODEL));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("object", "list");
        body.put("data", data);
        return body;
    }

    /**
     * {@code POST /v1/chat/completions}。
     *
     * <p>失败时与 Node 一样<b>回 200 + 兜底气泡</b>（{@code chatcmpl-nori-err}）：
     * 客户端只认 {@code choices[0].message.content}，回 5xx 会让游戏卡在“她不说话”。</p>
     *
     * <h2>为什么返回 {@link Mono} 且必须 {@code subscribeOn(boundedElastic)}</h2>
     * 这一轮会同步等 LLM（{@code LlmClient.chat(...).block()}，3000ms 级）。WebFlux 的
     * handler 默认跑在 Netty 事件循环线程上，在那里 {@code block()} 会直接抛
     * {@code IllegalStateException: block()/blockFirst()/blockLast() are blocking} ——
     * 不是慢，是<b>一定失败</b>。所以整个处理过程丢进 boundedElastic，
     * 与 {@code admin/AdminOpsController.java:95}、{@code speech/NoriTtsProxyController.java:229}
     * 的写法保持一致。
     */
    @PostMapping(path = NoriPaths.V1_CHAT_COMPLETIONS)
    public Mono<Map<String, Object>> chat(@RequestBody(required = false) byte[] rawBody) {
        byte[] copy = rawBody == null ? new byte[0] : rawBody.clone();
        return Mono.fromCallable(() -> handleChat(copy))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private Map<String, Object> handleChat(byte[] rawBody) {
        JsonNode body = parse(rawBody);

        // 摸头/摸尾巴：命中即回固定台词，不进模型（与转发控制器同一套规则）。
        var hit = gate == null ? java.util.Optional.<ChatGate.Hit>empty()
                : gate.match(ChatRequestView.parse(body));
        if (hit.isPresent()) {
            ChatGate.Hit h = hit.get();
            log.debug("chat: 固定回应 beat={} why={} lines={}", h.beatId(), h.why(), h.lines().size());
            return fixedReply(h);
        }

        String requestedModel = textOr(body, "model", persona.modelName());
        if (body.path("stream").asBoolean(false)) {
            log.debug("chat: stream=true 被忽略（Node 同款：一次性 JSON，无 SSE）");
        }
        try {
            PersonaService.ChatReply reply = persona.chat(body);
            long createdAt = reply.createdAtMs();
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("role", "assistant");
            message.put("content", reply.content());

            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("message", message);
            choice.put("finish_reason", "stop");

            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", 0);
            usage.put("completion_tokens", 0);
            usage.put("total_tokens", 0);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", "chatcmpl-nori-" + createdAt);
            out.put("object", "chat.completion");
            out.put("created", createdAt / 1000);
            out.put("model", reply.model());
            out.put("choices", List.of(choice));
            out.put("usage", usage);
            return out;
        } catch (PersonaService.PersonaChatException e) {
            log.warn("chat: 这一轮答不出来：{}", e.getMessage());
            return errorBody(requestedModel);
        } catch (RuntimeException e) {
            log.error("chat: 未预期的失败", e);
            return errorBody(requestedModel);
        }
    }

    /**
     * 固定台词回复：形状沿用已退役的旧转发控制器实现
     * （{@code chatcmpl-nori-fixed}、{@code model:"nori-fixed"}、content 带 emotion 前缀）。
     * 客户端契约没有变，前端不需要改。
     */
    static Map<String, Object> fixedReply(ChatGate.Hit hit) {
        StringBuilder content = new StringBuilder();
        if (hit.emotion() != null && !hit.emotion().isBlank()) {
            content.append("[emotion:").append(hit.emotion()).append("]\n");
        }
        content.append(String.join("\n", hit.lines()));

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content.toString());

        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", "stop");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", "chatcmpl-nori-fixed");
        out.put("object", "chat.completion");
        out.put("created", System.currentTimeMillis() / 1000);
        out.put("model", "nori-fixed");
        out.put("choices", List.of(choice));
        out.put("usage", Map.of());
        return out;
    }

    /** Node 的兜底气泡（{@code n_llm.js:1721-1722} 原文，别改字）。 */
    static Map<String, Object> errorBody(String model) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", "[emotion:neutral]\n唔……Nori这边刚刚卡了一下。\n你再说一遍好不好？");

        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", "stop");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", "chatcmpl-nori-err");
        out.put("object", "chat.completion");
        out.put("created", System.currentTimeMillis() / 1000);
        out.put("model", model);
        out.put("choices", List.of(choice));
        out.put("usage", Map.of());
        return out;
    }

    private static Map<String, Object> modelEntry(String id) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("object", "model");
        entry.put("owned_by", "nori");
        return entry;
    }

    /** 宽容解析：坏 JSON / 空 body 都当 {@code {}}（Node 的 {@code JSON.parse(raw || '{}')} 兜底）。 */
    public static JsonNode parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(new String(rawBody, StandardCharsets.UTF_8));
            return node == null || !node.isObject() ? MAPPER.createObjectNode() : node;
        } catch (RuntimeException e) {
            log.warn("chat: 请求体不是 JSON，按空对象处理：{}", e.toString());
            return MAPPER.createObjectNode();
        }
    }

    private static String textOr(JsonNode body, String field, String fallback) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString() || node.asString("").isBlank()) {
            return fallback;
        }
        return node.asString("").trim();
    }
}
