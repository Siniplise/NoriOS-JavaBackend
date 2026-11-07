package net.siniplise.noriosbackend.save;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.siniplise.noriosbackend.store.ScriptStateSnapshot;

/**
 * 存档结构（`data/saves/slot-NN.json`）。
 *
 * <h2>设计原则</h2>
 * <ol>
 *   <li><b>第一行就是版本号</b>：{@code schemaVersion}。以后改结构必须先能读出旧档，
 *       没有版本号的存档迟早会变成"只能删掉重开"；</li>
 *   <li><b>按归属分节</b>：每一节只有一个写入者，改结构时只动自己那节；</li>
 *   <li><b>记忆不复制</b>：记忆本体在 25503（`nori_llm_state.json`，427KB）。
 *       存档只留 <b>指针 + 摘要</b>——复制一份就会出现"两份记忆谁为准"的问题；</li>
 *   <li><b>facts 保持顺序</b>：`LinkedHashSet` 的插入序就是游戏事实的到达序，
 *       重排会让"先解锁后记忆"的判断错位。</li>
 * </ol>
 *
 * <h2>字段</h2>
 * <pre>
 * schemaVersion  1
 * slot           1..maxSlots
 * savedAt        ISO-8601（带时区）
 * app            写入者版本（排查"这档是哪版存的"）
 * game           上游实物标识：bundle md5 + exe 名（换版本后行为会变）
 * session        phase / cartridge / ended / seq / facts[]
 * script         台词闸门与轮换（done / rotation / memoryWritten）
 * speech         待播队列 + epoch（停机时队列不该丢）
 * persona        指向 25503 的指针：provider / stateDigest / note / memoryId
 * ui             **前端窗口状态**（哪个窗口、摆在哪、是否最小化）—— schema 2 新增
 * </pre>
 *
 * <h2>schema 2 改了什么</h2>
 * <ul>
 *   <li>加 {@code ui}：窗口布局以前只存在浏览器里（跟账号无关），换设备就没了；</li>
 *   <li>{@code persona} 加 {@code memoryId}：记忆快照的目录名，与 slug 解耦（slug 会变）；</li>
 *   <li>{@code speech.pending} 终于有内容了（之前一直写空数组，读档等于把排队中的台词丢掉）。</li>
 * </ul>
 * v1 的旧档仍然可读：{@code ui} 缺失按"没有窗口信息"处理，{@code memoryId} 缺失按"没挂记忆"处理。
 */
