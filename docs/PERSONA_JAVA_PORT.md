# 全量 Java 化：把 25503 人格服务收进 Spring 进程

> 2026-11-22 立。用户要求：**"全量到 Java，不要一半 Java 一半 node。"**
> 目标：Java 单进程提供全部服务端能力，`n_llm.js` 不再作为运行时依赖存在。
> 本文只谈**人格服务（25503）**；8880 已是回退路径、4174 是 wine 外部程序，各自另案。

---

## 0 · 结论

| 项 | 现状 | 目标 |
|---|---|---|
| 人格/聊天/游戏大脑 | `n_llm.js` 1,734 行，17 个端点，独立 node 进程 | `PersonaEngine` 内嵌 Spring 进程，同端口同路径 |
| 记忆/状态 | `nori_llm_state.json`（v2，270 KB）+ `.bak` | **格式不变**，Java 读写同一份文件 |
| 配置 | `upstreams.persona=http://127.0.0.1:25503` | 保留键，但指向自己（或改 `persona.mode=embedded`） |
| 回滚 | — | `NORI_PERSONA_ENGINE=http` 可切回旧 node（保留一个版本周期） |

**不做全量重写式替换**：按 S0→S5 六阶段推进，每阶段都能单独上线与回滚。

---

## 1 · 搬什么、不搬什么

### 1.1 必须搬（n_llm.js 的全部服务端职责）

| 子系统 | 源位置（n_llm.js 行号） | 说明 |
|---|---|---|
| 状态生命周期 | `145-239`（fresh/S/save/flushSave） | v2 结构、原子写、500ms 合并、备份落后一版 |
| 标准记忆加载 | `290-332`（standardFileFor/loadStandard/seedCanon） | 读 `standard_memory.md`，丢 `>` 说明行、去 `#` 标记 |
| 记忆检索 | `343-462`（h32/emb/cosine/bigrams/jaccard/keywords/retrieve） | 256 维字符二元哈希嵌入 + 关键词 + 关系权重 |
| 卡片与链接 | `395-425`（mkCard/linkCards/relWeight） | 记忆卡、links、access 计数 |
| 提示词拼装 | `467-643`（personaBlock/cardBlock/memoryBlock/workingBlock/buildPrompt/pickHubState/pickHubMeta） | 人格块、记忆块、working、hub 状态 |
| LLM 调用 | `718-807`（callLLM/safeJson） | OpenAI 兼容，DeepSeek，json 模式、超时 |
| 后处理 | `673-917`（normEmo/postprocess/applyGameAffect/applyPersonaDelta） | 情绪归一、persona 增量、JSON 修复 |
| 记忆合并 | `917-994`（consolidate/writeMemoryMd） | 回合结束写卡、去重、md 导出 |
| 游戏回合 | `1098-1308`（clueConstraintFor/gamePersonaBlock/gameTurn/serialGameTurn） | /game-turn 主逻辑、串行队列 |
| 芯片回合 | `1308-1364`（chipTurn） | /nori-chip |
| HTTP 端点 | `1364-1734` | 17 个端点（见 §3.2） |

### 1.2 不搬

- `readLocalKey()`（`27`）：Java 已有 `Secrets` 配置链，走 `DEEPSEEK_API_KEY` 环境变量。
- 文件里的 `log()` 落盘逻辑：改用现有 logback。
- `nori_standard_memory.md` / `standard_memory.md` 的**内容**不搬，只搬读取与清洗规则。

---

## 2 · 目标架构（新包 `net.siniplise.noriosbackend.persona`）

```
persona/
├── PersonaState.java        // v2 快照 record + Jackson 映射（字段名与 json 完全一致）
├── PersonaStore.java        // 读/写/备份/合并写/恢复（对应 save/flushSave）
├── PersonaEngine.java       // 门面：turn/chat/gameTurn/chipTurn/act/note/scriptline
├── memory/
│   ├── Card.java            // 记忆卡
│   ├── Embedder.java        // h32/emb/cosine（256 维）
│   ├── Retriever.java       // retrieve + keywords + jaccard
│   └── Consolidator.java    // consolidate（写卡、去重、links）
├── prompt/
│   ├── PersonaPrompts.java  // personaBlock/cardBlock/memoryBlock/workingBlock
│   ├── PromptBuilder.java   // buildPrompt + hub 状态
│   └── BriefPicker.java     // pickPersonaBrief/gamePersonaBlock（P0-2 已落地版）
├── llm/
│   ├── LlmClient.java       // OpenAI 兼容 HTTP（DeepSeek）
│   └── LlmResult.java
├── game/
│   ├── GameTurn.java        // gameTurn 主流程
│   └── GameTurnQueue.java   // serialGameTurn 串行
└── web/
    └── PersonaController.java // 17 个端点，路径与 n_llm.js 完全一致
```

