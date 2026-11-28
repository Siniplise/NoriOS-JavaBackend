# HANDOFF · 自己实现 arcade 服务端（接手必读）

> **写于 2026-11-15 05:xx。给下一个接手的 agent（DSH）以及未来的自己。**
> 目标：把 `4183` 从"透明反代"变成"真正的后端"，最终 **4174 彻底删掉**。

---

## 0 · 三十秒看懂现状

```
浏览器 ──► 4183 (Java, 我们)
             ├─ 静态资源      ✅ 自己托管（frontend/）
             ├─ 账号/登录     ✅ 自己实现（/api/auth/*、/api/saves）
             ├─ 人格/TTS/剧情 ✅ 自己实现（/nori-line、/nori-tts…）
             ├─ arcade HTTP   ✅ ws-ticket / entry-status
             └─ arcade WS     ✅ 握手 + 世界 + 挂卡带 + dispatch_ack + ping
          4174 (PyInstaller Python exe，靠 wine)
             └─ 🚧 已被绕过：本地模式下**完全不需要它**
```

**已验证（2026-11-15，4174 停着的情况下）：**
- 页面能进桌面（Live2D / Dock / 状态栏全在）
- 能打开应用（邮件窗正常渲染）
- 能进游戏（蛋糕对决的开局界面：难度选择 + 开始决斗）
- **零失败请求**（`tools/cdp-net-fail.js` 实测）

**还不能做的：** 真打一局（点"开始决斗"后需要卡带状态机）。

**开关：** `-Dnori.arcade.local=on` 启用本地实现；默认 `off` 走原反代。
已在 `.run/app-run.run.xml` 的 VM options 里打开。

---

## 1 · 重要纠偏：卡带现在是"我们实现的"了

`docs/CARTRIDGE.md` 第 1 节写着 **"卡带不是我们实现的"** —— 那句话**已经过时**。

2026-11-15 用户明确要求：

> 「我们不是要重写整个后端吗，如果只写代理，那发行包那些问题还是存在啊？
> 我们的目的就是解决这些问题，然后增加扩展性，并实现跨平台」

所以：
- **卡带规则由我们用 Java 自己实现**，不再依赖 4174。
- 已有部分：`game/chess/`（382 行 MoveGen）、`game/cakeduel/`（566 行）、
  `game/codenames/`、`game/pictionary/` —— 但这些是**给 driver 算"该怎么走"用的**，
  不是 arcade 服务端的权威状态机。两者要合并，见 §6。
- Rust master 源码（`/run/media/.../Nori.Web-master/rust/crates/nori-core/src/cartridges/`，
  10291 行）**只作参考，不许直接搬**。用户原话：
  > 「这是别人的代码，我想自己写，而不仅仅是跨平台」

---

## 2 · 协议契约（抓包得来的，不要猜）

全部来自 `golden/*/ws.jsonl`（2026-10-31 真实录制，1663 帧）。

### 2.1 WS 通道

| 通道 | 路径 | 用途 |
|---|---|---|
| 主 | `/api/arcade/web/v1` | JSON 文本 |
| 媒体 | `/api/arcade/web/v1/media` | 二进制 PCM |

子协议**必须回选** `arcade.v1`（`SubProtocolHandshakeService` 已处理）。
客户端请求的是 `arcade.v1, ticket.<票>` 两个。**不回选 ⇒ 浏览器立刻断 ⇒ 无限重连（实测 75 次）**。

### 2.2 开机握手（顺序固定）

```
c2s {"type":"open_my_web_world","locale":"zh-CN"}
s2c {"type":"world_joined","world":{worldId,mountedCartridges},"session":{isAdmin,mediaGrant}}
c2s {"type":"open_media","grant":"<mediaGrant>"}          ← 这条走 /media 通道
c2s {"type":"mount_cartridge","cartridgeId":"manifold.web","requestId":"<uuid>"}
s2c {"type":"cartridge_mounted","worldId","cartridgeId","transition","runtimes":[...]}
s2c {"type":"cartridge_mounted_ack", 同上 + "requestId"}
c2s {"type":"mount_cartridge","cartridgeId":"chat","requestId":"<uuid>"}
s2c 同上两条
c2s {"type":"ping"}  →  s2c {"type":"pong","serverId":"nori-local-arcade","now":<ms>}
```

**`runtimes[i]` 的形状**（每个卡带一个）：
```json
{ "visibilityFenceId": "ui", "headVersion": 1, "visibleVersion": 1, "state": { ... } }
```

