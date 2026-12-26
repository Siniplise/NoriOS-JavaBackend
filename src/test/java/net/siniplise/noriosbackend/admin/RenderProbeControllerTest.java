package net.siniplise.noriosbackend.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 渲染探针落盘端点测试（2026-12-27 加）：提交写文件与 latest、空体 400、超限 413、
 * latest 缺失 404、只保留最近一批报告。
 */
class RenderProbeControllerTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @Test
    void submitWritesReportAndLatest(@TempDir Path dir) throws Exception {
        var c = new RenderProbeController(dir);
        JsonNode body = MAPPER.readTree("{\"mode\":\"diag\",\"bootCount\":1}");
        ResponseEntity<Map<String, Object>> r = c.submit(body).block();
        assertNotNull(r);
        assertEquals(HttpStatus.OK, r.getStatusCode());
        assertEquals(Boolean.TRUE, r.getBody().get("ok"));
        String file = String.valueOf(r.getBody().get("file"));
        assertTrue(file.startsWith("probe-") && file.endsWith(".json"), file);
        assertTrue(Files.isRegularFile(dir.resolve(file)));
        String latest = Files.readString(dir.resolve("latest.json"), StandardCharsets.UTF_8);
        assertTrue(latest.contains("\"mode\""));
        assertTrue(latest.contains("diag"));
    }

    @Test
    void rejectsEmptyBody(@TempDir Path dir) {
        var c = new RenderProbeController(dir);
        ResponseEntity<Map<String, Object>> r = c.submit(null).block();
        assertNotNull(r);
        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
        assertEquals(Boolean.FALSE, r.getBody().get("ok"));
    }

    @Test
    void rejectsOversizedReport(@TempDir Path dir) throws Exception {
        var c = new RenderProbeController(dir);
        String big = "x".repeat(2 * 1024 * 1024 + 16);
        JsonNode body = MAPPER.readTree("{\"payload\":\"" + big + "\"}");
        ResponseEntity<Map<String, Object>> r = c.submit(body).block();
        assertNotNull(r);
        assertEquals(HttpStatus.CONTENT_TOO_LARGE, r.getStatusCode());
    }

    @Test
    void latestMissingReturns404(@TempDir Path dir) {
        var c = new RenderProbeController(dir);
        ResponseEntity<Object> r = c.latest().block();
        assertNotNull(r);
        assertEquals(HttpStatus.NOT_FOUND, r.getStatusCode());
    }

    @Test
    void keepsOnlyRecentReports(@TempDir Path dir) throws Exception {
        var c = new RenderProbeController(dir);
        for (int i = 0; i < 40; i++) {
            Files.writeString(dir.resolve(String.format("probe-0000%02d.json", i)), "{}", StandardCharsets.UTF_8);
        }
        c.submit(MAPPER.readTree("{\"ok\":1}")).block();
        try (var s = Files.list(dir)) {
            long count = s.filter(p -> p.getFileName().toString().startsWith("probe-")).count();
            assertTrue(count <= 31, "probe-*.json 数量=" + count);
        }
    }
}
