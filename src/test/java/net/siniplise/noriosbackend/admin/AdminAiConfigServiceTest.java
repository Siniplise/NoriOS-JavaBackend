package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import net.siniplise.noriosbackend.config.ConfigLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 管理页 AI/TTS 配置服务：快照不外泄密钥、深合并写回 + 备份、校验、环境变量覆盖提示。 */
class AdminAiConfigServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private Path workingFile() {
        return dir.resolve("config").resolve("nori-backend.json");
    }

    private AdminAiConfigService service(Map<String, String> env) {
        Function<String, String> lookup = env::get;
        return new AdminAiConfigService(workingFile(), lookup, p -> ConfigLoader.load(p, lookup));
    }

    private ConfigLoader.Loaded loaded(Map<String, String> env) {
        return ConfigLoader.load(workingFile(), env::get);
    }

    @Test
    @DisplayName("快照报出密钥是否已设，但绝不含明文 key")
    void snapshotReportsKeyPresenceWithoutLeakingValue() {
        Map<String, String> env = new HashMap<>();
        env.put("DEEPSEEK_API_KEY", "sk-super-secret-value");

        Map<String, Object> snap = service(env).snapshot(loaded(env));
        String json = JSON.writeValueAsString(snap);

        assertThat(json).doesNotContain("sk-super-secret-value");
        @SuppressWarnings("unchecked")
        Map<String, Object> keys = (Map<String, Object>) snap.get("keys");
        @SuppressWarnings("unchecked")
        Map<String, Object> deepseek = (Map<String, Object>) keys.get("deepseek");
        assertThat(deepseek.get("present")).isEqualTo(true);
        assertThat(deepseek.get("env")).isEqualTo("DEEPSEEK_API_KEY");
        @SuppressWarnings("unchecked")
        Map<String, Object> inworld = (Map<String, Object>) keys.get("inworld");
        assertThat(inworld.get("present")).isEqualTo(false);
    }

    @Test
    @DisplayName("保存做深合并：改 llm.model 不动文件里别的键，并备份旧文件")
    void saveMergesIntoWorkingFileAndKeepsBackup() throws Exception {
        Files.createDirectories(workingFile().getParent());
        String before = "{\n  \"llm\": {\"model\": \"old-model\"},\n  \"upstreams\": {\"gameExe\": \"http://127.0.0.1:9\"},\n  \"custom\": {\"keep\": true}\n}\n";
        Files.writeString(workingFile(), before, StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();

        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"llm\":{\"model\":\"deepseek-chat\"},\"tts\":{\"voice\":\"Xinyi\",\"speakingRate\":0.9}}"),
                loaded(env));

        assertThat(out.saved()).containsExactlyInAnyOrder("llm.model", "tts.voice", "tts.speakingRate");
        assertThat(out.liveApplied()).contains("llm.model", "tts.voice", "tts.speakingRate");
        assertThat(out.restartRequired()).isEmpty();
        assertThat(out.overriddenByEnv()).isEmpty();
        assertThat(out.backup()).isNotNull();
        Path backup = Path.of(out.backup());
        assertThat(backup).exists();
        assertThat(Files.readString(backup)).isEqualTo(before);

        JsonNode written = JSON.readTree(Files.readString(workingFile()));
        assertThat(written.at("/llm/model").asString()).isEqualTo("deepseek-chat");
        assertThat(written.at("/custom/keep").asBoolean()).isTrue();
        assertThat(written.at("/upstreams/gameExe").asString()).isEqualTo("http://127.0.0.1:9");
        assertThat(written.at("/tts/speakingRate").asDouble()).isEqualTo(0.9);
        assertThat(out.effective().config().llm().model()).isEqualTo("deepseek-chat");
        assertThat(out.effective().config().tts().voice()).isEqualTo("Xinyi");
    }

    @Test
    @DisplayName("非法值整批拒绝并列出每条错误，配置文件原样不动")
    void invalidValuesAreRejectedWithoutTouchingFile() throws Exception {
        Files.createDirectories(workingFile().getParent());
        String before = "{\"tts\":{\"voice\":\"Xinyi\"}}\n";
        Files.writeString(workingFile(), before, StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();

        assertThatThrownBy(() -> service(env).save(
                JSON.readTree("{\"tts\":{\"speakingRate\":5,\"provider\":\"nope\",\"gapMs\":-1},\"llm\":{\"timeoutMs\":10}}"),
                loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class)
                .satisfies(e -> {
                    List<String> errors = ((InvalidAiConfigException) e).errors();
                    assertThat(errors).hasSize(4);
                    assertThat(errors).anyMatch(s -> s.contains("tts.speakingRate"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.provider"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.gapMs"));
                    assertThat(errors).anyMatch(s -> s.contains("llm.timeoutMs"));
                });

        assertThat(Files.readString(workingFile())).isEqualTo(before);
        try (var files = Files.list(workingFile().getParent())) {
            assertThat(files.map(p -> p.getFileName().toString()).toList())
                    .noneMatch(n -> n.contains(".before-admin-ai-"));
        }
    }

    @Test
    @DisplayName("未知名/未开放字段不报错，只进 ignored；tts.bridgeBaseUrl 落成 upstreams.tts")
    void unknownKeysAreIgnoredAndBridgeAliasMapsToUpstreams() throws Exception {
        Map<String, String> env = new HashMap<>();
        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"tts\":{\"bridgeBaseUrl\":\"http://127.0.0.1:8899\",\"weird\":1},\"secrets\":{\"deepseekKeyEnv\":\"MY_DS_KEY\"}}"),
                loaded(env));

        assertThat(out.saved()).containsExactlyInAnyOrder("upstreams.tts", "secrets.deepseekKeyEnv");
        assertThat(out.restartRequired()).contains("upstreams.tts");
        assertThat(out.ignored()).contains("tts.weird");
        JsonNode written = JSON.readTree(Files.readString(workingFile()));
        assertThat(written.at("/upstreams/tts").asString()).isEqualTo("http://127.0.0.1:8899");
        assertThat(written.at("/secrets/deepseekKeyEnv").asString()).isEqualTo("MY_DS_KEY");
        // 之前不存在文件：首次创建没有备份
        assertThat(out.backup()).isNull();
    }

    @Test
    @DisplayName("环境变量覆盖的字段会出现在 overriddenByEnv 里")
    void envOverriddenFieldIsReported() throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("NORI_TTS_VOICE", "EnvVoice");
        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"tts\":{\"voice\":\"FileVoice\"}}"),
                loaded(env));

        assertThat(out.overriddenByEnv()).containsExactly("tts.voice");
        assertThat(out.effective().config().tts().voice()).isEqualTo("EnvVoice");
    }

    @Test
    @DisplayName("控制器：非法配置回 400 带 errors；合法保存回 200 且含生效视图")
    void controllerReturnsErrorsAndEffectiveView() throws Exception {
        Files.createDirectories(workingFile().getParent());
        Map<String, String> env = new HashMap<>();
        AdminAiConfigController controller = new AdminAiConfigController(
                loaded(env), () -> null, () -> null, () -> null, () -> null, workingFile(), env::get);

        var bad = controller.save(JSON.readTree("{\"tts\":{\"speakingRate\":9}}")).block();
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(bad.getBody().get("ok")).isEqualTo(false);
        assertThat(String.valueOf(bad.getBody().get("errors"))).contains("tts.speakingRate");

        var good = controller.save(JSON.readTree("{\"llm\":{\"model\":\"deepseek-chat\"}}")).block();
        assertThat(good.getStatusCode().value()).isEqualTo(200);
        assertThat(good.getBody().get("ok")).isEqualTo(true);
        assertThat(good.getBody().get("saved")).isEqualTo(List.of("llm.model"));
        @SuppressWarnings("unchecked")
        Map<String, Object> effective = (Map<String, Object>) good.getBody().get("effective");
        @SuppressWarnings("unchecked")
        Map<String, Object> llm = (Map<String, Object>) effective.get("llm");
        assertThat(llm.get("model")).isEqualTo("deepseek-chat");
        // GET 反映最近一次保存后的配置
        var view = controller.get().block();
        @SuppressWarnings("unchecked")
        Map<String, Object> viewLlm = (Map<String, Object>) ((Map<String, Object>) view.get("llm"));
        assertThat(viewLlm.get("model")).isEqualTo("deepseek-chat");
    }
}
