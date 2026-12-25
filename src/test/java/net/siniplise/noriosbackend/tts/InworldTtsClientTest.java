package net.siniplise.noriosbackend.tts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.siniplise.noriosbackend.config.NoriConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

/**
 * Inworld REST 直连客户端：请求形状、鉴权、响应解析、流式行切分、WAV 长度修补、错误分类。
 *
 * <p>全部打**本地假上游**（{@code com.sun.net.httpserver}），不碰真 Inworld：
 * 真调用要花钱、要 key、还要看网络，而这些用例要验的只是"协议发对了、解得对、错了能分辨"。
 */
class InworldTtsClientTest {

    private static HttpServer upstream;
    private static String base;

    private static final AtomicReference<String> lastBody = new AtomicReference<>();
    private static final AtomicReference<String> lastAuth = new AtomicReference<>();
    private static final AtomicReference<String> lastPath = new AtomicReference<>();
    private static final AtomicInteger calls = new AtomicInteger();
    private static final AtomicInteger inFlight = new AtomicInteger();
    private static final AtomicInteger maxInFlight = new AtomicInteger();

    private static volatile int nextStatus = 200;
    /** 接下来 n 次请求强制返回 502（模拟瞬时上游/握手抖动），用于重试用例。 */
    private static final AtomicInteger failNext = new AtomicInteger();
    private static volatile byte[] nextBody = new byte[0];
    private static volatile String nextContentType = "application/json";

