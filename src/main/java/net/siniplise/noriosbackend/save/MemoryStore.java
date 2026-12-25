package net.siniplise.noriosbackend.save;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import net.siniplise.noriosbackend.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 记忆快照仓库：{@code data/accounts/<uuid>/memory/}。
 *
 * <h2>为什么记忆要单独一份目录，而不是塞进 save.json</h2>
 * 记忆是 300KB 级的整份状态（{@code nori_llm_state.json}：memories / links / facts / working…），
 * 而 world+fact 的存档只有 1KB。混在一起有两个坏处：
 * <ul>
 *   <li>每次自动存档都要重写 300KB（现在 30 秒一次）；</li>
 *   <li>存档 diff 全是记忆噪音，看不出"这一局玩到哪了"。</li>
 * </ul>
 * 分开之后，存档只**引用** {@code memoryId}，记忆按需快照。
 *
 * <h2>为什么记忆在账号目录**里面**</h2>
 * 放在外面（{@code data/memory/<id>/}）时，"归档一个账号"要同时搬两个目录，
 * 任一处漏掉就是"账号在、记忆丢了"——而那种状态在页面上看不出任何异常。
 * 放进 {@code accounts/<uuid>/memory/} 之后，归档/删除/整体拷贝都只针对一个目录。
 *
 * <h2>目录名为什么是 uuid 而不是账号 slug</h2>
 * slug 会变（换邮箱、改名），记忆要能跟着人走；而且同一个账号将来挂多个周目时，
 * 一份记忆对应一个 id 才能分得开。
 *
 * <h2>它不负责"恢复记忆"</h2>
 * 这里只做"存下来"：从进程内 {@code PersonaService#state()} 取整份状态写成快照。
 * 读档时不会把记忆写回人格状态；切换/导入人格记忆不在本类职责内
 * （历史背景见 {@code docs/OPEN_QUESTIONS.md} Q35）。
 */
@Component
public class MemoryStore {

    private static final Logger log = LoggerFactory.getLogger(MemoryStore.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String STATE = "state.json";
    private static final String META = "meta.json";

    /** 单份快照上限：正常 350KB 左右；超过 8MB 说明拿到的不是状态而是别的东西。 */
    private static final long MAX_BYTES = 8L * 1024 * 1024;

    /** 账号根（{@code data/accounts}）。记忆目录是它下面每个账号里的 {@code memory/}。 */
    private final Path accountsRoot;
    /** 取人格状态 JSON 的来源；为 null = 测试/未装配，快照直接返回 false。 */
    private final java.util.function.Supplier<String> personaState;

    /**
     * 装配用。★ 多个构造器必须给这个标 {@code @Autowired}，否则 Spring 不知道用哪个
     * —— 这个项目已经因为同类问题炸过两次上下文。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public MemoryStore(org.springframework.beans.factory.ObjectProvider<ConfigLoader.Loaded> provider,
                       org.springframework.beans.factory.ObjectProvider<net.siniplise.noriosbackend.persona.PersonaService> personaProvider) {
        this(AccountStore.dataRootOf(provider.getIfAvailable(ConfigLoader::load)),
                () -> {
                    var svc = personaProvider.getIfAvailable();
                    return svc == null ? null : svc.state().toJson();
                });
    }

    /** 测试用：给 data 根（没有状态来源 ⇒ snapshot 直接返回 false）。 */
    public MemoryStore(Path dataRoot) {
        this(dataRoot, null);
    }

    /** 测试用：给 data 根与状态来源（返回 null 视作取不到）。 */
    public MemoryStore(Path dataRoot, java.util.function.Supplier<String> personaState) {
        this.accountsRoot = dataRoot.resolve("accounts");
        this.personaState = personaState;
        log.info("save: 记忆目录 {}", accountsRoot.toAbsolutePath());
    }

    /** 记忆快照的元信息（管理端/排障用）。 */
    public record Meta(String memoryId, String accountSlug, String savedAt, long bytes, boolean ok) {
    }

    public Path accountsRoot() {
        return accountsRoot;
    }

    /** 某个账号的记忆目录：{@code data/accounts/<uuid>/memory/}。 */
    public Path dirOf(String uuid) {
        return accountsRoot.resolve(uuid).resolve("memory");
    }

    /** 有没有这份记忆。 */
    public boolean exists(String memoryId) {
        return memoryId != null && Files.isRegularFile(dirOf(memoryId).resolve(STATE));
    }

    public long bytesOf(String memoryId) {
        if (memoryId == null) {
            return 0;
        }
        try {
            Path f = dirOf(memoryId).resolve(STATE);
            return Files.isRegularFile(f) ? Files.size(f) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    public Optional<Meta> metaOf(String memoryId) {
        if (memoryId == null) {
            return Optional.empty();
        }
        Path f = dirOf(memoryId).resolve(META);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readValue(Files.readString(f, StandardCharsets.UTF_8), Meta.class));
        } catch (IOException | JacksonException e) {
            log.warn("save: 读记忆元信息失败 {}: {}", f, e.toString());
            return Optional.empty();
        }
    }

    /**
     * 从进程内人格状态取一份快照存下来。
     *
     * <p>调用方是 {@code saveWriter} 线程。
     *
     * @return 是否真的写成功了；取不到人格状态时返回 false 且**不覆盖**已有快照
     */
    public boolean snapshot(String memoryId, String accountSlug) {
        if (memoryId == null || memoryId.isBlank() || personaState == null) {
            return false;
        }
        String json;
        try {
            json = personaState.get();
        } catch (RuntimeException e) {
            log.warn("save: 取人格状态失败（保留旧快照）: {}", e.toString());
            return false;
        }
        if (json == null || json.isBlank()) {
            log.warn("save: 取到的人格状态为空（保留旧快照）");
            return false;
        }
        return writeSnapshot(memoryId, accountSlug, json);
    }

    /**
     * 写入一份快照（tmp + 原子替换）。
     *
     * <p>为什么先写 tmp 再 move：半份 JSON 的记忆比没有记忆更糟——下次读的时候才发现，
     * 而且 300KB 写一半被打断的概率并不低（关机、进程被杀）。
     */
    public boolean writeSnapshot(String memoryId, String accountSlug, String json) {
        if (memoryId == null || memoryId.isBlank() || json == null || json.isBlank()) {
            return false;
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            log.warn("save: 记忆快照 {} 字节，超过上限（{}），拒绝写入", bytes.length, MAX_BYTES);
            return false;
        }
        Path dir = dirOf(memoryId);
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(STATE + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, dir.resolve(STATE), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            // 元信息最后写：state 先落盘，meta 才是"这份快照有效"的标志
            Meta meta = new Meta(memoryId, accountSlug, Instant.now().toString(), bytes.length, true);
            Path metaTmp = dir.resolve(META + ".tmp");
            Files.writeString(metaTmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(meta),
                    StandardCharsets.UTF_8);
            Files.move(metaTmp, dir.resolve(META), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            log.debug("save: 记忆快照已存 {}（{} 字节，账号 {}）", memoryId, bytes.length, accountSlug);
            return true;
        } catch (IOException e) {
            log.error("save: 写记忆快照失败 {}: {}", memoryId, e.toString());
            return false;
        }
    }

    /** 所有有记忆快照的账号 uuid（排障/管理端用）。 */
    public List<String> list() {
        List<String> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(accountsRoot)) {
            dirs.filter(Files::isDirectory).forEach(d -> {
                if (Files.isRegularFile(d.resolve("memory").resolve(STATE))) {
                    out.add(d.getFileName().toString());
                }
            });
        } catch (IOException e) {
            log.warn("save: 列记忆目录失败: {}", e.toString());
        }
        out.sort(String::compareTo);
        return out;
    }

    /** 读出来（只给排障用；本类不负责恢复，见类注释）。 */
    public Optional<String> readState(String memoryId) {
        if (!exists(memoryId)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(dirOf(memoryId).resolve(STATE), StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("save: 读记忆快照失败 {}: {}", memoryId, e.toString());
            return Optional.empty();
        }
    }

}
