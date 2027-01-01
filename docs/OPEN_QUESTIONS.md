# 疑点清单（Open Questions）

> 规则：**这里只放"还没被证据钉死"的判断**。每条都要有位置、现象、初步判断、以及"怎么才能定论"。
> 一旦有实测/文档定论，就移到 `ARCHITECTURE.md` 或项目记忆里，并从本表删除，避免它变成传说。
>
> 最后更新：2026-10-31 03:0x ｜ 悬而未决：13 条

| # | 位置 | 一句话 | 严重度 |
|---|---|---|---|
| Q1 | tts / speech | 整段 TTS 耗时 1.2–3.7s，但 WS 首帧 275ms，对不上 | 中 |
| Q2 | script / lifecycle | beat 状态并发写可能丢 `done` | **高** |
| Q3 | speech | `/nori-line` 破坏性队列在多线程下可能丢行/重取 | **高** |
| Q4 | speech | 9s 兜底与 `/nori-spoken` 回报的竞态 | **高** |
| Q5 | tts / gateway | 并发合成时 `seq` 与发送顺序可能不一致 | **高** |
| Q6 | gateway | 二进制帧零拷贝的 buffer 寿命（use-after-free） | **高** |
| Q7 | gateway/media | `open_media` 的 grant 校验被忽略 | 中 |
| Q8 | lifecycle | `pong.now` 的数值语义未验证 | 低 |
| Q9 | lifecycle | `world_joined.facts` 不能本地补，否则冷开场不播 | **高** |
| Q10 | gateway | `outboundFix` 改写策略若不照抄，reveal 与配音错位 | 中 |
| Q11 | contract | `/nori-world-gen` 实测 GET，文档写 POST | 低 |
| Q12 | gateway | `nori.ai.config` 是我们自研消息，不在上游协议里 | 中 |
| Q13 | app/config | 环境变量 `SERVER_*` 会污染 Boot 属性 | 中 |
| Q14 | gateway/media | 新连接顶掉旧音频出口，多开窗口会互相踢 | 中 |
| Q15 | gateway/tts | 若上游也发媒体帧，会与我们生成的 seq 冲突 | 中 |
| Q16 | script | 台词表路径相对 cwd，换个工作目录就静默空表 | 中 |
| Q17 | chat | `/v1/models` 未实现（会 404，旧栈是转发人格服务） | 低 |
| Q18 | chat | `stream:true` 命中时回的是整段 JSON，客户端行为未验 | 中 |
| Q19 | persona | 记忆写入是 fire-and-forget，停机时可能丢在途请求 | 低 |
| Q20 | save | 存档里的 `bundle` 现在是 `unknown`（没做启动探测） | 低 |
| Q21 | save | ~~存档只存不读~~ → 已补 `restoreFrom`（结案） | — |
| Q22 | cartridge | `gesture.*` 只在点开游戏时发一次，重开同一游戏是否重发未验 | 中 |
| Q23 | cartridge | `runtimes.state` 字段语义未知，未使用 | 低 |
| Q24 | cartridge | 多开窗口时 cartridgeId 会互相覆盖（单会话假设） | 低 |
| Q25 | cartridge | `boot.completed` 与 `cartridge_unmounted` 的先后顺序未验 | 中 |

---

## Q1 · 整段 TTS 耗时与首帧延迟对不上

- **位置**：`tts` 客户端 ↔ `speech` 帧推送
- **现象**：golden 第二轮 `/nori-tts` 四次耗时 1.22/1.27/2.35/3.70s（整段 WAV@48k）；同一时段的 WS 二进制帧，
  「最近一条 s2c 文本 → 首个二进制帧」只有 275ms（p90 442ms）。
- **初步判断**：这两组帧**不是**那四次 TTS 的产物。可能是：① 前端对同一句有本地缓存/重放；
  ② 帧来自另一条链路（游戏音效/manifold）；③ 录制时 `/nori-tts` 与 `streamSpeech` 不是一一对应。
- **怎么定论**：一次「只聊天、不开任何游戏」的定向录制，把 `/nori-tts` 次数与 block 数对账；
  或在 `SpeechFramer` 上加 first-frame 时间戳，与 `/nori-tts` 的 `tookMs` 直接相减。

## Q2 · beat 状态并发写

- **位置**：`script`（beat 完成标记）+ `lifecycle`（换局 `resetStory`）
- **现象**：旧栈是 Node 单事件循环，`done[id]=ts` 与 `resetStory()` 天然串行。Java 侧若帧转发线程与
  HTTP 线程各自写状态，会丢标记或把刚清空的表又写回一条。
- **初步判断**：这是**架构级**风险，不是某行代码的 bug。换局与 beat 写入必须落在同一个串行上下文。
- **处理**：所有状态变更投递到 `runtime.SessionLoop`（每会话单线程）；状态对象只在该线程内可变，
  对外只暴露不可变快照。

## Q3 · 破坏性队列的并发读取

- **位置**：`speech` 的 `/nori-line`
- **现象**：实测客户端 **706ms 轮询**（693/754 次），语义是「取走即清空」。若两个请求并发进入，
  典型的错误实现会「同一行返回两次」或「取走后写回时覆盖新行」。
- **初步判断**：读操作必须是**原子出队**（drain），不能「读 → 处理 → 清空」三步分离。
- **处理**：在 `SessionLoop` 内做 `drain()`，返回不可变列表；HTTP 线程只投递任务并等结果。

## Q4 · 9s 兜底与播放回报的竞态

- **位置**：`speech` 队列推进
- **现象**：`/nori-spoken` 可能晚于 9s 兜底计时器到达。若两者都推进队列，会「跳一句」或「同一句播两遍」。
- **初步判断**：需要 `epoch`（或 generation）号：兜底推进时递增 epoch，迟到的回报用旧 epoch 直接丢弃。
- **处理**：`SpeechQueue` 内置 epoch；推进动作幂等（用 `(qid, epoch)` 判定是否已消费）。

## Q5 · 并发合成时 seq 与发送顺序

- **位置**：`tts`（合成）↔ `gateway`（发送）
- **现象**：旧栈单队列串行，`seq` 递增与 `client.send()` 是同一线程，天然有序。
  Java 侧若并发合成（`NORI_TTS_PARALLEL=3`），两个线程各自 `seq++` 再各自 send，
  **发送顺序可能与 seq 顺序相反** —— 客户端按 seq 组装会拼错音频。
- **初步判断**：合成可并发，**发送必须串行**。
- **处理**：`SpeechFramer` 的 `seq` 用 `AtomicInteger` 分配（保证唯一且单调），
  但 `send` 一律回到 `SessionLoop` 执行，按分配顺序入队。

## Q6 · 二进制帧零拷贝的 buffer 寿命

- **位置**：`gateway` 的 WS 转发
- **现象**：Netty 的 `ByteBuf` 在 handler 返回后可能被回收。若把 upstream 的 buffer 直接交给
  另一个连接异步写而不 `retain()`，会出现「偶尔静音/花屏」这类不可复现故障。
- **初步判断**：零拷贝的前提是**引用计数管对**，不是「不复制」。
- **处理**：转发路径统一 `retain()` + 写出失败时 `release()`；用 `EmbeddedChannel` 写单测覆盖。

## Q7 · `open_media` 的 grant 校验

- **位置**：`gateway` media 通道
- **现象**：上游要求 media 连接建连后先发 `{"type":"open_media","grant":"<mediaGrant>"}`（[U]）。
  grant 来自 `world_joined.session.mediaGrant`。我们若照收不校验，可能出现「一个 grant 多处复用」。
- **初步判断**：本地单用户场景危害有限，但**校验缺失会让协议行为与上游分叉**。
- **处理**：world_joined 时缓存 grant（绑 sessionId），open_media 时比对，不匹配直接关闭并记 WARN。

## Q8 · `pong.now` 的数值语义

- **位置**：`lifecycle` 心跳
- **现象**：文档只说 `now` 是「可选整数」，没说单位（ms/s）和基准。
- **初步判断**：客户端只做存活判断，不校验单位；但既然 `.strict()`，字段名错就丢包。
- **处理**：先**原样回上游的 `now`**（如果有），没有就省略该字段，不自造。

## Q9 · `world_joined.facts` 不能本地补

- **位置**：`gateway` / `lifecycle`
- **现象**：`Nori.Web.exe` 原版把 41 个 fact 烘进常量池（含 `boot.completed`），导致冷开场永不触发；
  我们用 `noai` 版把它阉掉。若 Java 侧组装 `world_joined` 时"好心"补 facts，
  冷开场哨兵会重新出现 → **冷开场再次不播**，而且极难查（表现为"直接落桌面"）。
- **初步判断**：facts 必须**透传 exe 的值**（实测 facts=0）。
- **处理**：`world_joined` 只做透传；若必须改，先写一条 CRTL 日志说明改了哪些 fact。

## Q10 · `outboundFix` 的改写策略

- **位置**：`gateway` → `speech`
- **现象**：旧栈对 `ingestBlock` 的 agent 文本做清洗/分句/reveal，分句口径必须与官方 reveal 一致（`bubblesFor`）。
  Java 侧若自己改一套分句，配音与气泡会**错位一个块**，且只在长句上暴露。
- **初步判断**：先**原样透传**，不改写；等影子对比确认必须改写时，再逐条移植。
- **处理**：`gateway` 第一版不做任何文本改写，只记录「本可改写」的样本供后续对比。

## Q11 · `/nori-world-gen` 的方法

- **位置**：`contract` / `gateway`
- **现象**：golden 实测 **GET**（2 次 200），HANDOFF §2.2 写 POST；`/nori-debug` 实测 **POST**（204），文档写 GET。
- **初步判断**：文档表记反了，或新旧版本都支持两种方法。
- **处理**：两种方法都注册，日志里记录实际用法；以实测为准写入契约。

## Q12 · `nori.ai.config` 不在上游协议里

- **位置**：`gateway` 白名单
- **现象**：golden 里出现 `c2s nori.ai.config` / `s2c nori.ai.config.result`（786.8s），
  但 [U] 的 10 条客户端消息里没有它 —— 是我们自研 shim 加的。
- **初步判断**：如果我们按"未知类型丢弃"处理，AI 设置面板会失灵。
- **处理**：`ArcadeProtocol` 增加一个"已知的本地扩展"集合，白名单放行、不参与上游语义。

## Q13 · `SERVER_*` 环境变量污染 Boot 属性

- **位置**：`app` / `config`
- **现象**：本机存在 `SERVER__PORT=8942`（宿主注入），Spring 松弛绑定把它认成 `server.port`，
  优先级高于默认属性 → 「配置写 4183 实际起 8942」。已用命令行参数压住。
- **初步判断**：同类污染还可能出现在 `SERVER_SERVLET_*`、`SPRING_*` 上。
- **处理**：启动时打印**生效端口**与来源；配置层加一条"检测到 `SERVER_*` 与配置冲突则 WARN"。

---

## 已结案（从上面移下来，留档）

| 原疑点 | 结论 | 依据 |
|---|---|---|
| 反代响应体丢失 / 请求不返回 | 两个独立原因：① 响应侧删了 `Content-Length` 又没给 chunked → 消息无边 界，Spring 吞掉 body；② `exchangeToMono` + `ServerResponse.body(fromDataBuffers)` 互相等（要 15s 超时才断）。改用 `WebFilter` + `response.writeWith(flux)` 后 5 条集成测试全过 | `HttpProxyTest`、`HttpReverseProxy` 类注释 |
| record 带 `byte[]` 的相等性 | record 默认对数组做引用比较，两段内容相同的 PCM 判不等 → 去重/对拍会静默出错。`ArcadeFrame` 已显式覆写 `equals/hashCode` | `ArcadeFrameTest.roundTrip` |
| Boot 4 没有 `WebClient.Builder` bean | 自动配置被拆成独立 starter，当前依赖组合下不存在 → 启动即 `UnsatisfiedDependency`。改为 `WebClient.builder().build()` | 启动测试 |
| log4j `PatternLayout.Builder.setPattern` | Boot 4 管的 log4j 2.25.5 只有 `withPattern`（已弃用但可用） | 编译错误 |
| `Mono.fromFuture(null)` | 会变成**空完成**而不是发出 null；`petGate()` 用 null 表示放行，导致 200 无 body。用 `Optional` 承载 | `NoriEndpointsTest` |
| reactor-netty `headers()` 回调 | 给的是 **Netty** 的 `HttpHeaders`，不是 Spring 的；多值头要 `set(name, values)` | 编译错误 |
| Spring 7 无 `HandshakeHandler` | 服务端不再"回选"子协议；浏览器容忍，Netty 客户端不容忍（JDK 客户端可以） | `ArcadeWebSocketProxyTest` |

## Q14 · 媒体出口只允许一个，新连接会顶掉旧连接

- **位置**：`gateway.MediaHub#register`
- **现象**：同一时刻只保留最近注册的 media 连接，旧连接被"顶掉"（不主动关闭，只是不再推帧）。
- **初步判断**：单用户单窗口场景下这是**对的**——两路同时推帧会让客户端收到交错的 seq，
  听起来像卡带，其实两路混在一起。但如果前端因为重连短暂开了两条，后开的会把能用的那条顶掉。
- **怎么定论**：录一次「刷新页面」的完整会话，看 media 连接数与帧是否连贯。

## Q15 · 上游若也发媒体帧，seq 会冲突

- **位置**：`gateway.ArcadeWebSocketProxy`（转发上游帧）↔ `SessionRuntime#speak`（生成帧）
- **现象**：我们生成的帧 seq 由 `SpeechFramer` 从 0 起；上游若也推二进制帧，它带的是**上游自己的 seq**，
  两路混进同一个媒体连接，客户端按 seq 排序就会乱。
- **初步判断**：golden 三轮里上游一个二进制帧都没发过（103 帧全是我们代理组装的），
  所以当前实现是对的；但这是**实测的空白区**，不能当成契约保证。
- **怎么定论**：在 media 通道上统计"上游 s2c 二进制帧"的数量；若长期为 0，就在代码里显式丢弃并记一次 WARN。

## Q16 · 台词表路径依赖工作目录

- **位置**：`app.SessionConfig#scriptTable`，配置项 `script.linesFile`
- **现象**：默认值是相对路径 `nori_script_lines.json`。从项目根跑能找到，从别处跑（IDEA 的工作目录设置不对）
  就变成空表——**只打一条 WARN**，表现是"她不主动说话"。
- **初步判断**：不阻断启动是对的（台词是内容，改坏了不该起不来），但"静默变空表"太难查。
- **怎么定论/怎么改**：启动时把**解析后的绝对路径**打出来（已做）；后续考虑在 `/nori-lifestat` 里暴露
  `script.beats` 数量，让"空表"一眼可见。

## Q17 · `/v1/models` 还没实现

- **位置**：`gateway.HttpReverseProxy#isOwnEndpoint` 把 `/v1/*` 全划成自有，但只有
  `/v1/chat/completions` 有控制器 ⇒ `/v1/models` 现在会 404。
- **初步判断**：旧栈把它转发给 25503；前端设置面板可能用它列模型。
- **怎么定论**：录一次「打开 AI 设置面板」的会话，看有没有发 `/v1/models`；有就补转发。

## Q18 · `stream:true` 命中固定台词时的客户端行为

- **位置**：`chat.NoriChatController#writeFixedReply`
- **现象**：命中时不管 `stream` 取值，都返回**整段 JSON**（与旧栈 `sendFixed` 一致）。
- **初步判断**：旧栈就是这么干的，且线上可用 ⇒ 客户端应能处理。但如果客户端只按 SSE 解析，
  这条会静默失败（表现为"她没回复"）。
- **怎么定论**：抓一次 `stream:true` 且命中的真实请求，看客户端是否上屏。
  若不行，就按 SSE 格式逐块吐（每条 `data: {...}\n\n`，末尾 `data: [DONE]`）。

## Q19 · 记忆写入是旁路，停机时会丢在途请求

- **位置**：`app.SessionRuntime#onFact` 末尾的 `persona.writeScriptLine(...).subscribe()`
- **现象**：写入是 fire-and-forget（不 join）。JVM 立刻退出时，在途的那一次可能没发出去。
- **初步判断**：这是刻意的取舍——记忆写入卡住不能拖住台词上屏。代价是极端情况下少一张卡，
  而少一张卡比"摸头没反应"轻得多。
- **怎么定论/怎么改**：优雅停机时（`@PreDestroy`）flush 一次在途写入；先观察是否真的丢过。

## Q20 · 存档的 `bundle` 字段暂时是 `unknown`

- **位置**：`save.SaveController`（2026-12-25：旧槽位接口已删除；本条只讨论 `SaveGame.bundle` 字段，归属待确认）
- **现象**：前端打包产物指纹（`NormalApp-*.js` 的 md5 前 10 位）没在启动时探测，所以写 `unknown`。
- **初步判断**：不做启动探测是**刻意的**——不能让"能起服务"依赖上游可用。
  但也别把上游 URL 塞进这个字段（第一版我就这么写错了，语义混了比空着糟）。
- **怎么定论/怎么改**：首次成功代理到上游时，异步读一次 `/asset-manifest.json` 或 `NormalApp-*.js` 算 md5，
  缓存起来；存档时再取。

## Q21 · 有存档，还没有读档

- **位置**：`save` 模块（2026-12-25：读档已由 `SessionRuntime.openWorld` / `restoreFrom` 接管；旧 `/api/admin/saves` 接口已删除）
- **现象**：`POST /api/admin/saves/{slot}` 能存，`GET` 能读回结构，但**没有任何路径把存档恢复进会话**。
- **初步判断**：恢复要动三块（lifecycle 的 facts/phase、script 的闸门、speech 的队列），
  顺序错了会互相覆盖。这属于"半步做完"，必须显式记下来，别让人以为已经闭环。
- **怎么定论/怎么改**：`SessionRuntime.restoreFrom(SaveGame)`，在会话线程里按
  `script → lifecycle → speech` 的顺序恢复，并立刻落盘一次。

## 卡带相关（详见 docs/CARTRIDGE.md §7）

### Q22 · `gesture.*` 是否只在"点开游戏"时发一次 —— ✅ 已结案（原假设**被推翻**）

- **位置**：前端 `NormalApp` 的 QfrDock（`public/assets/NormalApp-*.js`）
- **原假设（错）**：前端点开游戏 → `emitFact('gesture.<id>')` → WS 上行 → 我们 `observeFact`。
- **实测证据**（录制 `golden/20261031-035029`，Chrome 驱动真机）：
  1. `dispatch{cmd:{type:"startGame"}}` 返回的 `runtime_transition.patches` **只有 `/gameState` 和 `/settings`**，
     **没有 `/facts`** —— 客户端在开一局时根本不写任何 fact。
  2. 全 bundle 里 `gesture.*` 只出现 2 处，**全是只读**：
     - `NormalApp`：`Wtt` 常量 + `Ox(oT, …)` 监听 → 弹 toast
     - `QfrDock`：`gesturesDone: {kind:"countTrue", of:[…4], cap:4, labels:{…}}` 计数器
     **零处写入。**
  3. `cakeduel` 的 `cartridge_mounted.runtimes[0].state` 里**没有 `facts` 字段** —— 游戏卡带不持有 fact。
  4. toast 文案（i18n `os.gestureWarning`）：**「交互模块负载超限」「已复现 {{done}}/{{total}}」**，
     sfx `arg-gesture-warning-toast`，labels 为「国际象棋/森林寻宝/你画我猜/蛋糕对决」。
- **真相**：`gesture.*` 是**我们自己后端注入**的（`NoriOSNew/nori_game.js` → `fireGesture` → `injectFact`），
  注入走 `event{channel:"manifold.dev.jump.request", payload:{facts:[id]}}`，
  由 **manifold.web（ARG）卡带**落库，客户端只负责读出来计数。
- **触发条件（已在 `_t_gesture.js` 固化，共 14 条用例）**：
  | fact | 判据 |
  |---|---|
  | 全部 | **前置门控** `hasFact('qfr.installed')`（玩家先装 QFR-9000），否则一律跳过 |
  | `gesture.chess` | `capture` 事件里**她的车吃我的后**（`by=她`、`from.piece='r'`、`captured.piece='q'`） |
  | `gesture.codenames` | 她**连续 3 次**踩到浆果（`guess{by:'agent',result:'bystander'}` ×3） |
  | `gesture.pictionary` | 她猜出的词**精确等于「水母」**（"水母灯"/"水母伞"都不算） |
  | `gesture.cakeduel` | 狼爵士（`wolfy`）被弃进阻挡堆；另有 `wolfy_taunt` / `game_ended` 兜底 |
  | `arg.gestures_complete` | 四枚集齐后 **1.2s** 再补一发 |
- **对我们代码的影响（重要）**：
  1. `gesture_*` **不能**挂在 `cartridge_mounted` 上（那是"打开游戏"，与判据无关）。
  2. `gesture_*` **不能**做成 repeatable —— 它靠 `hasFact` + `BEAT_TRIES`(≤12 次 / 8s 节流) 约束，语义是**剧情节点**。
  3. **"每玩一局该说一句"要用另一个锚点**：`dispatch{cmd:"startGame"}` 的
     `runtime_transition.events[]` —— chess 是**平铺** `{type:"game_start"}`，
     cakeduel 是**嵌套** `{type:"engine", event:{type:"game_started"}}`。**两种封装并存，必须都认。**
  4. 真正产出 `gesture.*` 的 `NoriOSNew/nori_game.js`（2230 行）**尚未移植** —— 见 Q26。

### Q23 · `runtimes.state` 未使用 —— 已实测出结构（仍不接管）

- **位置**：`world_joined.mountedCartridges[].runtimes[].state`
- **实测结构**（`golden/20261031-035029`）：
  - `chess`：`{settings:{playerSide,difficulty,locale}, gameState:{fen,pgn,turn,phase,status,fullMoveNumber,…}, drawOffer…}`
  - `cakeduel`：`{config:null, game:null, settings:{difficulty,roundsToWin,seed}, tutorial:null, lastError:null}`
  - `manifold.web`：`{facts:{…}, operations:{…}}` ← **唯一带 facts 的卡带**
  - `chat`：`{operations:{…}}`
- **结论**：**游戏卡带不持有 `facts`**，`gesture.*` 只可能落在 manifold.web 的 facts 里。
  我们仍然**不接管** `state`（判据靠 `runtime_transition`，见 Q22），只把它当调试快照。

### Q24 · 多开窗口互相覆盖

- **位置**：`app.SessionConfig`（单会话单例）+ `gateway.MediaHub`（单出口）
- **现象**：第二个窗口会把第一个的 cart / 音频出口顶掉。
- **初步判断**：本地单用户单窗口的既定假设；真要多会话，先从 `SessionRuntime` 拆起。

### Q25 · `boot.completed` 与 `cartridge_unmounted` 的先后

- **位置**：`script.resetStory`（挂 `boot.completed`）↔ `SessionRuntime#observeFrame`（挂 unmount）
- **现象**：退出后立刻开新游戏时，两者可能交错：软清空把新局刚入队的台词也清掉。
- **怎么定论**：录一次"退出 → 立刻开新游戏"，看新的台词有没有被丢掉。

### Q26 · `nori_game.js`（2230 行）尚未移植 —— **最大缺口**

- **位置**：`NoriOSNew/nori_game.js` → Java 侧**没有对应包**
- **现象**：现有 `lifecycle`/`script` 只处理"换局 + 台词"，**完全没有游戏内逻辑**。
  实测 `cakeduel` 开局后上游产出 `chat.agentMessage`「唔...开局啦，Nori 先把牌捏紧一点。」——
  这句**不是 `/nori-line`**（全程 `{"lines":[]}`），而是 **chat 卡带的 `runtime_transition`**。
- **它到底做什么**（`GameSession` 类骨架）：
  | 职责 | 方法 |
  |---|---|
  | 四游戏 AI 决策 | `kickChess()` / `cakeTick()` / `picKick()` / `sdTick()`+`sdGuess()` |
  | 大脑调用 | `BRAIN_URL = http://127.0.0.1:25503/game-turn`（**这就是 25503 的真正用途**） |
  | 台词 | `say()` → `onLine` → `/nori-line`；`onCommentary` 旁白 |
  | 剧情判定 | `checkEvents()` → `fireGesture()` → `injectFact()` |
  | 你画我猜取图 | `strokeAscii()` / `strokePng()`（自己手写 PNG 编码器 `encodePngRgb`） |
  | 事件归一 | `flatEvent(e)` —— 把 chess 的平铺 `{type:"game_start"}` 与 cakeduel 的嵌套 `{type:"engine",event:{…}}` 抹平 |
- **初步判断**：必须移植，但**分层来**：先 `flatEvent` + `checkEvents` + `fireGesture`（剧情判定，纯函数、可离线测），
  再 `BRAIN_URL` 客户端，最后四个游戏的 AI 循环。
- **怎么定论**：`_t_gesture.js` 的 14 条用例可以直接当 Java 单测的验收标准。

### Q27 · 同一条 transition 被广播 N 次（连接数）

- **位置**：`gateway/ArcadeWebSocketProxy` 的上行解析
- **现象**：实测同一时刻有 4 条 WS 连接（`conn 133/744/1374/1379`）。
  一条 `runtime_transition` / `cartridge_mounted` / `cartridge_unmounted` / `visibility_fence_advanced`
  会被上游**复制 N 份**（每连接一份），只有 `*_ack` 发回发起方。
- **风险**：若按消息逐条驱动 `checkEvents`/`fireGesture`/`say`，**会重复 N 次**（同一句话播 3 遍）。
- **初步判断**：必须按 `(worldId, cartridgeId, version)` 去重（同一 version 的 transition 只处理一次）；
  `cartridge_unmounted` 无 version，按 `(worldId, cartridgeId, 时间窗)` 去重。
- **怎么定论**：录制里同一 transition 出现 3 次已复现，加去重后再跑一遍确认只处理 1 次。

### Q28 · 两条平行的"说话"通道

- **位置**：`speech/NoriLineController`（`/nori-line` 轮询）↔ 上游 `chat` 卡带的 `agentMessage`
- **现象**：
  1. `/nori-line` —— 客户端约 706ms（实测 270~350ms 双组交错）**轮询**，全程 `{"lines":[]}`；
  2. `chat.runtime_transition{type:"agent_message", messageId:"msg_7", content:"唔...开局啦…"}`
     —— **上游 LLM 直接产出**，带真实游戏上下文。
- **初步判断**：`agentMessage` 是**上游的能力**，反代只需**透传**（绝不改写）；
  `/nori-line` 是**我们自己**（25503）的通道，用于"我们编排的台词"（`ScriptEngine`）。
  **两者互不替代，也不能互相去重** —— 但要避免同一句同时从两条通道出现（见 Q22 第 3 条：锚点要错开）。
- **怎么定论**：抓一次完整对局，统计两条通道各自的产出条数与时间点是否重叠。

### Q29 · `noai` 版**有** arcade —— 原判断是错的，作废

> ⚠️ **2026-10-31 更正**：以下原结论已被推翻，保留仅为记录教训。

- **原结论（错）**：`Nori.Web.noai.exe` 只是静态服务器、没有 `/api/arcade/web/v1`，
  所以整条链不通。
- **错在哪**：
  1. 用 `curl` 带 `Upgrade` 头去探 WS 端点，**探不出真相**——普通 GET 会落到 HTTP 路由返回 404，
     而真正的握手走的是 upgrade 分支。`/health`、`/arcade/web/v1` 返回 `index.html`
     也只是 SPA 兜底，不代表没有 WS。
  2. 当时**真正的故障是 Q31（我们没回选子协议）**，我却把日志里的
     `AbortedException` 归因给了上游。而 `nori_proxy.js` 那条链同时也在失败，
     是因为我给它的请求同样没有合法 ticket，它对上游失败就 `socket hang up`。
- **事实**：`noai` 是 `Nori.Web.clean.exe` 的改名版——**同一个 build**，
  只是把 `DEFAULT_UNLOCKED_FACTS` 那 41 个常量（`boot.completed` / `session.ready` / `arg.*` / `qfr.*`）
  挖成了 `zzfact00..zzfact40`，好让 ColdOpen 能触发。**arcade 服务完整存在**，
  `proxy.log` 里 `FACT + zzfact00.......` `GAME mount cid=manifold.web` `dispatch_ack` 都是它产的。
- **正确的判别方式**：
  - 看 `NoriOSNew/proxy.log` 有没有 `WS up /api/arcade/web/v1 proto=arcade.v1` 和后续 `FACT +`；
  - 或者直接用浏览器打开 4173，能走 ColdOpen 就说明上游健康。
  - **不要**用 curl 探 WS 端点下结论。
- **另一个坑（用户当场纠正）**：页面上显示的**「连接中断」「四个连接失败」是 ARG 的演出内容**，
  不是故障。本项目是「侵入现实解密」——客户端会**故意**模拟断线/报错来推进叙事。
- **判别原则（用户定，2026-10-31）**：
  > **真故障会留下硬证据（HTTP 404/403/502、白屏、`ERR_CONNECTION_REFUSED`），
  > ARG 叙事只留下精心设计的文案。**

  | 现象 | 倾向 | 怎么定 |
  |---|---|---|
  | 只有风格化文案（「连接中断」「四个连接失败」），布局/美术正常 | **叙事** | 等演完；看后台日志有没有正常帧流 |
  | 带 **HTTP 状态码**的失败、白屏、连接被拒 | **真故障** | 按码查：404=路由/上游缺端点，403=准入(ticket/Origin)，502=上游不可达 |
  | Network 面板有红色请求 + 状态码 | **真故障** | **以状态码为准，不信页面文案** |

  排查顺序固定：**先看 Network 面板的状态码，再看页面文案。**
- **启动方式**：`NoriOSNew/nori_start_all.bat`（用户指定以此脚本为准），
  它启动 `Nori.Web.noai.exe` 到 4174 + `nori_proxy.js` 到 4173。


### Q30 · 主动注入通道 —— 原结论被推翻，改为 `Flux.merge`（待真机确认）

- **位置**：`gateway/ArcadeWebSocketProxy`
- **原结论（错）**：`WebsocketOutbound` 只接受一个出站序列，`Flux.merge` 与二次
  `sendObject().subscribe()` 都会 `AbortedException`。
- **错在哪**：那两次实验是在 **Q31（子协议未回选）** 期间做的。当时**纯透传也一样报**
  `AbortedException` —— 也就是说这个错误跟"怎么拼出站流"根本无关，是浏览器握手即断。
  **教训：依赖本身是坏的时候，对照实验的结论要打问号。**
- **现在的写法**：
  ```java
  Flux<WebSocketFrame> fromBrowser = browser.receive().<WebSocketFrame>handle(...);
  Flux<WebSocketFrame> toUpstream = injected == null
          ? fromBrowser : Flux.merge(fromBrowser, injected.asFlux());
  Mono<Void> up = outbound.sendObject(toUpstream).then();
  ```
  注入侧是一个 `Sinks.many().unicast()`，`tryEmitNext` 进同一条出站流；
  `doFinally` 里 `unregister` + `tryEmitComplete`。
- **仍然成立的那半条**：**确实只能有一个出站序列**。所以必须 merge，不能另开订阅。
- **待确认**：真机上注入一帧后，透传是否仍然正常、帧序有没有被打乱。
  验证方法：装 `qfr.installed` 后打一局象棋，用"她的车吃我的后"，看
  `game: 手势注入 gesture.chess` 是否出现、且同时 `dispatch_ack` 还正常回流。

### Q31 · Spring WebFlux 不回选子协议 ⇒ 浏览器直接断开（已结案）

- **位置**：`gateway/SubProtocolHandshakeService` + `GatewayWebSocketConfig`
- **现象**：从 4183 打开前端，永远停在「正在连接 FUTURUM」；后端日志是
  `AbortedException: Connection has been closed BEFORE send operation`
  ——**看着像上游连不上，实际上游没参与**。
- **判据（3 秒定位）**：
  ```
  node tools/diag_ws.js ws://127.0.0.1:4183/api/arcade/web/v1
  → Server sent no subprotocol
  ```
- **根因**：Spring WebFlux 的 `HandshakeWebSocketService` 不提供选协议钩子，
  默认**不回** `Sec-WebSocket-Protocol` 响应头。浏览器请求了子协议、服务端一个都不选时，
  按 RFC 6455 会**直接判握手失败并关闭连接**。浏览器一断，我们那条 `sendObject`
  就在发送前发现连接没了 —— 于是错误指向了毫不相干的上游。
- **为什么旧栈没这问题**：`nori_proxy.js` 用 `wss.handleUpgrade`，会自动回选。
- **修法**：继承 `HandshakeWebSocketService`，覆盖 `handleRequest`：
  优先回 `arcade.v1`（不在第一个也照样选它），否则退回客户端列表第一个；
  客户端没请求就不发该头。然后在 `GatewayWebSocketConfig` 里
  `new WebSocketHandlerAdapter(new SubProtocolHandshakeService())`。
- **验证**：IDEA 启动后日志出现 `media: 已注册音频出口` 与
  `lifecycle: 离开游戏 cart=chess ⇒ ended`，说明 WS 与帧流都通了。


### Q32 · 帧流驱动：我们是"事后驱动"，不是"扣动作"