`HttpPersonaClient` 保留，作为 `mode=http` 时的回退；`PersonaController` 与它是同接口的两个实现。

---

## 3 · 兼容契约（不兼容就不算搬完）

### 3.1 state 文件

- **格式 v2 不变**：`{v:2, turns, act, persona{trust,intimacy,curiosity,fear,suspicion,mood,goal}, valence, arousal, memories[], links[], facts[], affect[], working[], log[], notes, card, cardTurn, digest, digestTurn, seeded, lastAt, createdAt, gameLog[]}`
- 字段顺序不保证；读取必须容忍缺字段（`Object.assign(fresh(), old)` 语义）
- 写：`.tmp` → rename；`.bak` 永远落后一版；`NORI_SAVE_COALESCE_MS` 默认 500
- **验收**：Java 写出的文件能被 `n_llm.js` 原样读入（`v===2` 且 memories 不丢），反之亦然

### 3.2 端点（17 个，路径与返回形状照抄）

`GET /health` `/state` `/memories` `/log` `/hub-echo` `/segment` `/v1/models`
`POST /reload` `/flush` `/reset` `/seed` `/act` `/nori-scriptline` `/game-note` `/game-turn` `/nori-chip` `/v1/chat/completions`

**验收**：`tools/persona_contract_check.py` 改成打 Java 端口后，通过项 ≥ node 版基线（9 通过 / 0 接不上 / 2 未验证）。

### 3.3 环境变量

`NORI_LLM_PORT`→ 不需要（同端口）；`NORI_SAVE_COALESCE_MS`、`NORI_GAME_PERSONA_BRIEF`、`NORI_STANDARD_SRC` 保留同名。

---

## 4 · 分阶段（每阶段可独立上线/回滚）

| 阶段 | 内容 | 产出 | 验收 |
|---|---|---|---|
| **S0** | 只读骨架：`PersonaState`/`PersonaStore` 读文件 + `/state` `/memories` `/health` 由 Java 答 | 可对同一份 state 做只读对照 | 与 node 的 GET 输出逐字段一致（diff 脚本） |
| **S1** | 检索 + 提示词 + LLM 调用：`/v1/chat/completions` 由 Java 答 | 检索 ✅ 提示词 ✅ LLM ✅ / **HTTP 端点未接**（见 §8.4） | 同一输入下 prompt 结构哈希一致；回复可用 |
| **S2** | 写路径：`/act` `/game-note` `/nori-scriptline` `/reset` `/seed` `/reload` `/flush` | 状态可写，node 只读校验 | Java 写 → node 读成功；备份/合并写行为一致 |
| **S3** | `/game-turn` + `/nori-chip` + `segment` | 游戏回合与分段进 Java | 用真实 fen/画猜输入各 20 局对照，动作合法率 ≥ node |
| **S4** | 切换开关 + 双跑一周 | `NORI_PERSONA_ENGINE=java`（默认） | 线上无 5xx；state 无损坏 |
| **S5** | 删 25503：启动脚本、配置键、文档 | `tools/start-all.sh` 只起 Java | 全新机器只 `./gradlew bootRun` 就能玩 |

工作量估计：S0 1 天、S1 3 天、S2 2 天、S3 3 天、S4/S5 1 天，≈10 个工作日（单人）；并行可压到 5-6 天。

---

## 5 · 并行分工（Agent 写作用域，互不重叠）

| 任务 | 负责包 | 依赖 |
|---|---|---|
| java-state | `persona/PersonaState.java`、`PersonaStore.java` | 无（先做，出类型） |
| java-memory | `persona/memory/**` | 依赖 state 的 Card 类型 |
| java-prompt-llm | `persona/prompt/**`、`persona/llm/**` | 依赖 state |
| java-game | `persona/game/**` | 依赖 prompt/llm/memory |
| java-web | `persona/web/PersonaController.java` + 契约测试 | 依赖以上全部 |

建议顺序：state → (memory ∥ prompt-llm) → game → web。每步合并前跑 `./gradlew --offline test`。

