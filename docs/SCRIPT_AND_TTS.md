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

## 2 · TTS：先整段、不流式

### 为什么不做流式

用户明确把前端流式关了（Inworld 流式延迟太大），实测 4 次 `/nori-tts` 全是整段 WAV。
所以 `HttpTtsClient` 只做 `POST 8880/tts`，**流式留待需要时再加**。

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

### `tools/nori-admin.bat` —— 重置与归档

细节见 `tools/README.md`。这里只记**为什么先做成脚本而不是页面按钮**：

`/reset`、`/act`、`/reload` 是人格服务现成的端点，但「归档」「只清 fact」「清台词闸门」
在我们的 Java 后端上**还没有对应端点**。做成显式脚本的好处是：每个动作一条命令、
敲的时候看得见、脚本自己做备份与校验、不依赖后端是否在跑。
等后端补上 `POST /api/admin/...` 之后，页面再挂按钮，脚本留着当兜底。
