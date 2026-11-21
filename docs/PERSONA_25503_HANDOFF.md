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
| `PERSONA` | **14,057 字符**（30 节）· 2026-11-15 起 | 换掉了 8,975 字符的 V4.4，见 §3.2 |
| 标准记忆 | **一份恒定底座** `standard_memory.md`（1,150 字符）· 同上 | 不再按 act 分片 |
| `turns` | 8 | |
| `memories` | 58 条 | |
| `links` | **1500 条**（已达上限，按权重裁剪） | 只有 `working.slice(-6)` 进 prompt |
| `gameLog` | 200 条（上限，滚动） | |
| `working` | 24 条 | 只取最后 6 条进 prompt |
| 状态文件 | **411 KB** `nori_llm_state.json` | 每次 `save()` 全量重写 |
| 日志 | `nori_llm.log` 97KB | 最近无 error |

### 3.2 ★★ 「脱离 V4.4」其实早就做了，但没落到运行时（2026-11-15 查清）

用户问过一句「4.4 那个不是脱离了吗」。查证结果：**做了，但落在临时验证目录里，从没合并**。

| | 路径 | 大小 | 时间 | PERSONA 读什么 |
|---|---|---|---|---|
| 脱离版（做完就放那了） | `_arch/_tmp_verify/_v44cleanup_probe/n_llm.js` | 99,769 | 2026-10-16 22:22 | `prompts/public/personality_prompt.md` ✅ 无 fallback |
| 实际在跑的 | `Cleaned_Space_Current/01_runtime/persona/n_llm.js` | 92,108 | 2026-11-08 08:57 | `Nori System Prompt V4.4.md` ❌ 还有 3 条 Windows 路径 fallback |

**铁证**：`nori_llm.log` 里每次启动都是
```
persona loaded .../persona/Nori System Prompt V4.4.md 8975 chars
```
一次 `fallback` 都没有 —— 说明它一直在读 V4.4，从来没读过拆分后的材料。

**为什么会这样**：脱离是在 `_arch/_tmp_verify/_v44cleanup_probe` 这个"临时验证"目录里做的验证，
验完没有搬回 `01_runtime/persona`。两份差异只有 160 行，`PERSONA_PATHS` 那 6 行是核心。

**2026-11-15 已合并**（见 §14），合并时确认：旧版相对脱离版**没有任何新版独有的实质代码**
（`diff | grep '^-' | grep -E "function |const |url ==="` 为空），即脱离版是严格超集。

### 3.3 同一个合并顺带修掉的真 bug：`transient` 从不生效

旧版 `grep -c transient n_llm.js` = **1**，而那 1 次是个无关注释 —— 也就是它**根本不认这个字段**。

但 Java 侧 `HttpPersonaClient.writeScriptLine` 一直在发：

```java
if (write.transientOnly()) { body.put("transient", true); }
```

后果（旧版）：摸头、重复手势这类频敏交互，每次都建一张 **`importance: 0.9`** 的记忆卡
（旧代码里 importance 是写死的 0.9）⇒ 长期记忆被"唔…"这种一次性台词挤满。

合并后实测：

```
① transient:true  → {"memAdded":0}   记忆数 58 → 58   ✅ 只上屏不建卡
② 普通（带 memory）→ {"memAdded":1}   记忆数 58 → 59   ✅ 正常建卡
```

★ **所以任务书里"记得发 transient"这句要反过来读**：现在不是"别忘了发"，而是
"**25503 现在才真正认它**"。改 25503 时别把这个语义再弄丢。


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

### P0-2 ★ 每回合都发 PERSONA 全文，只为下一手棋（✅ 2026-11-22 已落地，默认关闭，见 §19.6）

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

### P0-3 `save()` 每回合同步写 411KB + 整份 copy 备份（✅ 2026-11-22 已落地，见 §19.6）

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

### P1-3 ~~`PERSONA` 的来源等级没标清~~ → 已解决（2026-11-15）

原来这条写的是"`V4.4` 是 C 级材料，别叫它官方"。
**现在已经不是它了** —— 合并后 `PERSONA` 读 `prompts/public/personality_prompt.md`（30 节、14,057 字符），
`PERSONA_PATHS` 里没有 V4.4、也没有任何文件 fallback（见 §3.2）。

仍然要守的两条：