---

## 6 · 风险

1. **人格漂移**：温度、思考模式、prompt 结构只要有一处不同，表现就会变。缓解：S1 起做 prompt 哈希对照 + 抽样人工比对 50 条。
2. **state 损坏**：Java 写坏会丢玩家记忆。缓解：S2 只在隔离副本上写，通过后才切线上；备份语义不变。
3. **串行队列**：`serialGameTurn` 依赖 Node 单线程；Java 要用 `Sinks`/单线程 executor 复刻，否则并发回合会串局。
4. **consolidate 语义**：去重键与 importance 规则照抄，不做"优化"。
5. **回滚**：S4 前保留 `n_llm.js` 与 `mode=http`；确认一周无异常后再 S5 删。

---

## 7 · 现在就能做的第一步（S0）

1. `PersonaState` 用 Jackson 映射 v2 快照，字段与 json 一一对应，缺字段给默认。
2. `PersonaStore` 实现：读主文件 → 失败读 `.bak` → 重建主文件；写走 tmp+rename；备份落后一版；500ms 合并。
3. `PersonaController` 只暴露 `GET /state` `/memories` `/health`，其余 404。
4. 写 `tools/persona_state_diff.py`：同一 state 文件，对比 node 与 Java 的 `/state` 输出（递归 diff，忽略 `log` 顺序）。

验收：用现有 270 KB state 跑一遍，diff 为空；`./gradlew --offline test` 全绿。

---

## 8 · 进展（2026-11-22 晚）

### 8.1 已落地（可编译、可测）

| 项 | 位置 | 验收 |
|---|---|---|
| 状态读写层 | `persona/state/PersonaState.java`、`PersonaStore.java` | `PersonaStoreTest` 7 例全绿：往返 / 无变化跳过 / 主文件被删可重建 / 备份落后一版 / 未知字段保留 / 非 v2 当新档 / 坏档回退 `.bak` |
| LLM 客户端 | `persona/llm/LlmClient.java`、`LlmException.java` | `LlmClientTest` 7 例全绿（伪造上游）；key 顺序 `secrets.deepseekKeyEnv` → `<personaDir>/_local_key.txt`；`NO_KEY/UPSTREAM/TIMEOUT/BAD_BODY` 四种异常都带 status |
| 本地卡带不再静默走规则 | `arcade/ArcadeAgentBrain.java`、`arcade/ArcadeAgentException.java`、`LocalArcadeWebSocket` 改动 | 全量 `./gradlew --offline test` 648 例绿（51 skipped） |
| 战报（结构化） | `arcade/report/GameReport.java`、`GameReportFactory.java`、`GameReportLog.java`，接线在 `LocalArcadeWebSocket` dispatch 成功路径 | `GameReportTest` 6 例全绿；`ChessEngine.move_made` 补 `by` 字段 |

`nori.arcade.agent` 三个取值：

- `llm`（**默认**）：走注入的 `ArcadeAgentBrain`；没注入或调用失败 ⇒ `ArcadeAgentException`（含卡带/步数/headVersion/state 摘要/原因）+ `log.error` 完整栈 + 向前端广播 `code:agent_error`。
- `rules`：显式对照模式，旧行为（`engine.agentCommand`）。
- `off`：不自动走。

> 为什么改默认：以前 LLM 坏了会悄悄按规则走一步，界面看不出异常、日志没有 error，"她怎么突然变笨"无从查起。

### 8.2 下一步（按依赖顺序）

1. **卡带回合 planner**：把 `GameDriverService` 里"state → `GameTurnRequest`"和"`GameTurnReply` → 命令"两段抽成 `arcade/turn/<Cartridge>Planner`，本地与转发共用。
2. **`LocalGameBrain implements ArcadeAgentBrain`**：planner + `LlmClient` 串起来，本地卡带的她就真的会思考了。
3. **战报点评**：`GameCommentator`（`LlmClient` + 战报 → 一两句），接到 `SessionRuntime.speak(...)`；失败只 warn，不打断对局（跟决策路径的"必须抛"区分开）。
4. 之后才是 17 个端点、记忆检索、prompt 拼装。

### 8.3 阻塞项（需要确认）

