package net.siniplise.noriosbackend.admin;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.persona.PersonaService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/**
 * 管理页提示词编辑器的只读/保存接口。
 *
 * <p>鉴权沿用 {@link AdminAuthFilter}：{@code /api/admin/**} 要登录，POST 还要 {@code X-Requested-With: admin}。
 */
@RestController
@RequestMapping("/api/admin/prompts")
public class AdminPromptController {

    private final AdminPromptService service = new AdminPromptService();
    private final Supplier<Path> personaDir;
    private final Supplier<PersonaService> persona;

    @Autowired
    public AdminPromptController(ObjectProvider<ConfigLoader.Loaded> loadedProvider,
                                 ObjectProvider<PersonaService> personaProvider) {
        this(() -> {
            ConfigLoader.Loaded loaded = loadedProvider.getIfAvailable(ConfigLoader::load);
            String dir = loaded == null ? null : loaded.config().paths().personaDir();
            return dir == null || dir.isBlank() ? null : Path.of(dir.trim());
        }, personaProvider::getIfAvailable);
    }

    AdminPromptController(Supplier<Path> personaDir, Supplier<PersonaService> persona) {
        this.personaDir = personaDir;
        this.persona = persona;
    }

    @GetMapping
    public Mono<Map<String, Object>> list() {
        return Mono.fromCallable(() -> {
            Path dir = personaDir.get();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            if (dir == null) {
                out.put("dirConfigured", false);
                out.put("personaDir", null);
                out.put("files", java.util.List.of());
                out.put("note", "未配置 paths.personaDir（或 NORI_PERSONA_DIR），没有提示词目录可读");
                return out;
            }
            out.put("dirConfigured", true);
            out.put("personaDir", dir.toString());
            out.put("files", service.files(dir));
            out.put("note", "只列 prompts/public 下的提示词文件；PromptText 里的内置契约/风格常量在代码里，不在此处编辑。");
            return out;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/{name}")
    public Mono<ResponseEntity<Map<String, Object>>> get(@PathVariable String name) {
        return Mono.fromCallable(() -> {
            Path dir = personaDir.get();
            if (dir == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(error("未配置提示词目录（paths.personaDir / NORI_PERSONA_DIR）"));
            }
            AdminPromptService.ReadResult read = service.read(dir, name);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("personaDir", dir.toString());
            out.put("name", read.info().name());
            out.put("role", read.info().role());
            out.put("active", read.info().active());
            out.put("note", read.info().note());
            out.put("bytes", read.info().bytes());
            out.put("modifiedAt", read.info().modifiedAt());
            out.put("content", read.content());
            return ResponseEntity.ok(out);
        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(ResponseEntity.badRequest().body(error(e.getMessage()))))
                .onErrorResume(NoSuchFileException.class,
                        e -> Mono.just(ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("文件不存在：" + name))))
                .onErrorResume(IOException.class,
                        e -> Mono.just(ResponseEntity.internalServerError().body(error("读取失败：" + e.getMessage()))));
    }

    @PostMapping("/{name}")
    public Mono<ResponseEntity<Map<String, Object>>> save(@PathVariable String name,
                                                          @RequestBody(required = false) JsonNode body) {
        return Mono.fromCallable(() -> {
            Path dir = personaDir.get();
            if (dir == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(error("未配置提示词目录（paths.personaDir / NORI_PERSONA_DIR）"));
            }
            if (body == null || !body.has("content") || !body.get("content").isString()) {
                return ResponseEntity.badRequest().body(error("请求体缺少字符串字段 content"));
            }
            AdminPromptService.SaveResult saved = service.save(dir, name, body.get("content").asString());

            boolean liveApplied = false;
            String message;
            if (saved.info().active()) {
                PersonaService ps = persona.get();
                boolean reloaded = false;
                String reloadError = null;
                if (ps != null) {
                    try {
                        reloaded = ps.reloadPrompts();
                    } catch (RuntimeException e) {
                        // 文件已经写盘；热重载失败不能回报成「保存失败」，否则用户会以为没保存
                        reloadError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                }
                if (reloaded) {
                    liveApplied = true;
                    message = "已保存并立即生效。";
                } else if (ps == null) {
                    message = "已保存；人格服务未就绪（未配置提示词目录），重启或重新登录后生效。";
                } else if (reloadError != null) {
                    message = "已保存；热重载失败（" + reloadError + "），重启或重新登录后生效。";
                } else {
                    message = "已保存；当前没有登录中的账号，下次登录时生效。";
                }
            } else {
                message = "已保存；当前 Java 提示词拼装未加载此文件，对对话暂无影响（接入后才生效）。";
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("saved", true);
            out.put("name", saved.info().name());
            out.put("bytes", saved.bytes());
            out.put("backup", saved.backup());
            out.put("liveApplied", liveApplied);
            out.put("message", message);
            return ResponseEntity.ok(out);
        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(ResponseEntity.badRequest().body(error(e.getMessage()))))
                .onErrorResume(IOException.class,
                        e -> Mono.just(ResponseEntity.internalServerError().body(error("保存失败：" + e.getMessage()))));
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }
}