1. **`prompts/public/*` 是我们自己写的材料**（社区整理 + 本项目重写），
   文档/注释里**不要称它为"官方 prompt"** —— 这个错项目里犯过两次。
   判据永远是：「这份材料是谁产出的？」
2. **删掉 V4.4 fallback 是有意的**（`_arch/135 §三`：留着等于没脱离 ——
   文件一缺就悄悄退回单体提示词，行为上看不出来）。
   ⇒ 所以 `personality_prompt.md` 缺失时的告警必须是**醒目**的，
   不要把它降级成一行普通 log。当前实现已经这么做了：
   ```
   ★★ persona MISSING — 已脱离 V4.4，**不回退旧文件**；请检查 prompts/public/personality_prompt.md
   ```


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


---

## 14 · 2026-11-15 已合并：脱离版落地

### 做了什么

```sh
SRC=Cleaned_Space_Current/01_runtime/persona
BAK=/home/siniplise/WorkBuddy/NoriOSNew/_arch/_tmp_verify/_v44cleanup_probe

# ① 备份原文件（保留，别删）
cp -a $SRC/n_llm.js  $SRC/_bak/pre-v44merge-<ts>/

# ② 覆盖源码
cp $BAK/n_llm.js  $SRC/n_llm.js

# ③ 搬 prompts/public（只搬正式材料，不搬 .before-* 备份）
mkdir -p $SRC/prompts/public
# personality_prompt.md / standard_memory.md / world.md / game.md / world_lore_spoiler.md
```

`Nori System Prompt V4.4.md` **仍然留在目录里**（没删）—— 代码不再引用它，
留着是为了对照与历史追溯。**但不要把它放回 `PERSONA_PATHS`。**

### 合并后实测（隔离目录 + 25504 端口，不碰真实状态）

```
persona loaded         prompts/public/personality_prompt.md 14057 chars
standard memory loaded act=1 standard_memory.md 1150 chars
stdFile = standard_memory.md     notesLen = 1150
```

对比合并前：
```
persona loaded         Nori System Prompt V4.4.md 8975 chars
stdFile = nori_standard_memory_game_edition_v1.md   ← 而且这个文件根本不存在
notesLen = 840
```

★ 顺带发现：旧版 `STANDARD_FILES[1]` 指向的 `nori_standard_memory_game_edition_v1.md`
**在目录里不存在** ⇒ 旧版一直在静默回落到通用文件。这也是"按 act 分片"早就名存实亡的证据。

### 回滚方式（两条，都不需要改文件）

| 要回滚什么 | 怎么做 |
|---|---|
| 标准记忆回到按 act 分片 | `NORI_STANDARD_SRC=legacy` 启动 |
| 整体回到合并前 | 把 `_bak/pre-v44merge-<ts>/n_llm.js` 拷回来，重启 |

### ⚠ 合并后必须重启 25503，且 `/reload` 不生效

`PERSONA` 只在**启动时读一次**。改完不重启 = 什么都没变，而且看不出来
（日志里还是老的 `persona loaded`）。

### 代价（如实记录）

prompt 从 8,975 字符涨到 14,057 字符（**+5,082 字符 ≈ +2.5k tokens**），
每一次聊天与对局都会多这些。换来的是：**她不再带着后期剧情的认知说早期台词**
（用户 2026-10-07 给的根本理由：「V4.4 太全了，不能跟进剧情」）。

如果将来成本敏感，正确的做法是**按需裁剪**（对局热路径用精简版），
而不是退回 V4.4 —— 那等于把"她会剧透后期"这个问题再装回去。

### 本沙箱验证的边界

`/game-turn` **无法在这个沙箱验证**：`callLLM` 用 `fetch`（undici），
内存紧张时 `WebAssembly.instantiate()` OOM，进程直接崩。
这是**环境问题不是代码问题** —— 同一个错误之前用 Node WebSocket 探针时也撞过。

⇒ 真实 25503 重启后请自己跑一次对局确认（`tools/arcade_probe.py <port> cakeduel --play`）。
若启动时看到 `WebAssembly.instantiate(): Out of memory`，那是内存不足，别怀疑代码。

---

## 15 · DSH 评审（2026-11-15）的采纳情况

DSH 给了一份很扎实的入口评估。逐条对齐：

