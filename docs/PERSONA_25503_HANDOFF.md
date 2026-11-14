# 25503 人格代理 · 交接与改造任务书

> 面向对象：接手改造 25503 的 DSH。
> 本文只写**实测事实**与**可验判据**；凡是推测会明确标注「推测」。
> 写于 2026-11-15，代码基线：`NoriOSNew/Cleaned_Space_Current/01_runtime/persona/n_llm.js`（1395 行 / 92KB）。

---

## 0 · 三十秒看懂

```
浏览器 ──► 4183 (Java 后端, 我们)
             │
             ├─ 台词 / 记忆 / 剧情  ──►  25503  POST /nori-scriptline  （零 LLM，纯记账）
             │                          POST /nori-chip        （读正文 ⇒ LLM 说 1~3 句）
             │                          POST /game-note        （只记不答）
             │                          GET  /state            （全量状态）
             │                          POST /act              （切阶段）
             │
             └─ 卡带对局"她怎么走" ──►  25503  POST /game-turn     （★ 热路径，每回合都调）
                                          │
                                          └─► DeepSeek  /chat/completions
```

**25503 = `n_llm.js`，一个 Node 单进程。** 它不是"TTS"也不是"游戏服务器"，
它是**人格状态机 + LLM 代理**：维护记忆/情绪/关系数值，并代她把话说出来、把棋走下去。

**改它之前必须知道的一件事**：它不是可选的。`/game-turn` 是她下棋出牌的唯一大脑，
`/nori-scriptline` 是她"记得自己说过什么"的唯一写入点。改坏了的表现不是报错，
而是**她变哑、变傻、或者每回合多花 2 秒**——这些都不会在日志里喊。

---

## 1 · 调用方矩阵（谁在用它，用哪几个端点）

| 调用方 | 端点 | 时机 | 超时 | 失败后果 |
|---|---|---|---|---|
| `game/HttpGameBrain` | `POST /game-turn` | 卡带对局每回合（她动时） | **8s** | 那一回合她不走（driver 会重试） |
| `persona/HttpPersonaClient` | `POST /nori-scriptline` | 她说完一句台词后 | 3s | 丢一条记忆（旁路，不影响上屏） |
| 同上 | `POST /game-note` | 换局/退出时话被截断 | 3s | 她以为自己说完了 |
| 同上 | `POST /act` | 剧情推进到下一幕 | 3s | 阶段记忆文件不切 |
| 同上 | `GET /state` | 管理页「偷看」 | 3s | 管理页显示旧值 |
| 旧 `nori_proxy.js` | `POST /nori-chip` | 分析芯片扫到窗口 | — | 她不评论 |
| 前端 `nori-game-voice.js` | `GET /nori-line`（在 4183，不是 25503） | 每 ~700ms 轮询 | — | 她不出声 |

★ **注意分工**：`/nori-line` 是 **4183 的端点**（我们的台词队列），
不是 25503 的。25503 只负责"记账"和"生成"，**不推台词**。
台词流：`ScriptTable`（Java）→ 队列 → `/nori-line` → 前端轮询 → `/nori-tts` 合成 → 播放。

---

## 2 · 契约：Java 侧依赖的确切字段

改 25503 时**这些字段名一个都不能动**，改了不会报错，只会静默失效。

### 2.1 `POST /game-turn`（最热，最不能错）

请求（`GameTurnRequest.toBody()`）：
```json
{
  "game": "cakeduel",
  "observation": "（给大脑看的局面文本，≤2600 字）",
  "directive": "（玩家刚说的话，≤220 字，可空）",
  "legal": [{"id": "claim:0", "desc": "声明第 0 张是士兵"}],
  "maxActions": 3,
  "image": "data:image/png;base64,…（仅我画你猜，可空）"
}
```

响应（`GameTurnReply.parse()` 依赖的字段）：
```json
{
  "ok": true,
  "game": "cakeduel",
  "actions": ["claim:0"],          // ★ 必须是 legal 里出现过的 id，否则 Java 侧当无动作
  "clue": {"word": "猪", "count": 1},   // 仅森林寻宝，可为 null
  "line": "这句是她说的话",
  "lines": ["分句后的数组"],
  "emotion": "happy",
  "obeyed": false,
  "reason": "≤40 字",
  "ms": 1234
}
```

**必须保持的行为**（都有下游依赖）：
- `ok:false` + 非 2xx ⇒ Java 侧抛异常 ⇒ 那一回合算"大脑宕了"（会重试，不是静默跳过）
- `actions` 为空且 `legal` 非空 ⇒ 当前实现会兜底取 `legal[0]`（**别删这个兜底**，
  删了她会卡在"想但不做"）
