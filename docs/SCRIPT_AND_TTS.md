# 剧情钩子 / TTS / 运维

本文记录三块**不在四个卡带里**的链路：剧情台词、语音合成、管理端。
每一条都写清"依据是什么"，因为这几块最容易凭印象改。

---

## 1 · 剧情钩子：`fact → beat → 上屏`

### 数据流

```
客户端上报  ──▶ 上行帧旁路观察
             dispatch{cmd:{type:"client.emitFact", factId:"boot.completed"}}
                                 │
                                 ▼
                    SessionRuntime.onFactInLoop(fact)
                     ├─ lifecycle.observeFact(fact)          （petGate 用）
                     ├─ boot.completed ⇒ script.resetStory() （新一局，见下）
                     ├─ releaseSentinels(fact)               （放走等这枚 fact 的 beat）
                     └─ script.onFact(fact)
                          ├─ 无 delay / 无 sentinel ⇒ 立即 deliver
                          └─ 有 delay 或 sentinel   ⇒ hold 起来等
                                                      │
                                                      ▼
                                          deliver(fire)
                                           ├─ ensureAct(beat.act)   ← 先切幕
                                           ├─ 台词逐句 enqueueLine  ← 再上屏
                                           └─ 记忆旁路写 /nori-scriptline
```

**fact 的唯一来源是上行 `client.emitFact`**（对齐 `nori_proxy.js`）。
`boot.completed` / `system.repaired` / `virus.cleared` / `touch.*` 都在这一条路上。

> ⚠ 这里曾经只有一句注释、没有调用：四枚超限手势把 fact 注入上游了，台词表里也写着词，
> 但**从来没有出过声**。现在手势 fact 也会进同一个入口（`onFactInLoop`，
> 注意不能再套一层 `onFact`——那会从 loop 里调 loop，自己等自己）。

### coldopen 初始状态

- 冷开场**没有专门的"初始状态对象"**：它就是台词表里 `s1_desktop`
  （`act=1`，`when:["boot.completed"]`，`delayMs:1200`，一句「欢迎回来，我等你好久了。」）。
- `petGate()` 的 `coldopen` 分支判的是 `session.ready` 已到、`boot.completed` 未到
  ⇒ 过场没播完时摸头会被拦（`{ok:true, fired:false, blocked:"coldopen"}`）。
- 所以"把 coldopen 摆正"= 让这两枚 fact 按官方顺序到达 + 台词表能被读到。
  读台词表的路径在 `script.linesFile`（默认在仓库外，指向 `nori_script_lines.json`）。

### 「开机 = 新的一局」

JS 侧的用户实测：重玩到 `virus.cleared` 时 `s4_after_d2` 不响——因为它是一次性 beat，
`done` 里还留着上一次的时间戳。

**现在的语义**（对齐 JS，但用配置而不是环境变量）：

| 项 | 行为 |
|---|---|
| `script.resetOnNewRun` | `boot.completed` 到达 ⇒ 清一次性闸门 + 轮换游标，**保留"记忆已写"标记** |
| `script.runResetCooldownMs` | 冷却窗口（默认 300000）。页面重连会连发几条 `boot.completed`，没冷却会把冷开场连说两三遍 |

**为什么记忆标记要保留**：台词是"播放记录"，记忆是"知识"。
重开一局时台词该重说（玩家想再听一遍），但"她已经知道这件事"不该被重复写进长期记忆。
`ScriptEngine.resetStory()` 只清 `done` / `rotation`，不动 `memoryWritten` —— 这条别改。

### 邮件等待 = `after.sentinel`

台词表里某些 beat 带 `after.sentinel`（例：`s7_cult` 等 `arg.cult_truth`）。
语义是"**等某件事发生再说下一句**"：不等的话，她会在还没读到真相时先说
"好多深奥的语言和知识"，前后自相矛盾。

