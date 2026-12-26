package net.siniplise.noriosbackend.content;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 世界包（{@code live_world_pack.json}）里的「内容层索引」。
 *
 * <h2>它解决什么问题</h2>
 * 官方服务器在玩家读信 / 下载 / 解锁线程时，会替客户端把「事实」（{@code read_fact} /
 * {@code download_fact} / {@code recover_when}）写进世界状态，客户端只看事实决定
 * 「这封信算不算已读」「这个文件在不在下载目录」。本地后端没有那个服务端，
 * 于是这些事实永远不会到达：信一直算未读、下载按钮点了没反应、密封卷永远打不开、
 * 归档区恢复码取不到（QFR 面板不亮）。
 *
 * <p>世界包本身已经写明了这些映射，只是散在 {@code mail_artifacts} / {@code file_artifacts} /
 * {@code signal_thread_artifacts} / {@code signal_message_artifacts} 四个数组里，
 * 且键名不统一（{@code read_fact} 与 {@code download_fact} 二选一）。这个类在启动时把整个包扫一遍，
 * 摊平成几张表，之后 {@link ArtifactHooks} 只查表、不再碰 IO。
 *
 * <h2>为什么遍历而不是按顶层键取</h2>
 * 上游 Node 版就是这么做的（{@code loadArtifactFacts} 的 {@code visit}）：顶层键名会随世界包版本变，
 * 但「带 {@code id} 和 {@code data} 的对象就是一个工件」这条约定很稳。为了不因某个版本多套一层
 * 包装就漏掉全部工件，这里照抄同一套遍历（深度上限 9、{@code id} 去重）。
 *
 * <h2>失败时为什么不抛</h2>
 * 世界包缺失/损坏只影响「读信置已读」这类补偿；让整个服务起不来，代价远大于收益。
 * 失败时返回空包（{@link #loaded()} 为 {@code false}），
 * {@link ArtifactHooks#readFactFor} 会退化成「官方约定」的 {@code mail.x -> x.read} 兜底。
 *
 * <p>本类只做 IO + 纯计算，不持有线程、不发网络请求；所有视图都可安全共享。
 */
public final class WorldPack {

    private static final Logger log = LoggerFactory.getLogger(WorldPack.class);

    /** 遍历深度上限。与上游一致：再深就不是工件了，是无尽嵌套的脏数据。 */
    private static final int MAX_DEPTH = 9;

    /** 只有这四类对象承载「读/下载事实」。{@code browser_pages} 之类没有事实可补。 */
    private static final Set<String> ART_KINDS = Set.of("mail", "file", "signal_thread", "signal_message");

    /**
     * 客户端能点开的工件类型（{@code manifold.artifacts.request} 的 {@code artifactType}）。
     *
     * <p>前四类在节点上自带 {@code type}；{@code browser_page} 例外 —— 世界包把它们放在
     * {@code browser_pages} 数组里，元素只有 {@code key/id/data}，没有 {@code type}，
     * 类型得由**所在的数组名**推出来（见 {@link #typeOf}）。
     */
    private static final Set<String> ARTIFACT_TYPES =
            Set.of("mail", "file", "signal_thread", "signal_message", "app", "browser_page");

    /** 元素没有 {@code type} 时，靠数组名认类型的字段。 */
    private static final String BROWSER_PAGES_FIELD = "browser_pages";

    /**
     * 账户恢复码：{@code XXXX-XXXX-XXXX-XXXX}。
     *
     * <p>只认「消息」段（见 {@link #MSG_SECTION}）：邮箱段和 GetHub 段里的码是空格分隔的
     * 另一种格式，混进来会让玩家拿到一堆无效恢复码。
     */
    private static final Pattern RECOVERY_CODE =
            Pattern.compile("[A-Za-z0-9]{4}-[A-Za-z0-9]{4}-[A-Za-z0-9]{4}-[A-Za-z0-9]{4}");

    /** 正文按 {@code ^---} 切段（Markdown 分隔线）。 */
    private static final Pattern SECTION_SPLIT = Pattern.compile("^---\\s*", Pattern.MULTILINE);

    /** 「消息」段的段头（切段后段首是 {@code 消息 ---}）。 */
    private static final Pattern MSG_SECTION = Pattern.compile("^消息\\s*---");

    /**
     * 解锁批次的余量：同一次 {@code surfacedAt} 的消息全部可见，再给 5 分钟宽限。
     * 更晚出现的（丹尼尔的死信、附件）仍走官方时间轴，不能被这里提前放出来。
     */
    private static final long SIG_UNLOCK_MARGIN_MS = 300_000L;

    /**
     * 文件名分词时丢弃的纯格式词。它们对「这是哪个文件」没有区分度，
     * 留着只会让 {@code a.pdf} 命中所有 PDF。
     */
    private static final Set<String> DL_STOP =
            Set.of("pdf", "exe", "zip", "txt", "jpg", "jpeg", "png", "doc", "md", "file");

    /** 结尾扩展名（2~5 位字母数字）。只剥一层，与 JS 的 {@code /\.[a-z0-9]{2,5}$/} 一致。 */
    private static final Pattern EXT_TAIL = Pattern.compile("\\.[a-z0-9]{2,5}$");

    /** 归一化时抹掉的非字母数字：分隔符、中文、标点全算。 */
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    /** 分词归一化时把非字母数字替换成的分隔符。 */
    private static final Pattern NON_ALNUM_TO_SPACE = Pattern.compile("[^a-z0-9]+");

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    /** 读文件上限：正常包 10 MB 上下；超过说明路径指错了（比如指到一个目录或视频）。 */
    private static final long MAX_BYTES = 64L * 1024 * 1024;

    private final Map<String, String> artFacts;
    private final Map<String, Gate> fileGates;
    private final Map<String, String> fileDownloads;
    private final Map<String, String> threadFacts;
    private final Map<String, List<String>> threadMsgs;
    private final Map<String, String> msgFacts;
    private final Set<String> recoveryCodes;
    private final String tempPassword;
    private final long sigUnlockBatch;
    /**
     * 原始工件：{@code type → [{id,type,data,surfacedAt?}, ...]}（按包里出现顺序）。
     *
     * <p>之前的版本只萃取 fact 映射，工件本体（{@code subject/body_md/body_html/...}）被丢掉了，
     * 于是客户端拿不到任何可显示的内容。这里留一份只读视图给 {@link ArtifactStore}。
     */
    private final Map<String, List<JsonNode>> artifactsByType;
    private final boolean loaded;

    /**
     * 密封卷的闸门：{@code recover_when} 事实 + 算力阈值。
     *
     * @param fact      恢复后该发的事实（{@code recover.xxx}）
     * @param threshold 需要的算力（{@code variables.idle.maxCompute}）；{@code null} 表示与算力无关，
     *                  这种卷不由 {@link ArtifactHooks#recoverable} 处理
     */
    public record Gate(String fact, Double threshold) {
    }

    /** 从世界包加载。文件缺失/解析失败时得到空包并 warn，不抛。 */
    public WorldPack(Path json) {
        Acc acc = load(json);
        if (acc == null) {
            this.artFacts = Map.of();
            this.fileGates = Map.of();
            this.fileDownloads = Map.of();
            this.threadFacts = Map.of();
            this.threadMsgs = Map.of();
            this.msgFacts = Map.of();
            this.recoveryCodes = Set.of();
            this.tempPassword = "";
            this.sigUnlockBatch = 0L;
            this.artifactsByType = Map.of();
            this.loaded = false;
            return;
        }
        this.artFacts = Collections.unmodifiableMap(acc.artFacts);
        this.fileGates = Collections.unmodifiableMap(acc.fileGates);
        this.fileDownloads = Collections.unmodifiableMap(acc.fileDownloads);
        this.threadFacts = Collections.unmodifiableMap(acc.threadFacts);
        Map<String, List<String>> msgs = new LinkedHashMap<>();
        acc.threadMsgs.forEach((k, v) -> msgs.put(k, List.copyOf(v)));
        this.threadMsgs = Collections.unmodifiableMap(msgs);
        this.msgFacts = Collections.unmodifiableMap(acc.msgFacts);
        this.recoveryCodes = Collections.unmodifiableSet(acc.recoveryCodes);
        this.tempPassword = acc.tempPassword;
        this.sigUnlockBatch = acc.sigUnlockBatch;
        Map<String, List<JsonNode>> raws = new LinkedHashMap<>();
        acc.rawByType.forEach((k, v) -> raws.put(k, List.copyOf(v)));
        this.artifactsByType = Collections.unmodifiableMap(raws);
        this.loaded = true;
    }

    /** 工件 id → 读/下载事实（{@code mail.advisory → mail.advisory.read}）。 */
    public Map<String, String> artFacts() {
        return artFacts;
    }

    /** 密封卷 id → 闸门（归档区恢复用）。 */
    public Map<String, Gate> fileGates() {
        return fileGates;
    }

    /** 文件 id → 下载事实。包含「邮件附件名 ↔ 文件名」匹配的结果与几条硬编码补充。 */
    public Map<String, String> fileDownloads() {
        return fileDownloads;
    }

    /** 线程 id → 线程已读事实。 */
    public Map<String, String> threadFacts() {
        return threadFacts;
    }

    /** 线程 id → 该线程内消息 id（按包里出现顺序）。 */
    public Map<String, List<String>> threadMsgs() {
        return threadMsgs;
    }

    /** 消息 id → 已读事实。包里绝大多数消息没写这条，靠 {@link ArtifactHooks} 的 {@code dm1} 兜底。 */
    public Map<String, String> msgFacts() {
        return msgFacts;
    }

    /** Signal 账号恢复码（已大写）。 */
    public Set<String> recoveryCodes() {
        return recoveryCodes;
    }

    /** {@code variables.signalTempPassword}；没写就是空串。 */
    public String tempPassword() {
        return tempPassword;
    }

    /**
     * 「解锁那一刻的短信批次」时间上限（毫秒时间戳，已含 5 分钟余量）；包里没有信号工件时为 0。
     * 客户端用它判断「账号解锁前此刻就该看得见的消息」，避免解锁后还要等官方时间轴。
     */
    public long sigUnlockBatch() {
        return sigUnlockBatch;
    }

    /**
     * 原始工件视图：{@code type → 只读工件节点}。
     *
     * <p>节点形状就是前端 schema 要的 {@code {id,type,data,surfacedAt?}}：
     * 只保留这四个字段，其余包装字段（{@code key/aliases} 等）不进通道。
     * 返回的 {@link JsonNode} 是加载期解析树的一份引用，**调用方不得修改**。
     */
    public Map<String, List<JsonNode>> artifactsByType() {
        return artifactsByType;
    }

    /** 包是否真的读到了。{@code false} 表示后面所有表都是空的（走兜底逻辑）。 */
    public boolean loaded() {
        return loaded;
    }

    // ───────────────────────── 文件名匹配（纯函数，逐条对齐 Node 版） ─────────────────────────

    /**
     * 归一化：小写 → 剥一层扩展名 → 抹掉所有非字母数字。
     *
     * <p>{@code QFR-9000.exe} 与 {@code qfr_9000} 归一化后都是 {@code qfr9000}。
     *
     * <p><b>注意中文</b>：非字母数字会被整段抹掉，所以 {@code 账户恢复码.txt} 归一化是空串。
     * 这不是笔误 —— 上游的「账户恢复码」文件靠 {@code display_path} 子串识别，
     * 不走文件名匹配；保持一致才能让下载门控与官方行为同步。
     */
    public static String dlNorm(String s) {
        String v = s == null ? "" : s.toLowerCase(Locale.ROOT);
        v = EXT_TAIL.matcher(v).replaceFirst("");
        return NON_ALNUM.matcher(v).replaceAll("");
    }

    /**
     * 两个文件名「是不是同一个文件」。
     *
     * <p>除了相等还允许互相包含，因为附件名常带前缀（{@code 附件_QFR-9000.exe}）。
     *
     * <p><b>上游的宽松之处，这里照抄</b>：没有长度下限。归一化后只剩一个字符的名字
     * （比如纯中文名 {@code F公司.txt} → {@code f}）会命中任何含该字符的文件名。
     * 加长度下限看似更对，但会改变哪些文件被判定为「可下载」，与官方包对不上；宁可留着。
     */
    public static boolean dlNameEq(String a, String b) {
        String x = dlNorm(a);
        String y = dlNorm(b);
        if (x.isEmpty() || y.isEmpty()) {
            return false;
        }
        return x.equals(y) || x.contains(y) || y.contains(x);
    }

    /**
     * 客户端自己发的 {@code *.downloaded} 事实 → 它指的是哪个文件。
     *
     * <p>与 {@link #dlNameEq} 的差别就是这里的三道长度闸门：{@code stem} 至少 3 位、
     * 文件名至少 4 位才参与「包含」判断，文件 id 至少 4 位才参与。
     * 少一道就会让 {@code qfr.downloaded} 把 {@code file.qfr_exe} 之外的文件也点亮。
     *
     * @param stem     去掉 {@code .downloaded} 后缀的事实前缀（如 {@code qfr}）
     * @param fileId   文件工件 id（如 {@code file.qfr_exe}）
     * @param fileName 文件名（如 {@code QFR-9000.exe}）
     */
    public static boolean dlMatchFact(String stem, String fileId, String fileName) {
        String k = dlNorm(stem);
        if (k.length() < 3) {
            return false;
        }
        String nm = dlNorm(fileName);
        String id = dlNorm(fileId);
        if (nm.length() >= 4 && (nm.contains(k) || k.contains(nm))) {
            return true;
        }
        return id.length() >= 4 && id.contains(k);
    }

    /**
     * 文件名分词：小写 → 非字母数字变空格 → 丢掉长度 &lt; 4 的词与 {@link #DL_STOP} 里的格式词。
     *
     * <p>上游目前没有调用点（下载匹配走 {@link #dlNameEq} / {@link #dlMatchFact}），
     * 但这条规则是「宽松匹配」出问题时的退路，随匹配函数一起移植，避免下次改匹配时再翻 JS。
     */
    public static List<String> dlTokens(String s) {
        String v = s == null ? "" : s.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String t : NON_ALNUM_TO_SPACE.matcher(v).replaceAll(" ").trim().split(" ")) {
            if (t.length() >= 4 && !DL_STOP.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    // ───────────────────────────────── 加载 ─────────────────────────────────

    /** 加载期间的临时容器：先可变地收集，最后一次性冻结成不可变视图。 */
    private static final class Acc {
        final Map<String, String> artFacts = new LinkedHashMap<>();
        final Map<String, Gate> fileGates = new LinkedHashMap<>();
        final Map<String, String> fileDownloads = new LinkedHashMap<>();
        final Map<String, String> threadFacts = new LinkedHashMap<>();
        final Map<String, List<String>> threadMsgs = new LinkedHashMap<>();
        final Map<String, String> msgFacts = new LinkedHashMap<>();
        final Set<String> recoveryCodes = new LinkedHashSet<>();
        /** 文件 id → {folder, name}，只在加载期用于附件名匹配，不对外暴露。 */
        final Map<String, String[]> fileMeta = new LinkedHashMap<>();
        /** 邮件附件：[文件名, 下载事实]。 */
        final List<String[]> dlMap = new ArrayList<>();
        final Set<String> seen = new LinkedHashSet<>();
        /** 工件本体：type → 规范化节点 {@code {id,type,data,surfacedAt?}}。 */
        final Map<String, List<ObjectNode>> rawByType = new LinkedHashMap<>();
        String tempPassword = "";
        long sigUnlockBatch = 0L;
    }

    /** @return 加载结果；失败返回 {@code null}（调用方退化成空包） */
    private static Acc load(Path json) {
        if (json == null) {
            log.warn("世界包路径为空，内容层（读信/下载/归档恢复）全部降级为兜底行为");
            return null;
        }
        try {
            if (!Files.isRegularFile(json)) {
                log.warn("世界包不存在：{}，内容层降级为兜底行为", json);
                return null;
            }
            long size = Files.size(json);
            if (size > MAX_BYTES) {
                log.warn("世界包过大（{} 字节 > {}），拒绝读取：{}", size, MAX_BYTES, json);
                return null;
            }
            String raw = Files.readString(json, StandardCharsets.UTF_8);
            JsonNode doc = MAPPER.readTree(raw);
            Acc acc = new Acc();
            visit(doc, 0, acc, "");
            finish(doc, acc);
            log.info("世界包已加载 {}：读/下载事实 {} 条、密封卷 {} 个、下载门控 {} 条、线程 {}/{}、消息事实 {} 条、"
                            + "恢复码 {} 个、临时密码={}",
                    json.getFileName(), acc.artFacts.size(), acc.fileGates.size(), acc.fileDownloads.size(),
                    acc.threadFacts.size(), acc.threadMsgs.size(), acc.msgFacts.size(),
                    acc.recoveryCodes.size(), acc.tempPassword.isEmpty() ? "无" : "有");
            return acc;
        } catch (IOException | RuntimeException e) {
            // 解析失败也要让服务起来：内容层缺失只影响补偿，起不来才是事故。
            log.warn("世界包加载失败（{}）：{}，内容层降级为兜底行为", json, e.toString());
            log.debug("世界包加载异常详情", e);
            return null;
        }
    }

    /**
     * 深度优先遍历，把每个「带 id + data 的对象」当成工件处理一次（同 id 只认第一个）。
     *
     * <p>注意命中工件后仍要继续往下走：工件的 {@code data} 里可能嵌着别的工件。
     */
    private static void visit(JsonNode node, int depth, Acc acc, String field) {
        if (node == null || depth > MAX_DEPTH) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node.values()) {
                visit(child, depth + 1, acc, field);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        JsonNode id = node.get("id");
        JsonNode data = node.get("data");
        if (id != null && id.isString() && data != null && data.isObject() && acc.seen.add(id.asString())) {
            collect(node, id.asString(), data, acc);
            captureRaw(node, id.asString(), data, field, acc);
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            JsonNode v = e.getValue();
            if (v != null && (v.isObject() || v.isArray())) {
                visit(v, depth + 1, acc, e.getKey());
            }
        }
    }

    /**
     * 工件类型。节点自带 {@code type} 时用它；没有时（{@code browser_pages} 的元素）
     * 靠数组名推出 {@code browser_page}，其余无类型对象不算工件。
     */
    private static String typeOf(JsonNode node, String field) {
        String type = text(node, "type");
        if (!type.isEmpty()) {
            return type;
        }
        return BROWSER_PAGES_FIELD.equals(field) ? "browser_page" : "";
    }

    /**
     * 留一份原始工件（只保留前端 schema 认的四个字段）。
     *
     * <p>不做 deepCopy：{@code browser_pages} 单页正文几十 KB、全包 359 页，
     * 每次加载都复制一遍没有收益；解析树在加载后只读。
     */
    private static void captureRaw(JsonNode node, String id, JsonNode data, String field, Acc acc) {
        String type = typeOf(node, field);
        if (!ARTIFACT_TYPES.contains(type)) {
            return;
        }
        ObjectNode art = MAPPER.createObjectNode();
        art.put("id", id);
        art.put("type", type);
        art.set("data", data);
        JsonNode surfacedAt = node.get("surfacedAt");
        if (surfacedAt != null && surfacedAt.isNumber()) {
            art.set("surfacedAt", surfacedAt);
        }
        // browser_pages 的 key 不进通道（schema 里没有），但 ArtifactStore 查找时要用
        JsonNode key = node.get("key");
        if (key != null && key.isString() && !key.asString().isEmpty()) {
            art.put("_lookup", key.asString());
        }
        // browser_pages 的 aliases 同样不进通道，但 ArtifactStore 要拿它做查找键：
        // 有的页（特别是 drive 的 file 页面）只登记了 https，用户从 http 页点过去要能命中。
        JsonNode aliases = node.get("aliases");
        if (aliases != null && aliases.isArray() && !aliases.isEmpty()) {
            art.set("_aliases", aliases);
        }
        acc.rawByType.computeIfAbsent(type, k -> new ArrayList<>()).add(art);
    }

    /** 单个工件的派生：读/下载事实、信号线程与消息、文件元数据与闸门、邮件附件。 */
    private static void collect(JsonNode node, String id, JsonNode data, Acc acc) {
        String type = text(node, "type");

        if (ART_KINDS.contains(type)) {
            String f = text(data, "read_fact");
            if (f.isEmpty()) {
                f = text(data, "download_fact");
            }
            if (!f.isEmpty()) {
                acc.artFacts.put(id, f);
            }
        }

        if ("signal_thread".equals(type) || "signal_message".equals(type)) {
            JsonNode ts = node.get("surfacedAt");
            if (ts != null && ts.isNumber() && ts.asDouble() > 0) {
                long ms = ts.asLong();
                if (acc.sigUnlockBatch == 0L || ms < acc.sigUnlockBatch) {
                    acc.sigUnlockBatch = ms;
                }
            }
            String tid = text(data, "thread_id");
            if (tid.isEmpty()) {
                tid = text(data, "threadId");
            }
            if ("signal_thread".equals(type) && !tid.isEmpty()) {
                String rf = text(data, "read_fact");
                if (!rf.isEmpty()) {
                    acc.threadFacts.put(tid, rf);
                }
            }
            if ("signal_message".equals(type) && !tid.isEmpty()) {
                String rf = text(data, "read_fact");
                if (!rf.isEmpty()) {
                    acc.msgFacts.put(id, rf);
                }
                acc.threadMsgs.computeIfAbsent(tid, k -> new ArrayList<>()).add(id);
            }
        }

        if ("file".equals(type)) {
            String disp = text(data, "display_path");
            int slash = disp.lastIndexOf('/');
            String name = slash >= 0 ? disp.substring(slash + 1) : disp;
            acc.fileMeta.put(id, new String[] {text(data, "folder"), name});

            String recoverWhen = text(data, "recover_when");
            if (!recoverWhen.isEmpty()) {
                JsonNode th = data.get("threshold");
                acc.fileGates.put(id, new Gate(
                        recoverWhen, th != null && th.isNumber() ? Double.valueOf(th.asDouble()) : null));
            }

            if (disp.contains("账户恢复码") && data.get("body_md") != null && data.get("body_md").isString()) {
                collectRecoveryCodes(data.get("body_md").asString(), acc);
            }
        }

        if ("mail".equals(type)) {
            JsonNode attachments = data.get("attachments");
            if (attachments != null && attachments.isArray()) {
                for (JsonNode at : attachments.values()) {
                    if (at == null || !at.isObject()) {
                        continue;
                    }
                    String filename = text(at, "filename");
                    String fact = text(at, "download_fact");
                    if (!filename.isEmpty() && !fact.isEmpty()) {
                        acc.dlMap.add(new String[] {filename, fact});
                    }
                }
            }
        }
    }

    /** 只取「消息」段的恢复码：其余段落是另一种格式，混进来等于给玩家一堆废码。 */
    private static void collectRecoveryCodes(String body, Acc acc) {
        String msgSec = "";
        for (String section : SECTION_SPLIT.split(body, -1)) {
            if (MSG_SECTION.matcher(section).find()) {
                msgSec = section;
                break;
            }
        }
        if (msgSec.isEmpty()) {
            log.debug("账户恢复码文件里没有「消息」段，跳过");
            return;
        }
        Matcher m = RECOVERY_CODE.matcher(msgSec);
        while (m.find()) {
            acc.recoveryCodes.add(m.group().toUpperCase(Locale.ROOT));
        }
    }

    /** 遍历完成后的收尾：解锁批次余量、附件名 → 下载事实、几条官方包没写的补充项、临时密码。 */
    private static void finish(JsonNode doc, Acc acc) {
        if (acc.sigUnlockBatch != 0L) {
            acc.sigUnlockBatch += SIG_UNLOCK_MARGIN_MS;
        }

        // 邮件附件名 ↔ 文件工件名：同一个 PDF 在附件里叫 QFR-9000.exe，文件系统里也是这个名。
        for (Map.Entry<String, String[]> e : acc.fileMeta.entrySet()) {
            String fid = e.getKey();
            if (acc.fileDownloads.containsKey(fid)) {
                continue;
            }
            for (String[] pair : acc.dlMap) {
                if (dlNameEq(pair[0], e.getValue()[1])) {
                    acc.fileDownloads.put(fid, pair[1]);
                    break;
                }
            }
        }

        // ── 以下四条的下载事实在官方世界包里没有对应字段（只有邮件正文里的按钮），是我们补的 ──
        if (acc.fileMeta.containsKey("file.paper_pdf")) {
            acc.fileDownloads.put("file.paper_pdf", "paper.downloaded");
        }
        // 弗图姆云共享（丹尼尔托付的那几个 PDF）：云盘页面上的「下载」按钮发 futurum.docN.downloaded。
        acc.fileDownloads.put("file.futurum_si_eval", "futurum.doc1.downloaded");   // FT-SI-EVAL 流形研究所收购评估.pdf
        acc.fileDownloads.put("file.futurum_aleph_obs", "futurum.doc2.downloaded"); // FT-ALEPH-OBS-01 接入监测记录.pdf
        acc.fileDownloads.put("file.futurum_unk", "futurum.doc3.downloaded");       // FT-ALEPH-UNK 未知存在活动报告.pdf

        JsonNode vars = doc == null ? null : doc.get("variables");
        if (vars != null && vars.isObject()) {
            acc.tempPassword = text(vars, "signalTempPassword");
        }

        // 本地自造工件：读它要发 arg.cult_truth（官方由服务端发，包里没有这个文件）。
        acc.artFacts.put("file.cult_truth", "arg.cult_truth");
    }

    /** JS {@code String(v || '')} 的等价物：字符串就取原文，其它类型一律空串。 */
    private static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(field);
        return v == null || !v.isString() ? "" : v.asString();
    }
}