### 2.3 两个 HTTP 端点（开机必经）

| 端点 | 响应 | 前端怎么用 |
|---|---|---|
| `POST /api/arcade/ws-ticket` | `{"ticket":"<任意非空字符串>"}` | 塞进子协议 `ticket.<票>`，**内容不解析** |
| `GET /api/entry-status` | `{"status":"ok"}` | 只有 `ok` 才继续；其它值当"被闸住"并持续轮询 |

> 这两个 502 的后果：页面**永远停在 logo 转圈**，控制台只有
> `[arcade/client] reconnect_scheduled`。不报错、不前进 —— 最难查的一种。

### 2.4 dispatch（玩家操作上行）

```
c2s {"type":"dispatch","actor":"player","cartridgeId":"chat","requestId":"<uuid>","cmd":{...}}
s2c {"type":"dispatch_ack","worldId","cartridgeId","requestId",
     "ack":{"success":true,"committed":true,"headVersion":N,"committedVersion":N,"result":{...}}}
```

- `committed:false` = 收到了但局面没变（合法，前端不会弹"被拒绝"）
- `success:false` = 拒绝，前端会显示错误

### 2.5 局面推进（`runtime_transition`）

```json
{"type":"runtime_transition","version":N,"cartridgeId":"cakeduel",
 "transition":{"events":[...],"patches":[{"op":"replace","path":"/game","value":{...}}]}}
```

**★ 铁律：`patches` 用 JSON-Pointer 前缀，必须 `apply`，不能整块取。**
`chess` 的键是 `/gameState`，`cakeduel` 是 `/game`（`STATE_KEYS` 集中管理）。
详见 `docs/GAME_DRIVERS.md` §0.6 与 `GameStatePatcher`。

### 2.6 上行 event（剧情 fact 入口）

```
c2s {"type":"event","channel":"manifold.chip.status","cartridgeId":"manifold.web","requestId":...}
c2s {"type":"event","channel":"manifold.artifacts.request",...}
```
**剧情推进靠它**（`client.emitFact`）。`GestureRuntime` 已经在消费。

### 2.7 芯片报文的坑（已修，别退回去）

`manifold.chip.status(.result/.changed)` 客户端用 `.strict()` 校验，
多一个 `scanCount` 就抛错 ⇒ 请求 Promise 永不 resolve ⇒ 卡在「解压中」。
清洗器：`gateway/ChipPayloadSanitizer`（只碰 4 个 chip 通道）。

---

## 3 · 卡带的 `state` 结构（写新卡带必须对齐）

### `manifold.web`（桌面）
```json
{ "facts": { "<factKey>": true },
  "variables": { "signalTempPassword", "signalSeed", "danielVerifyStep",
                 "gameStats": {"pictionary|codenames|chess": {plays,wins,losses,draws}},
                 "chip": {"heat","coolAnchorMs"}, "chipScans": [] } }
```
- **`facts` 为空 = 新世界，什么都没解锁**（合法状态，不是缺数据）
- 邮件/文件/浏览器内容全挂在 facts 后面

### `chat`（对话）
```json
{ "operations": {}, "nextMessageId": 1,
  "turn": {"phase":"idle"}, "presentationMode":"audio", "lines": [] }
```

### 游戏卡带（`chess` / `cakeduel` / `codenames` / `pictionary`）
- `chess` → `{ "gameState": {fen, turn, ...} }`
- `cakeduel` → `{ "game": {phase, attackerIndex, players[], cardList[], attackingClaim, blockingClaim, boutWinners[], gameEnded} }`
- 完整字段见 `docs/GAME_DRIVERS.md` §0.5「真实帧形状」

**相位↔行动者**（cakeduel，最容易搞反）：
```
attack  → attackerIndex
block   → 1 - attackerIndex      ← 被攻击方动，不是攻击方！
review  → attackerIndex
pick    → pickPhaseEffects[0].player
```

---

## 4 · 怎么加一个新卡带（DSH 主要工作）

### 4.1 用 mod 接口（推荐，不改主程序）
见 `docs/MODS.md`。核心三件套：
```java
ctx.registerCartridge(new CartridgePlugin() {
    public String cartridgeId() { return "mygame"; }
    public String observe(JsonNode gameState, int agentIndex) { ... } // 给大脑看的文本
    public List<JsonNode> toCommands(List<String> actions) { ... }    // 大脑选择→协议指令
});
ctx.registerTurnPolicy("cakeduel", gs -> ...);   // 覆盖"该谁动"
```

