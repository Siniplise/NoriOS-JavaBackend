package net.siniplise.noriosbackend.persona;

import java.util.List;
import net.siniplise.noriosbackend.persona.web.PersonaStateController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 进程内人格写客户端（E9：25503 退场后的默认实现）。
 *
 * <p>不再把 {@code /nori-scriptline}、{@code /act}、{@code /game-note} 发到 25503，
 * 而是直接调本进程的 {@link PersonaStateController}（与 PersonaService 共用同一个 PersonaStore，
 * 也就是当前账户的 {@code accounts/<uuid>/persona/state.json}）。
 *
 * <p>两条保证：
 * <ul>
 *   <li><b>顺序</b>：所有写操作排在同一根单线程 scheduler 上 —— 和原来"同一个 WebClient 管道"
 *       一样，先 {@code /act} 后 {@code /nori-scriptline} 的到达顺序就是发出顺序；</li>
 *   <li><b>互斥</b>：执行时套上 PersonaService 的锁（存在时），避免和对话/记忆合并同时改
 *       同一份 PersonaState。</li>
 * </ul>
 *
 * <p>要退回 HTTP（排障 / 对照 25503）就加 {@code --nori.persona.client=http}。
 */
@Component
@ConditionalOnProperty(name = "nori.persona.client", havingValue = "local", matchIfMissing = true)
public class LocalPersonaClient implements PersonaClient {

    private static final Logger log = LoggerFactory.getLogger(LocalPersonaClient.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 单线程、守护线程：写操作串行执行，不阻塞业务线程，也不拖住 JVM 退出。 */
    private static final Scheduler SCHEDULER = Schedulers.newSingle("persona-local", true);

    private final ObjectProvider<PersonaStateController> controller;
    private final ObjectProvider<PersonaService> service;

    public LocalPersonaClient(ObjectProvider<PersonaStateController> controller,
                              ObjectProvider<PersonaService> service) {
        this.controller = controller;
        this.service = service;
        log.info("persona: 客户端指向进程内 PersonaStateController（不再调 25503）");
    }

    @Override
    public Mono<Void> writeScriptLine(ScriptLineWrite write) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("beat", write.beat());
        body.put("emotion", write.emotion() == null ? "neutral" : write.emotion());
        ArrayNode lines = body.putArray("lines");
        for (String line : write.lines()) {
            lines.add(line);
        }
        if (write.memory() != null && !write.memory().isBlank()) {
            body.put("memory", write.memory());
        }
        if (write.memory() != null) {
            body.put("importance", write.importance());
        }
        // 只有 true 才发：缺省 false。漏了 transient 会把重复摸头写成新卡（见 ScriptLineWrite）
        if (write.transientOnly()) {
            body.put("transient", true);
        }
        byte[] raw = MAPPER.writeValueAsBytes(body);

        return Mono.fromRunnable(() -> write("nori-scriptline",
                        () -> controller().scriptLine(raw)))
                .subscribeOn(SCHEDULER)
                .then();
    }

    @Override
    public Mono<Void> switchAct(int act) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("act", act);
        byte[] raw = MAPPER.writeValueAsBytes(body);

        return Mono.fromRunnable(() -> write("act", () -> controller().act(raw)))
                .subscribeOn(SCHEDULER)
                .then();
    }

    @Override
    public Mono<Void> gameNote(String game, int dropped) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("game", game == null ? "" : game);
        body.put("dropped", dropped);
        byte[] raw = MAPPER.writeValueAsBytes(body);

        return Mono.fromRunnable(() -> write("game-note", () -> controller().gameNote(raw)))
                .subscribeOn(SCHEDULER)
                .then();
    }

    @Override
    public Mono<String> state() {
        return Mono.fromCallable(() -> {
            JsonNode node = serviceLocked(controller()::state);
            return MAPPER.writeValueAsString(node);
        }).subscribeOn(SCHEDULER);
    }

    private void write(String what, java.util.function.Supplier<ResponseEntity<JsonNode>> call) {
        ResponseEntity<JsonNode> resp = serviceLocked(call);
        JsonNode body = resp == null ? null : resp.getBody();
        if (body != null && body.has("ok") && !body.path("ok").asBoolean(true)) {
            // 例如 /nori-scriptline 的空内容（no-content）：是正常情况，不是失败
            log.info("persona: 进程内 {} 未生效: {}", what, body.toString());
        }
    }

    private <T> T serviceLocked(java.util.function.Supplier<T> call) {
        PersonaService svc = service.getIfAvailable();
        return svc != null ? svc.locked(call) : call.get();
    }

    private PersonaStateController controller() {
        PersonaStateController c = controller.getIfAvailable();
        if (c == null) {
            throw new IllegalStateException("进程内 PersonaStateController 未装配，无法写人格状态");
        }
        return c;
    }
}