实现：命中的 beat 挂进 `pendingBeats`，每次 fact 到达时扫一遍"有没有人在等它"，
有就放行。"邮件解锁"本身也是一枚 fact，所以邮件等待走的是同一条路。

### 延迟用定时器，但不是常驻轮询

`delayMs` 用 `Mono.delay(250ms)` 排一拍；**只在有挂起项时才排下一拍**，清空了就自然停。
不用 `Thread.sleep`：这一层在会话线程上，睡一下就冻住整条会话（台词、音频都停）。

---

## 1.5 · 剧情钩子的另一半：替服务端补发 fact（`story.StoryBeats`）

### 两个"剧情钩子"不是一回事

| 谁 | 干什么 |
|---|---|
| `script.ScriptEngine` | fact 到了 ⇒ **说台词** |
| `story.StoryBeats` | fact A 到了 ⇒ **补发 fact B**（B 是服务端本该发的） |

两者由 `SessionRuntime` 串起来：补发出来的 fact **也会被喂进台词引擎**，
所以"代理补齐的事实"同样能让她开口。

### 为什么必须补

官方服务器用 `system.tick` 按剧情推进事实，**本地 exe 没有这个节拍**。缺了这一步：

- 第一封求助邮件《请帮帮我》永不解锁（`mail.help.unlocked` 没人发）；
- 黑化过场永不触发（`corrupt.armed` 没人发）；
- act3 的虚空态永不开（`act3.void_open` 没人发）⇒ BGM 也不会切。

### 三条判据（缺一不可）

1. 这枚 fact **还没出现过**（`fired` + 本地 facts 双闸）；
2. `guard.ok()` 为真 —— 前置条件，例如"三份 corrupt 文档都读过了"、
   "5 份外源材料都齐了"；
3. 带 `src` 时，距 `src` 入库已过 `delayMs`。

**延迟不是随手加的**：每条的毫秒数在代码注释里都写了出处
（例如《你还好吗？》官方是 +2802s，那是作者耗时，用户报过"等太久"⇒ 改成 2.5s）。

### 为什么是"循环"而不是"递归"

表里存在 A→B→C 的链（`act3.void_open` → 威胁邮件/范式揭晓）。递归会一层层加深、
边界看不清；这里最多走 32 轮，即使表写成自环也只转 32 圈。

### 补发出去的 fact 要**喂回本地**

只发上游是不够的：本地 facts 里没有它，下一条规则就看不到它，
台词引擎也不会为它说话。所以 `runStoryBeats()` 每发一条就调一次 `onFactInLoop`。

### 算力上限从哪来

`mail.help.unlocked` 的判据是 `compute.initialized || idle.maxCompute ≥ 1`。
后者藏在世界状态帧里（`variables.idle.maxCompute` 或顶层 `idle.maxCompute`），
由 `SessionRuntime.noteWorldVars` 顺手挖出来，**只升不降**
（官方这个值只增；降下去通常是回灌了旧快照，跟着降会让"算力够不够"来回翻）。

---

## 2 · TTS：Java 直连 Inworld（2026-11-15 起）

> 详细设计与回退开关见 **`docs/TTS_JAVA_DIRECT.md`**。这里只留与台词队列相关的那半。

- 内部台词走 `TtsClient`（默认 `InworldTtsClient`）：直接请求 **PCM@32k**，
  跳过 WAV 解码与 48k→32k 重采样。
- `/nori-tts`（前端 shim）：默认返回 WAV@48k；`?stream=1` 返回裸 PCM@32k。
- 旧的 `8880 Python 桥` 与 `tts.provider=http` 回退已于 2026-12-25 退役：相关配置字段删除，旧配置残留会被忽略，TTS 只有 Java 直连 Inworld 一条路。
- 并发闸门只有一道（`tts.parallel`，默认 **2**，等价替换旧 min(3, 2)）。

### 入队即预取，取出即推帧