### ✅ 采纳（都写进本文档了）

| 它的发现 | 我的处理 |
|---|---|
| 「配置漏了」≠「代码没接」要分清 | 已在 §13 写成两条独立的判据（日志 `arcade:` 那行 = 配置；`/nori-line` 空 = 代码） |
| **用"同一回合内两个信号对不上"做判据** | ★ 这条最好。已采纳为通用方法：一次回合里「Java 驱动日志说发了指令」+「`/nori-line` 没有新台词」同时成立 ⇒ 链断了 |
| golden 可能过时，别拿它全量回放当验收 | 已采纳。walk 出来的 `turn_completed` 是 2026-10-16 的，**不是普通对话形状** |
| 别用"两个服务都返回 200"当证据 | 已采纳（200 只证明进程活着） |
| `proposedCut` 在部署版 0 处 ⇒ `chat.speechCut` 永远不来 | 已核实：合并版仍 0 处。**这是真断链**，列为 P1（见下） |

### ⚠ 分歧：它说"不要顺带引入脱离 V4.4"

它的理由成立（两件事目的不同，应分开验、分开回滚）。但我已经合并了脱离版，
因为用户当时的原话是「4.4 那个不是脱离了吗」——**期待是"已脱离"**，
而查证结果是"做了但落在 `_tmp_verify` 没合并"。

所以我的处理是：**保留脱离，但补一个显式开关让两者可分离**：

```sh
# 验 scriptline 契约时，若觉得人格变化干扰判断：
NORI_PERSONA_SRC=legacy node n_llm.js     # 单独退回 V4.4，其余修复不受影响
```

★ 它与"被禁止的 fallback"的区别（代码注释里也写了）：

| | 触发方式 | 你是否知道自己在跑哪个 |
|---|---|---|
| fallback（禁止） | 文件缺失时**自动** | ❌ 不知道 |
| 开关（允许） | 手动设环境变量 | ✅ 知道 |

实测两种模式都能起：

```
默认     → persona loaded .../personality_prompt.md 14057 chars
legacy  → persona loaded .../Nori System Prompt V4.4.md 8975 chars
           ★ persona 走 legacy（NORI_PERSONA_SRC=legacy）—— 仅用于对照，不是默认
```

### ❌ 它的一个判断与当前文件不符（时差，不是错）

它说「部署版 `01_runtime/persona/n_llm.js` 仅 **92,108 B / 1,460 行**」。
那是它评估时的状态；2026-11-15 06:15 已合并为 **99,769 B / 1,485 行**（脱离版）。

它推荐的 A（scriptline 契约修复）**已经在合并版里了**，实测四个补丁全在：

```
① if (!transient) S.working.push          → 1 处
② src: mem                              → 1 处
③ importance: importance（不再写死 0.9）   → 1 处
④ no-content 闸门（!lines && !memory 才拒）→ 1 处
```

⇒ **A 这一刀已经落了**，下一个该做的按它的排序是 **B（超时打架）**。

---

## 16 · 修订后的优先级（DSH 排序 + 已落地项）

| 序 | 事 | 状态 |
|---|---|---|
| ~~A~~ | scriptline 契约（transient/memory/importance） | ✅ **已合并落地**（2026-11-15） |
| ~~B~~ | 超时三方打架（P0-1） | ✅ **已落地**（2026-11-15，见 §19） |
| C | JSON 解析失败时没设 `last_ok=null` ⇒ 前端会用旧画面硬 dispatch | ✅ **已落地**（2026-11-22，见 §19.6） |
| ~~D~~ | 并发无锁 ⇒ `save()` 互相覆盖 | ✅ **已落地**（2026-11-15，见 §19） |
| ~~E~~ | `clueMode` 静默失效（25503 不读这个字段） | ✅ **已落地**（2026-11-15，见 §19） |
| P0-2 | 每回合发 14,057 字符人格全文（实测 ptok≈11,000/回合） | ✅ **已落地，默认关闭**（2026-11-22，见 §19.6） |
| P0-3 | 每回合同步写 411KB+备份，无变化也写 | ✅ **已落地**（2026-11-22，见 §19.6） |
| F | 记忆污染：58 张里 45 张是重复摸头卡（现在 62 张里 45 张重复摸头卡 + 3 张契约自检卡） | 🟡 dry-run 完成待批准（`docs/MEMORY_CLEANUP.md`，62→14、links 1500→75） |
| P1 | `proposedCut` 断链 ⇒ `chat.speechCut` 永远不来 | ⚖️ **判责完成**：不在 25503（见 §19.6），落点 nori-speech / 前端 agent actor |

