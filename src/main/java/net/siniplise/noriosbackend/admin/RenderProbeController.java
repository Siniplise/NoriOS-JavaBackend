package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 渲染诊断探针的落盘端点（开发诊断用，2026-12-27 加）。
 *
 * <p>浏览器端注入脚本 {@code static/nori-render-fix.js} 在 diag 模式下把
 * {@code window.__noriRenderProbe.json()} 的结果 POST 到这里，服务端原样落盘到
 * {@code build/tmp/renderprobe/}，方便远程查看（不用手工从控制台复制 JSON）。
 * 只有本地回环能访问，且只写 build 下临时目录，不碰配置与存档。
 *
 * <ul>
 *   <li>{@code POST /api/renderprobe}：提交一份 JSON 报告，写 {@code probe-<时间戳>.json} 并刷新 {@code latest.json}。</li>
 *   <li>{@code GET /api/renderprobe/latest}：取最近一份报告原文。</li>
 * </ul>
 */
@RestController
public class RenderProbeController {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss-SSS");
    /** 单份报告上限：防止误把大对象塞进来。 */
    private static final int MAX_BYTES = 2 * 1024 * 1024;

    private final Path dir;
    private final Object lock = new Object();

    @Autowired
    public RenderProbeController() {
        this(Path.of("build/tmp/renderprobe"));
    }

    /** 可注入版本（测试用：临时目录）。 */
    RenderProbeController(Path dir) {
        this.dir = dir;
    }

    @PostMapping("/api/renderprobe")
    public Mono<ResponseEntity<Map<String, Object>>> submit(@RequestBody(required = false) JsonNode body) {
        return Mono.fromCallable(() -> doSubmit(body)).subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/api/renderprobe/latest")
    public Mono<ResponseEntity<Object>> latest() {
        return Mono.fromCallable(this::doLatest).subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<Map<String, Object>> doSubmit(JsonNode body) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (body == null || body.isNull()) {
            out.put("ok", false);
            out.put("error", "空请求体");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(out);
        }
        byte[] json;
        try {
            json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(body);
        } catch (RuntimeException e) {
            out.put("ok", false);
            out.put("error", "无法序列化: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(out);
        }
        if (json.length > MAX_BYTES) {
            out.put("ok", false);
            out.put("error", "报告过大: " + json.length + " 字节（上限 " + MAX_BYTES + "）");
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(out);
        }
        synchronized (lock) {
            try {
                Files.createDirectories(dir);
                String name = "probe-" + STAMP.format(LocalDateTime.now()) + ".json";
                Files.write(dir.resolve(name), json);
                Files.write(dir.resolve("latest.json"), json);
                pruneOld();
                out.put("ok", true);
                out.put("file", name);
                out.put("bytes", json.length);
                return ResponseEntity.ok(out);
            } catch (IOException e) {
                out.put("ok", false);
                out.put("error", "写入失败: " + e.getClass().getSimpleName());
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(out);
            }
        }
    }

    /** 只留最近 30 份 probe-*.json，避免自动上报把目录堆满。 */
    private void pruneOld() {
        try (var stream = Files.list(dir)) {
            var names = stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("probe-") && n.endsWith(".json"))
                    .sorted()
                    .toList();
            for (int i = 0; i < names.size() - 30; i++) {
                Files.deleteIfExists(dir.resolve(names.get(i)));
            }
        } catch (IOException ignored) {
            // 清理失败不影响本次上报
        }
    }

    private ResponseEntity<Object> doLatest() {
        synchronized (lock) {
            Path f = dir.resolve("latest.json");
            if (!Files.isRegularFile(f)) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ok", false, "error", "还没有报告"));
            }
            try {
                byte[] raw = Files.readAllBytes(f);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new String(raw, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ok", false, "error", "读取失败: " + e.getClass().getSimpleName()));
            }
        }
    }
}