    @BeforeAll
    static void startFakeInworld() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newFixedThreadPool(8));
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String bodyText = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastBody.set(bodyText);
            if (bodyText.contains("\"text\":\"slow\"")) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            byte[] payload = nextBody;
            exchange.getResponseHeaders().add("content-type", nextContentType);
            int status = failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? 502 : nextStatus;
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
            } finally {
                inFlight.decrementAndGet();
            }
        });
        upstream.start();
        base = "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    private static InworldTtsClient client(Map<String, String> env) {
        return client(env, 2);
    }

    private static InworldTtsClient client(Map<String, String> env, int parallel) {
        NoriConfig.Tts tts = new NoriConfig.Tts(parallel, 300, true, "Xinyi",
                "inworld", base, "inworld-tts-2", "zh-CN", "STABLE",
                0.95, 0.9, 5_000);
        return new InworldTtsClient(tts, "INWORLD_API_KEY", env::get,
                WebClient.builder().build());
    }

    private static InworldTtsClient client() {
        return client(Map.of("INWORLD_API_KEY", "test-key"));
    }

    /** JSON 响应：audioContent = base64(字节)。 */
    private static byte[] jsonResponse(byte[] audio) {
        String json = "{\"audioContent\":\"" + Base64.getEncoder().encodeToString(audio) + "\"}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    /** 1 秒 48k 单声道 16bit WAV；{@code placeholder=true} 时 RIFF/data 长度写 0xFFFFFFFF。 */
    private static byte[] wav(int sampleRate, int samples, boolean placeholder) {
        ByteBuffer b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII))
                .putInt(placeholder ? -1 : 36 + samples * 2)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII))
                .put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(sampleRate)
                .putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII))
                .putInt(placeholder ? -1 : samples * 2);
        for (int i = 0; i < samples; i++) {
            b.putShort((short) (Math.sin(2 * Math.PI * 440 * i / (double) sampleRate) * 8000));
        }
        return b.array();
    }

    private static byte[] pcm16le(int samples) {
        ByteBuffer b = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) {
            b.putShort((short) (i % 1000));
        }
        return b.array();
    }

    // ── 用例 ──────────────────────────────────────────────────

    @Test
    @DisplayName("内部合成：请求 PCM@32k，响应 base64 PCM 直接转 short[]，鉴权用 Basic <key>")
    void synthesizesPcm32k() {
        nextStatus = 200;
        byte[] pcm = pcm16le(800);
        nextBody = jsonResponse(pcm);

        short[] samples = client().synthesize32k("你好呀", null)
                .block(Duration.ofSeconds(10));

        assertThat(samples).hasSize(800);
        assertThat(lastAuth.get()).isEqualTo("Basic test-key");
        assertThat(lastPath.get()).isEqualTo("/tts/v1/voice");
        var body = json(lastBody.get());
        assertThat(body.path("text").asString()).isEqualTo("你好呀");
        assertThat(body.path("voiceId").asString()).isEqualTo("Xinyi");
        assertThat(body.path("modelId").asString()).isEqualTo("inworld-tts-2");
        assertThat(body.path("audioConfig").path("audioEncoding").asString()).isEqualTo("PCM");
        assertThat(body.path("audioConfig").path("sampleRateHertz").asInt()).isEqualTo(32_000);
        assertThat(body.path("audioConfig").path("speakingRate").asDouble()).isEqualTo(0.95);
        assertThat(body.path("language").asString()).isEqualTo("zh-CN");
        assertThat(body.path("deliveryMode").asString()).isEqualTo("STABLE");
        assertThat(body.path("temperature").asDouble()).isEqualTo(0.9);
    }

    @Test
    @DisplayName("WAV 兼容端点：请求 WAV@48k，并把流式占位的 RIFF/data 长度回填")
    void wavModePatchesLengths() {
        nextStatus = 200;
        nextBody = jsonResponse(wav(48_000, 48_000, true));

        byte[] bytes = client().wav48kBytes("一句", null).block(Duration.ofSeconds(10));

        var body = json(lastBody.get());
        assertThat(body.path("audioConfig").path("audioEncoding").asString()).isEqualTo("WAV");
        assertThat(body.path("audioConfig").path("sampleRateHertz").asInt()).isEqualTo(48_000);
        assertThat(bytes).hasSize(44 + 48_000 * 2);
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(header.getInt(4)).as("RIFF size").isEqualTo(bytes.length - 8);
        // "data" 在 36..40，其长度在 40
        assertThat(new String(bytes, 36, 4, StandardCharsets.US_ASCII)).isEqualTo("data");
        assertThat(header.getInt(40)).as("data size").isEqualTo(48_000 * 2);
    }

    @Test
    @DisplayName("流式：NDJSON 多行 → 逐块 PCM；空行/坏行跳过；Authorization 同样带上")
    void streamsNdjson() {
        nextStatus = 200;
        nextContentType = "application/x-ndjson";
        String part1 = Base64.getEncoder().encodeToString(pcm16le(100));
        String part2 = Base64.getEncoder().encodeToString(pcm16le(50));
        StringBuilder sb = new StringBuilder();
        sb.append("{\"result\":{\"audioContent\":\"").append(part1).append("\"}}\n");
        sb.append("\n");
        sb.append("not-json\n");
        sb.append("{\"result\":{\"audioContent\":\"").append(part2).append("\"}}\n");
        nextBody = sb.toString().getBytes(StandardCharsets.UTF_8);

        List<byte[]> chunks = client().streamPcm32k("流式", null)
                .collectList()
                .block(Duration.ofSeconds(10));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).hasSize(200);
        assertThat(chunks.get(1)).hasSize(100);
        assertThat(lastAuth.get()).isEqualTo("Basic test-key");
        assertThat(lastPath.get()).isEqualTo("/tts/v1/voice:stream");
        var body = json(lastBody.get());
        assertThat(body.path("audioConfig").path("audioEncoding").asString()).isEqualTo("PCM");
        assertThat(body.path("audioConfig").path("sampleRateHertz").asInt()).isEqualTo(32_000);
    }

    @Test
    @DisplayName("NDJSON 行切分：不假设一个网络块=一行（半行缓冲）")
    void splitLinesHandlesSplitChunks() {
        List<String> lines = InworldTtsClient.splitLines(
                        Flux.just("{\"a\":1}\n{\"b\"", ":2}\n\n", "{\"c\":3}"))
                .collectList()
                .block(Duration.ofSeconds(5));
        assertThat(lines).containsExactly("{\"a\":1}", "{\"b\":2}", "{\"c\":3}");
    }

    @Test
    @DisplayName("上游瞬时 502：自动重试一次后拿到音频（不再整句静音）")
    void retriesTransientUpstreamFailure() {
        nextStatus = 200;
        nextContentType = "application/json";
        nextBody = jsonResponse(pcm16le(320));
        failNext.set(1);
        int before = calls.get();

        short[] samples = client().synthesize32k("重试一次", null).block(Duration.ofSeconds(10));

        assertThat(samples).hasSize(320);
        assertThat(calls.get() - before).as("首请求 502，重试成功").isEqualTo(2);
    }

    @Test
    @DisplayName("上游 4xx：不重试，直接失败")
    void doesNotRetryClientError() {
        nextStatus = 400;
        nextContentType = "text/plain";
        nextBody = "bad request".getBytes(StandardCharsets.UTF_8);
        int before = calls.get();

        Throwable error = catchThrowable(() -> client().synthesize32k("不要重试", null).block(Duration.ofSeconds(10)));

        assertThat(error).isInstanceOf(TtsException.class);
        assertThat(error.getMessage()).contains("400");
        assertThat(calls.get() - before).isEqualTo(1);
    }

    @Test
    @DisplayName("上游 5xx：抛 TtsException，带状态码与上游原话，不静默返回空音频")
    void reportsUpstreamError() {
        nextStatus = 502;
        nextContentType = "text/plain";
        nextBody = "boom".getBytes(StandardCharsets.UTF_8);

        Throwable error = catchThrowable(() -> client().synthesize32k("测试").block(Duration.ofSeconds(10)));
        assertThat(error).isInstanceOf(TtsException.class);
        assertThat(error.getMessage()).contains("502").contains("boom");
    }

    @Test
    @DisplayName("没配 key：显式报错并点名环境变量（不静默降级，也不回显任何值）")
    void missingKeyFailsExplicitly() {
        Throwable error = catchThrowable(() -> client(Map.of()).synthesize32k("测试").block(Duration.ofSeconds(5)));
        assertThat(error).isInstanceOf(TtsException.class);
        assertThat(error.getMessage()).contains("INWORLD_API_KEY");
    }

    @Test
    @DisplayName("响应少 audioContent / 空音频：显式失败")
    void rejectsMalformedResponse() {
        nextStatus = 200;
        nextContentType = "application/json";
        nextBody = "{\"oops\":true}".getBytes(StandardCharsets.UTF_8);
        Throwable missing = catchThrowable(() -> client().synthesize32k("测试").block(Duration.ofSeconds(5)));
        assertThat(missing).isInstanceOf(TtsException.class);
        assertThat(missing.getMessage()).contains("audioContent");

        nextBody = "{\"audioContent\":\"\"}".getBytes(StandardCharsets.UTF_8);
        Throwable empty = catchThrowable(() -> client().synthesize32k("测试").block(Duration.ofSeconds(5)));
        assertThat(empty).isInstanceOf(TtsException.class);
    }

    @Test
    @DisplayName("空文本不发起请求（避免无意义的上游调用与计费）")
    void blankTextSendsNothing() {
        int before = calls.get();
        Throwable error = catchThrowable(() -> client().synthesize32k("   ").block(Duration.ofSeconds(5)));
        assertThat(error).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls.get()).isEqualTo(before);
    }

    @Test
    @DisplayName("并发闸门：8880 下线后由客户端唯一限流，并发不超过 tts.parallel")
    void concurrencyGateCapsUpstreamParallelism() {
        nextStatus = 200;
        nextContentType = "application/json";
        nextBody = jsonResponse(pcm16le(10));
        maxInFlight.set(0);
        InworldTtsClient client = client(Map.of("INWORLD_API_KEY", "test-key"), 2);

        reactor.core.publisher.Flux.range(1, 4)
                .flatMap(i -> client.pcm32kBytes("slow", null), 4)
                .then()
                .block(java.time.Duration.ofSeconds(20));

        assertThat(maxInFlight.get()).as("上游实际并发").isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("F3：同时排 3 句，上游同时在飞**恰好** 2 条（闸门挡第三句，不是串行也不是放行）")
    void threeQueuedLinesKeepExactlyTwoInFlight() {
        nextStatus = 200;
        nextContentType = "application/json";
        nextBody = jsonResponse(pcm16le(10));
        maxInFlight.set(0);
        int before = calls.get();
        InworldTtsClient client = client(Map.of("INWORLD_API_KEY", "test-key"), 2);

        // 3 句同时排进来 —— F3 的原始场景（旧链路 Java 闸门 3 × Python 闸门 2 = 实际 2）
        Flux.range(1, 3)
                .flatMap(i -> client.pcm32kBytes("slow", null), 3)
                .then()
                .block(Duration.ofSeconds(20));

        assertThat(maxInFlight.get())
                .as("恰好用满 2 条；=3 说明闸门没生效，=1 说明被意外串行化")
                .isEqualTo(2);
        assertThat(calls.get() - before).as("3 句都要真的合成，不能靠丢请求凑上限").isEqualTo(3);
    }

    @Test
    @DisplayName("F5：缺 key 时整段 WAV 与真流式也显式失败（不是空音频/空流）")
    void missingKeyFailsOnEveryPath() {
        InworldTtsClient client = client(Map.of());

        Throwable wav = catchThrowable(() -> client.wav48kBytes("测试", null).block(Duration.ofSeconds(5)));
        assertThat(wav).isInstanceOf(TtsException.class);
        assertThat(wav.getMessage()).contains("INWORLD_API_KEY");

        // 流式是 Flux：最坏情况是"发个空流就结束"，前端会当成空音频。必须是 error。
        Throwable stream = catchThrowable(() -> client.streamPcm32k("测试", null)
                .collectList()
                .block(Duration.ofSeconds(5)));
        assertThat(stream).isInstanceOf(TtsException.class);
        assertThat(stream.getMessage()).contains("INWORLD_API_KEY");
    }

    @Test
    @DisplayName("健康诊断：只报供应商/参数/密钥是否就绪，绝不回显 key")
    void diagnosticsNeverLeaksKey() {
        var diagnostics = client().diagnostics();
        assertThat(diagnostics).containsEntry("provider", "inworld");
        assertThat(diagnostics).containsEntry("keyConfigured", true);
        assertThat(diagnostics).containsEntry("model", "inworld-tts-2");
        assertThat(diagnostics.toString()).doesNotContain("test-key");
    }

    private static tools.jackson.databind.JsonNode json(String text) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(text);
    }
}