### 4.2 内置卡带要做的四件事
1. **state 的初始形状**（`initialState()`）
2. **`apply(cmd, state)`**：把 dispatch 的 cmd 变成新 state，返回 `events + patches`
3. **`turnPolicy(state)`**：谁该动
4. **`legalActions(state, player)`**：与前端那份规则**行为一致**
   （前端 bundle 里有 `getLegalActionsForPlayer`，不一致会让两边都不动 —— 见 §5）

### 4.3 验证方法（必须）
`golden/` 里有真实帧序列。写完后回放：同一份初始 state + 同样的 cmd 序列，
**输出的 patch 序列要与 golden 一致**。这是唯一能证明"行为等价"的办法。

---

## 5 · 踩过的坑（血泪，别重犯）

| 坑 | 症状 | 判据/正解 |
|---|---|---|
| **WS 收连接用 `Mono.when`** | 上游关了连接却永不 dispose ⇒ 浏览器以为还活着 ⇒ 不重连 ⇒ 卡死只能 F5 | `Mono.when` = 两个都完成。必须"任一方向结束 + 取消另一边"（`firstTermination`） |
| **SpeechQueue 跨线程** | 整回合没发指令 ⇒ 她永不动 | 碰 SpeechQueue/TTS 队列**必须**在 `loop.run` 内 |
| **静态托管抢了需改写的脚本** | 页面能开、功能全不工作 | `nori-prompt-inject.js` 必须让位给反代（`handles()` 里有显式检查） |
| **前端 `isMyTurn` 与我们不一致** | 两边都不动，只能 F5 | 我们的规则必须与前端 bundle 那份**一致**。用 `tools/cake-doctor.js` 判 |
| **拿常量推动画时长** | 抢跑死锁 | 别猜时长，盯信号（`activeEffect` 何时清空） |
| **静默排在 `isAgentTurn` 之后** | 揭示那刻帧旧 ⇒ 死锁 | 静默必须在"轮到她"判定**之前** |
| **只看截图判断可操作** | 白绕一大圈 | 看 `cursor` / `handCursor`，不看画面亮度 |

---

## 6 · 现在该做什么（按顺序）

### ~~第一步：接线 + 验证能进界面~~ ✅ 已完成（2026-11-15）
```
✅ LocalArcadeController：ws-ticket / entry-status
✅ HttpReverseProxy：本地模式下放行这两个路径
✅ GatewayWebSocketConfig：本地模式挂 LocalArcadeWebSocket
✅ 开关 -Dnori.arcade.local（默认 off）
✅ 真浏览器验证：进桌面 / 开应用 / 进游戏开局界面，零失败请求
```

### 第二步：让游戏能真打 —— ✅ 四个卡带状态机已落地
```
✅ cakeduel 状态机（CakeduelEngine + CakeduelEngineTest）
✅ chess 状态机（ChessEngine + ChessEngineTest，2026-11-15 端到端 16 项）
✅ pictionary 状态机（PictionaryEngine + PictionaryEngineTest，33 例，2026-11-22）
✅ codenames 状态机（CodenamesEngine + CodenamesEngineTest，25 例，2026-11-22）
✅ dispatch 真执行（CartridgeRegistry 注册四个引擎；events + JSON-Pointer patches）
☐ runtime_transition 端到端联调（本地 WS 实链路回放）
☐ golden 回放等价（codenames/pictionary 无抓包帧，只能按前端 reducer 对照）
✅ 四个卡带都走 LLM（LocalGameBrain + 四 TurnPlanner；cakeduel 整局实测她赢、chess/codenames 实测她接手）
✅ 战报结构化（GameReport + 整局一条 + LLM 点评）
```

### 第三步：桌面内容 —— ✅ 工件通道 + 芯片通道已通
```
✅ 工件通道（manifold.artifacts.request / fetch）：六类 artifact 都能按类型取原始 JSON
✅ facts 投影（B1/B2）：manifold.web.state.facts 不再空、transition 带 /facts patch + factEmitted
✅ 世界包解析补全：WorldPack 保留 display_path/mime/body_md/subject/from/… 原始工件
☑ 芯片控制器（manifold.chip.*）——`arcade/ChipCatalog` + `LocalArcadeWebSocket` 的 scan/status 分支；只有 `nori:self` 与 buckonair 两条真有读数，其余 87 键不接管（不伪造，见 WaitingTest H25）
☐ 事实门控（未解锁的邮件/文件在数据层仍可请求，只靠前端不显示，见 WaitingTest H23）
```

