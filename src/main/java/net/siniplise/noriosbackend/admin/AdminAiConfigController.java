package net.siniplise.noriosbackend.admin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.persona.PersonaService;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.tts.HttpTtsClient;
import net.siniplise.noriosbackend.tts.InworldTtsClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/**
 * 管理页「AI 与语音」配置接口：看当前生效配置 / 保存并热重载 / 测试 LLM 连接 / 试听 TTS。
 *
 * <p>所有端点都在 {@code /api/admin/**} 下，由 {@link AdminAuthFilter} 统一挡在管理口令之后；
 * 密钥（明文）永远不出现在响应里，只报"是否已设"和密钥来源。
 */
@RestController
@RequestMapping("/api/admin/ai")
public class AdminAiConfigController {

    private final Supplier<LlmClient> llm;
    private final Supplier<InworldTtsClient> inworld;
    private final Supplier<HttpTtsClient> httpTts;
    private final Supplier<PersonaService> personaService;
    private final Function<String, String> env;
    private final AdminAiConfigService service;
    private final Object lock = new Object();
    /** 最近一次保存后重新加载的生效配置；保存后替换，GET 用它渲染页面。 */
    private volatile ConfigLoader.Loaded loaded;

    @Autowired
    public AdminAiConfigController(ObjectProvider<ConfigLoader.Loaded> loadedProvider,
                                   ObjectProvider<LlmClient> llmProvider,
                                   ObjectProvider<InworldTtsClient> inworldProvider,
                                   ObjectProvider<HttpTtsClient> httpTtsProvider,
                                   ObjectProvider<PersonaService> personaProvider) {
        this(loadedProvider.getIfAvailable(ConfigLoader::load),
                llmProvider::getIfAvailable,
                inworldProvider::getIfAvailable,
                httpTtsProvider::getIfAvailable,
                personaProvider::getIfAvailable,
                Path.of(ConfigLoader.WORKING_FILE),
                System::getenv);
    }

    /** 可注入版本（测试用：直接给 Loaded、假 env、临时配置文件路径）。 */
    AdminAiConfigController(ConfigLoader.Loaded initial,
                            Supplier<LlmClient> llm,
                            Supplier<InworldTtsClient> inworld,
                            Supplier<HttpTtsClient> httpTts,
                            Supplier<PersonaService> personaService,
                            Path workingFile,
                            Function<String, String> env) {
        this.loaded = initial;
        this.llm = llm;
        this.inworld = inworld;
        this.httpTts = httpTts;
        this.personaService = personaService;
        this.env = env;
        this.service = new AdminAiConfigService(workingFile, env, p -> ConfigLoader.load(p, env));
    }

    /** 当前热生效的配置（保存后已被替换）；给健康探测等旁路读用，别自己再读文件。 */
    public ConfigLoader.Loaded currentConfig() {
        return loaded;
    }

    @GetMapping
    public Mono<Map<String, Object>> get() {
        return Mono.just(view(loaded));
    }

