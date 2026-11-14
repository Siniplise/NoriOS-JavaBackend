package net.siniplise.noriosbackend.speech;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.tts.InworldTtsClient;
import net.siniplise.noriosbackend.tts.TtsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /nori-tts} —— 给前端 shim（{@code nori-game-voice.js}）用的 TTS 同源端点。
 *
 * <h2>两种模式</h2>
 * <table border="1">
 *   <caption>模式</caption>
 *   <tr><th>请求</th><th>provider=inworld（默认）</th><th>provider=http（回退）</th></tr>
 *   <tr><td>{@code ?stream=1}</td>
 *       <td>Java 直连 {@code /tts/v1/voice:stream}，裸 PCM@32k **来一块转一块**</td>
 *       <td>转发到外部桥 {@code /tts.stream}</td></tr>
 *   <tr><td>默认</td><td>Java 直连合成 WAV@48k</td><td>转发到外部桥 {@code /tts}</td></tr>
 * </table>
 *
 * <p><b>为什么 stream 模式绝不能 buffer</b>：走 WAV 时上游必须收完整段才能回填 RIFF 长度，
 * 首响≈整段合成完；走裸 PCM 首块只要 0.5s 级。一旦在中间攒齐再发，这个优势就没了。
 *
 * <p><b>并发闸门</b>：前端 shim 与台词队列共用同一份候选额度（{@code tts.parallel}），
 * 拿不到就等（不拒绝）——拒了就是"这句没声音"，等只是慢一点。
 *
 * <h2>provider=http 的兼容承诺</h2>
 * 回退路径的请求体**原样转发**（不解析、不改写），与旧行为完全一致；
 * 只有 inworld 直连模式才需要解析 {@code {"text","voice"}}。
 */
@RestController
@RequestMapping("/nori-tts")
public class NoriTtsProxyController {