### 第四步：删掉 4174
```
☐ 所有路径都不再转发（代码里搜不到 upstream 使用）
☐ 去掉 wine 依赖
```

---

## 7 · 文件地图

| 路径 | 作用 |
|---|---|
| `arcade/LocalArcadeController.java` | `ws-ticket` / `entry-status`（新） |
| `arcade/LocalArcadeWebSocket.java` | 本地 WS 主/媒体通道（新） |
| `gateway/LocalStaticHandler.java` | 静态托管（含 `/_mods/{id}/`） |
| `gateway/ArcadeWebSocketProxy.java` | 旧的**反代**（本地模式启用后应不再用） |
| `gateway/HttpReverseProxy.java` | HTTP 反代 + 自有端点白名单 |
| `game/driver/GameDriverService.java` | 卡带驱动（"该谁动"、发指令） |
| `game/*/` | 各卡带的规则实现（棋盘、相位、判词） |
| `mod/` | mod SPI（给 NoriForge 用） |
| `frontend/` | 前端静态资源（**183MB，不入库**，见 `frontend/README.md`） |
| `golden/` | 真实帧录制（协议唯一权威） |
| `tools/cake-doctor.js` | 卡住时一键诊断 |

---

## 8 · 工具速查

```sh
cd /home/siniplise/WorkBuddy/NoriOS-JavaBackend

# 卡住/不动时先跑这个（会直接给结论）
node tools/cake-doctor.js

# 抓失败请求（4xx/5xx/failed）
node tools/cdp-net-fail.js 4183 15

# 抓 console（含 watchdog 判据）
node tools/watch-console.js 4183 20

# 读前端真实状态（谁该动/手牌能不能点）
node tools/probe-cake-fiber.js 4183

# 出牌（按手牌 img 找可点容器）
node tools/cake-pick-card.js 4183 0
```

**⚠ 所有命令都要带路径**，在 `~` 下直接 `node tools/x.js` 会 `MODULE_NOT_FOUND`。

---

## 9 · 两条不能妥协的原则

**① 不猜，测量。**
这几天所有"猜"都错了：猜动画时长（错 4 次）、猜手牌可点（看截图以为亮着）、
猜规则（`Mono.when` 以为等于"任一结束"）。**证据在 golden 帧、日志、fiber 里。**

**② 失败不影响主程序。**
mod 加载失败、某卡带未实现、某个通道不支持 —— 都记日志 + 降级，
绝不让"一个可选部件坏掉"变成"整站不可用"。`ModRegistry` 是范例。

---

## 10 · 本轮踩到的两个精确坑（写下来省下一次排查）

### ① `dispatch_ack` 是**扁平**的，不能嵌 `ack` 子对象
```json
// ✅ 真实形状（golden）
{"type":"dispatch_ack","worldId","cartridgeId","requestId",
 "success":true,"committed":false,"headVersion":23,"result":{...}}
```
我一开始写成 `{"ack":{"success":true,...}}`，客户端 Zod 直接拒收
（`invalid_union, path:["success"]`）⇒ 超时重发三次 ⇒ `dispatch_ack_lost`
⇒ 游戏窗显示"内容加载失败"。

**坑在哪**：客户端代码里读 `n.ack.success`，那个 `ack` 是它在**传输层**包的一层，
不是协议字段。看代码会以为协议里也有 `ack`。**只有对 golden 帧才看得出。**

### ② 游戏卡带的 `state` 不能给空对象
`StartScreen` 里 `o.settings.difficulty` 是**无保护读取**，缺了直接抛
`Cannot read properties of undefined (reading difficulty)` ⇒ 整窗"加载失败"。

最小合法 state：
```json
{"game": null, "settings": {"difficulty": "soldier"}}
```
- `game: null` = 还没开局（前端停在 start 屏；给半成品 game 它会去渲染牌桌然后崩）
- `difficulty` 取值：cakeduck 是 `soldier|wizard|assassin`
- **只给确认过的卡带**，其余回 null（空 state）—— 猜个假形状比空着更糟

---

## 11 · 2026-11-15 05:5x · 接手方（DSH）对齐 golden 的小修

> 这轮只动"报文形状 / 死代码 / 测试"，**没碰** §10 那两条，也没碰游戏状态机。
> 基线是 `d76e8c7`（WorkBuddy 的 arcade 握手提交）；本轮小修**尚未提交**，
> 等 IDEA 里跑完 `LocalArcadeWebSocketTest` 再提交。

逐帧复核 golden 后修掉这几处与真实帧不一致的地方：

