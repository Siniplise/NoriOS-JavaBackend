package net.siniplise.noriosbackend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import net.siniplise.noriosbackend.persona.PersonaService;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 管理页提示词接口：列表/读取/保存的返回形状、错误码，以及活动账号下保存后的热重载。 */
class AdminPromptControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private Path personaDir;

    private PersonaService boundPersona() throws Exception {
        personaDir = dir.resolve("persona");
        Files.createDirectories(personaDir.resolve("prompts").resolve("public"));
        Files.writeString(personaDir.resolve("prompts").resolve("public").resolve("personality_prompt.md"),
                "你是 Nori。", StandardCharsets.UTF_8);
        Files.writeString(personaDir.resolve("prompts").resolve("public").resolve("standard_memory.md"),
                "# 标准记忆\n\n第一版记忆。\n", StandardCharsets.UTF_8);
        Path stateFile = dir.resolve("nori_llm_state.json");
        Files.writeString(stateFile, PersonaState.fresh().toJson(), StandardCharsets.UTF_8);
        Path accountState = dir.resolve("account_state.json");
        PersonaService svc = new PersonaService(stateFile, personaDir,
                req -> new LlmClient.Reply("[emotion:calm] 嗯。", "stop", null),
                () -> true, () -> 1_700_000_000_000L, Runnable::run);
        svc.switchAccount(accountState);
        return svc;
    }

    @Test
    @DisplayName("列表/读取：返回目录、文件清单与正文；未知文件 400")
    void listsAndReadsFiles() throws Exception {
        PersonaService svc = boundPersona();
        try {
            AdminPromptController controller = new AdminPromptController(() -> personaDir, () -> svc);

            Map<String, Object> list = controller.list().block();
            assertThat(list).isNotNull();
            assertThat(list.get("ok")).isEqualTo(true);
            assertThat(list.get("dirConfigured")).isEqualTo(true);
            assertThat(list.get("personaDir")).isEqualTo(personaDir.toString());
            @SuppressWarnings("unchecked")
            List<AdminPromptService.PromptInfo> files =
                    (List<AdminPromptService.PromptInfo>) list.get("files");
            assertThat(files).extracting(AdminPromptService.PromptInfo::name)
                    .contains("personality_prompt.md", "standard_memory.md");
            assertThat(files.stream().filter(f -> "game.md".equals(f.name())).findFirst().orElseThrow().exists())
                    .isFalse();

            ResponseEntity<Map<String, Object>> read = controller.get("personality_prompt.md").block();
            assertThat(read).isNotNull();
            assertThat(read.getStatusCode().value()).isEqualTo(200);
            assertThat(read.getBody()).containsEntry("content", "你是 Nori。").containsEntry("active", true);

            ResponseEntity<Map<String, Object>> unknown = controller.get("nope.md").block();
            assertThat(unknown.getStatusCode().value()).isEqualTo(400);
            assertThat(unknown.getBody()).containsEntry("ok", false);
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("保存：活动文件写盘 + 备份，并热重载当前账号标准记忆（换文后立即生效）")
    void savesActiveFileAndReloadsCurrentPersona() throws Exception {
        PersonaService svc = boundPersona();
        try {
            AdminPromptController controller = new AdminPromptController(() -> personaDir, () -> svc);
            JsonNode body = JSON.readTree("{\"content\": \"# 标准记忆\\n\\n第二版记忆。\\n\"}");

            ResponseEntity<Map<String, Object>> saved = controller.save("standard_memory.md", body).block();

            assertThat(saved).isNotNull();
            assertThat(saved.getStatusCode().value()).isEqualTo(200);
            assertThat(saved.getBody()).containsEntry("ok", true)
                    .containsEntry("saved", true)
                    .containsEntry("liveApplied", true);
            assertThat((String) saved.getBody().get("message")).contains("立即生效");
            String backup = (String) saved.getBody().get("backup");
            assertThat(backup).isNotNull();
            assertThat(Files.readString(Path.of(backup), StandardCharsets.UTF_8)).contains("第一版记忆。");
            assertThat(Files.readString(personaDir.resolve("prompts").resolve("public").resolve("standard_memory.md"),
                    StandardCharsets.UTF_8)).contains("第二版记忆。");

            // 当前账号的 notes 已被热重载写入第二版，说明保存后立刻生效而不是等下次登录
            Path accountState = dir.resolve("account_state.json");
            assertThat(Files.readString(accountState, StandardCharsets.UTF_8)).contains("第二版记忆。")
                    .doesNotContain("第一版记忆。");
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("保存：未接入的 game.md 明确告知不立即生效；缺 content 返回 400；未登录时 liveApplied=false")
    void saveEdgeCases() throws Exception {
        PersonaService svc = boundPersona();
        try {
            AdminPromptController controller = new AdminPromptController(() -> personaDir, () -> svc);

            ResponseEntity<Map<String, Object>> game = controller.save("game.md",
                    JSON.readTree("{\"content\":\"规则\"}")).block();
            assertThat(game.getStatusCode().value()).isEqualTo(200);
            assertThat(game.getBody()).containsEntry("liveApplied", false);
            assertThat((String) game.getBody().get("message")).contains("未加载");

            ResponseEntity<Map<String, Object>> missing = controller.save("game.md",
                    JSON.readTree("{}")).block();
            assertThat(missing.getStatusCode().value()).isEqualTo(400);
            assertThat(missing.getBody()).containsEntry("ok", false);

            svc.unload();
            AdminPromptController unattached = new AdminPromptController(() -> personaDir, () -> svc);
            ResponseEntity<Map<String, Object>> unbound = unattached.save("personality_prompt.md",
                    JSON.readTree("{\"content\":\"新人格\"}")).block();
            assertThat(unbound.getStatusCode().value()).isEqualTo(200);
            assertThat(unbound.getBody()).containsEntry("liveApplied", false);
            assertThat((String) unbound.getBody().get("message")).contains("登录");
        } finally {
            svc.close();
        }
    }

    @Test
    @DisplayName("未配置人格目录：列表回空并说明，读取/保存 404")
    void unconfiguredPersonaDirectory() {
        Supplier<Path> none = () -> null;
        AdminPromptController controller = new AdminPromptController(none, () -> null);
        Map<String, Object> list = controller.list().block();
        assertThat(list).containsEntry("dirConfigured", false);
        assertThat(controller.get("personality_prompt.md").block().getStatusCode().value()).isEqualTo(404);
        assertThat(controller.save("personality_prompt.md", JSON.readTree("{\"content\":\"x\"}")).block()
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("保存：热重载抛异常时仍返回 200，明确提示已保存但需重启或重新登录，不假装已生效")
    void saveReportsReloadFailureWithoutPretendingApplied() throws Exception {
        Path pdir = dir.resolve("persona");
        Files.createDirectories(pdir.resolve("prompts").resolve("public"));
        Path target = pdir.resolve("prompts").resolve("public").resolve("personality_prompt.md");
        Files.writeString(target, "旧人格", StandardCharsets.UTF_8);
        PersonaService broken = new PersonaService(dir.resolve("state.json"), pdir,
                req -> new LlmClient.Reply("[emotion:calm] 嗯。", "stop", null),
                () -> true, () -> 1_700_000_000_000L, Runnable::run) {
            @Override
            public boolean reloadPrompts() {
                throw new IllegalStateException("模拟热重载失败");
            }
        };
        try {
            AdminPromptController controller = new AdminPromptController(() -> pdir, () -> broken);

            ResponseEntity<Map<String, Object>> saved = controller.save("personality_prompt.md",
                    JSON.readTree("{\"content\":\"新人格\"}")).block();

            assertThat(saved).isNotNull();
            assertThat(saved.getStatusCode().value()).isEqualTo(200);
            assertThat(saved.getBody()).containsEntry("ok", true)
                    .containsEntry("saved", true)
                    .containsEntry("liveApplied", false);
            assertThat((String) saved.getBody().get("message"))
                    .contains("热重载失败").contains("重启或重新登录后生效");
            assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("新人格");
        } finally {
            broken.close();
        }
    }
}
