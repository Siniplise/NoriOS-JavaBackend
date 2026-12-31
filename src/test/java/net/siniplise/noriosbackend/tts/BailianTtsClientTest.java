package net.siniplise.noriosbackend.tts;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.siniplise.noriosbackend.admin.BailianVoiceCloneService;
import net.siniplise.noriosbackend.config.NoriConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 百炼 TTS 客户端的本地假上游测试：不连阿里云，只钉住 HTTP 形状、SSE 拼接/carry、
 * 配置推导、密钥不外泄、热切换与 WAV 头。
 */
class BailianTtsClientTest {

    private static final String SYNTH_PATH = "/api/v1/services/audio/tts/SpeechSynthesizer";
    private static final String AUDIO_PATH = "/audio.pcm";
    private static final String KEY_ENV = "DASHSCOPE_API_KEY";
    private static final String TEST_KEY = "test-key-should-never-appear";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static HttpServer server;
    private static int port;

    private static final AtomicReference<String> synthBody = new AtomicReference<>("");
    private static final AtomicReference<String> synthAuth = new AtomicReference<>();
    private static final AtomicReference<String> synthSseHeader = new AtomicReference<>();
    private static final AtomicReference<String> synthAccept = new AtomicReference<>();
    private static final AtomicInteger synthStatus = new AtomicInteger(200);
    private static final AtomicReference<String> synthResponse = new AtomicReference<>("");
    private static final AtomicReference<String> synthErrorBody = new AtomicReference<>("");
    private static final AtomicReference<String> sseBody = new AtomicReference<>("");