- ~~LLM 接入参数~~ 已核实并落地：`NORI_LLM_UP` 默认 `https://api.deepseek.com/v1`、`NORI_LLM_MODEL` 默认 `deepseek-flash`、key 走 `DEEPSEEK_API_KEY` 或 `persona/_local_key.txt`。
- ~~人格系统提示词尚未移植~~ → 已移植（`persona/prompt/`，见 §8.4）。仍缺的是**调用点**：`PromptBuilder.build()` 与 `Consolidator.consolidate()` 目前没有生产调用者，是「能单测的零件」。

### 8.4 S1 后半落地：记忆检索 + prompt 组装（2026-11-22）

> 编号说明：本文阶段表里 S1 = 检索+提示词+LLM，S2 = 写路径。这块属 S1；
> 上一节记录的 `PersonaState`/`PersonaStore`/`LlmClient` 也属 S1 基础。真正的 S2（`/act` `${...}` 写端点）尚未开始。

目标是把 `n_llm.js` 的「她怎么想起事、怎么被拼成一次请求」搬过来。**数值与 Node 侧逐位对齐**：
所有期望值都不是手推的 —— 把 `n_llm.js:343-464`（核心公式）与 `:467-548`（文本块）原样抽成
`.mjs`，钉死 `Date.now = 1794700000000` 与 `Math.random = 0.5` 实跑，再把输出直接写进断言。

| 源（n_llm.js） | Java | 对齐方式 |
|---|---|---|
| `h32` / `emb` :343-356 | `memory/Embedder.java` | FNV-1a 按 32 位位模式、`DIM=256`、float32 累加后 double 归一（连 `cosine(self)=1.0000000079183065` 这种 float 回绕都一致） |
| `cosine` / `bigrams` / `jaccard` / `keywords` :358-374 | 同上 | bigram 分词与 20 词停用表逐词相同；`keywords` 保持插入序 |
| `retrieve` / `relWeight` :426-460 | `memory/Retriever.java` | 权重 `sem .30 / emo .25 / rel .20 / plot .15 / time .10`；`relWeight = trust*.45 + intimacy*.45 + (1-fear)*.10`；时钟与随机数可注入，夹具下 4 条命中分数与 expand 完全一致 |
| `mkCard` / `linkCards` / `rememberCard` :395-465 | `memory/MemoryCards.java` | id 生成、`summary≤120 / facts≤6 / entities≤8`、`importance` 缺省 0.5、连边权重三位小数、`>1500` 边按权重裁剪；`rememberCard` 改的是 `_lastHits` 里的**卡引用**（不是副本） |
| `personaBlock` / `cardBlock` / `memoryBlock` / `workingBlock` :467-548 | `prompt/PromptBlocks.java` | 四段文本逐字；`workingBlock` 的 `slice(-6)` 与 report/game/truncated/script/chip/mem 六个分支都照搬（`mem` 分支的双前缀也照抄，不「修」） |
| `buildPrompt` :567-587 | `prompt/PromptBuilder.java` | 11 段顺序、`\n\n` 拼接；`_lastHits` 写回 state（字段序 `m,score,sem,emo,kwh`，`m` 存卡引用） |
| `CONTRACT` / `STYLE` / `ANCHOR` / `CONSOLIDATE_PROMPT` / persona 兜底句 :92-142、:550-565、:762-779 | `prompt/PromptText.java` | 由脚本从 JS 源文件抽取，不手抄（手抄必然漂移） |
| `standardFileFor` / `STANDARD_FILES` / `loadStandard` :282-318 | `prompt/StandardMemory.java` | 清洗规则（丢 `>` 说明行与一级标题、二~六级标题去 `#` 留文字、空行压缩）；正文没变就不重写 notes |
| `applyPersonaDelta` :901-915 | `memory/PersonaDelta.java` | 单轮 ±0.06、正增长渐近、负向自动回落、硬上下限；期望值取自 JS 实跑（渐近与回落叠加后手算容易差最后一位） |
| `consolidate` :917-992 | `persona/Consolidator.java` | 战报分岔（文本前缀 `【NoriOS战报` 或 `source=report`）、首发 0.4 / 重试 0.5 且最后一次关思考、`safeJson` 贪婪提取、记忆卡与事实增量上限 400 / 60、只落盘一次 |

测试：新增 **66 例**（Embedder 7、EmotionSpace 4、MemoryCards 8、Retriever 6、PersonaDelta 7、
PromptBlocks 10、PromptBuilder 7、StandardMemory 7、Consolidator 10）。
`tools/gtest.sh --offline test --tests "*persona*"` = **84 例全绿**（另 18 例是已有的 store / client 测试）。

