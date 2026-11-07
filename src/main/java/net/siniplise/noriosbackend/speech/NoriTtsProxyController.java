package net.siniplise.noriosbackend.speech;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * {@code POST /nori-tts} —— 给前端 shim（{@code nori-game-voice.js}）用的 TTS 同源转发。
 *
 * <h2>为什么要有它</h2>
 * 页面从 4183 打开，但那个 shim 里写的是打 4173 的 `/nori-tts`。
 * 把它搬到我们这边之后，"浏览器 → 4173"这条就断了，4173 才能真的下线。
 *
 * <h2>两种模式（与 Node 版一致）</h2>
 * <table border="1">
 *   <caption>模式</caption>
 *   <tr><th>请求</th><th>上游</th><th>返回</th></tr>
 *   <tr><td>{@code ?stream=1}</td><td>{@code /tts.stream}</td>
 *       <td>裸 PCM（{@code audio/l16}，32kHz），**来一块转一块**</td></tr>
 *   <tr><td>默认</td><td>{@code /tts}</td><td>整段 WAV</td></tr>
 * </table>
 *
 * <p><b>为什么 stream 模式绝不能 buffer</b>：走 WAV 时上游必须收完整段才能回填 RIFF 长度，
 * 实测首字节 ≈ 收完耗时（1617ms 对 1617ms）⇒ 首声响=整段合成完。
 * 走 {@code /tts.stream} 首块只要 0.6~1.3s。一旦我们在中间攒齐再发，这个优势就没了。
 *
 * <h2>为什么要并发闸门</h2>
 * TTS 上游是单机 Python 桥，同时被我们的台词队列和前端 shim 请求会互相拖慢甚至 OOM。
 * Node 版用 {@code ttsLock} 串行化，这里用等价的信号量（{@code tts.parallel}）。
 * 拿不到就等——**不拒绝**：拒了前端就是"这句没声音"，等只是慢一点。
 */
@RestController
@RequestMapping("/nori-tts")
public class NoriTtsProxyController {

    private static final Logger log = LoggerFactory.getLogger(NoriTtsProxyController.class);

    /** 上游超时。与 Node 版 {@code NORI_TTS_TIMEOUT_MS} 默认值一致。 */
    private static final Duration UPSTREAM_TIMEOUT = Duration.ofMillis(25_000);

    private final String base;
    private final Semaphore lock;
    /** 复用同一个 client（每请求 new 一个会白白丢连接池）。 */
    private final WebClient client = WebClient.builder().build();

    public NoriTtsProxyController(ConfigLoader.Loaded loaded) {
        String u = loaded.config().upstreams().tts();
        this.base = (u == null || u.isBlank()) ? "http://127.0.0.1:8880" : u.replaceAll("/+$", "");
        // 与台词队列共用同一个 upstream，所以并发数不能按"前端 + 后端"各算一份
        this.lock = new Semaphore(Math.max(1, loaded.config().tts().parallel()));
        log.info("tts: /nori-tts 转发目标 {}（并发上限 {}）", base, lock.availablePermits());
    }

    @PostMapping
    public Mono<Void> tts(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        ServerHttpResponse out = exchange.getResponse();
        boolean stream = hasStreamParam(request);
        String url = base + (stream ? "/tts.stream" : "/tts");

        // ★ 必须丢到 boundedElastic：tryAcquire 会阻塞，在事件循环上等就把整个服务卡住了
        return Mono.fromCallable(() -> lock.tryAcquire(UPSTREAM_TIMEOUT.toMillis(),
                        TimeUnit.MILLISECONDS))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .flatMap(acquired -> {
                    if (!acquired) {
                        return fail(out, HttpStatus.SERVICE_UNAVAILABLE, "tts busy");
                    }
                    try {
                        return forward(exchange, url, stream)
                                .doFinally(sig -> lock.release());
                    } catch (RuntimeException e) {
                        lock.release();
                        return fail(out, HttpStatus.BAD_GATEWAY, "tts forward failed");
                    }
                });
    }

    private Mono<Void> forward(ServerWebExchange exchange, String url, boolean stream) {
        var spec = client
                .post()
                .uri(url)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(BodyInserters.fromDataBuffers(exchange.getRequest().getBody()));

        return spec.exchangeToMono(response -> {
                    ServerHttpResponse out = exchange.getResponse();
                    // 上游没通（Python 桥没起）：我们自己回 502，别让前端拿到空 200
                    if (!response.statusCode().is2xxSuccessful()) {
                        return fail(out, HttpStatus.BAD_GATEWAY,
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
                .timeout(UPSTREAM_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("tts: /nori-tts 转发失败（{}）: {}", stream ? "stream" : "wav", e.toString());
                    return fail(exchange.getResponse(), HttpStatus.BAD_GATEWAY, "tts upstream error");
                });
    }

    /** {@code ?stream=1} 才走 PCM 分块（与 Node 版同一个判据）。 */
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

    /** 写一个纯文本错误（响应头若已提交就只能放弃）。 */
    private static Mono<Void> fail(ServerHttpResponse out, HttpStatus status, String text) {
        if (out.isCommitted()) {
            return Mono.empty();
        }
        out.setStatusCode(status);
        out.getHeaders().set("access-control-allow-origin", "*");
        out.getHeaders().setContentType(MediaType.TEXT_PLAIN);
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return out.writeWith(Flux.just(out.bufferFactory().wrap(bytes)));
    }
}
