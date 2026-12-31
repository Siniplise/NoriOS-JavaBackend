package net.siniplise.noriosbackend.tts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * TTS 路由：按 tts.provider 选服务商、未知 provider 显式报错、
 * applyConfig 热切换 provider 并让每个服务商各自重载。
 */
class TtsRouterTest {

    private static ConfigLoader.Loaded loaded(String json) throws IOException {
        Path file = Files.createTempFile("nori-tts-router-", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return ConfigLoader.load(file, Map.of("INWORLD_API_KEY", "test-key", "DASHSCOPE_API_KEY", "test-key")::get);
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

    private static TtsRouter router(ConfigLoader.Loaded loaded, TtsProvider... providers) {
        return new TtsRouter(configProvider(loaded), List.of(providers));
    }

    @Test
    @DisplayName("按 tts.provider 选择当前服务商，catalog 标出 active")
    void routesToConfiguredProvider() throws IOException {
        ConfigLoader.Loaded l = loaded("{\"tts\":{\"provider\":\"bailian\",\"parallel\":3}}");
        FakeProvider inworld = new FakeProvider("inworld", "Inworld");
        FakeProvider bailian = new FakeProvider("bailian", "百炼 Qwen TTS");
        TtsRouter router = router(l, inworld, bailian);

        assertThat(router.current()).isSameAs(bailian);
        assertThat(router.providerId()).isEqualTo("bailian");
        assertThat(router.providerDisplayName()).isEqualTo("百炼 Qwen TTS");
        assertThat(router.parallel()).isEqualTo(3);
        assertThat(router.catalog()).containsExactly(
                Map.of("id", "inworld", "displayName", "Inworld", "active", false),
                Map.of("id", "bailian", "displayName", "百炼 Qwen TTS", "active", true));
        assertThat(router.wav48kBytes("你好", "v").block()).containsExactly((byte) 2);
        assertThat(router.diagnostics()).containsEntry("provider", "bailian");
    }

    @Test
    @DisplayName("未知 provider 显式报错，不静默降级")
    void unknownProviderFailsLoudly() throws IOException {
        ConfigLoader.Loaded l = loaded("{\"tts\":{\"provider\":\"http\"}}");
        FakeProvider inworld = new FakeProvider("inworld", "Inworld");
        TtsRouter router = router(l, inworld);

        assertThatThrownBy(router::current)
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("未知 TTS provider: http")
                .hasMessageContaining("inworld");
        assertThat(router.catalog()).allSatisfy(item -> assertThat(item.get("active")).isEqualTo(false));
        assertThatThrownBy(() -> router.wav48kBytes("你好", "v")).isInstanceOf(TtsException.class);
    }

    @Test
    @DisplayName("applyConfig 热切换 provider，并把新配置推给每个服务商")
    void applyConfigSwitchesProviderAndReloadsAll() throws IOException {
        ConfigLoader.Loaded before = loaded("{\"tts\":{\"provider\":\"inworld\"}}");
        ConfigLoader.Loaded after = loaded("{\"tts\":{\"provider\":\"bailian\"}}");
        FakeProvider inworld = new FakeProvider("inworld", "Inworld");
        FakeProvider bailian = new FakeProvider("bailian", "百炼 Qwen TTS");
        TtsRouter router = router(before, inworld, bailian);
        assertThat(router.current()).isSameAs(inworld);

        router.applyConfig(after.config());

        assertThat(router.current()).isSameAs(bailian);
        assertThat(inworld.lastConfig).isSameAs(after.config());
        assertThat(bailian.lastConfig).isSameAs(after.config());
    }

    @Test
    @DisplayName("applyConfig 收集各服务商的重载错误并合并抛出，不阻止其它服务商重载")
    void applyConfigCollectsReloadErrors() throws IOException {
        ConfigLoader.Loaded before = loaded("{\"tts\":{\"provider\":\"inworld\"}}");
        ConfigLoader.Loaded after = loaded("{\"tts\":{\"provider\":\"inworld\"}}");
        FakeProvider inworld = new FakeProvider("inworld", "Inworld");
        inworld.failOnReload = new IllegalStateException("密钥未配置");
        FakeProvider bailian = new FakeProvider("bailian", "百炼 Qwen TTS");
        TtsRouter router = router(before, inworld, bailian);

        assertThatThrownBy(() -> router.applyConfig(after.config()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TTS 服务商热重载失败：")
                .hasMessageContaining("inworld: 密钥未配置");
        assertThat(bailian.lastConfig).isSameAs(after.config());
    }

    @Test
    @DisplayName("重复的 provider id 在装配时直接报错")
    void duplicateIdsAreRejected() throws IOException {
        ConfigLoader.Loaded l = loaded("{\"tts\":{\"provider\":\"inworld\"}}");
        assertThatThrownBy(() -> router(l,
                new FakeProvider("inworld", "A"), new FakeProvider("inworld", "B")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TTS provider id 重复: inworld");
    }

    @Test
    @DisplayName("tts.gainPercent 在路由器层统一放大 PCM（100 原样、200 翻倍、越界 clamp 400）")
    void gainPercentScalesPcmAtRouterLayer() throws IOException {
        TtsProvider fixed = new TtsProvider() {
            @Override
            public String id() {
                return "inworld";
            }

            @Override
            public String displayName() {
                return "Inworld";
            }

            @Override
            public Mono<short[]> synthesize32k(String text, String voice) {
                return Mono.just(new short[] {100, -100});
            }

            @Override
            public Mono<byte[]> pcm32kBytes(String text, String voice) {
                return Mono.just(new byte[] {0x10, 0x00, (byte) 0xF0, (byte) 0xFF});
            }

            @Override
            public Mono<byte[]> wav48kBytes(String text, String voice) {
                return Mono.just(new byte[] {1, 2});
            }

            @Override
            public Flux<byte[]> streamPcm32k(String text, String voice) {
                return Flux.just(new byte[] {0x10, 0x00});
            }

            @Override
            public Map<String, Object> diagnostics() {
                return Map.of("provider", "inworld");
            }

            @Override
            public void reload(NoriConfig config) {
            }
        };
        TtsRouter doubled = router(loaded("{\"tts\":{\"provider\":\"inworld\",\"gainPercent\":200}}"),
                fixed);
        assertThat(doubled.gainPercent()).isEqualTo(200);
        assertThat(doubled.pcm32kBytes("x", null).block())
                .containsExactly(0x20, 0x00, (byte) 0xE0, (byte) 0xFF);
        assertThat(doubled.synthesize32k("x", null).block()).containsExactly((short) 200, (short) -200);
        assertThat(doubled.streamPcm32k("x", null).blockFirst())
                .containsExactly(0x20, 0x00);

        TtsRouter clamped = router(loaded("{\"tts\":{\"provider\":\"inworld\",\"gainPercent\":9999}}"),
                fixed);
        assertThat(clamped.gainPercent()).isEqualTo(400);
        TtsRouter plain = router(loaded("{\"tts\":{\"provider\":\"inworld\"}}"), fixed);
        assertThat(plain.gainPercent()).isEqualTo(100);
        assertThat(plain.pcm32kBytes("x", null).block())
                .containsExactly(0x10, 0x00, (byte) 0xF0, (byte) 0xFF);
    }

    private static final class FakeProvider implements TtsProvider {
        private final String id;
        private final String displayName;
        private volatile NoriConfig lastConfig;
        private volatile RuntimeException failOnReload;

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
            return Mono.just(new byte[] {2});
        }

        @Override
        public Flux<byte[]> streamPcm32k(String text, String voice) {
            return Flux.just(new byte[] {3});
        }

        @Override
        public Map<String, Object> diagnostics() {
            return Map.of("provider", id);
        }

        @Override
        public void reload(NoriConfig config) {
            if (failOnReload != null) throw failOnReload;
            this.lastConfig = config;
        }
    }
}
