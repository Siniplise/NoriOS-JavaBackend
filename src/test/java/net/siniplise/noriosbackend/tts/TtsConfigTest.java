package net.siniplise.noriosbackend.tts;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.TtsConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * TTS 装配：只有 inworld（Java 直连）一条路。
 *
 * <p>旧的外部桥（8880）与 {@code tts.provider=http} 回退已在 2026-12-25 退役：
 * {@link TtsConfig#ttsClient} 只交出 {@link InworldTtsClient}；即使旧配置里还写着
 * {@code provider=http} 或 {@code upstreams.tts}，装配也不再走外部桥。
 */
class TtsConfigTest {

    private static final Map<String, String> ENV = Map.of("INWORLD_API_KEY", "test-key");

    /** 临时配置只写关心的键，其余从 classpath 默认值 merge。 */
    private static ConfigLoader.Loaded loaded(String json) throws IOException {
        Path file = Files.createTempFile("nori-tts-provider-", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return ConfigLoader.load(file, ENV::get);
    }

    @Test
    @DisplayName("provider 缺省（inworld）时 @Primary TtsClient 是 InworldTtsClient")
    void inworldIsTheOnlyClient() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{}");
        TtsConfig config = new TtsConfig();
        InworldTtsClient inworld = config.inworldTtsClient(loaded);

        TtsClient chosen = config.ttsClient(inworld);

        assertThat(loaded.config().tts().provider()).isEqualTo("inworld");
        assertThat(chosen).isSameAs(inworld);
    }

    @Test
    @DisplayName("旧配置残留 provider=http 也不再生效：仍交出 InworldTtsClient")
    void staleHttpProviderIsIgnored() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{\"tts\":{\"provider\":\"http\"},\"upstreams\":{\"tts\":\"http://127.0.0.1:8880\"}}");
        TtsConfig config = new TtsConfig();
        InworldTtsClient inworld = config.inworldTtsClient(loaded);

        TtsClient chosen = config.ttsClient(inworld);

        assertThat(chosen).isSameAs(inworld).isInstanceOf(InworldTtsClient.class);
    }
}
