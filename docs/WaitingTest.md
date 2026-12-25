# 待实测清单（WaitingTest）

> 口径：**代码已落盘、但还没在真环境里跑过**的项，以及"跑过一次但条件不完整"的项。
> 每条都写清：怎么测、期望看到什么、失败了先看哪里。测过的划 `✅`，别删——留档。
> 维护：新写的东西只要没经过真机验证，就追加到这里；实测完改成 ✅ 并注明日期。

---

## A · arcade：她真会玩（本轮）

| # | 项 | 怎么测 | 期望 | 失败先看 |
|---|---|---|---|---|
| A1 | 四个卡带她走 LLM | `NORI_ARCADE_LOCAL=on NORI_ARCADE_AGENT=llm NORI_PORT=4290 ./gradlew --offline bootRun`，再 `python3 tools/arcade_agent_probe.py 4290` | chess/codenames 各 PASS，日志有 `她的决定 {...}` | `LocalGameBrain:75 轮到她，问她这一步` 有没有出现；没出现就是 planner 判定问题 |
| A2 | cakeduel 整局 | `python3 tools/arcade_probe.py 4290 cakeduel --play` | 21/21，她赢或输一整局，战报 1 条 | 战报文件 `build/arcade-reports/game-report.jsonl` |
| A3 | 战报落盘 | 上面跑完 `wc -l build/arcade-reports/game-report.jsonl` | 一局一行（不是一步一行） | `GameReportFactory.endsGame` |
| A4 | 战报点评第一人称 | 看日志 `她说（战报）——` | 说"我/他"，不自称第三人称 | `GameCommentator.SYSTEM` |
| A5 | **pictionary 她"画"** | ✅ Java 侧已实现（`noriRedraw`，画本身由前端 `NoriAutoDrawer` 播放画稿动画） | 他猜错一次后她可催重画（每轮上限 1 次） | 真机未测：需确认前端 `noriRedrawEpoch` 依赖真的会重播，见 H1 |
| A6 | pictionary 她"猜" | 需玩家先画一笔或她画 | 她猜 `submitGuess` | 由 `PictionaryTurnPlannerTest` 18 例盖住，真机未测 |
| A8 | **本地工件通道** | ✅ 实测 `python3 tools/artifacts_probe.py 4290 mail` → 9 PASS / 0 FAIL | 15 封邮件可取正文、`fetch` 带 `body_md`、未知 id 回 `ok:false` | 世界包 6 类共 426 条；`browser_page` 359 条单次响应 ~11 MB 未设上限（H22） |
| A7 | 浏览器真机整局 | 开 4290，进桌面 → 开游戏 → 真玩一局 | 她按 LLM 决策应对、不卡 | 前端 `isMyTurn` 与本地规则是否一致（HANDOFF §5 坑表） |

## B · 25503 人格硬化（C/P0-2/P0-3/F/P1）

| # | 项 | 怎么测 | 期望 |
|---|---|---|---|
| B1 | `last_ok` 三档 | 起 25503（或 25504 测试端口），分别注入 nojson / 500 / 正常回复 | `gameLog.last_ok` = null/true，日志 `NO-JSON`·`UPSTREAM-ERR` 可辨 |
| B2 | P0-2 brief 开关 | `NORI_GAME_PERSONA_BRIEF=1` 起，打一回合 | system 从 18,594 → 7,989 字符（-57%） |
| B3 | **P0-2 真上游 ptok** | 有网时跑一回合，读真实 usage.prompt_tokens | 预期 ≈4,700/回合（现在是推算，没实测） |
| B4 | P0-3 无变化跳写 | 连续两回合不改状态 | state 文件 mtime 不变；删主文件后仍能从 .bak 重建 |
| B5 | P1 判责 | 前端说"说了不演"时看 `nori-speech` / 前端 agent actor | 结论已留档 `build/persona-c/P1-verdict.md`；落点不在 n_llm.js |

## C · 记忆清理