1. **`manifold.web` 的 `visibilityFenceId` 应为 `player`**（`chat` / 游戏卡带是 `ui`）。
   之前两个都写 `ui`。客户端会把它原样放进上行 `advance_visibility_fence`。
2. **`cartridge_mounted.transition` 区分 `already_mounted` / `created`**：
   `world_joined` 里已带的写 `already_mounted`，第一次挂载写 `created`
   （golden 里 pictionary 挂载就是 `created`）。之前一律 `already_mounted`。
3. **`pong.serverId` 改成契约里的 `nori-local-arcade`**（之前误写成 `nori-local-java`）。
4. **`manifold.variables` 补 `playerChatCount:0` 与 `idle{maxCompute,shards,abdications,gemPowerUnlocked,heritagesUnlocked}`**
   —— 三轮 golden 的 `world_joined` 里都有；`IdleScreen` 会读 `idle.*`。
   空世界 ≠ 缺字段（和 §10② 是同一个教训的两面）。
5. **删掉 `LocalArcadeController` 的 ticket 记账/核销**：从没被调用过的假实现，
   注释还写着"我们自己的 WS 也会核一次"——实际不核。票只需非空随机串。
6. **`mounted` 改并发容器**：handler 在映射里只 `new` 一次，是**单例**，
   多连接共享同一个世界（这是上游语义：可重连/多开），所以不能假设单线程访问。

**版本号说明**：golden 里新世界是 `0/0`，推进过的世界是 `1/1`（chat 甚至 23/23）——
它是上游按世界单调递增的计数，不是固定值。我们固定 `1`，但要求
`world_joined` / `cartridge_mounted` / `dispatch_ack` **三处报同一个值**，
否则客户端会以为漏了一帧推进。

**新增单测**：`src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketTest.java`
（7 条，纯 JVM、不起 Spring），把上面这些形状 + §10① 的"dispatch_ack 扁平"钉住。

**下一步不变**：§6 第二步（dispatch 真执行 → cakeduel 状态机 → `runtime_transition`）。

---

# 11 · 给 DSH 的任务书（接手第一步）

> 前面 1~10 节是**事实与契约**（协议、state 形状、坑）。
> 这一节是**具体要做什么、怎么验、做到什么程度算完**。

## 11.1 你接手时的状态（已提交，可直接跑）

```sh
cd /home/siniplise/WorkBuddy/NoriOS-JavaBackend
# IDEA 里直接启动 NoriBackendApplication 即可（不需要任何 -D 参数）
```

- `arcade` 由**我们自己应答**（`ArcadeMode` 自动探测：4174 连不上就走本地）
- 已验证：进桌面 → 开应用（邮件）→ 进游戏（蛋糕对决开局界面）
- **点「开始决斗」不会有反应** ← 这就是你要接的活

## 11.2 任务：让蛋糕对决能真打一局

### 为什么现在不能打
`LocalArcadeWebSocket#dispatchAck` 对所有 `dispatch` 统一回 `committed:false`
（"收到但局面没变"）。所以点开始决斗 → 前端发 dispatch → 我们回"没变" → 界面不动。

### 要做的事（按顺序）

**① 建立 cakeduel 的权威状态机**
```
位置：src/main/java/net/siniplise/noriosbackend/arcade/cartridge/CakeduelCartridge.java
入口：implement 现有接口 CartridgePlugin（见 mod/CartridgePlugin.java）
状态：ObjectNode（形状照 §3「cakeduel」那一节，字段名一个都不能改）
```
必须实现三个方法：
| 方法 | 职责 | 注意 |
|---|---|---|
| `initialState(difficulty)` | 新局初始 state | `difficulty` 取值 `soldier/wizard/assassin`；参照 §3 的字段 |
| `apply(state, cmd)` | 执行指令，返回 `{events[], patches[], newState}` | **必须产出 `patches`**（JSON-Pointer），不要整块替换 |
| `actingIndex(state)` | 谁该动 | **复用 `game/cakeduel/CakeduelRules.actingIndex()`**，别重写 |

**② dispatch 接上执行**
```
改：arcade/LocalArcadeWebSocket#dispatchAck
现在：固定 committed:false
改成：
  if (有对应 cartridge) {
      result = cartridge.apply(state, cmd)
      committed = !result.patches.isEmpty()
      回 dispatch_ack（success:true, committed, headVersion=N++）
      再广播 runtime_transition {version, cartridgeId, transition:{events, patches}}
  } else {
      保持 committed:false（未实现的卡带不能假装成功）
  }
```
**★ `dispatch_ack` 必须是扁平结构**（`success` 在顶层，不能嵌 `ack` 子对象）—— 见 §10 ①。