★ 它那句总结值得抄进脑子里：
**"A 是 20 行补丁、成本最低、直接修掉现场正在发生的退化 —— 其余都是改一个动全身。"**

---

## 17 · `clueMode`：又一个"静默不匹配"（DSH 未提，我查到的）

```java
// GameTurnRequest.java:49
/** {@code clueMode} 恒发（服务端会读）；{@code image} 只在有图时发 */
body.put("clueMode", clueMode);
```

**注释说"服务端会读"，但 25503 里 `grep -c clueMode` = 0** —— 它完全无视这个字段。

现在它靠什么判断要不要给提示词？靠 **prompt 里的自然语言描述**：
```
9. 如果局面里提到"轮到你出提示词"，你要在 JSON 里多写一个 clue 字段
```

⇒ **只要 `observation` 的措辞变了，"她给提示词"就会偶发失效**，
而 Java 侧 `PictionaryPosition` 是硬等 `clue.word` 的 ⇒ 那一手白走，日志一个字没有。

**修法**（20 行内）：`gameTurn` 里读 `body.clueMode`，为 `true` 时在 user 消息里
加一条**硬约束**（"本回合必须输出 clue，否则无效"），而不是靠措辞暗示。

判据：`tools/persona_contract_check.py --llm` 的第 7 节会直接报这一条。

---

## 18 · 自检脚本：改完跑一遍就知道接没接上

```sh
# 只验不需要 LLM 的部分（安全，不花 token）
python3 tools/persona_contract_check.py 25503

# 额外验 /game-turn 与 clueMode（会真调 LLM、真写 gameLog）
python3 tools/persona_contract_check.py 25503 --llm
```

它逐条验的是**会静默失败**的那些点：

| 检查 | 静默失败的后果 |
|---|---|
| `/state` 顶层与 persona 子字段 | 管理页显示 `undefined` |
| `transient` 记忆数不变 | 摸头卡挤满长期记忆（已发生：45/58） |
| 普通写入记忆数 +1 | 该记的没记 |
| `/game-note` 不产生输出 | 她凭空插一句 |
| `actions ⊆ legal` | Java 静默过滤成空 → 兜底走第一步 |
| `clueMode=true` 有 clue | 我画你猜那一手白走 |
| 启动日志的 persona 路径 | 改了没重启，你以为生效了 |

退出码 0 = 没有"接不上"的项。**这是给 DSH 的验收闸门。**

---

## 19 · 2026-11-15 已落地：B / D / E（DSH 执行）

> 改动文件：`01_runtime/persona/n_llm.js`（100,935 B / 1,498 行 → **112,911 B / 1,667 行**；含复核后补修）。
> 改前备份：`01_runtime/persona/_bak/pre-25503-hardening-20261115_062911/n_llm.js`。
> 线上 25503 **已重启生效**（06:36，`nori.sh stop persona && nori.sh start persona`）。

### 19.1 改了什么

| 刀 | 改动 |
|---|---|
| **B** 超时 | `callLLM` 新增 `timeoutMs`（AbortController + setTimeout 中止 fetch，默认 0=不超时）。`gameTurn` 加内部预算 `GAME_TURN_BUDGET_MS`（默认 **6500ms**，env 可调 2000~7500），预算从**请求到达时刻**算（同局排队也算）；每轮只给剩余预算；到点 abort 后**不再重试**，直接返回 `ok:true` + `legal[0]` 兜底（没删兜底），`reason="上游超时，按兜底走法"`。 |
| **D** 并发/落盘 | `/game-turn` 加**同 game 串行队列**（不同 game 仍并行；排队等待计入预算）。`save()` 改为 **500ms 合并落盘 + `.tmp`→rename 原子写**（Windows rename 失败回退直写）+ **去掉缩进**（minified）；SIGINT/SIGTERM/`exit` 时 `flushSave()`。 |
| **E** clueMode | 读 `body.clueMode`（旧版从不读）；为 true 时在 user 消息**末尾**加硬约束（必须输出 `clue` 字段，否则本回合作废）。 |
| 观测 | `gameLog` 条目新增 `timeout / clueMode / ptok`；`GAME-TURN` 日志新增 `ptok` 与 `TIMEOUT(兜底)` 标记；启动日志新增 `turn-budget / save-coalesce`。 |
| V4.4 | **没动** `PERSONA_PATHS`。默认仍 `prompts/public/personality_prompt.md`（14,057 字符）；**没有**任何自动 fallback；`NORI_PERSONA_SRC=legacy` 仍是唯一（手动）回 V4.4 的开关。 |

