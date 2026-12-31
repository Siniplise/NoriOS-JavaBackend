package net.siniplise.noriosbackend.persona.web;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import net.siniplise.noriosbackend.config.ConfigLoader;
import net.siniplise.noriosbackend.config.NoriConfig;
import net.siniplise.noriosbackend.persona.game.PersonaGameTurn;
import net.siniplise.noriosbackend.persona.game.PersonaStateGameAffect;
import net.siniplise.noriosbackend.persona.llm.LlmClient;
import net.siniplise.noriosbackend.persona.prompt.PromptBuilder;
import net.siniplise.noriosbackend.persona.prompt.PromptText;
import net.siniplise.noriosbackend.persona.state.PersonaState;
import net.siniplise.noriosbackend.persona.state.PersonaStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 对局热路径的两个端点：{@code POST /game-turn}、{@code POST /nori-chip}。
 *
 * <h2>路径为什么由这里应答</h2>
 * 这两个路径已经在 {@code HttpReverseProxy.PERSONA_PATHS} 里（{@code isOwnEndpoint} 命中），
 * 所以不会 forward 到上游 exe。网关那边不要再加白名单，也不要改成前缀匹配 ——
 * {@code /nori-*.js} 那六个注入脚本就是这么被误伤成 404 的。
 *
 * <h2>和 Node 路由同构的两点</h2>
 * <ul>
 *   <li><b>先取到达时刻再进队列</b>：{@code arrivalAt} 在进同局串行队列之前取，
 *       排队等待也算进 6.5s 预算（{@code n_llm.js:1395}）。</li>
 *   <li><b>同局串行</b>：同一个 {@code game} 的回合排队跑，不同 game（同时开两个卡带）互不阻塞。
 *       Node 用 Promise 链，这里用每 game 一把对象的监视器 —— 语义相同且不必自建线程池。</li>
 * </ul>
 *
 * <h2>依赖装配</h2>
 * 优先用容器里已有的 {@link PersonaStore} / {@link LlmClient} bean；没有就按
 * {@code paths.personaDir} 自己建一份（并记住是"自己建的"，退出时只关自己那份）。
 * 这样它可以先独立跑，等 {@code PersonaService} 落地后由它提供同一个 store 实例即可，
 * 本类不用改。
 */
@RestController
@ConditionalOnProperty(name = "nori.persona.game.enabled", havingValue = "true", matchIfMissing = true)
public class PersonaGameController {

    private static final Logger log = LoggerFactory.getLogger(PersonaGameController.class);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Node 的 body 上限（{@code n_llm.js:1395-1422}）。超了直接 413，不进模型。 */
    static final long MAX_GAME_BODY = 1_000_000L;
    static final long MAX_CHIP_BODY = 80_000L;

    private static final String STATE_FILE = "nori_llm_state.json";

    private final ObjectProvider<PersonaStore> stores;
    private final ObjectProvider<LlmClient> llms;
    private final ObjectProvider<ConfigLoader.Loaded> configs;

    private final Object lock = new Object();
    /** 每个 game 一把监视器对象（不清理：卡带数量有限，且删掉会破坏正在排队的引用）。 */
    private final ConcurrentHashMap<String, Object> chains = new ConcurrentHashMap<>();

    private PersonaGameTurn turn;
    private PersonaStore ownedStore;
    private String initError;

    public PersonaGameController(ObjectProvider<PersonaStore> stores,
                                 ObjectProvider<LlmClient> llms,
                                 ObjectProvider<ConfigLoader.Loaded> configs) {
        this.stores = stores;
        this.llms = llms;
        this.configs = configs;
    }

    // ── 端点 ──────────────────────────────────────────────────────────────────