- **位置**：`game/driver/GameDriverService` + `ChessDriver` + `GameHeads`
- **与 JS 的根本差别**：
  - `nori_game.js` **扣住**玩家的那一步（先不发上游），等算出她的应对再一起发
    ⇒ 所以它需要 `simCakeduelAfterPlayerAction` 这类"相位推测"。
  - 我们的代理是**纯透传**：玩家的动作早就发给上游了，等上游把新局面广播回来，
    才看到"轮到她" ⇒ 我们**不需要推测相位**（上游已经告诉我们了）。
- **代价**：她的这一步比 JS 版晚一个往返。对回合制游戏可接受。
- **为什么刻意不扣动作**：扣住意味着要接管帧序与 ack，一旦出错就是"玩家点了没反应"——
  那比"她慢半拍"严重得多。
- **两个防呆（都是正确性要求，不是优化）**：
  1. **同一 version 只问一次**：上游按连接数广播多份（Q27），我们也会重连——不去重她会连走三步。
  2. **没有 headVersion 就不发**：`expectedHeadVersion` 不对时上游**静默丢弃**（不报错、不回 ack），
     "她为什么不动"会变成查不出原因的谜。`GameHeads` 从 `runtime_transition.version`
     和 `dispatch_ack.headVersion` 两处记账，且**只升不降**（防广播乱序把 head 拉回去）。
- **dispatch 报文以实测为准**：`{type, actor:"agent", cartridgeId, requestId, expectedHeadVersion, cmd}`
  —— **没有 worldId**（不要多加）。
- **开关**：默认**关闭**，`-Dnori.game.driver=on` 打开。理由：这条链路会替她往上游发命令，
  判断错就是"我们污染了对局"。默认关掉，让它在真机上被显式打开、被观察。
- **报文形状两者不同（容易漏）**：玩家发的 dispatch **不带** `worldId` / `visibilityFenceId`；
  **agent 发的要带**（依据 `nori_game.js#sendAgent`）。我们两个来源各写各的。
- **当前覆盖**：
  | 卡带 | 触发点 | 状态 |
  |---|---|---|
  | `chess` | 下行 transition 里 `/gameState` 的 `turn` | ✅ 已接 |
  | `pictionary` | **上行** `submitStrokeBatch`（玩家画一笔） | ✅ 已接 |
  | `cakeduel` / `codenames` | 下行 transition | ⬜ 待接 |
- **为什么你画我猜要单独走上行**：笔画是玩家的**上行命令**，上游不会为它广播局面，
  等 transition 她永远不会动。所以要给 `browser.receive()` 加旁路观察
  （`SessionRuntime.observeUpstreamFrame`），攒进 `PictionaryBoard` 后**直接**触发一次看图。
  去抖 700ms（玩家还在画时看图，猜出来必然是半成品）。
- **⚠️ 真机未验证**：单测覆盖了开关/去重/报文形状/非法动作，但"打一局象棋看她的子会不会动"
  还没做过。第一次开的时候重点看两件事：
  1. 日志有没有 `game: 轮到她 cart=chess ... head=N`；
  2. 有没有 `game: 已 发出 chess → {type=move...}`，且页面上盘面真的变了。

---

## Q33 · cakeduel 的局面到底走整块还是子路径 patch —— 已按"两种都吃"实现，**待真机确认**

**症状（2026-11-01）**：象棋/寻宝能跑，蛋糕对决**她完全不动**。日志里只有
`game: cakeduel v=N 没有 /gameState —— transition 键=… patches=… events=…`。

**根因（代码可证）**：我们只认 `path == "/gameState"` 或 `endsWith("/gameState")`。
如果上游推的是 `/gameState/phase` 这类**子路径增量**，就一个字段都拿不到 ⇒
快照永远 null ⇒ 判定放弃。而这个分支的日志只写"没有 /gameState"，
看起来像上游没给局面 —— 那正是最难查的一类。

**佐证**：`nori_game.js` 对 patch 的匹配是**正则** `/(gameState)|(^|\/)game(\/|$)/`，
命中后对"值是对象"的情况做 `Object.assign(this.gs, v)` —— 说明它**预期会遇到子路径**。
（它没解析 pointer，合并位置其实是错的；我们按 JSON Pointer 正规做，见 GAME_DRIVERS §0.6。）

**现在的实现**：`GameStatePatcher` 把 patch 应用到缓存快照（整块/子路径/remove 都支持），
`drive()` 只读缓存。

**还需要真机确认的**：
1. 日志里 `game: cakeduel v=N 局面增量 k 条 → [paths]` 打出来的 path 长什么样
   （是 `/gameState` 还是 `/gameState/xxx`）。这条日志就是为这个问题加的；
2. 若出现 `(无底座，跳过)`，说明**先到的就是增量**、整块在后面的帧里 —— 那要改成
   "等下一帧整块"而不是当帧放弃；
3. `(落不下去)` 说明 pointer 形状超出预期（例如带 `~1` 转义或数组 `-` 追加）。

---

## Q34 · 寻宝「她给提示词」：她到底属于哪一侧（A/B）—— **待真机确认**

`CodenamesClueSpec` 取 `key[她这一侧]` 的 `AGENT` 项当"要引他去找的词"
（依据：JS 里用户当面定过「她给不给提示由**我的**剩余宝箱决定」）。

**但"她这一侧"是哪个字母，我们没有真实帧证据**。现在的取值顺序：

1. `gameState.agentSide`（若上游给）
2. `-Dnori.codenames.agentSide=A|B`
3. 默认 `B`（JS 的默认值）

**判据**：真机轮到她给词时看日志
`game: 轮到她给词 cart=codenames side=? 目标 N 个 → [...]`。
如果 `目标` 里列的词和她实际该指的词**对不上**（或直接打
`key 里没有要引他去的词`），就是 side 取反了 —— 加 `-Dnori.codenames.agentSide=另一个` 即可，
不用改代码。

⚠ 不要"看哪个 side 有 AGENT 就用哪个"：两测通常都有 AGENT，那样等于抛硬币，
把怪兽指给他就是整局输。

---

## Q35 · 记忆要不要按账号隔离 —— **2026-12-25 已作废：账户×世界 1:1 重设计改为按账号隔离，见 Q37**

> 2026-12-25 注：用户在新一轮账户重设计中定案「人格状态归账户/世界」「记忆跟账户走」，本条“暂时不隔离”的口径已被取代；下面保留的是当时的决策记录与旧实现约束（25503 没有 import 入口），不再作为现行规则。

用户 2026-11-01 明确："先不动记忆，只动 world 和 fact"。

所以现在的语义是：

- 存档（`data/accounts/<slug>/save.json`）= world + fact + 台词闸门；
- 记忆（`nori_llm_state.json`）= 仍由人格服务（25503）统一持有，**所有账号共用**；
- 换邮箱登录 ⇒ 游戏进度不同，但**还是同一个她**（同样的记忆、同样的关系值）。

**如果以后要隔离**，缺的那一块很具体：25503 没有"导入 state"的入口
（现有只有 `/reset`、`/seed`、`/reload`、`/act`）。可行做法按代价排序：

1. 给 `n_llm.js` 加 `POST /state/import`（收整份 state → 替换 → `save()`）——
   约 8 行，是唯一能做到"切账号即换记忆"又不重启的办法；改的是仓库外那个文件，动手前先备份。
2. 写回 `nori_llm_state.json` + 调 `restart_persona.bat` —— 不动代码，但每次切账号要等 1~2 秒、
   会打断当前对话。
3. 只在存档里带一份记忆快照（能备份/能导出），不实现自动切换 —— 风险最低，功能不完整。

⚠ 无论走哪条，**别在 `nori_llm_state.json` 上做"整份覆盖写"而不备份**：
那份文件是 300KB+ 的记忆本体，写坏了没有第二份。

---

## Q36 · 账户切换会覆盖存档、且不读档 —— **2026-12-05 已实施（方案 A 的登录读档版）**

现象：切换账号后看到的世界不是这个账号的；新账号登录时旧档被覆盖；admin
「账号与存档」页里测试账号和真账号混在一起。

机制（按代码位置）：

1. **登录即覆盖**：`auth/AlephProAuthController.java:114-124`，`setActiveAccount(uuid)`
   之后立刻 `autosaveNow("登录")`。
2. **自动存档写的是当前会话**：`app/SessionRuntime.java:764-800` 取
   `lifecycle.snapshot()`，然后 `store.putSave(activeAccount, game)`；覆盖已有档时
   只留一份 `save.bak.json`（`save/AccountStore.java:347-368`），历史版本要靠手动 backup。
3. **页面加载也会补写**：`AlephProAuthController.java:163-168`，cookie 里的账号与
   `activeAccount` 不同就切换；该账号没档时还补一份（同样写当前世界）。
4. **没有读档的调用方**：`save/AccountSaveController.java:92-115` 的
   `POST /api/saves/load` 是手动端点，`frontend/assets/*.js` 里没有任何 `api/saves`
   调用 —— 所以切账号时不会把该账号的档读回会话。
5. **会话是单例**：`app/SessionConfig.java` 只建一个 `SessionRuntime` bean，
   所有账号共享同一份世界、同一份 fact 与台词状态。

数据现状（2026-12-05）：`data/accounts` 10 个账号，5 个有档；其中 4 个是
`idle / facts=0` 的空档，只有 `siniplise_tst@163.com` 是 `idle.sync / cakeduel`。
`data/_bak/accounts/deleted/` 里有一份 `nori-fan-example-com-20261101_041317`。

admin 页附带坑：

- 归档/删除只动磁盘、不动会话；归档当前账号后，下一次 autosave 会用同一个 uuid
  重建目录（`AccountStore.ensure` 的"原 uuid 重建空目录"分支），看起来像没归档掉。
- 删除只删 `save.json`、记忆不动（这是设计，但页面上三个按钮容易误读）。
- 列表没有"当前在线 / 最近活跃"的区分。

修复方向（均未实施）：

- **A. 登录即读档**：`signIn` 里该账号有档就 `restoreFrom`，没档就重置到初始世界，
  然后再 autosave；登出同样重置为匿名初始态。要顺带重置 `StoryBeats.fired`、
  `knownFacts`、台词闸门——三者都是单例、不随读档重置（否则读档后剧情不重放、
  下一次 `syncFacts` 会 diff 出大量 `factRetracted`）。
- **B. 每账户独立 `SessionRuntime`**：`SessionConfig` 改 Map、WS 绑定账户，真正隔离；
  改动面大，要和 lifecycle / StoryBeats 的单例一起拆。
- **C. 只止血**：登录不再 autosave，保留手动读档与 admin 备份；覆盖源头去掉，
  但"切账号仍共享世界"还在。

判据：A 账号玩到 act2 → 登出 → B 登录 → B 的 `save.json` 的 phase/cartridge
应等于 B 自己的档，而不是 A 的世界。

### 2026-12-05 实施记录

- `app/SessionRuntime.java` 新增 `openWorld(uuid)` / `closeWorld()`：有档读档、没档开新局、
  登出清空当前世界（磁盘存档保留）；`restoreFrom` 抽出 `restoreInLoop`。
- `story/StoryBeats.java` 新增 `reset()`（清 `fired`/`tries`）。
- `arcade/LocalArcadeWebSocket.java` 新增 `resetFacts(Set)`；`gateway/GatewayWebSocketConfig.java`
  在本地 WS 就绪时通过 `SessionRuntime.attachArcadeReset` 挂上。
- `auth/AlephProAuthController.java`：`signIn` 改为 `openWorld` + 无档补档；`getSession`
  发现 cookie 账号变化时 `openWorld`；`signOut` 调 `closeWorld`。
- `admin/AdminAccountController.java`：列表带 `active` 标记。
- 待验证：多账号端到端（A 玩 → 登出 → B 登录 → 再回 A）与全量测试。

### 2026-12-24 结案：5 个测试与 12-06 行为不一致

- 现象：全量 5 failures（`WorldGenControllerTest` 2、`LocalArcadeWebSocketArtifactsTest` 2、`HttpProxyTest` 1）。
- 机制：三处生产行为 12-06 已变（gen 加 `BOOT_GEN`、facts 变更改发 `manifold.artifacts.invalidated`、SPA fallback 返回 200），旧断言没跟上。
- 处置：只改测试（备份同目录 `*.before-fix-tests`），生产代码未动。
- 验证：定向 24 tests 通过；全量 887 tests / 0 failures / 0 errors / 51 skipped。
- 仍未验证：Q36 的多账号端到端（A 玩 → 登出 → B 登录 → 再回 A）。

---

## Q37 · 账户 × 世界 1:1 重设计（2026-12-25，S1–S6 已实现，待端到端验收）

**背景**：旧账户系统半弃用未删，新系统做一半中断；用户定案「账户系统重新设计」，并把账户与人格、世界绑成同一实体。

**用户定案**（question-6 / question-7 卡答）：
- 账户与世界严格 1:1，一个账户只允许一个世界；换世界只能从游戏内设置点「抹除 Nori 的记忆」，清空世界状态、fact、Nori 情绪、印象卡、长期记忆等全部数据。
- 人格状态归账户/世界；系统提示词所有账户共用、按各账户当前世界状态拼装；印象卡和记忆跟账户走。
- worldId 按账户固定（`w-<uuid>`），换账号才变；抹除时 `worldEpoch` +1、worldId 不变。
- 同一进程只允许一个活动账户，其他账户登录被拒绝（409，提示已有账户在使用）；同账号同浏览器多标签复用。
- 未登录只能访问 AlephPro 推销页、静态资源与登录接口；游戏接口要求登录（WS `unauthenticated` error / HTTP 401）。邮箱即登录：已有账户登录，没有则自动注册。

**机制与代码位置**（2026-12-25，全量 886 tests / 0 failures / 51 skipped）：
- 数据布局 `save/AccountStore.java`：`data/accounts/<uuid>/{profile.json(含 worldEpoch), persona/state.json, save.json, save.bak.json, backups/}`；`eraseWorldData(id)` 删 persona/backups/memory/save、epoch+1，保留 profile；旧 `profile.json` 缺 worldEpoch 时按 1（MAPPER 关 `FAIL_ON_NULL_FOR_PRIMITIVES`，否则旧档全读不出，`AccountMigratorTest` 暴露）。
- 人格 `persona/PersonaService.java`：`switchAccount(Path)` 先 drain 合并线程再锁内 `store.rebind + load` 并重建 prompt/consolidator；`unload()` 清内存；启动不再读全局 `nori_llm_state.json`。
- 会话 `app/SessionRuntime.java`：`openWorld` 校验单活动账号（不同 uuid → `IllegalStateException("已有账户在使用…")`）→ 切人格 → 读档/新局；`closeWorld` 先自动存档再 unload+清空；`eraseWorld(reason)` 返回新 worldId；`resetPersona(reason)` 只清人格。生产 `SessionConfig` 给 `SessionRuntime` 的 `scriptStore` 传 null：台词闸门随账号 save.json，不再读写全局 `data/nori-memory.db`。
- 世界代号 `content/WorldGenController.java`：`gen = (t0!=0?t0:mtime) + stampOffset(worldId@epoch)`；未登录 `gen=0`；`arcade/LocalArcadeWebSocket.java` 的 `worldId()` 取当前账户（未登录退回匿名），`open_my_web_world` 未登录回 error `unauthenticated`。
- 登录 `auth/AlephProAuthController.java`：已有别的活动账户时 409 `ACCOUNT_IN_USE`；`get-session` 在被别的活动账户占用时返回 null；`sign-out` 只释放自己；`openWorld` 抛 `IllegalStateException` 也映射 409。
- 抹除 `auth/AccountEraseController.java`（`POST /api/account/erase`，401/409/200/500）、WS `reset_my_web_world`（`web_world_reset_ack` 带新 worldId；未登录 error）、`admin/AdminOpsController` 新增 `erase-world` 且 `reset-memory` 改为重置当前活动账号人格并先归档。
- 文档：`docs/ACCOUNT_REDESIGN.md`（定案/布局/阶段/验收/风险）、`docs/ADMIN_REDESIGN.md`（管理页宝塔式设计）。

**待验证 / 未决**：
- 单进程端到端 6 步尚未真机/起服实测（A 登录玩 → B 登录 409 → A 登出 → B 见空世界 → 回 A 恢复 → A 重置系统）。相关单测：`AccountWorldEraseTest`、`LocalArcadeWebSocketTest.resetWorldWithoutLoginIsRejected`、`WorldGenControllerTest`。
- 管理页重做（G3/A3）尚未实现；`/api/admin/**` 仍无鉴权（见 ADMIN_REDESIGN P0）。
- `AdminOpsController` 的 `reset-coldopen` / `reset-facts` 仍走旧 25503 路径（`/act` 与全局文件改写），未按新账户模型收口。
- 前端“只输邮箱”登录流程未真机确认；`25503` 人格服务在生产已可退场但代码/配置仍在（E9）。
- 旧全局文件 `data/nori-memory.db`、`nori_llm_state.json` 的残留兼容路径需在端到端后复查。



## Q38 · 管理页与运维按账户对齐后的遗留（2026-12-25）

- 现状：`AdminOpsController` 的 archive / reset-facts / reset-coldopen 已改为当前活动账号（persona/state.json + save.json 备份，PersonaService.clearFacts/setAct）；无活动账号拒绝。管理台已浏览器实测。
- 仍有不一致：`AdminPeekController`（`GET /api/admin/peek`）仍从 25503 `/state` 取人格数据，账户人格已落 `data/accounts/<uuid>/persona/state.json`；25503 未起时页面显示离线提示。
- `/api/admin/**` 无独立持久鉴权：未设 `NORI_ADMIN_PASSWORD` 时每次启动生成临时口令（本次为进程内临时值，不写入文档）。
- 管理台 `syncPolling` 仍只在概览轮询健康；顶栏活动账户已加 5s 轮询。


## Q39 · 管理台「Nori 现状」已改读账户人格（2026-12-25，Q38 对应项已关闭）

- `AdminPeekController` 不再访问 25503；读当前活动账号 `accounts/<uuid>/persona/state.json`，未登录或首轮对话前显示空态/说明，不编造数据。
- 浏览器实测通过：账户 state 的 turns/act/persona/记忆/事实/working 与合成 health（model/turns/act/memories/links）均来自文件；管理页指标显示「人格状态 已加载」。
- 修复：`health` 曾被 `trim()` 误裁剪导致 model 丢失、计数为 0。
- 仍未变：`/api/admin/**` 鉴权仍是进程口令（未设 `NORI_ADMIN_PASSWORD` 时启动生成临时口令）；25503 人格服务退场（E9）与账户端到端六步仍未做。


## Q40 · 新前端 Nori.Web 接入后的待确认项（2026-12-25）

- 已替换：`frontend/` ← Nori.Web `public/`；旧目录 `frontend.before-new-web-20261225/`。入口 index 合并本地脚本；新前端的 AI/TTS/UI/wallpaper 设置脚本不加载，避免与「AI 配置不进网页」的约定冲突。
- 待确认 1：新 `nori-runtime-shims.js`（4963B）仍会在 document 捕获阶段把「直接接入」当 guest 提交并 reload；我们的 `nori-alephpro-login.js` 在 window 捕获阶段 `stopImmediatePropagation`，按设计可抢先，但**未经浏览器真机复核**（C1 停用 CDP，由用户测试）。若登录仍回到落地页，先查这一点。
- 待确认 2：新入口脚本从 `frontend/nori-fresh-start.js` 读 `/nori-world-gen`；世界代号按账户生成，未登录为 0 ⇒ 落地页不清浏览器存档，登录后若 gen 不一致会清一次并 reload。需在真机确认不会因清 Cache Storage 造成首屏资源反复重下。
- 待确认 3：旧本地 `nori-prompt-inject.js` / `nori-pet.js` / `nori-freeze-probe.js` 未带入新 `frontend/`（旧入口也未加载）；如后续发现功能依赖再单独补。
- 待做：AI、TTS 等设置按用户要求进管理页面或 `config/nori-backend.json`，目前新前端不再提供网页端配置入口。
- 新前端随包附带 `legal/` 与入口右下 `Nori.Web · 非官方 / Unofficial` 链接；属于新包原样内容，未改。

- 2026-12-25 03:40 用户确认：新前端登录/进入世界实测没问题；`legal/` 页原样保留（版权声明）。Q40 待确认 1、2 关闭，仅保留 Q40 待确认 3（旧本地脚本未带入）与 AI/TTS 管理页接入待做。

- 2026-12-25 03:43 前端来源更正：新前端为 MF-Dust 的 Nori.Web v2.0.0（https://github.com/MF-Dust/Nori.Web），不是另一套前端；R2 已同步（c1 rev3）。

## Q41 · 25503 旁路与剧情全量回放的收尾（2026-12-25）

- 现状：4302 隔离实例重跑 `story_replay.py` + `story_extra.py`，96/96 player fact，补发约 15 条，哨兵 `arg.cult_truth` 放行 `s7_cult`，切幕 1/2/4/7/10/11，facts 123，无 ERROR。
- 残留：25503 不在线时仍有 25503 旁路 WARN（`HttpPersonaClient:82` 切 act、`:66` 写 scriptline、`SessionRuntime:985` 记忆写入，均 ConnectException）；`nori-backend.json` / `start-all.sh` / `HttpPersonaClient` 仍在（WaitingTest E9 未做）。
- 结论：这些 WARN 不影响 Java 侧剧情链路，但属于旧人格服务的残留依赖；E9 退场后应归零。
- 待确认：`NORI_SAVE_DIR=build/test-data` 时账号落在 `<saveDir>/accounts/`；真实 `data/accounts` 未动。后续跑隔离实例请用独立 SAVE_DIR 并检查落盘位置。

## Q42 · E9 退场后 25503 接口与遗留（2026-12-25）

- 已完成：`LocalPersonaClient` 进程内承接切幕 / scriptline / game-note；`HttpPersonaClient` 只在 `nori.persona.client=http` 时装配；`nori-backend.json` `upstreams.persona` 默认空；`tools/start-all.sh` 不再起 25503。4302 回放日志 `ConnectException|127.0.0.1:25503` 计数 0（之前 Q41 的 15 条旁路 WARN 已归零），只剩 TTS 密钥 `INWORLD_API_KEY` 未设置的 WARN（隔离环境预期）。
- 仍存在的历史痕迹（不影响运行，待后续清理）：
  1. `admin/AdminPeekController` 已改读 `data/accounts/<uuid>/persona/state.json`，不再访问 25503（Q39）。
  2. `data/nori-memory.db` 仍由 `SqliteScriptStateStore` 打开（全局诊断文件）；生产 `SessionConfig` 传入 `scriptStore=null`，台词闸门随账户 `save.json`，不再读写该库。
  3. 对话接口默认仍受 `nori.persona.self-chat` 开关影响（`NoriChatController` 转发 25503 的路径仅在显式开启 HTTP 人格客户端时可用）；默认已是进程内自答，但开关语义未收口。
  4. `nori-backend.json` 的 `upstreams.persona` 键保留为空串，作回退用。
- 待验证：用户真机跑完整剧情（回放已过），以及确认 TTS 在设置真实 `INWORLD_API_KEY` 后无相关 WARN。

## Q43 · 2026-12-25 管理页 AI/TTS 配置区（A7）的边界与待验证项

- ⚠ 2026-12-26 已更新：TTS 配置改为嵌套 `tts.inworld{}` / `tts.bailian{}`、`test-tts` 支持多 provider、`POST /api/admin/ai/bailian/voices` 快速克隆，详见 Q52；下列字段名与「test-tts 仅支持 inworld」的描述已过时。
- 已实现：`AdminAiConfigService` / `AdminAiConfigController` 提供 `GET/POST /api/admin/ai`、`POST /api/admin/ai/test-llm`、`POST /api/admin/ai/test-tts`；管理页 `#/ai` 视图；保存深合并写回 `config/nori-backend.json` 并自动备份 `<file>.before-admin-ai-<ts>`；密钥仅显示环境变量名与 `present/source`。
- 生效范围：`llm.baseUrl / llm.model / llm.timeoutMs / secrets.deepseekKeyEnv / tts.inworldBaseUrl / tts.model / tts.voice / tts.language / tts.deliveryMode / tts.speakingRate / tts.temperature / tts.timeoutMs / secrets.inworldKeyEnv` 热生效（13 项）；`tts.provider / tts.parallel / tts.gapMs / tts.prefetch / upstreams.tts / llm.routeEnabled` 重启生效（6 项，接口在 `restartRequired` 返回）。
- 边界：
  1. 密钥值本身不进配置文件（只存环境变量名）；改密钥名或换环境变量后仍需重启进程让新环境变量生效（当前进程拿不到新 env）。
  2. `test-tts` 仅支持 `tts.provider=inworld` 直连；`http` 桥接模式直接返回提示，需先改 provider 并重启。
  3. 保存会把本机 `config/nori-backend.json` 重排为 pretty JSON（值保留，注释/键序不保留；当前文件本就无注释）。
  4. 管理端 POST 静态防误触头 `X-Requested-With: admin`；未登录管理端或来源不对返回 403。
  5. 4183 当前由 IDEA 运行，管理口令为启动时临时生成（写入日志 `临时管理口令：…`），重启即变；要固定请设 `NORI_ADMIN_PASSWORD`。
- 待验证（用户真机）：浏览器里 `#/ai` 的读取 / 保存 / 测试连接 / 试听四条链路，以及被环境变量覆盖字段的黄色提示是否与实际一致（本次只做了 curl 接口验证 + 页面静态检查 + 单测，未用 CDP）。
- 清理记录：临时账号 `a7-verify-20261225@example.com`（uuid `7d1f10f0bd884f3cb5732f3f12a707cb`）与 `a5-verify` / `probe-login` 的 manifest 条目已移入 `~/.dsh/omni/trash/a7-verify-20261225/`；`data/manifest.json` 现有 dev1–dev4 四条。



## Q44 · 2026-12-25 G7/G8/G9 修复与遗留

- G7 健康项与空黄条：`AdminConfigController` 已替换为 LLM API 实测 / TTS API 实测 / 人格（进程内）/ Java 运行时兼容；`admin.html` 补 `.hidden` 规则修复空黄条。`HealthItem.ms` 改为 `Long` 可空，页面已按空值渲染。接口实测通过；浏览器页面渲染尚未复核（C1 停用 CDP）。
- G8 根因：`runChatReply` 的 `runtime_transition.cartridgeId` 误传 worldId；已修 + 回归测试 `ChatReplyBroadcastTest`。需用户真机确认联动对话显示（A13）。
- G9 根因：`PersonaService.switchAccount` 未补标准记忆，切换账户后 `notes` 为空导致失忆；已在切换时 `StandardMemory.load` + 落盘，并重置 `storyAct`。实测 `dev1@futurum.com` 登录后 notes 1150 chars（此前 dev1–dev4 均为 0）。
- 抹除竞态：新增 `SessionRuntime.flushSaves()`，`closeWorld` / `eraseWorld` 删档前等待异步存档队列落盘，修复 `AdminAccountServiceTest` 偶发失败。
- 待确认（用户真机）：A12 概览页视觉；A13 对话显示；A14 按进度回答、不失忆、不过早剧透。
- 全量测试：`files=113 tests=902 failures=0 errors=0 skipped=51`（2026-12-25 15:44:28）。
- 备份：`AdminConfigController.java.before-health-api-java`、`admin.html.before-health-hidden-fix`、`LocalArcadeWebSocket.java.before-chat-broadcast-cartridge`、`PersonaService.java.before-standard-memory-on-switch`、`SessionRuntime.java.before-storyact-reset`、`SessionRuntime.java.before-save-flush-race`、`docs/*.before-g7g8g9-health-chat-memory`。


## Q45 · 2026-12-25：对话分段/TTS 流式后的待测项与已知风险

- 现状：runChatReply 已按块 dispatch agentMessage + 推 chatAudio；本地媒体 WS 注册进 MediaHub。
- 待真机确认：前端是否逐句显示+延迟可读；TTS 是否逐句播放且不双声（需看 /nori-line 与 /nori-tts 两条链路是否同时触发）；切 text 模式是否立刻全显。
- 风险：分段期间玩家再次发消息可能交错；`CHAT_MAX_BLOCKS=6` 与前端 3 条气泡上限可能不一致；无媒体连接时走定时揭示而非音频驱动。
- 健康项：probeTts 已读热生效配置，超时对齐 tts.timeoutMs；静默轮询在任一项 down 时带 fresh=1（会真调 LLM/TTS，恢复后回缓存）。


## Q46 · 2026-12-25：G10 提示词编辑登录态实测、G11 逐句揭示，以及 Inworld 调用稳定性观察

- G10 收口（已实测，4183）：`GET /api/admin/prompts` 列 5 个文件（`personality_prompt.md`、`standard_memory.md` active，`game.md`/`world.md`/`world_lore_spoiler.md` inactive 且保存提示「未加载」）；未登录 401、缺 `X-Requested-With: admin` 403；无活动账号保存 active 文件 `liveApplied=false`（下次登录生效）；账号登录后保存 `liveApplied=true`（两处提示与 `AdminPromptService/Controller` 行为一致）。备份撞名改 `-2/-3`、热重载异常兜底已有单测（`AdminPromptServiceTest` 5 例、`AdminPromptControllerTest` 5 例）。
- G11：`ChatEngine.revealAvailable` 语音块在 text 模式也等 `audioStarted`；`setPresentationMode("text")` 对齐 pending 后再揭示。`runChatReply` 改为后台合成 + 前台逐块等 ack，字幕首句不再等全部 TTS 合成。
- 待用户真机确认（A17/A18/A19）：是否逐句显示、TTS 是否逐句、延迟、音质是否与试听一致。若前端没发 `audioStarted`，日志会出现「chat: 第一块 3500ms 内没等到前端 audioStarted，改用文字节奏」，即以定时兜底揭示。
- 观察 1（音质）：同文本对比 `/nori-tts` 48k WAV 与 `?stream=1` 32k PCM，频谱滚降 99% 分别约 1.9kHz / 2.5kHz，8kHz 以上能量都 <0.1%，没有发现 32k 路径明显劣化；差异更多来自 32k/48k 重采样与播放链（前端 AudioContext 固定 32k、worklet 直通、日常 gameActive=false 不走 corruptionFx）。前端固定 32k，后端不能单方面改 48k，否则需注入改写前端（R2 限制）。
- 观察 2（Inworld 非流式接口偶发）：`/nori-tts`（WAV 48k 非流式）偶发 502 `{"error":"tts: handshake timed out after 10000ms"}`（来自 Netty SslHandler 默认握手超时；重试可恢复，同时间的 `?stream=1` 正常），推测与网络/代理规则有关，非业务参数错误。可考虑在 Inworld 客户端加一次重试或调大握手超时；未实施。
- 验证数字：定向 26 tests 通过；全量 `./tools/gtest.sh --offline test` → BUILD SUCCESSFUL in 58s，916 tests completed，51 skipped，0 失败。
- 清理：`a15-verify-20261225@example.com` 已删（manifest 与 accounts）；3 个提示词备份移入 `~/.dsh/omni/trash/a15-verify-20261225/`。4183 进程 pid 1532266（17:08:55 启动，临时管理口令 SGo66zNzjxFN，重启即变）。
- 备份：`ChatEngine.java.before-chat-pacing`、`SessionRuntime.java.before-chat-pacing`、`LocalArcadeWebSocket.java.before-chat-pacing`、`AdminPromptService.java.before-fix-backup-collision`、`AdminPromptController.java.before-hotreload-guard`、`docs/*.before-g10g11-closeout`。


## Q47 · 2026-12-25：G13 TTS「只读最后一句 / 有时不读」——握手超时被静默吞

- 现象（用户反馈）：多段回复只读最后一句，或整段不读；随后日志有 `io.netty.handler.ssl.SslHandshakeTimeoutException: handshake timed out after 10000ms`（`api.inworld.ai/…:443`）。
- 机制：`SessionRuntime.speakChatBlocks` 每块 `synthesize32k(...).onErrorReturn(new short[0])`，失败 PCM 被 `SpeechFramer.sentence(empty, blockId, 300)` 变成 0.3s 静音（2 帧，日志「第 N 块推送 2 帧」），无任何告警——失败的块听不见，只剩成功块（常见最后一块）。超时来自 Reactor Netty / Netty `SslHandler` 默认握手 10s，沿 `WebClient` 配置的 `timeoutMs` 只管响应整体，不管握手。
- 修复：`InworldTtsClient` 自定义 Netty `HttpClient`（connect timeout 10s、handshake timeout 20s）；`generate()` 对 IOException/超时/5xx/429/并发已满做 2 次 400ms→2s 退避重试（4xx 不重试），重试耗尽抛出原错误；`speakChatBlocks` 失败打 WARN 后再静音兜底。`/nori-tts` 的 WAV 与流式均走 `generate()`，一起获得重试；`synthesize32k` 也走 `generate()`。
- 验证：`InworldTtsClientTest` 14 例（含新增 502 重试、400 不重试）；全量 920 tests / 0 failures / 51 skipped（17:24:42）。
- 待验证（A20，用户真机）：多段回复逐段读出；偶发握手超时时日志出现「tts: Inworld 合成第 N 次重试」且最终成功；不再出现静默 2 帧块。
- 未做：流式 `/nori-tts?stream=1` 走的 `streamPcm32k` 链接未做同样重试；`/nori-tts` 非流式偶发 502 若仍出现可在控制器层再加一次兜底。
- 备份：`InworldTtsClient.java.before-tts-retry`、`SessionRuntime.java.before-tts-retry`、`InworldTtsClientTest.java.before-tts-retry`、`docs/*.before-g13-tts-retry`。