```
enqueueLine(line)           ← 台词入队那一刻就开始合成
  └─ tts.synthesize32k() → ttsPrefetch[qid#qpart] = Future<short[]>

/nori-line 取走台词
  └─ speakLines(lines)
       for each line（串行）:
         Future 拿 PCM（没有就现合成）→ framer.sentence(qpart, gapMs=300) → sink.send
```

**为什么要预取**：整段合成实测 p50 2.3s / 最长 3.7s，而客户端约每 706ms 取一次台词。
等它取走才开始合成，观感就是"字已经上屏了，声音两秒后才出来"。

**为什么必须串行**：媒体帧的 `seq` 要单调、`chunkId` 要在一次回复内累计，
而客户端按 `blockId`（= `qpart`）对齐"这句话说到哪了"。并发推会把两样都打乱
（听着像卡带，其实是两路交错——最难查的一类音频故障）。

**缓存清理**：`/nori-spoken` 回报时删该条；换局、`softReset`、超过 64 条都清空。
不清就会只增不减（回报丢了的时候尤其）。

**开关**：`-Dnori.tts.auto=off` 只关"推音频帧"，台词照常入队上屏——排障时要能分开看。

---

## 3 · 管理端

### `/admin`（4184）

只读面板：上游健康、驱动与节奏（`nori.*` 系统属性）、存档、生效配置、**Nori 现状**、运维命令表。

### `/api/admin/peek` —— `nori_peek.bat` 的网页版

回答一个问题：**她现在是谁、此刻记得什么、每轮大概要塞多少字给她。**

| 数据 | 来源 |
|---|---|
| turns / act / mood / trust / intimacy / … / card / memories / facts / working | `25503/state`（权威，就是跑着的那份内存） |
| `stdFile` / `notesLen` | `25503/health` |
| 在读哪份人格、常驻 CONTRACT、标准记忆字数 | 人格目录里的文件（需要 `paths.personaDir`） |

**为什么要读日志才知道"在读哪份人格"**：人格有好几个候选文件，只有 `nori_llm.log` 里
最后一条 `persona loaded …` 知道现在跑的是哪一份。猜错会显示一份她其实没在用的提示词，
比不显示更糟。

**为什么 `/state` 要裁剪**：`links` 实测 732 条，整份 JSON 几百 KB，
而面板真正要看的是"记忆卡 / 事实 / 当前上下文"。所以 `links` 只给条数、
`working` 只给最近 10 条、`memories`/`facts` 各给 40 条并另附总数。

**`paths.personaDir` 默认是空的**：代码里不写死任何人的绝对路径。留空时面板只显示线上状态，
并给一句"未配置"的说明——不假装读过文件。

### 运维动作 —— 重置与归档

后端实现是 `/api/admin/ops/<action>`（`AdminOpsController.java`，管理页按钮用它），动作名：
`archive` / `reset-memory` / `reset-facts` / `reset-coldopen` / `reset-scriptstate`。
node 时代的 `tools/nori-admin.bat` 已归档到 `backups/node-era-cleanup-20261225/`（2026-12-25），不再维护。

**为什么每个动作都要 `confirm=YES`**：前端会弹确认框，但**后端也要挡一道** ——
直接 curl 打到这个端点的人同样该被拦。这不是安全机制，是"你真的知道自己在干什么"的刹车。

**为什么后端版不删台词 sqlite**：`resetStory()` 走内存 + store 落地，既不用停后端也不删文件。

**写文件的纪律**（用户铁律，四个动作全都遵守）：
先备份到 `_bak/<时间戳>/` → 读旧内容进内存 → 算新内容 → 写 `.tmp` → 校验 → 原子替换。
校验不过就**保留原文件**（`reset-facts` 会断言"记忆条数没变少、facts 确实空了"）。
直接 `Files.write(原路径)` 会当场截断，一旦后面抛异常文件就成 0 字节 —— 这个项目真实发生过两次。