**刻意没 1:1 的四处（都写清原因）**

1. `PARA_JOIN` :53 没搬：它只用于**回复分段**（`:708` 的 `text: out.join(PARA_JOIN)` 与 `:1619` 的字幕切分），
   不在 prompt 组装路径上，属于 TTS / 分段 lane。
2. `writeMemoryMd()` :994-1030 没搬：它把 state 渲染成 `nori_memory.md` 供人查看，是**诊断产物**，不参与任何一轮对话。
   `consolidate` 末尾因此只有 `save.run()`（生产传 `store::save`）。要做建议单独一个 `MemoryReport` 工具类 + 手动触发端点。
3. `mkCard` 的 `importance` 若模型返回 `NaN`：JS 会把它带进 `clamp01` 变成 `NaN`（整张卡分数失效），
   Java 侧当「没给」处理成 0.5。这是**有意的偏差**，源实现这里是隐患。
4. 浮点相等只在 1e-12 内成立（double 累加顺序不同），测试统一 `isCloseTo(..., within(1e-12))`。

**下一步建议**

1. 把 `PromptBuilder` / `Consolidator` 接进真实链路：谁调 `build()`、谁在回复后调 `consolidate()`、
   `state.turns` 在哪加一。目前两块都是「能单测的零件」，还没有调用点。
2. `applyGameAffect`（对局情绪的轻量通路）仍无 Java 实现；战报路径现在只靠 `consolidate(source=report)`
   同步 valence / arousal。
3. 若要继续 1:1，下一个该搬的是 `writeMemoryMd` 与 `parseReply`（回复分段），二者都在 TTS / 前端 lane 的边界上。

### 8.5 端点接线与实测（2026-11-22 深夜）

四个并行 Agent 各写一块，lead 做集成接线。**这条链路现在能端到端跑了**。

| 环节 | 落点 | 状态 |
|---|---|---|
| 唯一 store / llm | `persona/PersonaConfig.java`（`@Bean @ConditionalOnMissingBean`） | ✅ 日志 `shared=true` |
| 一轮对话编排 | `persona/PersonaService.java`（980 行） | ✅ 接 `PromptBuilder` + `Consolidator` |
| `POST /v1/chat/completions` | `persona/web/PersonaChatController.java` | ✅ 开关 `nori.persona.self-chat=true` 才启用 |
| 13 个状态端点 | `persona/web/PersonaStateController.java`（1252 行） | ✅ `/health /state /memories /log /hub-echo /segment /reload /reset /seed /act /nori-scriptline /game-note /flush` |
| `/game-turn` + `/nori-chip` | `persona/web/PersonaGameController.java` + `persona/game/PersonaGameTurn.java` | ✅ 两者都在 `boundedElastic` 上跑 |
| 反代白名单 | `gateway/HttpReverseProxy.java#PERSONA_PATHS` | ✅ 15 条精确路径 |

**默认零行为变化**：`NoriChatController`（转发 25503）带
`@ConditionalOnProperty(name="nori.persona.self-chat", havingValue="false", matchIfMissing=true)`，
`PersonaChatController` 是它的反面。切过去：
`./gradlew bootRun --args='--nori.persona.self-chat=true'`。

实测（副本目录 `/tmp/nori-persona-smoke`，未碰线上 state）：

- 启动 1.5s，无 `Ambiguous mapping`；`persona: 共享 PersonaStore -> …（内存态单例）`。
- `/health` → 489 B，字段与 `n_llm.js:1371` 逐项相同。
- `/state` → 255 KB 全量（Node 也是直接 `json(res, 200, S)`）。
- `/segment?text=我回来了，今天有点累` → `{"segments":["我回来了，","今天有点累"]}`（0.85s）。
- `POST /game-turn`（chess）→ 200，11 字段，`last_ok:true`，`actions:["e2e4"]`，0.9s。
- `POST /nori-chip` → 200，6 字段，`kind:"none"`（没给窗口内容时的正确兜底）。
- `POST /act {"act":2}` → 切幕成功；`POST /flush` → `{"ok":true,"memories":62}`。
- `POST /v1/chat/completions`（自答模式）→ 200，OpenAI 形状，`[emotion:happy]` 前缀，1.7s。
- 写路径生效：`turns` 9→10、`memories` 62→63、`trust` 0.451→0.466。

**已知未做**：

