package net.siniplise.noriosbackend.config;

import net.siniplise.noriosbackend.tts.InworldTtsClient;
import net.siniplise.noriosbackend.tts.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * TTS 装配：只有 inworld（Java 直连）一条路。
 *
 * <p>旧的外部桥（8880）与 {@code tts.provider=http} 回退已退役；
 * {@code tts.provider} 只剩 {@code inworld} 一个合法值。
 */
@Configuration
public class TtsConfig {

    private static final Logger log = LoggerFactory.getLogger(TtsConfig.class);

    @Bean
    public InworldTtsClient inworldTtsClient(ConfigLoader.Loaded loaded) {
        return new InworldTtsClient(loaded);
    }

    @Primary
    @Bean
    public TtsClient ttsClient(InworldTtsClient inworld) {
        log.info("tts: Java 直连 Inworld");
        return inworld;
    }
}
