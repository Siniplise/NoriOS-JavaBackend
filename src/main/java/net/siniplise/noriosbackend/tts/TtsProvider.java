package net.siniplise.noriosbackend.tts;

import java.util.Map;

import net.siniplise.noriosbackend.config.NoriConfig;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * TTS 服务商统一接口：每个服务商一个独立实现（Spring 自动收集成列表交给 {@link TtsRouter}），
 * 各读各的配置段 {@code tts.<id>}，互不依赖；inworld 只是其中一个实现，不是根。
 *
 * <p>新增一个服务商：写一个实现（{@code @Component}）并加一个配置段，路由、代理端点、
 * 管理端点这些公共代码不用动。合成侧统一产出 32k 单声道 16bit PCM（或 48k WAV）。
 */
public interface TtsProvider extends TtsClient {

    /** 服务商 id，与配置 {@code tts.provider} 及配置段 {@code tts.<id>} 同名（小写，如 inworld / bailian）。 */
    String id();

    /** 管理页展示名。 */
    String displayName();

    /** 32k 单声道 16bit LE PCM，已做响度归一化。 */
    Mono<byte[]> pcm32kBytes(String text, String voice);

    /** 48k 单声道 16bit WAV（带完整头）。 */
    Mono<byte[]> wav48kBytes(String text, String voice);

    /** 流式 32k 单声道 16bit LE PCM 分片。 */
    Flux<byte[]> streamPcm32k(String text, String voice);

    /** 健康/诊断信息（绝不包含密钥明文）。 */
    Map<String, Object> diagnostics();

    /** 配置热生效：从新配置里读自己的配置段（与公共项）重新装配。 */
    void reload(NoriConfig config);
}