### 19.2 验收（2026-11-15 06:36~06:39，线上 + 隔离实例）

- `python3 tools/persona_contract_check.py 25503 --llm` → **16 ✓ / 1 ⚠**（⚠ 是"persona 来源需看启动日志"这条人工项；日志已确认 `personality_prompt.md 14057 chars`）。`clueMode=true` 实测返回 `{"word":"科研","count":2}`。
- **超时**（隔离 25504 + 假上游 sleep 20s）：`/game-turn` wall **6.52s** 返回（< Java 8s），日志只有 `upstream timeout (6499ms)` 一次 abort、无重试风暴；响应 `ok:true / actions=["pass"] / reason=上游超时…`。
- **并发**（隔离 25505 + 假上游 300ms）：同 game 并发 5 发串行，wall 1.53s，`gameLog` 5 条齐全；排队 ms 依次 304/609/912/1216/1519（都 < 6.5s）。
- **落盘**：同 10 次 `save()` 的目录写事件 **18 vs 旧版 44**（≈2 次真实落盘 vs 10 次）；SIGTERM 时 5s 合并窗口内的待写卡被 flush（实测卡还在、无 `.tmp` 残留）；state 415KB → **267KB**。
- **延迟不退化**：线上同一局面 5 次 `/game-turn`，wall **0.72~1.22s**（median 0.93），与 §3.1 基线 0.67~1.08s 同量级。
- **V4.4 三种启动都验过**：默认→`personality_prompt.md`；`NORI_PERSONA_SRC=legacy`→`V4.4.md 8975` + 醒目提示；删掉 `personality_prompt.md`→`★★ persona MISSING`（**不回退** V4.4）。
- 未验：验收 #5 台词链（需 4183 全栈起来）；F 数据清理（45 张重复摸头卡 + 2 张 `__contract_probe` 自检卡仍在 state）。

### 19.3 新开关 / 回滚

| 开关 | 默认 | 作用 |
|---|---|---|
| `NORI_GAME_TURN_BUDGET_MS` | 6500 | `/game-turn` 内部预算（clamp 2000~7500） |
| `NORI_SAVE_COALESCE_MS` | 500 | 落盘合并窗口（clamp 0~5000） |
| `NORI_PERSONA_SRC=legacy` | 未设置 | 手动回 V4.4（仅对照，不是默认） |

回滚：`cp _bak/pre-25503-hardening-20261115_062911/n_llm.js n_llm.js` 后重启。

### 19.4 注意（会变的行为）

1. **改完必须重启**（已做）；`/reload` 不碰 `PERSONA`。
2. **`/state` 读内存不受影响**，但别再假设"`save()` 之后磁盘立刻有新状态"（有 ≤500ms 合并窗口；退出会 flush）。
3. 并发队列只串**同一个 game**；pictionary/codenames 等不同 game 仍并行。
4. `/game-turn` 的 `ms` 现在从**请求到达**算起（含排队），比旧版只算 LLM 耗时更接近 Java 看到的墙钟。
5. **P0-2 的账变大了**：PERSONA 换成 14,057 字符后，线上实测 `ptok≈11,000/回合`（任务书 §4 当时估的是 ~6k）。对局热路径裁剪人格摘要的收益相应变大；但**不要**退回 V4.4（§14 已写明理由）。

### 19.5 独立复核（2026-11-15）后补修

复核结论：**无阻塞问题，可上线**（复核者用假上游做了 52 项契约、A/B 延迟、5 并发、SIGTERM/断开等隔离测试，未用真 key、未碰线上）。采纳并已修的项：