## Q48 · 2026-12-25：G14 TTS 与文字时序不匹配（帧头 UUID 字节序写反）+ G15 前端语音音量偏小

### 现象 1（G14）
- 用户反馈：TTS 先出声、文字后出，音频与文字最后一句才对齐；日志里前端三条 ack（audioStarted/audioDone）都到了，但服务端全部 `committed=false`，等满 3500ms 后走文字节奏兜底。
- 根因：`src/main/java/net/siniplise/noriosbackend/contract/ArcadeFrame.java` 编码帧头时用 `ByteBuffer.order(LITTLE_ENDIAN)` 的 `putLong(16, op.msb)/putLong(24, op.lsb)/putLong(32, msg.msb)/putLong(40, msg.lsb)`，把 UUID 每个 8 字节半段写成了小端（字节反转）；前端 `NormalApp-Cn6agT0F.js` 的 `hL()` 逐个字节转 hex 拼 8-4-4-4-12（UUID 文本顺序 = 大端），于是 ack 里回来的 operationId 永远是「字节反转后的 UUID」，状态机 `operations` 里查不到（`opFound=false`），`audioProgress` 无法推进 `startedThrough`，首块只能等到 3500ms 超时，文字滞后于语音。
- 数值证据：服务端 op `23a44f78-9102-4fa9-a031-c91de2d8ce05` 每 8 字节反转 = `a94f0291-784f-a423-05ce-d8e21dc931a0`，与前端 ack 打印的 op 完全一致。
- 修复：新增 `putUuid(ByteBuffer, int, UUID)`/`getUuid(ByteBuffer, int)`，按 UUID 文本顺序（大端）写/读 `+16`/`+32` 的 16 字节；`encode/decode` 改用它。回归测试 `ArcadeFrameTest.uuidsAreBigEndianTextOrder`，并把既有的 `headerMatchesUpstreamLayout` 的 UUID 读取改为大端（其旧断言本身建立在错误假设上）。golden 帧对拍仍通过。
- ✅ 真机确认（2026-12-25 18:24–18:26，IDEA 运行新版 3 轮对话：TURN 19/20/21，分别 3/4/4 块）：每块 ack 均 `committed=true`、`opFound=true`，`started/presented` 逐块推进（0→…→末尾），不再出现「第一块 3500ms 内没等到 / 改用文字节奏」；tts 每块推送 22–34 帧。用户确认听感正常。

### 现象 2（G15）
- 用户反馈：前端语音声音太小，设置界面音量调到最大仍小。
- 实测（用 4183 进程环境里的 INWORLD_API_KEY 直连 api.inworld.ai，文本「你好，这是音量测试，一二三四五六七八九十。」，voiceId=golden-turtle-7011__nori_-_test，modelId=inworld-tts-2）：32kHz PCM 峰值 0.270、RMS 0.055（-25.2 dBFS）；48kHz 峰值 0.396、RMS 0.062（-24.1 dBFS）。Inworld 输出本身电平就低，前端再乘 masterVolume（默认 80%）与语音音量（最大 100%），所以拉满仍偏小。
- 修复：新增 `tts/PcmNormalizer.java`（包可见），按 RMS 归一到 -16 dBFS（增益上限约 +18dB=8x，峰值上限 0.98 防削波，静音忽略），在 `InworldTtsClient.pcm32kBytes`（chatAudio 语音链路）做归一化。管理页试听（wav48kBytes）保持原样，前端听到的语音会明显更响；两者不再「同一电平」但 A22 只要求不偏小。
- 测试：`PcmNormalizerTest` 4 例（Inworld 实测电平抬到 -16dBFS、已响的不放大、静音不变、峰值保护）；定向运行 `ArcadeFrameTest`+`PcmNormalizerTest` 10/10 通过。
- 未覆盖：`/nori-tts?stream=1` 的 `streamPcm32k` 未归一化（当前对话语音走 chatAudio，不经过它）；如果前端走该接口仍需再议。
- ✅ 用户确认（2026-12-25 18:30，question-13）：音量调到最大后「明显变大」（A22 达标）；音质「正常，能听」，无金属声/发闷/破音（A21 达标）。

- 备份：`ArcadeFrame.java.before-uuid-byte-order-20261225`、`ArcadeFrameTest.java.before-uuid-byte-order-20261225`、`InworldTtsClient.java.before-pcm-normalize-20261225`、`docs/*.before-g14-g15-20261225`。
- 重启脚本：`build/tmp/restart_4183.py` 现在从 `.idea/workspace.xml` 的 run 配置读 `INWORLD_API_KEY/DEEPSEEK_API_KEY/NORI_PERSONA_DIR`（之前的 build/tmp 被 gradle 清掉过），日志 `build/tmp/chat-ack-4183.log`。
\n
## Q49 · 2026-12-25：A24 Windows 端 Edge 跨机（局域网 http）登录后黑屏 / 卡「正在连接到 FUTURUM」

- 现象：Windows 物理机 Edge 访问 http://192.168.124.253:4183，能进 AlephPro 登录页，登录后黑屏（Console：`Uncaught TypeError: crypto.randomUUID is a function is not a function` 类报错，NormalApp-Cn6agT0F.js:106137）；补 crypto 后页面能渲染但卡「正在连接到 FUTURUM」，Console 报 `AudioManager init failed ... cannot read properties of undefined (reading 'addModule')`、AudioProvider 同错。
- 机制：127.0.0.1 属浏览器可信来源（potentially trustworthy），局域网 http IP 不是安全上下文：`crypto.randomUUID`、`ctx.audioWorklet` 均不可用；而 `AudioWorkletNode` 构造函数在 Edge 非安全上下文里仍存在，所以「按构造函数是否存在判断是否安全上下文」是错的判据，必须以 `audioWorklet` 是否可用判断。AudioManager.init 在 audioWorklet.addModule 处抛错 → 初始化失败 → 启动门控不推进 → 停在 booting。
- 修复：`frontend/nori-crypto-fix.js`（非安全上下文补 randomUUID，基于 crypto.getRandomValues）+ `frontend/nori-audio-worklet-fix.js`（ScriptProcessorNode(512) 兼容 AudioWorkletNode，实现 pcm-player-processor 协议；其它 worklet 名透传），index.html 在 nori-fresh-start.js 前依次引入。
- ✅ 用户确认（2026-12-25 22:03）：Windows 端 Edge 新账户登录后能正常进入 ColdOpen，A24 达成（T5 归档）。
- 局限：其它安全上下文依赖（navigator.mediaDevices、clipboard 等）若后续用到仍需逐个兜底；当前 ColdOpen 流程未触发。
- 备份：`frontend/index.html.before-crypto-shim-20261225`、`frontend/index.html.before-audio-worklet-fix-20261225`。

## Q50 · 2026-12-25：兜底转发 4174 的报错（node 时代遗留，本会话日志里那 6 条）

- 现象：日志 `12-25 22:37:42 EROR ... gateway.HttpReverseProxy:194 - gateway: 转发 http://127.0.0.1:4174/api/health 失败: WebClientRequestException: finishConnect(..) failed with error(-111): 连接被拒绝: /127.0.0.1:4174`（同一秒内还有 `/nori-prompt-inject.js`、`/assets/`、`/webAssets/`、`/manifest.json`、`/vite.svg`），浏览器侧 502 `{"error":"upstream unreachable","upstream":"http://127.0.0.1:4174"}`。
- 来源已核实：这 6 条是 2026-12-25 22:37 重启后本会话探针（curl/fetch）打的，不是用户操作；用户看到的正是同一屏日志。
- 机制：`src/main/java/net/siniplise/noriosbackend/gateway/HttpReverseProxy.java:117-156` 的 `filter` 是兜底 WebFilter，只放行 `/api/admin*`、`/admin*`、`/error`、`/favicon.ico`、自有端点（`:425-438`）、本地 arcade 的 `/api/arcade/ws-ticket|/api/entry-status|/api/query`、本地静态命中；其余全部 `forward`（`:155`）到 `upstream = config.upstreams().gameExe()`（`:97`，默认 `http://127.0.0.1:4174`，来自 `src/main/resources/config/nori-backend.json:8` 与本机 `config/nori-backend.json`）。4174 是旧游戏本体，现在没起 → 连接被拒 → `:194` 记 ERROR + 502。
- 不触发的：正常首页加载（`index.html` 引用的资源全部由本地静态 200 返回）；`/api/debug/perf-vitals` 被 `frontend/nori-runtime-shims.js` 拦截，不打 4174；`/nori-prompt-inject.js` 不在 `frontend/`，`LEGACY_BASE=4173`（`HttpReverseProxy.java:63`）的改写分支空转。
- 会触发的：浏览器默认请求 `/manifest.json`、`/vite.svg`；缺失目录（`frontend/` 没有 `pictionary/`，但 `sw.js` 引用了它）；SPA 深链刷新；任何未本地接管的 `/api/...`。
- 状态：未修。方向待定——给未接管路径直接 404（去掉兜底转发），并把 `upstreams.gameExe` 从配置与启动日志（`NoriBackendApplication.java:96-97`）里退役。
- 备份：本条目落盘前备份 `backups/docs/OPEN_QUESTIONS.md.before-4174-audit-20261225`。
- ✅ 2026-12-25 23:20 已解决：retire-code 退役 `HttpReverseProxy` 兜底转发（改 `spaOrNotFound`，未知路径 404 JSON）与 4174 配置字段（G4/A9/A11）。

## Q51 · 2026-12-25：HttpGameBrain 的 `/game-turn` 端点变成相对 URI（E9 后的残留）

- 现象（未真机触发）：启动日志 `game: 大脑端点 /game-turn`；本次运行 `-Dnori.game.driver=on`（`.idea/workspace.xml:280` VM_PARAMETERS，启动日志「帧流驱动已开启」）时会调 `brain.turn`。
- 机制：唯一 `@Component` 的 `GameBrain` 是 `HttpGameBrain`（`src/main/java/net/siniplise/noriosbackend/game/HttpGameBrain.java:49-62`），`endpoint = URI.create(personaBase + "/game-turn")`；`personaBase` 来自 `upstreams.persona`，E9 后默认空串 → `"/game-turn"` 相对 URI。E9 之后 `POST /game-turn` 已由进程内 `persona/web/PersonaGameController.java:93` 提供，`PersonaClient` 接口里没有 gameTurn，所以这个 bean 没改过来。
- 影响：driver=on 时若帧流驱动对局热路径调用它，请求发不出去；`GameDriverService` 默认关闭（`-Dnori.game.driver=off`）。尚未真机验证。
- 待定：`GameBrain` 改指本地 4183 或进程内调用；或把 driver 开关收掉、退役 `HttpGameBrain`。
- 备份：无（未改）。
- ✅ 2026-12-25 23:20 已解决：retire-code 已删除 `game/HttpGameBrain.java` 与 `game/driver/*`（进程内 `PersonaGameController` 承接），相对 URI 隐患随之消失。

## Q52 · 2026-12-26：TTS provider 独立化 + 百炼 TTS + 管理页快速克隆（A14–A18）

- 已实现：
  - `tts/TtsProvider`（`extends TtsClient`）+ `tts/TtsRouter`（`@Primary implements TtsClient`，按 `tts.provider` 路由，`catalog()` 给管理页）；`InworldTtsClient` / `BailianTtsClient` 各自 `@Component implements TtsProvider`；`TtsConfig` 删除。
  - `NoriConfig.Tts` 嵌套 `tts.inworld{…}` / `tts.bailian{…}`，各自 keyEnv；`secrets.inworldKeyEnv` 移入 `tts.inworld.keyEnv`，新增 `tts.bailian.keyEnv=DASHSCOPE_API_KEY`。**旧配置 `tts.inworldBaseUrl / tts.model / tts.voice / tts.language / tts.deliveryMode / tts.speakingRate / tts.temperature / secrets.inworldKeyEnv` 已不再读取**（旧 `config/nori-backend.json` 需按新结构写；本机已改）。
  - `BailianTtsClient`：非流式 + 流式（自写 SSE 行切分）；`BailianVoiceCloneService` + `POST /api/admin/ai/bailian/voices` 快速克隆（本地文件经 SDK 上传 oss:// → create_voice；`useAsVoice=true` 写回 `tts.bailian.voice` 并热生效）。
  - `admin.html` `#/ai`：provider 下拉 + 两分区 + 快速克隆卡片。
- 关键坑（已修）：预签名音频 URL 含 `%XX`，Spring WebClient `.uri(String)` 二次编码成 `%25` → OSS 403 `SignatureDoesNotMatch`；改 `.uri(URI.create(audioUrl))`（`BailianTtsClient.java:298` 附近），回归用例 `presignedAudioUrlEncodedQueryIsNotDoubleEncoded`。
- 真机实测（4183，01:39–01:49）：test-tts ok（WAV 522284 B）；`/nori-tts` wav 200 437804 B；`/nori-tts?stream=1` 200 PCM 357148 B；`POST /api/admin/ai` 改 volume 热生效；克隆 `noriqa1` 5.2s 返回 voiceId 并试听通过；`useAsVoice=true` 写回热生效通过（测试后已还原 norinew1 并 delete_voice）。全量测试 841/0/0（44 skipped），`BailianTtsClientTest` 21 用例全过。
- 待验证（用户真机）：浏览器 `#/ai` 页面实际点击（provider 切换、保存、试听、克隆表单）；Inworld 真实合成（当前 INWORLD_API_KEY 未配置，仅路径/装配保留）；百炼 `delete_voice` 只在本轮用 REST 验证过。
- 未实现（C2 留位）：OpenAI 兼容 TTS、GPT-SoVITS —— 新增 provider 只需加一个 `TtsProvider` 实现类 + `NoriConfig.Tts` 一个配置段 + `snapshot/validate` 白名单项，不改路由/控制器/代理端点公共代码。
- 备份：见 HANDOFF 2026-12-26 条目。



## Q53 · 2026-12-26：真机通剧情 G17–G20（台词双声、下载不入文件、信息提前、浏览器白屏 / 忆链页缺失）

- 现象（用户真机反馈，m07679 / m08014）：台词重复；浏览器下载论文不出现在「文件」；「信息」过早出现丹尼尔死讯与 OpenFlaw 验证通过；弗图姆云网页与 PDF 显示不正确（白屏只显示 URL），其他浏览器页也白屏。
- G17 机制：`frontend/nori-game-voice.js`（旧注入脚本，index.html 加载）轮询 /nori-line 后又 `POST /nori-tts` 自己出声；Java 侧 `NoriLineController.speakLines` 已把同句经 WS 音频帧推给新前端 AudioProvider → 双声。修：SPEAK=false（保留轮询/回报/振幅接管）。
- G18 机制：`client.emitFact` 在 `LocalArcadeWebSocket` 只回 ack 不记录 fact → `futurum.doc2.downloaded` 永不进 knownFacts；另 `LocalStaticHandler` 无 pdf 扩展名与 MIME。修：emitFact ack 前 `observer.acceptServerFact(factId)`；EXTENSIONS 加 pdf。
- G19 机制：`LocalArcadeWebSocket` signalLogin 把 `signalUnlockBatch` 设成 now，覆盖 `WorldPack.sigUnlockBatch()`（最小 surfacedAt+5min）；死信分支按 thread 全放。修：改用 pack 时间线；dm1 认 `daniel.deadman.delivered`；补 `daniel.evidence_unlocked` 分支。回归测试见 HANDOFF。
- G20 机制：`WorldPack.captureRaw` 丢 `aliases` + ArtifactStore 不收 aliases + 前端 lookup_key 恒 https；另忆链页缺动态生成。修：aliases + http↔https 互换；新增 `MemoryChainPages`（21 页并入 browser_page，真实包 fetch 通过）。
- 状态：代码 + 单测已过（MemoryChainPagesTest、ArtifactStoreTest、LocalArcadeWebSocket*Test 等），**待重启 4183 真机复测**；未移植 BOUNTY 注入。
- 详细文件清单与备份见 HANDOFF 同日段。

## Q54 · 2026-12-26：G21 忆链麦吉/Frank 页按官方示例页重做

- 起因（用户 m26011）：忆链里麦吉与 Frank 的页面之前是按旧 Node 版兼容现生成的；先看新前端有没有对应页面，没有就照 MemoraChain 作者的示例页重做。
- 勘察：新前端（Nori.Web v2.0.0）`frontend/webAssets/timecapsule` 只有 favicon.svg 与 9 个 woff2，无页面；官方示例页只在世界包 `browser_pages`（李翔 site + 2 snap），结构/样式/侧栏/脚本均可从那里提取复用。
- 实现：`MemoryChainPages` 改为以官方 site/snap 页为模板（2 style 块 + sidenav + engage + 3 段 script），按官方 DOM 生成 site（profile-header + 快照日历）与 snap（snap-view/archive-bar + capture 内嵌主页 + ptabs + tab-posts）；帖子解析/条数上限（frank 10 / mags 9）/MC_FIX 还原/链接与 id 命名与旧版一致。旧的自造样式（mcShell、arcade-bounty-slot、MARK_DIV）删除。
- 风险/待验证：① 生成的 snap 页仍引用官方页同款 `/webAssets/timecapsule/*` 字体与样式内联，字体在 `frontend/webAssets/timecapsule/fonts` 已有；② 快照页帖子不加 `data-nav-href`（不链到不存在的 status 页）；③ 需重启 4183 真机打开 `https://memorachain.xyz/site/frank_mercer48` / `mags_cole` 各一张快照核对渲染；④ G21 前几轮的 G17–G20 修复仍待重启 4183 复测。
- 验证：MemoryChainPagesTest 3 例全过（含真实包 0 skipped）；全量 849/0/0/0。备份见 HANDOFF 同日段。


## Q55 · 2026-12-26：G21 忆链异常快照 + 省钱喵提交（剧情线索链）

- 起因（用户 m26557 / m26934 / m08399）：忆链的麦吉/Frank 页是通关线索 —— Pulse 显示「已编辑」，忆链能查到未编辑原版；麦吉 7/21 起有异常（花斑头像、帖子乱码与瞎话）；把页面/文件提交到省钱喵（driftnet 包装的弗图姆证据提交器，旧称蜜罐）给 5 份 dirt.*，齐 5 份触发 arg.honeypot_access。
- 权威参照：
  - 新前端 TS：`frontend-src/services/manifold.ts:77 submitBounty` 走 event 通道 `manifold.bounty.submit` → `manifold.bounty.submit.result`；`browser-extension-install.ts:15` 安装扩展时直接 emitFact("bounty.ext_installed")；`browser-page-runtime.ts:452` IntersectionObserver 找 `[data-arcade-submit]`；`browser-bounty-extension.tsx` 目标 5 页 + `BOUNTY_PROGRESS_FACTS` / `arg.honeypot_access` 完成判定。
  - Rust：`rust/crates/nori-core/src/events.rs:408 bounty_submit`（fileId→file_artifacts 的 id/path 末段匹配，FILE_GATE 门控；否则 url 匹配 browser_pages 的 data.url，按 /user/<handle> 或 /snap/<handle>/ 归 fact；门控 bounty.ext_installed）；`story_commands.rs:237 bounty.installExtension`。
  - 旧 Node：`/home/siniplise/WorkBuddy/NoriOSNew/_backup/20260926_205025_gamechat/nori_proxy.js:1089-1129` BOUNTY_MATERIAL 关键字表、:1236-1260 MARK_DIV / isBountyPage / markBody、:1388-1394 BOUNTY 注入点；旧剧情文档 `/home/siniplise/WorkBuddy/NoriOSNew/_arch/105_honeypot_jack_backend_retrovisits.md`（Frank 最近十几条全「已编辑」、网友 nullroute 指路忆链；麦吉 7/22、7/21 已编辑内容、7/12「你们是真的看不见还是装的」、6/16「胡椒」猫被否认 等条目）。
- Java 实现（见 HANDOFF 同日段）：`MemoryChainPages` 加 mags 07-21 起异常快照（花斑 data-URI SVG 头像 + 乱码/瞎话正文，确定性生成）；`LocalArcadeWebSocket` 加 `manifold.bounty.submit` 事件、bountySubmit（含 bounty.ext_installed 门控、BOUNTY_FILE_FACTS/BOUNTY_URL_FACTS）、withBountyMark 注入 MARK_DIV（artifactsResponse + fetchResponse）。
- 测试：LocalArcadeWebSocketBountyTest 2 例 + MemoryChainPagesTest 增 2 例；带真实包 6/6 过；全量 852 / 0 failures / 0 errors / 46 skipped。
- 待验证：
  1. 重启 4183 真机走：忆链 mags 07-21 花斑+乱码、07-20 原版；省钱喵扩展识别可提交页并提交得 dirt.*；5 份齐触发 arg.honeypot_access。
  2. **异常快照文案是自拟**（世界包、旧 Node、新前端 TS 均无原文；全 NoriOSNew grep「花斑」0 处）——用户 m08597 定约束：等用户翻 record 录屏（唯一真官方来源）校准，不抽帧。等用户提供后替换 ANOMALY_GARBLE / ANOMALY_NONSENSE / SPECKLE_AVATAR。
  3. 老 Node 的 CLAMP_TS（被 fact 提前放出的工件把 surfacedAt 压到首次放出时刻）未移植；旧 Node markBody 的 BOUNTY_ON 开关（NORI_BOUNTY）未移植（Java 恒定开启）。
  4. FILE_GATE 对 fileId 的 STORY 门控未移植（三个目标文件 file.daniel_retraction / file.hanyue_consent / file.futurum_aleph_obs 均无 recover_when，当前不影响）。
- 备份：`src/main/java/net/siniplise/noriosbackend/content/MemoryChainPages.java.before-g21-anomaly-20261226`、`src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-g21-bounty-20261226`、`src/test/java/net/siniplise/noriosbackend/content/MemoryChainPagesTest.java.before-g21-tests-20261226`、`docs/*.md.before-g21-anomaly-bounty-docs-20261226`。

## Q56 · 2026-12-26：G21 忆链快照页按官方录屏抽帧重做

- **现象（重建前）**：麦吉/Frank 的忆链快照页原本是按旧 Node 版自拟的「异常快照 + 乱码文案」，与官方录屏不符：日期表是按 pulse 帖子日期截最近 N 个、异常文案是自拟胡话、头像花斑是自拟噪点 SVG。
- **用户线索**：官方录屏（唯一的真官方来源）抽帧放在工作区 docs/NoriOS视频抽帧(手动)/MemoryChain/（25 张）；官方快照日期不是每天都有，只按日历高亮日期（用户 m08985/m08990「其他的没有的日期你按时间补上,这些不是所有日期的」「不是每天」）。
- **核对结果**：
  - 日历：frank 10 张（05-04/05-15/05-26/06-06/06-16/06-27/07-08/07-19/07-29/07-30），mags 9 张（03-12/04-01/04-22/05-12/06-01/06-22/07-12/07-22/07-23）。
  - 正常页 = 截至该日最近 5 条 pulse 帖（帖子下方「未登录仅显示精选帖子」+「没有更多内容了」）。
  - 异常页：frank 07-29 花斑头像 + 乱码长句（7/29 两条、7/28 四条、7/27 三条、7/26「刚发的啥？…」+「真真真…」刷屏、7/19/7/13 正常），mags 07-22 花斑头像 + 无标点长句（7/22 两条、7/21、7/20 两条、7/19、7/12、7/7）。
  - 异常后一张（frank 07-30 / mags 07-23）= pulse 当前的「已编辑」短文本。
- **实现**：MemoryChainPages.java 的 SNAP_DATES 固定日期表 + ANOMALY_FRANK/ANOMALY_MAGS 来自抽帧 + SPECKLE_AVATAR 噪点 SVG；正常页不再做 MC_FIX 还原（保留 pulse 原文畸变字）。
- **验证**：MemoryChainPagesTest 4/4（含真实包）。
- **待办**：全量测试重跑；4183 重启后由用户验收；乱码文本有个别字与截图不完全一致（不影响剧情线索）：异常快照的乱码/错字属于可接受的近似。


## Q57 · 2026-12-27：重启浏览器/登出再登录后世界回退到初始状态（G22）

**现象**：dev6 账户玩过一段时间、管理页显示已解锁 73 条 fact，但重启浏览器或登出再登录后世界回到 system repair 之前的初始状态，ColdOpen 不播，邮件是同步的；F5 与 Ctrl+Shift+R 都无效。

**排除项**：IDE 把 data 标记为 excluded 只影响索引，不影响运行期读盘；data/accounts/<uuid>/save.json 正常落盘；管理页能读到 73 条是因为它读 SessionRuntime.lifecycle 的事实集，与前端拿到的快照不是同一份。

**机制**：
1. src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java 的 restoreInLoop 读档后触发 arcadeReset（GatewayWebSocketConfig.java:78 bind 的是 LocalArcadeWebSocket.resetFacts），原来 resetFacts 只把 knownFacts 副本换成 73 条，manifold.web 卡带 state.facts 不动。
2. world_joined 里 mountedCartridges → manifold.web → state.facts 是空的 → 前端 NormalApp-Cn6agT0F.js 的 RepairController 判 has(system.repaired) 为假，重播 system repair，世界回到初始。
3. syncFacts 原来 prev = knownFacts，与 next 相等就早退，所以 state 空也补不回来（刷新无效的根因）。
4. 另一竞态：AlephProAuthController.getSession 里的 openWorld 是异步不等待，WS 可能在 openWorld 完成前连上，world_joined 带的是旧/空 facts。

**修复**（LocalArcadeWebSocket.java）：
- resetFacts 先把 mounted 重建为「出生形状、facts 空」的卡带，再用 syncFacts(knownFacts) 广播一次真实变化（runtime_transition + fence + invalidated），把新 facts 投进 state 并通知前端。
- syncFacts 改成比较 factsInState(runtime.state())（state.facts 里为 true 的键），早退分支也写 knownFacts = next。
- 新增 private static Set<String> factsInState(JsonNode state)。

**测试**：LocalArcadeWebSocketArtifactsTest 新增 3 例（resetFacts 进 world_joined 快照、state 错位时 syncFacts 补发 transition、resetFacts 广播)，11/11 过；全量 855 tests / 0 failures / 46 skipped。

**备份**：LocalArcadeWebSocket.java.before-g22-facts-projection、.before-g22-reset-broadcast；LocalArcadeWebSocketArtifactsTest.java.before-g22-facts-test、.before-g22-reset-broadcast-test；docs/HANDOFF.md.before-g22-docs-20261227、docs/OPEN_QUESTIONS.md.before-g22-docs-20261227。

**待验证（A25）**：重启 4183 后 dev6 登录，世界应恢复到之前进度、不再播 system repair。

## Q58 · 2026-12-27：忆链异常快照头像改用抽帧截取（G21 续）

**现象**：麦吉（07-22）与弗兰克（07-29）异常快照页的头像原来是程序自绘的 SVG 花斑，与官方录屏里的花斑头像不一致。

**处理**：
- 从 docs/NoriOS视频抽帧(手动)/MemoryChain/ 的官方录屏抽帧裁圆形头像：麦吉 - 异常-1.png 的 96x96+789+448；弗兰克10 - 异常.png 的 96x96+790+450（ImageMagick，圆外透明）。
- 存为 frontend/webAssets/memorychain/avatar-mags-anomaly.png、avatar-frank-anomaly.png。
- MemoryChainPages.java 删掉 SVG 花斑头像与 dataUri，改为按 handle 引用这两张图（异常快照页 profile 与帖内头像）；正常快照与站点页头像不变。

**验证**：MemoryChainPagesTest 4/4（真实包断言两个 handle 各自用各自的头像、正常页不含）；两张图在 4183 上 curl 200。

**待验证（A26）**：重启 4183 后浏览忆链麦吉 07-22 / 弗兰克 07-29 快照页，头像应与抽帧一致。

**备份**：MemoryChainPages.java.before-g21-anomaly-avatar-frames-20261227、MemoryChainPagesTest.java.before-g21-anomaly-avatar-frames-20261227、docs/*.before-g21-avatar-frames-20261227。

**2026-12-27 续**：弗兰克 07-29 的 7/26「真」字刷屏按用户要求加 4 倍：MemoryChainPages.java:89 `"真".repeat(240)` → `"真".repeat(960)`（备份 MemoryChainPages.java.before-g21-zhen-x4-20261227）。IDEA build 0 problems，MemoryChainPagesTest 4/4 通过；需重启 4183 生效。

## Q59 · 2026-12-27：真机通剧情验收结论（用户口径）与备份归档

- 验收（用户 m09650）：G17 / G19 / G20 / G21 已验证；G18 部分缺失；省钱喵剧情线还差东西、当前无法验证；MemoryChain 已校对。
- G18 现状（对应 Q53）：已修 `client.emitFact` 落库（LocalArcadeWebSocket.java 在 ack 前调 `observer.acceptServerFact(factId)`）与 `/webAssets/**/*.pdf` 静态 MIME（LocalStaticHandler.java EXTENSIONS 加 pdf）；用户判「部分缺失」但未说明缺哪项 → 待下一轮真机确认（候选：下载后文件列表可见性、下载后再打开、其它下载入口）。**补充**：剩余缺失已定位并修复（见 Q60），用户 m531 于 2026-12-27 真机验证通过。
- 省钱喵（对应 Q55）：`manifold.bounty.submit` 事件、`bounty.ext_installed` 门控、`data-arcade-submit` 标记注入均已实现并有单测（LocalArcadeWebSocketBountyTest），但整条剧情线仍差东西，当前无法验证。
- G22（对应 Q57）：代码+单测（LocalArcadeWebSocketArtifactsTest 11/11）+ 全量 855 tests / 0 failures 已完成，待用户验证。
- 备份归档（m09661 / m09673 / m09697）：src 下 23 个 `*.before-*` 最终并入 `backups/`（清单 `backups/MANIFEST-src-backups-20261227.txt`），`_bak` 整体并入 `backups/` 后删除，`backups/src` 原有 247 个旧备份保留原处。

## Q60 · 2026-12-27：G18 剩余部分——弗图姆云 doc1/doc3 下载后文件列表看不到

**现象（用户 m61 卡片）**：「G18在下载丹尼尔发来的文件时候只能下载接入记录那条,其余两条下载后文件列表看不到.」
三条指弗图姆云共享的三份 PDF：FT-SI-EVAL（`futurum.doc1.downloaded`）、FT-ALEPH-OBS-01 接入监测记录（`futurum.doc2.downloaded`）、FT-ALEPH-UNK（`futurum.doc3.downloaded`）。

**机制（旧 Node → Java 迁移漏项）**：
- 世界包 `file_artifacts` 里只有 `file.futurum_aleph_obs`（doc2），doc1/doc3 对应的 file 工件不存在；旧 Node `nori_proxy.js` 的 `injectVaultFiles(k)` 在拦截 `manifold.artifacts.response` 时按事实 `futurum.doc1.downloaded`/`futurum.doc3.downloaded` 动态补两条 `DRIVE_FILES`（另补 `file.cult_truth`，事实 `cult.unpacked`）。
- Java 只搬了 `LocalArcadeWebSocket.DOWNLOAD_FACT_FILES` 映射（doc1→`file.futurum_si_eval`、doc3→`file.futurum_unk`），没有对应工件 → 下载事实已记但「下载」目录列不出来；doc2 因包内已有工件而正常。
- 新前端 `frontend/webAssets/docs/` 缺 `futurum-si-eval.pdf` 与 `futurum-aleph-unk.pdf`（旧前端备份里有），即便列出也会 404。

**修复**：
- 新增 `src/main/java/net/siniplise/noriosbackend/content/VaultFiles.java`：照旧 Node injectVaultFiles 提供三条补丁 file 工件（`file.cult_truth`、`file.futurum_si_eval`、`file.futurum_unk`），`surfacedAt=0`，data 带 `download_fact`（cult.unpacked / futurum.doc1.downloaded / futurum.doc3.downloaded）与 `binary_asset_path`；`file.cult_truth` 另带 `read_fact=arg.cult_truth` 与旧 Node 原文 `body_md`。
- `content/ArtifactStore.java` `from()` 末尾追加注入：包内已有同 id 则跳过，否则 exposed + lookupKeys 进 file 类型；可见性仍由 `LocalArcadeWebSocket.visibleArtifact` 的「下载」分支按下载事实门控（不用改 WS 逻辑）。
- 复制旧前端备份里的两份 PDF 到 `frontend/webAssets/docs/`：`futurum-si-eval.pdf`（233490）、`futurum-aleph-unk.pdf`（555478），与包内 size_bytes 一致（R2：前端只加静态文件，未改前端代码）。

**验证**：
- 全量 `./tools/gtest.sh --offline test`：858 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-g18-vault.log`），BUILD SUCCESSFUL。
- 新增测试：ArtifactStoreTest `vaultFilesAreInjected`、`vaultFilesDoNotDuplicatePackEntry`；LocalArcadeWebSocketArtifactsTest `vaultFilesVisibleOnlyAfterDownloadFacts`（无事实→不列出；syncFacts 后列出）；真实包 file 数量断言 46→49。IDEA 构建 0 problems。
- 4183 静态直链（旧 class 也立即生效）：`/webAssets/docs/futurum-si-eval.pdf` → 200 application/pdf 233490；`futurum-aleph-unk.pdf` → 200 application/pdf 555478。