- `line` 会经 `postprocess()`（分句 + 去 markdown），Java 侧直接用 `lines` 播

### 2.2 `POST /nori-scriptline`

```json
{"beat":"s1_desktop#0","emotion":"happy","lines":["…"],"memory":"…","importance":0.6,"transient":true}
```
- `transient:true` ⇒ 只进短期，不建长期卡。**少这个字段的后果**：重复摸头会不断建卡，
  把长期记忆挤满（`HttpPersonaClient` 注释里明确记过这个坑）。
- 本端点**不得调用 LLM**。它是热路径旁的记账，调用方只给 3 秒。

### 2.3 `POST /game-note` / `POST /act`

```json
{"game":"chess","dropped":3}
{"act":2}
```
两者都**不得产生输出、不得调 LLM**。

### 2.4 `GET /state`

返回整个 `S`。管理页读 `persona` / `memories` / `links` / `log`。
`AdminPeekController` 把它当"最权威的线上状态"。

---

## 3 · 现状实测（2026-11-15，用 `/state` 与 `/health` 读的）

| 项 | 实测值 | 说明 |
|---|---|---|
| 进程 | Node，端口 25503，`nori-persona-proxy` v2 | 单线程 |
| 上游 | `https://api.deepseek.com/v1` | `NORI_LLM_UP` 可覆盖 |
| 默认模型 | `deepseek-flash` | `NORI_LLM_MODEL` 可覆盖 |
| `PERSONA` | **8975 字符**（22KB 文件） | 每回合全文进 system prompt |
| `turns` | 8 | |
| `memories` | 58 条 | |
| `links` | **1500 条**（已达上限，按权重裁剪） | 只有 `working.slice(-6)` 进 prompt |
| `gameLog` | 200 条（上限，滚动） | |
| `working` | 24 条 | 只取最后 6 条进 prompt |
| `notes` | 840 字符 | |
| 状态文件 | **411 KB** `nori_llm_state.json` | 每次 `save()` 全量重写 |
| 日志 | `nori_llm.log` 97KB | 最近无 error |

### 3.1 `/game-turn` 延迟实测（2026-11-15，4 次真实调用）

| 次 | 墙钟 | 服务端自报 `ms` |
|---|---|---|
| 1 | 1.08s | 1046 |
| 2 | 0.87s | 869 |
| 3 | 0.67s | 666 |
| 4 | 0.76s | 752 |

**结论：正常情况 0.7~1.1 秒，离 Java 的 8 秒超时很宽裕。**
⇒ **不要把它当"性能问题"去优化**。它现在不慢。
下面 P0-1 说的是**异常时**的隐患，不是"平时要 8 秒"。


---

## 4 · 问题清单（按优先级）

> 每条都给了**判据**。改完之后用判据验收，不要凭"感觉快了"。

### P0-1 ★ 超时语义三方打架（**异常时**才会暴露）

> ⚠ 先看 §3.1：正常情况 0.7~1.1s。这条**不是**"平时很慢"，
> 而是"上游一旦不正常，就会变成最坏情况"。属于隐患，不是现症。

**现状**：
```js
// n_llm.js:962  gameTurn 里的重试循环
for (let i = 0; i < 3 && !j; i++) {
  if (Date.now() - t0 > 5000) { log('game-turn deadline hit'); break; }
  raw = await callLLM(messages, {...});   // ← callLLM 内部**没有任何超时**
}
```
```java
// HttpGameBrain.java:41
private static final Duration TIMEOUT = Duration.ofSeconds(8);
```

**问题**：`callLLM` 的 `fetch` 没挂 `AbortSignal`。上游卡住时单次调用可以挂几十秒，
而重试循环的 5 秒检查**只在每次调用之前**做 ⇒ 第一次调用卡 30 秒，循环根本回不到检查点。
Java 侧 8 秒就断了，25503 还在继续跑 + 重试 ⇒ **token 白烧，日志里还写着"重试"**。

同时 Java 侧看不到"25503 还在忙"这件事，它只会看到超时，
而那一刻下一回合的请求可能已经打进来了 ⇒ 在途请求叠加。

**判据**：制造上游慢响应（或把 `UP` 指向一个 `sleep 20` 的桩），
观测 `/game-turn` 的**最坏耗时**。修复后应当 ≤ 8s（Java 超时）**且** 25503 侧
在 8s 前主动放弃。