    private static final Logger log = LoggerFactory.getLogger(NoriTtsProxyController.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 与旧 Python 桥一致：单次合成上限（有效字符另算，这里先用原始长度兜底）。 */
    private static final int MAX_TEXT_CHARS = 2000;

    /** 外部桥转发超时（与 Node 版默认一致）。 */
    private static final Duration BRIDGE_TIMEOUT = Duration.ofMillis(25_000);

    private final boolean inworldProvider;
    private final InworldTtsClient inworld;
    private final String bridgeBase;
    private final int timeoutMs;
    private final int totalParallel;
    private final Semaphore lock;
    private final WebClient bridgeClient = WebClient.builder().build();

    public NoriTtsProxyController(ConfigLoader.Loaded loaded, InworldTtsClient inworld) {
        String provider = loaded.config().tts().provider();
        this.inworldProvider = !"http".equalsIgnoreCase(provider);
        this.inworld = inworld;
        String base = loaded.config().upstreams().tts();
        this.bridgeBase = (base == null || base.isBlank())
                ? "http://127.0.0.1:8880" : base.replaceAll("/+$", "");
        this.timeoutMs = loaded.config().tts().timeoutMs() <= 0
                ? 20_000 : loaded.config().tts().timeoutMs();
        this.totalParallel = Math.max(1, loaded.config().tts().parallel());
        this.lock = new Semaphore(totalParallel);
        log.info("tts: /nori-tts provider={}（{}；并发上限 {}）",
                inworldProvider ? "inworld(Java 直连)" : "http(外部桥 " + bridgeBase + ")",
                inworldProvider ? "stream=PCM@32k / wav=WAV@48k" : "原样转发",
                totalParallel);
    }

    @PostMapping
    public Mono<Void> tts(ServerWebExchange exchange) {
        return inworldProvider ? synthesizeLocally(exchange) : forward(exchange);
    }

    /** 运维健康端点：只报供应商/参数/密钥是否就绪，不回显密钥。 */
    @GetMapping("/health")
    public Mono<Map<String, Object>> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "nori-tts");
        if (inworldProvider) {
            out.putAll(inworld.diagnostics());
        } else {
            out.put("provider", "http");
            out.put("bridge", bridgeBase);
        }
        out.put("parallel", totalParallel);
        return Mono.just(out);
    }

    // ── Java 直连（provider=inworld）──────────────────────────

    private Mono<Void> synthesizeLocally(ServerWebExchange exchange) {
        boolean stream = hasStreamParam(exchange.getRequest());
        return readBody(exchange)
                .flatMap(bodyText -> {
                    JsonNode body;
                    try {
                        body = MAPPER.readTree(bodyText);
                    } catch (RuntimeException e) {
                        return failJson(exchange, HttpStatus.BAD_REQUEST, "bad json");
                    }
                    if (!body.isObject()) {
                        return failJson(exchange, HttpStatus.BAD_REQUEST, "body must be an object");
                    }
                    String text = body.path("text").asString("").strip();
                    String voice = body.path("voice").asString("").strip();
                    if (text.isEmpty()) {
                        return failJson(exchange, HttpStatus.BAD_REQUEST, "empty text");
                    }
                    if (text.length() > MAX_TEXT_CHARS) {
                        return failJson(exchange, HttpStatus.PAYLOAD_TOO_LARGE,
                                "text too long (max " + MAX_TEXT_CHARS + ")");
                    }
                    return Mono.fromCallable(() -> lock.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS))
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMap(acquired -> {
                                if (!acquired) {
                                    return failJson(exchange, HttpStatus.SERVICE_UNAVAILABLE, "tts busy");
                                }
                                Mono<Void> work = stream
                                        ? streamOut(exchange, text, voice)
                                        : wavOut(exchange, text, voice);
                                return work.doFinally(signal -> lock.release());
                            });
                });
    }

    private Mono<Void> wavOut(ServerWebExchange exchange, String text, String voice) {
        ServerHttpResponse out = exchange.getResponse();
        return inworld.wav48kBytes(text, voice)
                .timeout(Duration.ofMillis(timeoutMs))
                .flatMap(bytes -> {
                    out.setStatusCode(HttpStatus.OK);
                    out.getHeaders().setContentType(MediaType.parseMediaType("audio/wav"));
                    out.getHeaders().set("access-control-allow-origin", "*");
                    out.getHeaders().setCacheControl("no-store");
                    out.getHeaders().setContentLength(bytes.length);
                    return out.writeWith(Mono.just(out.bufferFactory().wrap(bytes)));
                })
                .onErrorResume(error -> {
                    log.warn("tts: 整段合成失败: {}", error.toString());
                    return failJson(exchange, HttpStatus.BAD_GATEWAY, "tts: " + message(error));
                });
    }

    private Mono<Void> streamOut(ServerWebExchange exchange, String text, String voice) {
        ServerHttpResponse out = exchange.getResponse();
        // ★ 关键顺序（PARALLEL_LANES §1.4）：**先拿到第一块，再写响应头**。
        //   否则上游 401/429 会先变成 200，然后客户端看到"半截音频"——比 502 更难查。
        //   switchOnFirst 在收到第一个信号时才决定：有值 ⇒ 设头并继续；出错 ⇒ 不设头，走 502。
        Flux<DataBuffer> body = inworld.streamPcm32k(text, voice)
                .timeout(Duration.ofMillis(timeoutMs))
                .switchOnFirst((signal, flux) -> {
                    if (signal.hasError()) {
                        return Flux.error(signal.getThrowable());
                    }
                    if (!signal.hasValue()) {
                        // 上游一块都没有：不写头，交给外面回 502（"空音频"是失败）
                        return Flux.error(new TtsException("Inworld TTS 没有返回任何音频"));
                    }
                    out.setStatusCode(HttpStatus.OK);
                    out.getHeaders().setContentType(MediaType.parseMediaType("audio/l16"));
                    out.getHeaders().set("x-nori-encoding", "pcm");
                    out.getHeaders().set("x-nori-sample-rate", "32000");
                    out.getHeaders().set("access-control-allow-origin", "*");
                    out.getHeaders().setCacheControl("no-store");
                    byte[] first = signal.get();
                    return Flux.concat(
                            Flux.just(out.bufferFactory().wrap(first)),
                            flux.map(bytes -> out.bufferFactory().wrap(bytes)));
                });
        return out.writeWith(body).onErrorResume(error -> {
            if (out.isCommitted()) {
                // 头已发 ⇒ 只能截断（与旧 Python 桥、以及"一旦开写不能回 4xx"的语义一致）
                log.warn("tts: 流式合成中断（响应已提交，截断）: {}", error.toString());
                return Mono.empty();
            }
            log.warn("tts: 流式合成失败（未提交，回 502）: {}", error.toString());
            return failJson(exchange, HttpStatus.BAD_GATEWAY, "tts: " + message(error));
        });
    }

    private Mono<String> readBody(ServerWebExchange exchange) {
        return DataBufferUtils.join(exchange.getRequest().getBody())
                .map(buffer -> {
                    try {
                        return buffer.toString(StandardCharsets.UTF_8);
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .defaultIfEmpty("");
    }

    // ── 外部桥转发（provider=http）────────────────────────────

    private Mono<Void> forward(ServerWebExchange exchange) {
        boolean stream = hasStreamParam(exchange.getRequest());
        String url = bridgeBase + (stream ? "/tts.stream" : "/tts");

        // ★ 必须丢到 boundedElastic：tryAcquire 会阻塞，在事件循环上等就把整个服务卡住了
        return Mono.fromCallable(() -> lock.tryAcquire(BRIDGE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(acquired -> {
                    if (!acquired) {
                        return failJson(exchange, HttpStatus.SERVICE_UNAVAILABLE, "tts busy");
                    }
                    return forwardUnlocked(exchange, url, stream)
                            .doFinally(signal -> lock.release());
                });
    }

    private Mono<Void> forwardUnlocked(ServerWebExchange exchange, String url, boolean stream) {
        var spec = bridgeClient
                .post()
                .uri(url)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(BodyInserters.fromDataBuffers(exchange.getRequest().getBody()));

        return spec.exchangeToMono(response -> {
                    ServerHttpResponse out = exchange.getResponse();
                    // 上游没通（外部桥没起）：我们自己回 502，别让前端拿到空 200
                    if (!response.statusCode().is2xxSuccessful()) {
                        return failJson(exchange, HttpStatus.BAD_GATEWAY,
                                "tts upstream " + response.statusCode().value());
                    }
                    out.setStatusCode(response.statusCode());
                    out.getHeaders().set("access-control-allow-origin", "*");
                    out.getHeaders().setCacheControl("no-store");
                    if (stream) {
                        // ★ 原样透传分块：不 join、不缓冲
                        out.getHeaders().setContentType(MediaType.parseMediaType("audio/l16"));
                        response.headers().asHttpHeaders().forEach((k, v) -> {
                            String key = k.toLowerCase();
                            if (key.startsWith("x-nori-")) {
                                out.getHeaders().put(key, v);   // 编码/采样率等提示头
                            }
                        });
                        return out.writeWith(response.bodyToFlux(DataBuffer.class));
                    }
                    out.getHeaders().setContentType(MediaType.parseMediaType("audio/wav"));
                    return out.writeWith(response.bodyToFlux(DataBuffer.class));
                })
                .timeout(BRIDGE_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("tts: /nori-tts 转发失败（{}）: {}", stream ? "stream" : "wav", e.toString());
                    return failJson(exchange, HttpStatus.BAD_GATEWAY, "tts upstream error");
                });
    }

    // ── 小工具 ────────────────────────────────────────────────

    /** {@code ?stream=1} 才走裸 PCM（与 Node 版同一个判据）。 */
    static boolean hasStreamParam(ServerHttpRequest request) {
        return hasStreamParam(request.getURI().getRawQuery());
    }

    /** 同上，只吃 rawQuery —— 单测不必造一个请求对象（本项目不引 spring-test）。 */
    static boolean hasStreamParam(String q) {
        if (q == null) {
            return false;
        }
        for (String part : q.split("&")) {
            if (part.equals("stream=1")) {
                return true;
            }
        }
        return false;
    }

    /** 写一个 JSON 错误（响应头若已提交就只能放弃 —— 流式模式下这是预期行为）。 */
    private static Mono<Void> failJson(ServerWebExchange exchange, HttpStatus status, String message) {
        ServerHttpResponse out = exchange.getResponse();
        if (out.isCommitted()) {
            return Mono.empty();
        }
        byte[] bytes;
        try {
            var node = MAPPER.createObjectNode();
            node.put("error", message);
            bytes = node.toString().getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            bytes = ("{\"error\":\"" + message.replace("\"", "'") + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        out.setStatusCode(status);
        out.getHeaders().set("access-control-allow-origin", "*");
        out.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return out.writeWith(Mono.just(out.bufferFactory().wrap(bytes)));
    }

    private static String message(Throwable error) {
        String text = error.getMessage();
        if (text == null || text.isBlank()) {
            text = error.getClass().getSimpleName();
        }
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }

}