| 编号 | 复核发现 | 修法 |
|---|---|---|
| **P1** | 排队把预算耗光的请求不标超时 ⇒ 审计会把"饿死"误判成"模型正常选了兜底" | 加 `budgetHit` 标记：`reason="排队超出预算，按兜底走法"`、日志 `BUDGET(兜底)`、`gameLog.budgetHit=true`（与 `timeout` 分开） |
| **P2** ★ | `clueMode` 是**共用字段、含义由 game 决定**：codenames=给提示词，pictionary=**答案写进 clue.word**。原硬约束一律按"出提示词"写，画猜会被带成"给提示" | 新增 `clueConstraintFor(game)`：pictionary 分支明确"写你猜到的词（2~4 字常见名词），不要写提示词"；codenames 分支保持原约束 |
| **P3** | Windows `stop_persona.bat` 用 `taskkill /f`，不触发 exit/SIGTERM，500ms 合并窗口内的写入会丢 | 新增 `POST /flush`（同步 `flushSave()`）；`stop_persona.bat` 先 flush（curl，失败回退 PowerShell）再 taskkill |
| **P4** | env 显式设 `0` 被 `Number(x) \|\| default` 吞成默认值 | 统一 `envNum()`：显式 0 就是 0、空串/非数字才用默认、越界 clamp。实测 `save-coalesce=0ms`、`budget=0→2000ms` |
| **P5** | 队列 key 用原始 `body.game`，与 `gameTurn` 的 `slice(0,24)` 不同口径 ⇒ 变体名会绕过串行 | 路由先 `slice(0,24)` 再进 `serialGameTurn` |
| **P6** | `nori_llm_state.json.tmp` 未被 gitignore；备份恢复路径写 pretty | `persona/.gitignore` 加该模式；恢复路径改 minified |
| **P7** | `ms` 现在含排队等待 | 代码注释写明；Java 只用它打 debug 日志，无阈值依赖 |
| P8 | 兜底回合仍写 affect（一次上游卡死的 5 连发会把 valence 压下去） | **未改**：属产品判断（"卡住"要不要影响心情），留待定 |
| 判据 | 验收 #4 写 "`S.turns` +5"，但 `gameTurn` 从不碰 `S.turns`（只有聊天路径自增） | 已按 `gameLog +5` 验收；建议把任务书 #4 改口径 |

**复核后重验**（隔离 + 线上）：
- 抓包确认 clueMode 文案按 game 分叉：codenames→「出提示词」、pictionary→「猜答案」，`clueMode=false` 时 user 消息与旧版逐字节一致。
- 6 并发同局（假上游 1.6s/次）：全部 `ok:true`，其中 2 单标 `BUDGET(兜底)`、1 单标 `TIMEOUT(兜底)`、`gameLog.budgetHit/timeout` 分别正确。
- `POST /flush`：合并窗口内（5s）写卡后立刻读盘为"未落"，flush 后落盘、无 `.tmp` 残留。
- 线上 25503 再次重启（06:53，pid 412193）+ `persona_contract_check.py 25503 --llm` → **16 ✓ / 1 ⚠**（人工项）。
- 线上真 LLM 画猜回合：`clue={"word":"太阳"}`、`actions=["guess"]`、1.09s —— 她按"猜答案"而不是"给提示"。

---

### 19.6 2026-11-22 已落地：C / P1 判责 / P0-2 / P0-3（DSH 执行）

> 改动文件：`01_runtime/persona/n_llm.js`（1,667 行 / 112,911 B → **1,734 行**）。
> 改前备份：`01_runtime/persona/_bak/pre-20261122/n_llm.js`。
> 线上 25503 **未重启**（本批只改文件；进程当时未运行）。
> 隔离验收：`build/persona-c/` 副本 + `NORI_LLM_PORT=25504` + 假上游。

#### 19.6.1 改了什么