**建议**：`callLLM` 加 `AbortSignal.timeout(ms)`，`gameTurn` 传入按剩余预算算的 ms；
Java 的 8s 是硬上限，25503 内部预算应取 **6.5~7s**（留网络回程）。


---

### P0-2 ★ 每回合都发 PERSONA 全文，只为下一手棋

**现状**：`gameTurn` 的 system 消息由这些拼成：
```
S.notes(840) + cardBlock() + personaBlock() + workingBlock()
+ PERSONA(8975 字符) + ANCHOR + GAME_TURN_PROMPT
```
合计约 **1.1~1.3 万字符 ≈ 6k tokens**，每回合都发。

**为什么这是问题**：下棋只需要「规则 + 局面 + 语气」，
人格全文（8975 字符的散文式设定）对"该出哪张牌"几乎没有信息量。
延迟和成本都花在这里，而 `max_tokens` 只要 1400。

**判据**：对比两版同一局面的 `ms` 与 `usage.prompt_tokens`。
**建议方向**（择一，需实测）：
- 对局热路径用**精简人格摘要**（把 PERSONA 压成 300~500 字的"说话方式"），
  完整版只用于聊天（`/v1/chat/completions`）
- 或对 `game-turn` 缓存 system 前缀（DeepSeek 有 prompt caching，需确认当前 API 支持）

**⚠ 不要**在没有 A/B 的情况下直接删 PERSONA —— 她说话的"味道"会变，那是产品问题不是性能问题。

---

### P0-3 `save()` 每回合同步写 411KB + 整份 copy 备份

```js
// n_llm.js:132
function save() {
  try { fs.copyFileSync(STATE_FILE, BAK_FILE); } catch {}   // 411KB
  fs.writeFileSync(STATE_FILE, JSON.stringify(S, null, 1)); // 411KB，带缩进
}
```
`gameTurn` 结尾无条件 `save()`。Node 是单线程，**同步 IO 会占住事件循环**，
而这条路径上还挂着台词队列的写入。

**判据**：`strace -c` 或直接在 `save()` 前后打时间戳，统计每次毫秒数；
对比"每回合存"与"每 2 秒合并存一次"的 P95 延迟。

**建议**：改成 debounce/节流（如 500ms 合并），并把 `JSON.stringify` 的 `null, 1`
缩进去掉（体积能降 30%+，人读需求可用 `/state` 端点满足）。

---

### P1-1 完全没有并发控制

`grep -E "queue|mutex|inFlight|semaphore"` 在 `n_llm.js` 里**零命中**。

两个客户端同时 `/game-turn`（例如玩家开了两个标签），或台词记账与对局同时到达，
会**并发打 DeepSeek**，各自 `save()` 覆盖同一份状态（后者赢，前者的记忆可能丢）。

**判据**：并发发 5 个 `/game-turn`，看 `S.turns` / `S.gameLog` 是否 5 条都在。

**建议**：至少给 `/game-turn` 加"同一 game 串行"的简单队列；
`save()` 加写锁或用原子写（tmp + rename，别直接覆盖）。

---

### P1-2 记忆有 58 条，但每回合只用 6 条 working

`memoryBlock()` 存在（`n_llm.js:344`），但对局路径**没调用它** ——
`gameTurn` 只拼了 `workingBlock()`。

**这意味着**：她"记得"的事（58 条 memories + 1500 条 links）
在**对局中完全用不上**，只有聊天轮才检索。

**判据**：对局里问她"上次我们玩这个你说过什么"，看她是否答得出（当前不会）。

**建议**（这是产品判断，不是纯技术）：对局里至少注入 `notes` + 最近 2 条相关 memory。
但要控制 token —— 与 P0-2 一起做才划算。

---

### P1-3 `PERSONA` 的来源等级没标清（合规问题）

`n_llm.js:53-59` 读的是 `Nori System Prompt V4.4.md`，
拼进 prompt 时的措辞是：
```
【身份本体 · 以下是 Nori System Prompt V4.4 原文 —— 这就是你自己，不是设定说明】
```

**事实**：按项目既有定级（见用户级记忆「官方区分铁律」），
`V4.4` 是**社区从视频转写的 C 级材料**，不是官方发布物。
代码里叫它"原文/身份本体"没问题（对 LLM 来说就该这么说），
但**文档、注释、日志里不能称它为"官方 prompt"** —— 项目里这个错犯过两次。

**建议**：在 `n_llm.js` 顶部与本文档都标注来源等级；
若要换/补材料，A 级（部署产物）或 B 级（录屏）才算 authoritative。

---

### P2 其它（不急，但记着）