**③ 四个相位**
```
attack   → 行动者 = attackerIndex
block    → 行动者 = 1 - attackerIndex     ← 被攻击方动！最容易搞反
review   → 行动者 = attackerIndex
pick     → 行动者 = pickPhaseEffects[0].player
```
已有实现：`CakeduelRules.actingIndex(JsonNode)` —— 先读它，别自己再推一遍。

### 必须复用的既有资产
| 资产 | 位置 | 用途 |
|---|---|---|
| `CakeduelRules` (299 行) | `game/cakeduel/` | `actingIndex` / `simulateAfterPlayerAction` / `meta(name)` 卡牌元数据 |
| `CakeduelPosition` (267 行) | `game/cakeduel/` | 把 state 转成"给大脑看的观察" |
| `GameStatePatcher` | `game/driver/` | 怎么 apply JSON-Pointer patches（照它做，别自创） |
| `golden/*/ws.jsonl` | `golden/` | 真值来源 |

## 11.3 验收标准（做不到就不算完成）

1. **能打完一整局**：开始决斗 → 声明 → 质疑/放行 → 结算 → 下一局 → 分出胜负
2. **行为与 golden 一致**：同一初始 state + 同一 cmd 序列，产出的 patch 序列要能对上
   （对不上就是规则实现错了，不是"差不多"）
3. **质疑揭示不卡**：`tools/cake-doctor.js` 里 `SpeechQueue 越界=0`、`大脑失败=0`
4. **不破坏已有**：`HttpProxyTest`、`LocalStaticHandlerTest`、`ChipPayloadSanitizerTest`、`ModRegistryTest`、`ArcadeModeTest` 全绿

## 11.4 调试工具（都在 tools/，**必须带路径**）

```sh
node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/cake-doctor.js      # 卡住时先跑这个
node .../tools/cdp-net-fail.js 4183 15      # 抓 4xx/5xx —— 开机卡住时最直接
node .../tools/watch-console.js 4183 20     # 抓 console（Zod 拒收之类都在这）
node .../tools/probe-cake-fiber.js 4183     # 读前端真实局面
node .../tools/cake-pick-card.js 4183 0     # 出牌
```

## 11.5 别做的事

- ❌ 不要动 `frontend/`（构建产物，183MB，不入库；要改前端行为走 `src/main/resources/static/nori-*.js` 注入）
- ❌ 不要搬 Rust master 的代码（只可参考逻辑，用户要求自己写）
- ❌ 不要在 `SessionLoop` 里阻塞；碰 `SpeechQueue` **必须**在 loop 内
- ❌ 不要用 `Mono.when` 收 WS 连接（要"任一方向结束 + 取消另一边"）
- ❌ 不要猜动画时长（盯信号，不猜时间）

## 11.6 一句话总结

**目标是把 `dispatch` 从"回执"变成"真执行 + 广播"**，
其余（握手、静态资源、卡带归属）都已经就位。做完这一件，蛋糕对决就能脱离 exe 真打了。

---

# 12 · 2026-11-15 06:0x · DSH 完成 §11：dispatch 已"真执行 + 广播"

> 工作树改动（未提交，基线 `2d2fc42`）。**验证方式：javac + JUnit launcher（未跑 gradle）**，
> 62 个测试全绿：25 个新增 + 37 个既有验收测试（HttpProxy / LocalStaticHandler /
> ChipPayloadSanitizer / ModRegistry / ArcadeMode，含完整 Spring 装配）。

## 12.1 新增/改动

| 文件 | 作用 |
|---|---|
| `arcade/cartridge/CartridgeEngine.java` | 服务端状态机接口：`initialState / reduce / agentCommand / recoveryCommand / actingIndex`；`CommandRejected` 对应 `command_rejected` |
| `arcade/cartridge/CakeduelEngine.java` | 蛋糕对决权威引擎（约 1100 行）：startGame/reset/play/debugLoadScenario、四相位、claim/pass/challenge/concede、bout/game 结算、难度 AI、Nori tell、debug 场景 |
| `arcade/cartridge/CartridgeRegistry.java` | `cartridgeId → engine`，目前只有 cakeduel |
| `arcade/cartridge/JsonDiffs.java` | JSON 值语义深比较 + **顶层 patch**（remove/add/replace，按 key 排序；与 upstream 一致） |
| `arcade/CartridgeRuntime.java` | state + head/visible 版本 + commit 语义（版本 +1、events 补 `version/index`、空 patch 空 events ⇒ `committed:false`） |
| `arcade/LocalArcadeWebSocket.java` | dispatch 改成**执行 → 广播 transition + fence → 回 ack**；`advance_visibility_fence`；`expectedHeadVersion` 校验（`version_mismatch`）；她的回合自动走；mount 广播 + ack；卸下 `_ack` |
| `gateway/GatewayWebSocketConfig.java` | 本地模式把 `CartridgeRegistry` 注入 WS |