| # | 项 | 怎么测 | 期望 |
|---|---|---|---|
| C1 | `--apply` 真跑 | `python3 tools/persona_memory_dedup.py --apply`（先备份） | 62 → 14 张，links 1500 → 75；mtime 更新；`--json` 仍是纯 JSON |
| C2 | 幂等 | 再跑一次 | 14 → 14，dropped 0 |
| C3 | 线上会话不受污染 | apply 后重启 25503，跑一两轮 | 不出现重复摸头卡；`consolidate` 不再注入 |

## D · 4174 退出（方案已出，未执行）

| # | 项 | 依据 |
|---|---|---|
| D1 | 工件通道 6 类 artifact 移植 | `docs/EXIT_4174_PLAN.md` §2 |
| D2 | `manifold.web` 的 facts 有状态化 | `LocalArcadeWebSocket.manifoldState()` 现在只给 `{}` |
| D3 | `manifold.chip.*` 控制器 | 本地无实现 |
| D4 | 删 4174 脚本前先显式化探测开关 | `PROBE_TIMEOUT_MS=800` 白等 |

## E · 全量 Java 化（persona）

| # | 阶段 | 状态 |
|---|---|---|
| E1 | S1 状态层 + LlmClient | ✅ 已落地（`PersonaState`/`PersonaStore`/`LlmClient`） |
| E2 | S1 后半：记忆检索 + prompt 组装 | ✅ 已移植（66 例）；调用点由 `PersonaService` 接上（`prompt.build()` + `consolidator.consolidate()`） |
| E3 | S2 写路径 | ✅ 实测写盘：`turns` 9→10、`memories` 62→63、`persona` 数值随对话变动（副本目录，未碰线上） |
| E4 | 状态端点（13 个） | ✅ 实测全 200：`/health`(489B) `/state`(255KB 全量) `/memories` `/log` `/segment` `/act` `/flush`；形状与 `n_llm.js:1371-1391` 逐字段对照过 |
| E5 | `/game-turn` + `/nori-chip` | ✅ 实测 200：`/game-turn` 11 字段 + `last_ok:true`（0.9s）；`/nori-chip` 6 字段（0.8s）。两者都跑在 `boundedElastic`，事件循环上不再 `block()` |
| E6 | `/v1/chat/completions`（Java 自答） | ✅ 实测 200 + OpenAI 形状 + `[emotion:happy]` 前缀；⚠️ `usage` 恒 0，见 H15 |
| E7 | 模式开关 | ✅ `--nori.persona.self-chat=true` 切 Java 自答；默认（缺省）走进程内人格（E9 起） |
| E8 | 共享单例 | ✅ 日志 `shared=true`：全进程一个 `PersonaStore` + 一个 `LlmClient`（修掉多实例互相吞写） |
| E9 | S5 删 25503 | ✅ 已落地（`LocalPersonaClient` 进程内承接切幕/scriptline/game-note；`HttpPersonaClient` 改为 `nori.persona.client=http` 才装配；`nori-backend.json` `upstreams.persona` 默认空；`start-all.sh` 不再起 25503）；4302 回放 0 次 25503 连接、无相关 WARN |

## F · TTS

| # | 项 | 怎么测 | 期望 |
|---|---|---|---|
| F1 | 8880 回退路径 | `NORI_TTS_PROVIDER=http` 起 | ✅ 单测覆盖：`TtsConfigTest` 4 例（含 `HTTP` 大小写、缺省走 Inworld、选中后真打 `/tts`）；未真连 8880 |
| F2 | Inworld 真机听感 | 真机听一段台词 | `STABLE` + speakingRate 0.95 听感正常 |
| F3 | 并发闸门 | 同时排 3 条台词 | ✅ `InworldTtsClientTest.threeQueuedLinesKeepExactlyTwoInFlight`：3 句并发恰好 2 条在飞，第 3 句排队 |
| F4 | `SpeechService` 去留 | 读代码定夺 | ✅ **已删**（连同 `SpeechServiceTest`）。理由与证据见 `docs/TTS_JAVA_DIRECT.md` §8 |
| F5 | 缺 key 行为 | 不配 `INWORLD_API_KEY` | ✅ `InworldTtsClientTest.missingKeyFailsOnEveryPath`（三条路径都抛）+ `NoriTtsHealthTest` 3 例（只报 `keyConfigured` 布尔，响应体不含 key） |

