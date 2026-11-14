package net.siniplise.noriosbackend.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 全部可配置项的类型化视图。
 *
 * <p>字段与 {@code resources/config/nori-backend.json} 一一对应；JSON 是事实来源，
 * 这里是「代码能编译期发现拼错」的那一层。加字段的顺序固定：先改 JSON 默认值，
 * 再改这个 record，最后在 {@link ConfigLoader} 的环境变量映射表里登记（如果需要 env 覆盖）。
 *
 * <p>注意 {@link Secrets}：这里只存<b>环境变量名</b>，不存值。
 * JSON 会被未来的管理器读出来展示/编辑，任何真 key 出现在 JSON 里都视为泄漏。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NoriConfig(
        Ports ports,
        Upstreams upstreams,
        Paths paths,
        Secrets secrets,
        Llm llm,
        Tts tts,
        Script script,
        Speech speech,
        Touch touch,
        Memory memory,
        Save save,
        Obs obs) {

    /** 本机监听端口：game = 反代入口（4183，避开旧 Node 的 4173），admin = 管理器。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Ports(int game, int admin) {
    }

    /** 上游地址：游戏本体 / 旧 Node 反代（只读对照）/ TTS / 人格。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Upstreams(String gameExe, String legacyProxy, String tts, String persona) {
    }

    /**
     * 本机目录。
     *
     * @param personaDir 人格服务的工作目录（`n_llm.js` / `nori_llm_state.json` /
     *                   `prompts/public/standard_memory.md` 都在这里）。
     *                   管理页要显示"她在读哪份人格、被注入了多少字"就必须读它；
     *                   留空 = 只显示线上 `/state`，不碰文件（默认如此：代码里绝不写死某个人的绝对路径）。
     * @param worldPack  世界包 JSON（`live_world_pack.json`）。`/nori-world-gen` 从它里面读 `T0_ms`
     *                   当"世界代号"；留空 = 该端点回 `gen:0`（前端会认为"没重置过"，什么都不做）。
     * @param staticRoot 前端静态资源根目录。现在**随项目放在 {@code ./frontend}**（约 183MB，
     *                   不入库，见 {@code frontend/README.md}）。加上它就开始**自己托管**静态资源，
     *                   不再把它转给上游 exe。留空 = 保持原来的"全量反代"行为
     *                   （这是安全的默认值：没配就什么都不变，可以随时回退）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Paths(String personaDir, String worldPack, String staticRoot) {
    }

    /** 密钥只存环境变量名，永不存值。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Secrets(String deepseekKeyEnv, String inworldKeyEnv) {
    }

    /** LLM 出口：baseUrl / model / 超时 / 是否接管 /v1/*（对应 NORI_LLM_ROUTE）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Llm(String baseUrl, String model, int timeoutMs, boolean routeEnabled) {
    }

    /**
     * TTS：并发闸门、句间留白、预取开关、默认音色，以及**供应商**。
     *
     * <h2>provider 为什么要做成开关</h2>
     * <ul>
     *   <li>{@code inworld}（默认）：**Java 直连** Inworld REST（不再经 8880 Python 桥）；
     *       密钥只从 {@code secrets.inworldKeyEnv} 指定的环境变量读。</li>
     *   <li>{@code http}：退回旧的"外部桥"路径（{@code upstreams.tts} 指向 8880），
     *       一个配置项秒级回滚 —— 与 {@code nori.arcade.local} 同一套保守做法。</li>
     * </ul>
     *
     * @param provider         {@code inworld} / {@code http}
     * @param inworldBaseUrl   Inworld REST 根地址（默认 {@code https://api.inworld.ai}）
     * @param model            模型 id（{@code inworld-tts-2}）
     * @param language         BCP-47 语言（{@code zh-CN}）
     * @param deliveryMode     情绪权重（STABLE/BALANCED/CREATIVE；Nori 只用 STABLE）
     * @param speakingRate     语速（0.5~1.5，调好的 0.95 别动）
     * @param temperature      表现力（0~2，调好的 0.9 别动）
     * @param timeoutMs        单次合成上限（含连接等待；大于上游 18s、小于代理 25s）
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Tts(int parallel, int gapMs, boolean prefetch, String voice,
                      String provider, String inworldBaseUrl, String model,
                      String language, String deliveryMode,
                      double speakingRate, double temperature, int timeoutMs) {
    }

    /**
     * 台词表与状态文件；resetOnNewRun 对应 NORI_RUN_RESET。
     *
     * @param resetOnNewRun      开机（{@code boot.completed}）是否视作新一局 ⇒ 台词可重说（记忆仍只写一次）
     * @param runResetCooldownMs 两次"开机重开闸门"之间的最小间隔；防页面重连把冷开场连说几遍
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Script(String linesFile, String stateFile, boolean resetOnNewRun,
                         long runResetCooldownMs) {
    }

    /** 语音队列：9s 兜底、内容级去重窗口。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Speech(int fallbackMs, int dedupeMs) {
    }

    /** 摸头闸门总开关 / 是否要求 pat-surface。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Touch(boolean gateEnabled, boolean requirePatSurface) {
    }

    /** 记忆：sqlite 起步，pgvector 后续；recallTopK = 一次召回取几张卡。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Memory(String store, String path, int recallTopK) {
    }

    /** 存档：目录、自动存档、槽位上限。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Save(String dir, boolean autoSave, int maxSlots) {
    }

    /** 观测：日志目录、是否 JSON 结构化输出。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Obs(String logDir, boolean jsonLogs) {
    }
}
