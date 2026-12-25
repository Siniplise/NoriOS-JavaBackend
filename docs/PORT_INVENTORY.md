# Java 侧资产清单：已实现 / 未接线 / 待移植

> 目的：做「全量到 Java」之前，先把**已经写好的东西**盘清楚，别重复实现。
> 依据：2026-11-22 读码核对（源码行号为准，改代码后可能漂移）。
> 配套：`docs/PERSONA_JAVA_PORT.md`（移植阶段 S0–S5）。

## 一、已实现且已接线（直接可用）

| 能力 | 入口 | 状态 |
|---|---|---|
| 四卡带状态机 | `arcade/cartridge/CartridgeRegistry.java:21-29`（cakeduel/chess/pictionary/codenames） | ✅ 628 测试绿 |
| dispatch / transition / fence | `arcade/LocalArcadeWebSocket.java` + `CartridgeRuntime` | ✅ 冒烟通过 |
| 存档与账号 | `save/AccountStore`、`MemoryStore`（`FileSaveStore` 2026-12-25 已删除） | ✅ `SessionConfig.java:80-97` 注入 |
| 台词表 | `script/ScriptEngine` + `ScriptTable` + `store/SqliteScriptStateStore` | ✅ `SessionRuntime.java:133` |
| TTS 出帧 | `tts/TtsClient`（Inworld/Http）+ `SpeechFramer` + `SpeechQueue` + `MediaSink` | ✅ `SessionRuntime.java:194/437/471` |
| 剧情事实 | `story/StoryBeats` + `lifecycle/LifecycleMachine` + `client.emitFact` 解析 | ✅ `SessionRuntime.java:242`、`:1129-1180` |
| mod 加载 | `mod/ModRegistry` + `admin/AdminModsController` + `gateway/LocalStaticHandler` | ✅ 启动期加载 |

## 二、已实现、已接线、**默认关闭**

| 能力 | 位置 | 开关 | 说明 |
|---|---|---|---|
| 帧流驱动（四卡带回合判定 + 问大脑 + 回写指令） | `game/driver/GameDriverService.java` | `-Dnori.game.driver=on` | 构造与三个触发点已接：`SessionRuntime.java:56/142/1077/1174/1184`。关闭原因见 `GameDriverService.java:43`：它会替她往**上游**发命令，本地模式没有上游 |
| 支持卡带 | `GameDriverService.java:332/428/448/495` | 同上 | pictionary / chess / cakeduel / codenames 全覆盖 |

## 三、已实现、**已接线**（2026-11-22 补齐）

| 能力 | 位置 | 现状 |
|---|---|---|
| 本地卡带的她的回合 | `arcade/turn/TurnPlanner`（四个实现）+ `LocalGameBrain` + `ArcadeAgentBrain` | ✅ 走 LLM：`state → TurnPlanner.plan → LlmClient → toCommand → dispatch`；`nori.arcade.agent=llm`（默认）/`rules`（对照）/`off` |
| 她怎么给提示 / 怎么猜 | `game/codenames/CodenamesClueSpec.java`、`game/pictionary/PictionaryPosition.java#guessOf`、`PictionaryCanvas.java` | ✅ 由各自的 TurnPlanner 复用（不再只在 `GameDriverService` 内） |
| 战报（整局一条） | `arcade/report/GameReport` + `GameReportFactory` + `GameReportLog` + `GameCommentator` | ✅ 局终落 JSONL + 广播 `agent_line`；`-Dnori.arcade.report=off` 关 |

| ~~语音合成服务~~ | ~~`speech/SpeechService.java`~~ **已删除**（2026-11-22） | 生产零引用、只被自己的测试引用，且与主路径已漂移（`placeholder` 现造 operationId，主路径用连接的真实 op/msg）。出帧统一走 `SessionRuntime.speak()/speakLines()` → `tts.synthesize32k` + `SpeechFramer`。原 3 条断言在 `TtsPipelineTest` 有等价覆盖 |

## 四、只有 Node 侧、Java 内无对应（移植目标）

| 能力 | Node 位置 | Java 现状 |
|---|---|---|
| ~~人格 prompt 组装~~ | `n_llm.js:1108-1161`（P0-2 已改为 brief） | ✅ 已移植（`persona/prompt/PromptBuilder`）：11 段 + `_lastHits`；**调用点未接** |
| ~~记忆检索 / consolidate~~ | `n_llm.js:930` 等 | ✅ 已移植（`persona/memory/Retriever` + `persona/Consolidator`）：权重/expand/护栏逐位对齐；**调用点未接** |
| `/game-turn` 全流程 | `n_llm.js` gameTurn | ❌ 只有 `HttpGameBrain` 转发 |
| 17 个 HTTP 端点 | `n_llm.js` | ❌ 只有 `HttpPersonaClient` 客户端 |
| chip/segment/act 写路径 | `n_llm.js` | ❌ 无 |

## 五、本次改动（2026-11-22）

1. **关闭本地规则 AI 兜底**：`nori.arcade.agent` 开关，取值 `off | rules | llm`，**默认 `llm`**。
   - `llm`：走注入的 `ArcadeAgentBrain`；未注入或调用失败 ⇒ 抛 `ArcadeAgentException` + 详细日志（卡带、步数、headVersion、state 摘要、异常栈），并向前端广播 `type:error, code:agent_error`。
   - `rules`：保留旧行为（显式声明，用于对照/回归）。
   - `off`：不自动走。
2. 规则兜底不再"静默顶替"——这是可排查性的关键：以前 LLM 坏了她会用规则走，日志里看不出异常。
3. **战报结构化**（`arcade/report/`）：Node 版是 `nori_game.js` 里拼句子再让下游正则反解
   （`/^【NoriOS战报/`、`.replace(/^【NoriOS战报·[^】]*】/,'')`），正文含「】」就切错。
   Java 侧改成 `GameReport(lines, outcome)` + `GameReportFactory`（事件字段 → 条目），
   落盘 `build/arcade-reports/game-report.jsonl`（一行一个 JSON，`-Dnori.arcade.report=off` 可关）。
   `toPromptText()` 只给模型读，任何下游判断必须看 `kind`/`status`。
4. 移植主线（见 `PERSONA_JAVA_PORT.md`）：S1 persona 包骨架 → S2 记忆/提示词 → S3 game-turn → S4 双跑 → S5 删 25503。
