package net.siniplise.noriosbackend.tts;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.TtsConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * F1：{@code provider=http} 的回退路径仍然可用。
 *
 * <p>这里不连真的 8880。只证明两件事：
 * <ol>
 *   <li>{@link TtsConfig#ttsClient} 在 {@code provider=http} 时交出的确实是 {@link HttpTtsClient}，
 *       其余情况仍然是 {@link InworldTtsClient}；</li>
 *   <li>交出来的实例真的按 {@code upstreams.tts} 去请求外部桥（拼 {@code /tts}、带 text），
 *       响应里的 48k WAV 被转成 PCM@32k。</li>
 * </ol>
 * 上游返回什么、错误怎么分类，由 {@link HttpTtsClientTest} 覆盖，这里只验"选择 + 接线"。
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

    /** 1 秒 48k 单声道 16bit WAV —— 与旧 8880 桥的返回形状一致。 */
    private static byte[] wav48k(int samples) {
        ByteBuffer b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII))
                .put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(48_000)
                .putInt(48_000 * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples * 2);
        for (int i = 0; i < samples; i++) {
            b.putShort((short) (Math.sin(2 * Math.PI * 440 * i / 48_000.0) * 8_000));
        }
        return b.array();
    }

    @Test
    @DisplayName("F1：provider=http 时 @Primary TtsClient 是 HttpTtsClient（不是 Inworld）")
    void httpProviderSelectsHttpClient() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{\"tts\":{\"provider\":\"http\"}}");
        TtsConfig config = new TtsConfig();
        HttpTtsClient http = config.httpTtsClient(loaded);
        InworldTtsClient inworld = config.inworldTtsClient(loaded);

        TtsClient chosen = config.ttsClient(loaded, http, inworld);

        assertThat(chosen).isSameAs(http).isInstanceOf(HttpTtsClient.class);
    }

    @Test
    @DisplayName("F1：provider 大小写不敏感（NORI_TTS_PROVIDER=HTTP 也走回退）")
    void providerMatchIsCaseInsensitive() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{\"tts\":{\"provider\":\"HTTP\"}}");
        TtsConfig config = new TtsConfig();
        HttpTtsClient http = config.httpTtsClient(loaded);
        InworldTtsClient inworld = config.inworldTtsClient(loaded);

        assertThat(loaded.config().tts().provider()).isEqualTo("HTTP");
        assertThat(config.ttsClient(loaded, http, inworld)).isSameAs(http);
    }

    @Test
    @DisplayName("F1 反向：provider 缺省（inworld）时仍然是 Java 直连客户端")
    void inworldIsTheDefault() throws IOException {
        ConfigLoader.Loaded loaded = loaded("{}");
        TtsConfig config = new TtsConfig();
        HttpTtsClient http = config.httpTtsClient(loaded);
        InworldTtsClient inworld = config.inworldTtsClient(loaded);

        assertThat(loaded.config().tts().provider()).isEqualTo("inworld");
        assertThat(config.ttsClient(loaded, http, inworld)).isSameAs(inworld);
    }

    @Test
    @DisplayName("F1：回退客户端真的打到 upstreams.tts 的 /tts，并把 WAV@48k 转成 PCM@32k")
    void httpClientCallsConfiguredBridge() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer bridge = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bridge.createContext("/tts", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] wav = wav48k(48_000);
            exchange.getResponseHeaders().add("content-type", "audio/wav");
            exchange.sendResponseHeaders(200, wav.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(wav);
            }
        });
        bridge.start();
        try {
            String base = "http://127.0.0.1:" + bridge.getAddress().getPort();
            ConfigLoader.Loaded loaded = loaded(
                    "{\"tts\":{\"provider\":\"http\"},\"upstreams\":{\"tts\":\"" + base + "\"}}");
            TtsConfig config = new TtsConfig();
            TtsClient chosen = config.ttsClient(loaded,
                    config.httpTtsClient(loaded), config.inworldTtsClient(loaded));

            short[] pcm = chosen.synthesize32k("回退一句话", null).block(Duration.ofSeconds(10));

            assertThat(path.get()).isEqualTo("/tts");
            assertThat(requestBody.get()).contains("\"text\":\"回退一句话\"");
            assertThat(pcm).as("1 秒 @48k 重采样到 32k").hasSize(32_000);
        } finally {
            bridge.stop(0);
        }
    }
}
