package net.siniplise.noriosbackend.persona.state;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code nori_llm_state.json} 的读写层，逐条对齐 {@code n_llm.js:200-240}。
 *
 * <h2>四条不能丢的语义（都是踩过坑的）</h2>
 * <ol>
 *   <li><b>原子写</b>：先写 {@code .tmp}，再 {@code rename} 覆盖。直接写主文件时进程被杀会留下半截 JSON，
 *       下次启动就只能回退备份。</li>
 *   <li><b>一代滚动备份</b>：rename 之前先 {@code copy(主文件 → .bak)}，备份永远 trailing by one write。</li>
 *   <li><b>无变化跳过</b>（P0-3）：内容没变就**不写盘**。save() 会被大量"其实什么都没改"的调用碰到
 *       （切同一幕、flush 空转、重复注入同一句台词），旧实现每次都序列化 264KB + 备份。
 *       ⚠ 必须同时查 {@code Files.exists(主文件)}：主文件被外部删掉时要能重建，否则"跳过"会让 state 永久消失。</li>
 *   <li><b>合并窗口</b>：{@code NORI_SAVE_COALESCE_MS}（默认 500ms）内的多次 save 只落一次盘。</li>
 * </ol>
 *
 * <h2>线程</h2>
 * 读写都在本对象锁内完成；合并定时器用单线程 daemon，关进程不会拖住 JVM。
 */