**她的回合怎么解决**：§11 没提，但不处理就永远轮不到玩家之外的人。
参考实现是异步 task + pacing；本地没有外接大脑，服务端用参考实现同款**确定性规则 AI**
（按 `settings.difficulty` 决定诈/挡/质疑，见 `CakeduelEngine#agentCommand`），
每个动作单独发一条 `runtime_transition`，同步走完（最多 8 步防规则 bug 自走）。

## 12.2 真值核对（这是这轮最值钱的部分）

1. **Python 对照夹具逐步回放全过**：`NoriLocalMaster/rust/.../fixtures/reducer_transcripts/cakeduel.json`
   的 16 步（ok/error/committed/result/events/完整 state/版本推进）逐字段一致 ——
   只在洗牌区做 mask（夹具 README 明确：Rust RNG ≠ Python RNG，deck/hand/cardIds 不可比）。
   测试：`CakeduelFixtureReplayTest`（夹具不在时自动 skip）。
2. **golden 开局逐帧核对**：固定 seed=`1793419161859` 重放 startGame，
   patches 路径顺序 `/config,/game,/settings`、`/config`、`/settings` 逐字节一致（含 gameId/seed），
   `/game` 除 deck/discard/hand 外一致，events 类型/顺序/version/index 一致。
3. **自打整局压力测试**：三种难度各 20 局，玩家随机合法动作 + 她走规则 AI，
   800 步内全部分出胜负、她从未卡住（`CakeduelEngineTest#fullGamesAlwaysFinish`）。

## 12.3 已知差异 / 没做的（诚实记录）

- **线协议按 Python 版**：state 原样下发（cardList 全名、settings/config 带 seed）。
  没有实现 Rust 新版那套"给浏览器重新编号、隐藏对手手牌/牌堆"的投影 ——
  录制时（`server: uvicorn`）的 exe 就是原样发的，前端也按那份写。想加投影是独立一步。
- **教程局**：只按参考实现把 `tutorial` 置为 `{"step":"free_play"}`；
  真机前端可能期望完整教程步骤表（B 版是 `settings.seed=20260709` + 首步）。没验，别当已支持。
- **pick 相位**：special 卡整块剔除后引擎不会进入 pick；恢复版前端也从不下发 pick 动作。
  若将来实现 special，这里需要补 `pickIndices` 动作与 `pick_made` 事件。
- **她的语气/台词**：目前只有确定性的动作 + `tell` 事件；接 LLM/SpeechQueue 是另一条链路
  （`GameDriverService`），不在本轮范围。所以 `cake-doctor` 的"大脑失败"天然为 0。
- **动画节奏**：同步连发 transition 没有 pacing 延迟；若真机上出现横幅/翻牌跳帧，
  再按参考实现加 `Task::agent_turns` 那种延迟节拍。

## 12.4 怎么验

```sh
# IDEA 里直接启动（ArcadeMode 已自动探测：4174 连不上走本地）
# 进桌面 → 开蛋糕对决 → 开始决斗（difficulty 任选）→ 打
# 卡住先跑：
node tools/cake-doctor.js
node tools/cdp-net-fail.js 4183 15
```

**下一刀不变**：把 chess / codenames / pictionary 也按 `CartridgeEngine` 落成权威状态机
（现在挂载它们仍是空 state），然后是 §6 第三步桌面 facts/芯片，最后删 4174。

---

## 12 · 另一条线：25503 人格代理（不归本文档管，但有单独任务书）

本文档讲的是 **4183 这一侧**（arcade 协议、卡带、静态托管）。
但"她说话"和"她下棋"还有一半在 **25503（`n_llm.js`，Node 单进程）**：

| 端点 | 谁调 | 作用 |
|---|---|---|
| `POST /game-turn` | `game/HttpGameBrain` | 对局每回合"她怎么走"（**热路径**） |
| `POST /nori-scriptline` | `persona/HttpPersonaClient` | 台词记账（零 LLM） |
| `POST /nori-chip` / `/game-note` / `/act` / `GET /state` | 各处 | 侧路 |

