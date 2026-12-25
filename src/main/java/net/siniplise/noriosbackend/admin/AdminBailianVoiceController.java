package net.siniplise.noriosbackend.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 管理页「百炼音色克隆」接口：{@code POST /api/admin/ai/bailian/voices}。
 *
 * <p>请求体：{@code {audioFile, prefix, targetModel?, languageHint?, maxPromptAudioLength?,
 * enablePreprocess?, useAsVoice?}}；成功后返回 {@code {ok:true, voiceId, requestId, saved?}}。
 * 参数/校验错 400，上游错 502，都带 {@code {ok:false, error}}。
 *
 * <p>{@code useAsVoice=true} 时创建成功后复用 {@link AdminAiConfigController#saveAndApply}
 * 把 {@code tts.bailian.voice} 写回并热生效；写回失败不影响已创建的 voiceId（{@code saved}
 * 里是 {@code {ok:false, errors}}）。所有端点由 {@link AdminAuthFilter} 挡在管理口令之后。
 */
@RestController
@RequestMapping("/api/admin/ai/bailian")
public class AdminBailianVoiceController {

    private static final Logger log = LoggerFactory.getLogger(AdminBailianVoiceController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final BailianVoiceCloneService cloneService;
    private final AdminAiConfigController aiConfig;

    @Autowired
    public AdminBailianVoiceController(BailianVoiceCloneService cloneService,
                                       AdminAiConfigController aiConfig) {
        this.cloneService = cloneService;
        this.aiConfig = aiConfig;
    }

    @PostMapping("/voices")
    public Mono<ResponseEntity<Map<String, Object>>> createVoice(
            @RequestBody(required = false) JsonNode body) {
        return Mono.defer(() -> {
            if (body == null || !body.isObject()) {
                return Mono.just(error(400, "请求体必须是 JSON 对象"));
            }
            String audioFile = text(body, "audioFile");
            String prefix = text(body, "prefix");
            String targetModel = text(body, "targetModel");
            String languageHint = text(body, "languageHint");
            double maxPromptAudioLength;
            try {
                maxPromptAudioLength = maxPromptAudioLength(body);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(400, e.getMessage()));
            }
            boolean enablePreprocess = bool(body, "enablePreprocess");
            boolean useAsVoice = bool(body, "useAsVoice");
            ConfigLoader.Loaded loaded = aiConfig.currentConfig();
            if (loaded == null) {
                return Mono.just(error(500, "当前没有生效的配置，无法读取 tts.bailian 配置段"));
            }
            return cloneService.createVoice(loaded.config(), audioFile, prefix, targetModel,
                            languageHint, maxPromptAudioLength, enablePreprocess)
                    .map(created -> {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("ok", true);
                        out.put("voiceId", created.voiceId());
                        out.put("requestId", created.requestId());
                        if (useAsVoice) {
                            out.put("saved", saveVoice(created.voiceId()));
                        }
                        return ResponseEntity.ok(out);
                    })
                    .onErrorResume(err -> {
                        String message = err.getMessage() == null
                                ? err.getClass().getSimpleName()
                                : err.getMessage();
                        int status = err instanceof IllegalArgumentException ? 400 : 502;
                        log.warn("tts: 百炼音色克隆请求失败（{}）：{}", status, message);
                        return Mono.just(error(status, message));
                    });
        });
    }

    /** 把新建的 voiceId 写回 {@code tts.bailian.voice} 并热生效；失败不丢 voiceId。 */
    private Map<String, Object> saveVoice(String voiceId) {
        ObjectNode patch = MAPPER.createObjectNode();
        ObjectNode tts = patch.putObject("tts");
        tts.putObject("bailian").put("voice", voiceId);
        Map<String, Object> failure = new LinkedHashMap<>();
        failure.put("ok", false);
        try {
            ResponseEntity<Map<String, Object>> response = aiConfig.saveAndApply(patch);
            Map<String, Object> saved = response.getBody();
            if (saved != null) {
                return saved;
            }
            failure.put("errors", List.of("保存接口没有返回内容"));
            return failure;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            failure.put("errors", List.of("保存失败：" + message));
            return failure;
        }
    }

    private static double maxPromptAudioLength(JsonNode body) {
        JsonNode value = body.path("maxPromptAudioLength");
        if (value.isMissingNode() || value.isNull()) {
            return 0;
        }
        if (value.isNumber()) {
            return value.asDouble();
        }
        if (value.isString()) {
            String raw = value.asString().trim();
            if (raw.isEmpty()) {
                return 0;
            }
            try {
                return Double.parseDouble(raw);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("maxPromptAudioLength 必须是数字（3~30 秒）");
            }
        }
        throw new IllegalArgumentException("maxPromptAudioLength 必须是数字（3~30 秒）");
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.path(field);
        return value.isString() ? value.asString().trim() : "";
    }

    private static boolean bool(JsonNode body, String field) {
        JsonNode value = body.path(field);
        return value.isBoolean() && value.asBoolean();
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message == null ? "" : message);
        return ResponseEntity.status(status).body(out);
    }
}