## G · 剧情钩子

| # | 项 | 怎么测 | 期望 |
|---|---|---|---|
| G1 | coldopen 顺序 | `python3 tools/story_probe.py` | ✅ 实测：「欢迎回来，我等你好久了。」1200ms 后出；单测钉住 600ms 空 / 3000ms 出 |
| G2 | 一次性 beat | probe 发 `virus.cleared` | ✅ 实测：「......刚才，发生了什么？我的头，好晕......」；冷却窗口内连发 boot 不重开（`SessionStoryTest`） |
| G3 | `after.sentinel` | probe 先不发票据后补发 | ✅ 实测：`s7_cult` 等 `arg.cult_truth` 到达才放行，正反两面都测 |
| G4 | StoryBeats 补发链 | probe 只发 5 份 `dirt.*` | ✅ 实测：`arg.honeypot_access` 被补发并直接说了台词；同批 5 条补发有日志可证。规则表 21 条见 `docs/STORY_BEATS_TABLE.md` |
| G5 | 最大算力只升不降 | 单测（probe 构造不出回灌帧） | ✅ `SessionStoryTest.maxComputeOnlyRisesNoMatterWhereItHides`：`variables.idle` 与顶层 `idle` 两种形态、5→2 仍 5、缺字段不清值 |

---

## H · 可疑点（随手记，实测时修）