    private static final AtomicReference<String> audioAuth = new AtomicReference<>();
    private static final AtomicInteger audioStatus = new AtomicInteger(200);
    private static final AtomicReference<byte[]> audioBytes = new AtomicReference<>(new byte[0]);
    private static final AtomicReference<String> audioErrorBody = new AtomicReference<>("");
    /** 下载端点收到的原始 URI（未解码），用来钉住预签名 URL 不被二次编码。 */
    private static final AtomicReference<String> audioRawQuery = new AtomicReference<>();
    private static final AtomicReference<String> audioRawPath = new AtomicReference<>();

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", BailianTtsClientTest::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void resetUpstream() {
        synthBody.set("");
        synthAuth.set(null);
        synthSseHeader.set(null);
        synthAccept.set(null);
        synthStatus.set(200);
        synthResponse.set("");
        synthErrorBody.set("");
        sseBody.set("");
        audioAuth.set(null);
        audioStatus.set(200);
        audioBytes.set(new byte[0]);
        audioErrorBody.set("");
        audioRawQuery.set(null);
        audioRawPath.set(null);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (SYNTH_PATH.equals(path)) {
                synthBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                synthAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                synthSseHeader.set(exchange.getRequestHeaders().getFirst("X-DashScope-SSE"));
                synthAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
                boolean sse = "enable".equals(synthSseHeader.get());
                int status = synthStatus.get();
                String body = status >= 400 ? synthErrorBody.get()
                        : sse ? sseBody.get() : synthResponse.get();
                byte[] out = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type",
                        sse ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(status, out.length);
                exchange.getResponseBody().write(out);
            } else if (AUDIO_PATH.equals(path)) {
                audioRawQuery.set(exchange.getRequestURI().getRawQuery());
                audioRawPath.set(exchange.getRequestURI().getRawPath());
                audioAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                int status = audioStatus.get();
                byte[] out = status >= 400
                        ? audioErrorBody.get().getBytes(StandardCharsets.UTF_8)
                        : audioBytes.get();
                exchange.getResponseHeaders().set("Content-Type",
                        status >= 400 ? "application/json" : "audio/pcm");
                exchange.sendResponseHeaders(status, out.length);
                exchange.getResponseBody().write(out);
            } else {
                byte[] out = "not found".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(404, out.length);
                exchange.getResponseBody().write(out);
            }
        } finally {
            exchange.close();
        }
    }

    // ── 配置与客户端构造 ─────────────────────────────────────────

    private static String base() {
        return "http://127.0.0.1:" + port;
    }

    private static NoriConfig.Tts tts(String baseUrl, String workspace, String voice) {
        return tts(baseUrl, workspace, voice, "qwen-audio-3.1-tts-plus", "zh", "", false, false);
    }

    private static NoriConfig.Tts tts(String baseUrl, String workspace, String voice, String model,
                                      String language, String instruction,
                                      boolean enableSsml, boolean markdownFilter) {
        return new NoriConfig.Tts(2, 0, false, "bailian", 5000, null,
                new NoriConfig.Bailian(baseUrl, workspace, model, voice, language,
                        1.0, 1.0, 50, instruction, enableSsml, markdownFilter, KEY_ENV), 100);
    }

    private static NoriConfig fullConfig(NoriConfig.Tts tts) {
        return new NoriConfig(
                new NoriConfig.Ports(4183, 4184),
                new NoriConfig.Paths("", "", ""),
                new NoriConfig.Secrets("DEEPSEEK_API_KEY"),
                new NoriConfig.Llm("", "", 30000, false),
                tts,
                new NoriConfig.Script("", "", false, 0),
                new NoriConfig.Speech(9000, 0),
                new NoriConfig.Touch(false, false),
                new NoriConfig.Memory("", "", 3),
                new NoriConfig.Save("", false, 3),
                new NoriConfig.Obs("", false));
    }

    private static BailianTtsClient client(NoriConfig.Tts tts, String key) {
        Function<String, String> env = key == null
                ? name -> null
                : name -> KEY_ENV.equals(name) ? key : null;
        return new BailianTtsClient(tts, env, WebClient.builder().build());
    }

    private static BailianTtsClient clientWithEnv(NoriConfig.Tts tts, Function<String, String> env) {
        return new BailianTtsClient(tts, env, WebClient.builder().build());
    }

    // ── 样本工具 ────────────────────────────────────────────────

    private static byte[] pcm(int... samples) {
        ByteBuffer buffer = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int sample : samples) {
            buffer.putShort((short) sample);
        }
        return buffer.array();
    }

    private static String audioUrlResponse() {
        return audioUrlResponse(base() + AUDIO_PATH);
    }

    /** 自定义 output.audio.url（例如带已编码 query 的预签名地址）。 */
    private static String audioUrlResponse(String audioUrl) {
        return "{\"request_id\":\"req-1\",\"usage\":{\"characters\":4},"
                + "\"output\":{\"audio\":{\"url\":\"" + audioUrl + "\"}}}";
    }

    private static String sseLine(String payload) {
        return "data:" + payload + "\n\n";
    }

    private static String b64(byte... bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    // ── 非流式 ──────────────────────────────────────────────────

    @Test
    void nonStreamingDownloadsAudioUrlAndNormalizes() throws Exception {
        byte[] raw = pcm(1000, -1000, 2000, -2000, 1500, -1500);
        audioBytes.set(raw);
        synthResponse.set(audioUrlResponse());

        BailianTtsClient client = client(tts(base(), "", "voice-default"), TEST_KEY);
        byte[] pcm = client.pcm32kBytes("你好呀", null).block(Duration.ofSeconds(5));

        // 响应里没有 data，必须走 output.audio.url 二次下载，再归一化响度
        assertThat(pcm).isEqualTo(PcmNormalizer.normalize16le(raw));
        assertThat(synthAuth.get()).isEqualTo("Bearer " + TEST_KEY);
        assertThat(synthSseHeader.get()).isNull();
        assertThat(audioAuth.get()).isNull();

        JsonNode sent = MAPPER.readTree(synthBody.get());
        assertThat(sent.path("model").asString()).isEqualTo("qwen-audio-3.1-tts-plus");
        JsonNode input = sent.path("input");
        assertThat(input.path("text").asString()).isEqualTo("你好呀");
        assertThat(input.path("voice").asString()).isEqualTo("voice-default");
        assertThat(input.path("format").asString()).isEqualTo("pcm");
        assertThat(input.path("sample_rate").asInt()).isEqualTo(32000);
        assertThat(input.path("volume").asInt()).isEqualTo(50);
        assertThat(input.path("rate").asDouble()).isEqualTo(1.0);
        assertThat(input.path("pitch").asDouble()).isEqualTo(1.0);
        assertThat(input.path("language_hints").get(0).asString()).isEqualTo("zh");
        assertThat(input.has("instruction")).isFalse();
        assertThat(input.has("enable_ssml")).isFalse();
        assertThat(input.has("enable_markdown_filter")).isFalse();
    }

    @Test
    void presignedAudioUrlEncodedQueryIsNotDoubleEncoded() throws Exception {
        // 预签名 URL 自带 %2F/%3D；若再经 .uri(String) 编码一次会变成 %252F/%253D，OSS 签名失配
        byte[] raw = pcm(1200, -1200, 800, -800);
        audioBytes.set(raw);
        String signedQuery = "x=abc%2Fdef%3D%3D";
        synthResponse.set(audioUrlResponse(base() + AUDIO_PATH + "?" + signedQuery));

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        byte[] pcm = client.pcm32kBytes("你好", null).block(Duration.ofSeconds(5));

        assertThat(pcm).isEqualTo(PcmNormalizer.normalize16le(raw));
        assertThat(audioRawQuery.get()).isEqualTo(signedQuery);
        assertThat(audioRawQuery.get()).doesNotContain("%25");
        assertThat(audioRawPath.get()).isEqualTo(AUDIO_PATH);
    }

    @Test
    void voiceArgumentOverridesConfiguredDefault() throws Exception {
        audioBytes.set(pcm(1000, -1000));
        synthResponse.set(audioUrlResponse());

        BailianTtsClient client = client(tts(base(), "", "voice-default"), TEST_KEY);
        client.pcm32kBytes("hi", "voice-override").block(Duration.ofSeconds(5));

        JsonNode input = MAPPER.readTree(synthBody.get()).path("input");
        assertThat(input.path("voice").asString()).isEqualTo("voice-override");
    }

    @Test
    void synthesize32kDecodesLittleEndianShorts() throws Exception {
        audioBytes.set(pcm(1000, -1000, 2000, -2000));
        synthResponse.set(audioUrlResponse());

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        short[] samples = client.synthesize32k("hi", null).block(Duration.ofSeconds(5));

        byte[] normalized = PcmNormalizer.normalize16le(pcm(1000, -1000, 2000, -2000));
        assertThat(samples).hasSize(4);
        assertThat(samples[0]).isEqualTo((short) ((normalized[0] & 0xff) | (normalized[1] << 8)));
    }

    @Test
    void httpErrorStatusSurfacesStatusAndBody() {
        synthStatus.set(400);
        synthErrorBody.set("{\"code\":\"InvalidParameter\",\"message\":\"bad voice\"}");

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("百炼 TTS 返回 400")
                .hasMessageContaining("bad voice");
    }

    @Test
    void audioDownloadFailureSurfacesStatus() {
        synthResponse.set(audioUrlResponse());
        audioStatus.set(500);
        audioErrorBody.set("boom");

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("百炼 TTS 音频下载失败 500");
    }

    @Test
    void errorCodeInJsonResponseIsReported() {
        synthResponse.set("{\"code\":\"Throttling\",\"message\":\"too many requests\"}");

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("Throttling")
                .hasMessageContaining("too many requests");
    }

    // ── 流式 ────────────────────────────────────────────────────

    @Test
    void streamingEmitsChunksAndCarriesOddByte() throws Exception {
        sseBody.set(
                sseLine("{\"output\":{\"type\":\"sentence-synthesis\",\"audio\":{\"data\":\""
                        + b64((byte) 1, (byte) 2, (byte) 3) + "\"}},\"usage\":{\"characters\":3}}")
                        + sseLine("{\"output\":{\"type\":\"sentence-synthesis\",\"audio\":{\"data\":\""
                        + b64((byte) 4, (byte) 5) + "\"}}}")
                        + sseLine("{\"output\":{\"type\":\"sentence-synthesis\",\"finish_reason\":\"stop\"},"
                        + "\"usage\":{\"characters\":5}}"));

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        List<byte[]> chunks = client.streamPcm32k("你好", null).collectList().block(Duration.ofSeconds(5));

        // 第一片 3 字节：发 {1,2}，留 {3}；第二片 {4,5} 与 carry 拼成 {3,4,5}：发 {3,4}，留 {5}
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).containsExactly((byte) 1, (byte) 2);
        assertThat(chunks.get(1)).containsExactly((byte) 3, (byte) 4);

        assertThat(synthSseHeader.get()).isEqualTo("enable");
        assertThat(synthAccept.get()).contains("text/event-stream");
        assertThat(synthAuth.get()).isEqualTo("Bearer " + TEST_KEY);
        JsonNode input = MAPPER.readTree(synthBody.get()).path("input");
        assertThat(input.path("format").asString()).isEqualTo("pcm");
        assertThat(input.path("sample_rate").asInt()).isEqualTo(32000);
    }

    @Test
    void streamingWithoutStopIsTreatedAsInterrupted() {
        sseBody.set(sseLine("{\"output\":{\"type\":\"sentence-synthesis\",\"audio\":{\"data\":\""
                + b64((byte) 1, (byte) 2) + "\"}}}"));

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.streamPcm32k("你好", null).collectList().block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("流式响应中断");
    }

    @Test
    void streamingRejectsBlankText() {
        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.streamPcm32k("   ", null).collectList().block(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("text 不能为空");
    }

    @Test
    void streamingHttpErrorSurfacesStatus() {
        synthStatus.set(401);
        synthErrorBody.set("{\"message\":\"unauthorized\"}");

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.streamPcm32k("你好", null).collectList().block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("百炼 TTS 返回 401");
    }

    // ── 配置推导 / 报错 / 诊断 / 热切换 ───────────────────────────

    @Test
    void workspaceDerivesBaseUrlAndDiagnosticsNeverExposeKey() {
        synthResponse.set(audioUrlResponse());
        audioBytes.set(pcm(1000, -1000));
        BailianTtsClient client = client(tts("", "ws-test", "v"), TEST_KEY);

        Map<String, Object> diag = client.diagnostics();
        assertThat(diag.get("provider")).isEqualTo("bailian");
        assertThat(diag.get("baseUrl")).isEqualTo("https://ws-test.cn-beijing.maas.aliyuncs.com");
        assertThat(diag.get("workspace")).isEqualTo("ws-test");
        assertThat(diag.get("keyConfigured")).isEqualTo(true);
        assertThat(diag.values()).noneMatch(value -> String.valueOf(value).contains(TEST_KEY));
        assertThat(diag.keySet()).doesNotContain("key", "apiKey", "keyEnv");
    }

    @Test
    void baseUrlTrailingSlashIsTrimmed() {
        synthResponse.set("{\"request_id\":\"r\",\"output\":{\"audio\":{\"url\":\""
                + base() + AUDIO_PATH + "\"}}}");
        audioBytes.set(pcm(1000, -1000));

        BailianTtsClient client = client(tts(base() + "/", "", "v"), TEST_KEY);
        client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5));

        assertThat(client.diagnostics().get("baseUrl")).isEqualTo(base());
    }

    @Test
    void missingBaseUrlAndWorkspaceFailsExplicitly() {
        BailianTtsClient client = client(tts("", "", "v"), TEST_KEY);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("未配置 baseUrl/workspace");
        assertThat(client.diagnostics().get("baseUrl")).isEqualTo("<未配置>");
    }

    @Test
    void missingVoiceFailsExplicitly() {
        BailianTtsClient client = client(tts(base(), "", ""), TEST_KEY);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("未配置音色");
    }

    @Test
    void missingKeyFailsExplicitly() {
        BailianTtsClient client = client(tts(base(), "", "v"), null);
        assertThatThrownBy(() -> client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5)))
                .isInstanceOf(TtsException.class)
                .hasMessageContaining("TTS 密钥不可用");
    }

    @Test
    void reloadSwitchesVoiceModelAndOptionalFieldsLive() throws Exception {
        BailianTtsClient client = client(tts(base(), "", "voice-old"), TEST_KEY);
        assertThat(client.diagnostics().get("voice")).isEqualTo("voice-old");

        client.reload(fullConfig(tts(base(), "", "voice-new", "qwen-audio-3.1-tts-plus-v2",
                "en", "轻柔一点", true, true)));

        Map<String, Object> diag = client.diagnostics();
        assertThat(diag.get("voice")).isEqualTo("voice-new");
        assertThat(diag.get("model")).isEqualTo("qwen-audio-3.1-tts-plus-v2");
        assertThat(diag.get("language")).isEqualTo("en");
        assertThat(diag.get("keyConfigured")).isEqualTo(true);

        audioBytes.set(pcm(1000, -1000));
        synthResponse.set(audioUrlResponse());
        client.pcm32kBytes("hi", null).block(Duration.ofSeconds(5));

        JsonNode sent = MAPPER.readTree(synthBody.get());
        assertThat(sent.path("model").asString()).isEqualTo("qwen-audio-3.1-tts-plus-v2");
        JsonNode input = sent.path("input");
        assertThat(input.path("voice").asString()).isEqualTo("voice-new");
        assertThat(input.path("instruction").asString()).isEqualTo("轻柔一点");
        assertThat(input.path("language_hints").get(0).asString()).isEqualTo("en");
        assertThat(input.path("enable_ssml").asBoolean()).isTrue();
        assertThat(input.path("enable_markdown_filter").asBoolean()).isTrue();
    }

    // ── WAV 输出 ────────────────────────────────────────────────

    @Test
    void wav48kHasRiffHeaderAndResamplesFrom32k() throws Exception {
        audioBytes.set(pcm(1000, -1000, 2000, -2000));
        synthResponse.set(audioUrlResponse());

        BailianTtsClient client = client(tts(base(), "", "v"), TEST_KEY);
        byte[] wav = client.wav48kBytes("hi", null).block(Duration.ofSeconds(5));
        assertThat(wav).isNotNull();

        // 4 个 32k 样本 → 6 个 48k 样本 → 12 字节数据 + 44 字节头
        assertThat(wav.length).isEqualTo(44 + 12);
        ByteBuffer buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(new String(wav, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("RIFF");
        assertThat(buf.getInt(4)).isEqualTo(wav.length - 8);
        assertThat(new String(wav, 8, 4, StandardCharsets.US_ASCII)).isEqualTo("WAVE");
        assertThat(new String(wav, 12, 4, StandardCharsets.US_ASCII)).isEqualTo("fmt ");
        assertThat(buf.getInt(16)).isEqualTo(16);
        assertThat(buf.getShort(20)).isEqualTo((short) 1);
        assertThat(buf.getShort(22)).isEqualTo((short) 1);
        assertThat(buf.getInt(24)).isEqualTo(48000);
        assertThat(buf.getInt(28)).isEqualTo(96000);
        assertThat(buf.getShort(32)).isEqualTo((short) 2);
        assertThat(buf.getShort(34)).isEqualTo((short) 16);
        assertThat(new String(wav, 36, 4, StandardCharsets.US_ASCII)).isEqualTo("data");
        assertThat(buf.getInt(40)).isEqualTo(12);
    }

    @Test
    void wav48kFromPcm32kDoublesSampleCountFor48k() {
        // 100 个 32k 样本 → 150 个 48k 样本 → 300 字节数据
        byte[] pcm32k = new byte[200];
        byte[] wav = BailianTtsClient.wav48kFromPcm32k(pcm32k);
        assertThat(wav.length).isEqualTo(44 + 300);
        assertThat(ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40)).isEqualTo(300);
    }

    // ── 克隆服务的本地校验（不连上游） ───────────────────────────

    @Test
    void cloneServiceValidatesInputsBeforeAnyNetworkCall() throws Exception {
        BailianVoiceCloneService service = new BailianVoiceCloneService(
                name -> KEY_ENV.equals(name) ? TEST_KEY : null);
        Path temp = Files.createTempFile("bailian-clone", ".wav");
        try {
            NoriConfig withWorkspace = fullConfig(tts(base(), "ws-test", "v"));
            NoriConfig withoutWorkspace = fullConfig(tts(base(), "", "v"));

            assertThatThrownBy(() -> service.createVoiceBlocking(null, temp.toString(), "abc",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("缺少 Nori 配置");
            assertThatThrownBy(() -> service.createVoiceBlocking(withWorkspace, temp.toString(), "  ",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("prefix 不能为空");
            assertThatThrownBy(() -> service.createVoiceBlocking(withWorkspace, temp.toString(), "bad_prefix",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("prefix 只能由 1~10 位字母或数字组成");
            assertThatThrownBy(() -> service.createVoiceBlocking(withWorkspace, "  ", "abc",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("audioFile 不能为空");
            assertThatThrownBy(() -> service.createVoiceBlocking(withWorkspace,
                    temp.toString() + ".missing", "abc", "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("克隆音频文件不存在");
            assertThatThrownBy(() -> service.createVoiceBlocking(withoutWorkspace, temp.toString(), "abc",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("需要 workspace");

            BailianVoiceCloneService noKey = new BailianVoiceCloneService(name -> null);
            assertThatThrownBy(() -> noKey.createVoiceBlocking(withWorkspace, temp.toString(), "abc",
                    "", "", 0, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("TTS 密钥不可用");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Test
    void cloneServiceTreatsRemoteUrlsAsAlreadyAvailable() {
        // http(s) 地址不做本地存在性检查，应进入 SDK 调用阶段；缺 key 时在密钥校验处失败
        BailianVoiceCloneService noKey = new BailianVoiceCloneService(name -> null);
        NoriConfig config = fullConfig(tts(base(), "ws-test", "v"));
        assertThatThrownBy(() -> noKey.createVoiceBlocking(config,
                "https://example.com/sample.wav", "abc", "", "", 0, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TTS 密钥不可用");
    }
}