1. **删 25503**（S5）：`HttpPersonaClient` / `nori-backend.json` 的 `persona:` 上游 / `tools/start-all.sh` 仍在。
   切默认之前要先把"Java 自答"跑够一轮真实使用。
2. `applyGameAffect` 仍无 Java 实现（`/game-turn` 传 null）——战报路径靠 `consolidate(source=report)` 补。
3. 自答模式丢掉了 `ChatGate` 的摸头/摸尾巴固定台词（`PersonaService` 没有等价分支）。
4. 自答模式的 `usage` 恒 0（见 `docs/WaitingTest.md` H15）。

### 8.6 S5 清单：删 25503 要动哪些地方（2026-12-25 已执行，见 §8.7）

现在默认仍是"转发 25503"，所以下面每一处都还在用。切默认之前先跑够一轮真实使用，
然后按这个顺序改（从外到内，每步都能单独回滚）：

| # | 位置 | 现在 | 改法 | 风险 |
|---|---|---|---|---|
| 1 | `src/main/resources/config/nori-backend.json:11` | `upstreams.persona: http://127.0.0.1:25503` | 改成空串（本地实现），或指向 `http://127.0.0.1:4183` | 空串时 `HttpPersonaClient` 必须能优雅禁用，不能每次请求都报连接失败 |
| 2 | `tools/start-all.sh:192-204` | 起 `node n_llm.js`（25503） | 整段删掉；`status`/`--stop` 里的 `persona` 一起删 | 用户已经习惯 `start-all.sh` 一键起，删了要确认没别的脚本依赖 |
| 3 | `chat/NoriChatController` | 转发 25503 | 默认排除它（`@ConditionalOnProperty` 的 `matchIfMissing` 改 false） | **这是行为切换点**，必须与第 4 步一起做 |
| 4 | `persona/web/PersonaChatController` | `self-chat=true` 才启用 | 改成 `matchIfMissing=true` | 同上；切过去会失去 `ChatGate` 的摸头/摸尾巴固定台词 |
| 5 | `persona/HttpPersonaClient` | 全量转发客户端 | 保留但加 `@ConditionalOnProperty`，只在 `self-chat=false` 时装配 | 还有 `/nori-scriptline`、`/game-note` 等调用点，删之前要 grep 全量 |
| 6 | `gateway/HttpReverseProxy` | `/v1/*` 与 `PERSONA_PATHS` 前缀转发 | 本地已实现，改成"先问本地、未命中的才转发" | 别忘了"漏登记白名单的表现是 502"（H14） |
| 7 | `app/NoriBackendApplication` 启动日志 | `upstreams: … persona=http://127.0.0.1:25503` | 去掉 persona 那一项 | 纯日志 |
| 8 | `docs/` 多处 | 都把 25503 当活组件 | 加"已由 Java 承接"标注 | 文档漂移比代码漂移更烦人 |

**`HttpPersonaClient` 的调用点（删之前必须逐个确认）**：
`chat/NoriChatController`、`persona/web/PersonaStateController` 的 `/nori-scriptline` 与 `/game-note`、
`app/SessionConfig` 的装配、`game/HttpGameBrain` 的 `game-turn`。

**不建议一次全删**：先跑 `self-chat=true` 一周，再删脚本；否则出问题连回退路径都没了。

### 8.7 S5 实施状态（2026-12-25，E9 已执行）

- 已做：新增 `persona/LocalPersonaClient`（默认 `nori.persona.client=local`，进程内调 `PersonaStateController` 的 `/nori-scriptline` / `/act` / `/game-note`，与对话共用 `PersonaService.locked` 锁）；`HttpPersonaClient` 改为 `nori.persona.client=http` 才装配（回退开关）；`nori-backend.json` 的 `upstreams.persona` 默认空；`tools/start-all.sh` 删除 25503 段；`AdminConfigController` 健康项改「人格（进程内）」；启动日志与 `AccountSaveController` 文案改 in-process；`AdminOpsController` 删除访问 25503 的死代码。
- 未做/遗留：`chat/NoriChatController` 与 `PersonaChatController` 的默认切换未动（对话默认仍看 `nori.persona.self-chat` 开关）；`data/nori-memory.db` 仍由 `SqliteScriptStateStore` 建立（全局诊断/旧状态库，行情独立于账户存档）；`AdminPeekController` 已改读账户人格，不再访问 25503。
- 验证：全量测试 894/0/51；4302 隔离实例剧情回放 96/96，日志 0 次 25503 连接、无相关 WARN。