| 项 | 现状 | 备注 |
|---|---|---|
| `gameLog` 200 条全留 | 每回合 push | 只有 `/log` 读它，纯审计 |
| `clue` 解析 | `word.slice(0,12)` / `count` 夹到 1~9 | 前端期望的中文单字词，英文会怪 |
| `emotion` 归一化 | `normEmo()` 白名单 | 新增情绪词要同步这里，否则降到 neutral |
| `_local_key.txt` | 存在（36 字节） | 符合"env 优先、文件兜底"，缺失时有告警 ✅ |
| `deepseek-flash` | 默认 | 是**推理模型**，靠 `reasoning_effort:'none'` 关思考链（实测 1.9s→0.4s） |

---

## 5 · 改造边界（碰了会出事的）

1. **`/game-turn` 的响应字段名不能改**。`GameTurnReply.parse()` 是硬编码读的，
   改了不会报错，只会"她不走"。
2. **`actions` 的 id 必须来自请求里的 `legal`**。Java 侧会用 `ids` 过滤，过滤空了会兜底
   取 `legal[0]` —— 也就是**她会被迫走第一步**，看起来像"她只会一种走法"。
3. **`/nori-scriptline` 不许调 LLM**。它在台词路径旁边，Java 只给 3s。
4. **`/game-note` 不许产生输出**。它就是"记一笔"，多说话会让她凭空插一句。
5. **状态文件格式不要变**（`S` 的键）。`/state` 被管理页与 `AdminPeekController` 直接读。
   要加字段可以，**删/改名不行**。
6. **API KEY 只从环境变量读**（`DEEPSEEK_API_KEY`），文件兜底仅限本地开发，
   且文件必须留在 `.gitignore` 里。**不要**把 key 写进任何提交物。

---

## 6 · 验收标准

改完必须过这几条（都是可测的，不要凭感觉）：

| # | 项目 | 判据 |
|---|---|---|
| 1 | 对局不退化 | 用 `tools/arcade_probe.py <port> cakeduel --play` 打完整一局，`committed` 步数不减少、无 `被拒` |
| 2 | 延迟有改善 | 同一局面重复 10 次 `/game-turn`，P95 `ms` 不高于改前（改前基线：**自己测一遍记下来**） |
| 3 | 超时不打架 | 上游慢响应时，25503 在 **7s 内**主动返回（而不是被 Java 8s 掐断） |
| 4 | 记忆不丢 | 并发 5 个 `/game-turn` 后 `S.turns` 增加 5 |
| 5 | 台词链不断 | `client.emitFact boot.completed` 后 `GET /nori-line` 有内容（见 HANDOFF.md §11） |
| 6 | 状态可读 | `GET /state` 仍能返回完整 `S`，管理页不报错 |

---

## 7 · 参考文件

| 用途 | 路径 |
|---|---|
| 25503 源码 | `NoriOSNew/Cleaned_Space_Current/01_runtime/persona/n_llm.js` |
| 它的状态 | 同目录 `nori_llm_state.json`（411KB）/ `nori_llm.log` |
| Java 侧调用方 | `game/HttpGameBrain.java`、`persona/HttpPersonaClient.java` |
| 游戏驱动（谁在调 `/game-turn`） | `game/driver/GameDriverService.java` |
| 协议全链路探针（验收用） | `tools/arcade_probe.py`（`--play` 打完一局，`--boot` 验剧情） |
| 前端怎么消费台词 | `frontend/nori-game-voice.js`（轮询 `/nori-line`） |
| 卡带与协议总览 | `docs/HANDOFF.md` |

---

## 8 · 一句话总结 + 先问清目标

**`/game-turn` 是唯一的热路径**：它一慢，整个对局就慢；它一错，她就不走。

但**它现在不慢**（0.7~1.1s，实测）。所以先确认你要改的是哪一种：

| 目标 | 该做哪条 | 理由 |
|---|---|---|
| **更稳**（偶发卡死/超时） | P0-1 超时打架 → P0-3 同步写盘 | 都是异常时才炸的隐患 |
| **更省**（token 成本） | P0-2 每回合发人格全文 | 6k tokens/回合，纯成本 |
| **更聪明**（对局里她"记得"） | P1-2 记忆不进对局 | 功能缺失，不是性能 |
| **多客户端** | P1-1 并发控制 | 现在完全没锁 |

**没有一条是"因为它慢所以改"** —— 这点必须写清楚，
否则容易花力气优化一个本来 0.7 秒的东西。

如果只是想先做一件：**P0-1**（半小时的活，消掉最坏情况的不确定性），
然后按上表的目标继续。