public record SaveGame(
        int schemaVersion,
        int slot,
        String savedAt,
        App app,
        GameVersion game,
        Session session,
        Script script,
        Speech speech,
        PersonaRef persona,
        Ui ui) {

    /** 当前结构版本。加字段不涨版本；改语义/删字段才涨。 */
    public static final int CURRENT_SCHEMA = 2;

    /**
     * 老档（v1）没有 {@code ui}，Jackson 会给 null。
     * 在这里统一成"空布局"，免得每个调用点都要判空。
     */
    public SaveGame {
        if (ui == null) {
            ui = Ui.empty();
        }
    }

    /** 写入者标识。 */
    public record App(String name, String version) {
    }

    /**
     * 上游实物：换 bundle / 换 exe / 换上游地址，行为都可能不同，存档必须记下来。
     *
     * <p>{@code bundle} 是前端打包产物的指纹（`NormalApp-*.js` 的 md5 前 10 位）。
     * 启动时不做探测（那会给"能起服务"凭空加一个对上游的依赖），所以这里可能是
     * {@code "unknown"}——**宁可写 unknown，也不要把上游 URL 塞进这个字段**（语义混了比空着糟）。
     */
    public record GameVersion(String upstream, String bundle, String exe) {
    }

    /** 会话状态。 */
    public record Session(String phase, String cartridge, boolean ended, long seq, List<String> facts) {
        public Session {
            facts = facts == null ? List.of() : List.copyOf(facts);
        }
    }

    /** 台词状态（与 {@link ScriptStateSnapshot} 同构）。 */
    public record Script(Map<String, Long> done, Map<String, Integer> rotation,
                         Set<String> memoryWritten) {
        public Script {
            done = done == null ? Map.of() : new LinkedHashMap<>(done);
            rotation = rotation == null ? Map.of() : new LinkedHashMap<>(rotation);
            memoryWritten = memoryWritten == null ? Set.of() : Set.copyOf(memoryWritten);
        }

        public static Script from(ScriptStateSnapshot snapshot) {
            return new Script(snapshot.done(), snapshot.rotation(), snapshot.memoryWritten());
        }

        public ScriptStateSnapshot toSnapshot() {
            return ScriptStateSnapshot.of(done, rotation, memoryWritten);
        }
    }

    /** 待播台词（存档时还在队列里的话）。 */
    public record Speech(List<PendingLine> pending, long epoch) {
        public Speech {
            pending = pending == null ? List.of() : List.copyOf(pending);
        }

        public record PendingLine(String qid, int qpart, int qof, String text, String emotion) {
        }

        /**
         * 从语音队列的只读快照造一份。
         *
         * <p>队列里的 {@code Line} 与 {@link PendingLine} 字段一一对应；
         * 这里显式翻译而不是复用一个公共类型，是因为存档是**对外契约**（会写进 JSON），
         * 而队列是内部实现——将来队列加字段不该悄悄改变存档格式。
         */
        public static Speech fromLines(List<net.siniplise.noriosbackend.speech.SpeechQueue.Line> lines,
                                       long epoch) {
            if (lines == null || lines.isEmpty()) {
                return new Speech(List.of(), epoch);
            }
            List<PendingLine> out = new ArrayList<>(lines.size());
            for (var l : lines) {
                out.add(new PendingLine(l.qid(), l.qpart(), l.qof(), l.text(), l.emotion()));
            }
            return new Speech(out, epoch);
        }
    }

    /**
     * 记忆在 25503，这里只留指针。
     *
     * @param memoryId 记忆快照的目录名（{@code data/memory/<memoryId>/}）。
     *                 缺失 = 这份档没挂记忆（用户 2026-11-01 决定暂不隔离记忆时的正常状态）。
     */
    public record PersonaRef(String provider, String stateDigest, String note, String memoryId) {

        /** 没挂记忆时的写法（老代码路径用）。 */
        public static PersonaRef detached(String provider, String digest, String note) {
            return new PersonaRef(provider, digest, note, null);
        }
    }

    /**
     * 前端窗口状态（schema 2 新增）。
     *
     * <p><b>坐标一律归一化</b>（0..1 的视口比例），不存像素：
     * 2560 宽的屏幕上摆在右边的窗口，存像素到 1366 的笔记本上会跑到屏幕外。
     *
     * <p>{@code id} 必须是**应用自己的窗口标识**（explorer / mail / terminal…），
     * 不能用 DOM 生成的 id —— 那种 id 刷新一次就变，读档时对不上。
     */
    public record Ui(List<Window> windows, String focused) {

        public Ui {
            windows = windows == null ? List.of() : List.copyOf(windows);
        }

        public static Ui empty() {
            return new Ui(List.of(), null);
        }

        /** 一个窗口。{@code x/y} 是左上角，{@code w/h} 是宽高，全部是视口比例。 */
        public record Window(String id, String kind, double x, double y, double w, double h,
                             int z, boolean minimized, boolean tearoff) {
        }
    }

    /** 新档（不带窗口布局）。 */
    public static SaveGame of(int slot, String appVersion, String upstream, String bundle, String exe,
                              Session session, Script script, Speech speech, PersonaRef persona) {
        return of(slot, appVersion, upstream, bundle, exe, session, script, speech, persona,
                Ui.empty());
    }

    /** 新档（带窗口布局）。 */
    public static SaveGame of(int slot, String appVersion, String upstream, String bundle, String exe,
                              Session session, Script script, Speech speech, PersonaRef persona,
                              Ui ui) {
        return new SaveGame(CURRENT_SCHEMA, slot, Instant.now().toString(),
                new App("nori-backend", appVersion), new GameVersion(upstream, bundle, exe),
                session, script, speech, persona, ui);
    }

    /** 结构是否可读（版本比当前新就不认识）。 */
    public boolean readableByThisVersion() {
        return schemaVersion >= 1 && schemaVersion <= CURRENT_SCHEMA;
    }
}