**已验证（用户 m531，2026-12-27）**：用户真机验证通过——弗图姆云下载 doc1/doc3 后，两份 PDF 出现在「文件」→「下载」并打开。另 doc3 前端 selectKey 写的是 `file:file.futurum_aleph_unk`，与后端 id `file.futurum_unk` 不一致——只影响下载完成后的自动选中高亮，不影响列出（未改前端）。

**已知遗留**：`futurum-aleph-obs.pdf` 实际 408597 字节，与世界包 `size_bytes` 354778 不一致（既有差异，未处理）。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/content/ArtifactStore.java.before-g18-vault-files-20261227；backups/src/test/java/net/siniplise/noriosbackend/content/ArtifactStoreTest.java.before-g18-vault-files-20261227；backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-g18-vault-files-20261227；backups/docs/HANDOFF.md.before-g18-vault-files-20261227；backups/docs/OPEN_QUESTIONS.md.before-g18-vault-files-20261227。

## Q61 · 2026-12-27：游戏内终端扩展为真实 bash 样式（颜色/ls 权限列/Arch 常用命令/Tab 补全/管理页 hostname·user）

**需求（用户 m1584，后续 m1752/m2454/m2772/m2839/m3256/m00985 补充）**：
- 终端改成真实 bash 终端样子：tty+fish 高亮（root 绿色、hostname、sudo 金色等），ls 带 drwxrwx 权限列（参照本机 ls 排版），保留 download 等游戏内语法；补全 linux 常用命令（仅视觉模版，systemctl/journalctl/pacman 等，按 Arch 风格 K1）。
- ssh 同时支持 Linux 语法 ssh -i ./xxx.pem user@hostname 与游戏内语法（ssh nas.hanyue.tech / ssh 198.51.100.74）。
- hostname 与 user 可在管理页配置；Tab 补全覆盖新命令与子命令/参数、路径；系统命名 Nori Plasma / norios-plasmashell / norios-kernel（G4）；系统参数按设定：内核 norios-1.2.0-lts、内存 256GB、存储 68TiB（C1）、CPU BMD Ryzon 90 850X4D（256 核/512 线程）、GPU NVIDIY H9000 500GB PCIe（C2，按用户原拼写）；fastfetch 用 icon.png 转的字符画 logo（只保留 fastfetch，不要 neofetch，C3）。

**实现**：
- 静态覆盖：LocalStaticHandler 新增 OVERRIDES（/assets/TerminalWindow-Hb4yqnNK.js → classpath static/terminal/TerminalWindow.js），classpath 覆盖层优先于 frontend 原文件；入口页登录注入、ETag/Range/304 逻辑未动。
- 前端模块：src/main/resources/static/terminal/TerminalWindow.js（由备份的原模块拷贝改造）：stripAnsi 让光标宽度计算忽略 ANSI；命令表 H 扩展为 bash/Arch 常用命令（含 systemctl/journalctl/pacman/whoami/hostname/.../sudo/su/fastfetch 等）；help 重写；parseSshArgs 支持 -i/-p/-l 等带值选项与 user@host；ls 输出 eza 风（权限列着色、size、owner、日期、目录蓝粗）；新增 promptOf（fish 风格 ANSI 提示符，sudo 后 elevated 金色）、virtualFile（/etc/os-release、/etc/hostname、/proc/version）、sudoCommand/suCommand、toyCommand 模版输出、argComplete（systemctl/journalctl/pacman/ssh/sudo 等子命令与参数补全）；refreshIdentity 从 GET /api/terminal/config 取 user/hostname。
- 后端：新增 admin/TerminalConfigController.java：GET /api/terminal/config（公开只读）、GET /api/admin/terminal/config、POST /api/admin/terminal/config（校验 SAFE_NAME，写 config/nori-backend.json 的 terminal 段并备份 nori-backend.json.before-admin-terminal-<时间戳>，原子写）。
- 网关放行：gateway/HttpReverseProxy.java isOwnEndpoint 增加 /api/terminal/config（否则掉进静态/SPA 兜底返回 404 JSON {"error":"not found"}——本轮实测踩到并修复）。
- 管理页：src/main/resources/static/admin.html 新增「终端」视图（nav ⌨ 终端、表单 terminal-user/terminal-hostname、保存/重置、备份提示）。

**验证**：
- 全量 ./tools/gtest.sh --offline test（最后一轮，含新增网关放行测试 TerminalEndpointRoutingTest）：865 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-terminal3.log）；IDEA 构建 0 problems。
- 4183 实测（重启后）：GET /api/terminal/config → 200 {"ok":true,"user":"siniplise","hostname":"SinipliseLinux"}；/assets/TerminalWindow-Hb4yqnNK.js → 200 size=56735（覆盖生效，含 Nori Plasma/norios-plasmashell/norios-kernel 新名）；/api/admin/terminal/config 未登录 → 401（网关放行、鉴权生效）。
- 用户验收（2026-12-27，任务卡片标记完成，T16 归档）：终端改造项通过——提示符着色、ls 权限列排版、ssh 两种语法、常用命令视觉效果、Tab 补全、管理页改 hostname/user 生效、fastfetch/uname/ps 等输出无旧名。

## Q62 · 2026-12-27：ssh 剧情——终端 nas.* 命令未迁到 Java（local backend does not implement command: nas.connect）

**现象（用户 m3864）**：游戏内终端 `ssh nas.hanyue.tech` 或 `ssh 198.51.100.74` 报 `local backend does not implement command: nas.connect`，进不了虚拟服务器，也就下不到 PDF、走不了提交省钱喵的剧情。

**机制**：
- 旧 Node `nori_proxy.js:2140-2225` 的 `handleNas` 实现了 `nas.connect / nas.list / nas.read / nas.download`（常量 `NAS_HOSTS`、`NAS_MOTD`、`NAS_FILES` 虚拟文件系统），并且 connect 成功记 `nas.connected` 事实、download 成功记 `download.hanyue_consent` 事实并 `DOWNLOADED.add(file.hanyue_consent)`。
- Java `LocalArcadeWebSocket.commandResponse` 只迁了 client.emitFact / signal.recover / idle.sync / signal.login / signal.daniel.verify / vault.unlock，`nas.*` 落到兜底文案 `"local backend does not implement command: " + command`（LocalArcadeWebSocket.java:1020 附近）。
- 前端 `TerminalWindow.js` 的 `F(e, cmd, args)` 经 `manifold.command.request` 发命令，读外层 `{ok,result}`、再读内层 `result.ok`；ssh 期望 result `{ok:true,motd}`，download 期望 `{ok:true,filename,downloadFact,already}`（downloads 与 `download.hanyue_consent` 表项绑定 `file.hanyue_consent`）。

**修复**：
- 新增 `src/main/java/net/siniplise/noriosbackend/arcade/NasSimulator.java`：逐字搬旧 Node 的 `HOSTS`（nas.hanyue.tech / 198.51.100.74 / ft-homenas / 2001:db8:f7c0::1a）、`MOTD`、`FILES`（README.txt、personal/日记.md、personal/photos/README.txt、personal/homenas-backup.log、work/deep-dive-consent-review.pdf、work/q3-forecast.xlsx、work/standup-notes.txt）与 resolve/parent/base/dirEntries/hostAllowed 规则；`NORI_NAS=0/off/false` 可关。
- `LocalArcadeWebSocket.commandResponse` 在 vault.unlock 之后分派 `nas.*`；新增 `nasCommand(sub, payload)`：外层 `{ok:true,result:{...}}`。connect 成功回 motd 并在 observer 存在且 knownFacts 无 `nas.connected` 时 `observer.acceptServerFact("nas.connected")`；download 成功回 `{ok:true, filename:<basename>, downloadFact:"download.hanyue_consent", already}` 并 `downloadedFiles.add("file.hanyue_consent")` + `observer.acceptServerFact("download.hanyue_consent")`。list/read/download 的错误文案与旧 Node 逐字一致（如 `ls: /nope: No such file or directory`、`cat: ...: binary file, 请用 download`、`错误：设备或资源忙: /work/q3-forecast.xlsx`）。
- 省钱喵链路无需改：`bountySubmit` 的 `BOUNTY_FILE_FACTS` 已有 `file.hanyue_consent -> dirt.hanyue_ssh`。