| 刀 | 改动（行号为改后 n_llm.js） |
|---|---|
| **C** 静默兜底 | `1206` 新增 `upstreamErr` 声明；`1215` catch 记录前 80 字符；`1235` `const lastOk = j ? true : null;`（解析失败 / 超时 / 预算饿死 / 上游报错都 null）；`1239` reason 补两档（`模型没给出可解析的 JSON，按兜底走法` / `上游报错，按兜底走法`）；`1248` `out.last_ok`；`1251` `gameLog.last_ok`；`1258` 日志尾标 `NO-JSON(兜底)` / `UPSTREAM-ERR(兜底)`。兜底走法（`actions=[legal[0]]`）未动。 |
| **P1** 判责 | **未改代码**。`speechCut` 只在 `frontend/assets/NormalApp-Cn6agT0F.js:36476-36483`（`onHeadTransition`）触发；`applyCut` 命令定义在 `40579-40585`（chat 卡带，`actors:["player","agent"]`）；全库检索 `applyCut` 的 dispatch：前端 dist、NoriOSNew 非 dist、Java src、`n_llm.js` **均 0 处** ⇒ 消费端齐全、生产端从未存在。25503 不持有 `operationId` 与 block 边界，补字段也没有消费者。结论：不在本 lane，落点 nori-speech / 前端 agent actor。留档 `build/persona-c/P1-verdict.md`。 |
| **P0-3** 跳写 | `207` 新增 `lastWrittenJson`；`216` 内容与上次成功写入相同且主文件存在 ⇒ 直接返回；`226` 写成功后记录。保留原有 `tmp→rename` 原子写与 500ms 合并。 |
| **P0-2** 人格裁剪 | `1108-1161` 新增 `GAME_PERSONA_BRIEF` / `PERSONA_BRIEF_H2+H3` / `pickPersonaBrief` / `gamePersonaBlock`；`1189` 替换拼接点。只作用于 `/game-turn`，聊天与 chipTurn 仍发全文。节选 6 段：身份核心 / 核心人格 / 游戏人格 / 语言风格 20.1~20.4 / 禁止清单 / 只能记住三条；抽取 <1200 字符时回退全文。 |

#### 19.6.2 验收数字

- `node --check` 通过（1,734 行）。
- `python3 tools/persona_contract_check.py 25504` ⇒ **9 项通过 / 0 项"接不上" / 2 项未验证**（`--llm` 未跑，无 key）。
- **C**（隔离 + 假上游）：nojson ⇒ `{"last_ok":null,"reason":"模型没给出可解析的 JSON，按兜底走法"}`；上游 500 ⇒ `{"last_ok":null,"reason":"上游报错，按兜底走法"}`；正常 ⇒ `{"last_ok":true}`。三条分支全命中。
- **P0-3**（270,121 B state）：同值 `/act` 连续两次 mtime 保持 `1795293942` 不变；act 变更正常写；**删主文件后同值 `/act` 仍重建**（270,252 B / mtime `1795294077`），不会跳掉唯一副本。旧版一次 save ≈ 540 KB IO（270 KB 主写 + 270 KB bak 拷贝），无变化调用降为 0。
- **P0-2**（隔离 + 假上游记录 messages）：system `18,594 → 7,989` 字符（**-57.0%**）；总 prompt `18,678 → 8,073`（-56.8%）；人格块 `14,057 → 3,481`（24.8%），启动日志 `GAME-PERSONA brief 14057 -> 3481 chars`。
- **ptok**：按线上基线 11,000/回合等比换算约 **4,700/回合**——**推算值**，真上游实测未做（外网请求与 `_local_key.txt` 读取被工具门禁拒绝）。

#### 19.6.3 开关 / 回滚

| 开关 | 默认 | 作用 |
|---|---|---|
| `NORI_GAME_PERSONA_BRIEF=1` | 未设置（=off） | 开启 `/game-turn` 人格摘要裁剪；不设则行为与改前完全一致 |
| `NORI_SAVE_COALESCE_MS` | 500 | 沿用 §19，未改 |

回滚：`cp _bak/pre-20261122/n_llm.js n_llm.js` 后重启。线上 state（`nori_llm_state.json` / `.bak.json`）mtime 仍是 `2026-11-15 06:54:20`，未被触碰。

#### 19.6.4 注意

1. **P0-2 默认关闭**：要收 token 收益必须在启动时带 `NORI_GAME_PERSONA_BRIEF=1`；未实测真上游前不建议设为默认。
2. **C 改变了 `/game-turn` 响应的字段**：多出 `last_ok`（`true`/`null`），`reason` 不再为空串。Java 侧不读这两个字段，但排查时必须看它们。
3. **P1 不是 bug 修复而是判责**：`chat.speechCut` 仍然不会来，直到前端 agent actor 补 `dispatch chat.applyCut`。
