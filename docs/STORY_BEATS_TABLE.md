# 补发规则表（`story.StoryBeats`）

本文是 `src/main/java/net/siniplise/noriosbackend/story/StoryBeats.java` 那张表的**逐条台账**：
每条规则"什么时候、因为什么、补发哪枚 fact"。改表之前先看这一页。

配套文档：`docs/SCRIPT_AND_TTS.md` §1（fact → beat → 上屏）与 §1.5（补发）。
两者的分工一句话说清：

| 谁 | 干什么 |
|---|---|
| `script.ScriptEngine` | fact 到了 ⇒ **说台词**（台词表 `nori_script_lines.json`） |
| `story.StoryBeats` | fact A 到了 ⇒ **补发 fact B**（B 是官方 `system.tick` 本该发的） |

补发出来的 fact 会被 `SessionRuntime.runStoryBeats()` 再喂回 `onFactInLoop`，
所以补发同样能让她开口、也能被下一条规则看到（链式）。

## 规则表（21 条，覆盖 20 枚 fact）

`corrupt.armed` 有两条（主路 + 兜底），其余每枚 fact 一条。
顺序与 `nori_proxy.js#BEATS` 一致，方便两边逐条对照。

| # | 补发 fact | 触发 src | delayMs | guard | 为什么是这个节奏 |
|---|---|---|---|---|---|
| 1 | `mail.help.unlocked` | **无**（`Beat.when`） | 0 | `compute.initialized` 已出现 **或** `idle.maxCompute ≥ 1` | 第一封求助邮件《请帮帮我》。**动作触发不是定时**：没开算力就解锁，邮箱里会躺着不该出现的信（用户 2026-09-27 报过） |
| 2 | `corrupt.armed` | `corrupt.climax_pending` | 120 | 该 fact 已出现 | 黑化过场主路：客户端关掉最后一份 corrupt 文档时自己 emit `climax_pending`，官方 +0.4s，这里收紧到 120ms |
| 3 | `corrupt.armed` | `corrupt.doc3.read` | 2500 | 三份 `corrupt.doc{1,2,3}.read` 齐 | 兜底：客户端因窗口没缩小而没发 pending。用户报过"异象来得太慢"（12s→2.5s） |
| 4 | `mail.unknown_2.unlocked` | `bookcipher.solved` | 150 | 该 fact 已出现 | 《门开了》与书页密码同刻解锁 |
| 5 | `mail.act2_hinge.unlocked` | `virus.cleared` | 2500 | 该 fact 已出现 | 《你还好吗？》+ QFR-9000.exe。官方 +2802s 是作者耗时；用户报过"等太久"（→2.5s） |
| 6 | `daniel.deadman.delivered` | `mail.act2_hinge.read` | 2500 | 该 fact 已出现 | 读《你还好吗？》⇒ 丹尼尔的托管留言（OpenFlaw 助理代发） |
| 7 | `mail.log_sense.unlocked` | `arg.seal_released` | 3000 | 该 fact 已出现 | act2 尾巴：《日志 · 感官》，认证接口（pharos）解开后 3s |
| 8 | `mail.log_field.unlocked` | `arg.cult_truth` | 3000 | 该 fact 已出现 | 《日志 · 现场》，认知寄生（宇宙真相）后 3s |
| 9 | `arg.honeypot_access` | `dirt.maggie` | 800 | `DIRT5` 五份材料齐 **且** `arg.honeypot_access` 尚未出现 | 外源通道打通（算力上限 +10 阶）。`DIRT5 = dirt.daniel / dirt.hanyue_ssh / dirt.futurum_aleph_obs / dirt.frank / dirt.maggie` |
| 10 | `mail.log_encounter.unlocked` | `arg.honeypot_access` | 3000 | 该 fact 已出现 | 《日志 · 遭遇》，外源通道后 3s |
| 11 | `mail.driftnet_leak.unlocked` | `arg.honeypot_access` | 30000 | 该 fact 已出现 | 泄密邮件（附 `FT-CLR-Q3-311.pdf`）。这条是全表最长的 30s，`armStoryTimer` 用 60s 上限分拍等 |
| 12 | `mail.log_thoughts.unlocked` | `arg.gestures_complete` | 3000 | 该 fact 已出现 | 《日志 · 想法》，四个超限手势齐了 3s |
| 13 | `act3.void_open` | `arg.memory.shown` | 800 | 该 fact 已出现 | act3 开场（虚空态）。bundle 里没有任何代码发射它 ⇒ 不补的话 BGM 不会切 `bgm_void` |
| 14 | `mail.futurum_threat.unlocked` | `act3.void_open` | 3000 | 该 fact 已出现 | 弗图姆威胁邮件，act3 开场后 3s |
| 15 | `act3.paradigm_reveal.due` | `act3.void_open` | 15000 | 该 fact 已出现 | 高维范式揭晓（算力控制台解锁），act3 开场后 15s |
| 16 | `arg.manifold_unlocked` | `act3.paradigm_reveal.due` | 30000 | 该 fact 已出现 **且** `arg.manifold_unlocked` 尚未出现 | 兜底：客户端要靠它把算力抬到 ∞ 并切阶段/BGM；依赖 `alignment==='equilibrium'`，不满足就永久卡虚空态。正常路径下 guard 恒 false，不抢跑 |
| 17 | `recover.datasea_exe` | `idle.manifold_complete` | 15000 | 该 fact 已出现 | 高维范式小游戏完成 ⇒ 数据海.exe |
| 18 | `arg.finale.started` | `recover.datasea_exe` | 20000 | 该 fact 已出现 | 「海」下潜 · Finale 过场（客户端正常时自己会发，这里兜底） |
| 19 | `arg.farewell.started` | `arg.finale.shown` | 1200 | 该 fact 已出现 | 告别过场（客户端播完 finale 自己会走，这里只兜底） |
| 20 | `arg.ending.started` | `arg.farewell.shown` | 1200 | 该 fact 已出现 | 结局过场（tap to wake 之前） |
| 21 | `mail.nori_final.unlocked` | `arg.ending.started` | 800 | 该 fact 已出现 | 结局开始 ⇒ 她最后那封信 |

