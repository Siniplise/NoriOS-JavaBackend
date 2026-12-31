package net.siniplise.noriosbackend.tts;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * TTS 路由：按 {@code tts.provider} 选当前 {@link TtsProvider}，把合成/流式/诊断调用转给它。
 *
 * <p>路由本身不认识任何具体服务商：服务商由 Spring 收集（{@code List<TtsProvider>}），
 * 切换 provider 只是换一个 id，保存后 {@link #applyConfig} 让每个服务商各自热重载。
 * 新增服务商不需要改这个类。
 *
 * <p>标了 {@link Primary}：业务注入 {@link TtsClient} 时只认路由器（不是某个服务商）；
 * 服务商本身通过 {@code List<TtsProvider>} 收集，不要直接注入 TtsClient 拿服务商。
 */
@Primary
@Component
public class TtsRouter implements TtsClient {

    private static final Logger log = LoggerFactory.getLogger(TtsRouter.class);

    private final List<TtsProvider> providers;
    private final Map<String, TtsProvider> byId;
    private volatile NoriConfig config;

    public TtsRouter(ObjectProvider<ConfigLoader.Loaded> configProvider, List<TtsProvider> providers) {
        this.providers = List.copyOf(providers);
        Map<String, TtsProvider> map = new LinkedHashMap<>();
        for (TtsProvider p : this.providers) {
            String key = p.id().toLowerCase(Locale.ROOT);
            if (map.put(key, p) != null) {
                throw new IllegalStateException("TTS provider id 重复: " + p.id());
            }
        }
        this.byId = map;
        this.config = configProvider.getIfAvailable(ConfigLoader::load).config();
        String active = activeId();
        log.info("tts: provider={}（可选：{}）", active, String.join(", ", map.keySet()));
        if (!map.containsKey(active)) {
            log.warn("tts: provider={} 不在已注册的服务商里（可选：{}），合成调用会报错",
                    config.tts().provider(), String.join(", ", map.keySet()));
        }
    }

    private String activeId() {
        String raw = config.tts().provider();
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    /** 当前生效的服务商；未知 id 显式报错（不静默降级到别的服务商）。 */
    public TtsProvider current() {
        TtsProvider p = byId.get(activeId());
        if (p == null) {
            throw new TtsException("未知 TTS provider: " + config.tts().provider()
                    + "（可选：" + String.join(", ", byId.keySet()) + "）");
        }
        return p;
    }

    /** 已注册的服务商清单（管理页下拉用）：id / displayName / active。 */
    public List<Map<String, Object>> catalog() {
        String active = activeId();
        List<Map<String, Object>> out = new ArrayList<>();
        for (TtsProvider p : providers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.id());
            item.put("displayName", p.displayName());
            item.put("active", p.id().equalsIgnoreCase(active));
            out.add(item);
        }
        return out;
    }

    /** 公共并发闸门容量（tts.parallel）。 */
    public int parallel() {
        return config.tts().parallel();
    }

    /** 配置热生效：让每个服务商各自重读自己的配置段；一个失败不阻止其它，错误合并抛出。 */
    public synchronized void applyConfig(NoriConfig fresh) {
        List<String> errors = new ArrayList<>();
        for (TtsProvider p : providers) {
            try {
                p.reload(fresh);
            } catch (RuntimeException e) {
                errors.add(p.id() + ": " + rootMessage(e));
            }
        }
        this.config = fresh;
        if (!errors.isEmpty()) {
            throw new IllegalStateException("TTS 服务商热重载失败：" + String.join("; ", errors));
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }

    /**
     * 用户音量增益百分比（tts.gainPercent）：100 = 原样，上限 400；缺省/0 当 100。
     * 在路由器这一层统一乘，Inworld 与百炼走同一条路，不用各自实现。
     */
    public int gainPercent() {
        int g = config.tts().gainPercent();
        if (g <= 0) {
            return 100;
        }
        return Math.min(g, 400);
    }

    @Override
    public Mono<short[]> synthesize32k(String text, String voice) {
        return current().synthesize32k(text, voice)
                .map(samples -> PcmNormalizer.applyGainShorts(samples, gainPercent()));
    }

    public Mono<byte[]> pcm32kBytes(String text, String voice) {
        return current().pcm32kBytes(text, voice)
                .map(pcm -> PcmNormalizer.applyGain16le(pcm, gainPercent()));
    }

    public Mono<byte[]> wav48kBytes(String text, String voice) {
        return current().wav48kBytes(text, voice)
                .map(wav -> PcmNormalizer.applyGainWav(wav, gainPercent()));
    }

    public Flux<byte[]> streamPcm32k(String text, String voice) {
        int gain = gainPercent();
        return current().streamPcm32k(text, voice)
                .map(chunk -> PcmNormalizer.applyGain16le(chunk, gain));
    }

    /** 当前服务商的诊断信息。 */
    public Map<String, Object> diagnostics() {
        return current().diagnostics();
    }

    /** 当前服务商 id（诊断/健康条目用）。 */
    public String providerId() {
        return current().id();
    }

    /** 当前服务商展示名。 */
    public String providerDisplayName() {
        return current().displayName();
    }
}