    @PostMapping
    public Mono<ResponseEntity<Map<String, Object>>> save(@RequestBody(required = false) JsonNode body) {
        return Mono.fromCallable(() -> doSave(body)).subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<Map<String, Object>> doSave(JsonNode body) {
        synchronized (lock) {
            Map<String, Object> out = new LinkedHashMap<>();
            AdminAiConfigService.SaveOutcome result;
            try {
                result = service.save(body, loaded);
            } catch (InvalidAiConfigException e) {
                out.put("ok", false);
                out.put("errors", e.errors());
                return ResponseEntity.badRequest().body(out);
            } catch (RuntimeException e) {
                out.put("ok", false);
                out.put("errors", List.of(rootMessage(e)));
                return ResponseEntity.status(500).body(out);
            }
            List<String> reloadErrors = new ArrayList<>();
            applyLive(result.effective(), reloadErrors);
            loaded = result.effective();

            out.put("ok", reloadErrors.isEmpty());
            out.put("saved", result.saved());
            out.put("liveApplied", result.liveApplied());
            out.put("restartRequired", result.restartRequired());
            out.put("overriddenByEnv", result.overriddenByEnv());
            out.put("ignored", result.ignored());
            out.put("backup", result.backup());
            out.put("reloadErrors", reloadErrors);
            out.put("effective", view(result.effective()));
            return ResponseEntity.ok(out);
        }
    }

    /** 把保存后的生效配置推给正在运行的客户端；单个目标失败不拖垮其它目标，错误原样返回。 */
    private void applyLive(ConfigLoader.Loaded fresh, List<String> errors) {
        LlmClient c = safe(llm);
        if (c != null) {
            try {
                c.reload(fresh.config().llm(), fresh.config().secrets().deepseekKeyEnv(),
                        env, fresh.config().paths().personaDir());
            } catch (RuntimeException e) {
                errors.add("LLM 客户端热重载失败：" + rootMessage(e));
            }
        }
        InworldTtsClient iw = safe(inworld);
        if (iw != null) {
            try {
                iw.reload(fresh.config().tts(), fresh.config().secrets().inworldKeyEnv());
            } catch (RuntimeException e) {
                errors.add("Inworld TTS 客户端热重载失败：" + rootMessage(e));
            }
        }
        HttpTtsClient ht = safe(httpTts);
        if (ht != null) {
            try {
                ht.reload(fresh.config().upstreams().tts(), fresh.config().tts().voice());
            } catch (RuntimeException e) {
                errors.add("外部桥 TTS 客户端热重载失败：" + rootMessage(e));
            }
        }
        PersonaService ps = safe(personaService);
        if (ps != null) {
            try {
                ps.reloadModelName(fresh.config().llm().model());
            } catch (RuntimeException e) {
                errors.add("人格服务模型名同步失败：" + rootMessage(e));
            }
        }
    }

    /** 测试 LLM：发一条极短的真实请求，验证端点 + 密钥 + 模型名是否可用。 */
    @PostMapping("/test-llm")
    public Mono<Map<String, Object>> testLlm(@RequestBody(required = false) JsonNode body) {
        Map<String, Object> out = new LinkedHashMap<>();
        LlmClient c = safe(llm);
        if (c == null) {
            out.put("ok", false);
            out.put("error", "LlmClient 未装配");
            return Mono.just(out);
        }
        if (!c.configured()) {
            Object ks = c.diagnostics().get("keySource");
            out.put("ok", false);
            out.put("error", "LLM 密钥未配置：请在环境变量设置 " + loaded.config().secrets().deepseekKeyEnv()
                    + "，或在 personaDir 下放 _local_key.txt（当前来源：" + ks + "）");
            return Mono.just(out);
        }
        String prompt = body != null && body.path("prompt").isString() && !body.path("prompt").asString().isBlank()
                ? body.path("prompt").asString() : "请只回复两个字：正常";
        long t0 = System.currentTimeMillis();
        LlmClient.Request req = new LlmClient.Request(
                List.of(Map.of("role", "user", "content", prompt)),
                0.1, 16, false, false, false, 15_000, null);
        return c.chat(req)
                .map(reply -> {
                    out.put("ok", true);
                    out.put("content", reply.content());
                    out.put("ms", System.currentTimeMillis() - t0);
                    out.put("model", c.diagnostics().get("model"));
                    return out;
                })
                .onErrorResume(e -> {
                    out.put("ok", false);
                    out.put("error", rootMessage(e));
                    out.put("ms", System.currentTimeMillis() - t0);
                    return Mono.just(out);
                });
    }

    /** 试听 TTS：只支持 inworld 直连（外部桥 http 模式请直接看桥）。返回 audio/wav 的 base64。 */
    @PostMapping("/test-tts")
    public Mono<Map<String, Object>> testTts(@RequestBody(required = false) JsonNode body) {
        Map<String, Object> out = new LinkedHashMap<>();
        ConfigLoader.Loaded current = loaded;
        if ("http".equalsIgnoreCase(current.config().tts().provider())) {
            out.put("ok", false);
            out.put("error", "当前 tts.provider=http（外部桥），在线试听只支持 inworld 直连；"
                    + "要试听请把 provider 改回 inworld 并重启");
            return Mono.just(out);
        }
        InworldTtsClient c = safe(inworld);
        if (c == null) {
            out.put("ok", false);
            out.put("error", "InworldTtsClient 未装配");
            return Mono.just(out);
        }
        String text = body != null && body.path("text").isString() && !body.path("text").asString().isBlank()
                ? body.path("text").asString() : "你好，我是 Nori。";
        String voice = body != null && body.path("voice").isString() && !body.path("voice").asString().isBlank()
                ? body.path("voice").asString() : current.config().tts().voice();
        long t0 = System.currentTimeMillis();
        return c.wav48kBytes(text, voice)
                .map(bytes -> {
                    out.put("ok", true);
                    out.put("mime", "audio/wav");
                    out.put("bytes", bytes.length);
                    out.put("ms", System.currentTimeMillis() - t0);
                    out.put("audioBase64", Base64.getEncoder().encodeToString(bytes));
                    return out;
                })
                .onErrorResume(e -> {
                    out.put("ok", false);
                    out.put("error", rootMessage(e));
                    out.put("ms", System.currentTimeMillis() - t0);
                    return Mono.just(out);
                });
    }

    // ---------------------------------------------------------------- 内部

    private Map<String, Object> view(ConfigLoader.Loaded l) {
        Map<String, Object> out = service.snapshot(l);
        LlmClient c = safe(llm);
        if (c != null) {
            Map<String, Object> diag = c.diagnostics();
            out.put("llmKeySource", diag.get("keySource"));
            out.put("llmConfigured", diag.get("configured"));
            Map<String, Object> keys = mapOf(out.get("keys"));
            Map<String, Object> deepseek = mapOf(keys.get("deepseek"));
            deepseek.put("source", diag.get("keySource"));
        }
        InworldTtsClient iw = safe(inworld);
        if (iw != null) {
            out.put("ttsDiagnostics", iw.diagnostics());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        if (value instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return new LinkedHashMap<>();
    }

    private static <T> T safe(Supplier<T> supplier) {
        try {
            return supplier == null ? null : supplier.get();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        String m = cur.getMessage();
        return m == null || m.isBlank() ? cur.getClass().getSimpleName() : m;
    }
}
