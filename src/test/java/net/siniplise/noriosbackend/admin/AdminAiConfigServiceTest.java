package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.tts.TtsProvider;
import net.siniplise.noriosbackend.tts.TtsRouter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 管理页 AI/TTS 配置服务：快照不外泄密钥、嵌套深合并写回 + 备份、校验、环境变量覆盖提示、provider 切换热生效。 */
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
    @DisplayName("快照报出 deepseek / inworld / bailian 三把密钥是否已设，但绝不含明文 key")
    void snapshotReportsKeyPresenceWithoutLeakingValue() {
        Map<String, String> env = new HashMap<>();
        env.put("DEEPSEEK_API_KEY", "sk-super-secret-value");
        env.put("DASHSCOPE_API_KEY", "dash-secret-value");

        Map<String, Object> snap = service(env).snapshot(loaded(env));
        String json = JSON.writeValueAsString(snap);

        assertThat(json).doesNotContain("sk-super-secret-value");
        assertThat(json).doesNotContain("dash-secret-value");
        @SuppressWarnings("unchecked")
        Map<String, Object> keys = (Map<String, Object>) snap.get("keys");
        @SuppressWarnings("unchecked")
        Map<String, Object> deepseek = (Map<String, Object>) keys.get("deepseek");
        assertThat(deepseek.get("present")).isEqualTo(true);
        assertThat(deepseek.get("env")).isEqualTo("DEEPSEEK_API_KEY");
        @SuppressWarnings("unchecked")
        Map<String, Object> inworld = (Map<String, Object>) keys.get("inworld");
        assertThat(inworld.get("present")).isEqualTo(false);
        assertThat(inworld.get("env")).isEqualTo("INWORLD_API_KEY");
        @SuppressWarnings("unchecked")
        Map<String, Object> bailian = (Map<String, Object>) keys.get("bailian");
        assertThat(bailian.get("present")).isEqualTo(true);
        assertThat(bailian.get("env")).isEqualTo("DASHSCOPE_API_KEY");

        @SuppressWarnings("unchecked")
        Map<String, Object> tts = (Map<String, Object>) snap.get("tts");
        assertThat(tts.get("provider")).isEqualTo("inworld");
        assertThat(tts.get("gainPercent")).isEqualTo(100);
        @SuppressWarnings("unchecked")
        Map<String, Object> inworldCfg = (Map<String, Object>) tts.get("inworld");
        @SuppressWarnings("unchecked")
        Map<String, Object> bailianCfg = (Map<String, Object>) tts.get("bailian");
        assertThat(inworldCfg.get("voice")).isEqualTo("Xinyi");
        assertThat(inworldCfg.get("keyEnv")).isEqualTo("INWORLD_API_KEY");
        assertThat(bailianCfg.get("keyEnv")).isEqualTo("DASHSCOPE_API_KEY");
        assertThat(bailianCfg.get("model")).isEqualTo("qwen-audio-3.1-tts-plus");
    }

    @Test
    @DisplayName("保存做嵌套深合并：tts.inworld.* 写进文件对应子对象，不动别的键，并备份旧文件")
    void saveMergesNestedInworldIntoWorkingFileAndKeepsBackup() throws Exception {
        Files.createDirectories(workingFile().getParent());
        String before = "{\n  \"llm\": {\"model\": \"old-model\"},\n  \"upstreams\": {\"gameExe\": \"http://127.0.0.1:9\"},\n  \"custom\": {\"keep\": true}\n}\n";
        Files.writeString(workingFile(), before, StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();

        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"llm\":{\"model\":\"deepseek-chat\"},\"tts\":{\"inworld\":{\"voice\":\"Xinyi\",\"speakingRate\":0.9}}}"),
                loaded(env));

        assertThat(out.saved()).containsExactlyInAnyOrder(
                "llm.model", "tts.inworld.voice", "tts.inworld.speakingRate");
        assertThat(out.liveApplied()).contains(
                "llm.model", "tts.inworld.voice", "tts.inworld.speakingRate");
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
        assertThat(written.at("/tts/inworld/speakingRate").asDouble()).isEqualTo(0.9);
        assertThat(written.at("/tts/inworld/voice").asString()).isEqualTo("Xinyi");
        assertThat(out.effective().config().llm().model()).isEqualTo("deepseek-chat");
        assertThat(out.effective().config().tts().inworld().voice()).isEqualTo("Xinyi");
    }

    @Test
    @DisplayName("音量增益 tts.gainPercent：保存热生效，1–400 之外拒绝")
    void gainPercentSavesLiveAndIsValidated() throws Exception {
        Map<String, String> env = new HashMap<>();
        AdminAiConfigService svc = service(env);
        AdminAiConfigService.SaveOutcome out = svc.save(
                JSON.readTree("{\"tts\":{\"gainPercent\":250}}"), loaded(env));
        assertThat(out.saved()).containsExactly("tts.gainPercent");
        assertThat(out.liveApplied()).contains("tts.gainPercent");
        assertThat(out.restartRequired()).isEmpty();
        assertThat(JSON.readTree(Files.readString(workingFile())).path("tts").path("gainPercent").asInt())
                .isEqualTo(250);
        assertThat(svc.save(JSON.readTree("{\"tts\":{\"gainPercent\":400}}"), loaded(env)).saved())
                .containsExactly("tts.gainPercent");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> svc.save(JSON.readTree("{\"tts\":{\"gainPercent\":401}}"), loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class)
                .hasMessageContaining("tts.gainPercent");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> svc.save(JSON.readTree("{\"tts\":{\"gainPercent\":0}}"), loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class);
    }

    @Test
    @DisplayName("嵌套保存 tts.bailian.* 并切 provider=bailian：全部 live 生效、无需重启")
    void nestedBailianSaveAndProviderSwitchTakeEffectLive() throws Exception {
        Map<String, String> env = new HashMap<>();
        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"tts\":{\"provider\":\"bailian\",\"bailian\":{\"voice\":\"qwen-norinew\",\"rate\":1.2,\"pitch\":1.1,\"volume\":60,\"enableSsml\":true,\"markdownFilter\":true,\"instruction\":\"轻快一点\"},\"inworld\":{\"voice\":\"Xinyi\"}}}"),
                loaded(env));

        assertThat(out.saved()).contains(
                "tts.provider", "tts.bailian.voice", "tts.bailian.rate", "tts.bailian.pitch",
                "tts.bailian.volume", "tts.bailian.enableSsml", "tts.bailian.markdownFilter",
                "tts.bailian.instruction", "tts.inworld.voice");
        assertThat(out.liveApplied()).contains("tts.provider", "tts.bailian.voice", "tts.bailian.rate");
        assertThat(out.restartRequired()).isEmpty();
        assertThat(out.overriddenByEnv()).isEmpty();

        NoriConfig.Tts tts = out.effective().config().tts();
        assertThat(tts.provider()).isEqualTo("bailian");
        assertThat(tts.bailian().voice()).isEqualTo("qwen-norinew");
        assertThat(tts.bailian().rate()).isEqualTo(1.2);
        assertThat(tts.bailian().pitch()).isEqualTo(1.1);
        assertThat(tts.bailian().volume()).isEqualTo(60);
        assertThat(tts.bailian().enableSsml()).isTrue();
        assertThat(tts.bailian().markdownFilter()).isTrue();
        assertThat(tts.bailian().instruction()).isEqualTo("轻快一点");
        assertThat(tts.inworld().voice()).isEqualTo("Xinyi");

        JsonNode written = JSON.readTree(Files.readString(workingFile()));
        assertThat(written.at("/tts/provider").asString()).isEqualTo("bailian");
        assertThat(written.at("/tts/bailian/voice").asString()).isEqualTo("qwen-norinew");
        assertThat(written.at("/tts/bailian/volume").asInt()).isEqualTo(60);
    }

    @Test
    @DisplayName("tts.provider 只允许 inworld / bailian，非法值报明确错误")
    void invalidProviderIsRejected() throws Exception {
        Map<String, String> env = new HashMap<>();

        assertThatThrownBy(() -> service(env).save(
                JSON.readTree("{\"tts\":{\"provider\":\"http\"}}"), loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class)
                .satisfies(e -> {
                    List<String> errors = ((InvalidAiConfigException) e).errors();
                    assertThat(errors).hasSize(1);
                    assertThat(errors.get(0)).contains("tts.provider 只能是 inworld 或 bailian");
                });
    }

    @Test
    @DisplayName("tts.bailian 字段范围校验：baseUrl/rate/pitch/volume/enableSsml/keyEnv 越界逐条报错，边界值放行")
    void bailianFieldRangesAreValidated() throws Exception {
        Map<String, String> env = new HashMap<>();

        assertThatThrownBy(() -> service(env).save(
                JSON.readTree("{\"tts\":{\"bailian\":{\"baseUrl\":\"not-a-url\",\"rate\":5,\"pitch\":0.1,\"volume\":150,\"enableSsml\":\"yes\",\"keyEnv\":\"1BAD\",\"workspace\":\"ws-any\"}}}"),
                loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class)
                .satisfies(e -> {
                    List<String> errors = ((InvalidAiConfigException) e).errors();
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.baseUrl"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.rate"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.pitch"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.volume"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.enableSsml"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.bailian.keyEnv"));
                    assertThat(errors).noneMatch(s -> s.contains("tts.bailian.workspace"));
                });

        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"tts\":{\"bailian\":{\"rate\":0.5,\"pitch\":2.0,\"volume\":100,\"enableSsml\":true,\"markdownFilter\":true,\"keyEnv\":\"DASHSCOPE_API_KEY\"}}}"),
                loaded(env));
        assertThat(out.saved()).contains(
                "tts.bailian.rate", "tts.bailian.pitch", "tts.bailian.volume",
                "tts.bailian.enableSsml", "tts.bailian.markdownFilter", "tts.bailian.keyEnv");
        NoriConfig.Bailian bailian = out.effective().config().tts().bailian();
        assertThat(bailian.rate()).isEqualTo(0.5);
        assertThat(bailian.pitch()).isEqualTo(2.0);
        assertThat(bailian.volume()).isEqualTo(100);
        assertThat(bailian.enableSsml()).isTrue();
        assertThat(bailian.markdownFilter()).isTrue();
    }

    @Test
    @DisplayName("非法值整批拒绝并列出每条错误，配置文件原样不动")
    void invalidValuesAreRejectedWithoutTouchingFile() throws Exception {
        Files.createDirectories(workingFile().getParent());
        String before = "{\"tts\":{\"inworld\":{\"voice\":\"Xinyi\"}}}\n";
        Files.writeString(workingFile(), before, StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();

        assertThatThrownBy(() -> service(env).save(
                JSON.readTree("{\"tts\":{\"inworld\":{\"speakingRate\":5,\"deliveryMode\":\"LOUD\"},\"gapMs\":-1},\"llm\":{\"timeoutMs\":10}}"),
                loaded(env)))
                .isInstanceOf(InvalidAiConfigException.class)
                .satisfies(e -> {
                    List<String> errors = ((InvalidAiConfigException) e).errors();
                    assertThat(errors).hasSize(4);
                    assertThat(errors).anyMatch(s -> s.contains("tts.inworld.speakingRate"));
                    assertThat(errors).anyMatch(s -> s.contains("tts.inworld.deliveryMode"));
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
    @DisplayName("未知名字段不报错，只进 ignored（tts.bridgeBaseUrl 已随外部桥退役）")
    void unknownKeysAreIgnored() throws Exception {
        Map<String, String> env = new HashMap<>();
        AdminAiConfigService.SaveOutcome out = service(env).save(
                JSON.readTree("{\"tts\":{\"bridgeBaseUrl\":\"http://127.0.0.1:8899\",\"weird\":1,\"inworld\":{\"weird\":2}},\"secrets\":{\"deepseekKeyEnv\":\"MY_DS_KEY\"}}"),
                loaded(env));

        assertThat(out.saved()).containsExactly("secrets.deepseekKeyEnv");
        assertThat(out.restartRequired()).isEmpty();
        assertThat(out.ignored()).contains("tts.bridgeBaseUrl", "tts.weird", "tts.inworld.weird");
        JsonNode written = JSON.readTree(Files.readString(workingFile()));
        assertThat(written.at("/upstreams/tts").isMissingNode()).isTrue();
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
                JSON.readTree("{\"tts\":{\"inworld\":{\"voice\":\"FileVoice\"}}}"),
                loaded(env));

        assertThat(out.overriddenByEnv()).containsExactly("tts.inworld.voice");
        assertThat(out.effective().config().tts().inworld().voice()).isEqualTo("EnvVoice");
    }

    @Test
    @DisplayName("控制器：非法配置回 400 带 errors；合法保存回 200 且含生效视图；saveAndApply 同步同语义")
    void controllerReturnsErrorsAndEffectiveView() throws Exception {
        Files.createDirectories(workingFile().getParent());
        Map<String, String> env = new HashMap<>();
        AdminAiConfigController controller = new AdminAiConfigController(
                loaded(env), () -> null, () -> null, () -> null, workingFile(), env::get);

        var bad = controller.save(JSON.readTree("{\"tts\":{\"inworld\":{\"speakingRate\":9}}}")).block();
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(bad.getBody().get("ok")).isEqualTo(false);
        assertThat(String.valueOf(bad.getBody().get("errors"))).contains("tts.inworld.speakingRate");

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
        Map<String, Object> viewLlm = (Map<String, Object>) view.get("llm");
        assertThat(viewLlm.get("model")).isEqualTo("deepseek-chat");

        // 供百炼音色克隆控制器复用的同步保存入口：同样返回 200 + 新快照
        var applied = controller.saveAndApply(JSON.readTree("{\"tts\":{\"inworld\":{\"speakingRate\":0.9}}}"));
        assertThat(applied.getStatusCode().value()).isEqualTo(200);
        assertThat(applied.getBody().get("ok")).isEqualTo(true);
        assertThat(applied.getBody().get("saved")).isEqualTo(List.of("tts.inworld.speakingRate"));
        @SuppressWarnings("unchecked")
        Map<String, Object> appliedEffective = (Map<String, Object>) applied.getBody().get("effective");
        @SuppressWarnings("unchecked")
        Map<String, Object> appliedTts = (Map<String, Object>) appliedEffective.get("tts");
        @SuppressWarnings("unchecked")
        Map<String, Object> appliedInworld = (Map<String, Object>) appliedTts.get("inworld");
        assertThat(appliedInworld.get("speakingRate")).isEqualTo(0.9);
    }

    @Test
    @DisplayName("控制器视图追加 ttsDiagnostics 与 ttsProviders；保存时经 TtsRouter 热重载服务商")
    void controllerViewReportsTtsDiagnosticsAndProviders() throws Exception {
        Files.createDirectories(workingFile().getParent());
        Map<String, String> env = new HashMap<>();
        ConfigLoader.Loaded initial = loaded(env);
        FakeProvider fake = new FakeProvider("inworld", "Inworld");
        TtsRouter router = new TtsRouter(configProvider(initial), List.of(fake));
        AdminAiConfigController controller = new AdminAiConfigController(
                initial, () -> null, () -> router, () -> null, workingFile(), env::get);

        Map<String, Object> view = controller.get().block();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> providers = (List<Map<String, Object>>) view.get("ttsProviders");
        assertThat(providers).containsExactly(
                Map.of("id", "inworld", "displayName", "Inworld", "active", true));
        @SuppressWarnings("unchecked")
        Map<String, Object> diag = (Map<String, Object>) view.get("ttsDiagnostics");
        assertThat(diag).containsEntry("provider", "inworld").containsEntry("voice", "FakeVoice");

        var saved = controller.save(JSON.readTree("{\"tts\":{\"inworld\":{\"voice\":\"Xinyi\"}}}")).block();
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat(saved.getBody().get("ok")).isEqualTo(true);
        assertThat(saved.getBody().get("reloadErrors")).isEqualTo(List.of());
        assertThat(fake.reloads).hasSize(1);
        assertThat(fake.reloads.get(0).tts().inworld().voice()).isEqualTo("Xinyi");
    }

    private static ObjectProvider<ConfigLoader.Loaded> configProvider(ConfigLoader.Loaded loaded) {
        return new ObjectProvider<>() {
            @Override
            public ConfigLoader.Loaded getObject() {
                return loaded;
            }

            @Override
            public ConfigLoader.Loaded getIfAvailable() {
                return loaded;
            }
        };
    }

    /** 最小 TtsProvider：只为验证 TtsRouter 的 catalog / diagnostics / reload 转发。 */
    private static final class FakeProvider implements TtsProvider {

        private final String id;
        private final String displayName;
        private final List<NoriConfig> reloads = new ArrayList<>();

        FakeProvider(String id, String displayName) {
            this.id = id;
            this.displayName = displayName;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String displayName() {
            return displayName;
        }

        @Override
        public Mono<short[]> synthesize32k(String text, String voice) {
            return Mono.just(new short[] {1});
        }

        @Override
        public Mono<byte[]> pcm32kBytes(String text, String voice) {
            return Mono.just(new byte[] {1});
        }

        @Override
        public Mono<byte[]> wav48kBytes(String text, String voice) {
            return Mono.just(new byte[] {1});
        }

        @Override
        public Flux<byte[]> streamPcm32k(String text, String voice) {
            return Flux.just(new byte[] {1});
        }

        @Override
        public Map<String, Object> diagnostics() {
            return Map.of("provider", id, "voice", "FakeVoice", "model", "fake-model",
                    "keyConfigured", true);
        }

        @Override
        public void reload(NoriConfig config) {
            reloads.add(config);
        }
    }
}
