package net.siniplise.noriosbackend.admin;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.alibaba.dashscope.DashScopeClient;
import com.alibaba.dashscope.RequestOptions;
import com.alibaba.dashscope.errors.DashScopeException;
import com.alibaba.dashscope.resources.oss.OssMediaUpload;
import com.alibaba.dashscope.resources.oss.OssUploader;
import com.alibaba.dashscope.transport.HttpTransport;
import com.alibaba.dashscope.types.audio.Voice;
import com.alibaba.dashscope.types.audio.VoiceCreateParams;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.config.SecretRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 百炼音色克隆（{@code dashscope-sdk-java} 3.0.2 的 {@code client.audio().voices().create}）。
 *
 * <p>本地音频由 SDK 的 {@code OssMediaUpload} 先上传到百炼 OSS 换成 {@code oss://} 再提交；
 * 返回的 {@code voiceId} 即后续合成要填的 {@code tts.bailian.voice}。
 *
 * <p>阻塞的 SDK 调用放在 {@link Schedulers#boundedElastic()} 上执行，不堵 WebFlux 事件循环。
 * 失败按参数校验（{@link IllegalArgumentException}，控制器映射 400）与上游失败
 * （{@link IllegalStateException}，控制器映射 502）区分；日志与异常只带 request_id / voiceId，
 * 不带密钥、不带上传 URL。
 */
@Component
public class BailianVoiceCloneService {

    private static final Logger log = LoggerFactory.getLogger(BailianVoiceCloneService.class);

    static final String DEFAULT_KEY_ENV = "DASHSCOPE_API_KEY";
    static final String DEFAULT_TARGET_MODEL = "qwen-audio-3.1-tts-plus";
    static final double DEFAULT_PROMPT_AUDIO_LENGTH = 30.0;
    static final double MIN_PROMPT_AUDIO_LENGTH = 3.0;
    static final double MAX_PROMPT_AUDIO_LENGTH = 30.0;
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[A-Za-z0-9]{1,10}$");

    /** 克隆结果（只带页面/日志需要的外部可见标识）。 */
    public record VoiceCreated(String voiceId, String requestId) {
    }

    private final Function<String, String> env;

    /** 生产装配：密钥只从进程环境变量读。 */
    @Autowired
    public BailianVoiceCloneService() {
        this(System::getenv);
    }

    /** 可注入版本（测试用假 env）。 */
    public BailianVoiceCloneService(Function<String, String> env) {
        this.env = env;
    }

    /**
     * 克隆一个音色。
     *
     * @param config             当前 Nori 配置（读 {@code tts.bailian}：workspace / model / keyEnv）
     * @param audioFile          克隆音频：本地路径、{@code file://}、{@code http(s)://} 或 {@code oss://}
     * @param prefix             音色名前缀（1~10 位字母或数字）
     * @param targetModel        目标音色模型；空则用配置 model，再空用默认模型
     * @param languageHint       样本语种提示（如 {@code zh}）；空则不下发该字段
     * @param maxPromptAudioLength 预处理后用于复刻的参考音频最长秒数；{@code <= 0} 用 30，夹到 [3, 30]
     * @param enablePreprocess   是否开启音频预处理（降噪/增强/音量规整）
     */
    public Mono<VoiceCreated> createVoice(NoriConfig config, String audioFile, String prefix,
                                          String targetModel, String languageHint,
                                          double maxPromptAudioLength, boolean enablePreprocess) {
        NoriConfig resolvedConfig = config == null ? null : config;
        return Mono.fromCallable(() -> createVoiceBlocking(resolvedConfig, audioFile, prefix, targetModel,
                        languageHint, maxPromptAudioLength, enablePreprocess))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 同步执行体（单测可直接调用；异常语义同 {@link #createVoice}）。 */
    public VoiceCreated createVoiceBlocking(NoriConfig config, String audioFile, String prefix,
                                     String targetModel, String languageHint,
                                     double maxPromptAudioLength, boolean enablePreprocess) {
        if (config == null) {
            throw new IllegalArgumentException("缺少 Nori 配置");
        }
        NoriConfig.Bailian bailian = config.tts().bailian();
        if (bailian == null) {
            throw new IllegalArgumentException("缺少 tts.bailian 配置段");
        }
        String normalizedPrefix = trim(prefix);
        if (normalizedPrefix.isEmpty()) {
            throw new IllegalArgumentException("prefix 不能为空");
        }
        if (!PREFIX_PATTERN.matcher(normalizedPrefix).matches()) {
            throw new IllegalArgumentException("prefix 只能由 1~10 位字母或数字组成（当前：" + normalizedPrefix + "）");
        }
        String audio = trim(audioFile);
        if (audio.isEmpty()) {
            throw new IllegalArgumentException("audioFile 不能为空");
        }
        requireExistingLocalFile(audio);
        String workspace = trim(bailian.workspace());
        if (workspace.isEmpty()) {
            throw new IllegalArgumentException("百炼音色克隆需要 workspace：请在 tts.bailian.workspace 里填业务空间 ID");
        }
        String key = apiKey(trim(bailian.keyEnv()));
        String model = firstNonBlank(trim(targetModel), trim(bailian.model()), DEFAULT_TARGET_MODEL);
        String lang = trim(languageHint);
        double promptSeconds = maxPromptAudioLength <= 0
                ? DEFAULT_PROMPT_AUDIO_LENGTH
                : Math.max(MIN_PROMPT_AUDIO_LENGTH, Math.min(MAX_PROMPT_AUDIO_LENGTH, maxPromptAudioLength));
        try (DashScopeClient client = DashScopeClient.builder()
                .apiKey(key)
                .workspace(workspace)
                .build()) {
            String uploadedUrl;
            boolean ossResolve;
            try (HttpTransport transport = new HttpTransport(client.config())) {
                OssMediaUpload upload = new OssMediaUpload(
                        new OssUploader(transport), model, RequestOptions.NONE);
                uploadedUrl = (String) upload.process(audio);
                ossResolve = upload.isOssResolve();
            }
            RequestOptions options = ossResolve
                    ? RequestOptions.builder()
                            .header(OssMediaUpload.RESOLVE_HEADER, OssMediaUpload.RESOLVE_ENABLE)
                            .build()
                    : RequestOptions.NONE;
            VoiceCreateParams.Builder params = VoiceCreateParams.builder()
                    .targetModel(model)
                    .prefix(normalizedPrefix)
                    .url(uploadedUrl)
                    .maxPromptAudioLength(promptSeconds)
                    .extraInput(Map.of("enable_preprocess", enablePreprocess));
            if (!lang.isEmpty()) {
                params.languageHints(List.of(lang));
            }
            Voice voice = client.audio().voices().create(params.build(), options);
            log.info("tts: 百炼音色克隆完成 request_id={} voiceId={}",
                    voice.getRequestId(), voice.getVoiceId());
            return new VoiceCreated(voice.getVoiceId(), voice.getRequestId());
        } catch (RuntimeException e) {
            throw new IllegalStateException(describeFailure(e));
        }
    }

    private String apiKey(String keyEnv) {
        try {
            return SecretRef.resolve(env, firstNonBlank(keyEnv, DEFAULT_KEY_ENV));
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException("TTS 密钥不可用：" + e.getMessage());
        }
    }

    /** 本地路径（或 file://）必须存在；http(s):// / oss:// 交给 SDK 直接拉/引用。 */
    private static void requireExistingLocalFile(String audioFile) {
        String lower = audioFile.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("oss://")) {
            return;
        }
        Path path;
        try {
            path = lower.startsWith("file://") ? Path.of(URI.create(audioFile)) : Path.of(audioFile);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("audioFile 不是合法路径或 URL：" + audioFile);
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("克隆音频文件不存在：" + audioFile);
        }
    }

    /** 把 SDK 异常翻成一句能看懂的话（带 code / HTTP 状态 / request_id，不带上传 URL）。 */
    private static String describeFailure(Throwable err) {
        for (Throwable cur = err; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            if (cur instanceof DashScopeException dse) {
                StringBuilder sb = new StringBuilder("百炼音色克隆失败");
                if (dse.getCode() != null && !dse.getCode().isBlank()) {
                    sb.append(' ').append(dse.getCode());
                }
                if (dse.getStatusCode() != null) {
                    sb.append("（HTTP ").append(dse.getStatusCode()).append("）");
                }
                if (dse.getMessage() != null && !dse.getMessage().isBlank()) {
                    sb.append("：").append(shorten(dse.getMessage()));
                }
                if (dse.getRequestId() != null && !dse.getRequestId().isBlank()) {
                    sb.append("（request_id=").append(dse.getRequestId()).append("）");
                }
                return sb.toString();
            }
        }
        String message = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
        return "百炼音色克隆失败：" + shorten(message);
    }

    private static String shorten(String text) {
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