- **H1（已解决，2026-11-22）** pictionary 她"画"：Node 后端根本没有"她画"分支（`nori_game.js:2193 picTick()` 只要不是猜者就早退；`noriRedraw` 全树从未被 Node 发过）。**画是前端画的**——`GameScreen-*.js` 的 `NoriAutoDrawer` 按 `round.drawingId` 从 `pictionary/drawings.json` 查预设画稿逐笔播放；`submitStrokeBatch` 在前端 reducer 里硬拒 agent（"Only player can submit strokes"），Java 引擎同样只收 `player`。所以 Java 侧唯一合法的动作就是 `noriRedraw`（`noriRedrawEpoch + 1` → 前端重播），已实现于 `PictionaryTurnPlanner#planRedraw`，每轮上限 1 次防死循环。画稿覆盖度已核对：`drawings.json` 345 key 与引擎词库 zh/en 各 325 条 drawingId 零缺失。
- ~~**H2** `speech/SpeechService` 与 `SessionRuntime` 的 `tts.synthesize32k` 是两套平行实现~~ → ✅ 已删（2026-11-22），漂移证据见 `docs/TTS_JAVA_DIRECT.md` §8。
- **H3** codenames 的 PRNG 用 `java.util.Random(seed)`，上游是 `HV(seed)` ⇒ **精确局面不一致**；只有 `restore` 能复现特定局。
- **H4** pictionary 缺繁转简；`played` 桌面 facts 未做；半角 `!` 归一化照抄了前端（可能本来就是个 bug）。
- **H5** `chat.applyCut` 全库没有 dispatch —— 前端 `speechCut` 触发的切段在本地模式下没人接。
- **H6** chess 的 `recoveryCommand` 在她 LLM 失败时仍会兜底走一步（`LocalArcadeWebSocket:536`）。这对可排查性是退步：应该报错而不是替她走。
- **H7** `LocalGameBrain` 首次调用要建 TLS + 推理，实测能到 20 秒以上；探针窗口别设太短（现在 90 秒）。
- **H8** `GameReport` 的 `headVersion` 在整局报告里取的是**最后**一版的版本号，不是每条的版本。
- **H9** 战报点评是异步 `subscribe`，如果一局结束得很快（比如认输），点评可能晚到甚至被连接关闭丢掉。
- **H10** `onFactInLoop` 的 boot 分支只 `script.resetStory()`，**不清 `pendingBeats`**；而 public `SessionRuntime.resetStory()` 会清并打日志。上一局挂起的 sentinel beat 可能在新局被放行。低危，probe 未复现，待观察。
- **H11** `StoryBeats.allowRetry` 的 8s/12 次窗口实际不可达（`fired` 命中即加、从不移除）。对齐 JS 的冗余，**别顺手修**。
- **H12** admin 端口（如 4293）并不总监听，`/api/admin/config` 挂在主端口上应答；探针要两个端口都试。
- **H13** `JsonNode.isTextual()` 在 Jackson 3 里已过时（`CodenamesTurnPlanner:165/275/301` 三处编译警告）。行为没变，但迟早要换 `isString()`；换的时候注意 `TextNode` 与 `StringNode` 的差别。
- **H14** 原生人格端点要在主端口可达，必须进 `HttpReverseProxy.isOwnEndpoint` 的白名单（已加 `PERSONA_PATHS`，逐条精确匹配，不按前缀划——`/nori-*.js` 踩过前缀划错的坑）。**新加端点忘了登记的表现是 502 而不是 404**，因为会被转发给没起的 4174。
- **H15** Java 自答模式的 `/v1/chat/completions` 返回的 `usage` **恒为 0**（`prompt_tokens/completion_tokens/total_tokens` 全零）。Node 版透传上游真实用量。影响：费用统计、上下文占用观测、以及"这一轮吃了多少 token"的排查全瞎。修法：`LlmClient.Reply.usage()` 已经拿得到上游 usage，`PersonaService` 拼响应时把它写回去。
- **H16** `/v1/chat/completions` 收到 `stream:true` 也返回**整段 JSON**，不是 SSE `data:` 分块。与 Node 版一致（Node 也没实现流式），不是回归；但前端若哪天要逐字打字效果，这是拦路虎。
- **H17** `/v1/models` 两种模式返回不同：转发模式 1 条（`owned_by:"nori-backend"`），自答模式 2 条（`deepseek-chat` + `deepseek-v4-pro`，`owned_by:"nori"`）。目前没有消费者因此出错，但切开关前要确认前端不把它当稳定契约。
- **H18（已解决，2026-11-29）** 自答模式的摸头/摸尾巴固定台词：`ChatGate` 已注入 `PersonaChatController`，命中直接回 `chatcmpl-nori-fixed`（形状与转发控制器逐字段一致，不花 LLM 调用）。实测"摸摸头"返回 `[emotion:happy]` + 固定台词八行。
- **H19** `SessionRuntime.sendArtifactInvalidate`（`app/SessionRuntime.java:676-681`）手拼的 `manifold.artifacts.invalidated` 帧**缺 `cartridgeId`**，前端 `RuntimeBinding.onEvent` 会静默丢弃。禁改文件，暂未修；本地模式靠 `manifold.facts.changed` 替代。
- **H20** facts 刷新只在收到上行帧时触发（`open_my_web_world`/`mount`/`ping`/`dispatch`/`event`），**没有服务端定时器**：玩家纯挂机时剧情新解锁的事实要等下一次上行才到 UI。
- **H21** 本地 `manifold.web` 的 `system.setState`（facts 投影）走 `commitState`，诚实回 `committed:true`；但 EXIT 文档说的"回执失败重试"在当前 bundle 不成立（前端把 `committed:false` 视作 `handled_noop`），所以 B3 维持原样没改。
- **H22** `manifold.artifacts.request` 里 `browser_page` 全量响应约 **11 MB**，未设字节上限（靠前端单页 `fetch` 规避）。真实世界包 359 条 browser_page。
- **H23** 本地模式五类 artifact 里 `mail/file/signal_thread/signal_message` 通道已通但**未做事实门控**（本地没有 surface 时间轴，交给客户端按 facts 过滤），意味着"还没解锁的信"在数据层是可以被请求到的——只靠前端不显示。
- **H24（已修，待真机验证）** 本地模式 pictionary 她看不见画：玩家的笔画只存在前端，`submitStrokeBatch` 服务端只回 ack、不存笔画（`PictionaryEngine#submitStrokeBatch` 的 commit 是 `committed:false`）。Node 靠 `nori_game.js:1065 noteStrokes(cmd)` 攒进 `this.pic.strokes`（上限 600）再 `picKick()`。Java 侧已补：`arcade/turn/PaintingCache`（`observe/pngBytes/clear`，`PaintingCacheTest` 6 例）+ `LocalArcadeWebSocket.notePainting`（dispatch 认了就攒，`startSession`/`startNextRound`/`noriRedraw` 清空）+ `decide()` 把 `pngBytes` 传给 `ArcadeAgentBrain.nextCommand(id, state, image)`（默认方法，规则 AI 不受影响）。**真机未验证**：要有人在浏览器里画满一局，看她是否据此猜中。
- **H25** 芯片表 89 个键里**只有 2 条带读数**（`nori:self`、buckonair），其余 87 条只有 `_title/_note` 骨架。本地模式扫到它们一律不接管 ⇒ 前端 5 秒后自己报「扫描失败」。这是"不伪造读数"的代价；要更好的观感得接 `/nori-chip`（humanized_display + 世界包正文）并把 `fixed_chat` 逐句上屏。
- **H26** `persona/chip.json` **不热重载**：改表要重启进程（`ChipCatalog` 在装配时读一次）。
- **H27** 本地 `manifold.chip.status` 恒回 `heat:0`、不给 `nextCoolAtMs`、不主动推 `status.changed`：本地没有充能/冷却的时间轴，给了就是倒计时到假时刻。
- **H28** `arcade/turn/PaintingCache` 的观测点只挂 `notePainting`（`pictionary` 四个命令），**没有单元测试覆盖 WS 接线**（`PaintingCache` 本身 6 例）；真实链路要等真机画一局。
- **H29（已修，真机实测出来的）** 蛋糕对决第 1 局死锁：她回 `actions:["claim:0"]`，而当时是 pick 相位（合法 id 是 `pick:i`），`toCommand` 过滤成空 → 旧代码当"她选择不走"静默收手 ⇒ 局面停在"轮到她"、服务端**零日志**、玩家干等 8 分钟。修法：`LocalGameBrain` 区分两种空——`actions` 为空数组/`ok:false` 是正常收手；**给了动作但没有一个引擎认**则抛 `ArcadeAgentException`（前端收 `agent_error` 帧、日志带完整回复）。同一命令复跑第 2 局 21/21 PASS，说明是 LLM 当次输出问题，不是编排问题。提示词同时加了一句"逐字复制 id、前缀由相位决定"。**后续（同日）**：按你的口径加了"重问一次"——第一次出现非法动作时，追加一条 user 提醒"actions 不在合法列表里，请逐字复制 id" 再问一次；第二次仍不合法才抛异常。重试上限硬编码为 1（不无限重试，避免坏局面反复烧推理）。测试：`illegalActionsThrow` / `retriesOnceThenSucceeds` / `retriesOnlyOnce`。
- **H30** persona 端点**没有 `/api` 前缀**：真实可用的是 `/health` `/state` `/memories` `/segment` `/game-turn` `/nori-chip`（根路径，200）；`/api/health` 等全部 **502**（被反代到 4174 再被拒）。我上一份冒烟任务书把前缀写错成 `/api/*`，`HttpReverseProxy.PERSONA_PATHS` 本身没问题。要不要给 `/api/*` 加别名（方便前端统一前缀）待定。
- **H31** admin 端口（`NORI_ADMIN_PORT`）**从不监听**，`/api/admin/*` 挂在主端口上（冒烟实测 4301 全程空、4300 的 `/api/admin/*` 均 200）。与 H12 同一件事，这里补上端口实测证据。