    @PostMapping(path = "/game-turn", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<JsonNode>> gameTurn(@RequestBody(required = false) JsonNode body,
                                                   ServerWebExchange exchange) {
        ResponseEntity<JsonNode> tooBig = tooLarge(exchange, MAX_GAME_BODY, "/game-turn");
        if (tooBig != null) {
            return Mono.just(tooBig);
        }
        long arrivalAt = System.currentTimeMillis();
        JsonNode in = body == null ? NODES.objectNode() : body;
        String gameKey = gameKey(in);
        // ★ 必须离开 Netty 事件循环：engine().game(...) 内部 LlmClient.chat(...).block()，
        //   在事件循环线程上会直接抛 "block()/blockFirst()/blockLast() are blocking"。
        return Mono.<ResponseEntity<JsonNode>>fromCallable(() -> {
            try {
                PersonaGameTurn engine = engine();
                PersonaGameTurn.TurnResult out = serial(gameKey, () -> engine.game(in, arrivalAt));
                return ResponseEntity.<JsonNode>ok(out.toJson());
            } catch (Exception e) {
                // Node 侧同构：异常一律 500 + {ok:false,error}
                log.warn("POST /game-turn 失败 game={}：{}", gameKey, e.toString());
                return ResponseEntity.<JsonNode>status(HttpStatus.INTERNAL_SERVER_ERROR).body(error(e));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(path = "/nori-chip", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<JsonNode>> noriChip(@RequestBody(required = false) JsonNode body,
                                                   ServerWebExchange exchange) {
        ResponseEntity<JsonNode> tooBig = tooLarge(exchange, MAX_CHIP_BODY, "/nori-chip");
        if (tooBig != null) {
            return Mono.just(tooBig);
        }
        JsonNode in = body == null ? NODES.objectNode() : body;
        // 同上：chip 也会同步等 LLM，必须离开事件循环。
        return Mono.<ResponseEntity<JsonNode>>fromCallable(() -> {
            try {
                PersonaGameTurn.ChipResult out = engine().chip(in);
                return ResponseEntity.<JsonNode>ok(out.toJson());
            } catch (Exception e) {
                log.warn("POST /nori-chip 失败：{}", e.toString());
                return ResponseEntity.<JsonNode>status(HttpStatus.INTERNAL_SERVER_ERROR).body(error(e));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Q72：给进程内的芯片回应路由用（{@code LocalArcadeWebSocket#chipReact} 走
     * {@code humanized_display} 时调）。与 {@code POST /nori-chip} 同一个入口、同一套截断与记忆写入，
     * 只是不经过 HTTP。调用方在 arcade 的单线程（nori-arcade-agent）上，LLM 阻塞不卡事件循环。
     */
    public PersonaGameTurn.ChipResult chipDirect(JsonNode body) {
        return engine().chip(body == null ? NODES.objectNode() : body);
    }

    // ── 同局串行 ──────────────────────────────────────────────────────────────

    private <T> T serial(String game, Supplier<T> task) {
        Object monitor = chains.computeIfAbsent(game, k -> new Object());
        synchronized (monitor) {
            return task.get();
        }
    }

    /** 与 {@code gameTurn} 同口径（{@code n_llm.js:1397}）：截 24 字，缺省 {@code game}。 */
    static String gameKey(JsonNode body) {
        String raw = body.path("game").isString() ? body.path("game").stringValue() : "";
        String key = raw.isEmpty() ? "game" : raw;
        return key.length() <= 24 ? key : key.substring(0, 24);
    }

    // ── 装配 ──────────────────────────────────────────────────────────────────

    private PersonaGameTurn engine() {
        synchronized (lock) {
            if (turn != null) {
                return turn;
            }
            if (initError != null) {
                throw new IllegalStateException(initError);
            }
            try {
                turn = build();
                return turn;
            } catch (RuntimeException e) {
                // 不缓存失败：personaDir 可能是后来才配好的
                initError = null;
                throw new IllegalStateException("人格引擎尚未就绪：" + e.getMessage(), e);
            }
        }
    }

    private PersonaGameTurn build() {
        ConfigLoader.Loaded loaded = configs.getIfAvailable(ConfigLoader::load);
        NoriConfig.Paths paths = loaded == null ? null : loaded.config().paths();
        Path dir = personaDir(paths);

        PersonaStore store = stores.getIfAvailable();
        if (store == null) {
            if (dir == null) {
                throw new IllegalStateException(
                        "没有 PersonaStore bean，且 paths.personaDir 未配置 —— 读不到 nori_llm_state.json");
            }
            ownedStore = new PersonaStore(dir.resolve(STATE_FILE));
            store = ownedStore;
            // ⚠ 自建 store 与 PersonaStateController 自建的那份是**两个内存对象**，同一个文件：
            // 两边都会整份覆盖写盘 ⇒ 后写的那次会吞掉先写的一次。真实部署应由 PersonaService
            // 出一个 PersonaStore bean，让两个 controller 都 getIfUnique 到同一个实例。
            log.warn("persona-game: 容器里没有 PersonaStore bean，自建了 {}（与 persona-state 的自建实例不共享内存，"
                    + "建议由 PersonaService 提供唯一 bean）", dir.resolve(STATE_FILE));
        }
        PersonaState state = store.state();

        PromptBuilder.PersonaSource persona;
        if (dir == null) {
            persona = new PromptBuilder.PersonaSource("", null, true);
            log.warn("persona-game: paths.personaDir 未配置 ⇒ 人格原文为空（她只剩规则，没有身份）");
        } else {
            persona = PromptBuilder.loadPersona(dir, PromptBuilder.legacyPersonaFromEnv(), PromptText.PLAYER);
            if (persona.fallback()) {
                log.warn("persona-game: 人格文件缺失，用的是兜底句（{}）", persona.file());
            }
        }

        LlmClient client = llms.getIfAvailable(() -> loaded == null ? null : new LlmClient(loaded));
        if (client == null) {
            throw new IllegalStateException("没有 LlmClient bean，且配置未加载 —— 无法调用上游");
        }

        Runnable persist = store::save;
        PersonaGameTurn built = new PersonaGameTurn(state, persona,
                request -> client.chat(request).block(), persist, new PersonaStateGameAffect(state, persist),
                PersonaGameTurn.Settings.fromEnv(System::getenv));
        log.info("persona-game: 就绪（budget={}ms, personaBrief={}, gameMemory={}）",
                built.settings().budgetMs(), built.settings().personaBrief(), built.settings().gameMemory());
        return built;
    }

    private static Path personaDir(NoriConfig.Paths paths) {
        if (paths == null || paths.personaDir() == null || paths.personaDir().isBlank()) {
            return null;
        }
        return Path.of(paths.personaDir());
    }

    /** 关闭自己建的 store（容器里的 bean 不归我们管）。 */
    @jakarta.annotation.PreDestroy
    public void shutdown() {
        if (ownedStore != null) {
            ownedStore.close();
        }
    }

    // ── 小工具 ────────────────────────────────────────────────────────────────

    private ResponseEntity<JsonNode> tooLarge(ServerWebExchange exchange, long max, String path) {
        long len = exchange.getRequest().getHeaders().getContentLength();
        if (len > max) {
            ObjectNode err = NODES.objectNode();
            err.put("ok", false);
            err.put("error", "body 过大：" + len + " 字节（上限 " + max + "）");
            log.warn("{} body 过大 {} 字节 > {}，已拒绝", path, len, max);
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(err);
        }
        return null;
    }

    private static ObjectNode error(Exception e) {
        ObjectNode err = NODES.objectNode();
        err.put("ok", false);
        String msg = e.getMessage();
        err.put("error", msg == null ? e.getClass().getSimpleName() : msg);
        return err;
    }
}
