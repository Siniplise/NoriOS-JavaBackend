package net.siniplise.noriosbackend.config;

import net.siniplise.noriosbackend.tts.HttpTtsClient;
import net.siniplise.noriosbackend.tts.InworldTtsClient;
import net.siniplise.noriosbackend.tts.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * TTS 供应商装配。
 *
 * <h2>两条可切换的路</h2>
 * <ul>
 *   <li>{@code tts.provider=inworld}（默认）：{@link InworldTtsClient} —— **Java 直连**
 *       Inworld REST，不再需要 8880 Python 桥；</li>
 *   <li>{@code tts.provider=http}：{@link HttpTtsClient} —— 旧的外部桥（8880），
 *       保留它是为了"一条配置秒回滚"。</li>
 * </ul>
 *
 * <p>{@code @Primary} 必须加：两个实现类都实现了 {@link TtsClient}，Spring 会看到多个候选；
 * 业务代码（SessionRuntime）按接口注入，必须有一个明确的默认。
 * 两个实现本身也注册成 bean 是为了让 {@code /nori-tts} 在 http 模式下仍能做转发。
 */
@Configuration
public class TtsConfig {

    private static final Logger log = LoggerFactory.getLogger(TtsConfig.class);

    @Bean
    public HttpTtsClient httpTtsClient(ConfigLoader.Loaded loaded) {
        return new HttpTtsClient(loaded);
    }

    @Bean
    public InworldTtsClient inworldTtsClient(ConfigLoader.Loaded loaded) {
        return new InworldTtsClient(loaded);
    }

    @Primary
    @Bean
    public TtsClient ttsClient(ConfigLoader.Loaded loaded,
                               HttpTtsClient http, InworldTtsClient inworld) {
        String provider = loaded.config().tts().provider();
        boolean useBridge = "http".equalsIgnoreCase(provider);
        log.info("tts: provider={} → {}", useBridge ? "http" : "inworld",
                useBridge ? "转发外部桥 " + loaded.config().upstreams().tts() : "Java 直连 Inworld");
        return useBridge ? http : inworld;
    }
}