public final class PersonaStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PersonaStore.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 当前绑定的账户人格文件；{@code null} = 未绑定（启动未登录 / 已卸载）。 */
    private Path stateFile;
    private Path bakFile;
    private Path tmpFile;
    private final long coalesceMs;

    private final ScheduledExecutorService timer;
    private final Object lock = new Object();

    private PersonaState state;
    private String lastWrittenJson = "";
    private boolean dirty;
    private ScheduledFuture<?> pending;
    private long lastWriteAt;

    public PersonaStore(Path stateFile) {
        this(stateFile, envCoalesceMs());
    }

    /** 未绑定账户的共享实例（启动未登录）：登录后由 {@code PersonaService.switchAccount} 绑到账户人格文件。 */
    public PersonaStore() {
        this((Path) null, envCoalesceMs());
    }

    public PersonaStore(Path stateFile, long coalesceMs) {
        if (stateFile != null) {
            bindPaths(stateFile);
        }
        this.coalesceMs = Math.max(0, Math.min(5000, coalesceMs));
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "persona-state-save");
            t.setDaemon(true);
            return t;
        });
    }

    private void bindPaths(Path file) {
        this.stateFile = file.toAbsolutePath();
        this.bakFile = Path.of(this.stateFile + ".bak");
        this.tmpFile = Path.of(this.stateFile + ".tmp");
    }

    /** 当前是否绑定了某个账户的人格文件。 */
    public boolean isBound() {
        synchronized (lock) {
            return stateFile != null;
        }
    }

    /**
     * 换绑到另一个账户的人格文件。
     *
     * <p>顺序：把旧账户的脏数据落盘 → 取消还没跑的合并写 → 清掉内存里的旧 state →
     * 换成新文件路径。**不自动 load**，由调用方（{@code PersonaService.switchAccount}）显式 load。
     */
    public void rebind(Path newStateFile) {
        synchronized (lock) {
            if (stateFile != null) {
                flushLocked();
            }
            cancelPendingLocked();
            state = null;
            lastWrittenJson = "";
            dirty = false;
            bindPaths(newStateFile);
        }
    }

    /** 卸载：落盘当前账户、清内存、解绑（关世界 / 登出）。 */
    public void unload() {
        synchronized (lock) {
            if (stateFile != null) {
                flushLocked();
            }
            cancelPendingLocked();
            state = null;
            lastWrittenJson = "";
            dirty = false;
            stateFile = null;
            bakFile = null;
            tmpFile = null;
        }
    }

    private void cancelPendingLocked() {
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
    }

    private static long envCoalesceMs() {
        String raw = System.getenv("NORI_SAVE_COALESCE_MS");
        try {
            return raw == null || raw.isBlank() ? 500 : Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 500;
        }
    }

    /** 主文件 → 备份 → 新档，三级回退；坏档不抛，退化成 fresh（与 JS 的 try/catch 一致）。 */
    public PersonaState load() {
        synchronized (lock) {
            if (stateFile == null) {
                // 未绑定账户：给一份临时空态（不落盘），登录后 switchAccount 会换绑并真正 load
                if (state == null) {
                    state = PersonaState.fresh();
                }
                return state;
            }
            PersonaState loaded = readFile(stateFile);
            if (loaded == null) {
                loaded = readFile(bakFile);
                if (loaded != null) {
                    log.warn("persona-state: 主文件读不出来，已回退备份 {}", bakFile);
                }
            }
            if (loaded == null) {
                loaded = PersonaState.fresh();
                log.info("persona-state: 没有可用存档，从 fresh() 开始（{}）", stateFile);
            }
            state = loaded;
            lastWrittenJson = loaded.toJson();
            return loaded;
        }
    }

    private PersonaState readFile(Path file) {
        if (!Files.exists(file)) {
            return null;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return null;
            }
            JsonNode node = MAPPER.readTree(text);
            return PersonaState.from(node);
        } catch (IOException | RuntimeException e) {
            log.warn("persona-state: 解析失败 {}: {}", file.getFileName(), e.toString());
            return null;
        }
    }

    public PersonaState state() {
        synchronized (lock) {
            if (state == null) {
                load();
            }
            return state;
        }
    }

    /** 标脏 + 排一次合并写盘。已有排程就不重复排（JS 的 {@code if (stateTimer) return}）。 */
    public void save() {
        synchronized (lock) {
            if (stateFile == null) {
                return;   // 未绑定账户：临时态不写盘
            }
            if (state == null) {
                load();
            }
            dirty = true;
            if (pending != null && !pending.isDone()) {
                return;
            }
            long wait = Math.max(0, coalesceMs - (System.currentTimeMillis() - lastWriteAt));
            pending = timer.schedule(this::flushQuietly, wait, TimeUnit.MILLISECONDS);
        }
    }

    /** 立刻写盘（关服 / 需要确定性落盘时用）。 */
    public void flush() {
        synchronized (lock) {
            flushLocked();
        }
    }

    private void flushQuietly() {
        try {
            synchronized (lock) {
                flushLocked();
            }
        } catch (RuntimeException e) {
            log.warn("persona-state: 后台写盘失败: {}", e.toString());
        }
    }

    private void flushLocked() {
        if (!dirty || state == null || stateFile == null) {
            return;
        }
        dirty = false;
        writeNowLocked();
    }

    private void writeNowLocked() {
        String json = state.toJson();
        // ★ 无变化跳过：但主文件必须真的还在（否则 state 永久消失）
        if (json.equals(lastWrittenJson) && Files.exists(stateFile)) {
            lastWriteAt = System.currentTimeMillis();
            return;
        }
        try {
            Files.createDirectories(stateFile.getParent());
            Files.writeString(tmpFile, json, StandardCharsets.UTF_8);
            if (Files.exists(stateFile)) {
                try {
                    Files.copy(stateFile, bakFile, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    log.debug("persona-state: 备份失败（继续写主文件）: {}", e.toString());
                }
            }
            try {
                Files.move(tmpFile, stateFile,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // Windows 上 rename 到已存在文件可能失败 ⇒ 回退直写（原子性差一点，但不丢）
                Files.writeString(stateFile, json, StandardCharsets.UTF_8);
                Files.deleteIfExists(tmpFile);
            }
            lastWrittenJson = json;
            lastWriteAt = System.currentTimeMillis();
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmpFile);
            } catch (IOException ignored) {
                // 删临时文件失败不影响主流程
            }
            throw new UncheckedIOException("persona-state: 写盘失败 " + stateFile, e);
        }
    }

    /** 关服：把排程中的写盘落地，再停定时器。 */
    @Override
    public void close() {
        synchronized (lock) {
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
            flushLocked();
        }
        timer.shutdown();
        try {
            if (!timer.awaitTermination(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS)) {
                timer.shutdownNow();
            }
        } catch (InterruptedException e) {
            timer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
