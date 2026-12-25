package net.siniplise.noriosbackend.persona.llm;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.config.SecretRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI 兼容的 LLM 出口（DeepSeek）。
 *
 * <h2>它是 {@code n_llm.js:718-755 callLLM} 的 Java 移植</h2>
 * 逐条对齐的行为（改动任何一条都会让"人格手感"变）：
 * <ul>
 *   <li>{@code POST {base}/chat/completions}，body {@code {model, messages, temperature, max_tokens}}</li>
 *   <li>{@code reasoning_effort:"none"} 默认开 —— deepseek 系是 reasoning 模型，
 *       不吃掉思考链会多 ~1.5s 延迟</li>
 *   <li>{@code noThink:true} 是<b>硬关</b>，优先级高于全局开关（游戏热路径必须锁死）</li>
 *   <li>{@code json:true} ⇒ {@code response_format:{type:"json_object"}}</li>
 *   <li>返回只取 {@code choices[0].message.content} + {@code finish_reason} + {@code usage}</li>
 *   <li>超时默认 0 = 不设（聊天等长回复）；由调用点显式传值</li>
 * </ul>
 *
 * <h2>密钥</h2>
 * 顺序：{@code secrets.deepseekKeyEnv} 环境变量 → {@code <personaDir>/_local_key.txt}。
 * 后者是 Node 侧的既有约定（线上就是靠它跑的），内容是 trim 过的一行 key。
 * 只有配置了 {@code paths.personaDir} 才会去读文件 —— 默认空 ⇒ 不碰任何人的家目录。
 * 日志只打"来自哪里"，绝不回显值。
 */
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    static final String DEFAULT_MODEL = "deepseek-flash";
    static final String LOCAL_KEY_FILE = "_local_key.txt";

    /** 一次调用的参数。{@code model == null} 表示用客户端默认模型。 */
    public record Request(
            List<Map<String, Object>> messages,
            double temperature,
            int maxTokens,
            boolean json,
            boolean think,
            boolean noThink,
            long timeoutMs,
            String model) {

        public static Request chat(List<Map<String, Object>> messages) {
            return new Request(messages, 0.85, 900, false, false, false, 0, null);
        }

        public Request withJson(boolean on) {
            return new Request(messages, temperature, maxTokens, on, think, noThink, timeoutMs, model);
        }

        public Request withTimeout(long ms) {
            return new Request(messages, temperature, maxTokens, json, think, noThink, ms, model);
        }

        public Request withTemperature(double t) {
            return new Request(messages, t, maxTokens, json, think, noThink, timeoutMs, model);
        }
    }

    /** 上游返回：只要这三样，别的一律不往外递。 */
    public record Reply(String content, String finish, JsonNode usage) {
    }

    private final WebClient http;
    // 管理页 AI 配置热重载：这几项保存后会重新计算（reload），所以不能是 final
    private volatile String endpoint;
    private volatile String model;
    private volatile String apiKey;
    private volatile String keySource;
    private volatile String keyEnvName;
    private volatile String keyFilePath;
    private volatile int defaultTimeoutMs;

    /** 生产装配。 */
    public LlmClient(ConfigLoader.Loaded loaded) {
        this(loaded.config().llm(), loaded.config().secrets().deepseekKeyEnv(),
                System::getenv, loaded.config().paths().personaDir(),
                WebClient.builder().build());
    }

    /** 可注入版本（测试用）。 */
    public LlmClient(NoriConfig.Llm llm, String keyEnvName, Function<String, String> env,
                     String personaDir, WebClient http) {
        this.http = http;
        applyConfig(llm, keyEnvName, env, personaDir);
    }

    /**
     * 热重载（管理页保存 AI 配置后调用）：endpoint / model / 超时 / 密钥都按新配置重算。
     *
     * <p>密钥顺序不变：环境变量 → {@code personaDir/_local_key.txt}。密钥本体绝不进日志，
     * 只记来源；重载失败（例如 URL 非法）会抛异常，由调用方决定怎么报。
     */
    public synchronized void reload(NoriConfig.Llm llm, String keyEnvName, Function<String, String> env,
                                    String personaDir) {
        applyConfig(llm, keyEnvName, env, personaDir);
    }

    /**
     * 落配置（构造器与 {@link #reload} 共用）：private 不可覆盖，构造期调用不会让 {@code this} 逃逸。
     */
    private void applyConfig(NoriConfig.Llm llm, String keyEnvName, Function<String, String> env,
                             String personaDir) {
        this.model = blank(llm.model()) ? DEFAULT_MODEL : llm.model();
        this.defaultTimeoutMs = llm.timeoutMs() > 0 ? llm.timeoutMs() : 0;
        this.endpoint = completionsEndpoint(llm.baseUrl());
        this.keyEnvName = blank(keyEnvName) ? "DEEPSEEK_API_KEY" : keyEnvName;
        this.keyFilePath = keyFile(personaDir);

        String envKey = env.apply(this.keyEnvName);
        if (!blank(envKey)) {
            this.apiKey = envKey.trim();
            this.keySource = "env:" + this.keyEnvName;
        } else if (this.keyFilePath != null && Files.isReadable(Path.of(this.keyFilePath))) {
            String fileKey = readKeyFile(this.keyFilePath);
            this.apiKey = blank(fileKey) ? null : fileKey;
            this.keySource = apiKey == null ? "none" : "file:" + this.keyFilePath;
        } else {
            this.apiKey = null;
            this.keySource = "none";
        }
        log.info("persona-llm: endpoint={} model={} key={}", endpoint, model,
                "none".equals(keySource) ? "未配置" : keySource);
    }

    public boolean configured() {
        return apiKey != null;
    }

    /** 运维/健康端点用：**绝不回显 key**。 */
    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("endpoint", endpoint);
        out.put("model", model);
        out.put("keySource", keySource);
        out.put("configured", configured());
        return out;
    }

    /**
     * 真正发请求。失败一律 {@link Mono#error}，<b>不返回空</b> ——
     * 空回复会被上层当成"她这轮不想说话"，把部署错误伪装成角色行为。
     */
    public Mono<Reply> chat(Request req) {
        if (apiKey == null) {
            return Mono.error(LlmException.noKey(keyEnvName, keyFilePath));
        }
        String body = buildBody(req, model).toString();
        long timeout = req.timeoutMs() > 0 ? req.timeoutMs() : defaultTimeoutMs;

        Mono<Reply> call = http.post()
                .uri(endpoint)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(resp -> resp.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(text -> {
                            int status = resp.statusCode().value();
                            if (status < 200 || status >= 300) {
                                throw LlmException.upstream(status, text);
                            }
                            return parseReply(text);
                        }));

        return timeout > 0 ? call.timeout(Duration.ofMillis(timeout))
                .onErrorMap(java.util.concurrent.TimeoutException.class, e -> LlmException.timeout(timeout))
                : call;
    }

    /** 包可见：测试直接断言请求体形状，不必去偷 ClientRequest。 */
    static ObjectNode buildBody(Request req, String defaultModel) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", blank(req.model()) ? defaultModel : req.model());
        body.set("messages", MAPPER.valueToTree(req.messages()));
        body.put("temperature", req.temperature());
        body.put("max_tokens", req.maxTokens());
        boolean useThink = !req.noThink() && req.think();
        if (!useThink) {
            body.put("reasoning_effort", "none");
        }
        if (req.json()) {
            body.set("response_format", MAPPER.createObjectNode().put("type", "json_object"));
        }
        return body;
    }

    static Reply parseReply(String text) {
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (RuntimeException e) {
            throw LlmException.badBody("不是合法 JSON", text);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw LlmException.badBody("choices 为空", text);
        }
        JsonNode choice = choices.get(0);
        String content = choice.path("message").path("content").asString("");
        return new Reply(content, choice.path("finish_reason").asString(""), root.path("usage"));
    }

    /**
     * {@code https://api.deepseek.com} 与 {@code .../v1} 都要能通。
     * Node 侧的 {@code NORI_LLM_UP} 默认带 {@code /v1}，项目 JSON 默认不带 —— 统一在这里补。
     */
    static String completionsEndpoint(String baseUrl) {
        String base = blank(baseUrl) ? DEFAULT_BASE_URL : baseUrl.trim().replaceAll("/+$", "");
        if (!base.endsWith("/v1")) {
            base = base + "/v1";
        }
        return base + "/chat/completions";
    }

    private static String keyFile(String personaDir) {
        return blank(personaDir) ? null : Path.of(personaDir).resolve(LOCAL_KEY_FILE).toString();
    }

    private static String readKeyFile(String path) {
        try {
            return Files.readString(Path.of(path), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            log.warn("persona-llm: 读本地 key 文件失败 {}：{}", path, e.toString());
            return null;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** 给测试与诊断用：这台的 key 到底配没配。 */
    public static boolean keyPresent(Function<String, String> env, String envName) {
        return SecretRef.isPresent(env, envName);
    }
}
