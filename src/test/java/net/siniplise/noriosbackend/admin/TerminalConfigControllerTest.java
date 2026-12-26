package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 终端身份配置接口：公开读取、管理页读取/保存、校验与备份。 */
class TerminalConfigControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("nori-backend.json");
    }

    private TerminalConfigController controller() {
        return new TerminalConfigController(file());
    }

    @Test
    @DisplayName("公开读取与管理页读取：文件不存在时回落到默认 user/hostname，且非空")
    void defaultsFromMissingFile() {
        TerminalConfigController c = controller();
        Map<String, Object> pub = c.publicView().block();
        assertThat(pub).isNotNull();
        assertThat(pub.get("ok")).isEqualTo(true);
        assertThat((String) pub.get("user")).isNotBlank();
        assertThat((String) pub.get("hostname")).isNotBlank();

        Map<String, Object> admin = c.adminView().block();
        assertThat(admin).isNotNull();
        assertThat(admin.get("ok")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> defaults = (Map<String, Object>) admin.get("defaults");
        assertThat(defaults).isNotNull();
        assertThat((String) defaults.get("user")).isNotBlank();
        assertThat((String) defaults.get("hostname")).isNotBlank();
    }

    @Test
    @DisplayName("保存 user 与 hostname：写入 terminal 段、保留其它键、生成备份，读取到新值")
    void savesAndPreservesOtherKeys() throws Exception {
        Files.writeString(file(), """
                {
                  "ports": { "backend": 4183 },
                  "terminal": { "user": "old", "hostname": "oldhost", "extra": "keep" }
                }
                """, StandardCharsets.UTF_8);
        TerminalConfigController c = controller();

        ResponseEntity<Map<String, Object>> res = c.save(JSON.readTree("""
                {"user": "nori", "hostname": "norios-dev"}
                """)).block();
        assertThat(res).isNotNull();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).isNotNull();
        assertThat(res.getBody().get("ok")).isEqualTo(true);
        assertThat(res.getBody().get("user")).isEqualTo("nori");
        assertThat(res.getBody().get("hostname")).isEqualTo("norios-dev");
        String backup = (String) res.getBody().get("backup");
        assertThat(backup).isNotBlank();
        assertThat(Path.of(backup)).exists();
        assertThat(Path.of(backup).getFileName().toString()).startsWith("nori-backend.json.before-admin-terminal-");
        assertThat(Files.readString(Path.of(backup), StandardCharsets.UTF_8)).contains("oldhost");

        JsonNode root = JSON.readTree(Files.readString(file(), StandardCharsets.UTF_8));
        assertThat(root.get("ports").get("backend").asInt()).isEqualTo(4183);
        assertThat(root.get("terminal").get("user").asString()).isEqualTo("nori");
        assertThat(root.get("terminal").get("hostname").asString()).isEqualTo("norios-dev");
        assertThat(root.get("terminal").get("extra").asString()).isEqualTo("keep");

        Map<String, Object> pub = c.publicView().block();
        assertThat(pub.get("user")).isEqualTo("nori");
        assertThat(pub.get("hostname")).isEqualTo("norios-dev");
    }

    @Test
    @DisplayName("只传一个字段：另一个字段保持原值；只传 hostname 时 user 不变")
    void partialUpdateKeepsOtherField() throws Exception {
        Files.writeString(file(), """
                {"terminal": {"user": "alice", "hostname": "box"}}
                """, StandardCharsets.UTF_8);
        TerminalConfigController c = controller();

        ResponseEntity<Map<String, Object>> r1 = c.save(JSON.readTree("{\"hostname\": \"box2\"}")).block();
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r1.getBody().get("user")).isEqualTo("alice");
        assertThat(r1.getBody().get("hostname")).isEqualTo("box2");

        ResponseEntity<Map<String, Object>> r2 = c.save(JSON.readTree("{\"user\": \"bob\"}")).block();
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r2.getBody().get("user")).isEqualTo("bob");
        assertThat(r2.getBody().get("hostname")).isEqualTo("box2");
    }

    @Test
    @DisplayName("校验失败：非法字符、空字符串、非字符串、缺字段、非对象请求体均 400 且不写文件")
    void rejectsInvalidInput() throws Exception {
        TerminalConfigController c = controller();
        List<String> badBodies = List.of(
                "{\"user\": \"has space\"}",
                "{\"user\": \"-leading\"}",
                "{\"hostname\": \"a/b\"}",
                "{\"user\": \"\"}",
                "{\"user\": 123}",
                "{}",
                "[]",
                "{\"user\": \"" + "x".repeat(65) + "\"}");
        for (String raw : badBodies) {
            ResponseEntity<Map<String, Object>> res = c.save(JSON.readTree(raw)).block();
            assertThat(res).as("body=%s", raw).isNotNull();
            assertThat(res.getStatusCode()).as("body=%s", raw).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(res.getBody().get("ok")).isEqualTo(false);
            assertThat((List<?>) res.getBody().get("errors")).isNotEmpty();
        }
        ResponseEntity<Map<String, Object>> nullBody = c.save(null).block();
        assertThat(nullBody.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(Files.exists(file())).isFalse();
    }

    @Test
    @DisplayName("文件顶层不是 JSON 对象：拒绝覆盖，返回 500")
    void refusesNonObjectRoot() throws Exception {
        Files.writeString(file(), "[]", StandardCharsets.UTF_8);
        ResponseEntity<Map<String, Object>> res = controller().save(JSON.readTree("{\"user\": \"nori\"}")).block();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(res.getBody().get("ok")).isEqualTo(false);
        assertThat(Files.readString(file(), StandardCharsets.UTF_8)).isEqualTo("[]");
    }
}