### 表里出现的符号

| 符号 | 含义 |
|---|---|
| `Beat.when(fact, why, guard)` | `src = null`、`delay = 0`：只看 guard，不看时钟（目前只有第 1 条） |
| `Beat.of(fact, src, delayMs, why, guard)` | src 入库后再等 `delayMs` |
| `DIRT5` | 外源通道的 5 份材料（省钱喵逐份提交才拿得到） |
| `CORRUPT_DOCS` | `corrupt.doc1.read` / `corrupt.doc2.read` / `corrupt.doc3.read` |

## 三条判据（`tick` 里的检查顺序）

`StoryBeats.tick(Facts, srcAt, nowMs)` 对表里每条规则依次检查，**四条里缺一不可**：

1. **未发过 / 未出现**：`fired.contains(fact) || facts.has(fact)` ⇒ 跳过。
   双闸：`fired` 是本进程发过的，`facts` 是客户端/服务端已经有的（读档也会 `adopt` 进来）。
2. **`guard.ok()`**：guard 抛 `RuntimeException` 时按 `false` 处理（一条写坏的 guard 不能拖垮整张表）。
3. **延迟已过**（只对带 `src` 的规则）：`srcAt(src) <= 0` 当作"刚到"（读档进来的 fact 别再等），
   否则 `nowMs - srcAt(src) >= delayMs`。
4. **节流放行**：`allowRetry(fact, nowMs)` —— 同一枚 fact 8s 内不重发、累计最多 12 次
   （对齐 `nori_proxy.js` 的 `BEAT_TRIES = {cooldown: 8000, cap: 12}`）。

命中后**先** `fired.add(fact)` **再**返回 `Fired(fact, why)`，由 `SessionRuntime` 去发。

> 注意：因为第 1 条用的是同一份 `fired`，而 `tick` 命中时立刻把它加进去了，
> 所以同一枚 fact 在一次进程生命周期里**只会被 tick 放行一次**；
> 第 4 条的重试窗口实际上到不了（没有把 fact 从 `fired` 里移除的路径）。
> 留着它是为了对齐 JS 的失败重发语义，属于"有闸门兜底所以看不出差别"的冗余，
> 不是 bug —— 但也意味着日志里不会出现"同一 fact 补发 12 次"。

## 执行流程（谁调 `tick`、补发后做什么）