**验证**：
- 单测 `LocalArcadeWebSocketNasTest` 5 tests 通过（connect 合法主机/带端口拒绝、list/read 与错误文案、download 记事实+工件进下载+省钱喵提交、路径与主机规则）；全量 `./tools/gtest.sh --offline test` = 869 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-nas.log`）。
- 4183 重启（bootRun pid 529872）后 Node WS 实测：`nas.connect nas.hanyue.tech` → motd + `nas.connected` transition；`nas.list /work` 三条；`nas.read /work/standup-notes.txt` 文本；`nas.list /nope` 报错逐字（探针 `build/tmp/ws_nas_probe.mjs / ws_nas_probe2.mjs`）。
- 注：IDEA MCP 本次不可用（`MCP connection closed` / `Not connected`），按 R4 用 `./tools/gtest.sh` 构建与测试。

**待验证**：用户真机验证 ssh 两种主机、ls/cat/download PDF、文件进「下载」、提交省钱喵。【待用户真机验证】

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-nas-20261227；backups/docs/OPEN_QUESTIONS.md.before-nas-20261227；backups/docs/HANDOFF.md.before-nas-20261227。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/gateway/LocalStaticHandler.java.before-terminal-20261227；backups/src/main/java/net/siniplise/noriosbackend/gateway/HttpReverseProxy.java.before-terminal-api-20261227；backups/src/main/resources/static/terminal/TerminalWindow.js.before-terminal-20261227；backups/src/main/resources/static/terminal/TerminalWindow.js.before-terminal-naming-20261227；backups/src/main/resources/static/admin.html.before-terminal-20261227；backups/src/main/resources/config/nori-backend.json.before-terminal-20261227；backups/frontend-assets/TerminalWindow-Hb4yqnNK.js.before-terminal-20261227；backups/docs/HANDOFF.md.before-terminal-20261227；backups/docs/OPEN_QUESTIONS.md.before-terminal-20261227。

## Q63 · 2026-12-27：deep-dive PDF（file.hanyue_consent）在未连 ssh 下载的新账户上提前出现

**现象（用户 m5626）**：「deep-dive 的 PDF 会在没连 ssh 下载的新账户上出现（没 fact 提前出现）」——新账户还没连 ssh、没有 download.hanyue_consent 事实，文件列表里却已经有「下载/deep-dive-consent-review.pdf」。

**机制**：
- LocalArcadeWebSocket 是单例（GatewayWebSocketConfig 只 new 一次），字段 `downloadedFiles`（src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java:1344，ConcurrentHashMap.newKeySet）挂在它上面，跨账号共享；download 成功时 `:1115` 执行 downloadedFiles.add(fileId)，之后永不清理。
- 新账号/登出/读档走 SessionRuntime.java:1478/:1496/:1537/:1567 → resetWorldInLoop(:1606) → arcadeReset.accept(Set.of()) → resetFacts，原本只重置 knownFacts/mounted，没有清 downloadedFiles。
- visibleArtifact（LocalArcadeWebSocket.java:783-847）的下载门控里 `downloadedFiles.contains(id)` 仍为真 → 新账户即使 knownFacts 为空也能看见 `file.hanyue_consent`（deep-dive PDF）。
- 旧 Node 的 DOWNLOADED 同样是模块级全局（nori_proxy.js:1855），是历史遗留语义被一起搬过来。

**修复**：
- resetFacts 在 knownFacts 赋值后加 `downloadedFiles.clear();` + 注释（换账号/登出/读档时跟 facts 一起清掉；已在 facts 里的下载仍由 visibleArtifact 放行）。
- 新增单测 `LocalArcadeWebSocketNasTest.downloadedFilesDoNotLeakAcrossAccounts`：无 observer 的 ws，空 facts 时不含 file.hanyue_consent → nas.download 后含 → resetFacts(Set.of()) 后又不含 → 再下载 already=false 且含。

**验证**：
- IDEA build_project → isSuccess true problems []；全量 `./tools/gtest.sh --offline test` = 870 tests / 0 failures / 0 errors / 46 skipped，106 classes（build/tmp/full-test-g6.log，EXIT=0）。
- 4183 重启后 curl /api/terminal/config → 200 {"ok":true,"user":"researcher001","hostname":"ManifoldInstitute"}（服务正常）。

**待验证**：用户真机验证——新账户（未连 ssh、无 download.hanyue_consent）文件列表不出现 deep-dive PDF；连 ssh 下载后正常出现。【待用户真机验证】

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-g6-downloaded-20261227；backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketNasTest.java.before-g6-downloaded-20261227；backups/docs/OPEN_QUESTIONS.md.before-g6-downloaded-20261227；backups/docs/HANDOFF.md.before-g6-downloaded-20261227。

## Q64 · 2026-12-27：渲染黑屏/黑条诊断与修复（boot-shroud 重挂载 + 背景 shader NaN）

**现象（用户 m1546 / m4967 / m5354 / m5548）**：① 本机（KDE Plasma Wayland + NVIDIA GTX 1660 SUPER + Edge --ozone-platform=x11）游戏内与桌面壁纸（Wallpaper Engine KDE 插件 QtWebEngine）背景有竖直黑条；② 三端（本机、Arch+Hyprland+Vega8、Windows）都有「动画/效果/页面第一次加载整屏黑一下，像整页重载」；③ dock 上 system.repair 修复动画缺失。

**已排除**：no-bf（全局禁用 backdrop-filter）用户实测（m02158）无效，backdrop-filter 假说否；日常整页 reload 路径（nori-fresh-start.js:67 / nori-runtime-shims.js:118 / nori-ui-settings.js:286）不匹配；diag 第一份数据 bootCount=1、contextLost 为空。

**第二份 diag（用户 m02250）**：bootCount=1；longFrameCount=23（最大 5554ms）；contextCount=119；14 次热键 mark 只有一次（69940ms）屏幕中心是 `DIV.fixed inset-0 bg-zinc-950` 全屏黑层（打包 NormalApp-Cn6agT0F.js @3265790 之 "boot-shroud"，属 farewell 告别 director），其余为正常内容；contexts 含 14756–15570 一批 2d 2048x1285 canvas（NormalApp-Cn6agT0F.js:88892）、59774 webgl2 1330x744 three 主场景。

**探针 v3（2026-12-27）**：
- `src/main/resources/static/nori-render-fix.js`（内联注入入口页，LocalStaticHandler.injectRenderFixScript；?renderprobe=diag|no-bf|no-bf-inline|off，存 localStorage）：新增全屏覆盖层检测——elDesc/isCover（≥0.85 视口、DIV/SECTION/MAIN/CANVAS/IFRAME/VIDEO/IMG）/pushCover（去重、上限 200）/tickCovers（每两帧检查离屏与 opacity/visibility/display/zIndex 变化）/scanNode（MutationObserver 新加子树扫描，<300 节点全扫）/elementsFromPoint 中心兜底；rootRebuilds（#root 增删 ≥3 或任意 target removed ≥30）；probe.json() 追加 coverEvents/coverNow/rootRebuilds；自动 8s 上报 + visibilitychange hidden 上报。
- **热键（用户 m02306 指定）**：Ctrl+Shift+F = 记录 mark + 立即上报（旧 Ctrl+Shift+Alt+M / Ctrl+Shift+Alt+P 保留）。
- 后端 `admin/RenderProbeController.java`：POST /api/renderprobe（写 build/tmp/renderprobe/probe-*.json + latest.json，>2MB 413 CONTENT_TOO_LARGE，空体 400，保留最近 30 份）、GET /api/renderprobe/latest；HttpReverseProxy.isOwnEndpoint 放行这两个路径。
- 测试：新增 `admin/RenderProbeControllerTest`（5 tests）；全量 ./tools/gtest.sh --offline test → 107 classes / 876 tests / 0 failures / 0 errors / 46 skipped，EXIT=0（build/tmp/full-test-renderprobe3.log）；IDEA build_project 0 problems。
- 4183 已重启（build/tmp/start_play_4183.py）；curl 验证入口页含 data-nori-render-fix 注入（HTML 19791 字节，含 ev.key === "f"、pushProbe("mark")、rootRebuilds）；POST/GET /api/renderprobe 冒烟通过（probe-20261227_030613-916.json）。

**待验证**：用户开 http://127.0.0.1:4183/?renderprobe=diag 复现黑屏，黑屏瞬间/之后按 Ctrl+Shift+F 标记，等 8 秒自动上报后读 build/tmp/renderprobe/latest.json（coverEvents / rootRebuilds / contexts / longFrames）定位是谁的哪个全屏层闪黑。【待用户真机复现】

**备份**：backups/src/main/resources/static/nori-render-fix.js.before-renderprobe2-20261227、backups/src/main/resources/static/nori-render-fix.js.before-renderprobe3-20261227、backups/src/main/java/net/siniplise/noriosbackend/gateway/HttpReverseProxy.java.before-renderprobe-endpoint-20261227、backups/docs/OPEN_QUESTIONS.md.before-renderprobe3-20261227、backups/docs/HANDOFF.md.before-renderprobe3-20261227。

### 后续（2026-12-27 03:15–04:00）：黑屏与黑条均已定位并修复，用户真机验证

**① 动画/页面首载黑屏 = boot-shroud 随桌面壳重挂载重播**
- 机制：打包 NormalApp-Cn6agT0F.js @3265790 的 bet 组件——`const [p, v] = useState(!1); useLayoutEffect(() => { (n != null || r != null) && v(!0); }, [n, r])`（n=世界绑定 di()，r=Xbe() error）；`!p` 时渲染 `<div className="fixed inset-0 bg-zinc-950" style={{zIndex: Wt.CUTSCENE}} initial={{opacity:1}} exit={{opacity:0, transition:{duration:0.6, ease:"easeInOut"}}} />`（key "boot-shroud"，CUTSCENE=100001）。世界绑定就绪后 p 置 true，AnimatePresence 播 0.6s 淡出。桌面壳组件重挂载 → useState 重置 → 黑罩重播淡出 = 整屏黑一下（探针 coverEvents 多次捕捉到该 div，lifeMs≈617）。
- 修复（src/main/resources/static/nori-render-fix.js，默认生效、无参数）：watchShroud() 用 MutationObserver 追踪该类 div——**首次出现保留**（挡新账户登录→ColdOpen 之间的桌面闪现，K5），它第一次被移除后设 shroudDone；之后再次出现即设 `display/opacity/pointer-events none !important`。`?renderprobe=shroud` 保留原样（对照/回退）；`?renderprobe=no-shroud` 全隐藏（旧对照）。
- 用户验证：无参数 4183 下黑屏消失（卡片答「消失了」）。

**② 背景黑条 = 背景 shader `pow(负底数, 4.0)` 产生 NaN**
- 归因（探针 v7/v7.1：hook WebGL shaderSource/attachShader/linkProgram/useProgram/drawArrays/drawElements + readPixels 采样，probe.traceLogs）：bg draw 之后（fb=0 默认帧缓冲、vp=[0,0,1911,933]）暗带点即 (0,0,0,255) 纯黑不透明，参考点 ref=24——说明是 BACKGROUND_SHADER 输出本身坏了（非合成器、非 DOM 层）。
- 根因：Nori.Web 源码 frontend-src/live2d/scene-materials.js:161：`color += vec3(0.1, 0.2, 0.25) * pow(shimmer(uv, time), 4.0) * surfaceMask * 0.4 * auroraAmt;`；shimmer() 值域约 [-0.45, 1.45] 有负值，GLSL `pow(x, y)` 对 x<0 未定义；NVIDIA OpenGL 驱动把它算成 NaN，NaN 传递到 gl_FragColor → 帧缓冲钳成 (0,0,0,1) → 随 time 漂移/变宽/缩小的竖直纯黑带（与 K7/K8 吻合；AMD Vega8 无黑条 = 驱动实现差异；K6 关 GPU 仍有 = 软件光栅同样行为）。
- 修复（nori-render-fix.js，默认生效）：hook WebGLRenderingContext.prototype.shaderSource 与 WebGL2RenderingContext.prototype.shaderSource（installShimmerPatch），把 `pow(shimmer(uv, time), 4.0)` 替换为 `pow(max(shimmer(uv, time), 0.0), 4.0)`；probe.shimmerPatched 计数；`?renderprobe=shimmer-raw` 回退。
- 用户验证（m03192）：「黑条没了」。

**剩余（A6 未完成项）**
- 桌面壁纸黑条：Wallpaper Engine KDE 插件的 QtWebEngine 加载 Steam workshop 本地 index.html（同一份 Nori.Web 前端），不走 4183 的入口页注入 → 同一 shader 问题需另找注入手段（待办）。
- dock 上 system.repair 修复进度条缺失：未修。线索：RepairController（NormalApp@3305186）在 mail.help.read 后 2200ms emitFact system.repaired；app-install-runtime 首次 sync 对已存在 fact 直接置 downloaded，跳过 notDownloaded→downloading→downloaded 的进度动画；详见 build/tmp/render-blackbar-report.md。

**本轮新增备份**：backups/src/main/resources/static/nori-render-fix.js.before-shroud-latch-20261227、backups/src/main/resources/static/nori-render-fix.js.before-shimmer-fix-20261227、backups/src/main/resources/static/nori-render-fix.js.before-default-shroud-20261227、backups/docs/OPEN_QUESTIONS.md.before-render-fix-20261227、backups/docs/HANDOFF.md.before-render-fix-20261227。

---

## Q65 · dock 上 system.repair 修复进度条缺失 = 每次 facts 同步都把桌面壳整壳重挂载（cmd.type=system.setState 误触 jumpEpoch）

**现象**（用户 m1546 三条症状之三）：系统修复（system.repair）时 dock 上该应用的安装/修复进度动画（下载中→进度条→弹跳/红点）完全不出现，图标直接出现。前两条（黑屏、黑条）已修（见上 Q64 后续节）。

**根因（前端因果链，打包版 frontend/assets/NormalApp-Cn6agT0F.js）**：
1. 后端 `LocalArcadeWebSocket.syncFacts` 每轮 facts 变化发一条 `runtime_transition`，其中 `transition.cmd.type = "system.setState"`（改前 :1755）。
2. 前端 qbe 的 `E.onTransition(...)`（@1245312）：`const C = M.cmd?.type === "system.setState"; ... C ? (k && R({silent:!0}), f(), d(P=>P+1)) : (N||A) && R({silent:!1});` —— `d` 是 `jumpEpoch` 的 setState，**system.setState 被当成「剧情跳转」递增 jumpEpoch**。
3. 桌面壳 vV 内层 `b.jsxs(g.Fragment, {children:[...]}, h)` 的 key `h = Uh() = useContext(Fh).jumpEpoch`（@3317678）→ jumpEpoch 每变一次，整个桌面壳（含 boot-shroud、app-install-runtime 等 11 个组件）重挂载。
4. app-install-runtime 的 aGe（@2376250–2380200）在挂载时用 ref 记住「第一次同步」；重挂载把 ref 重置 → 下一次同步见 system.repaired 已存在，直接 `Hc(id,"downloaded")`，跳过 notDownloaded→downloading→downloaded → dock 无进度条/弹跳/红点（对应 v9 探针 dockEvents 无 op=1 条）。
5. 同一 jumpEpoch 还被 Nx（@1255491，d0/Ox 订阅）当「重置已见 facts」的开关：`if (o.current !== r) s.current = null; if (s.current === null) { s.current = new Set(t); return; }` → 每次 jumpEpoch 变化都把已有 facts 设成新 baseline、**不触发 handler** → 正常应弹的 system.repaired 修复 toast、邮件到达 toast、文件恢复 toast、qfr.installed toast、arg.manifold_unlocked 触发等全被静默。
6. 黑屏的来源也是它：boot-shroud 随壳重挂载重播 0.6s 淡出（Q64 已用 latch 兜住症状，本次修根因）。

**修复（后端，最小改动）**：
- `LocalArcadeWebSocket.java:1723` 新增 `static final String FACTS_SYNC_CMD = "system.syncFacts";`（带注释说明）；`:1768` 把 `cmd.put("type","system.setState")` 改为 `cmd.put("type", FACTS_SYNC_CMD)`。前端 `system.setState` 字符串全文件仅 @1245312 一处判断；`CartridgeRuntime.commitState` 在 cmd==null 时合成的 system.setState 无调用方（唯一调用者 syncFacts 传了 cmd）。改后前端走 onTransition 的普通分支 `(N||A) && R({silent:!1})`：facts store replace 有变化时 R 注册刷新（fallback setTimeout(0) → f() 全量重拉 artifactSignal；或 jbe 事件到达 → h(changedArtifactTypes)/f()），jumpEpoch 不变。
- 测试：`LocalArcadeWebSocketArtifactsTest.syncFactsProducesRealTransition` 加断言 `t.path("cmd").path("type") == "system.syncFacts"`。

**行为变化（预期，属原设计）**：jumpEpoch 不再随 facts 变 → d0/Ox 的「fact 到达」回调首次真正触发：修复 toast、邮件到达 toast、文件恢复 toast、qfr.installed toast、arg.manifold_unlocked（y2.trigger() + Z8e(Ett)）、dGe 的 memoryLockdown 钩子 d0(f0/h0, V4)。真实剧情跳转（jumpScenario 未 commit 分支的 `f(), d(w=>w+1)`）仍 bump，保持原来「跳转重置 baseline」语义。nori-render-fix.js 的 watchShroud latch 保留作兜底。

**验证**：IDEA build_project isSuccess、problems []；全量 `./tools/gtest.sh --offline test` 876 tests / 0 failures / 0 errors / 46 skipped，EXIT=0（build/tmp/full-test-facts-sync-cmd.log）；4183 重启（04:19:19 Started），curl / 200 SIZE=49222、/api/terminal/config 正常。**用户真机验证（m03788 卡片按钮「验过了，动画正常」）**：dock 上 system.repair 修复动画正常显示。A6 三症状（黑条、黑屏、修复动画）均已验证通过；仅余桌面壁纸黑条按用户选择「先放着等上游」（见 Q64 后续）。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-facts-sync-cmd-20261227、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-facts-sync-cmd-20261227、backups/docs/OPEN_QUESTIONS.md.before-q65-20261227、backups/docs/HANDOFF.md.before-q65-20261227。

---

## Q66 · 依赖安全：Bouncy Castle 传递依赖 4 条 CVE → constraints 钉到 1.87；Dependabot 的「1 high」是已删除的旧 ws

**背景**：推送 4dd1e0a 时 GitHub 提醒「1 vulnerability on default branch (1 high)」。dependabot 页面需登录（无 gh CLI）不可读，用户 m03968 确认看到的是 ws 那条；查证 ws 是已删旧依赖残留（见下）。另按实际解析版本查 OSV，Java 运行期依赖里 Bouncy Castle 命中 4 条（来源 dashscope-sdk-java:3.0.2 的传递依赖：bcprov-jdk18on 1.80→1.80.2、bcpkix-jdk18on 1.80、bcutil-jdk18on [1.80,1.81)→1.80.2）。用户 m03991 在卡片 bc-vuln-next 选 upgrade。

**命中（OSV querybatch，按实际解析版本）**：
- GHSA-9pwp-9qqc-pr26 / CVE-2026-8763 CRITICAL — bcprov-jdk18on < 1.85（Name Constraints bypass）
- GHSA-cggx-vw4r-j93f / CVE-2026-12860 HIGH — bcprov-jdk18on < 1.85（RSA PKCS#1 验签）
- GHSA-qp49-qgx5-5m26 / CVE-2026-13506 HIGH — bcprov-jdk18on < 1.85（Lazy ASN.1 sequence）
- GHSA-wg6q-6289-32hp / CVE-2026-5588 MODERATE — bcpkix-jdk18on 1.49–<1.84

**修复**：build.gradle.kts 的 dependencies 里（gson 之后）加 constraints：bcprov-jdk18on / bcpkix-jdk18on / bcutil-jdk18on 均钉到 1.87（Maven Central 当前最新，修复线 bcprov 1.85 / bcpkix 1.84）；dashscope-sdk-java:3.0.2 保持不动。

**验证**：IDEA mcp__idea__build_project → isSuccess true、problems []；`./tools/gtest.sh --offline -q dependencies --configuration runtimeClasspath` → build/tmp/deps-after.txt 显示三件均实际解析到 1.87（bcprov/bcpkix 行里旧声明 1.80 与解析后 1.87 同现属正常）；全量 `./tools/gtest.sh --offline test` → BUILD SUCCESSFUL，876 tests / 0 failures / 0 errors / 46 skipped，EXIT=0（build/tmp/full-test-bc-187.log）。

**ws 那条（非当前隐患）**：用户 m03968 答看到的是「ws：通过无限自动 pong 响应实现内存耗尽的 DoS」= GHSA-37g9-w4hg-h9qr / CVE-2026-140009（ws 8.0.0–<8.23.0，WebSocket 协议 ping/pong 控制帧，非 ICMP；只要端口连得上就能触发）。仓库 HEAD 无任何 package.json；历史 16fed5e（2026-10-31）引入的 tools/golden/package.json（ws ^8.22.0）+ tools/golden/package-lock.json（ws 8.22.0）已在 fb29f26「chore: 清理 node 时代工具与残留（归档到 backups/node-era-cleanup-20261225）」删除并已在 origin/main。→ 建议用户在 GitHub Dependabot 页面 Dismiss（Vulnerable code not used）或等自动刷新。

**备份**：backups/build.gradle.kts.before-bouncycastle-1.87-20261231、backups/docs/OPEN_QUESTIONS.md.before-q66-20261231、backups/docs/HANDOFF.md.before-q66-20261231。

---

## Q67 · 《一些发现，关于算力上限》邮件过早出现 → 已修（2026-12-31）：改由「算力值首次抵达当前算力上限」触发（`compute.at_cap`）

**发现（用户 m04589）**：游戏内《一些发现，关于算力上限》（`mail.cap_hint`）邮件出现过早；应为第一次抵达「算力上线」后的几秒内发出。

**现状机制（修复前）**：
- 邮件定义（世界包 `live_world_pack.json` 的 `mail_artifacts[2]`）：`id=mail.cap_hint`、`read_fact=mail.cap_hint.read`、subject「一些发现，关于算力上限」，正文从「Nori 的算力读数好像停在一个……整数上」说起（暗示算力被人为限制 / 弗图姆曾攻击）。
- 本地后端把 `mail.cap_hint.unlocked` 挂在读信链路上：`src/main/java/net/siniplise/noriosbackend/content/ArtifactHooks.java:252-256` 的 `readExtraTable()`：`m.put("mail.act2_hinge.read", List.of("pulse.phase_2", "driftnet.phase_mid", "mail.cap_hint.unlocked"))`。玩家一读《你还好吗？》（`mail.act2_hinge`），本地立即补发 `mail.cap_hint.unlocked`，邮件随之下发；类注释（`ArtifactHooks.java:58-59`）写「官方包里没有独立节奏，只在 `act2_hinge` 被读时一起发」。
- 所以现在到达时刻 = 读 `mail.act2_hinge` 的瞬间，比「第一次抵达算力上线」早。

**期望（已确认）**：算力值第一次涨到上限后几秒发出——用户卡片 q67-cap-moment 选 `compute-full`（「算力值第一次涨到上限后几秒」）；用户 m04826 补充「首次算力上线在1.00e10, 后根据fact逐步提升到1.00e35, 正确的应该对应当前算力，而不是固定的1.00e10，有可能在第一次达到上线的时候已经把上线推到了1.00e15,1.00e20等更高的值」。所以判定必须按**当前 facts** 算上限，不能写死 1e10。

**修复（2026-12-31）**：
- 前端算力上限公式（NormalApp-Cn6agT0F.js）：`Lj` = 1e10 × 10^orders，orders 累加 `arg.seal_released` / `arg.cult_truth` / `arg.gestures_complete` 各 5、`arg.honeypot_access` 10；`arg.manifold_unlocked` → ∞；`arg.memory.shown` → 0；`computeCap.activeWhen`（默认 `compute.initialized`）未满足 → ∞。
- 后端照抄为 `LocalArcadeWebSocket.computeCap(Set<String> facts)`（static，包内可见，测试直接钉公式）。
- 算力值来源：客户端每 5 秒发 `idle.sync`，`maxCompute = maxComputeThisRun`（本局算力最高值）。`LocalArcadeWebSocket.setMaxCompute` 更新后新增 `noteComputeCapReached()`：`maxCompute >= computeCap(knownFacts)` 且 `knownFacts` 不含 `compute.at_cap` ⇒ `observer.acceptServerFact("compute.at_cap")`（log「arcade: 算力值 {} 首次抵达当前上限 {} ⇒ compute.at_cap」）；每次 `idle.sync` 都复查（不只在算力变大时）。换账号/新局 `resetFacts` 自然重置。
- `StoryBeats.TABLE` 新增：`Beat.of("mail.cap_hint.unlocked", "compute.at_cap", 3000, "算力值首次抵达当前算力上限后 3s ⇒《一些发现，关于算力上限》", f -> f.has("compute.at_cap"))`（22 条规则 / 21 个 fact）。
- `ArtifactHooks.readExtraTable()` 的 `mail.act2_hinge.read` 附带列表去掉 `mail.cap_hint.unlocked`（剩 pulse.phase_2、driftnet.phase_mid）。
- 附带效果：前端 QfrDock 的 `qfr.header.stalled`（when `compute.at_cap`）现在能亮「算力达到上限；增长停止。」——此前没人 emit 这个 fact。

**测试**：StoryBeatsTest（tableIsSane 22 条/21 fact；capHintAfterReachingCap：读 hinge 不提前发，compute.at_cap 后 12999ms 空、13000ms 发；capHintNeedsCapFact）、ArtifactHooksTest（readExtras 只剩两条；capHintNotWithAct2Hinge；extrasOnlyWhenMainPresent 只剩 driftnet.phase_mid）、LocalArcadeWebSocketComputeCapTest（1e10 / 1e15 / 1e20 / 1e35 / ∞ / 0）。全量测试结果见 HANDOFF。

**待验证（真机）**：
1. 新账号跑到算力第一次顶到上限：确认《一些发现，关于算力上限》在顶到后约 3 秒出现，读《你还好吗？》不再提前带出这封。
2. 上限被 facts 提前抬高的情况（顶到 1e10 前已有 `arg.seal_released` ⇒ 上限 1e15）：应等算力真到 1e15 才发。
3. `idle.sync` 每 5s 一次 ⇒ 最坏晚 ~5s + 3s 定时，属可接受。

**同类**：`StoryBeats.java:91-94` 的 `mail.help.unlocked`（算力开启 ⇒ 第一封求助邮件《请帮帮我》）2026-09-27 就被报过「没开算力就解锁，邮箱里躺着不该出现的信」，同属「邮件触发时机」一类。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q67-20261231、backups/docs/HANDOFF.md.before-q67-20261231。

### Q67 二次修（2026-12-31）：判定改用「当前算力」，不再用本局最高值

**现象（用户 m06341 / m06381 / m06403）**：算力只有 2（还没加算力），读剧情时《一些发现，关于算力上限》照样弹出；新用户安装后归档区（`RSRCH-COLD-VOL`）直接解锁了 10 个文件（应 0 个，算力为 0）。

**根因**：
- 一次修用的是 `idle.sync` 上报的 `maxCompute = maxComputeThisRun`（**本局历史最高**，不是当前算力）；前端 `idle.run:*` 状态持久化在浏览器 localStorage（按 origin 共用，跨账号不隔离），旧账号/旧局残留的 `maxComputeThisRun = 1e25` 被新账号沿用。
- 日志证据（build/tmp/play-4183.log）：`22:03:07 arcade: 算力上限 -> 1.0E25`（setMaxCompute 记下的其实是最高值）→ `22:11:12` 10 条 `arcade: 归档恢复 recover.*（算力 1.0E25 ≥ …）` → `22:11:29 arcade: 算力值 1.0E25 首次抵达当前上限 1.0E10 ⇒ compute.at_cap`。
- `resetFacts`（换账号/读档）只换 facts，没清算力 → 换账号后旧高值继续生效。

**修复**：
- `src/main/resources/static/nori-render-fix.js` 新增常驻块（不依赖 `?renderprobe`）：包 `WebSocket.prototype.send`，发出 `manifold.command.request / idle.sync` 帧时把 `window.idle.state().state.compute`（**当前算力**）写进 `payload.compute`。
- `LocalArcadeWebSocket.java`：新增 `private volatile double currentCompute = -1` 与 `activeCompute()`（**只认 currentCompute**）；`setMaxCompute` 读 `compute` 字段（`source.compute` / `variables.idle.compute` / `idle.compute`），`activeCompute()` 用于 `recovered(Gate)` / `runRecovery()` / `noteComputeCapReached()`；`resetFacts` 清 `maxCompute = -1; currentCompute = -1; recoverLast = 0;`。`maxCompute` 仍记录（prestige 回显用），不再参与判定。
- 新测试 `src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketComputeLiveTest.java`（3 用例）：当前算力 2 + maxCompute 1e25 ⇒ 不恢复、不补 compute.at_cap；当前算力 1e6 ⇒ recover.gate_a、1e10 ⇒ compute.at_cap；resetFacts 后旧客户端只报 maxCompute 也不触发。
- 行为变化：没带 `compute` 的旧客户端（旧缓存）暂时不会触发「抵达上限」和阈值恢复，刷新拿到新注入脚本即恢复——刻意不做 maxCompute 兜底，否则误弹又回来。

**验证**：IDEA build_project isSuccess / problems []；`./tools/gtest.sh --offline test`（build/tmp/full-test-compute-live2.log）；4183 重启后请用户真机确认：算力只有 2 时不再弹算力信、新号归档区 0 解锁；算力真到上限时才弹。

**备份**：backups/src/main/resources/static/nori-render-fix.js.before-q67-compute-live-20261231、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q67-compute-live-20261231、backups/docs/OPEN_QUESTIONS.md.before-q67-compute-live-20261231、backups/docs/HANDOFF.md.before-q67-compute-live-20261231。

## Q68 · 启动脚本（start.sh / start.ps1 / start.bat）待实机测试

**发现（用户 m04660「登记,脚本待实机测试」）**：启动脚本三件套已在本地提交（e52619c、d3bc4db），但还没在真实环境里走完整流程，尚待实机测试。

**已验（仅本机 CachyOS）**：
- `start.sh`：`bash -n` 通过；在 /tmp 沙盒（stub tools/gtest.sh / gradlew、复制默认配置）跑过菜单、字段保存、备份、.env 0600 写入、脱敏查看、端口校验、执行位丢失自动 `chmod +x`、无 java 的 PATH 下 JDK25 优先、开发版启动（args=`--offline bootRun`、JAVA_HOME=JDK 25）；菜单 8 的 JDK 引导能进能出。

**待实机测试 / 待验证**：
1. `start.sh` 在 Debian / Ubuntu / Arch / Mint 的真实终端里完整走一遍：菜单 → 填 BaseURL / API key / Inworld / 百炼 → 保存 → 启动开发版（Gradle bootRun）→ /api/terminal/config 有响应。
2. `start.ps1` / `start.bat`：本机无 pwsh / powershell，只做过静态检查（括号/引号配对、UTF-8 BOM），**未在 Windows 实机运行**；需在 Windows PowerShell 5.1 与 PowerShell 7 各跑一次：菜单显示中文不乱码、`.env` 写入、`gradlew.bat --offline bootRun` 启动、Java 检测与下载引导。
3. 首次使用（无 config/nori-backend.json、无 .env）的引导路径：创建默认配置、备份命名、密钥不进 JSON。
4. 实机 Windows 上 `start.bat` 的 `chcp 65001` 与 `where pwsh` 分支。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q68-20261231、backups/docs/HANDOFF.md.before-q68-20261231。



## Q69 · 终端拟真需要进一步开发：伪造故障 / Nori 彩蛋（不要明说「视觉效果」）

**发现（用户 m04954「登记,终端拟真需要进一步开发」）**：游戏内终端现在的拟真只到「命令有输出」这一层，下一步要往「伪造故障」和「Nori 彩蛋」方向做，并且**不要明说是视觉效果**，而是把结果包装成真实的系统故障或 Nori 的反应。用户举例：

- `rm` 或 `reboot` → 提示「文件系统响应超时」或「系统未回应」；
- `umount /XXX` → 失败提示；
- `sudo rm -rf /*` → 终端返回 `** Nori拒绝了你的请求 **`，同时让 Nori 说点什么。

**诉求要点**：
1. 文案口吻是「机器真的出了问题 / Nori 真的出手了」，禁止出现「视觉模拟」「不会真的重启」这类破坏沉浸的说明；
2. 故障类命令要有等待感（超时、未回应），不是瞬间报错；
3. 破坏性命令（如 `sudo rm -rf /*`）由 Nori 拦截，终端输出 `** Nori拒绝了你的请求 **`，并让 Nori 通过自己的渠道说一句话；
4. 真实存在的命令语义（`ls`/`cat`/`systemctl`/`ssh`/`ping` 等）保持现状，不动。

**现状机制（代码位置）**：
- 终端模块：`src/main/resources/static/terminal/TerminalWindow.js`（1833 行），经 `src/main/java/net/siniplise/noriosbackend/gateway/LocalStaticHandler.java:84-85` 的 `OVERRIDES`（`/assets/TerminalWindow-Hb4yqnNK.js` → `static/terminal/TerminalWindow.js`）同 URL 覆盖上游模块；配置走 `TerminalConfigController`（`/api/terminal/config`、`/api/admin/terminal/config`）。
- 命令分发：`async function Fe(e, t)`（`TerminalWindow.js:1625` 起，`switch (i.toLowerCase())` 按首词分发）；`default: return false` 交给外层兜底。
- 目前**没有** `rm`、`umount` 的专门处理，也**没有**「Nori 拒绝」这类机制。
- 已带「视觉模拟」字样、需要一并改口的地方：
  - `toyCommand` 的 `reboot` / `shutdown` / `poweroff`（`TerminalWindow.js:1526-1535`）：「（需要 sudo 提权；视觉模拟，不会真的重启）」「视觉模拟：已向系统发送 … 指令（不会真的重启）。」；无 sudo 时回 `Failed to reboot: Interactive authentication required.`
  - `suCommand`（`TerminalWindow.js:1568-1573`）：「切换到 X（视觉模拟）。输入 exit 返回。」
  - `help` 文案（`TerminalWindow.js:648`）：`["sudo <cmd> / su", "提权（视觉模拟，提示符变金色）"]`
- `sudoCommand`（`TerminalWindow.js:1543-1567`）：临时置 `e.elevated = true`，再走 `toyCommand` 或 `Fe(e, a.join(" "))`。
- `toyCommand` 之前的 `help`/`clear`/`ssh`/`ls`/`cd`/`cat`/`open`/`download` 等均为真实逻辑（文件树来自后端，NAS 走 `nas.*` 指令）。

**待明确（定稿前要问用户或看真机）**：
1. 要做的命令清单与触发条件：是否全部做，还是只做用户举例的 `rm` / `reboot` / `umount` / `sudo rm -rf`；是否与剧情进度（facts）挂钩、是否要随机化（同一命令有时正常有时故障）。
2. 「让 Nori 说点什么」走哪条渠道：终端内文本 / Nori 聊天 / 语音（TTS）/ 系统通知 toast，还是组合。
3. `rm` 的目标是终端文件树里真实存在的文件（`/work`、`/personal`、NAS 文件）时，是拒绝、报超时，还是真的删（若删，是否影响剧情/文件系统状态）。
4. `umount` 的参数如何判定（只认 `/XXX` 形式，还是任意挂载点）；报错文本用 Linux 原味（如 `umount: /xxx: target is busy.`）还是自定义。
5. 故障命令是否要加延迟（几百毫秒到数秒）来制造「超时/未回应」的体感；是否要允许中断（Ctrl+C）。
6. 现有三处「视觉模拟」字样是否一并替换成系统口吻（属于本次范围还是单独做）。

**状态**：已实现（2026-12-31）——故障口吻等待感、Nori 拦截与发言、去「视觉模拟」措辞已落地；待用户真机验证。

### 实现（2026-12-31）

- **去「视觉模拟」**：Q71 重写时已清掉全部残留（grep 全文件/全后端零命中）；`help` 提权行改为系统口吻，`su` 不再提「视觉模拟」，`reboot/shutdown/poweroff` 不再提「不会真的重启」。
- **等待感**：新增 `fakeWait(ms)`（150ms 步进，`cmdInterrupted` 由 Ctrl+C 置位，每条命令开始时重置），故障响应先等再报错，期间可 Ctrl+C 打断。
- **reboot / shutdown / poweroff（有提权时）**：先打 `<cmd>: 正在通知 systemd 切换目标...`，等 1.5s，再报 `<cmd>: 系统未回应（systemd 总线无响应）`；无提权时保持原 `Failed to reboot: Interactive authentication required.`。
- **Nori 拦截**：`rm` 的递归删根（`/`、`/*`、`/.`、`/..`，含 `sudo rm -rf /*`）在 `rmCommand` 最前被 `isRootWipe` 识破 → 终端输出 `** Nori拒绝了你的请求 **`，并调 `noriSpeak`：终端里打一行青色 `Nori: …`，同时发 WS 命令 `nori.say` 让这句进 chat 卡带气泡 + 语音队列（`** Nori拒绝了你的请求 **` 为逐字文案）。
- **后端 `nori.say`**（`LocalArcadeWebSocket`）：`commandResponse` 新增分支 `nori.say` → `noriSay(payload)`：空串忽略、>200 字截断、`observer.enqueue(SpeechQueue.Line("nori_say_"+n,0,1,t,"neutral"))` + `pushGameLine(t)`，回 `{ok:true,result:{spoken:bool}}`。
- **rm 真实文件故障**：普通 `rm` 命中由工件构建的节点（非 virtual），或目标是 `/home/<用户>`、`/home`、`/mnt/RSRCH-COLD-VOL` 及家目录四个剧情文件夹（桌面/下载/文稿/图片）时，等 0.9s 后报 `文件系统响应超时`，不删；virtual 文件仍正常删。
- **umount**：`/mnt/RSRCH-COLD-VOL` 先打「正在卸载...」等 0.9s 后报 `umount: /mnt/RSRCH-COLD-VOL: 文件系统响应超时`；`/`、`/home`、`/boot` 等 0.5s 后 `target is busy.`；其余 `not mounted.`。
- **改动文件**：`src/main/resources/static/terminal/TerminalWindow.js`（常量 `NORI_REJECT_MSG`/`FS_TIMEOUT_MSG`/`SYS_NO_RESPONSE_MSG`、`cmdInterrupted`、`fakeWait`、`noriSpeak`、`isRootWipe`、`noriReject`；`ae.interrupt()` 置位；REPL 重置；`reboot/shutdown/poweroff`、`rmCommand`、`umountCommand` 改造）；`src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java`（`nori.say` 分支 + `noriSay` + `noriSaySeq`）；`LocalArcadeWebSocketChatHooksTest` 加 `noriSayPushesAgentBubble`。
- **验证**：`node --check` 通过；IDEA build_project isSuccess/problems []；全量 `./tools/gtest.sh --offline test` → 923 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q69.log）；4183 重启（bootRun pid 903056，HTTP 200），覆盖脚本含 `Nori拒绝了你的请求`。
- **待用户真机验证**：`sudo rm -rf /*` 出 `** Nori拒绝了你的请求 **` + Nori 台词（终端 + 聊天气泡）；`rm` 家目录剧情文件夹报文件系统响应超时且不删；`sudo reboot` 等 1.5s 报系统未回应；`umount /mnt/RSRCH-COLD-VOL` 报超时；`sudo rm -rf /home/<用户>/下载` 不删。
- **备份**：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q69-fake-fault-20261231、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q69-nori-say-20261231、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketChatHooksTest.java.before-q69-nori-say-20261231、backups/docs/OPEN_QUESTIONS.md.before-q69-fix-20261231、backups/docs/HANDOFF.md.before-q69-fix-20261231。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q69-20261231、backups/docs/HANDOFF.md.before-q69-20261231。

## Q70 · 终端拟真偏差：su 语义、文件树 Unix 化、归档卷挂载与权限（RSRCH-COLD-VOL）

**发现（用户 m04994）**：用户逐条报了游戏内终端拟真的偏差：

1. **su 用法不对**——现在把它当成 Super User（免密提权）了；man 里写的标准用法是 `su [options] [-] [user|UID [argument...]]`；
2. **文件树不对**——现在 `/` 下直接是四个文件夹，应改成 Unix 样式，含 `/dev`、`/bin`、`/lib`、`/home` 等；
3. **`~` 应指向 `/home/<配置里写的用户名>`**（配置 = `terminal.user`，当前 `researcher001`）；
4. **归档区 RSRCH-COLD-VOL 应挂在 `/mnt/RSRCH-COLD-VOL`**；
5. **未安装 QFR9000 之前 RSRCH-COLD-VOL 不应可访问**：`ls` 或 `cd` 时提示「未知文件系统」；
6. **未解密的文件应提示 permission denied**，root 也 denied；
7. **补全命令**，如 `rm`、`mkdir` 等；
8. **添加 `nano`、`nvim`、`vim` 编辑器**。

**现状机制（代码位置）**：
- 终端模块 `src/main/resources/static/terminal/TerminalWindow.js`，经 `src/main/java/net/siniplise/noriosbackend/gateway/LocalStaticHandler.java:84-85` 的 `OVERRIDES` 覆盖上游 `/assets/TerminalWindow-Hb4yqnNK.js`。
- 文件树数据源：`se(e)`（`TerminalWindow.js:18`）=`J(await Z(e, {artifactType:"file"}))`，tree 模块 `frontend/assets/tree-BwnCy3ce.js` 第一行 `const m = ["下载","文稿","图片","桌面"]`——根下固定就是这四个文件夹（即用户说的「四个文件夹」），没有 `/dev`、`/bin`、`/lib`、`/home` 等 Unix 目录。
- 文件系统适配层 `M(e)`（`TerminalWindow.js:422-446`）：`list(r)` 用 `z(await t(), W(r))` 找目录，返回 folders（kind dir）与 files（kind file）；`readText` 只在 `kind !== "text"` 时报「二进制文件，请用 open 打开」，否则「没有那个文件或目录」。**没有任何权限/解密判断**（未解密文件也能读）；`W(e)`（`:413`）去前导 `/`，`N(e,t)`（`:416`）解析文件。`~` 无展开逻辑（`rg "~"` 只命中终端转义序列），`env` 里 HOME 只是显示 `/home/${ident.user}`（`:1449`）。
- 归档区 RSRCH-COLD-VOL：世界包 `live_world_pack.json` 的 `file_artifacts` 共 46 个，其中 34 个 `display_path` 前缀 `RSRCH-COLD-VOL/`（另 6 个 `文稿/`、6 个 `下载/`）；它现在作为根下文件夹露出，没有挂到 `/mnt/…`；也没有「未安装 QFR9000 → 未知文件系统」的门。QFR9000 归一化见 `WorldPack.java:247`（`QFR-9000.exe` / `qfr_9000` → `qfr9000`）；归档卷按算力恢复见 `docs/EXIT_4173.md:149`（runRecovery + FILE_GATE，必须先 qfr.installed）。
- su：`suCommand(e, a)`（`TerminalWindow.js:1568-1573`）：`const target = a.find((x) => !x.startsWith("-")) || "root"; e.elevated = true; e.elevatedUser = target; e.editor.println(`切换到 ${target}（视觉模拟）。输入 exit 返回。`);`——不校验密码、直接置 elevated，等价于把 su 当 Super User；`sudoCommand`（`:1543-1567`）把 `-i`/`-s`/`su` 或任意 `-` 开头的参数也当提权；`argComplete` 的 su 候选（`:1615`）为 `["root","nori"]`；help 文案（`:648`）「sudo <cmd> / su | 提权（视觉模拟，提示符变金色）」。man 命令（`:1468-1484`）现在对任何目标只输出通用模板 `SYNOPSIS ${target} [OPTION]...`，并不含真实的 su 用法。
- 命令表（`:530-559`）：`ls cd cat open download ssh sudo su reboot shutdown poweroff pwd echo systemctl journalctl pacman fastfetch ping ip lsblk lscpu history env which man` 等；**没有 `rm` / `mkdir` / `touch` / `cp` / `mv` / `nano` / `nvim` / `vim`** 等。

**待明确（修复前要定）**：
1. Unix 目录树画到什么程度：`/dev /bin /lib /home /etc /usr /var /tmp /mnt /proc` 等是都放占位目录/文件，还是只放有内容的；现有 4 个文件夹（下载/文稿/图片/桌面）在 Unix 化后放哪（如 `/home/<user>/` 下）？
2. `~` 依 `terminal.user`（config 的 terminal.user）还是 `$HOME`；`su` 换用户后 `~` 是否跟着换。
3. RSRCH-COLD-VOL 挂在 `/mnt/RSRCH-COLD-VOL` 后：根下是否不再出现原名文件夹？「未知文件系统」的精确文案与判定依据（依据事实 `qfr.installed` 还是 qfr9000 安装事实）。
4. 未解密文件 permission denied：依据 facts（文件的 `unlockedFact` / 当前已知 facts）还是文件自身「已解密」状态；提示文案（如 `cat: xxx: Permission denied`），root（elevated）也 denied。
5. 补全命令的清单：`rm`、`mkdir` 等是否真的改文件树（还是只做输出）；「进一步补全」是否包括 `touch/cp/mv/chmod/chown/ln/du/df/find/grep/wc/head/tail/tar/ps/kill/curl/wget/dd/mount/umount` 等。
6. `nano` / `nvim` / `vim` 编辑器：是否真的可编辑文件树里的文件并写回 state，还是编辑器样式只读查看；保存/退出键与终端输入接管怎么处理。

**关联**：与 Q69（终端拟真进一步开发：伪造故障 / Nori 彩蛋、禁「视觉模拟」字样）同属终端拟真；Q69 的三处「视觉模拟」文案（`:648`、`:1531-1533`、`:1570`）在 su 语义改动时会一并涉及。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q70-20261231、backups/docs/HANDOFF.md.before-q70-20261231。


**补记（2026-12-31，用户 m05728）**：`lscpu` 三级缓存数值太小——现为 L1d 8 MiB / L2 128 MiB / L3 512 MiB，应为 **L1 16GiB、L2 128GiB、L3 512GiB**（随 Q71 终端改造一起改，2026-12-31 已改）。

**状态**：已实施（2026-12-31，Q70 的 su / 文件树 / 挂载 / 权限 / 编辑器与 Q71 定稿一起落地，见 Q71「状态」段；待用户真机验证）。

## Q71 · 终端拟真设计定稿（Linux 目录树 / 子卷挂载 / 写入拒绝 / 权限 / 编辑器）+ npkm 与下载进度条

**发现（用户 m05076、m05111、m05132）**：用户给出一版终端拟真定稿要求，并要求先登记、暂不动代码（m05097「等我在整理一点」）。

### 一、定稿设计（m05076）

> 目录树就按照现在Linux的文件1:1,旧的桌面,下载,文稿,图片放/home/用户名/,systemrepair之前命令行所有跟文件挂钩的命令返回故障,提示/home子卷挂载失败(Btrfs),system repair之后其他正常,归档区挂载点初始/mnt/RSRCH-COLD-VOL,没安装QFR9000之前提示未知文件系统,安装QFR9000之后提示qsfs(Quantum Secure File System量子安全文件系统,对应QFR9000量子文件恢复仪),已破解的文件cat/bat/vim正常,当:wq或者CTRL+S的时候提示文件系统拒绝写入请求(包括root,是文件系统层面的问题,跟权限没关系,归档区的文件所有者统一researcher001不变,接入控制台.exe有x执行权限)

逐条：

1. **目录树**：按现在的 Linux 文件树 1:1 做（含 `/dev`、`/bin`、`/lib`、`/home`、`/etc`、`/mnt` 等，不再把四个文件夹直接放在 `/` 下）。
2. **旧四个文件夹**（桌面、下载、文稿、图片）放到 `/home/<用户名>/` 下；用户名取 `terminal.user`（当前 `researcher001`）。
3. **system.repaired 之前**：所有与文件挂钩的命令都返回故障，提示 `/home` 子卷挂载失败（Btrfs）；system repair 之后恢复正常。
4. **归档区挂载点**：初始 `/mnt/RSRCH-COLD-VOL`；未安装 QFR9000 前访问提示「未知文件系统」；安装 QFR9000 后提示 `qsfs`（Quantum Secure File System，量子安全文件系统，对应 QFR9000 量子文件恢复仪）。
5. **已破解的文件**：`cat`/`bat`/`vim` 正常；编辑保存（`:wq` 或 Ctrl+S）时提示「文件系统拒绝写入请求」——包括 root，属文件系统层面，与权限无关。
6. **所有权/权限**：归档区文件所有者统一 `researcher001`；`接入控制台.exe` 带 x 执行权限。

### 二、npkm（m05111）

> pacman改名npkm(NoriOS PacKage Manager),添加虚拟文件/etc/npkm.conf和/etc/npkm.d/,按照pacman的样子,并且让npkm.conf实际可用(跟随账户世界)如在Misc添加ILoveCandy可开启吃豆人动画,并且加入真正交互的安装流程,如npkm -S example之后安装软件包可输入y/n确认

逐条：

1. `pacman` 改名为 `npkm`（NoriOS PacKage Manager）。
2. 新增虚拟文件 `/etc/npkm.conf` 与 `/etc/npkm.d/`（按 pacman 的配置样式组织）。
3. `/etc/npkm.conf` 要真正生效，并且**跟随账户世界**（每个账户/世界各自的配置）；例如 Misc 段加 `ILoveCandy` 可开启吃豆人动画。
4. `npkm -S <包名>` 走真正交互的安装流程：列出将要安装的包后等待 `y/n` 确认。

### 三、下载动画（m05132）

> 以及下载动画,让进度条跑到头,而不是现在固定的样子

终端 `download` 的进度动画要真正走到 100% 收尾，而不是固定形态。

网速按 **40~85 GiB/s** 计（m05140）。

### 现状机制（代码位置）

- `src/main/resources/static/terminal/TerminalWindow.js` 经 `LocalStaticHandler.java:84-85` 的 `OVERRIDES` 覆盖 `/assets/TerminalWindow-Hb4yqnNK.js`；文件树适配层 `M(e)`（:422-446）、`suCommand`（:1568-1573）、pacman 在 `runPacman`（:1200）与 `toyCommand` 的 `pacman` 分支（:1371）、命令表（:530-559）。
- 文件树来源 `se(e)`（:18）取自 artifactType:"file" 的 tree（根下固定四文件夹），详见 Q70。
- 已有事实名：`system.repaired`、`qfr.installed`（QFR9000 安装）、`file_artifacts` 的 `unlockedFact`。

**关联**：Q70（终端拟真偏差）、Q69（伪造故障 / Nori 彩蛋，去「视觉模拟」字样）。

**状态**：已实施（2026-12-31，改 `src/main/resources/static/terminal/TerminalWindow.js`，本地提交，未 push；待用户真机验证）。落地内容：

- VFS（`M(e,s)` 替换旧适配层）：根按 Linux 1:1（/bin /boot /dev /etc /home /lib /lib64 /media /mnt /opt /proc /root /run /sbin /srv /sys /tmp /usr /var）；桌面/下载/文稿/图片挪到 /home/<用户名>/；`/mnt/RSRCH-COLD-VOL` 在未 `qfr.installed` 前访问（ls/cd/cat/stat/mount）报「未知文件系统类型」，装了报 qsfs（`/proc/filesystems`、`/etc/fstab`、lsblk -f、mount、df 同步）；归档区 owner 统一为账户用户名，`接入控制台.exe` 带 x 权限（`-rwxr-xr-x`）。
- `system.repaired` 门控：未修复时文件相关命令（ls/cd/cat/open/download/bat/vim…）统一报 `/home 子卷挂载失败（Btrfs）`；修复后恢复。
- 权限：归档区/未解密文件（cipher 且无正文）读、cat、open、编辑器一律 `Permission denied（文件尚未解密，root 也被拒绝）`；写：归档区、/proc、/sys、/dev、/boot 报 `文件系统拒绝写入请求：只读文件系统（root 也不例外）`；/etc、/root root-only；他人 /home 目录只读。
- 新命令：bat、less、more、head、tail、wc、grep、find、tree、du、stat、file、rm、rmdir、mkdir、touch、cp、mv、chmod、chown、mount、umount、blkid、nano、nvim、vim、vi（`rm/mkdir/touch/cp/mv` 真改虚拟文件层，保存在会话内）。
- 编辑器：vim/nvim/vi 支持 i/a 插入（逐行输入，单独一行 `.` 结束）、:w / :q / :wq / :q! / :x / :e；nano 逐行输入 + 「保存并退出? (y/n)」。写归档区失败按文件系统拒绝：vim 报 `E212: 无法打开或写入文件 '<abs>': 文件系统拒绝写入请求：只读文件系统（root 也不例外）`，不退出；nano 报 `[ Error writing <abs>: 文件系统拒绝写入请求：只读文件系统（root 也不例外） ]` 并留在编辑器。Ctrl+S 触发保存、Ctrl+X 退出。
- su 按 man 语义：`su [选项] [-] [用户|UID [参数...]]`（-l/--login、-c/--command、-s、-m/-p、--help、--version），无效选项/未知用户报错；无参或 - 切 root；`exit` 恢复切换前身份与 cwd；sudo 去「视觉模拟」措辞；reboot/shutdown/poweroff 文案去「视觉模拟」。
- npkm：pacman 改名 npkm（NoriOS PacKage Manager）；`/etc/npkm.conf`（[options] HoldPkg/Architecture/CheckSpace/ParallelDownloads/Color/#ILoveCandy、[core]/[extra] Include）与 `/etc/npkm.d/core.conf`、`/etc/npkm.d/extra.conf` 进虚拟文件系统，可用 vim/nano 改并保存在 localStorage（key `nori:npkm.conf:<用户>`，跟随账户世界）；`#ILoveCandy` 行注释/取消即开关吃豆人进度动画；`npkm -S <包>` 列出包并 `:: Proceed with installation? [Y/n]` 等 y/n（空回车=Y，n 取消，--noconfirm 跳过），其余 -Syu/-Ss/-Si/-Q/-R/用法均改 npkm 文案；输入 pacman 会提示「pacman 已改名为 npkm」。
- 下载：终端 `download` 加进度条动画，随机 26 帧走到 100%，速度显示 40~85 GiB/s，完成后再真正发起下载。
- lscpu 三级缓存（m05728）：L1d 16 GiB (256 instances) / L2 128 GiB (256 instances) / L3 512 GiB (16 instances)。
- **修订（用户 m05927）**：全终端不再出现 arch 字样——/etc/npkm.d/*.conf 的 Server 改 .../os/x86_64、/etc/os-release 的 ID_LIKE=norios、npkm.conf 的 Platform = auto、npkm -Si 与 lscpu 的 Platform 行；npkm 配置仍照 pacman 样式；仅保留输入 pacman 时的改名提示。
- **修订（用户 m05944）**：vim/nvim/vi 重写为全屏编辑器——raw 按键直通（onData 顶部 if (this.onKey)）、行号 + ~ 空行 + 状态行（-- INSERT -- / 消息）+ 命令行；normal/insert/command 三态，支持 i/a/I/A/o/O、h/j/k/l、0/^/$、x/D/dd/g/G/gg、方向键、Esc、Ctrl+S 保存、Ctrl+X 保存退出、:w :q :wq :wq! :x :e :e! 与行号跳转；脏文件用 :q 报 E37: 有未保存的修改 (加 ! 强制退出)，未知命令报 E492，写入失败报 E212: 无法打开或写入文件 '<abs>': <error> 且留屏；中文按双宽计算光标列。
- **修订（用户 m05969）**：每个目录都放骨架文件（unixSkeletonFiles(e)，二进制条目用 sizeBytes）：/boot（vmlinuz-linux、initramfs-linux.img、initramfs-linux-fallback.img、grub/grub.cfg、grub/grubenv、grub/fonts/unicode.pf2、efi/EFI/norios/grubx64.efi）、/bin 30 个命令、/sbin（init/fsck/fsck.btrfs/mkfs.btrfs/mkswap/swapon/swapoff/reboot/shutdown/ip/ldconfig/modprobe/blkid/fstrim）、/lib（ld-linux、systemd、/lib/modules/norios-1.2.0-lts 的 modules.dep/modules.order/btrfs.ko.zst/norios-gpu.ko.zst）、/lib64、/dev（null/zero/tty/random/urandom/console/sda/nvme0n1/nvme1n1/loop0/pts/0）、/proc（uptime/loadavg）、/sys（class/net/lo、enp5s0 的 address/mtu/operstate、devices/system/cpu/online、transparent_hugepage、dmi/id）、/run（systemd/private、user/1000/bus、norios-boot.log、lock/npkm.lock）、/opt（nori-backend.jar、config/nori-backend.json 示例、nori-persona/persona.db）、/srv（nas、git/norios.git、ftp）、/tmp（.X11-unix/X0、norios-session.log、nori-tts-cache）、/var（log/norios.log、log/journal/system.journal、lib/npkm/local/*、cache/npkm/pkg/*、lib/systemd/random-seed、tmp/norios-cache.tmp）、/usr/bin（fish/python3/vim/nvim/nano/npkm/systemctl/journalctl/ssh/git/curl/fastfetch/bat/file/man/less/tree/which/id/hostname/date/df/ps/free/lsblk/lscpu/ping/ip/sudo/su/env 等）、/usr/lib（libc/libcrypto/libssl/libsystemd/libz/libnpkm、systemd-udevd）、/usr/libexec、/usr/share（doc/norios、zoneinfo/Asia/Shanghai、misc/magic.mgc、nano/nanorc.nanorc）、/usr/include（stdio.h、stdlib.h、unistd.h、sys/types.h、linux/limits.h）、/usr/local/bin（nori-start、nori-doctor）、/etc 追加（resolv.conf、locale.conf、vconsole.conf、machine-id、ld.so.conf、profile、systemd/system/nori-backend.service + nori-persona.service、ssh/sshd_config + host key）、/root/.bashrc、/root/.profile、家目录 桌面/欢迎.txt、图片/wallpaper.png、/media/cdrom/README.txt、/mnt/data/README.txt。
- **修订（用户 m06027）**：家目录不再放假的「桌面/欢迎.txt」「图片/wallpaper.png」（四文件夹只显示剧情 artifacts）；新增 `wine` 命令（`wine <x>.exe`：兼容子系统加载 → 有 `openEmitsFact` 时 `client.emitFact` 发事实，如 `接入控制台.exe` → `arg.finale.started`；仅 `.exe` 且带 x 权限、未解密先报 Permission denied）；输入 `./xxx`、`../xxx`、`/abs/path` 直接执行（exec 位校验、目录/不存在/权限不足/非 .exe 各有提示，`.exe` 转 wine）；~ 下加隐藏配置：`.bashrc`、`.profile`、`.bash_history`、`.viminfo`、`.config/norios/terminal.conf`、`.config/npkm/npkm.conf`、`.local/bin/nori-run`、`.local/share/norios/history`、`.ssh/config`、`.ssh/known_hosts`、`.cache/norios/tts/cache.idx`；`ls` 默认隐藏 dot 文件（`ls -a` 显示）；`/usr/bin/wine` 进骨架文件；help/man 加 wine。
- **修订（用户 m06136 + m06189）**：文件日期按剧情线索同步——`ls` 的日期列优先用文件真实 `modifiedAt`（= 世界包 `file_artifacts[*].data.modified_at`，缺省用 `surfacedAt`），格式 `DD MM月 HH:MM`（本地时区）；如归档区「想法 0615-0915.txt」世界包 modified_at=2025-10-25T05:46:36 → 终端显示 `25 10月 05:46`，与游戏内 10 月 25 日一致；虚拟文件用 `mtime`（骨架/账户配置用 2026-09-01 09:00，系统文件 2026-08-31 03:00），目录取子项最新时间，会话内新建/写入的文件为当前时间。
- **修订（用户 m06232）**：`lscpu` 的 `Vendor ID` 改为 `BMD`、`Virtualization` 改为 `BMD-V`；`/proc/cpuinfo` 的 `vendor_id` 同步为 `BMD`（原 `AuthenticAMD` / `AMD-V`）。
- 验证（wine / 日期修订）：node --check SYNTAX_OK（120045 字节）；IDEA build_project isSuccess / problems []；./tools/gtest.sh --offline test → 108 suites / 883 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-wine-mtime.log，EXIT=0）；4183 重启（bootRun pid 478551），/assets/TerminalWindow-Hb4yqnNK.js 200 122747 字节。
- 备份（wine / 日期修订）：backups/src/main/resources/static/terminal/TerminalWindow.js.before-wine-dotfiles-20261231、.before-mtime-20261231；backups/docs/OPEN_QUESTIONS.md.before-wine-mtime-20261231、backups/docs/HANDOFF.md.before-wine-mtime-20261231。
- 验证（2026-12-31 修订后）：node --check SYNTAX_OK；IDEA build_project isSuccess true / problems []；./tools/gtest.sh --offline test → BUILD SUCCESSFUL 53s，883 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q70-final.log，EXIT=0）；4183 重启（bootRun pid 439704），/ 200 SIZE=49222、/assets/TerminalWindow-Hb4yqnNK.js 200 SIZE=116950（含 unixSkeletonFiles/grub.cfg）。备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-nvim-fullscreen-20261231、backups/src/main/resources/static/terminal/TerminalWindow.js.before-skeleton-files-20261231。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q71-20261231、backups/docs/HANDOFF.md.before-q71-20261231。

---

## Q72 · Pharos 聊天钩子缺失 + 分析芯片的 Nori 回应路由缺失（老 Node 有，Java 没搬）

**登记**：2026-12-31。用户 m05326「聊天没加 Pharos 钩子」、卡片 pharos-chip-clarify 选「游戏内聊天窗口」、m05366「这个在 Node 端有完整实现，看看老代码」、m05423 汇报、m05426「注意看原来 Node 的代码里面用的那个台词，文档里有的台词是错的（OCR）」、m05430 卡片 pharos-chip-next 选「先回去把 Q70/Q71 终端改造拼完，这两件先登记」。

### 现象

- 游戏内聊天里对 Nori 说出 Pharos（或「法罗斯」）后，`arg.seal_released` 不出现，后续剧情（如 `mail.log_sense.unlocked`）不推进。
- 用分析芯片扫窗口时只看到读数（`chip.text`），Nori 不开口：固定台词（`fixed_chat`）不上屏、正文不给 LLM 读、也不写记忆。

### 老 Node 实现（代码位置）

**Pharos 钩子**：`/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/proxy/backend/nori_proxy.js:2226-2245` `maybePharos(text)` + `:3462-3467`（chat 卡带 `playerMessage` 到达时取 `cmd.text` 调用）：

- 文本含 `pharos` 或 `法罗斯`（小写比较）、且 `arg.seal_released` 尚未出现 ⇒ 1200ms 后 `addFact('arg.seal_released', 'chat.passphrase')` + `injectFact(...)` + `pushArtifactSignal(['file','app'], 'arg.seal_released')`；`PHAROS_DONE` 只触发一次。
- 与归档区封印卷 `vault.unlock` 口令是两条路：`LocalArcadeWebSocket.java:1430` 的 `seal: [pharos, 法罗斯]` → `:1434` 只有在 `vault.unlock` 命令进来时才解锁封印卷。

**分析芯片**：`nori_proxy.js:1330-1455` `chipRoute(k)`（收到 `manifold.chip.scan.result` 时）：

1. 补丁表 `chip.json` 查询 + `chipGateOk`（facts / once）；
2. `display` / `display_stages` 覆写读数文本（Java 已有）；
3. `fixed_chat` / `fixed` 非空 ⇒ 直接 `pushGameLine({text, emotion: mood, from:'chip'})`（不调 LLM）+ `chipRemember`（`POST /nori-scriptline` `{beat:'chip:<key>', emotion, lines}`）写记忆；
4. 否则正文（`humanized_display` 优先，其次世界包 `contentFor`）→ `POST /nori-chip` → 回 `{line, emotion, ms}` → `pushGameLine` + `gate.once` 记录；
5. 没有正文 ⇒ 读数透传、不写记忆、不说话。

### Java 现状

- 聊天：`ChatEngine.java:85` 起 `playerMessage` 分支、`LocalArcadeWebSocket.java:2096-2102` `runChatReply` —— 只落 state 并让 LLM 回复，**没有任何按文本判定发 fact 的钩子**。
- 芯片：`LocalArcadeWebSocket.java:495-510` `manifold.chip.scan` → `:1607-1656` `chipScan` 只回 `{kind:'readout', text}`；`ChipCatalog` 已解析 `display`/`display_stages`（`:1-60` 文档注释）；`/nori-chip` 端点已存在（`PersonaGameController.java:118-132`、`PersonaGameTurn.chip:368`，`:386` src=chip、`:399` chipBlock），但**没人调用**；`fixed_chat` 上屏、读正文回应、`/nori-scriptline` 记忆写入全缺。
- 世界包 / persona 补丁表：`GatewayWebSocketConfig.java:95-104` 从 `personaDir/chip.json` 读，`LocalArcadeWebSocket.java:171-176`；`HttpReverseProxy.java:260` 放行 `/nori-chip`。

### 根因①补记（2026-12-31）：台词与 TTS 都通了，但聊天窗口没有气泡

用户 m05535 线索「Java 侧好像已经有台词，只是没显示」，m05610 贴后台日志：`script: fact=arg.honeypot_access 命中 1 条 beat，立即入队 1 句` → `/nori-scriptline beat=arg.honeypot_access lines=1 mem=16` → `tts: 百炼合成完成 chars=41` → `tts: 推送 32 帧 qid=arg_honeypot_access#0 「咦？Nori突然感觉能使上劲了。…」`。台词已生成、TTS 已推流，但游戏内聊天窗口看不到这条话。

- **老 Node 做法**：`nori_proxy.js:108-122` `pushGameLineRaw` 落账后调 `AGENT_CHAT_PUSH(String(o.text))`（条件 `o.text && o.from!=='chat' && !o.ui`）；`AGENT_CHAT_PUSH` 在 `:88` 声明，`:3411-3424` `pushAgentChatRaw` 赋值，往主上行连接发原版 `dispatch`：`{type:'dispatch', worldId:LAST.worldId, cartridgeId:'chat', actor:'agent', visibilityFenceId:c.fence||'ui', cmd:{type:'agentMessage', text}, expectedHeadVersion:c.head, requestId:randomUUID()}`（日志 `AGENTCHAT → 原版气泡`）。原版 chat 卡带收到后产出一条 agent 气泡。
- **Java 现状**：`SessionRuntime.deliver`（约 :1037）只把台词 enqueue 到 SpeechQueue 供 `/nori-line` 轮询（TTS 取走），**没有任何地方向 chat 卡带提交 `agentMessage`** ⇒ 有声音、没气泡。
- **Java 已具备的条件**：`ChatEngine.java:98-111` `case "agentMessage"` 已实现（`requireActor(actor,"agent",type)`、text 必填，生成 `agent_message` 事件、`messageId = msg_<nextMessageId>` 追加 lines 并自增）；`agentMessage` 在 Java 里只出现在 `ChatEngine`，没有调用方。
- **修复方向（未做）**：`SessionRuntime.deliver` / 台词入队处，除 SpeechQueue 外再向 chat 卡带提交一条 `agentMessage`（actor=agent）；是否需要 `visibilityFenceId` 与前端 transition 广播格式要照 `LocalArcadeWebSocket` 现有 commitState/broadcast 走。
- **相关**：`arg_seal_released` 的静态台词表 `lines: []` 是老端「只记不说」的设计（`n_llm.js:538-541`、`:1500`），Pharos 后 Nori 上屏的话是对话 LLM 基于记忆说的，不是固定台词；补 Pharos 钩子时别凭空造台词。

### 台词来源与「OCR 不可信」（用户 m05426）

- **以老 Node 代码/数据为准**：`nori_script_lines.json`、`persona/chip.json`。不要采信 `NoriOSNew/_arch/_cutmd/out/` 的 OCR 稿（有错字/错句）。
- `arg_seal_released` 在 `nori_script_lines.json:78-94`：`lines: []`、`memory`「Pharos……这个词让Nori觉得很熟悉。脑子里的绳子一下子解开了，身体轻飘飘的，看什么都变得很清楚。」、`emotion: surprised`、`memoryImportance: 0.8`。老端设计就是「只记不说」：`n_llm.js:538-541`（`src:'mem'` 渲染成「【经历】…」，不能写成「Nori：…」）、`:1500` 注释「有它就可以**只记不说**（`lines` 为空，如 `arg.seal_released`）」。所以 Pharos 后 Nori 上屏的话是**对话 LLM 基于这条记忆说的**，不是固定台词；补钩子时不要凭空造台词。
- `persona/chip.json`（89 条）里 `fixed_chat` 仅 1 条：`browser:browser.buckonair.episode.aleph-pro.aleph-pro` →「那个播客里的巴克,是不是在后面念了一些数字呀?」「六位的口令 ...... 说不定就是压缩包的密码呢,快去听听看!」。芯片固定台词以它为准。

### 待明确

- 芯片正文来源：Java 端是否有 `contentFor` 等价物（世界包正文按 contentKey 取），没有则只做 `humanized_display` + `fixed_chat`。
- `fixed_chat` 上屏走哪条通道（旧端 `pushGameLine` 的 Java 等价）。
- Pharos 触发是否严格只在 chat 卡带 `playerMessage`（与旧端一致）。
- 记忆写入的 beat 名（`chip:<key>`）与 importance（旧端 0.9，scriptline 带 memory 时 0.8）。

**关联**：Q70/Q71（终端拟真）、Q65（facts 同步 cmd.type）。

**状态**：仅登记，代码未动（用户 m05430 选「先回终端，两件先登记」；m05640 卡片 chat-vs-terminal 再选 terminal-first「继续终端改造，聊天链先登记」——本次补记了根因①；终端改造已完成，下一步回来修 Q72）。

**状态更新（2026-12-31）**：已实施待真机验证——q72-fix 子 Agent 把 Pharos 钩子（maybePharos：含 pharos/法罗斯 且无 arg.seal_released ⇒ 1200ms 后 acceptFact + pushArtifactSignal(['file','app'])）、芯片回应路由（chipScan → fixed_chat 上屏 + chipRemember 写记忆；否则正文交 /nori-chip 由 LLM 回话）、会话台词 agentMessage 注入 chat 卡带（SessionRuntime.attachChatLine + GatewayWebSocketConfig 装配）写入工作树；新增 LocalArcadeWebSocketChatHooksTest、SessionStoryTest 补用例；全量 922/0/0 通过（build/tmp/full-test-q74.log）。详见文末 Q74 修复节（同一提交）。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q72-20261231、backups/docs/HANDOFF.md.before-q72-20261231；**补记根因①时**：backups/docs/OPEN_QUESTIONS.md.before-q72-bubble-20261231、backups/docs/HANDOFF.md.before-q72-bubble-20261231。

---

## Q73 · 终端 alias 别名功能（跟随账户世界）

**发现（用户 m05895）**：登记——终端需要 alias 别名功能，并且别名要跟随账户世界。

**诉求**：

1. 终端支持 `alias`（设置别名）、`unalias`（删除别名）、直接输入 `alias` 列出全部别名。
2. 别名要**跟随账户世界**（每个账户/世界各自一套，与 Q71 的 `/etc/npkm.conf` 一样按账户/世界隔离；可持久化，重开后还在）。
3. 别名展开发生在命令解析阶段：`别名 [参数]` 展开成实际命令再走现有分发（`Fe`），补全（argComplete）也按别名给出候选。
4. 与 shell 习惯一致：别名值可带参数（`alias ll='ls -l'`）、支持引号；避免别名递归/循环展开。
5. 别名可落在一个虚拟配置文件里（如 `/home/<用户名>/.bashrc` 或专用别名文件），能像普通文件一样 cat/vim 编辑并持久化；`alias` 命令改配置要同步（两处一致）。

**现状机制（代码位置）**：`TerminalWindow.js` 命令分发 `Fe(e,t)`（原 :1625 起）；输入读入 `q(e)` REPL；当前无 alias/unalias 命令、无别名配置文件、无别名展开。

**待明确**：

- 别名配置存在哪（`~/.bashrc` 还是专用文件），是否要同时进虚拟文件树可见/可编辑。
- 隔离粒度：按账户 `terminal.user` 还是按「账户 × 世界」（`config/nori-backend.json` 的 `terminal` 段；世界=facts 集合）。
- 是否要求别名跨浏览器标签/跨重启持久（`localStorage` 还是写入后端配置）。
- 别名是否影响 sudo 后、su - 后等身份切换，以及补全。

**关联**：Q70/Q71（终端拟真、npkm.conf 跟随账户世界）、Q69（终端拟真进一步开发）。

**状态**：已实现（2026-12-31）——别名展开、补全、账户隔离持久化、~/.bashrc 同步已落地；待用户真机验证。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q73-20261231、backups/docs/HANDOFF.md.before-q73-20261231。

### 实现（2026-12-31）

- **存储**：localStorage key `nori:alias:<用户名>`（与 Q71 的 `nori:npkm.conf:<用户>` 同一套按账户隔离；跨标签/重开持久）。默认表 `{ll:"ls -la", la:"ls -a"}`（与骨架 `~/.bashrc` 一致）；用户一旦用 alias 改过就以存下的表为准。
- **~/.bashrc 同步**：`alias` / `unalias` 改完表后会读当前 `/home/<用户>/.bashrc`（优先 VFS 里用户改过的版本）重建 alias 行并写回 VFS；反过来 `writeText` 写 `/home/<用户>/.bashrc`（vim/nano 保存）时会解析其中的 `alias name='value'` 行整表覆盖存储 —— 两处保持一致。
- **命令**：`alias`（列全部，按名排序，格式 `alias n='v'`）、`alias n=value`（单/双引号值会去引号；非法名/空值报错）、`alias n`（查单个）、`unalias n...`、`unalias -a`（清空）。
- **展开**：`Fe(e,t)` 开头在命令解析前做 `expandAliasLine`：首词命中别名就替换成 `别名值 + 原参数`，最多 16 层；`seen` 集合防循环（`alias a=b,b=a` 报「alias: 检测到别名循环: a」）。`sudo`/`su` 的参数不展开（与 bash 默认一致：别名只在命令位置展开）。
- **补全**：命令位补全合并 `commands` 与当前账户别名名；`argComplete` 对别名先展开再按展开后的命令/参数补全（深度上限 8）；`alias`/`unalias` 参数补全给现有别名名。
- **帮助**：`help` 的 NoriOS 常用命令表加 `alias / unalias` 一行。
- **改动文件**：`src/main/resources/static/terminal/TerminalWindow.js`（新增 DEFAULT_ALIASES / aliasKey / loadAliases / saveAliases / unquoteAliasValue / parseAliasLines / bashrcWithAliases / splitFirstWord / expandAliasLine / syncBashrcAliases / aliasCommand / unaliasCommand；H 命令表、writeText 钩子、Fe 展开与 alias/unalias 分支、ue 命令补全、ye.aliases、argComplete 别名分支、help 行）。
- **验证**：`node --check` 语法通过；用 node 抽出 alias 辅助块做逻辑测试（默认列表、设置带引号值、baseline bashrc 回写、ll/lt 展开、循环报错、跨用户隔离、unalias -a、parseAliasLines 引号解析）全部符合预期；IDEA build_project isSuccess / problems []；全量 `./tools/gtest.sh --offline test` → 922 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q73.log）；4183 重启（bootRun pid 878053），`/assets/TerminalWindow-Hb4yqnNK.js` 已带 `DEFAULT_ALIASES`。
- **待用户真机验证**：`alias` 列出默认 ll/la；`alias gs='ls -la /home/<用户>/下载'` 后 `gs` 可用、Tab 能补全到 gs；`cat ~/.bashrc`/`vim ~/.bashrc` 能看到并编辑别名，保存后 `alias` 列表同步变；`unalias gs`/`unalias -a`；切换账户后别名互不影响；`alias a=b` `alias b=a` 后跑 a 报循环。
- **备份**（实现时）：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q73-alias-20261231、backups/docs/OPEN_QUESTIONS.md.before-q73-fix-20261231、backups/docs/HANDOFF.md.before-q73-fix-20261231。

---

## Q74 · 小游戏全线回归：你画我猜 / 森林寻宝 / 国际象棋 / 蛋糕对决（用户 m06707 报，m06732 补充「之前打通了，现在又不行了」）

**发现（用户 m06707，原文照录）**：

- 你画我猜 Fail 无法游玩
- 森林寻宝 让Nori教你玩 Fail 无响应
- 森林寻宝 游玩过程混乱,AI响应太快,前端动画响应不过来
- 国际象棋 进入直接Nori赢了,貌似是站位代码
- 蛋糕对决 AI节奏太快,前端响应混乱,且没有质疑翻牌动画

**用户补充（m06732）**：「我记得游戏全线之前打通了,现在又不行了」——提示这是回归（regression），需查明从哪个提交开始坏。

**对应实现（代码位置）**：

- 四个卡带引擎在 `src/main/java/net/siniplise/noriosbackend/arcade/cartridge/`：`PictionaryEngine.java`（你画我猜）、`CodenamesEngine.java`（森林寻宝）、`ChessEngine.java`（国际象棋）、`CakeduelEngine.java`（蛋糕对决）；注册表 `CartridgeRegistry.java`，统一状态机 `CartridgeEngine.java`。
- 回合推进/节奏：`arcade/turn/`（PictionaryTurnPlanner、CodenamesTurnPlanner 等）与 `persona/game/`；对战消息经 `LocalArcadeWebSocket.java` 分发。
- 前端：`frontend/assets/GameScreen-*.js`、`QfrDock-*.js`、`HelpOverlay-*.js`（前端包不手改，R2）。

**待明确 / 待验证**：

1. 回归定位：哪个提交引入（候选：近期对 LocalArcadeWebSocket / ChipCatalog / 前端注入脚本 nori-render-fix.js 的改动；可用 git log + 逐提交回放/核对）。
2. 「你画我猜 Fail 无法游玩」：在哪个阶段失败（进游戏/教程/第 1 回合）？报错原文；后端日志有无 Pictionary 相关 ERROR。
3. 「森林寻宝 让 Nori 教你玩」无响应：按钮/入口无响应还是对话无回应。
4. 森林寻宝与蛋糕对决「AI 响应太快、前端动画跟不上」：回合间隔太短（后端推进过快）还是前端动画队列。
5. 国际象棋「进入直接 Nori 赢了」：疑似站位/初始局面或终局判定（ChessEngine 初始化与 game/chess/）。
6. 蛋糕对决缺少质疑翻牌动画。

**状态**：已修（2026-12-31）——四卡带修复落地、全量测试 922/0/0、4183 已重启；待用户真机逐项验证。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q74-20261231、backups/docs/HANDOFF.md.before-q74-20261231。

### 修复（2026-12-31）

**根因（逐条）**：

1. **国际象棋进局即判 Nori 赢**：`ChessEngine.gameState` 旧形状 `{fen, phase, turn:"w"/"b", moveNumber, lastMove, history}` 与前端 ChessScreen reducer 的 17 键契约（status/winner/turn:"white"|"black"/moveHistory/startFen…）全不一致——前端见 `status` 不是 `"playing"` 就直接落结果页、缺 `winner` 渲染 noriWins。修：`ChessEngine.java` 重写 gameState 为 17 键（fen,pgn,turn,phase,status,fullMoveNumber,halfMoveClock,isCheck,isCheckmate,isStalemate,isDraw,isInsufficientMaterial,isThreefoldRepetition,winner,moveHistory,startFen,openingMatch），moveHistory 元素补齐 {by,move{piece,from,to,promotion?},piece,san,captured?,isCheck,isCheckmate,isStalemate,isCastling,isEnPassant,isPromotion,promotionPiece?}；补三次重复 / 50 回合 / 子力不足 / 和棋，resign/acceptDraw 写 status+winner；ChessEngineTest 334→557 行（+7 用例）。
2. **AI 推进太快、前端动画跟不上（森林寻宝 / 蛋糕对决）**：12/25 提交 2c5f8b4 删旧 Node 时代 `game/driver/GameDriverService+Pacer` 后，新 `runAgentTurns` 同步循环无任何延迟。修：新增 `arcade/ArcadePacer.java`（STEP_MS=2200、thinkMs chess 2600/cakeduel 1400/codenames 1600/pictionary 1200、REVEAL_TOTAL_MS=11500 下限，均可用 `nori.game.*` 覆盖）；`LocalArcadeWebSocket.runAgentTurns` 每步之间 `pauseQuietly` 按 thinkMs/stepMs 等待。
3. **蛋糕对决缺质疑翻牌动画**：质疑事件是 `{type:"engine",event:{type:"challenge_made"}}` 包装，旧 `hasEvent` 只看顶层 type 判不出；且没有「质疑后静默 11.5s」闸门。修：`hasEvent`（包可见 static）识别顶层与 engine 包装两种；`revealHoldUntil` + `awaitRevealHold` 在 challenge_made 后静默 `ArcadePacer.AFTER_REVEAL_MS`（11500ms），覆盖 dispatch 提交与 challenged 等待两处；新测试 LocalArcadeWebSocketRevealGateTest。
4. **森林寻宝「让 Nori 教你玩」无响应**：`CodenamesEngine` 明确不实现教程（tutorial:null、tutorialLoadStage 抛 CommandRejected）；前端 13 步教程脚本（nori_opening_clue→…→player_finale_guess→free_play）。修：`CodenamesEngine` 新增教程常量与 13 步 TUTORIAL_SCRIPT、startTutorial、tutorialLoadStage、enforceTutorialGate、advanceTutorial、tutorialAgentCommand 等（+488 行）；`reduce` 加 case "tutorialLoadStage"；`agentCommand` 教程里按步发固定命令。另修正 `settle` 回合交接方向（对齐前端 qE：whoseTurnToGive = canGive(other(giver)) ? other(giver) : giver）；`LocalArcadeWebSocket` 加 `inCodenamesTutorial`——llm 模式下教程态改走 engine.agentCommand（其余仍 LLM）。新测试 CodenamesEngineTutorialTest（12 用例）。
5. **你画我猜判负无法游玩**：`LocalArcadeWebSocket` 补 pictionary 驱动——`schedulePictionaryGuess`（submitStrokeBatch 后触发）、`pictionaryNextRoundCommand`（一轮结束后自动下一轮，PIC_TIMER，ArcadePacer.PIC_NEXT_ROUND_MS）、dispatch 后 `notePainting` 清画布；PictionaryEngine 小改（+7 行）；PictionaryEngineTest +38 行。

**验证**：IDEA build_project isSuccess / problems []；`./tools/gtest.sh --offline test` → 922 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q74.log）；4183 重启（先杀 IDEA 起的旧进程 pid 609429，再 python3 build/tmp/start_play_4183.py → bootRun pid 850559，Started 1.779s，curl / HTTP=200 SIZE=51032）。

**待用户真机验证**：四卡带各自可玩——你画我猜不再判负；森林寻宝教程有响应、AI 节奏正常；国际象棋进局不再直接 Nori 赢；蛋糕对决质疑翻牌动画 + 节奏正常。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q74-pacing-20261231、.before-q74-reveal-gate-20261231、.before-q74-pic-driver-20261231；backups/src/main/java/net/siniplise/noriosbackend/arcade/cartridge/ChessEngine.java.before-q74-chess-fix-20261231；.../CodenamesEngine.java.before-q74-codenames-tutorial-20261231；backups/src/test/java/.../ChessEngineTest.java.before-q74-chess-fix-20261231；.../CodenamesEngineTest.java.before-q74-codenames-tutorial-20261231、.before-q74-test-fix-20261231；.../CodenamesEngineTutorialTest.java.before-q74-test-fix-20261231；backups/tools/chess_probe.py.before-q74-schema-20261231；backups/docs/OPEN_QUESTIONS.md.before-q74-fix-20261231、HANDOFF.md.before-q74-fix-20261231。


---

## Q75 · 终端第三批：台词一次性全部出现、~ 家目录缩写与提示符、sudo 免密、alias 无法添加（用户 m07987）

**发现（用户原话要点，逐字）**：
1. 「台词一次性全部出现,不是逐句」
2. 「各自home缩写为~如 /root下 root@hostname: ~ # username@hostname: /root > /home/username下 username@hostname: ~ > root@hostname: /home/username #」
3. 「sudo免密,不再出现[sudo] password for researcher001: ********」
4. 「不能添加alias别名」

**逐条现象与现状（代码位置，2026-12-31 查）**：
1. **台词逐句**：Q72 的 `pushGameLine` 把多句台词一次性全塞进 chat 卡带（`LocalArcadeWebSocket.pushGameLine` → chat `agentMessage`），前端气泡没有逐句节奏；或 Nori 台词（`SessionRuntime.deliver` → `chatLineSink` 每句一次）几乎同时到达。需查前端 chat 气泡是否有逐句播放/打字机节奏、是否需要后端按句间隔给出。
2. **家目录缩写与提示符**：`TerminalWindow.js promptOf(e)` 当前直接打印完整 cwd，未把家目录替换为 `~`；且普通用户提示符当前是 `user@host:~ >` 风格、root 为 `#`。用户期望：cwd 为家目录时显示 `~`（`/root` 下 root@hostname: ~ #，`/home/username` 下 username@hostname: ~ >），cwd 不是家目录时不能缩写（如 username@hostname: /root >、root@hostname: /home/username #）。
3. **sudo 免密**：终端 `sudoCommand` 有 `[sudo] password for <user>: ********` 的密码提示；用户要求免密，不再出现该提示。
4. **alias 无法添加**：Q73 已实现 `alias`/`unalias`（本地提交 5d20d30），用户真机反馈「不能添加alias别名」；需排查是命令分发/解析、`expandAliasLine` 报错、`syncBashrcAliases` 失败，还是 alias 定义未持久化（localStorage 键 `nori:alias:<用户>`）。

**待明确**：
- 台词逐句期望的节奏（每句间隔多久；是聊天卡带气泡还是终端里的 Nori 台词）。
- sudo 免密是所有人默认、还是仅当前账户；是否保留首次提示。
- alias 不能添加时的具体报错/现象（是提示 command not found，还是加了不生效）。

**关联**：Q71（终端定稿）、Q73（alias）、Q72（台词上屏）、Q69（nori.say）。

**状态**：仅登记（用户要求先登记，随后先做 G19 TTS 音量增益与 G20 关闭管理页密码验证）。

**备份**（登记本文时）：backups/docs/OPEN_QUESTIONS.md.before-q75-20261231、backups/docs/HANDOFF.md.before-q75-20261231。

### 已修（2027-01-01）

1. **台词逐句上屏**：SessionRuntime.deliver 原来对同一 beat 的所有台词同步调 chatLineSink.accept(...)，气泡同时全冒出来。现改为 pushChatLines(lines, emotion)：第一句立刻上，后面按 CHAT_LINE_GAP_MS（系统属性 nori.chat.lineGapMs，默认 2200ms）逐句排队；新增 chatLineEpoch（换局/重置世界时递增，resetStory 与 resetWorldInLoop 里 ++），旧局排队中的句子自动作废。测试 SessionStoryTest.chatLineSinkReceivesSpokenLines 改为断言第一句立刻到、第二句延迟后到。
2. **~ 家目录缩写与提示符**：新增 homeDirOf(user)（root→/root，其他→/home/<user>）与 tildeCwd(cwd, user)；promptOf 的 cwd 用 tildeCwd 显示（只有精确家目录或其子路径才缩写），格式改为 root@host: ~ # / user@host: ~ >（冒号后有空格）。
3. **sudo 免密**：sudoCommand 删掉 [sudo] password for <user>: ******** 打印，直接提权。
4. **删除保护（用户 m08313、m08344）**：任何时候只有 /tmp 与 /var 下的路径可以删（rmCommand 与 VFS remove 两层都拦），其余路径一律 fakeWait(900) + 「文件系统响应超时」阻止；sudo rm -rf / 仍走 Nori 拒绝。用户此前把 /usr、/etc 等删掉了（overlay 只在内存里，刷新/重开终端即恢复）。
5. **alias 无法添加（根因已明，2027-01-01 第二次修）**：用户用 fish 风格空格写法 `alias ff fastfetch`（游戏内终端是 fish，alias 定义带空格不带 `=`）。旧 aliasCommand 在 `=` 缺失时把每个词当查询名 → 输出「alias: ff: 未找到别名」「alias: fastfetch: 未找到别名」。修：`eq < 0` 分支里若 args.length >= 2 且 args[0] 是合法别名名（/^[A-Za-z_][\w.-]*$/）⇒ 当作定义（name=args[0]，value=args.slice(1).join(" ")，去掉外层引号），saveAliases + syncBashrcAliases + 打印 `alias name='value'`；否则仍按查询。`=` 写法与单名查询保持原样。

**待明确**：无（用户已给出具体输入与报错：`alias ff fastfetch` → 没找到别名 ff / 没找到别名 fastfetch）。

**第二次修验证**：node --check 通过；IDEA build_project isSuccess / problems []；全量 928 tests / 0 failures / 47 skipped（build/tmp/full-test-q75-alias.log）；4183 重启，`/assets/TerminalWindow-Hb4yqnNK.js` 含新分支（命中「空格写法」「缺少别名值」）。备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q75-alias-20270101、backups/docs/OPEN_QUESTIONS.md.before-q75-alias-fish-20270101。

**已验**：IDEA build_project isSuccess / problems []；node --check 通过；全量 ./tools/gtest.sh --offline test 928 tests / 0 failures / 47 skipped（build/tmp/full-test-q75.log）；4183 重启（bootRun pid 1019239），/assets/TerminalWindow-Hb4yqnNK.js 覆盖脚本已含 Q75。
**备份**：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q75-20270101、TerminalWindow.js.before-q75-rm-protect-20270101、backups/src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java.before-q75-chat-lines-20270101、backups/src/test/java/net/siniplise/noriosbackend/app/SessionStoryTest.java.before-q75-chat-lines-20270101、backups/docs/OPEN_QUESTIONS.md.before-q75-fix-20270101、HANDOFF.md.before-q75-fix-20270101。

## Q76 · TTS 音量增益（管理页 1–400%）与管理页口令验证默认关闭（G19/G20，2026-12-31）

**G19 · TTS 音量增益可调（最高 400%）**
- 用户要求（brief G19）：「TTS音量增益可调(管理页面),最高400%」。
- 实现：`NoriConfig.Tts` 新增 `int gainPercent`（默认配置文件 `src/main/resources/config/nori-backend.json` 的 `tts.gainPercent = 100`）；`PcmNormalizer` 新增 `applyGain16le` / `applyGainShorts` / `applyGainWav`（WAV 只放大 RIFF `data` 块负载，头与块结构不动；非 RIFF 原样返回；short 上下钳制）；`TtsRouter` 新增 `gainPercent()`（`config.tts().gainPercent() <= 0` 视为 100，上限 400），并统一在路由器层对 `synthesize32k` / `pcm32kBytes` / `streamPcm32k` / `wav48kBytes` 乘增益——即所有 TTS 出口（对话语音、试听）都生效。
- 管理页：`admin.html` TTS 卡新增「音量增益 %」字段（1–400 校验）；`AdminAiConfigService` 的 `LIVE_FIELDS` 加 `tts.gainPercent`（热生效，加入 snapshot / validateAndNormalize / currentValue）。
- 验证：IDEA 构建 isSuccess；全量 928 tests / 0 failures / 47 skipped（build/tmp/full-test-g19-g20.log）；4183 重启后 GET `/api/admin/ai` 返回 `tts.gainPercent = 100`。

**G20 · 关闭管理页面密码验证**
- 用户要求（brief G20）：「关闭管理页面密码验证」。
- 实现：`AdminAuthService` 构造器改为：`explicitlyOff`（off/false/0）→ 关闭；`explicitlyOn`（on/true/1/password）→ 启用；否则**只有设了密码才启用**（`enabled = !explicitlyOff && (password != null || explicitlyOn)`）。未设密码且未显式打开时不再生成临时口令，直接免密进入管理页；显式 `NORI_ADMIN_AUTH=on` 仍会生成临时口令，不会空口令放行。
- 本机 .env 无 `NORI_ADMIN_*`，4183 重启后 `GET /api/admin/auth/status` 返回 `{"authMode":"off","authenticated":true}`（免登录）。
- 测试：AdminAuthServiceTest 的 missingPasswordGeneratesOne 改为 missingPasswordDisablesAuth，并新增 explicitlyOnWithoutPasswordGeneratesOne；AdminAuthService 其余 session/token/disabledMode 用例保持。

**备份**：backups/（各源码 `.before-g19-g20-20261231`，含 NoriConfig/TtsRouter/PcmNormalizer/AdminAiConfigService/AdminAuthService/admin.html/默认 config/相关测试）；backups/docs/OPEN_QUESTIONS.md.before-g19-g20-20261231、HANDOFF.md.before-g19-g20-20261231。

**状态**：已实施并提交；待用户真机验证（管理页免登录、TTS 卡「音量增益 %」设 300 保存后语音变响、400 上限生效）。


---

## Q77 · 终端第四批：G16 第二批 11 条 + alias --save 写成 fish function 文件（m06339 / m08580 / m08587 / m08600）

**G16（终端第二批 11 条，用户 m06339）已修（2027-01-01）**：
1. 新号归档区预解锁 10 文件：未单改，疑由算力二次修（d0115a8，maxComputeThisRun 跨账号持久化）解决，待新号真机确认。
2. wine 报没有命令：fileCommand 补 case "wine" → wineCommand。
3. 小文件下载过快：downloadBar(r, bytes) 已知字节且 <100MiB 改用 MB/s 小文件模型（0.35–1.1s）；大文件仍 40–85 GiB/s。
4. pacman 不再提示改名：删掉 pacman 特判，直接走 commandNotFound。
5. su 语义：按用户卡片 g16-su「switchonly」——su 只切换用户（e.elevated=false、elevatedUser=null），su root 报「su: 认证失败」；提权走 sudo。
6. nano 写失败文案：WRITE_DENIED_MSG = "文件系统拒绝写入请求：只读文件系统"（去掉「root 也不例外」）。
7. 引号内带空格路径：Fe 改用新增 tokenizeLine(line)（单/双引号 + 反斜杠转义切词）。
8. Tab 补全候选切换：ae 新增 cand 模式（Tab/→ 下一个、Shift+Tab/← 上一个、Enter/Space 确认、Esc 还原、其它键退出），多候选不再只列清单。
9. rm -rf 四剧情文件夹报「磁盘驱动器响应超时或无效请求」：全仓无此串、未复现；现所有非 /tmp /var 的删除都报「文件系统响应超时」。
10. umount 归档区故障掩盖：Q69 已做（umount ARCHIVE_MOUNT 等 0.9s 超时）。
11. Tab 补全保留 ./：ue 命令位补全支持 ./、../、/ 开头路径。

**alias --save → fish function 文件（用户 m08580 / m08587 / m08600）**：
- 用户要求：`alias --save ff fastfetch` → 写 `~/.config/fish/function/ff.fish`，内容 `function ff --description ''` / `        command fastfetch` / `end`（m08600 澄清函数名是 ff 不是 kitty）。
- 实现（TerminalWindow.js）：FISH_FUNC_DIR=".config/fish/function"；fishFnKey/loadFishFns/saveFishFns（localStorage `nori:fishfn:<user>`，跟随账户）；fishFnPath；fishFunctionText；parseFishFunction；hydrateFishFnsOverlay（buildUnixTree 时把已存 fish function 注入 VFS overlay）；persistFishAlias / removeFishAlias。aliasCommand 解析 --save/-s：定义时额外写 VFS 文件 + localStorage 并打印「已写入 <路径>」；unalias / unalias -a 一并删除。可 cat/vim 编辑该文件（writeText 钩子回写，仅同步已存在的别名，避免 app wrapper 被当别名）。help alias 文案同步。
- 验证：node --check OK；build/tmp/test_fish_alias.mjs 抽取单测通过（生成内容与解析往返一致）；IDEA build_project isSuccess / problems []；全量 ./tools/gtest.sh --offline test 928 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q76.log）；4183 重启（bootRun pid 1078479），/assets/TerminalWindow-Hb4yqnNK.js 137255 字节含 fishFunctionText / persistFishAlias / hydrateFishFnsOverlay。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-g16-20270101、.before-fish-alias-20270101；backups/docs/OPEN_QUESTIONS.md.before-q77-20270101、HANDOFF.md.before-q77-20270101。

**状态**：已实施，待用户真机验证（wine、下载速度、su、引号路径、Tab 候选切换、alias --save 生成 ff.fish 等）。

---

## Q78 · 终端第五批：ssh 无参数输出完整用法（用户 m08678）

**诉求（m08678）**：执行 `ssh`（不带参数）时，输出完整用法而不是「用法：ssh 主机」：
```
基础用法:
ssh 主机
完整用法: ssh [-46AaCfGgKkMNnqsTtVvXxYyZ] [-B bind_interface] [-b bind_address]
           [-c cipher_spec] [-D [bind_address:]port] [-E log_file]
           [-e escape_char] [-F configfile] [-I pkcs11] [-i identity_file]
           [-J destination] [-L address] [-l login_name] [-m mac_spec]
           [-O ctl_cmd] [-o option] [-P tag] [-p port] [-R address]
           [-S ctl_path] [-W host:port] [-w local_tun[:remote_tun]]
           destination [command [argument ...]]
       ssh [-Q query_option]
```

**已修（2027-01-01）**：
- src/main/resources/static/terminal/TerminalWindow.js：在 `async function ke` 前新增常量 `SSH_USAGE_LINES`（10 行，与用户原文逐字一致）；`ke` 的 `if (!i)` 分支由 `l(e, e.t("terminal.ssh.usage"))` 改为 `for (const line of SSH_USAGE_LINES) r.println(line); return;`。仅选项不给主机（如 `ssh -i key.pem`）也走同一分支。
- 未改动 i18n 的 `terminal.ssh.usage` 键（已无引用，保留）；`man ssh` 仍为 No manual entry（MANPAGES 无 ssh 条目，本轮未加）。
- 验证：node --check 通过；IDEA build_project isSuccess / problems []；全量 ./tools/gtest.sh --offline test（见 build/tmp/full-test-ssh-usage.log）。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-ssh-usage-20270101；backups/docs/OPEN_QUESTIONS.md.before-q78-20270101、HANDOFF.md.before-q78-20270101。

**状态**：已实施，待用户真机验证（终端里敲 `ssh` 应打印完整用法）。

---

## Q79 · npkm 需要 root 权限（用户 m08745）

**诉求**：npkm 权限改为 root；非 root 执行报错「非 root (根用户) 无法执行指定操作。」。

**已修（2027-01-01）**：
- src/main/resources/static/terminal/TerminalWindow.js `runNpkm` 开头加：`if (!e.elevated) { r.println("非 root (根用户) 无法执行指定操作。"); return; }`。所有 npkm 子命令（-Syu / -S / -Ss / -Si / -Q / -R）都先过这个检查；`sudo npkm ...` 由 sudoCommand 临时置 e.elevated=true 后照常可用。
- man npkm 描述补一句「需要 root 权限：非 root 执行会报「非 root (根用户) 无法执行指定操作。」，用 sudo npkm ...」。
- 验证：node --check 通过；IDEA build_project isSuccess / problems []；全量 ./tools/gtest.sh --offline test 见 build/tmp/full-test-npkm-root.log；4183 重启。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-npkm-root-20270101；backups/docs/OPEN_QUESTIONS.md.before-q79-20270101、HANDOFF.md.before-q79-20270101。

**状态**：已实施，待用户真机验证（直接 `npkm -S example` 报错；`sudo npkm -S example` 正常交互）。


## Q80 · 终端 npkm/nano 交互中 CTRL+C 取消（用户 m08791）

**诉求**：用户 m08791「加入CTRL+C取消」（接 Q79 npkm root 权限后的 [Y/n] 确认交互）。终端里 Ctrl+C 应中止当前等待输入的交互并回到提示符。

**机制（修前）**：`class ae` 的 `interrupt()`（src/main/resources/static/terminal/TerminalWindow.js:139）只设 cmdInterrupted=true、写 ^C、清行，不 resolve 正在等待的 `read()` Promise —— y/n 确认下按 Ctrl+C 会一直挂在提示上。read() 调用点：npkm 安装确认（:2344）、npkm 卸载确认（:2392）、nano 逐行输入（:3407）、nano 保存确认（:3418）、REPL q()（:3728）。

**修复**：`interrupt()` 在 this.active 时取 resolve、清 active、写 "^C\r\n"、清 chars/cursor/draft/layout、render()、resolve(null)；REPL q() 收到 null 则 continue（不执行命令、不写历史）；npkm 两处确认拿到 null 打印「:: 已取消安装。」/「:: 已取消卸载。」后 return；nano 逐行输入与保存确认拿到 null 打印「已取消。」后 return。

**验证**：node --check 通过；IDEA 构建 isSuccess / problems []；全量 ./tools/gtest.sh --offline test → tests 928 failures 0 errors 0 skipped 47（build/tmp/full-test-ctrl-c.log EXIT=0）；4183 重启 bootRun pid 1133955，/ 200 SIZE=47393，覆盖脚本 /assets/TerminalWindow-Hb4yqnNK.js 命中「已取消安装」2 处。

**待真机验证**：`sudo npkm -S example` 出现 `:: Proceed with installation? [Y/n]` 时按 Ctrl+C 应显示 ^C 与「:: 已取消安装。」并回到提示符；提示符下 Ctrl+C 仍只清行；nano 逐行输入/保存确认按 Ctrl+C 取消。

**备份**：backups/src/main/resources/static/terminal/TerminalWindow.js.before-ctrl-c-cancel-20270101、backups/docs/OPEN_QUESTIONS.md.before-q80-20270101、backups/docs/HANDOFF.md.before-q80-20270101。

## Q81 · 彩蛋：futurum-prize.verify-now.com/verify 自动跳 B 站《你 被 骗 了》并铺满播放（用户 m08870）

**诉求**：用户 m08870 要求给 `http://futurum-prize.verify-now.com/verify` 加彩蛋——自动跳到 https://www.bilibili.com/video/BV1GJ411x7h7（Rick Astley《Never Gonna Give You Up》，曲名/简介「你 被 骗 了」）并全屏播放。

**现状（改前）**：世界包 `browser_pages` 里 verify-now 只有 root（https://futurum-prize.verify-now.com/）与 claim（http://futurum-prize.verify-now.com/claim，表单提交 900ms 后 `window.arcade.navigate('/verify')`），没有 `/verify` 页；前端 `BrowserPageView` 的 iframe 为 sandbox `allow-scripts allow-forms allow-popups allow-popups-to-escape-sandbox`（无 allow-same-origin、无 allowfullscreen），页面跳转走 `window.arcade.navigate` → 宿主 `onNavigate`；跨站 URL 开新标签（same-site 同标签）。

**实现（2027-01-01）**：
- 新文件 `src/main/java/net/siniplise/noriosbackend/content/EasterEggPages.java`：注入两张 browser_page——`browser.verify_now.verify.egg`（https://futurum-prize.verify-now.com/verify，深色「正在核验，请稍候…」，900ms 后 `window.arcade.navigate('https://www.bilibili.com/video/BV1GJ411x7h7')`）与 `browser.bilibili.video.bv1gj411x7h7`（https://www.bilibili.com/video/BV1GJ411x7h7，标题「你 被 骗 了」，`<video src="/egg/never-gonna-give-you-up.mp4" autoplay playsinline controls>` 固定铺满 100vw/100vh，尝试 play()/requestFullscreen()，失败显示「点击画面开始播放」）。
- `ArtifactStore.from` 在 MemoryChain 注入之后并入 EasterEggPages.build()（同 exposed+lookupKeys；id 已存在跳过）。
- `LocalStaticHandler.OVERRIDES` 加 `/egg/never-gonna-give-you-up.mp4` → classpath `static/egg/never-gonna-give-you-up.mp4`（视频 49,296,820 字节，yt-dlp 下载自 BV1GJ411x7h7，随仓库入库；frontend/ 仍不入库）。
- 新增测试：`EasterEggPagesTest`（3 用例）、`LocalStaticHandlerEggAssetTest`；`ArtifactStoreTest.realPackEasterEggPages`；`LocalArcadeWebSocketArtifactsTest.browserPagesInferredByFieldName` 断言 2→4（包里 2 + 注入 2）。

**全屏口径**：页面 sandbox 无 allowfullscreen 且跨站自动跳转必然落到新标签的普通页面，所以视频是「铺满浏览器内容区」，不是无边框真全屏；浏览器 F11 可让窗口全屏。

**验证**：IDEA build_project isSuccess / problems []；全量 ./tools/gtest.sh --offline test → tests 934 failures 0 errors 0 skipped 48（build/tmp/full-test-egg2.log EXIT=0）；4183 重启（bootRun pid 1426308）后 `/egg/never-gonna-give-you-up.mp4` HEAD 200 video/mp4 Content-Length 49296820，Range bytes=0-99 → 206 Content-Range bytes 0-99/49296820。

**待真机验证**：游戏内浏览器打开领奖表单提交 → /verify 核验页约 0.9s 后跳到 B 站视频新标签、视频开始播放、标题「你 被 骗 了」。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/content/ArtifactStore.java.before-egg-20270101、backups/src/main/java/net/siniplise/noriosbackend/gateway/LocalStaticHandler.java.before-egg-20270101、backups/src/test/java/net/siniplise/noriosbackend/content/ArtifactStoreTest.java.before-egg-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-egg-20270101、backups/docs/OPEN_QUESTIONS.md.before-egg-20270101、backups/docs/HANDOFF.md.before-egg-20270101。


---

## Q82 · 第一封邮件《【安全通告】弗图姆服务端口检测到未授权 AI 实例》缺一次通知（已修 2027-01-01）

**诉求**：用户 m09186「第一封邮件添加延迟,让boot进入游戏后,能触发一次通知,通知音频是/home/siniplise/WorkBuddy/NoriOS-JavaBackend/frontend/audio/sfx/notification_06-8b37cf.m4a」；m09202「现在缺这第一个通知」；用户确认第一封 = 弗图姆安全的那一封（\`mail.advisory\`）。

**根因（机制）**：
- \`mail.advisory\` 原在 \`LocalArcadeWebSocket.STATIC_MAIL\` 里开局即静默可见（四封之一）。前端邮件通知组件（\`frontend/assets/NormalApp-Cn6agT0F.js\` @2465425 \`Jje()\`）里的 \`Nx\` 观察器（@1255491）在初始 artifacts 加载完成时把当前 mail id 集合记为基线、新 id 才触发通知 ⇒ 这第一封永远不弹通知。
- 通知音：\`comms-notify-toast-in\` / \`comms-notify-deferred-flush\` → \`/audio/sfx/notification_06-8b37cf.m4a\`（gain 0.9/1）；\`comms-mail-arrival\` → \`notification_14-8b3a0e.m4a\`。
- 演出期间（ColdOpen，\`At.active=true\`）通知进 deferred 不播音；演出结束 release（true→false）时 \`flushDeferred\` → \`tje()\` → \`notification_06\`。

**修复**：
- \`src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java\`：\`STATIC_MAIL\` 只留三封（\`mail.acq_strategic\`、\`mail.researcher_decline\`、\`mail.journalist_apology\`）；\`mail.advisory\` 改走原有 \`<id>.unlocked\` 判定。
- \`src/main/java/net/siniplise/noriosbackend/story/StoryBeats.java\`：TABLE 第一条新增
  \`Beat.of("mail.advisory.unlocked", "session.ready", 5000, "冷开场后 5s ⇒ 第一封邮件《【安全通告】弗图姆服务端口检测到未授权 AI 实例》（通知在演出期间压住，进入游戏后以 notification_06 放出）", f -> f.has("session.ready"))\`
  —— 冷开场（\`session.ready\`，LocalArcadeWebSocket.java:456 每次进入世界都会发）后 5s 到达，演出期间通知 defer，\`boot.completed\` 进入游戏后 flush 播 \`notification_06\`。
- 老存档：\`session.ready\` 已有旧时间戳（或 \`factAt\` 无记录按“刚到”处理）⇒ 进入世界时规则立即满足，仍能收到这封信（音为 \`comms-mail-arrival\` / notification_14）。

**测试**：\`StoryBeatsTest.tableIsSane\` 22→23 条 / 21→22 个 fact；新增 \`firstAdvisoryMailWaitsAfterSessionReady\`（3s 不发、6s 发 \`mail.advisory.unlocked\`）；\`LocalArcadeWebSocketCommandTest.mailOnlyStaticVisibleByDefault\` 初始断言改三封 + \`mail.advisory.unlocked\` 后出现 \`mail.advisory\`；\`LocalArcadeWebSocketArtifactsTest.wsWithPack\` 的 resetFacts 补 \`mail.advisory.unlocked\`。

**验证**：全量 \`./tools/gtest.sh --offline test\` → build/tmp/full-test-q82.log BUILD SUCCESSFUL EXIT=0，tests 935 / failures 0 / errors 0 / skipped 48（count_tests.py）。4183 已重启。

**待真机验证**：新号/新世界：冷开场演出结束后收到弗图姆安全通告通知（音 notification_06）；收件箱里这封信从“开局就在”变为进入游戏后到达；老存档仍能读到该信。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/story/StoryBeats.java.before-q82-20270101、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q82-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketCommandTest.java.before-q82-20270101、backups/src/test/java/net/siniplise/noriosbackend/story/StoryBeatsTest.java.before-q82-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-q82-20270101、backups/docs/OPEN_QUESTIONS.md.before-q82-20270101、backups/docs/HANDOFF.md.before-q82-20270101。


## Q83 · 终端 chmod 无效：chmod +x / chmod 777 后 QFR-9000.exe 仍无法执行、ls 也没有 x 位（用户 m09402，已修 2027-01-01）

**现象**（用户 m09402 原话）：「chmod +x 后QFR9000仍然无法执行,ls也没有x权限,就算chmod 777也是」。

**根因**
- `src/main/resources/static/terminal/TerminalWindow.js` 原 `chmodCommand` 是空壳：解析 target、调 `vfsWritePerm` 校验写权限，但从不改 `node.exec`。所以 chmod 永远“成功”（不报错）却无任何效果。
- 权限渲染与可执行判定都只看 `node.exec`：ls `vfsEntry`（`perms: node.exec ? "-rwxr-xr-x" : "-rw-r--r--"`）、`wineCommand`（`if (!node.exec) … 权限不够`）、`execPathCommand`（同）。
- QFR-9000 = 世界包 `file.qfr_exe`，`display_path` 为 `下载/QFR-9000.exe` → VFS 路径 `/home/<user>/下载/QFR-9000.exe`，不在归档区，`buildUnixTree` 里 `exec: inArchive && /\.exe$/i.test(f.name)` 得 false，本来就没 x；需要 chmod 才能执行。

**修复**
- VFS 适配层 `M()` 新增 `chmod(r, executable)`：校验写权限后把该路径写入 `vfsOverlay.files`（沿用原 `mtime/virtual/owner/exec/file`），并清 `vfsOverlay.removed`；`buildUnixTree` 每次 `tree()` 重建，覆盖节点的 `exec` 立即生效。
- 新增 `chmodParseExec(mode, curExec)`：八进制（755/777/644/000…）按 `(n & 0o111) !== 0` 折叠到 exec 位；符号模式（`+x` / `-x` / `u+x` / `a-x` / `u=r` / `ug=rw,o=x` / `X`）按 rwx 位真实语义运算后取 `& 0o111`；非法模式返回 null。
- `chmodCommand` 重写：处理 `-R/-v/-c/-f/-H/-L/-P/--` 之外取 MODE + files；非法模式报 `chmod: 无效模式: <mode>`；逐文件 `stat → vfsWritePerm → ctx.fs.chmod(abs, nextExec)`；归档区仍只读（`WRITE_DENIED_MSG`）。`chown` 走原校验逻辑并单独修 usage 文案（原来错写 `usage: chmod owner file...`）。

**验证**
- `node --check` 通过；`chmodParseExec` 19 用例单测全过（`build/tmp/test_chmod_parse.cjs`）。
- 全量 `./tools/gtest.sh --offline test` → tests 935 / failures 0 / errors 0 / skipped 48，BUILD SUCCESSFUL（`build/tmp/full-test-chmod.log`）。
- 4183 重启（bootRun pid 108451，`/ 200`），覆盖脚本 `/assets/TerminalWindow-Hb4yqnNK.js` 含 `chmodParseExec` 与 `async function chmod(`。

**待真机验证**
- `chmod +x QFR-9000.exe` → `ls -l` 出现 x 位，`./QFR-9000.exe` 或 `wine QFR-9000.exe` 能启动；`chmod 777` 同样；`chmod -x` 后恢复「权限不够」。
- 归档区 `/mnt/RSRCH-COLD-VOL` 仍只读（chmod 报 `文件系统拒绝写入请求：只读文件系统`）。
- 注意：`vfsOverlay` 是内存态，刷新/重开终端后权限改动会丢。

**备份**：backups/src/main/resources/static/terminal/TerminalWindow.js.before-chmod-exec-20270101、backups/docs/OPEN_QUESTIONS.md.before-q83-20270101、backups/docs/HANDOFF.md.before-q83-20270101。


## Q84 · 终端 wine / ./ 执行 QFR-9000.exe「没有真正执行」——应与双击一致（播 QFR-9000 启动动画并发 fact）（用户 m09501，已修 2027-01-01）

**现象**（用户 m09501 原话）：「没有真正执行,实际上wine 或者./应该和双击是一样的,放QFR9000启动动画发fact」。

**根因**
- 双击链路（`frontend/assets/FilesScreen-BmorLrPA.js` onOpen B）：`n.file.launch === "qfr"` 时未安装就 `client.emitFact { factId: "qfr.installing" }`（已安装则跳到归档区目录）；`openEmitsFact` 文件则发该 fact。
- `qfr.installing` 触发前端 `Nje` 组件（`NormalApp-Cn6agT0F.js @2456462`）：`const t = fr("qfr.installing"), e = fr("qfr.installed"), r = t && !e` → 渲染全屏 QFR-9000 splash 启动动画；动画结束后前端自动 `client.emitFact { factId: "qfr.installed" }`（失败每 2000ms 重试）。
- 终端 `wineCommand`（`src/main/resources/static/terminal/TerminalWindow.js`）原来只认 `file.openEmitsFact`，没有 `launch === "qfr"` 分支，因此 `wine QFR-9000.exe` 只打印「已启动」不发任何 fact，前端动画也不出现。此外 wineCommand / execPathCommand 还要求 `node.exec`（x 位），而 QFR-9000.exe 在 `/home/<user>/下载/` 本来没有 x 位，双击却能运行。

**修复**（`src/main/resources/static/terminal/TerminalWindow.js`）
- `wineCommand` 新增 `launch === "qfr"` 分支：`e.getQfrInstalled()` 已装 → 打印「wine: QFR-9000 已安装（归档区挂载于 /mnt/RSRCH-COLD-VOL）」返回；未装 → 打印「wine: 兼容子系统正在加载 QFR-9000.exe ...」并 `client.emitFact { factId: "qfr.installing" }`（前端 Nje 播启动动画，动画结束自动发 qfr.installed 完成安装）。
- `wineCommand` 去掉 `node.exec` 要求（真实 wine 跑 .exe 不需要 +x）；`execPathCommand` 把 `.exe` 分支移到 x 位检查之前，`./QFR-9000.exe` 与双击一致走 wine 运行时；非 .exe 的脚本/二进制仍要求 x 位。

**验证**
- `node --check src/main/resources/static/terminal/TerminalWindow.js` 通过。
- 全量 `./tools/gtest.sh --offline test` → tests 935 / failures 0 / errors 0 / skipped 48，BUILD SUCCESSFUL（build/tmp/full-test-qfr.log，EXIT=0）。
- 4183 重启（bootRun pid 126596，`/ 200`），覆盖脚本 `/assets/TerminalWindow-Hb4yqnNK.js`（142420 字符）含 `launch === "qfr"` 分支与「QFR-9000 已安装」提示。

**待真机验证**
- 新账户 `wine ~/下载/QFR-9000.exe` 或 `./QFR-9000.exe` → 出现 QFR-9000 全屏启动动画，动画结束归档区可读（qfr.installed）；已装后再次执行提示「QFR-9000 已安装」。
- 归档区 `/mnt/RSRCH-COLD-VOL` 安装前仍是未知文件系统、安装后 qsfs。

**备份**：backups/src/main/resources/static/terminal/TerminalWindow.js.before-qfr-launch-20270101、backups/docs/OPEN_QUESTIONS.md.before-q84-20270101、backups/docs/HANDOFF.md.before-q84-20270101。

## Q85 · 你画我猜（pictionary）Nori 看不到真实画布？——实为看图链路的 clue 契约矛盾（用户 m09606，已修 2027-01-01）

**用户 m09606**：问「你画我猜能不能让 Nori 看到真实画布（而不是字符画）」。

**结论：链路本来是通的**——前端 submitStrokeBatch → 后端 PaintingCache → PictionaryCanvas.renderPngDataUri（256×256，纸色 #EDE3CB）→ PictionaryTurnPlanner 带 image → PersonaGameTurn 拼 image_url → LLM 以图片形式收到。用 build/tmp/RenderHouse.java 渲染 9 笔画小房子 → build/tmp/house_rendered.png 核对：纸色、黑矩形+门、红屋顶均正确。
官方 pictionary.snapshot 通道未接（旧 Node 也未接），不影响看画。

**真问题（已修）**：提示词自相矛盾，猜答案回合她常不带 clue 字段 ⇒ 这一手被 planner 判非法、作废。
- GAME_TURN_PROMPT 规则 9 末句原写「只有真的要出提示词（选了 clue 这个动作）时才写 clue，否则写成 null。」，而 pictionary 猜答案时合法动作清单里没有 clue 动作；
- 规则 10 仍写「局面里会给你一张「他正在画的」字符画」，与实际（图片）不符。

**修复**（2027-01-01）：
- src/main/java/net/siniplise/noriosbackend/persona/game/PersonaGameTurn.java：规则 9 补例外（pictionary 轮到你猜答案时清单里没有 clue 这个动作，但也必须写 clue，缺了直接作废）；规则 10 改为「他的画会**以图片形式附在本条消息里**，直接看那张图」+ 答案写进 clue.word（优先于第 9 条「否则写成 null」）。
- src/main/java/net/siniplise/noriosbackend/arcade/turn/LocalGameBrain.java：RETRY_HINT 追加 clue 提醒（「如果本回合要求 clue（出提示词 / 你画我猜猜答案），clue 字段不能缺：你画我猜时 clue.word 就是你猜的那个词。」）。
- 注：clueConstraintFor(game) 对 pictionary 已有「硬性要求 · 猜答案回合必须带 clue {word,count}」，只在 clueMode=true 时拼入；PictionaryPosition.java:158 传 true。

**验证**：全量 ./tools/gtest.sh --offline test → 935 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q85.log）；4183 重启 bootRun pid 204050，/ 200；探针 build/tmp/pictionary_probe.py（日志 build/tmp/q85_probe.log）：round.word=电源插座，她连续 submitGuess（太阳雨、水晶球…），第一次缺 clue 被 WARN 后带 RETRY_HINT 重问成功；她每次描述不同画面（章鱼/小房子+树），说明确实在看图。日志尾部「她的回合连续走了 8 步仍未交回，停止（agent 模式=llm）」——猜错继续猜，属现有上限。

**待真机验证**：真机玩你画我猜，Nori 的猜词是否来自画（而非乱猜）。另：deepseek-chat 看图能力有限，识别不准属模型能力，不属链路。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/persona/game/PersonaGameTurn.java.before-q85-clue-prompt-20270101、backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/LocalGameBrain.java.before-q85-retry-hint-20270101、backups/docs/OPEN_QUESTIONS.md.before-q85-20270101、backups/docs/HANDOFF.md.before-q85-20270101。


## Q86 · 森林寻宝突然死亡阶段 Nori 在 llm 模式下永不出手（m09895 审计，已修 2027-01-01）

**现象**：森林寻宝（codenames）双方提示词用完进入 SUDDEN_DEATH（突然死亡）后，轮到 Nori 该猜格子时她不动，只能等玩家一直猜/结束。

**根因**（src/main/java/net/siniplise/noriosbackend/arcade/turn/CodenamesTurnPlanner.java:63-129 原 plan）：llm 模式（默认 nori.arcade.agent=llm）走 planner。原 plan 的 A 段（给提示词）要求 canGiveClue（phase==null 或 NORMAL），B 段（猜牌）要求 turnOpen（history 最后一条 endedBy 为 null）。SUDDEN_DEATH 阶段的常见状态是上轮已收尾（turnOpen=false）且 canGiveClue=false ⇒ 直接落到 "if (!turnOpen) return Optional.empty();" ⇒ planner 永不产命令，runAgentTurns 无动作可发。rules 模式下 CodenamesEngine.agentCommand(:1231-1236) 有 SD 分支所以 rules 不受影响；旧 Node nori_game.js sdTick(:660-758) 由定时器驱动 SD 猜牌（codexRemaining myLeft=key[foe] 未解 AGENT>0 才猜），Java 没有对应实现。

**修复**：
- src/main/java/net/siniplise/noriosbackend/game/codenames/CodenamesPosition.java：新增 public List<Map<String,Object>> suddenDeathLegalOptions()（只列未解格子 cell:N，不含 end/clue——引擎 SD 阶段拒绝 endTurn/submitClue）。
- src/main/java/net/siniplise/noriosbackend/arcade/turn/CodenamesTurnPlanner.java：加 PHASE_SUDDEN_DEATH 常量；plan() 在侧别校验后先判 phase，SD 走 planSuddenDeath；新增 planSuddenDeath（suddenDeathTargets(gameState, other(her))<=0 或 !hasOpenCells() → empty，否则 GameTurnRequest(maxActions=1, clueMode=false, legal=suddenDeathLegalOptions())）；新增 suddenDeathTargets（key[side] 行 AGENT 且 cells[i].solvedBy 为 null 计数，对齐 CodenamesEngine.remainingAgents 与旧 Node codexRemaining）、other()、suddenDeathObservation（含「突然死亡/不能再给提示词/你（Nori）这侧还剩 N 个/未翻开词/之前给过的提示词/你并不知道哪张能猜中」，仿旧 Node buildCodenamesSdSpec）、recentClues（history 末 8 条 clue）。
- toCommand 未改：cell:N 已映射 submitGuess{cell:N}。

**测试**：新建 src/test/java/net/siniplise/noriosbackend/arcade/turn/CodenamesTurnPlannerSuddenDeathTest.java（4 用例：SD 剩余目标时出猜牌请求且 legal 无 end/clue、目标全解时 empty、只剩 1 个目标时 legal 相应收敛、cell:N → submitGuess）。

**验证**：聚焦 ./tools/gtest.sh --offline test --tests ...CodenamesTurnPlannerSuddenDeathTest --tests ...CodenamesTurnPlannerTest → 19 tests BUILD SUCCESSFUL；全量 ./tools/gtest.sh --offline test → tests 939 / failures 0 / errors 0 / skipped 48，BUILD SUCCESSFUL（build/tmp/full-test-q86.log，EXIT=0）；4183 重启 bootRun pid 312856，/ 200。

**待真机验证**：森林寻宝打到突然死亡，Nori 会自己猜格子（她侧还剩目标时），不再卡住。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/CodenamesTurnPlanner.java.before-q86-sd-20270101、backups/src/main/java/net/siniplise/noriosbackend/game/codenames/CodenamesPosition.java.before-q86-sd-20270101、backups/docs/OPEN_QUESTIONS.md.before-q86-20270101、backups/docs/HANDOFF.md.before-q86-20270101。

## Q87 · 国际象棋终局后（认输/和棋/将死）llm 模式下她仍被派活 → 引擎拒她的 move → 前端报错

- 现象（审计发现，尚未真机触发）：国际象棋里玩家认输 / 和棋 / 被将死后，若此刻正好轮到「她」，LocalArcadeWebSocket.runAgentTurns 仍走 ChessTurnPlanner.plan → 发 /game-turn → 她给一条 move → runtime.dispatch("agent", move) 被 ChessEngine.move 拒：`Game is not in progress: <status>`（ChessEngine.java:157-159）→ llm 模式抛 ArcadeAgentException → broadcast(agentErrorFrame)，前端弹错误提示。
- 根因：ChessTurnPlanner.plan 只看 turnIsWhite() 与 hasMoves()，不看对局 status；ChessEngine.statusOf(game) 是 private（先读 status，空则回退旧 phase：opening/middlegame/endgame/playing → playing，其他原样）。旧 Node 的 buildChess / afterChessState 也没有 status 检查（旧版无 status 字段），所以不是回归，是新架构漏掉的终局判据。
- 修复：ChessTurnPlanner.java 新增 `static boolean isGameOver(JsonNode game)`（先读 status；空则回退 phase 归一；返回 `!"playing".equalsIgnoreCase(status)`），plan() 在 gameOf(state) 之后、取 fen 之前 `if (isGameOver(game)) return Optional.empty();`。
- 测试：ChessTurnPlannerTest.java 新增 3 用例——emptyAfterResign（AFTER_E4 + status=resigned）、emptyWhenGameNotPlaying（draw/checkmate/stalemate/RESIGNED）、legacyPhaseGameOver（无 status、phase=resigned → empty；phase=opening → present）。
- 验证：./tools/gtest.sh --offline test 全量 942 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q87.log）；4183 重启 pid 330637，/ 200。
- 待真机验证：认输 / 和棋 / 将死后不再弹 agent 错误；正常对局不受影响。
- 备份：backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlanner.java.before-q87-status-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlannerTest.java.before-q87-status-20270101、backups/docs/OPEN_QUESTIONS.md.before-q87-20270101、backups/docs/HANDOFF.md.before-q87-20270101。

## Q88 · 四枚超限手势里的 gesture.pictionary 生产代码从未调用 → 四枚集不齐、gestures_complete 永不补发（m09895 审计，已修 2027-01-01）

**现象**：游戏内「超限手势」集齐进度缺一枚——你画我猜里她猜出「水母」时不会触发 gesture.pictionary；GestureFacts.ALL 永远集不齐，于是 GestureRuntime.fire 里 `firedOrder.containsAll(GestureFacts.ALL)` 的 `gestures_complete` 永不注入（Q67 的算力上限 bumps 里 gestures_complete 这一档也跟着没机会生效）。

**根因**：判据在 GestureJudge.pictionaryGuess（精确等于「水母」；「水母灯」不算），入口 GestureRuntime.firePictionaryGuess 也有（门控：需 qfr.installed；节流 RETRY_CAP/RETRY_COOLDOWN_MS），GestureRuntime.java:304-320 的注释写着「由上层（将来的 picTick）在拿到词后调这里」——但生产代码里除测试外没有任何调用者。旧 Node nori_game.js:2221-2222 的 picTick 在 guess === '水母' 时直接 this.fireGesture('gesture.pictionary', …)。

**修复**：
- src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java：新增 `public CompletableFuture<Void> pictionaryGuessLanded(String guess)`——排到 loop 上，调 `gesture.firePictionaryGuess(guess)`，有 Fired 就 `onFactInLoop(fired.fact())`，并打 debug 日志。
- src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java：runAgentTurns 里 `commit = runtime.dispatch("agent", command);` 后调 `notePictionaryGuess(cartridgeId, command, commit);`；新增（包可见，供测试直调）`void notePictionaryGuess(String cartridgeId, JsonNode command, CartridgeRuntime.Commit commit)`：observer 空 / commit 未提交 / cartridgeId 非 pictionary / command.type 非 submitGuess / text 空 → 直接返回，否则 `observer.pictionaryGuessLanded(text)`。
- 说明：为什么在这判——事件的 guess 是我们自己发上去的回声，要在发出去的那个词上判（旧 Node 同一时刻 fire）；猜错也算（判据本来只看词）。
- 测试：新建 src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketPictionaryGestureTest.java（2 用例：会话层「水母」注入 / 「水母灯」不注入；WS 层 notePictionaryGuess 把她的 submitGuess 转到会话层）。

**验证**：聚焦 2 tests / 0 failures；全量 ./tools/gtest.sh --offline test → 944 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q88.log，BUILD SUCCESSFUL）；4183 重启 bootRun pid 358387。

**待真机验证**：你画我猜里她猜出「水母」时注入 gesture.pictionary，集齐四枚后补发 gestures_complete（对应剧情文案/算力上限表现）。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java.before-q88-gesture-20270101、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q88-gesture-20270101、backups/docs/*.before-q88-20270101。

## Q89 · 森林寻宝 llm 模式下她给出非法提示词 → 引擎拒（Clue rejected）→ 整局卡死（m09895 审计，已修 2027-01-01）

**现象**：森林寻宝（codenames）llm 模式下，轮到她给提示词时，若 AI 给不出合法线索（把棋盘上的词当提示词、含数字/空格/字位提示、或与棋盘词互为子串），CodenamesEngine.submitClue 会抛 `Clue rejected: <reason>`；LocalArcadeWebSocket.runAgentTurns 的 catch 在 llm 模式且非教程态会抛 ArcadeAgentException → 前端弹 agent 错误，这一轮没有提示词、局面停住。

**依据**：旧 Node 明确注释过实测故障（她把目标词当提示词 → 被拒 → 这一轮的提示词就没了），并在 dispatch_ack 失败时用 fallbackClueWord 兜底（nori_game.js:502-516）。Java 侧 rules 模式的 CodenamesEngine.agentCommand 本来就用 safeFallbackClue 构造兜底线索，但 llm 模式走 planner，没有这层。

**修复**：
- **src/main/java/net/siniplise/noriosbackend/arcade/cartridge/CodenamesEngine.java**：新增 `public JsonNode repairClueCommand(JsonNode state, JsonNode command)`，放在 safeFallbackClue 之后。逻辑：gameOf(state) 空 / command 空 → null；clueNode(command) 空 → null；word 为 null 或 validateClue(word, game) == null（合法）→ null；safeFallbackClue(game) 得兜底词（"词语/东西/事情/物品"中第一个合法的），否则 null；否则返回新的 `{"type":"submitClue","clue":{"word":<兜底词>,"count":1}}`。
- **src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java**：runAgentTurns 里 `JsonNode command = autoNextRound ? nextRound : decide(...)` 之后、节奏闸门前加 `if (!autoNextRound) command = repairCodenamesClue(cartridgeId, runtime, command);`；新增 private 方法：codenames + submitClue + runtime.engine() instanceof CodenamesEngine 时调 `engine.repairClueCommand(runtime.state(), command)`，非 null 就 warn 日志并替换。
- 说明：只换「不合法提示词」这一种；猜牌、endTurn 等其他命令被拒不兜底（仍走 ArcadeAgentException，避免静默降级）。替换后 count 收成 1（与旧 Node 兜底一致）。

**测试**：CodenamesEngineTest 新增 `repairClueCommand_replacesOnlyIllegalClues`（棋盘词「月亮」→ 换成 FALLBACK_CLUES 里的词、count=1、validateClue(null)；合法「颜色」→ null；endTurn → null）。

**验证**：聚焦 CodenamesEngineTest 16 tests / 0 failures（build/tmp/q89-focus.log）；全量 ./tools/gtest.sh --offline test → 945 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q89.log）；4183 重启 START_EXIT=0、GET / → HTTP 200。

**待真机验证**：森林寻宝 llm 模式下她偶尔给非法提示词时，不再弹错误卡死，而是换成通用兜底词继续；正常给出的合法提示词不受影响（日志有 warn「codenames 她的提示词不合法（原词）→ 换成兜底词重发」可作证据）。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/cartridge/CodenamesEngine.java.before-q89-clue-fallback-20270101、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q89-clue-fallback-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/cartridge/CodenamesEngineTest.java.before-q89-clue-fallback-20270101、backups/docs/OPEN_QUESTIONS.md.before-q89-20270101、backups/docs/HANDOFF.md.before-q89-20270101。

## Q90 · 你画我猜：本轮已猜词不记录也不去重 → 观察里没有「已经猜错过」，她可能连猜同一个错词（m09895 审计，已修 2027-01-01）

**现象**：你画我猜轮到她猜时，她若猜错一个词，下一步仍可能对着同一幅画再猜同一个错词（步间 STEP_MS 2200ms，新笔画触发 schedulePictionaryGuess 还会再起一轮）；她自己的提示里也看不到「已经猜错过哪些词」。

**机制（含代码位置）**：
- 旧 Node nori_game.js:2150-2227（picEnsure/picStop/picTick）：`p.guesses` 记录本轮已猜过的词，`if (!guess || (p.guesses || []).includes(guess)) return;` 重复猜不发送；buildPicGuess(:2164-2185) 的 observation 带「你已经猜错过（别再猜这些）：p.guesses.slice(-8)」。
- Java 的 PictionaryEngine.submitGuess（src/main/java/net/siniplise/noriosbackend/arcade/cartridge/PictionaryEngine.java:926-982）原本只写 `round.lastGuess{by,text,atMs,correct}`，全仓 main 没有任何地方写 round.guesses；而 PictionaryPosition.from（src/main/java/net/siniplise/noriosbackend/game/pictionary/PictionaryPosition.java:78-88）一直按 `gameState.round.guesses`（只认字符串数组）读该列表，MAX_WRONG_IN_PROMPT=8 在 :29，提示文案在 :128-133 → 永远为空，提示永不出现。
- LocalArcadeWebSocket 原本也不拦重复猜词。

**修复**：
- **PictionaryEngine.java**：state 形状注释补 `guesses`；newRound(:1201) `round.put("noriRedrawEpoch", 0)` 之后加 `round.set("guesses", MAPPER.createArrayNode())`；submitGuess 里 `boolean correct = matches(guess, entry, locale)` 之后加 `recordGuess(roundNode, guess)`；新增 `private static void recordGuess(ObjectNode round, String guess)`（去重追加）与 `public static boolean isDuplicateGuess(JsonNode state, String guess)`（读 gameState.round.guesses，trim 后整串比较）。
- **LocalArcadeWebSocket.java**：runAgentTurns 里 `command = repairCodenamesClue(...)` 之后加 `command = dropDuplicatePictionaryGuess(cartridgeId, runtime, command);`；新增包可见方法 `JsonNode dropDuplicatePictionaryGuess(String cartridgeId, CartridgeRuntime runtime, JsonNode command)`（非 pictionary / 非 submitGuess / 空 text / 非重复 → 原样返回；重复 → debug 日志并返回 null，本回合到此为止，不提交不刷屏）。rules 模式返回 null 后走 PictionaryEngine.recoveryCommand（恒返 null）。
- 说明：正确猜中的词也一并记入 guesses（轮后换轮清空）；重复判定只挡「猜词」这一类命令，不影响画图/换轮。

**测试**：
- PictionaryEngineTest 新增 `wrongGuessIsRecordedInRoundGuesses`（错猜「完全不沾边」→ guesses 含之，isDuplicateGuess 对原词/带空白原词为 true、别的词 false）、`guessesAreDedupedAndAppended`（同轮重复猜不重复记、不同词追加）、`guessResetOnNextRound`（startNextRound 后 guesses 清空、同一词可再猜）。
- 新测试 LocalArcadeWebSocketPictionaryGuessTest（1 用例：`dropDuplicatePictionaryGuess` 对已猜词返回 null，对没猜过的词与非 pictionary 卡带原样返回）。

**验证**：聚焦 PictionaryEngineTest 38 tests / LocalArcadeWebSocketPictionaryGuessTest 1 test，均 0 failures（build/tmp/q90-focus.log）；全量 ./tools/gtest.sh --offline test → 949 tests / 0 failures / 0 errors / 48 skipped，BUILD SUCCESSFUL in 52s（build/tmp/full-test-q90.log）；4183 重启 START_EXIT=0，GET / → HTTP 200。

**待真机验证**：你画我猜 llm 模式下她猜错后，下一步不会原样重复同一个错词（会换别的词或等她/下一笔）；她的提示中若她多次猜错，应能看到「已经猜错过」列表。日志 debug「arcade: pictionary 她又要猜「X」（本轮已猜过）→ 跳过」可作证据。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/cartridge/PictionaryEngine.java.before-q90-guesses-20270101、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q90-guesses-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/cartridge/PictionaryEngineTest.java.before-q90-guesses-20270101、backups/docs/OPEN_QUESTIONS.md.before-q90-20270101、backups/docs/HANDOFF.md.before-q90-20270101。

## Q91 · 下行帧观察入口 SessionRuntime.observeFrame 在生产代码里没有调用者 → 其余三枚超限手势永不触发、换局收尾失效（m09895 审计，已修 2027-01-01）

**现象**：四枚超限手势里只有你画我猜的「水母」能触发（Q88 直连）；国际象棋她吃子、森林寻宝踩浆果、蛋糕对决的 wolfy 台词与 game_ended 三枚永不触发，gestures_complete 永远集不齐（Q67 的 computeCap bumps 里 gestures_complete +5 阶也就永不生效）。换局时也没有「离开卡带」的自动存档 / 台词软重置 / 人格游戏注记。

**机制（含代码位置）**：
- `SessionRuntime.observeFrame(String rawText)`（src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java:1263）是下行帧的总入口：它先跑 lifecycle.observeFrame，再跑 dispatchGame → gesture.onTransition / gesture.setCartridge。全仓 `rg 'observeFrame'` 只找到这一处与 LifecycleMachine.observeFrame，加上测试里的调用，生产代码没有任何调用者。
- 断链点：旧 `ArcadeWebSocketProxy.java:175`（提交 2c5f8b4 退役旧 Node 栈时删掉）原本 `session.observeFrame(text.text())`。删后 LocalArcadeWebSocket 只做 `out.tryEmitNext(...)`，下行帧不再回头看会话状态。
- 后果一：GestureRuntime.onTransition（src/main/java/net/siniplise/noriosbackend/persona/gesture/GestureRuntime.java:264）的 chess capture / codenames 踩浆果 / cakeduel wolfy_taunt 与 game_ended 分支收不到 transition；fire 的三道闸门（facts.has(qfr.installed)、RETRY_CAP/COOLDOWN、injector.inject）里，「四枚集齐」的那条 gestures_complete 也就不可能发生。
- 后果二：LifecycleMachine.observeFrame（LifecycleMachine.java:59-119）里的 world_joined → phase joined、cartridge_mounted → cartridge、cartridge_unmounted → ended、runtime_transition → phase 全不跑；dispatchGame 里 cartridge_unmounted 分支（autosave("离开卡带", true) + speech.softReset() + persona.gameNote）不跑。
- 旧 Node 侧证据：旧 nori_game.js:1324/1339/1361（cakeduel wolfy_taunt/card_discarded/game_ended）、:1392（chess capture 她吃子）、:1453/1463（codenames 浆果连击）、:2222（pictionary 水母）——Java 的 GestureRuntime switch 早已覆盖同样事件，只是入口断了。

**修复**：
- **LocalArcadeWebSocket.java**：handle() 的 outbox 改为 `deliver(text, t -> { try { out.tryEmitNext(session.textMessage(t)); } catch (RuntimeException e) { log.debug("arcade: 向 {} 写出失败（连接可能已关）: {}", session.getId(), e.toString()); } })`；在 broadcast 之前新增包可见方法
  `void deliver(String text, Consumer<String> sink)`：observer 非空且 text 非空时先 `observer.observeFrame(text)`（异常只 log.warn「arcade: 下行帧观察失败（不影响发送）」，不阻断写出），再 `sink.accept(text)`。
- 选择这个口的原因：broadcast 遍历 outboxes 调 accept，dispatch 的 reply 也走 outbox，所以 world_joined / cartridge_mounted(_ack) / runtime_transition / cartridge_unmounted / web_world_reset_ack 全都会经过 deliver。多连接重复观察由 GestureRuntime 的 dedupeKey 去重与 lifecycle 幂等吸收。

**测试**：
- 新测试 src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketDownstreamTest.java（2 用例）：
  - `deliverFeedsObserverAndStillWrites`：runtime.acceptServerFact("qfr.installed") 后 deliver world_joined 与 cartridge_mounted(chess) 帧 → 写出 2 帧且 runtime.snapshot().cartridge()=="chess"；再 deliver 含 game_start(playerSide white) 与 capture(by black, r h8 × q h1) 的 runtime_transition → 轮询断言注入里有 "gesture.chess"。
  - `deliverWithoutObserverStillWrites`：observer 为 null 时 deliver 仍原样写出。

**验证**：聚焦 LocalArcadeWebSocketDownstreamTest 2 tests / 0 failures（build/tmp/q91-focus.log）；全量 ./tools/gtest.sh --offline test → 951 tests / 0 failures / 0 errors / 48 skipped，BUILD SUCCESSFUL in 52s（build/tmp/full-test-q91.log）；4183 重启后 GET / → HTTP 200。

**待真机验证**：国际象棋她吃子时出现超限手势提示（以及森林寻宝踩浆果、蛋糕对决 wolfy 台词/game_ended）；四枚集齐后 gestures_complete 生效；换局时存档与台词重置正常、无重复注入/重复存档（观察日志与事实列表）。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q91-downstream-observe-20270101、backups/docs/OPEN_QUESTIONS.md.before-q91-20270101、backups/docs/HANDOFF.md.before-q91-20270101。

## Q92 · 象棋 llm 模式下她给出「形状合法但盘上非法」的走法 → 引擎拒 → 前端报错卡局（m09895 审计，已修 2027-01-01）

**现象**：国际象棋（chess）在 llm 模式下，若大脑给出格式正确、但按当前盘面走不了的走法（例如她执黑却给白兵的 e2e4、被挡住的兵、升变少写字母），ChessEngine 抛 CommandRejected；runAgentTurns 里 llm 模式不做 rules 兜底，直接 throw ArcadeAgentException → 上层 broadcast agentErrorFrame：前端弹出错误，且这一盘停在她的回合（玩家不动作就无法继续）。

**对照旧 Node**（/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/90_scratch/js/nori_game.js:917-960 kickChess）：大脑失败/非法时用 pickFallback + pickChessFallback 在「合法集」里挑一个兜底走法，注释写明「否则这盘棋就永远停在她的回合」。

**根因**：ChessTurnPlanner.toCommand 只拿到 reply、没有局面（原注释也承认不校验盘上合法性），只做形状校验（moveCommand 接受 length 4/5、升变字母 q/r/b/n、from != to）。合法集其实在 ChessPosition（game/chess/ChessPosition.java:137-149 parseId）里，planner 的 plan() 早已解析出它。

**修复**（src/main/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlanner.java）：
- 新增 `private volatile ChessPosition lastPosition;`；plan() 开头清空，确认轮到她后用 `lastPosition = pos` 记住当前局面快照（与 CakeduelTurnPlanner 的 lastPosition 做法一致）。
- toCommand() 先取快照，无快照直接 Optional.empty()；对每个形状合法的 uci 再用 `pos.parseId(uci)` 对照合法集（parseId 返回空即盘上非法，LOG.debug 跳过），取第一个两边都合法的。
- 结果：大脑给了非法走法时 toCommand 返回空，LocalGameBrain 原有的「带 RETRY_HINT 重问一次」生效（它本来就有），仍拿不到合法动作才抛错；不再让非法走法打到引擎上。

**测试**（src/test/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlannerTest.java）：
- 原 toCommandMove / toCommandPromotion / toCommandTakesFirstUsable 补上先 plan（现在 toCommand 依赖局面快照）。
- 新用例 illegalMoveIsSkipped（AFTER_E4 下 e2e4 空、e2e4+e7e5 取 e7e5）、promotionNeedsLetter（e7e8 空、e7e8q 有）、withoutPlanOrAfterStalePlan（没 plan 空；plan 过她的回合再 plan 玩家回合后快照被清、不放行）。

**验证**：聚焦 ChessTurnPlannerTest 18 tests / 0 failures（build/tmp/q92-focus.log）；全量 ./tools/gtest.sh --offline test → 954 tests / 0 failures / 0 errors / 48 skipped，BUILD SUCCESSFUL in 51s（build/tmp/full-test-q92.log）；4183 重启后 GET / → HTTP 200。

**待真机验证**：开局与中盘让大脑走合法/非法走法（可让 LLM 故意给错），确认她不再触发前端错误、能重问后落到合法走法；棋局正常推进。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlanner.java.before-q92-legal-move-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlannerTest.java.before-q92-legal-move-20270101、backups/docs/OPEN_QUESTIONS.md.before-q92-20270101、backups/docs/HANDOFF.md.before-q92-20270101。

## Q93 · 蛋糕对决质疑后没有翻牌动画，牌被直接收回、界面锁住要 F5（用户 m11187 / m11442，已修 2027-01-01）

**现象**（用户现场卡片 question-24 答复）：质疑发生时「质疑」横幅看得到；被质疑的牌「直接收回，直接显示质疑结果，然后会触发锁，前端状态不及时更新，需要 F5 后正常下一轮」；我质疑她、她质疑我两种都不翻牌。

**根因**：前端蛋糕对决的 head 过渡与 view 过渡之间有竞态。CakeDuelController（frontend/assets/NormalApp-Cn6agT0F.js）的 offHeadTransition 要播完 pre-present（质疑横幅、1s 暂停、翻牌前奏）才把等待项登记进 prePresentedByVersion 并自己发 advance_visibility_fence；而 offViewTransition 是 `await (this.prePresentedByVersion.get(i) ?? Promise.resolve(YNe))` —— 取不到等待项就立即 syncState 到新 state。后端 LocalArcadeWebSocket 在 dispatch 后（玩家提交 2308-2316、她的自动回合 3164-3176）紧跟着就广播 visibility_fence_advanced，把前端 visibleVersion 直接推到新版本，于是 view 过渡在等待项登记之前就触发：牌被收回、结果直接显示、翻牌那一帧无牌可翻，之后 head 队列继续播 1s / 3s / 10s watchdog，界面像被锁住，必须 F5 才恢复。

**修复**（src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java）：对「含 challenge_made 事件的提交」不提前广播 fence，让客户端按原设计在 head 前奏播完后自己发 advance_visibility_fence（handleFence 收到后再广播 fence，此时 prePresentedByVersion 已有等待项）。判据用已有的 package 可见 `hasEvent(commit.transition(), "challenge_made")`（兼容 {type:...} 与 {type:"engine", event:{...}} 两种事件形状）。两处改动：
- 玩家提交分支：`boolean challengeReveal = hasEvent(commit.transition(), "challenge_made"); if (!challengeReveal) broadcast(fenceMessage(cartridgeId, runtime));`，并在质疑揭示后设 `revealHoldUntil = now + ArcadePacer.AFTER_REVEAL_MS`。
- 她的自动回合分支：同样在 copyEvents 前算 challenged，非质疑才广播 fence（删掉原来重复的声明）。
普通提交（含开局 startGame、其它动作）仍立即广播 fence，行为不变。中途刷新页面时 snapshot 的 visibleVersion 已是新版本，直接显示新状态（可接受）。

**测试**（新测试 src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketChallengeFenceTest.java，3 用例）：challengeRevealDoesNotAdvanceFenceEarly（摆出「她宣称 wizard 实际三张 soldier」→ 玩家质疑 → ack committed headVersion 2、transition 有 challenge_made、广播列表 0 条 visibility_fence_advanced、runtime.visibleVersion()==2；再 handleFence(version 2) → ack + 广播出 fence）、ordinaryCommitStillBroadcastsFenceImmediately（startGame 后 fence 广播 1 条）、hasEventRecognizesBothShapes。

**验证**：聚焦 3 tests / 0 failures（build/tmp/q93-focused-test.log）；全量 ./tools/gtest.sh --offline test → 957 tests / 0 failures / 0 errors / 48 skipped，BUILD SUCCESSFUL in 54s（build/tmp/full-test-q93.log）；4183 重启后 GET / HTTP 200。

**待真机验证**：蛋糕对决里玩家质疑她 / 她质疑玩家，都应先播横幅、翻牌动画，再出结果，可正常进入下一轮，无需 F5。

**备份**：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q93-challenge-fence-20270101、backups/docs/OPEN_QUESTIONS.md.before-q93-20270101、backups/docs/HANDOFF.md.before-q93-20270101。


## Q94 · 你画我猜「她没画」与「她看图模糊猜不中」（用户 m11706，已修 2027-01-01）

**现象**（用户 m11706 原话）：「pictionary她没画,而且感觉她看的模糊,猜不中」。

**根因 1（她没画）**：新版前端包 Nori.Web v2.0.0 没带 `pictionary/` 目录，`/pictionary/drawings.json` 404。`frontend/assets/GameScreen-CgEXO_XJ.js:757` 把画稿地址写死为 `nr = "/pictionary/drawings.json"`，:789 fetch 失败只 `console.warn("[Drawings] Failed to fetch drawings.json")` 后返回空词表；画布组件 `hr` 的 useEffect（:1457）在 `drawer==="agent"` 时用 `new mr(...)`（class mr :866 = NoriAutoDrawer）按画稿逐笔播放，词表为空 → 她当画者时画布空白。旧版备份 `backups/frontend.before-new-web-20261225/frontend.before-new-web-20261225/pictionary/drawings.json` 是完整的 1.2MB / 345 词画稿。

**修复 1**：把旧包画稿复制到 `src/main/resources/static/pictionary/drawings.json`；`LocalStaticHandler.OVERRIDES` 加 `"/pictionary/drawings.json" → "static/pictionary/drawings.json"`（R2：frontend/ 不手改，走静态路由覆盖）。备份 `backups/src/main/java/net/siniplise/noriosbackend/gateway/LocalStaticHandler.java.before-q94-pictionary-drawings-20270101`。

**根因 2（她看得模糊猜不中）**：多模态在 Java 移植时漏了。旧 Node `n_llm.js:1175-1196 gameTurn()` 把图拼成 `{role:'user', content:[{type:'text',text:userMsg},{type:'image_url',image_url:{url:image}}]}` 发给 deepseek-flash（注释「已实测 deepseek-flash 支持多模态（合成图准确答出房子）」）；Java 的 `LocalGameBrain.messages` 历来只发纯文本，`GameTurnRequest.image()` 从没被拼进 messages —— 而提示词里写着「他的画作为图片附在本条消息里，直接看那张图」，她其实看不到图，只能靠 `PictionaryAscii` 字符画盲猜。

**修复 2**（src/main/java/net/siniplise/noriosbackend/arcade/turn/LocalGameBrain.java）：`messages()` 的 user 消息 content 改走新增的 `static Object userContent(GameTurnRequest req)`：`image` 以 `data:image/png;base64,` 开头（与旧 Node 判断逐字一致）时返回多模态数组 `List.of({type:"text",text:userPrompt(req)},{type:"image_url",image_url:{url:image}})`，否则仍返回纯文本 `userPrompt(req)`（无图/坏值不发给上游）。备份 `backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/LocalGameBrain.java.before-q94-llm-image-20270101`。

**测试**：`LocalGameBrainTest` 新增 3 用例 imageIsSentAsMultimodalPart / noImageKeepsPlainText / malformedImageFallsBackToText（14→17）；新测试 `src/test/java/net/siniplise/noriosbackend/gateway/LocalStaticHandlerPictionaryAssetTest.java` 2 用例（OVERRIDES 命中且 classpath JSON 可解析含 apple 数组、isStaticPath 为真）。

**验证**：聚焦 LocalGameBrainTest + LocalStaticHandlerPictionaryAssetTest BUILD SUCCESSFUL in 17s；全量 `./tools/gtest.sh --offline test` → 962 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q94.log，EXIT=0）；4183 重启（python3 build/tmp/start_play_4183.py，bootRun pid 677093），GET / = 200，GET /pictionary/drawings.json = 200 size=1174532 type=application/json。

**待真机验证**：进你画我猜：她当画者时画布应自己把画稿画出来；玩家当画者时她应能看图猜中（不再盲猜）。

**备份**：backups/.../LocalGameBrain.java.before-q94-llm-image-20270101、LocalGameBrainTest.java 同、LocalStaticHandler.java.before-q94-pictionary-drawings-20270101、backups/docs/*.before-q94-20270101。


## Q95 · concord 后台登录命令与 /admin 页面缺失：输对密码也永远报「密码不正确」（审计发现 2027-01-01，未修，待定夺）

**现象**：浏览器打开 `https://concord-clinic.med/login` 输入密码登录，无论对错都提示「错误：密码不正确。」；后台 `/admin`（杰克的 11 篇私密日记）看不到。

**机制**（含代码位置）：
- 世界包 browser_page `browser.concord.login.login` 的 body_html 里 `form.onsubmit` 调 `window.arcade.invoke('concord.login.submit', {password})`，期望 `{ok:true, redirect}` 后 `window.arcade.navigate(r.redirect || '/admin')`。
- Java `LocalArcadeWebSocket.commandResponse`（`src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java:1129`）没有 `concord.login.submit` 分支 → 落到末尾「未实现的本地命令」`{ok:false,error:"local backend does not implement command: concord.login.submit"}` → 前端 `showError('<b>错误</b>：密码不正确。')`，永远失败。
- 官方正确密码 `xiaoyu1123`（来源：`/home/siniplise/WorkBuddy/NoriOSNew/_arch/106_concord_admin_jack_diary.md`，Day 77 日记，bilibili BV1F68V6EErG 0:52:50 抽帧考古）；成功时应写 fact `jack.backend_access`，login 页脚本订阅了该 fact 并 `navigate('/admin')`。
- 世界包**没有** concord 的 `/admin` 页面：只有 `browser.concord.root.index` 与 `browser.concord.login.login`，`concord-clinic.med/admin` 在 live_world_pack.json 出现 0 次。旧 Node `nori_proxy.js` 与 Java src 都没有任何 concord 处理（106 文档 7.2 的 cs_admin.js 改动清单是当时计划，未落地）。Java 里 `jack.backend_access` 无任何引用。
- 密码 `xiaoyu1123` 不在世界包中，`小宇` 在世界包只出现 1 次 → 本地版连密码线索也没有。

**影响**：concord 后台线（杰克 11 篇私密日记）在本地是死路；输对密码也报错，`jack.backend_access` 永不产生。

**待验证**：官方 exe 对 `concord.login.submit` 的完整响应；`/admin` 12 篇文章内容（106 文档有转录）；`jack.backend_access` 在官方侧还解锁什么。

**下一步候选**：A) 只补登录命令（校验 xiaoyu1123 → `observer.acceptServerFact("jack.backend_access")` → `{ok:true,redirect:"/admin"}`）；B) 按 106 文档补 `/admin` 页面（14 页 WordPress 风 + 12 篇文章，内容是录像转录）；C) 先放着。待用户定。


**已实现 A 方案（2027-01-01）**：`LocalArcadeWebSocket.commandResponse` 新增 `concord.login.submit` 分支（`concordLogin(JsonNode)`，常量 `CONCORD_ADMIN_PASSWORD = "xiaoyu1123"`）：密码对 → `observer.acceptServerFact("jack.backend_access")` + `result {ok:true, redirect:"/admin"}`；密码错/缺 password 字段 → `result.ok=false`（页面显示「密码不正确」）。新测试 `src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketConcordTest.java` 3 用例。全量 965 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q95.log），4183 重启 HTTP 200（bootRun pid 802576）。

**仍缺**：`/admin` 页面（B 方案未做）——输对密码会跳到不存在的页面；是否按 `_arch/106` 文档补全待用户定。

**已实现 B 方案（2027-01-01，用户 m12564 卡片选 build）**：按 106 文档的录像转录补全 concord 后台页面。

- 资源：`src/main/resources/concord-admin/` 14 个 HTML（`dashboard.html`、`posts.html`、`post-{78,84,90,93,97,101,104,108,111,114,117,121}.html`）。5 页（dashboard、posts、post-84、post-111、post-121）取自 `_arch/_video/concord_admin/preview/` 的静态预览原样复制；其余 9 页按预览模板 + 106 文档 §二的日记正文生成（正文去掉 markdown 的 `**`，字数按纯文本长度算）。
- 4 篇（Day 1 post 78、Day 27 post 90、Day 78 post 114、Day 79 post 117）离线存档缺正文，页面按旧实现 7.4 的诚实标注写占位段：「（该条目的正文在离线存档中已丢失。原站在此条目上仅保留了标题与元数据。）」，字数 36。
- Java：新增 `src/main/java/net/siniplise/noriosbackend/content/ConcordAdminPages.java`（`BASE_URL = "https://concord-clinic.med"`、`POST_IDS`、`build()` 返回 14 张 raw browser_page，id 为 `browser.concord.admin.dashboard` / `.posts` / `.post.<id>`，title 取页面自己的 `<title>`，`allowed_commands` 空数组，不设 `read_fact`）。`ArtifactStore.from` 在 EasterEggPages 块之后注入。
- 测试：新 `src/test/java/net/siniplise/noriosbackend/content/ConcordAdminPagesTest.java`（5 用例：schema 齐全、列表 12 条链接全命中、post 108 正文/字数 402/nav、4 篇占位、讣告末篇）；`ArtifactStoreTest.realPackConcordAdminPages`；`LocalArcadeWebSocketArtifactsTest` 的 browser_page 总数断言由 4 改为 18（2 包里 + 2 彩蛋 + 14 concord）并补按 id 断言。
- 验证：全量 971 tests / 0 failures / 0 errors / 49 skipped（`build/tmp/full-test-q95-concord.log`，BUILD SUCCESSFUL in 54s）。
- 备份：`backups/src/main/java/net/siniplise/noriosbackend/content/ArtifactStore.java.before-q95-concord-admin-20270101`、`backups/src/test/java/net/siniplise/noriosbackend/content/ArtifactStoreTest.java.before-q95-concord-admin-20270101`、`backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-q95-concord-admin-20270101`、`backups/docs/*.before-q95-admin-20270101`。
- 待真机验证：登录页输 xiaoyu1123 → 跳 /admin 仪表盘 → 文章列表 12 行 → 点进 Day 73 等文章看正文与导航。

