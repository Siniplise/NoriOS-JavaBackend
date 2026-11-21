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
| **S1** | 检索 + 提示词 + LLM 调用：`/v1/chat/completions` 由 Java 答 | 聊天不再经过 node | 同一输入下 prompt 结构哈希一致；回复可用 |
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
- 人格系统提示词尚未移植：现在 `LlmClient` 只有裸消息，没有 persona 前缀（S2）。