```
SessionRuntime.onFactInLoop(fact)
  └─ if (!inStoryBeats) runStoryBeats()
       ├─ for round in 0..31:                       ← 链式 A→B→C，最多 32 轮（防自环卡死会话线程）
       │    due = storyBeats.tick(factsView(), factAt::get, now)
       │    due 为空 ⇒ break
       │    对每条 due:
       │      injector.inject(fact, "剧情补发 — " + why)      ← 发上游（无通道时 false，但本地照记）
       │      log.info("story: 补发 fact={} {} — {}", …)
       │      onFactInLoop(fact)                              ← 喂回本地：下一轮规则 + 台词引擎
       └─ armStoryTimer()                                     ← 只在"还有没到点的规则"时排一次定时器
```

- `nextDueInMs` 与 `tick` 的差异：它**跳过 `src == null` 的规则**（那些不等时钟），
  只算"src 已到、guard 为真、还没到点"的剩余毫秒，返回 0 表示不必排定时器。
- 定时器：`Mono.delay(min(due + 40, 60_000))`，到点回会话线程重跑 `runStoryBeats()`。
  **空闲时零开销**（不是常驻轮询），也没有 `Thread.sleep`（会冻住整条会话）。
- `-Dnori.story.beats=off` 可整表关闭（排障用）；关掉后第一封邮件/app 开场都不会出现。

## 补发 → 台词：哪些补发 fact 会真的让她开口

台词表（当前 14 个 beat）里 `when` 命中补发 fact 的只有两条：

| 补发 fact | 台词表 beat | 效果 |
|---|---|---|
| `arg.honeypot_access` | `arg_honeypot_access`（delay 0，带 memory） | 补发后**立刻**入队 → 下一帧 `/nori-line` 就能取到 |
| `arg.ending.started` | 无（`s10b_rewake` 等的是 `arg.ending.shown`，不是 `.started`） | 只推进世界状态，不说话 |

其余补发 fact（`mail.help.unlocked`、`corrupt.armed`、`act3.void_open` …）是**世界状态/邮件**，
不会直接产生台词——它们的价值是让客户端解锁下一段内容，再由客户端自己 emit 后续 fact。

这也是本表最容易被误读的地方：**"补发了"不等于"她说话了"**。
要验证补发链路，看日志的 `story: 补发 fact=… 已发上游/上游不可用`；
要验证台词链路，看 `/nori-line`。

## 排障关键字（`logs/` 或控制台）

| 关键字 | 含义 |
|---|---|
| `story: 补发 fact=` | 规则命中并尝试发上游；`上游不可用` = 没有 WS 通道（本地 exe 没连），但本地 facts 已记账 |
| `script: fact=… 命中 N 条 beat，立即入队 M 句` | 台词引擎命中且已入队 |
| `script: fact=… 命中 N 条 beat，等延时/哨兵后再上屏` | 命中了但有 `delayMs` / `after.sentinel`，挂进 `pendingBeats` |
| `script: 哨兵 … 到达 → 放行 beat=…` | `after.sentinel` 放行（G3 的判据） |
| `script: 开机（boot.completed）⇒ 视作新一局` | 台词闸门已重置（保留记忆标记） |
| `script: 开机事实在冷却窗口内` | 300s 内的重复 `boot.completed`，本轮不重开闸门 |
| `script: 切幕 … → …` | `beat.act` 变化触发 `persona.switchAct` |

## 与 `nori_proxy.js#BEATS` 的对应关系

同名 fact、同 delay 的规则两边一一对应；本表相对 JS 版有两处**有意收紧**：

1. `corrupt.armed` 主路 400ms → **120ms**，兜底 12s → **2.5s**（用户报"异象来得太慢"）。
2. `mail.act2_hinge.unlocked` 2802s（作者耗时）→ **2.5s**（用户报"等得太久"）。

其余延迟与判据保持原样，改之前先读 `docs/SCRIPT_AND_TTS.md` §1.5。

## 已知冗余 / 待观察（别顺手"修"）

| 现象 | 判断 | 处理 |
|---|---|---|
| `allowRetry` 的 8s / 12 次窗口实际到不了：`tick` 命中时立刻 `fired.add(fact)`，第 1 条判据用的又正是 `fired`，没有任何路径把 fact 移出 `fired` | 对齐 JS 失败重发语义的**冗余闸门**，不是 bug（有 `facts.has` 兜底时看不出差别） | 保留。日志里不会出现"同一 fact 补发 12 次"，别当成漏发去查 |
| `onFactInLoop` 的 boot 分支只 `script.resetStory()`（清台词闸门），**不清** `SessionRuntime.pendingBeats`；而 public `SessionRuntime.resetStory()` 会清并 log"换局，丢弃 N 条挂起的 beat" | 两处换局语义不一致。后果：上一局挂起的 `after.sentinel` beat（如 `s7_cult` 等 `arg.cult_truth`）可能在新局被放行，说出"上一局的话" | 低危，**先观察**。2026-11-22 的 probe 实测（boot 重开 + 挂起 beat 并存）没有复现；真复现了就把 boot 分支改成调 `resetStory` 的清挂起部分 |