**改造 25503 请看 `docs/PERSONA_25503_HANDOFF.md`** —— 里面有：
- Java 侧依赖的**字段级契约**（改字段名会静默失效，不报错）
- 实测延迟基线（`/game-turn` 0.7~1.1s，**目前不慢**）
- 问题清单 P0~P2，每条带可验判据
- 改造边界（哪些不能碰）与 6 条验收标准

★ 一句话区分两份文档：
**`HANDOFF.md` = 卡带与协议（4183）；`PERSONA_25503_HANDOFF.md` = 人格与大脑（25503）。**

## 13 · 本轮已验证的接线（2026-11-15）

`tools/arcade_probe.py` 一条命令跑完整链路（不需要浏览器）：

```sh
# 协议 + 开局 + 打完一整局
/usr/bin/python3 tools/arcade_probe.py 4185 cakeduel --play

# 协议 + 触发剧情（验证她真的会说话）
/usr/bin/python3 tools/arcade_probe.py 4185 cakeduel --boot
```

实测结果（4174 全程停着）：
- 握手 / 挂载 / dispatch / fence / ping —— 全通
- `startGame` → `committed:true` + `runtime_transition`（patches `/config,/game,/settings`）
- 打完一局：18 步提交、**0 次被拒**、走到 `gameEnded`
- `client.emitFact boot.completed` → `GET /nori-line` 出现台词
  （`s1_desktop#0「欢迎回来，我等你好久了。」`）

★ **这一条是补上的关键接线**：`LocalArcadeWebSocket` 原本**不把上行帧交给
`SessionRuntime.observeUpstreamFrame`**（转发模式下由 `ArcadeWebSocketProxy` 调）。
本地模式下没人调 ⇒ 前端上报 `boot.completed` 却没人接 ⇒ 冷开场不播、
`/nori-line` 永远空 ⇒ 观感是"Nori 一句话都不说"，**且日志里没有任何错误**。
修法：`LocalArcadeWebSocket` 注入 `SessionRuntime`，`dispatch()` 一开始就喂给它。

---

## 14 · 默认形态切到全 Java（2026-11-29）

**目标**：把"线"接到 Java —— 进程内自答成为默认路径，Node 版 `n_llm.js` 原样保留但不再被调用。

### 改了什么

| 文件 | 改动 |
|---|---|
| `persona/web/PersonaChatController.java` | `@ConditionalOnProperty` 加 `matchIfMissing = true`（默认装载）；构造注入 `ChatGate`，`handleChat` 开头先判摸头/摸尾巴，命中回 `chatcmpl-nori-fixed`（与转发控制器同一套形状） |
| `chat/NoriChatController.java` | 去掉 `matchIfMissing = true` —— 只有显式 `--nori.persona.self-chat=false` 才装载 |
| `NoriChatControllerTest` | 显式传 `--nori.persona.self-chat=false`（本类测的是转发分支） |
| `README.md` | 运行形态表改成「C 全 Java 默认」；A 转发标注"旧，需显式开" |
| `docs/WaitingTest.md` | H18 标已解决 |

### 为什么 `ChatGate` 要跟着搬

`ChatGate` 的摸头/摸尾巴固定台词原本只长在转发控制器里。自答模式接管 `/v1/*` 后那个控制器
不装载，闸门若不跟着搬，玩家说"摸摸头"就会变成模型即兴发挥——退化且不一致。现在
`PersonaChatController` 也注入它，两边响应体逐字段相同。

### 验证

- 全量 `./tools/gtest.sh --offline test --rerun-tasks` = **872 tests / 0 failed / 51 skipped**
- 默认启动（不传任何开关）+ `NORI_PERSONA_DIR` 指向副本：日志**没有** `chat: LLM 出口`
  （转发控制器的日志），有 `persona: 共享 PersonaStore` / `persona-llm ... configured=true`
  / `persona-state: 13 个端点就绪`
- `GET /v1/models` → 两条 `owned_by:"nori"`（自答模式特征）
- `POST /v1/chat/completions` "摸摸头" → `chatcmpl-nori-fixed` + `[emotion:happy]` + 八行固定台词（没花 LLM）
- `POST /v1/chat/completions` "你今天怎么样？" → `chatcmpl-nori-<ts>` + 真模型回复

### 回退

`--nori.persona.self-chat=false` 即回到转发形态（要求 25503 在跑），行为与切换前完全一致。
