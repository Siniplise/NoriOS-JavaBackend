package net.siniplise.noriosbackend.speech;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.tts.InworldTtsClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * F5：{@code GET /nori-tts/health} 只报「密钥是否就绪」，不回显值。
 *
 * <p>直接调 controller 而不是起 Spring 上下文：这里要钉的是响应体形状，
 * 端点装配由 {@code NoriEndpointsTest} 那类整机测试兜着。
 */
class NoriTtsHealthTest {

    private static ConfigLoader.Loaded loaded(String json) throws IOException {
        Path file = Files.createTempFile("nori-tts-health-", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return ConfigLoader.load(file, Map.of("INWORLD_API_KEY", "test-key")::get);
    }

    /**
     * 用显式 env 构造 controller —— 生产构造器吃 {@code System::getenv}，
     * 这里必须能分别模拟"有 key"和"没 key"。
     */
    private static NoriTtsProxyController controller(ConfigLoader.Loaded loaded, Map<String, String> env) {
        InworldTtsClient inworld = new InworldTtsClient(loaded.config().tts(),
                loaded.config().secrets().inworldKeyEnv(), env::get, WebClient.builder().build());
        return new NoriTtsProxyController(loaded, inworld);
    }

    @Test
    @DisplayName("F5：有 key 时 keyConfigured=true（布尔），响应体里没有 key 值")
    void healthReportsPresenceOnly() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{\"tts\":{\"provider\":\"inworld\"}}");
        String secret = "sk-super-secret-value-should-never-leak";

        Map<String, Object> health = controller(loaded, Map.of("INWORLD_API_KEY", secret))
                .health().block();

        assertThat(health).containsEntry("service", "nori-tts");
        assertThat(health).containsEntry("provider", "inworld");
        assertThat(health.get("keyConfigured")).isInstanceOf(Boolean.class).isEqualTo(true);
        assertThat(health).containsEntry("parallel", 2);
        assertThat(health.toString()).doesNotContain(secret);
    }

    @Test
    @DisplayName("F5：缺 key 时 keyConfigured=false —— 端点不抛、不崩，配置问题可见")
    void healthReportsMissingKeyAsFalse() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{\"tts\":{\"provider\":\"inworld\"}}");

        Map<String, Object> health = controller(loaded, Map.of()).health().block();

        assertThat(health.get("keyConfigured")).isInstanceOf(Boolean.class).isEqualTo(false);
        assertThat(health).containsEntry("provider", "inworld");
    }

    @Test
    @DisplayName("F1：provider=http 时健康端点报外部桥地址，不报 inworld 的密钥状态")
    void healthReportsBridgeInHttpMode() throws IOException {
        ConfigLoader.Loaded loaded = loaded(
                "{\"tts\":{\"provider\":\"http\"},\"upstreams\":{\"tts\":\"http://127.0.0.1:8880\"}}");

        Map<String, Object> health = controller(loaded, Map.of()).health().block();

        assertThat(health).containsEntry("provider", "http");
        assertThat(health).containsEntry("bridge", "http://127.0.0.1:8880");
        assertThat(health).containsEntry("parallel", 2);
        assertThat(health).doesNotContainKey("keyConfigured");
    }
}