## 实测记录（2026-11-22，`tools/story_probe.py`）

环境：本地 `bootRun`（`NORI_ARCADE_LOCAL=on NORI_ARCADE_AGENT=off`，端口 4292/4293），
台词表 `Cleaned_Space_Current/90_scratch/txt/nori_script_lines.json`（14 beat），
`NORI_PERSONA_DIR=.../01_runtime/persona`。结果 **PASS 17 / FAIL 0 / SKIP 1**（SKIP 是 G5 的
probe 边界：客户端构造不出"回灌旧快照"的下行帧，见下面 G5）。

哪些 fact 真的让她出屏（`/nori-line` 逐条取到原文）：

| fact | beat | 实测上屏 |
|---|---|---|
| `boot.completed` | `s1_desktop`（delay 1200） | 「欢迎回来，我等你好久了。」 |
| `virus.cleared` | `s4_after_d2`（delay 2000） | 「......刚才，发生了什么？我的头，好晕......」 |
| `arg.cult_truth` | `s7_cult`（哨兵放行，delay 0） | 「这是怎么一回事呀？Nori感觉到好多深奥的语言和知识......」 |
| **`arg.honeypot_access`（补发！）** | `arg_honeypot_access` | 「咦？Nori突然感觉能使上劲了。是你做了什么吗？」 |
| `arg.memory.shown` | `s10a_takeover`（delay 800） | 「系统......系统警报......」 |

`arg.honeypot_access` 那一行是全链路的铁证：客户端只发了 5 份 `dirt.*`，
`arg.honeypot_access` 是 `StoryBeats` 自己补发出来的 fact（日志
`story: 补发 fact=arg.honeypot_access 上游不可用 — 5 份材料齐 ⇒ 外源通道打通`），
补发完再喂回 `onFactInLoop`，台词引擎才开口 —— 补发 → 台词这条线是通的。

日志侧同时抓到 5 条补发（本机没有游戏 exe 连 4174，所以都是"上游不可用"，
但本地 facts 照记）：`mail.act2_hinge.unlocked`、`mail.log_field.unlocked`、
`arg.honeypot_access`、`mail.help.unlocked`、`mail.log_encounter.unlocked`。

### G1–G5 结论

| 项 | 判据 | 结论 |
|---|---|---|
| G1 coldopen | `session.ready` → `boot.completed`，`s1_desktop` 1200ms 后开口 | **通过**（probe 实测；单测 `SessionStoryTest#coldOpenSpeaksAfterDelayInOfficialOrder` 钉住"600ms 内不出、1200ms 后出"） |
| G2 一次性 beat | 重开一局后一次性 beat 可重说；`memoryWritten` 不被清 | **通过**。引擎层 `ScriptEngineTest#resetStoryKeepsMemoryMarks` + 运行层 `SessionFactMemoryTest#resetStoryRepeatsLinesNotMemory` + 新增 `SessionStoryTest#bootCompletedResetsOnceBeatsButRespectsCooldown`（冷却 300s 内连发不重开，冷却归零后重开） |
| G3 after.sentinel | `arg.cult_truth` 到之前 `s7_cult` 不出，到了才放行 | **通过**（probe 正反两面 + `SessionStoryTest#sentinelHoldsCultLineUntilTruthArrives`；日志 `script: 哨兵 arg.cult_truth 到达 → 放行 beat=s7_cult`） |
| G4 补发链 | 无 `system.tick` 时《请帮帮我》、`corrupt.armed`、`act3.void_open` 能出 | **通过**。`mail.help.unlocked` 实测补发（日志），`arg.honeypot_access` 补发后还真的说了台词；`act3.void_open` 的链式由 `StoryBeatsTest#chainRespectsOwnDelays` 覆盖 |
| G5 算力只升不降 | 回灌旧快照 `idle.maxCompute` 不跟着降 | **单测通过，probe 测不了**（客户端无法构造那帧）。`SessionStoryTest#maxComputeOnlyRises...`：`variables.idle` 与顶层 `idle` 两种形态都挖、5→2 保持 5、缺字段不清值、负数不写入 |

