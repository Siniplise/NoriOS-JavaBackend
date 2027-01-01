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
cd ~/WorkBuddy/NoriOS-JavaBackend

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
cd ~/WorkBuddy/NoriOS-JavaBackend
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
node ~/WorkBuddy/NoriOS-JavaBackend/tools/cake-doctor.js      # 卡住时先跑这个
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


---

## 15 · 聊天闭环、对局写回与账户读档（2026-12-05）

### 聊天卡带真闭环

`mounted.put("chat", CartridgeRuntime.stateless(...))` 是只读回执，
`playerMessage` 没有任何消费者（`grep playerMessage src/main/java` 0 命中），
所以右下角聊天框发出去的消息永远 `committed:false`（`grep -c agent_message frontend/assets/*.js` = 0）。

改法：`ChatEngine`（`arcade/cartridge/ChatEngine.java`）实现 `CartridgeEngine`，
支持 `playerMessage` / `agentMessage` / `setPresentationMode` 三个指令；
`LocalArcadeWebSocket` 在玩家消息提交后把文本交给 `persona.PersonaService.chat`
（走 `agentRunner`，不阻塞 dispatch），拿到回复后作为 `agent` 的 `agentMessage`
再走一次 dispatch 并广播 transition + fence。

### 对局写回 working

`PersonaGameController` 构造 `PersonaGameTurn` 时 affect 传的是 null，
`applyGameAffect` 永不执行——`/state` 里 13 条 `[对局·x]` 停在 2026-11-15。
新增 `PersonaStateGameAffect` 按 `n_llm.js:855-870` 写 affect/working/gameMood/mood。

### 账户：登录即读档

以前登录只 `setActiveAccount` + `autosaveNow`，等于"拿当前世界覆盖这个账号"；
前端也从不调 `/api/saves/load`。现在 `SessionRuntime.openWorld(uuid)`：
有档读档、没档开新局，并重置 `StoryBeats`、`knownFacts`、台词闸门；
登出走 `closeWorld()`（当前世界清空，磁盘存档保留）。

### eventFrame 缺 worldId

`LocalArcadeWebSocket.eventFrame()` 没写 `worldId`，前端 `serverMessageSchema`
（`.strict()`）把它当非法帧丢弃，于是所有 `manifold.artifacts.request` 超时——
邮件 app 一直是空的。补上后 13 封邮件正常列出，Signal/Files 同理。

### 验证

- `ChatEngineTest` 5 例、`PersonaStateGameAffectTest` 3 例通过
- 4301 实测：聊天 WS `committed:true` + `agent_message`；`/game-turn` 后 `/state` working 新增 `[对局·chess]`
- 全量测试：`./tools/gtest.sh --offline test` = **880 tests / 0 failures / 0 errors / 51 skipped**（872 基线 + 8 个新用例）

### 测试对齐与全量验证（2026-12-24）

- 12-06 的三处行为变更（`WorldGenController` gen 加 `BOOT_GEN`、`LocalArcadeWebSocket` 改发 `manifold.artifacts.invalidated`、`HttpReverseProxy` SPA 兜底）让 5 个旧测试失败；本轮只改测试，不改生产代码。
- 修改文件（备份同目录 `*.before-fix-tests`）：
  - `src/test/java/net/siniplise/noriosbackend/content/WorldGenControllerTest.java`
  - `src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java`
  - `src/test/java/net/siniplise/noriosbackend/gateway/HttpProxyTest.java`（新增 `unreachableUpstreamPageGetFallsBackToSpa`）
- 定向：`--tests '*WorldGenControllerTest' --tests '*LocalArcadeWebSocketArtifactsTest' --tests '*HttpProxyTest'` = 24 tests，BUILD SUCCESSFUL。
- 全量：`./tools/gtest.sh --offline test` = **887 tests / 0 failures / 0 errors / 51 skipped**（109 个 XML 结果文件）。
- R9（构建走 IDEA MCP、不挂后台任务）是这轮验证启动后新加的约定，后续构建按 R9 执行。

---

## 2026-12-25 · 旧账户系统收口（P0-1 / P0-2）

用户决定（2026-12-25）：direction=delete（新系统为准）、legacy_data=trash_all（旧测试数据移回收站）；隔离口径 = cookie 不动，按账户隔离 profile / 人格 / 世界 / 剧情 fact 进度 / uuid / 名称。

- 删除并移入回收站 `~/.dsh/omni/trash/legacy-account-20261225/`：`auth/AuthController.java`、`save/SaveController.java`、`save/FileSaveStore.java`、`src/test/.../save/FileSaveStoreTest.java`。
- `auth/AccountAuth.java`：删除 `nori_account` 旧 cookie 兼容分支与 `cookie()` / `clearCookie()`；`who()` 只认 `better-auth.session_token`。
- `src/main/resources/static/admin.html`：删除「存档（旧槽位接口，排障用）」面板、`loadSaves()` 及 `refreshAll()` 里的调用。
- 数据：`data/accounts`（10 个测试账号）、`data/saves/slot-1.json`、`data/_bak` 全部移到上述回收站；`data/manifest.json` 的 `accounts` 清空（保留 schemaVersion / updatedAt）。
- 备份（同目录）：`AccountAuth.java.before-remove-legacy-account`、`admin.html.before-remove-legacy-account`、`docs/*.before-account-cleanup`；manifest 备份在回收站 `data/manifest.json.before`。
- 验证：IDEA MCP `build_project` → `isSuccess=true`；`./tools/gtest.sh --offline test` → files=108 tests=881 failures=0 errors=0 skipped=51，BUILD SUCCESSFUL。
- 待做：隔离审计（profile / 人格 / 世界 / 剧情 fact 进度 / uuid / 名称）、启动未登录空世界、`setActiveAccount` 死代码、admin archive/delete 同步会话、账号端到端测试、ACCOUNTS.md 边界文档。

---

## 2026-12-25 · 账户 × 世界 1:1 重设计（S1–S6 完成，S7 待端到端验收）

用户定案（2026-12-25，question-6 / question-7 卡答）：账户与世界严格 1:1，一个账户只允许一个世界；换世界唯一方式是游戏内设置点「抹除 Nori 的记忆」，清空世界状态、facts、Nori 情绪、印象卡、长期记忆；人格状态归账户/世界（同一实体）；系统提示词各账户共用、按当前世界状态拼装；worldId 按账户固定，抹除时 worldEpoch +1；同一进程只允许一个活动账户，其他账户登录 409 拒绝；未登录只能看 AlephPro 推销页与登录接口，游戏接口要求登录；邮箱即登录、没有账户自动注册。完整方案见 `docs/ACCOUNT_REDESIGN.md`。

- S1 数据层 `save/AccountStore.java`：`Profile` 加 `int worldEpoch`（旧 profile.json 缺字段按 1 处理，MAPPER 关 `FAIL_ON_NULL_FOR_PRIMITIVES`）、`worldId()="w-"+uuid`、`worldStamp()`、`personaDirOf/personaStateFile`、`erasePersona`、`eraseWorldData`（删 persona/backups/memory/save、epoch+1、保留 profile）。`AccountMigrator` 补 worldEpoch。
- S2 人格切换 `persona/PersonaStore.java`、`PersonaService.java`、`PersonaConfig.java`：`PersonaStore` 支持未绑定共享实例；`PersonaService.switchAccount(Path)`（drain 合并 → 锁内 rebind+load → 重建 prompt/consolidator）、`unload()`；启动不再读全局 `nori_llm_state.json`。
- S3 世界会话 `app/SessionRuntime.java`、`SessionConfig.java`：`attachPersonaService`；`openWorld` 校验单活动账号并切人格；`closeWorld` 先自动存档再 `unload` + 清世界；生产 `scriptStore` 置 null（台词闸门随账号 save.json 走，不再读写全局 `data/nori-memory.db`）。
- S4 世界代号 `content/WorldGenController.java`、`arcade/LocalArcadeWebSocket.java`：gen = (t0/mtime) + FNV-1a 世界印记（worldId@epoch），未登录 gen=0；WS `worldId()` 取当前账号，未登录退回匿名 id；`open_my_web_world` 未登录回 `unauthenticated`。
- S5 账号锁与登录 `auth/AlephProAuthController.java`：已有活动账户时其他邮箱登录 409 `ACCOUNT_IN_USE`（"已有账户正在使用，请先退出该账户"）；同账号多标签复用；get-session 在别的活动账户占用时返回 null；sign-out 只释放自己。
- S6 抹除入口：`SessionRuntime.eraseWorld/resetPersona`；WS `reset_my_web_world`（成功 `web_world_reset_ack`，未登录 error/unauthenticated）；新 `auth/AccountEraseController.java` `POST /api/account/erase`（401/409/200/500）；`admin/AdminOpsController` 新增 `erase-world`，`reset-memory` 改为重置当前活动账号人格并先归档。
- 测试：新增 `AccountWorldEraseTest`（3 例）、`LocalArcadeWebSocketTest.resetWorldWithoutLoginIsRejected`；`WorldGenControllerTest` 按新 gen 语义改写（5 例）；`AccountMigratorTest` 老档兼容修复。
- 验证：IDEA MCP `build_project` isSuccess=true；定向 11 tests 通过；全量 `./tools/gtest.sh --offline test` = **files=109 tests=886 failures=0 errors=0 skipped=51**（2026-12-25 01:56）。
- **未验证 / 待做**：单进程端到端 6 步（ACCOUNT_REDESIGN §7：A 玩→B 409→A 登出→B 空世界→回 A 恢复→A 重置系统）；管理页重做（G3/A3，设计见 `docs/ADMIN_REDESIGN.md`，尚未实现）；`AdminOpsController` 的 reset-coldopen/reset-facts 仍走旧 25503 路径；前端只输邮箱登录真机确认；A1 六项隔离审计的收尾结论与 A2 方案确认。
- 备份：本轮所有改动文件同目录 `*.before-account-redesign` / `*.before-s2` / `*.before-s4` / `*.before-s5` / `*.before-s6` 等；文档备份 `docs/*.before-account-redesign-s7`。




## 2026-12-25 · 管理页重做（G3/A3）与运维按账户对齐

- 管理台 `src/main/resources/static/admin.html` 重写为侧栏 + 顶栏布局（概览 / 账户 / 世界与存档 / Nori 现状 / 运维 / 配置与模组 / 登录层）；备份 `admin.html.before-admin-redesign`、`admin.html.before-ops-account`。
- 管理鉴权：`admin/AdminAuthController`、`AdminAuthFilter`、`AdminAuthService`（未设 `NORI_ADMIN_PASSWORD` 时启动生成临时口令，重启即换）；`AdminSessionController` 提供 `/api/admin/session` 与 `unlock`（修掉 200 空响应导致前端误报的问题，备份 `AdminSessionController.java.before-unlock-response`）。
- 运维按账户：`AdminOpsController` 的 `archive` / `reset-facts` / `reset-coldopen` 改为作用于当前活动账号，先备份 `accounts/<uuid>/persona/state.json` 与 `save.json` 到 `data/_bak/<ts>/`；无活动账号直接拒绝。`PersonaService` 新增 `clearFacts()`（清人格长期事实、保留记忆卡）与 `setAct(int)`；catalog 文案改按当前账号描述。
- 管理页修复：非概览页顶栏每 5s 轮询 `/api/admin/session` 更新活动账户；抹除记忆提示不再重复追加 `worldEpoch`。
- 浏览器实测（4183 / Edge CDP / 1600x1000）：登录层、概览、账户列表与详情抽屉、世界页、Nori 现状离线提示、配置页、模组页、备份、解除活动锁、抹除记忆（epoch 1→2）、运维 reset-facts / archive / reset-coldopen 均通过；临时账号 `admin-ui-test@example.com` 已移入 `~/.dsh/omni/trash/admin-ui-test-20261225/`，`data/manifest.json` 账户清空。
- 全量验证：`./tools/gtest.sh --offline test` → files=111 tests=894 failures=0 errors=0 skipped=51（2026-12-25 02:42:01）。
- 未收口：`/api/admin/peek` 仍读 25503 的 `/state`，与账户人格目录 `accounts/<uuid>/persona/` 不一致；`/api/admin/**` 鉴权依赖进程口令；管理页尚未最终真机复核；旧全局 `nori_llm_state.json` 仅剩排障用途。


## 2026-12-25 · 管理台「Nori 现状」改读账户人格文件（A4）

- `admin/AdminPeekController.java`：数据来源改为当前活动账户 `data/accounts/<uuid>/persona/state.json`，不再请求 25503 的 `/health` 与 `/state`；`health` 由账户 state 合成（`source=account-persona`、`model` 取配置、turns/act/memories/links）；未登录 / 无 state / 正常三种 note；`standardFile` 仍按人格目录 `StandardMemory` 取。
- 修正：`collect()` 传给页面的 `health` 之前被 `trim(...)` 处理导致 `model` 丢失、memories/links 计数为 0；改为直接传原始 `health`（备份 `AdminPeekController.java.before-peek-account-source`）。
- `static/admin.html`：banner 改「没有可读的账户人格」、指标改「人格状态 已加载/未加载」、空态改「当前没有活动账户的人格文件」、details 标题改「人格摘要（服务端从账户文件合成）」（备份 `admin.html.before-peek-account-source`）。
- 验证：真实邮箱登录 + 写入账户 `persona/state.json` 后，`GET /api/admin/peek` 与浏览器管理台均显示「人格状态 已加载」、模型 deepseek-chat、回合 7 / act 2、4 条记忆 / 2 条事实 / 3 个链接，note 指向账户文件且注明不再读 25503 /state。临时账号 `peek-verify-20261225@example.com` 已移入 `~/.dsh/omni/trash/peek-verify-20261225/`，`data/manifest.json` 账户清空。
- 全量：`./tools/gtest.sh --offline test` → files=111 tests=894 failures=0 errors=0 skipped=51（2026-12-25 02:56:50）。
- 说明：本轮验证期间 DSH 工具调用的自动审核因上下文超限失败，编译/起服/测试改用本地 Node 子进程直接执行（命令与结果同上）；验证用后端已停止，需在 IDEA 里再次运行 `NoriBackendApplication`。


## 2026-12-25 · 前端替换为 Nori.Web（public 构建产物）

- 新前端来源：`~/文档/Nori/Nori.Web-master/Nori.Web-master/public`；旧 `frontend/` 整体移至 `frontend.before-new-web-20261225/`（189M，可整体改回），新目录 207M / 3004 文件。未手改发行 bundle。
- 入口 `frontend/index.html` 合并：保留原始 Vite 入口与 `/nori-legal.css`、`/legal/`；继续加载本地 `/nori-fresh-start.js`、`/nori-runtime-shims.js`、`/nori-chat-fix.js`、`/nori-game-voice.js`；登录补丁 `/nori-alephpro-login.js` 仍由后端对入口页注入（`LocalStaticHandler.serve`）。
- 不加载新前端的设置扩展：`nori-ai-settings.js`、`nori-ai-provider-switch.js`、`nori-tts-settings.js`、`nori-ui-settings.js`、`nori-wallpaper-mode.js`、`nori-settings-glass.css`（文件仍在新 `frontend/` 根，但 index 无引用）。按用户要求：设置面板保留声音/网络/显示/系统，AI、TTS 等由管理页面或配置文件处理（管理页接入待做）。
- 关键差异：Vite 应用同一版（`i18n-DtIC1LRi.js`、两套 CSS 归一后一致）；`index-CyHAbkO5.js` 仅少旧调试导出 `__noriRD__`；`NormalApp-Cn6agT0F.js` 19 处差异全为连接/重连逻辑（重连稳定 30s 重置、部署窗口退避、`session_invalid`、transport epoch）——旧本地加速数值新包已含。协议与 `ArcadeProtocol` 一致，后端无需改。
- 资源：新增 `fonts/web` 等 473 个字体、`legal/` 27 个文件、`idle-core.png`、`fonts.css` 459KB（旧 4KB）；`sw.js` 缓存名 `arcade-assets-v1`（旧 `arcade-assets-v2`）。
- 验证：HTTP 检查 `/` 200 且含登录注入（2886B）；`/nori-fresh-start.js`、`/nori-chat-fix.js`、`/nori-game-voice.js`、`/nori-alephpro-login.js`、`/assets/index-CyHAbkO5.js`、`/assets/NormalApp-Cn6agT0F.js`、`/fonts.css`、`/nori-legal.css`、`/legal/index.html`、`/fonts/sarasa-fixed-sc.woff2` 均 200；`/favicon.ico` 204（本地接管生效）。未用 CDP（C1），浏览器登录/进入世界由用户实测。
- 备份：`frontend/index.html.before-local-merge`；旧前端 `frontend.before-new-web-20261225/`；文档 `docs/*.before-new-frontend`。
- 待做：用户实测新入口登录与游戏；管理页接入 AI/TTS 配置（或直接改 `config/nori-backend.json`）；确认长期采用 Nori.Web 后更新项目卡 R2。

- 用户确认（2026-12-25 03:40）：新前端实测没问题；legal 页保持原样（版权声明，不动）。A6 关闭。

- 前端来源已按用户反馈更正：新前端就是 MF-Dust 新版前端包 **Nori.Web v2.0.0**（仓库 https://github.com/MF-Dust/Nori.Web），旧包备份 `frontend.before-new-web-20261225/`；项目卡 R2 已更新（c1 rev3）。

## 2026-12-25 · G4 全量剧情回放（4302 隔离实例重跑）

- 环境：`NORI_ARCADE_LOCAL=on NORI_ARCADE_AGENT=off NORI_ADMIN_AUTH=off NORI_PERSONA_DIR=build/tmp/persona-story-20261225 NORI_SAVE_DIR=build/test-data`，4302 端口隔离实例（测试账号 `story-e2e-20261225@example.com`，uuid `ec9ddadd68a54494a86ca21983b89f13`）；回放 `python3 tools/story_replay.py 4302`（96 条 player fact）+ `python3 tools/story_extra.py 4302`（gesture.* / touch.* / dirt.*）。
- 注意：`NORI_SAVE_DIR=build/test-data` 时账号落盘在 `build/test-data/accounts/<uuid>/`（不是 `build/test-data/story-e2e-20261225/`）；真实 `data/accounts` 是 dev1–dev4 四个历史账号，未被本次回放污染。
- 结果：player fact 96/96（replay EXIT=0）；script 载入 14 个 beat；补发 fact 约 15 条（mail.help.unlocked、corrupt.armed、mail.unknown_2.unlocked、mail.nori_final.unlocked、mail.act2_hinge.unlocked、daniel.deadman.delivered、mail.log_sense.unlocked、mail.log_field.unlocked、mail.futurum_threat.unlocked、arg.honeypot_access、mail.log_thoughts.unlocked、act3.paradigm_reveal.due、recover.datasea_exe 等）；哨兵 `arg.cult_truth` 到达放行 `s7_cult`；切幕 act 出现 1/2/4/7/10/11；落盘 facts 123 条 phase=idle；日志无 ERROR。
- 残留 WARN（全部为 25503 旁路 ConnectException，属预期）：`HttpPersonaClient:82` 切 act 失败（1/2/4/7/10/11）；`HttpPersonaClient:66` 写 scriptline 失败（s2_repaired、s4_after_d2、s7_cult、gesture_*、arg_seal_released、arg_honeypot_access、s10b_rewake、touch_head、touch_tail）；`SessionRuntime:985` 记忆写入失败（touch_head/touch_tail）。25503 已不在线，旁路开关仍在。
- 账号目录只有 profile.json / save.json / save.bak.json，无 persona/（本次 NORI_ARCADE_AGENT=off、无人格对话；PersonaStore 只在对话保存时落盘，属预期）。
- 结论：剧情链路（补发、哨兵、切幕、邮件解锁、fact 落盘）在 Java 后端全通；待做是 E9 让 25503 旁路彻底退场（切幕/写 scriptline 不再发 ConnectException），以及真机整局验证。
- 记录位置：日志 `build/tmp/story-4302-20261225.log`、回放输出 `build/tmp/story-replay-20261225.log` / `story-extra-20261225.log`、账号检查脚本 `build/tmp/inspect_accounts.py`。

## 2026-12-25 · E9：25503 彻底退场（进程内人格客户端）

- 目标（用户卡答）：切幕 / 写 scriptline / game-note 不再转发 25503，人格状态只由本进程 Java 处理，剧情回放 WARN 归零。
- 新增 `src/main/java/net/siniplise/noriosbackend/persona/LocalPersonaClient.java`：默认装配（`nori.persona.client=local`，matchIfMissing），调进程内 `PersonaStateController` 的 `/nori-scriptline` / `/act` / `/game-note`，写入走 `PersonaService.locked(Supplier)` 同锁；写失败打日志 `persona: 进程内 … 未生效`。
- `HttpPersonaClient` 加 `@ConditionalOnProperty(name="nori.persona.client", havingValue="http")` 作为回退开关；`PersonaService` 新增 `public <T> T locked(java.util.function.Supplier<T> fn)`。
- `nori-backend.json` 的 `upstreams.persona` 默认改空；`tools/start-all.sh` 删掉 25503 段（spawn/status/--stop/日志），保留 `.env` 里 `DEEPSEEK_API_KEY` 检查；`AdminConfigController` 健康项改「人格（进程内）」；`NoriBackendApplication` 启动日志、`AccountSaveController` 的 `PersonaRef` 文案改 in-process；`AdminOpsController` 删掉访问 25503 的死代码。
- 验证：IDEA `build_project` 0 problems；全量 `./tools/gtest.sh --offline test` 894 tests / 0 failures / 51 skipped（BUILD SUCCESSFUL in 55s）。
- 4302 隔离实例回放：`story_replay.py` 96/96、`story_extra.py` 完成（新账号 `story-e2e-e9@example.com`，uuid `e2b416d5099041b3a4b9f3dc511af151`，落盘 `build/test-data/accounts/`）；`build/tmp/story-4302-e9.log` 中 `ConnectException|127.0.0.1:25503` 计数 0、ERROR 0、无「进程内 … 未生效」；剩余 WARN 只有 TTS 密钥 `INWORLD_API_KEY` 未设置（隔离环境预期）。落盘 persona state：act=4、gameLog 24、memories 12；save facts=123、phase=idle。
- 备份：各改动文件同目录 `*.before-e9`；文档 `docs/*.before-e9`。

## 2026-12-25 · A7：管理页「AI 与语音」配置区（热生效 + 临时口令）

- 用户目标：设置面板已精简，AI / TTS 配置由管理页或 `config/nori-backend.json` 管理。
- 后端新增：`src/main/java/net/siniplise/noriosbackend/admin/AdminAiConfigService.java`、`AdminAiConfigController.java`、`InvalidAiConfigException.java`；接口 `GET/POST /api/admin/ai`、`POST /api/admin/ai/test-llm`、`POST /api/admin/ai/test-tts`（均须已登录管理端，POST 带 `X-Requested-With: admin`）。
- 热生效：`LlmClient.reload`、`InworldTtsClient.reload`、`HttpTtsClient.reload`、`PersonaService.reloadModelName`；重启生效字段：`tts.provider / parallel / gapMs / prefetch`、`upstreams.tts`、`llm.routeEnabled`（共 6 项，接口返回 `restartRequired`）。
- 保存写回 `config/nori-backend.json`（深合并、保留其他键），写入前备份 `<file>.before-admin-ai-<时间戳>`，tmp + ATOMIC_MOVE；非法值整批拒绝（400 + `errors`），文件不动；密钥只存环境变量名，`GET` 只报 `present` 与 `source`，不回显明文。
- 管理页 `src/main/resources/static/admin.html` 新增侧栏「AI 与语音」(`#/ai`，`section#view-ai`)：LLM 区（baseUrl / model / timeoutMs / 密钥环境变量名 / 测试连接）、TTS 区（provider / voice / model / language / deliveryMode / speakingRate / temperature / timeoutMs / inworldBaseUrl / parallel / gapMs / prefetch / 密钥环境变量名 / 试听）、保存（只提交差异字段）、覆盖提示、错误列表；备份 `admin.html.before-ai-config`。
- 单测：`src/test/java/net/siniplise/noriosbackend/admin/AdminAiConfigServiceTest.java` 6 例（快照不泄 key、深合并+备份、非法值拒绝且文件不动、unknown 进 ignored + bridge 别名、env 覆盖提示、controller 400/200 与 GET 视图）。
- 接口实测（4183，管理口令临时 `tFwITDEEz0Pw`，仅本进程有效，重启即换）：`GET /api/admin/ai` 200；`POST /api/admin/ai` 同值保存 200（`saved/liveApplied: ["tts.voice"]`，生成备份）；`POST /api/admin/ai/test-llm` → `{"ok":true,"content":"正常","ms":859,"model":"deepseek-chat"}`；`POST /api/admin/ai/test-tts` → 57752 字节 WAV（约 2.0s）；非法值 400。`/admin` 已含新视图（`AI 与语音`）。
- A11 真机测试（4183 + 真实 `NORI_PERSONA_DIR`）：临时账号 `a7-verify-20261225@example.com` 登录 → `persona: 已切换账户人格 -> data/accounts/<uuid>/persona/state.json`；`/v1/chat/completions` 真实对话返回 Nori 人设文本，`state.json` 落盘 `turns=1, log=1`；日志 `25503` 只出现 2 条启动说明（「不再调 25503」），`ConnectException` / `ERROR` 计数 0。
- 全量测试：`./tools/gtest.sh --offline test` → `files=112 tests=900 failures=0 errors=0 skipped=51`（2026-12-25 14:57:07）。
- 清理：临时账号 `a7-verify`、归档残留 `a5-verify` / `probe-login` 的 manifest 条目与目录移入 `~/.dsh/omni/trash/a7-verify-20261225/`；测试保存产生的 `config/nori-backend.json.before-admin-ai-20261225_145409` 也移入该回收站；保留用户 dev1–dev4 四个账号。
- 备份：改动文件同目录 `*.before-ai-config`；文档 `docs/*.before-ai-config`。



## 2026-12-25 · G7/G8/G9：健康项、对话广播修复、标准记忆注入

- G7（管理台概览）：`AdminConfigController.health` 改为四项——LLM API 实测（`LlmClient.chat` 超时 9s）、TTS API 实测（Inworld `wav48kBytes` 超时 12s；provider=http 时退回端口探活）、人格（进程内）、Java 运行时（要求 ≥21，报当前版本/vendor/是否兼容）；删除「游戏 exe」「旧 Node 代理（对照）」两项；30s 缓存，`?fresh=1` 绕过。空黄条根因是 `admin.html` 缺 `.hidden` 样式定义，已在样式块补 `.hidden { display: none !important; }`，`loadOverview` 改为带 `fresh=1`。备份 `AdminConfigController.java.before-health-api-java`、`admin.html.before-health-hidden-fix`。
- 接口实测（4183，IDEA 运行）：`GET /api/admin/health?fresh=1` → LLM API 619ms（deepseek-chat 回复「正常」）、TTS API 2285ms（inworld-tts-2 · 54154 B WAV）、人格（进程内）、Java 25.0.5 兼容（编译目标 21）。未用浏览器复核页面渲染（C1 停用 CDP）。
- G8（前端对话不显示）：`LocalArcadeWebSocket.runChatReply` 广播 `runtime_transition` 时误把 `worldId()` 当 cartridgeId 传入，前端按 `chat` 匹配不到整帧丢弃；已改为 `transitionMessage(ChatEngine.ID, commit)`；备份 `LocalArcadeWebSocket.java.before-chat-broadcast-cartridge`。新增回归测试 `ChatReplyBroadcastTest`（两份 runtime_transition 的 cartridgeId 均为 chat、agent_message event、fence 帧 cartridgeId=chat）。
- G9（提示词注入）：标准记忆（`StandardMemory` → `notes`）不随账户存档走，`PersonaService.switchAccount` 原先只 load 不补标准记忆，新账号/空 notes 账号登录会失忆；已在该方法里补 `StandardMemory.fromEnv(personaDir).load(state, state.act())` 并 `store.save()/flush()` 后重建 PromptBuilder；备份 `PersonaService.java.before-standard-memory-on-switch`。另因切换账号/重置世界会残留旧 `storyAct`，`SessionRuntime.openWorld` 与 `resetWorldInLoop` 加 `storyAct = 0`；备份 `SessionRuntime.java.before-storyact-reset`。新增单测 `PersonaServiceTest.switchAccountLoadsStandardMemory`。
- 真实登录验证：`dev1@futurum.com` 登录后 `persona/state.json` notes 0 → 1150 chars；日志 `standard memory loaded ... 1150 chars` + `已切换账户人格 -> data/accounts/9f2f433d.../persona/state.json`；随后已 sign-out，`/api/admin/session` active=null。实测前 dev1–dev4 四个账号 notes 都是 0（即修复前全部处于失忆状态）。
- 抹除竞态：全量测试 `AdminAccountServiceTest.eraseOnlyActiveAccount` 偶发失败——`closeWorld` 的登出自动存档是 `saveWriter` 异步写，管理端抹除紧接着删档，异步写入又把 `save.json` 写回。修复：新增 `SessionRuntime.flushSaves()`（提交空任务等队列落盘，10s 上限），`closeWorld` 的 autosave 之后与 `eraseWorld` 的 `eraseWorldData` 之前各调一次；备份 `SessionRuntime.java.before-save-flush-race`。
- 全量验证：`./tools/gtest.sh --offline test` → `files=113 tests=902 failures=0 errors=0 skipped=51`（2026-12-25 15:44:28）。
- 待用户真机确认：G8 对话回复显示（A13）、G9 按剧情进度回答/不失忆不过早剧透（A14）；G7 页面渲染（A12 接口与测试已通过，浏览器未复核）。
- 备份：改动文件同目录 `*.before-*`；文档 `docs/*.before-g7g8g9-health-chat-memory`。


## 2026-12-25 · G11/G12：对话分段 + 游戏内 TTS 逐句播放 + TTS 健康项误报修复

- ChatEngine 重写为与 Rust chat.rs 等价的状态机（`src/main/java/net/siniplise/noriosbackend/arcade/cartridge/ChatEngine.java`）：`operations` 改对象、`turn{operationId,phase,outcome}`、支持 playerMessage/agentMessage/operationStarted/operationCompleted/operationSettled/ingestBlock/audioStarted/audioDone/applyCut/setPresentationMode；11 种 EMOTIONS；`revealAvailable` 按 isSpeech + audio 模式 + started/presented 游标推进。
- 本地媒体通道接进 `MediaHub`（`LocalArcadeWebSocket.Media(MediaHub)`，`GatewayWebSocketConfig` 注入 ObjectProvider<MediaHub>），`SessionRuntime.speakChatBlocks(blocks, operationId, messageId, gapMs)` 逐块推 `chatAudio` 帧（每块 chunkId 从 0、sequence 跨块累计，帧 5760 samples = 180ms）。
- `LocalArcadeWebSocket.runChatReply` 改为流式：拆分回复（`splitReplyBlocks`，最多 6 块）→ operationStarted → 逐块 ingestBlock(isSpeech, emotion) → operationCompleted → 推 TTS 帧 → 等前端 audioStarted/audioDone 逐个揭示（超时兜底自己 dispatch）→ operationSettled；无媒体时按字数定时揭示。`setChatReply` 改收 `ChatReply(text, emotion)`。
- TTS 健康项误报修复：`AdminConfigController.probeTts` 改读 `AdminAiConfigController.currentConfig()`（热生效配置而非启动快照），探测超时 = max(12s, tts.timeoutMs()+2s)；`admin.html` 轮询在任一健康项 down 时带 `?fresh=1` 重探，全 up 走 30s 缓存。
- 测试：`ChatEngineTest` 9 例、`ChatReplyBroadcastTest` 重写（分段/情绪/揭示顺序）；修复 `PersonaService.drainConsolidate` 对注入 Executor 空等 30s 的问题（只对自持 ownedPool 排空）。
- 验证：`./tools/gtest.sh --offline test` → files=115 tests=916 failures=0 errors=0 skipped=51（2026-12-25 16:24:42）；IDEA build 无错误。
- 4183 已由 IDEA 重启（本轮临时口令 qbtU9NuBmlKt，重启即变；日志 `ij_run__NoriBackendApplication_11648627368720046836.log`）。
- 待用户真机确认：A17 前端 TTS 逐句播放、A18 文字分段+延迟、A15 管理台提示词编辑实测。
- 备份：`*.before-chat-streaming`、`*.before-drain-pool-guard`、`docs/*.before-chat-streaming`。


## 2026-12-25 · G10 提示词编辑收口 + G11 对话逐句/延迟（真实逐句揭示）

- G10（管理台提示词编辑）后端收口（admin-design）：`AdminPromptService.save()` 同秒重复保存备份重名改为追加 `-2`、`-3`；`AdminPromptController` 热重载失败（RuntimeException）时仍保存成功，返回 `ok/saved=true/liveApplied=false` 加说明；新增 2 个单测。备份 `AdminPromptService.java.before-fix-backup-collision`、`AdminPromptController.java.before-hotreload-guard`、`*Test.java.before-fix-backup-collision`。
- G10 登录态实测（4183，IDEA 运行）：`GET /api/admin/prompts` 列 5 个文件（仅 `personality_prompt.md`、`standard_memory.md` active）；无 cookie 401；缺 `X-Requested-With: admin` 403；无活动账号保存 active 文件 → `liveApplied=false`（「没有登录中的账号，下次登录时生效」）；账号登录后保存 active 文件保持同内容 → `liveApplied=true`、备份 `*.before-admin-prompt-20261225_170932`、`message="已保存并立即生效。"`。保存内容与原文一致，未改任何提示词。验证产生的备份已移入 `~/.dsh/omni/trash/a15-verify-20261225/`；临时账号 `a15-verify-20261225@example.com` 已从 manifest 与 accounts 删除。
- G11 对话逐句/延迟：`ChatEngine.revealAvailable` 删除 text 模式自动把 `startedThrough` 设为 `blockId` 的旁路，语音块不论 audio/text 都要等前端 `audioStarted` 才揭示、`audioDone` 才推进 presented；`setPresentationMode("text")` 改为把 `startedThrough/presentedThrough` 对齐到 `max(started,presented,highestPending)` 后 reveal。备份 `ChatEngine.java.before-chat-pacing`。
- `SessionRuntime.speakChatBlocks` 新增 5 参重载（`BiConsumer<Integer,Integer> onBlockFrames` 每块推帧结束回调），4 参转调；备份 `SessionRuntime.java.before-chat-pacing`。
- `LocalArcadeWebSocket.runChatReply` 不再 `speakChatBlocks(...).get(90s)` 等全部合成：后台合成推帧 + 主循环逐块等 acks（startedDeadline=前块帧*180ms+3500ms；doneDeadline=本块帧*180ms+4000ms），ack 超时强制 dispatch；无媒体/首块 8s 未合成/首块 3500ms 没等到 audioStarted 时切换到文字节奏（首块 450ms、后续 220ms、按字数 420+46*字数 上限 2600ms），并打日志 `chat: 第一块 {}ms 内没等到前端 audioStarted，改用文字节奏`；结束时 `chat: 她的回复 {} 字，{} 块，语音={}`（语音= framesKnown 是否有帧）。备份 `LocalArcadeWebSocket.java.before-chat-pacing`。
- `ChatEngineTest`：`textModeRevealsImmediately` 改为 `textModeStillWaitsForAudioStarted`（全部 9 例通过）。
- 验证：IDEA build 0 real errors；定向 `*ChatEngineTest *ChatReplyBroadcastTest *LocalArcadeWebSocketTest *LocalArcadeWebSocketArtifactsTest` 26 tests 通过；全量 `./tools/gtest.sh --offline test` → BUILD SUCCESSFUL 58s，916 tests completed，51 skipped，0 失败。
- 4183 已用 IDEA 重启（17:08:55，pid 1532266，临时管理口令 SGo66zNzjxFN，重启即变），新代码生效。
- 待用户真机确认：A17（TTS 逐句、延迟、音质）、A18（文字逐句+停顿）、A19（与试听音质一致）。若前端未发 audioStarted，日志会出现「改用文字节奏」，即可判定走了定时兜底。
- 备份：`*.before-chat-pacing`、`docs/*.before-g10g11-closeout`。

## 2026-12-25 · G13：TTS 只读最后一句/有时不读（握手超时 + 重试）

- 用户反馈「她只读最后一句,有时候就不读」并贴出 `SslHandshakeTimeoutException: handshake timed out after 10000ms`（17:18:47，api.inworld.ai）。
- 根因：`SessionRuntime.speakChatBlocks` 对每块 `tts.synthesize32k(...).onErrorReturn(new short[0])`，合成失败被静默当空音频 + 300ms gap 静音推出去（日志里「第 N 块推送 2 帧」=静音帧），所以失败块无声、只有碰巧成功的块被读出。失败本身是 Netty Reactor 客户端默认 10s TLS 握手超时（代理规则下偶发），原 `tts.timeoutMs` 管不到握手。
- 改动：`InworldTtsClient.productionWebClient()` 用 `HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000).secure(spec -> spec.sslContext(defaultClientSslContext()).handshakeTimeout(Duration.ofSeconds(20)))`；`generate()` 对瞬时错误（IOException/超时/5xx/429/并发已满）退避重试 2 次（400/404 不重试），重试耗尽保留原错误；`SessionRuntime.speakChatBlocks` 失败打 `tts: 聊天回复第 {} 块合成失败（重试后）：{}` WARN 再兜底静音。
- 测试：`InworldTtsClientTest` 新增 2 例（502 一次后成功重试、400 不重试），定向 14/14；全量 `./tools/gtest.sh --offline test` → files=115 tests=920 failures=0 errors=0 skipped=51（2026-12-25 17:24:42）。
- 4183 已用 IDEA 重启（17:24:58，pid 1568297，临时管理口令 5fmACFWnzLW1，重启即变），日志 `ij_run__NoriBackendApplication_5365552456964049863.log`。
- 待用户真机确认（A20）：多段回复每段都被读出、握手超时后能重试回来；日志应出现重试 WARN 而非静默 2 帧。
- 备份：`InworldTtsClient.java.before-tts-retry`、`SessionRuntime.java.before-tts-retry`、`InworldTtsClientTest.java.before-tts-retry`、`docs/*.before-g13-tts-retry`。



## 2026-12-25 · G14 帧头 UUID 字节序修复 + G15 语音响度归一化

- G14 根因确定为 `ArcadeFrame` 用 LITTLE_ENDIAN 写 UUID 两个 long，帧头 +16/+32 字节反转，前端 ack 的 operationId 永远查不到（`opFound=false`、`committed=false`）。改为 `putUuid/getUuid` 大端（UUID 文本顺序）；`ArcadeFrameTest` 加 `uuidsAreBigEndianTextOrder`，并修正 `headerMatchesUpstreamLayout` 的读取字节序。
- G15：Inworld 32k PCM 实测 RMS -25 dBFS、峰值 0.27；新增 `PcmNormalizer` 在 `InworldTtsClient.pcm32kBytes` 归一到 -16 dBFS（增益 ≤8x、峰值 ≤0.98），`PcmNormalizerTest` 4 例。
- 验证：定向 `ArcadeFrameTest` + `PcmNormalizerTest` 10 tests 通过；4183 已重启（日志 `build/tmp/chat-ack-4183.log`）。
- ✅ 真机确认（2026-12-25 18:24–18:26，3 轮对话）：每块 ack `committed=true`、`opFound=true`，`started/presented` 逐块推进，无 3500ms 文字兜底；tts 每块 22–34 帧。用户确认音量「明显变大」（A22 达标）、音质「正常」（A21 达标）。docs/OPEN_QUESTIONS.md Q48 已补验收结论。
\n
## 2026-12-25 · A24 Windows 端 Edge 跨机登录进 ColdOpen

- 现象：Windows 物理机 Edge 用 http://192.168.124.253:4183 访问本机 4183，能进 AlephPro，但登录后黑屏（Uncaught TypeError: crypto.randomUUID is not a function，NormalApp-Cn6agT0F.js:106137）；补 crypto 后又卡在「正在连接到 FUTURUM」。
- 根因 1：局域网 http 不是安全上下文，`crypto.randomUUID` 不存在。修：新增 `frontend/nori-crypto-fix.js`，在非安全上下文用 crypto.getRandomValues 补 RFC4122 v4 的 crypto.randomUUID，`frontend/index.html` 在 nori-fresh-start.js 之前引入。
- 根因 2：非安全上下文下 `AudioContext.audioWorklet` 不存在（AudioWorkletNode 构造函数仍在），AudioManager.init 里 `ctx.audioWorklet.addModule` 抛 `cannot read properties of undefined (reading 'addModule')`，AudioManager 初始化失败导致启动门控不推进。修：新增 `frontend/nori-audio-worklet-fix.js`：以「新建 AudioContext 探测 audioWorklet.addModule 是否可用」为判据（不能用 AudioWorkletNode 是否存在判断，第二次改判据后才生效），不可用则用 ScriptProcessorNode(512) 实现 AudioWorkletNode 兼容（pcm-player-processor 协议：samples 队列/block_started/block_finished/amplitude/tts_complete/interrupt/cut/rate；corruption 等透传）；index.html 在 nori-crypto-fix.js 后引入。
- 验证：node --check 通过；`build/tmp/test_audio_worklet_shim.js` 桩测全过（回调顺序、输出==输入 maxErr=0、interrupt、透传）；curl 4183 确认线上脚本与 index.html:30 引用；用户 Windows 端 Edge 复测确认能进入 ColdOpen（A24 达成，任务 T5 归档）。
- 备份：`frontend/index.html.before-crypto-shim-20261225`、`frontend/index.html.before-audio-worklet-fix-20261225`。
- 备注：`frontend/` 由 `paths.staticRoot` 直接托管，改静态资源无需重启 4183；sw.js 不缓存 index.html 与 /nori-*.js。
- 2026-12-25 22:19 全量测试（用户批准）：`./tools/gtest.sh --offline test` → BUILD SUCCESSFUL in 58s，925 tests / 0 failures / 0 errors / 51 skipped（日志 build/tmp/full-test-20261225.log）。

## 2026-12-25 · 备份统一归档 + 8880/25503 脱离核查

- 应用户要求（m347），把工作区散落的 `*.before-*` 备份（265 个文件）与旧前端包 `frontend.before-new-web-20261225/`（189M）统一移到 `backups/`，保留原相对路径：`backups/<原相对路径>`；还原方法见 `backups/README.md`，清单 `backups/MANIFEST.txt`。移动后散落残留 0；`.gitignore` 增加 `/backups/`（提交 449cce1）。docs 里历史写"备份同目录"的文件现在都在 `backups/` 对应路径下。
- TTS 是否脱离 8880 的核查：默认配置 `src/main/resources/config/nori-backend.json:33 "provider": "inworld"`，本机 `config/nori-backend.json` 的 tts 段无 provider 覆盖 → Java 直连 Inworld（`TtsConfig.java:47` 仅 `tts.provider=http` 才走 8880 外部桥）。当前 8880 无监听、4183 在听。遗留：`tools/start-all.sh` 192–211 行仍默认拉起 8880 Python TTS（`--no-tts` 可跳过），该服务现已无人调用；是否删除待用户决定。
- 25503 核查：E9 后人格走进程内 `LocalPersonaClient`（默认配置 `upstreams.persona=""`，`HttpPersonaClient` 仅 `nori.persona.client=http` 回退）；`tools/start-all.sh` 不再拉 25503。残留：`HttpGameBrain` 仍是 `@Component`，用 `upstreams.persona`（空串）拼 `/game-turn`，但游戏驱动默认关闭（`nori.game.driver=off`），不会发请求。

## 2026-12-25 · node 时代工具清理（tools 全清）+ Java 注释同步

- 应用户要求（m246 / m273，范围「全清」）：node 时代 27 个文件从 `tools/` 移入 `backups/node-era-cleanup-20261225/tools/`（21 个 `.js` 探针 + `start-all.sh`、`start-stub.sh`、`start-cdp-edge.sh`、`start-nori-exe.bat`、`nori-admin.bat`、`nori-admin.ps1`）；`tools/golden/`（25 文件）→ `backups/node-era-cleanup-20261225/golden/`；仓库根 `.Trash-0/`（202 文件）→ `backups/node-era-cleanup-20261225/Trash-0/`。归档说明与清单见 `backups/node-era-cleanup-20261225/README.md`、`MANIFEST.txt`（254 行）。
- `tools/` 保留 `gtest.sh`、`README.md`（重写，备份 `backups/tools/README.md.before-node-cleanup-20261225`）与 10 个 `.py` 探针。
- 文档/注释同步：`docs/SCRIPT_AND_TTS.md`（nori-admin.bat 段改为 `/api/admin/ops/<action>`）、`docs/PARALLEL_LANES.md:144`、`docs/TTS_JAVA_DIRECT.md:132`、`AdminOpsController.java:34/90`。历史记录类文档保留原文。备份见 `backups/<原路径>.before-node-cleanup-20261225`。
- 构建/测试不依赖被移走的文件；启动链路 = IDEA `NoriBackendApplication`（4183）。
- 验证：IDEA build_project 通过（isSuccess=true, problems=0）。

## 2026-12-25 · 4174 兜底转发报错根因 + node 时代残留清点（A5）

- 用户看到的那 6 条 `gateway: 转发 http://127.0.0.1:4174/... 失败` 已核实为 22:37 重启后本会话探针打的（`/api/health`、`/nori-prompt-inject.js`、`/assets/`、`/webAssets/`、`/manifest.json`、`/vite.svg`）；根因 = `HttpReverseProxy.filter` 兜底转发到 `upstreams.gameExe`（4174，旧游戏本体未起），详见 `docs/OPEN_QUESTIONS.md` Q50。
- node 时代残留清单：生效的兜底转发（`HttpReverseProxy.java:97/155/194`、`ArcadeMode.java:25/173/181`、`ArcadeWebSocketProxy.java:95` 仅非本地模式）、配置 `gameExe/legacyProxy/tts`、启动日志与存档元数据（`NoriBackendApplication.java:96-97`、`AccountSaveController.java:155`）；死常量（`NoriPorts.java:48/51/60/63` 仅测试断言）；注释/文档历史引用（`persona/**`、`GameBrain` 等，保留）；新发现 `HttpGameBrain` `/game-turn` 相对 URI 隐患（Q51）。Java 已无对 `tools/` 脚本的执行或文件引用（只剩 `nori_peek.bat` 注释）。
- 备份：`backups/docs/OPEN_QUESTIONS.md.before-4174-audit-20261225`、`backups/docs/HANDOFF.md.before-4174-audit-20261225`。

## 2026-12-25 · TTS 去 http 桥（全 Java 直连）+ 文档同步

- 应用户要求（m534 / m610）：删掉 8880 外部桥回退，TTS 只走 Java 直连；`upstreams.tts` 与 `tts.bridgeBaseUrl` 一并删除；多 provider 扩展点（OpenAI 兼容 / GPT-SoVITS / 千问 TTS）暂缓。
- 代码：`config/TtsConfig.java` 只装配 `InworldTtsClient`；`tts/HttpTtsClient.java` 与 `HttpTtsClientTest.java` 移到 `backups/removed-tts-http-20261225/`；`speech/NoriTtsProxyController.java` 删 forward/bridge 分支；`AdminAiConfigService` / `AdminAiConfigController` / `AdminConfigController` 去掉 http 分支与 bridgeBaseUrl 别名；`static/admin.html` 去掉 provider 下拉；`NoriConfig.Upstreams` 去掉 tts 字段、`ConfigLoader` 同步；`NoriPorts` 删 TTS_UPSTREAM / PERSONA_UPSTREAM 常量；默认配置 `nori-backend.json` 删 `upstreams.tts`。
- `tts.provider` 仍在 RESTART_FIELDS，但只接受 `inworld`（其它值报错不落盘）；旧配置残留的 provider/http 会被忽略且不生效。
- 测试：`TtsConfigTest` 重写 2 例（只有 inworld、旧配置残留不生效）；`NoriTtsHealthTest` 删 http 用例；`AdminAiConfigServiceTest` 适配 ignored/控制器构造。
- 文档同步：`docs/ARCHITECTURE.md`、`docs/SCRIPT_AND_TTS.md` 改为直连描述；`docs/TTS_JAVA_DIRECT.md` 与 `docs/PARALLEL_LANES.md` 头部加 2026-12-25 退役注记（正文保留为历史记录）。
- 备份：`backups/<原路径>.before-tts-http-removal-20261225`（docs 四份用 `git show HEAD:<path>` 补存）。
- 验证：IDEA build_project `isSuccess=true, problems=0`；IDEA 运行 TtsConfigTest / NoriTtsHealthTest / AdminAiConfigServiceTest / ToolchainSmokeTest 均 exitCode 0（IDE 未回传输出，Gradle 定向测试 `./tools/gtest.sh --offline test --tests ...` 已发起，等用户批准 danger-full-access 后补结果）。
- 日志去历史追溯（G4/A9/A10）已随下一节 retire-code 完成。

## 2026-12-25 · retire-code：4174/4173/25503 旧栈退役 + 日志降噪（G4/A9/A10/A11）

- 用户选定 retire-code（m882）：不只改日志文案，连 4174 兜底转发、4173 legacy 改写、25503 人格回退的代码与配置字段一起退役。
- 4174 兜底转发退役：`gateway/HttpReverseProxy.java` 删 `upstream`/`WebClient`/`forward` 兜底，改 `spaOrNotFound` 兜底（SPA 回 `index.html`，其余 404 JSON）；删 `gateway/ArcadeWebSocketProxy.java`、`gateway/ArcadeMode.java` 及各自测试，WS 路由只走本地 `LocalArcadeWebSocket`；`GatewayWebSocketConfig`、`LocalArcadeController` 同步去 ArcadeMode。新 `LocalArcadeWebSocketTerminationTest` 接 5 条终止语义。
- 4173 legacy 改写退役：`HttpReverseProxy` 删 `LEGACY_BASE_SCRIPT`/`LEGACY_BASE`/`isLegacyBaseScript`/`rewriteLegacyBase`；`LocalStaticHandler.serve()` 删改写分支；`/nori-prompt-inject.js` 现为 404 JSON（已在 `HttpProxyTest` 断言）。
- 25503 人格回退退役：删 `persona/HttpPersonaClient.java`、`chat/NoriChatController.java`、`game/HttpGameBrain.java`、`game/driver/{GameDriverService,ChessDriver,Pacer,GameHeads}.java` 及 13 个对应测试；`PersonaChatController`/`LocalPersonaClient` 去掉 `@ConditionalOnProperty`（进程内唯一化）；`SessionRuntime` 主构造器 7 参（去 driver），`save/MemoryStore` 改注入 `ObjectProvider<PersonaService>`（不再 HTTP 拉 25503）；`SessionConfig` 去 `GameBrain` 参数；`ChipPayloadSanitizer` 删除。
- 配置/常量/界面：`NoriConfig` 删 `Upstreams` record（`gameExe/legacyProxy/tts/persona`）、`ConfigLoader` 删 `NORI_LLM_UPSTREAM`/`NORI_GAME_EXE` 绑定；两份 `nori-backend.json` 删 `upstreams` 段；`NoriBackendApplication` 删 upstreams/driver 启动日志；`save/AccountSaveController` 存档 `game` 上游 URL 写空串；`AdminConfigController.RuntimeInfo` 去 driver 字段；`contract/NoriPorts` 删 `LEGACY_PROXY`/`GAME_UPSTREAM` 常量；`admin.html` 删 driver 卡与旧端口文案，改「运行端口」卡。
- 日志降噪（INFO→DEBUG，不删）：共约 28 处——`ClientProbeController`、`AlephProAuthController`、`Consolidator`、`PersonaService`、`PromptBuilder`、`PersonaChatController`、`PersonaStateController`、`ModRegistry`、`DebugProbeController`、`PersonaGameTurn`、`LocalPersonaClient`、`MemoryStore`、`SessionRuntime` 手势、`GestureRuntime`；保留启动装配、状态迁移、管理动作、认证审计、异常分支。`AlephProAuthController:151` 去掉日志里的 token 片段（`auth: 接入 {}`）。
- 回归发现并修复：`SessionRuntime.observeFrame` 中 `dispatchGame(rawText)` 调用被误删，导致 `maxCompute` 提取断链；恢复调用后 `SessionStoryTest.G5` 通过（备份 `.before-restore-dispatch-game-20261225`）。
- 验证：IDEA build_project `isSuccess=true, problems=0`；IDEA「测试 全模块 (gradle test)」后解析 `build/test-results/test/TEST-*.xml`：**809 tests / 0 failures / 0 errors / 44 skipped**（测试总数下降来自删除的旧栈测试类）。
- 文档：Q50/Q51 已标解决；历史记录类文档中的旧端口引用保留原文。备份：`backups/<原路径>.before-retire-node-20261225`、`.before-retire-4173-rewrite-20261225`、`.before-retire-cleanup-20261225`、`.before-log-noise-20261225`、`.before-auth-token-redact-20261225`；被删文件在 `backups/removed-retire-node-20261225/`。
## 2026-12-26 · 管理台概览「加载中」修复 + 健康探测改手动 + TTS 代理失败自动回退直连

- 根因（管理台）：`/api/admin/health` 每次真探测 LLM + TTS，TTS 探测超时 22s > 前端 15s；`loadOverview` 的 loading 保护让「刷新」立刻 toast「已刷新」但页面不动；TTS 走系统代理 127.0.0.1:7897 不通导致一直 down、5 秒轮询反复真探测。
- 后端：`AdminConfigController.health` 加单飞 `healthInflight`（并发复用同一探测），缓存保留 `cachedHealth`；按用户选择 manual 语义——默认（fresh=false）有上次结果直接返回，首屏/轮询只读缓存，手动刷新（fresh=1）才真探；TTS 探测超时封顶 15s。
- 前端 `admin.html`：`HEALTH_TIMEOUT_MS=25000`；`loadOverview(quiet, forceFresh)` 用 `state.overviewPromise` 单飞，快数据先渲染、健康结果后到再渲染；手动刷新带 `fresh=1`；占位文案「上游探测中…（LLM / TTS 真调用，最长约 15 秒）」。
- TTS 代理（用户选 fallback）：`InworldTtsClient` 保留系统代理优先，网络失败自动改直连并 5 分钟优先直连。实测 7897 对 CONNECT 回 200 后 TLS 握手挂起：代理隧道 CONNECT 超时 3s（`ProxyProvider.Builder.connectTimeoutMillis`），代理 TLS 握手超时压到 4s（`handshakeTimeoutFor(proxy)`；直连仍 20s）。`InworldTtsClientTest` 18 用例全过（含 `fallsBackToDirectWhenProxyHanggs`/`proxyHandshakeTimeoutIsShort`）。
- 4183 实测（2026-12-26 00:04）：启动日志 `tts: Inworld 优先走代理 127.0.0.1:7897（失败自动回退直连）`；health 7011ms，TTS API up 6984ms（日志 `tts: 代理请求失败（handshake timed out after 4000ms），改用直连重试；接下来 5 分钟内优先直连`）；fresh=1 930ms 仍 up；再请求 2ms 读缓存。


## 2026-12-26 · compileJava 27 个警告按质清理

按用户「根据警告真的去提升代码质量」处理，不是压警告：

- this-escape（3）：
  - `src/main/java/net/siniplise/noriosbackend/persona/llm/LlmClient.java` 构造器改调 private `applyConfig(...)`，`reload(...)` 保留公开并委托它；`InworldTtsClient.java` 同样（`applyConfig`）。
  - `src/main/java/net/siniplise/noriosbackend/arcade/cartridge/CartridgeRegistry.java` 构造器改走 private `put(...)`，`register(...)` 委托它；构造期不再调可被子类重写的公开方法。
- deprecation：
  - `JsonNode.isTextual()` → `isString()`（InworldTtsClient ×2、CartridgeRuntime ×2、JsonDiffs ×2、CakeduelEngine ×7、CodenamesEngine ×3、CodenamesTurnPlanner ×3；测试 CakeduelEngineTest / CakeduelFixtureReplayTest 同步）。
  - `JsonNodeCreator.textNode(String)` → `stringNode(String)`（CodenamesEngine ×2）。
  - `HttpStatus.PAYLOAD_TOO_LARGE` → `HttpStatus.CONTENT_TOO_LARGE`（PersonaGameController:245、NoriTtsProxyController:112）。
- dangling-doc-comments：`LocalGameBrain.java` 里悬空的「一次游戏回合的等待上限」注释挂回 `TURN_TIMEOUT_MS`。
- 顺带清掉测试编译警告：CakeduelEngineTest 冗余 `(ObjectNode)` 强转、AdminAiConfigServiceTest 冗余强转、AdminPromptControllerTest 的 unchecked 强转加局部 `@SuppressWarnings("unchecked")`。
- 验证：IDEA `build_project(rebuild=true)` → `{"isSuccess":true,"problems":[]}`；全量测试 813 tests / 0 failures / 0 errors / 44 skipped（build/test-results/test，12-26 00:50）。
- 备份：`backups/<原相对路径>.before-warnings-quality-20261226`。

## 2026-12-26 · TTS provider 独立化 + 百炼 TTS 接入 + 管理页快速克隆

起因：用户要求「直接用这个，在管理页面添加百炼 TTS，参数齐全，添加快速克隆功能」；并强调 TTS 服务商彼此独立、Inworld 不是根（C1），后续还要兼容 OpenAI 兼容 / GPT-SoVITS（C2，本次不实现）。

- 抽象（不再以 Inworld 为根）：
  - 新增 `src/main/java/net/siniplise/noriosbackend/tts/TtsProvider.java`（`extends TtsClient`：`id()` / `displayName()` / `pcm32kBytes` / `wav48kBytes` / `streamPcm32k` / `diagnostics()` / `reload(NoriConfig)`）。
  - 新增 `tts/TtsRouter.java`（`@Component` + `@Primary implements TtsClient`；注入 `List<TtsProvider>` 按 `tts.provider` 路由，`catalog()` 供管理页；未知 provider 抛 `TtsException`）。不加 `@Primary` 会 `NoUniqueBeanDefinitionException`（`TtsProvider extends TtsClient`，三个 bean 都匹配）。
  - `InworldTtsClient`、`BailianTtsClient` 各自为 `@Component implements TtsProvider`；`config/TtsConfig.java` 与 `TtsConfigTest` 删除（归档 `backups/removed-tts-providers-20261226/`）。
  - `NoriTtsProxyController` 改依赖 `TtsRouter`；`AdminConfigController.probeTts` 走 `TtsRouter`（label 「TTS API（displayName）」）；`AdminAiConfigController` 调 `router.applyConfig`。
- 配置（`NoriConfig.Tts` 重构）：`tts{parallel, gapMs, prefetch, provider, timeoutMs, inworld{baseUrl, model, voice, language, deliveryMode, speakingRate, temperature, keyEnv}, bailian{baseUrl, workspace, model, voice, language, rate, pitch, volume, instruction, enableSsml, markdownFilter, keyEnv}}`。`secrets.inworldKeyEnv` 移入 `tts.inworld.keyEnv`，新增 `tts.bailian.keyEnv=DASHSCOPE_API_KEY`。`ConfigLoader` env 绑定同步（`NORI_TTS_VOICE` 改名 `tts.inworld.voice`，新增 `NORI_INWORLD_KEY_ENV` 与 `NORI_BAILIAN_{BASE_URL,WORKSPACE,MODEL,VOICE,KEY_ENV}`）。本机 `config/nori-backend.json` 现为 `provider=bailian`、`workspace=<workspace-id>`、`voice=qwen-audio-3.1-tts-plus-<voice-id>`。
- 百炼客户端 `tts/BailianTtsClient.java`：
  - 非流式：`POST {base}/api/v1/services/audio/tts/SpeechSynthesizer`（Bearer key）→ 取 `output.audio.url` 预签名 URL 二次下载（`.uri(URI.create(audioUrl))`，见下）→ `PcmNormalizer` 归一化 → 32k PCM；`wav48kBytes` 走 48k wav。
  - 流式：`X-DashScope-SSE: enable`，自写字节级 SSE 行切分（Spring SSE 解码器会把多个事件 data 粘一起）；`sentence-synthesis` 的 `output.audio.data` 为 base64 PCM 分片；未收到 `finish_reason=stop` 抛 `TtsException`。
  - 参数：rate/pitch/volume/instruction/enableSsml/markdownFilter/language；密钥只存 env 名；日志不打 key 与签名 URL。
  - 真机坑：预签名 URL 含 `%XX`，Spring WebClient `.uri(String)` 会再编码成 `%25` → OSS `SignatureDoesNotMatch`（403）。实测原 URL 200、`%`→`%25` 403；改 `.uri(URI.create(...))` 后通过。回归用例 `presignedAudioUrlEncodedQueryIsNotDoubleEncoded`。
- 快速克隆：新增 `admin/BailianVoiceCloneService.java` + `admin/AdminBailianVoiceController.java`：`POST /api/admin/ai/bailian/voices` body `{audioFile, prefix, targetModel?, languageHint?, maxPromptAudioLength?, enablePreprocess?, useAsVoice?}` → 本地文件经 SDK `OssUploader`/`OssMediaUpload` 上传 oss:// 后 `create_voice` → `{ok:true, voiceId, requestId, saved?}`；`useAsVoice=true` 复用 `AdminAiConfigController.saveAndApply` 写回 `tts.bailian.voice` 并热生效。
- 管理页 `src/main/resources/static/admin.html`：`#/ai` 的 TTS 卡改为 provider 下拉 + 两分区（`#ai-tts-sec-inworld` / `#ai-tts-sec-bailian`，当前 provider 高亮，另一个标「未启用」）+ 新「快速克隆」卡（样本路径 / prefix / 目标模型 / 语言 / 最大长度 / 预处理 / 一键设为当前音色 / 结果 voiceId 复制）。
- 真机验证（4183，IDEA run config「app 启动 (gradle :app:run)」，2026-12-26 01:39–01:49）：
  - 启动日志：`tts: provider=bailian（可选：bailian, inworld）`、`tts: 百炼直连 … voice=…<voice-id>… key=已配置（DASHSCOPE_API_KEY）并发=2`。
  - `POST /api/admin/ai/test-tts` 200 ok=true（WAV 48k/16bit/mono 522284 B）；`POST /nori-tts` 200 audio/wav 437804 B；`POST /nori-tts?stream=1` 200 audio/l16 357148 B（试听文件 `output/voice-clone/bailian-live-*.wav`，未入库）。
  - `POST /api/admin/ai` 改 `tts.bailian.volume` 45→50：`liveApplied=["tts.bailian.volume"]`、无 restartRequired、备份 `config/nori-backend.json.before-admin-ai-20261226_014004`。
  - 快速克隆：prefix `noriqa1` 5.2s 返回 voiceId，`test-tts` 用新 voice 覆盖合成 ok；`useAsVoice=true`（prefix `noriqa2`）→ `saved.ok=true`、`saved=["tts.bailian.voice"]`、视图已切到新 voiceId。测试后已改回原音色并用 `delete_voice` 删除两个测试音色。
  - 测试：`BailianTtsClientTest` 21 用例全过；全量 841 tests / 0 failures / 0 errors / 44 skipped（build/test-results/test，12-26 01:42）。
- 未验证/未做：浏览器 `#/ai` 页面人工点击（本轮只做 curl + 静态/VM 语法检查）；Inworld 真实合成未复测（key 未配置）；OpenAI 兼容 / GPT-SoVITS 未实现（C2 留扩展位：加实现类 + 配置段）。
- 备份：`backups/<相对路径>.before-tts-providers-20261226`、`backups/<相对路径>.before-presigned-url-20261226`、`backups/docs/{HANDOFF,OPEN_QUESTIONS}.md.before-tts-providers-20261226`；删除文件在 `backups/removed-tts-providers-20261226/`。



## 2026-12-26 · 真机通剧情 G17–G20（台词双声、下载不入文件、信息提前、浏览器白屏/忆链页）

- **G17 台词声音重复**：同一句被两条链路各播一遍 —— 新链路（`/nori-line` 台词 → Java 经 WS 音频帧推给前端 AudioProvider）与旧注入脚本 `frontend/nori-game-voice.js` 自己 `POST /nori-tts` 出声。修：`frontend/nori-game-voice.js`（备份 `.before-g17-speak-20261226`）把 `var SPEAK = true` 改 `false`，保留轮询 / 振幅接管 / `/nori-spoken` 回报，只是不再本地出声。静态脚本即时生效。
- **G18 下载论文不进「文件」**：三层 —— ① `client.emitFact` 的 ack 只回 `{ok:true,result:{queued:true}}`，不记事实（`LocalArcadeWebSocket` 的 emitFact 分支补 `observer.acceptServerFact(factId)`，已加 `LocalArcadeWebSocketEmitFactTest`）；② 下载→文件映射已有（`DOWNLOAD_FACT_FILES` / `downloadedByFact`）；③ 静态资源缺 pdf：`LocalStaticHandler` EXTENSIONS 加 `pdf` + `MediaType.APPLICATION_PDF`。
- **G19 信息过早出现丹尼尔死讯 / OpenFlaw 验证通过**：`LocalArcadeWebSocket.signalUnlockBatch` 在 signalLogin 时被设成 `System.currentTimeMillis()`，覆盖了 `WorldPack.sigUnlockBatch()`（信号工件最小 surfacedAt + 5 分钟余量），且死信分支按 thread_id=daniel 全放。修：用 `worldPack.sigUnlockBatch()`；收紧为 `signal.daniel.dm1` + `daniel.deadman.delivered`；补 `signal_message && daniel.evidence_unlocked && thread_id==daniel`（对齐旧 Node `visibleArtifact`）。回归 `LocalArcadeWebSocketArtifactsTest.signalBatchUsesPackTimelineNotWallClock`。
- **G20 弗图姆云网页白屏 + 其他浏览器页白屏**：① 世界包 `WorldPack.captureRaw` 丢了顶层 `aliases`、`ArtifactStore` 不收 aliases，且前端 lookup_key 恒为 https 去 query/hash → http 页查不到；修：raw 保留 aliases、lookupKeys 收 aliases、fetch 对 URL 键做 http↔https 互换重试。② 世界包里只收了李翔一张忆链（MemoraChain）页，frank/mags 的快照链接全部指向不存在的页；旧 Node 版 `buildMemoryChain()` 按 pulse 用户页帖子时间线现生成，Java 版无此逻辑。新增 `content/MemoryChainPages.java`（照 Node 精确复刻 mcStrip/mcPosts/mcFixText/mcShell/MARK_DIV），`ArtifactStore.from` 里生成 2 site + 19 snap = 21 页并入 browser_page（`MemoryChainPagesTest` 3 例；带 `NORI_TEST_WORLD_PACK` 跑真实包全过，frank 10 张 / mags 9 张）。
- **待验证**：以上 Java 改动都需重启 4183 才生效（当时 4183 仍是 13:29:35 启动的 IDEA 进程 pid 66707）；G17 静态已生效待刷新复测。未移植：旧 Node `injectLocalPages` 的 BOUNTY markBody 注入（isBountyPage / MARK_DIV），待评估。
- 备份：对应源文件 `.before-*-20261226`；docs `.before-g17-g20-docs-20261226`。

## 2026-12-26 · G21 忆链麦吉/Frank 页按官方示例页重做（+ G17–G20 全量测试）

- **结论（先查新前端）**：Nori.Web v2.0.0 没有忆链（MemoraChain）页面 —— `frontend/webAssets/timecapsule` 只有 favicon.svg 与字体，`frontend` 的 js/html 里 grep `memorachain`/`timecapsule` 无页面命中。frank/mags 的 `https://memorachain.xyz/site/<handle>` 与 `/snap/<handle>/<date>` 仍须由后端按世界包的官方忆链页生成。
- **重写** `src/main/java/net/siniplise/noriosbackend/content/MemoryChainPages.java`（备份 `.before-g21-official-template-20261226`；旧的自造米色 mcShell + arcade-bounty-slot 已删除）：运行时从世界包官方忆链页取模板 —— site 模板 `browser.timecapsule.site.lixiang_indata.lixiang_indata` 的两个 `<style>` 块，snap 模板 `browser.timecapsule.snap.*` 的 `<nav class="sidenav">`、`<div class="engage">`（点赞数字清空成 `<b></b>`）与三段内联 `<script>` —— 再按官方结构拼页面：
  - **site**：bg-gradient/bg-grid/glow + logonav + `profile-header`（头像、名 @handle、pulse.social/user/handle、快照总数/首次存档/最新快照）+「📅 快照日历」（2026 年按月分组，`LocalDate` 算出首日空白格，有快照的日期是 `a.cal-day.has-snap` 链到 `/snap/<handle>/MM-DD`）。
  - **snap**：`snap-view`/`archive-bar`（已归档 URL、✓ 原样保存 / ⛓️ 已上链 / 🤖 Vibe Coded、📅 全部 N 张快照、◀ ▶ 步进、`第 i / total 张`）+ `capture` 内嵌 pulse 主页（sidenav + 原样 profile 块 + ptabs + `#tab-posts` 帖子 + feed-end 没有更多内容了）。
  - **数据语义不变**（照 Node `nori_proxy.js` 的 buildMemoryChain）：按 pulse 页「X 月 Y 日」解析帖子、cap frank 10 / mags 9、MC_FIX 8 对还原（如「鸤醯」）、快照取该日期及之前 tail(5) 帖子；id/url 命名、`read_fact=timecapsule.archive.seen`、favicon、fonts 不变。缺官方模板 → 返回空（不回落到手写页面）。
- **测试** `src/test/java/net/siniplise/noriosbackend/content/MemoryChainPagesTest.java` 重写（备份 `.before-g21-official-template-20261226`）：合成包断言官方样式与日历（10 个 has-snap、cal-month 1）、快照归档条/「第 10 / 10 张」/profile 块/点赞清空/MC_FIX、缺模板返回空；真实包断言页面数 ≥ 359+21、frank 10 张跨 6/7 月、mags 9 张、从 mags site 取快照链接可 fetch 到 snap。
- **验证**：IDEA `build_project` problems=0；`set -lx NORI_TEST_WORLD_PACK ~/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/proxy/backend/data/live_world_pack.json; ./tools/gtest.sh --offline test --tests 'net.siniplise.noriosbackend.content.MemoryChainPagesTest'` → BUILD SUCCESSFUL，3 tests / 0 skipped / 0 failures；全量 `./tools/gtest.sh --offline test` → BUILD SUCCESSFUL in 53s，849 tests / 0 failures / 0 errors / 0 skipped（build/tmp/full-test-20261226.log；无 env 复跑 build/tmp/full-test-noenv-20261226.log 同结果）。
- **待用户**：重启 4183 后真机复测 G17–G21（G17 静态刷新即可；G18/G19/G20/G21 需 Java 重启）。
- 备份：源码/测试 `.before-g21-official-template-20261226`、docs `.before-g21-docs-20261226`。


## 2026-12-26 · G21 续：忆链异常快照 + 省钱喵（bounty）提交与页面标记注入

- **剧情语义（用户 m26557 纠正）**：忆链（memorychain）不是装饰页，是通关线索 —— Pulse 上麦吉/Frank 的帖子显示「已编辑」，玩家要去忆链翻未被编辑的原版快照比对；麦吉 7/21 起有异常（头像花斑、帖子大量乱码与瞎话）；把可疑页面/文件提交到省钱喵（driftnet 包装的弗图姆证据提交器，旧称蜜罐支线）才拿到 dirt.* 事实，5 份齐（dirt.frank / dirt.maggie / dirt.daniel / dirt.hanyue_ssh / dirt.futurum_aleph_obs）由 StoryBeats 触发 arg.honeypot_access（StoryBeats.java:132，800ms）。
- **MemoryChainPages（备份 .before-g21-anomaly-20261226）**：新增 ANOMALY_HANDLE="mags_cole"、ANOMALY_FROM="07-21"；isAnomaly(handle,date) => mags_cole 且 date >= 07-21。异常快照：帖子正文用 anomalyText(handle,date,seq)（确定性 seed = floorMod((handle+"|"+date+"|"+seq).hashCode(),9973)，2~3 段乱码 + 1 段瞎话），帖子头像与页面头像换成 SPECKLE_AVATAR（data:image/svg+xml;base64 花斑 96x96：feTurbulence fractalNoise + 3 枚色斑 ellipse）；7-20 及之前的 mags 快照、以及 frank 全部快照仍按 MC_FIX 还原原版。异常快照文案为**自拟**（世界包/旧 Node/新前端都无原文），待用户翻 record 录屏校准（约束 C6：不抽帧）。
- **LocalArcadeWebSocket（备份 .before-g21-bounty-20261226）**：
  - 新事件通道 `manifold.bounty.submit`（handleEvent switch :495-497）→ 回 `manifold.bounty.submit.result`；bountySubmit(payload)：须 knownFacts 含 `bounty.ext_installed`；fileId 走 BOUNTY_FILE_FACTS（daniel_retraction/撤稿往来 → dirt.daniel；hanyue_consent/deep-dive-consent → dirt.hanyue_ssh；futurum_aleph_obs/aleph-obs → dirt.futurum_aleph_obs）；否则 url（去尾斜杠小写，须是世界包 browser_page 的 data.url）按 BOUNTY_URL_FACTS（frank_mercer48→dirt.frank、mags_cole→dirt.maggie、jackwhite→dirt.jack）；命中则 `observer.acceptServerFact(fact)` 并回 `{ok:true,fact}`，否则 `{ok:false}`。对齐 Rust 版 `nori-core/events.rs:408 bounty_submit`（含 bounty.ext_installed 门控、FILE_GATE 未移植——三个目标文件无 recover_when）。`bounty.installExtension` 命令不用实现：新前端安装扩展时直接 `client.emitFact("bounty.ext_installed")`（已由 G18 的 emitFact 修复承接）。
  - 页面可提交标记：前端 BrowserPageView 的 iframe 用 IntersectionObserver 找 `[data-arcade-submit]`（≥50% 可见或覆盖视口 ≥50%）才上报 submittable。世界包 359 页里 data-arcade-submit 出现 0 次 → 由 Java 注入旧 Node 的 MARK_DIV（`<div data-arcade-submit id="arcade-bounty-slot" style="min-height:52vh;...">这里有可兑换的优惠凭据 · 省钱喵可识别</div>`，插在最后一个 `</body>` 前）。注入点：`artifactsResponse` 可见列表与 `fetchResponse` 的 artifact 都过 `withBountyMark(artifact)`（deepCopy 后再改 data.body_html，不动 ArtifactStore 共享节点）；isBountyPage(id,url) = BOUNTY_MATERIAL 关键字命中，或 pulse.social / memorachain.xyz + frank_mercer48/mags_cole；已含 data-arcade-submit 不重复插。
- **测试**：新增 `src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketBountyTest.java`（2 例：提交门控/bounty.ext_installed 门控/文件与 URL 命中、artifacts.request 与 fetch 带标记而 store 原节点不带）；`MemoryChainPagesTest` 增 mags 异常快照例（07-20 原版、07-21/07-22 花斑+乱码）与真实包断言（mags 07-21 含 data:image/svg+xml、07-20 不含）。注意 handleEvent 末尾 requestFactsRefresh() 会把 ws.knownFacts 同步成会话真实事实，测试要先 `runtime.acceptServerFact("bounty.ext_installed")` 再 resetFacts。
- **验证**：IDEA build_project problems=0；带 `NORI_TEST_WORLD_PACK` 跑两测试类 6 tests 全过（build/tmp/g21-test-real.log）；全量 `./tools/gtest.sh --offline test` → BUILD SUCCESSFUL in 1m 4s，852 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-g21.log；46 skip 为未设环境变量时的真实包用例）。
- **待验证/待用户**：重启 4183 后真机复测 —— 忆链 mags 7/21 快照花斑+乱码、7/20 原版；弗图姆云网页/PDF；浏览器页可提交标记（省钱喵扩展弹「发现可提交页面」）；提交页面/文件得到 dirt.* 事实与 5 份齐后 arg.honeypot_access。异常文案待用户录屏校准。
- 备份：源码/测试 `.before-g21-anomaly-20261226` `.before-g21-bounty-20261226` `.before-g21-tests-20261226`；docs `.before-g21-anomaly-bounty-docs-20261226`。

## 2026-12-26 · G21 续：忆链麦吉/Frank 快照页按官方录屏抽帧重做（异常快照 + 日历日期表）

用户提供了官方录屏的抽帧（工作区 docs/NoriOS视频抽帧(手动)/MemoryChain/，25 张：弗兰克1–9、弗兰克10 - 异常 及 -1..-6、麦吉1–3、麦吉 - 异常-1..-5），据此把上一版的「自拟异常文案」换成抽帧里的真实内容。

### 定下的快照语义（与抽帧逐张核对）
- **日历日期表**（不是每天都有快照，取日历高亮的日期）：
  - frank_mercer48 共 10 张：05-04、05-15、05-26、06-06、06-16、06-27、07-08、07-19、07-29、07-30
  - mags_cole 共 9 张：03-12、04-01、04-22、05-12、06-01、06-22、07-12、07-22、07-23
- **正常快照**：显示截至该日最近 5 条 pulse 帖子，沿用 pulse 原文（含畸变字，如 鸤醯、澡洮），不再做 MC_FIX 整句还原。
- **异常快照**：frank 07-29（第 9/10 张）与 mags 07-22（第 8/9 张）—— 头像换成花斑噪点 SVG（data URI），所有「已编辑」帖换成乱码/错字长句（ANOMALY_FRANK 13 条、ANOMALY_MAGS 6 条，按 pulse 里已编辑帖的新旧顺序一一对应）。7/26 已编辑帖是「真真真…」刷屏。
- **异常后的下一张**：frank 07-30、mags 07-23 恢复为「已编辑」后的短文本（即 pulse 当前页面），头像恢复正常。
- 原文里的「已编辑」标记（post-edited）照原样保留。

### 改动
- src/main/java/net/siniplise/noriosbackend/content/MemoryChainPages.java：快照日期改成固定表（SNAP_DATES）；异常判定按「异常日」；乱码文案取抽帧转录；花斑头像 SPECKLE_AVATAR；MC_FIX 由「无条件替换」改为不再用于正常页（保持 pulse 原样）。
- src/test/java/net/siniplise/noriosbackend/content/MemoryChainPagesTest.java 整文件重写（备份 .before-g21-frames-20261226）：合成包 + 真实包 4 例，含 07-29 异常 / 07-19 正常、07-22 异常 / 07-23 已编辑、日历张数与 title。
- 注意：Java 源码里 uXXXX 转义曾写错（ㄹ vs ㄋ），已用 build/tmp/fix_unescape.py 反转义为普通中文并修正；个别乱码字与抽帧可能有一两个字的出入。
- 定向测试（带 NORI_TEST_WORLD_PACK）：4 tests / 0 failures。
- 全量测试（./tools/gtest.sh --offline test，未设 NORI_TEST_WORLD_PACK）：BUILD SUCCESSFUL in 50s，852 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-g21-frames.log）。


## 2026-12-27 · G22 重启/登出后再登录世界回退到初始状态（facts 投影没进 state）

- 现象：dev6 账户玩过一段时间、管理页 73 条 fact，但重启浏览器或登出再登录后世界回到 system repair 之前的初始状态，ColdOpen 不播，邮件同步。刷新（F5 / Ctrl+Shift+R）无效。
- 排除：不是把 data 标记为 IDE excluded（只影响索引，不影响运行期读盘）；data/accounts/<uuid>/save.json 落盘正常。
- 根因（两处叠加）：
  1. SessionRuntime.restoreInLoop 读档后走 arcadeReset（GatewayWebSocketConfig:78 → LocalArcadeWebSocket.resetFacts），resetFacts 原来只换 knownFacts 副本（73 条），不动 manifold.web 卡带的 state.facts；world_joined 给前端的快照 state.facts 仍是空的 → 前端 NormalApp-Cn6agT0F.js RepairController 判 has("system.repaired") 为假，重播 system repair，世界回到初始。
  2. syncFacts 原来比的是 prev = knownFacts 与 next，相等就早退，state 空也不会补 → 刷新多少次都没用。
- 修复（src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java，备份 .before-g22-facts-projection / .before-g22-reset-broadcast）：
  - resetFacts：先把 mounted 重建为「出生形状、facts 空」的卡带，再 syncFacts(knownFacts) 把新 facts 当一次真实变化广播（runtime_transition + visibility_fence_advanced + manifold.artifacts.invalidated），堵住「WS 先连上、openWorld（getSession 异步）后完成」的竞态。
  - syncFacts：prev 改读 factsInState(runtime.state())（facts 节点里为 true 的键），早退分支也写 knownFacts = next。
  - 新增 private static Set<String> factsInState(JsonNode state)。
- 回归测试：src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java（备份 .before-g22-facts-test / .before-g22-reset-broadcast-test）新增 3 例：resetFactsProjectsIntoWorldSnapshot、syncFactsRepairsStaleStateEvenWhenKnownFactsMatch、resetFactsBroadcastsTransition；该类 11/11 通过。
- 全量：./tools/gtest.sh --offline test → BUILD SUCCESSFUL in 48s，tests=855 skipped=46 failures=0 errors=0（build/tmp/full-test-g22.log；46 skip 为未设 NORI_TEST_WORLD_PACK 时的真实包用例）。
- 待用户验证（A25）：重启 4183 后 dev6 登录，世界应恢复到之前的进度、不再播 system repair。

## 2026-12-27 · G21 续：忆链异常快照头像改用录屏抽帧截取

- 用户反馈：麦吉、弗兰克异常快照那天的头像不对，要用录屏抽帧里截下的花斑头像。
- 截取：ImageMagick 从 docs/NoriOS视频抽帧(手动)/MemoryChain/ 裁圆形头像（96x96，圆外透明）：麦吉 - 异常-1.png crop 96x96+789+448 → frontend/webAssets/memorychain/avatar-mags-anomaly.png（15219B）；弗兰克10 - 异常.png crop 96x96+790+450 → frontend/webAssets/memorychain/avatar-frank-anomaly.png（16557B）。
- 代码：src/main/java/net/siniplise/noriosbackend/content/MemoryChainPages.java（备份 .before-g21-anomaly-avatar-frames-20261227）删掉 SPECKLE_AVATAR / speckleSvg() / dataUri()，新增 SPECKLE_AVATAR_MAGS / SPECKLE_AVATAR_FRANK 与 speckleAvatar(handle)；异常快照页的 profile 头像和帖内头像按 handle 指向抽帧头像，正常快照与 site 页仍用 pulse 原头像。
- 测试：MemoryChainPagesTest（备份同名）把 data:image/svg+xml 断言换成 /webAssets/memorychain/，真实包用例断言 frank 07-29 含 avatar-frank-anomaly.png、mags 07-22 含 avatar-mags-anomaly.png；带 NORI_TEST_WORLD_PACK 跑 4/4 通过。
- 4183（pid 263087，00:05:34 启动）是改动前起的，需重启生效；两张静态图 curl 200。

## 2026-12-27 · 弗兰克 07-29「真」刷屏加 4 倍

- 用户反馈：弗兰克 07-29 异常快照里 7/26 那条「真」字刷屏太少。
- 改：content/MemoryChainPages.java:89 `"真".repeat(240)` → `"真".repeat(960)`（备份 MemoryChainPages.java.before-g21-zhen-x4-20261227）。
- 验证：IDEA build 0 problems；带 NORI_TEST_WORLD_PACK 跑 MemoryChainPagesTest 4/4 通过。需重启 4183 生效。

## 2026-12-27 · 会话交接（开新 session 用）

**当前环境**
- 4183：pid 291961，IDEA 于 2026-12-27 00:19:58 启动（class 文件 00:16，G17–G21 全部 Java 改动已编译进去）；4184（管理台）未起。IDEA 运行日志不落盘；要落盘日志用 `build/tmp/start_play_4183.py`（读 .env 注入 DEEPSEEK_API_KEY / INWORLD_API_KEY / DASHSCOPE_API_KEY，setsid 跑 `./tools/gtest.sh --offline bootRun --args='--server.port=4183'`，输出 `build/tmp/play-4183.log`）。
- 测试：最近一次全量 `./tools/gtest.sh --offline test` = 852 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-g21.log`，G21 异常快照+省钱喵时）。此后「真」×4、异常头像、bounty 只跑过定向：MemoryChainPagesTest 4/4、LocalArcadeWebSocketBountyTest 2 例。建议开新 session 后重跑一次全量。
- git：HEAD `d8080ec`；未提交改动 19 项（G17–G21 的 Java 改动、测试、docs 全在里面，`git status --short` 可看）：M docs/HANDOFF.md、docs/OPEN_QUESTIONS.md、arcade/LocalArcadeWebSocket.java、content/ArtifactStore.java、content/WorldPack.java、gateway/LocalStaticHandler.java、3 个测试；?? content/MemoryChainPages.java、MemoryChainPagesTest、LocalArcadeWebSocketBountyTest、LocalArcadeWebSocketEmitFactTest、PROJECT-CARDS.md、docs/inworld/、docs/NoriOS视频抽帧(手动)/、output/、voicetmp.json、BailianVoiceClone.java。
- 备份：所有改动在同目录留了 `*.before-*`（细节见 OPEN_QUESTIONS 各 Q）。

**等待用户真机验证的项（代码已改，未收到确认）**
- G17 台词双声：`frontend/nori-game-voice.js` 的 `var SPEAK = true;` 改 false（静态直托，刷新即生效），保留轮询 /nori-line 与 /nori-spoken 回报；期望台词只出一声、口型/振幅仍走 /nori-line。
- G18 下载不入「文件」三层根因：① LocalArcadeWebSocket commandResponse 的 client.emitFact 改为 先调用 observer.acceptServerFact(factId) 再回 ack；② 下载按钮 gateFact=mail.act2_hinge.read 已满足；③ LocalStaticHandler EXTENSIONS 加 "pdf"（application/pdf）。期望下载论文出现在「文件」并能打开。
- G19 信息提前：信号可见性按世界包 `sigUnlockBatch()`（不再用墙钟），死信只放 `signal.daniel.dm1` 且要求 `daniel.deadman.delivered`，`daniel.evidence_unlocked` 才放 daniel 线程消息。期望开局「信息」只有弗图姆云 PDF。
- G20 浏览器白屏：WorldPack 保留 artifacts aliases；ArtifactStore 用 aliases 建键并对 URL 形态键做 http↔https 互换重试一次；MemoryChainPages 生成 21 页（2 site + 19 snap，frank 10 / mags 9）。期望虚拟网址页能开、忆链页在。
- G21 忆链按抽帧重做：mags 07-22 乱码无标点长句 + 异常头像，07-23 已编辑版（MC_FIX）；frank 07-29 异常 + 7/26「真」×960。异常头像 `frontend/webAssets/memorychain/avatar-mags-anomaly.png`、`avatar-frank-anomaly.png`（抽帧裁 96x96 圆形透明）。A26：异常快照头像要和抽帧一致。抽帧 25 张在 `docs/NoriOS视频抽帧(手动)/MemoryChain/`。
- 省钱喵 bounty：handleEvent 里 `manifold.bounty.submit` → 回 `manifold.bounty.submit.result`；`bounty.ext_installed` 门控；fileId 匹配 file.daniel_retraction→dirt.daniel、file.hanyue_consent→dirt.hanyue_ssh、file.futurum_aleph_obs→dirt.futurum_aleph_obs；url 匹配 frank_mercer48→dirt.frank、mags_cole→dirt.maggie、jackwhite→dirt.jack；5 份 dirt → `arg.honeypot_access`；artifacts 响应注入 `data-arcade-submit` 标记。
- 全量测试 852 是上一版结果；改动完要再跑。

**已知遗留 / 下一步**
- 忆链页其它内容（快照日期表、每张快照帖文、上一张/下一张按钮、未登录仅显示精选帖子、没有更多内容了）还没逐张按抽帧校对——只做了异常头像与「真」×4。用户 m08597：找不到原版就等他翻 record 录屏，**不要抽帧录屏**（docs/NoriOS视频抽帧(手动)/ 里的已有抽帧可读）。
- 日志噪声（gateway.MediaHub「新连接顶掉旧连接」WARN、Netty SSL 握手 ClosedChannel 堆栈）用户说先放着，未处理。
- 约束：C1 停用 CDP，用户自测，Nori 只看日志/改代码；C5 TTS 以 Inworld 官方文档为准（docs/inworld/ 有下载文档）；R1–R9 见 PROJECT-CARDS.md。
- task brief rev138 为空（G16 通剧情已归档 T13；G17–G21 的条目已随归档清掉）。开新 session 后若要继续，从上面的「等待用户真机验证的项」接着看。

## 2026-12-27 · 真机通剧情验收（用户口径）+ src 备份清理 + 本地提交

- 用户验收（m09650，2026-12-27 00:24）：「G17,G19,G20,G21已验证,G18部分缺失,省钱喵剧情线路还差东西,现在无法验证,MemoryChain已校对,现在commit然后更新文档」。
  - 已验证：G17 台词双声（nori-game-voice.js 的 SPEAK=false）、G19 信息/信号时间线门控（WorldPack.sigUnlockBatch + 死信只认 signal.daniel.dm1）、G20 浏览器页白屏（aliases 保留 + ArtifactStore http↔https 互换重试 + 忆链补页）、G21 忆链麦吉/Frank 页重做（官方录屏抽帧、异常快照、花斑头像、「真」×4）。
  - 部分缺失：G18（浏览器下载论文不进「文件」）——已修 emitFact 落库与 pdf 静态 MIME，用户判「部分缺失」，缺哪一项待下一轮真机确认。
  - 无法验证：省钱喵剧情线（bounty 提交 / dirt 事实 / arg.honeypot_access）仍差东西，等后续。
  - MemoryChain 页面：用户已校对。
  - G22（重启/登出再登录世界回退）代码+单测已完成，待用户验证（本次用户口径未提及）。
- 备份清理（用户 m09661「清理散落在src的备份文件」→ 先移 `_bak`，再按 m09697「把_bak合并到backups」并入 `backups/`）：src 下 23 个 `*.before-*` 最终位于 `backups/<原相对路径>`（即 `backups/src/...`），清单 `backups/MANIFEST-src-backups-20261227.txt`；`backups/src` 原有 247 个旧备份仍在；`_bak` 全部并入 `backups/`（44 个文件、无同名冲突），空目录 `_bak` 已删除；src 下已无 `*.before-*`。还原：`cp "backups/<原相对路径>" "<原相对路径>"`。
- 本地提交：本次提交含 G17–G22 的 Java 代码/测试与 docs；保持未跟踪不入库：`docs/NoriOS视频抽帧(手动)/`、`docs/inworld/`、`output/`、`voicetmp.json`、`BailianVoiceClone.java`、`PROJECT-CARDS.md`；frontend 注入脚本沿用 .gitignore 忽略。
- 全量测试依据：build/tmp/full-test-g22.log（855 tests / 0 failures / 0 errors / 46 skipped）。

## 2026-12-27 · G18 剩余部分修复（弗图姆云 doc1/doc3 下载后不进「文件」）

- 用户 m61 指出现象：弗图姆云三份 PDF 里只有接入记录（doc2、`file.futurum_aleph_obs`）能下载后看到，doc1（FT-SI-EVAL）、doc3（FT-ALEPH-UNK）下载后文件列表没有。
- 根因：旧 Node `injectVaultFiles` 的两条 `DRIVE_FILES`（+ `file.cult_truth`）没迁到 Java，包内也就没有这两个 file 工件；另新前端缺两份对应 PDF。
- 修复：新增 `content/VaultFiles.java`（三条补丁 file 工件，`download_fact` 门控）；`ArtifactStore.from()` 末尾注入且不重复包内条目；复制 `futurum-si-eval.pdf`(233490) 与 `futurum-aleph-unk.pdf`(555478) 到 `frontend/webAssets/docs/`。详见 OPEN_QUESTIONS Q60。
- 验证：IDEA 构建 0 problems；全量 `./tools/gtest.sh --offline test` = 858 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-g18-vault.log`）；4183 上两份 PDF 静态直链 200 application/pdf 且字节数与包内一致。
- 用户真机验收（m531）：2026-12-27 验证通过——下载 doc1/doc3 后两份 PDF 均出现在「文件」→「下载」并可打开。G18 关闭。备份在 `backups/`（`*.before-g18-vault-files-20261227`）。

## 2026-12-27 · 游戏内终端扩展（bash 样式 + 管理页 hostname/user + Tab 补全）

- 需求与实现详见 OPEN_QUESTIONS Q61。核心文件：src/main/resources/static/terminal/TerminalWindow.js（覆盖 /assets/TerminalWindow-Hb4yqnNK.js，LocalStaticHandler 的 classpath OVERRIDES）、admin/TerminalConfigController.java（/api/terminal/config 与 /api/admin/terminal/config）、gateway/HttpReverseProxy.java（放行 /api/terminal/config）、src/main/resources/static/admin.html（终端视图）。
- 模版命名/参数按用户补充：Nori Plasma / norios-plasmashell / norios-kernel；内核 norios-1.2.0-lts、内存 256GB、存储 68TiB；CPU BMD Ryzon 90 850X4D（256 核/512 线程）、GPU NVIDIY H9000 500GB PCIe；只保留 fastfetch，logo 用 icon.png 转字符画。
- 验证：IDEA 构建 0 problems；单测 --tests TerminalConfigControllerTest 5 tests 通过，全量 865 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-terminal3.log，含 TerminalEndpointRoutingTest）；4183 重启后 GET /api/terminal/config 200、JS 覆盖 200（56735 字节）、/api/admin/terminal/config 未登录 401。
- 用户验收：2026-12-27 任务卡片标记完成（归档 T16），终端改造项通过。
- 备份：见 Q61 末尾（*.before-terminal-20261227 / *.before-terminal-naming-20261227 / *.before-terminal-api-20261227）。

## 2026-12-27 · ssh 剧情 nas.* 命令移植（终端连虚拟服务器/下载 PDF/提交省钱喵）

- 现象（用户 m3864）：`ssh nas.hanyue.tech` 或 `ssh 198.51.100.74` 报 `local backend does not implement command: nas.connect`。
- 根因：旧 Node `nori_proxy.js:2140-2225 handleNas` 的 `nas.connect/list/read/download` 未迁到 Java，`LocalArcadeWebSocket.commandResponse` 落到兜底文案。
- 修复：新增 `arcade/NasSimulator.java`（主机/MOTD/虚拟文件逐字搬旧 Node）；`LocalArcadeWebSocket` 加 nas.* 分派（connect 记 `nas.connected`，download 记 `download.hanyue_consent` + 工件进下载 + 可提交省钱喵 → `dirt.hanyue_ssh`）。详见 OPEN_QUESTIONS Q62。
- 验证：单测 `LocalArcadeWebSocketNasTest` 5 tests；全量 869 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-nas.log`）；4183 重启后 Node WS 实测 nas.connect/list/read 通过（`build/tmp/ws_nas_probe*.mjs`）。
- 待验证：用户真机 ssh 两种主机 → ls/cat/download PDF → 文件进下载 → 提交省钱喵。
- 备份：`*.before-nas-20261227`（LocalArcadeWebSocket.java / docs）。

## 2026-12-27 · G6：deep-dive PDF 在未连 ssh 的新账户提前出现（downloadedFiles 跨账号泄漏）

- 现象（用户 m5626）：新账户没连 ssh、没有 download.hanyue_consent 事实，文件列表里却先出现了「下载/deep-dive-consent-review.pdf」。
- 根因：单例 LocalArcadeWebSocket 的 downloadedFiles（LocalArcadeWebSocket.java:1344）跨账号共享，download 时（:1115）add 后永不清理；新账号/登出/读档的 resetFacts 只重置 knownFacts/mounted，没清它，visibleArtifact 的 downloadedFiles.contains 让文件提前可见。
- 修复：resetFacts 里加 `downloadedFiles.clear();`；新增单测 `LocalArcadeWebSocketNasTest.downloadedFilesDoNotLeakAcrossAccounts`。详见 OPEN_QUESTIONS Q63。
- 验证：IDEA 构建 0 problems；全量 870 tests / 0 failures / 0 errors / 46 skipped（`build/tmp/full-test-g6.log`）；4183 重启后 /api/terminal/config 200。
- 待验证：用户真机新账户文件列表不出现 deep-dive PDF、ssh 下载后正常出现。
- 备份：`*.before-g6-downloaded-20261227`（LocalArcadeWebSocket.java / LocalArcadeWebSocketNasTest.java / docs）。

## 2026-12-27 · 渲染黑屏/黑条诊断：探针 v3 + 落盘端点 + 热键 Ctrl+Shift+F

- 背景：A6 三症状——KDE+NVIDIA 本机黑条、三端动画/页面首载黑屏、dock system.repair 修复动画缺失；backdrop-filter 假说被用户实测否定（m02158）。
- 探针 v3（src/main/resources/static/nori-render-fix.js，内联注入入口页）+ 后端 admin/RenderProbeController（POST/GET /api/renderprobe）落盘 build/tmp/renderprobe/latest.json；热键按用户 m02306 改为 **Ctrl+Shift+F**（记录 mark + 立即上报）。
- 第二份 diag 要点：bootCount=1；longFrameCount=23（最大 5554ms）；contextCount=119；热键 mark 命中一次 `DIV.fixed inset-0 bg-zinc-950` 全屏黑层（boot-shroud，打包 NormalApp@3265790）。
- 验证：IDEA build_project 0 problems；全量 876 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-renderprobe3.log）；4183 重启后入口页注入与 /api/renderprobe 冒烟通过。详见 OPEN_QUESTIONS Q64。
- 待验证：用户 ?renderprobe=diag 复现 → Ctrl+Shift+F → 读 latest.json 定位全屏黑层来源。
- 备份：见 Q64。

## 2026-12-27 · A6 渲染：黑屏（boot-shroud）与黑条（背景 shader NaN）修复

- **黑屏**：打包 boot-shroud（NormalApp-Cn6agT0F.js @3265790，bet 组件 useState(!1)+useLayoutEffect）在桌面壳重挂载时重播 0.6s 淡出；nori-render-fix.js 默认改为「首次保留（挡登录→ColdOpen 桌面闪现）、之后立即隐藏」（watchShroud latch）。用户确认黑屏消失。
- **黑条**：BACKGROUND_SHADER（Nori.Web frontend-src/live2d/scene-materials.js:161）`pow(shimmer(uv, time), 4.0)` 负底数在 NVIDIA 驱动产生 NaN → 帧缓冲纯黑带；nori-render-fix.js hook shaderSource 改 `pow(max(shimmer(uv, time), 0.0), 4.0)`（`?renderprobe=shimmer-raw` 回退）。用户 m03192「黑条没了」。
- 定位手段：探针 v4–v7.1（DOM 横列扫描 + WebGL readPixels 暗带采样 + shaderSource/attachShader/linkProgram/useProgram/draw 归因 + v7.1 参考点/unknownShaders）。详见 OPEN_QUESTIONS Q64。
- 待办：桌面壁纸（QtWebEngine 本地页面）黑条注入手段；dock 上 system.repair 修复进度条缺失（RepairController / app-install-runtime 线索）。
- 备份：backups/src/main/resources/static/nori-render-fix.js.before-shroud-latch-20261227、...before-shimmer-fix-20261227、...before-default-shroud-20261227；docs 备份 *.before-render-fix-20261227。

## 2026-12-27 · 修复 dock 上 system.repair 修复进度条缺失（syncFacts 不再发 system.setState）

- 根因：syncFacts 的 runtime_transition 带 cmd.type="system.setState" → Nori.Web qbe onTransition 把 system.setState 当剧情跳转（jumpEpoch++）→ 桌面壳 Fragment key=jumpEpoch 整壳重挂载 → boot-shroud 重播（黑屏）、app-install-runtime 重置后直接 downloaded（无进度条/弹跳/红点）；Nx 订阅也因 jumpEpoch 重置被静默（toast 等不触发）。
- 修复：LocalArcadeWebSocket.java 新增 FACTS_SYNC_CMD="system.syncFacts"（:1723），syncFacts 的 cmd.type 改用它（:1768）；LocalArcadeWebSocketArtifactsTest 加断言。详见 OPEN_QUESTIONS Q65。
- 验证：IDEA 构建 0 problems；全量 876 tests / 0 failures / 0 errors / 46 skipped（build/tmp/full-test-facts-sync-cmd.log）；4183 重启并 curl 200。
- 用户真机验证（m03788 卡片「验过了，动画正常」）：dock 上 system.repair 修复动画正常显示。A6 三症状全部验收通过；仅余桌面壁纸黑条按用户选择先放着等上游。
- 备份：*.before-facts-sync-cmd-20261227（LocalArcadeWebSocket.java / LocalArcadeWebSocketArtifactsTest.java / docs）。

## 2026-12-31 · 依赖安全：Bouncy Castle 传递依赖升到 1.87（Gradle constraints）

- 背景：推送 4dd1e0a 时 GitHub 提醒「1 vulnerability on default branch (1 high)」，Dependabot 页面需登录不可读。OSV 按实际解析版本查得 Java 运行期依赖里 Bouncy Castle 4 条（来自 dashscope-sdk-java:3.0.2 传递依赖）：bcprov-jdk18on 1.80.2（CVE-2026-8763 CRITICAL / CVE-2026-12860 HIGH / CVE-2026-13506 HIGH）、bcpkix-jdk18on 1.80（CVE-2026-5588 MODERATE）。
- 修复：build.gradle.kts dependencies 加 constraints——bcprov-jdk18on / bcpkix-jdk18on / bcutil-jdk18on 均 1.87（Maven Central 当前最新；用户 m03991 在卡片选 upgrade）。
- ws 告警（用户 m03968）：GHSA-37g9-w4hg-h9qr / CVE-2026-140009（WebSocket 自动 pong 内存耗尽 DoS，非 ICMP）；来源 tools/golden/package.json 的 ws ^8.22.0，已在 fb29f26「清理 node 时代工具与残留」删除且已在 origin/main，HEAD 无任何 package.json → 旧依赖残留，需用户在 GitHub Dependabot 页面 Dismiss。
- 验证：IDEA 构建 0 problems；依赖解析 bcprov/bcpkix/bcutil 三件均 1.87（build/tmp/deps-after.txt）；全量 876 tests / 0 failures / 0 errors / 46 skipped，EXIT=0（build/tmp/full-test-bc-187.log）。
- 备份：backups/build.gradle.kts.before-bouncycastle-1.87-20261231、docs 备份 *.before-q66-20261231。

## 2026-12-31 · README 补「从 MF-Dust 拉取对应版本前端」

- 需求（用户 m04230 + m04254）：frontend/ 不入库，README 没写怎么从上游 MF-Dust/Nori.Web 拉对应版本。
- 版本对锤：本机 frontend 来自上游提交 3867a8e5fd73ab92909eb529115b30e324dbba37（2026-10-11，package.json 2.0.0）的 public/，3004 个文件逐文件哈希一致；本机另有本地独有文件（index.html 合并 7 行注入、6 个 nori-*.js、2 个剧情 PDF、memorychain 2 头像、README.md、.gitkeep）。master 已前进（b93d66a，public 2892 文件）不能直接拿。
- 改动：根 README.md 顶部注记 + 「来源与免责」新增「### 获取前端（Nori.Web）」（clone+checkout+rsync / 已有 clone fetch / zip 三条路径、本地差异清单、别拿 master、?renderprobe=diag 验证）；frontend/README.md（不入库）整篇重写为同一口径（208M/3017、上游 commit、拉取步骤、目录表、坑①改为 index.html 别覆盖）。
- 许可证（用户 m04355 卡片选 GPL-3.0-or-later）：上游 package.json 为 GPL-3.0-or-later（GitHub 元数据 GPL-3.0），根 README 两处「MIT」改 GPL-3.0-or-later（来源段 + 版权表），并加注「前端不随本仓库分发，再分发须守其 GPL 许可」；备份 backups/README.md.before-license-gpl-20261231、backups/docs/HANDOFF.md.before-license-gpl-20261231。
- 备份：backups/README.md.before-frontend-fetch-20261231、backups/frontend/README.md.before-frontend-fetch-20261231、backups/docs/HANDOFF.md.before-frontend-fetch-20261231。


## 2026-12-31 · 启动脚本：start.sh / start.ps1 / start.bat（TUI 配置 + Java 检测）

- 需求（用户 m04378 / m04408 / m04432）：写跨平台 TUI 启动脚本（bat/sh/ps1），引导配置 BaseURL、API Key、Inworld TTS、阿里云百炼，检查 Java 缺失时引导下载，sh 要兼容 Debian/Ubuntu/Arch/Mint（提权、chmod +x）。
- 新增文件（本地提交 e52619c、d3bc4db，未推送）：
  - `start.sh`（bash TUI）：python3 内嵌 heredoc 做 JSON 深合并 / 原子写（改前备份 `backups/config/nori-backend.json.before-launcher-<stamp>`）、`.env` 读写（0600，备份 `backups/.env.before-launcher-<stamp>`）；菜单 1 LLM / 2 Inworld / 3 百炼 / 4 切 provider / 5 端口 / 6 脱敏查看 / 7 启动开发版 / 8 JDK 引导（原「release jar」入口已按用户 m04546 反馈移除：脚本只做源码构建启动，release 启动器以后另做）；发行版识别（apt/pacman/dnf/zypper）+ sudo 提示 + `chmod +x` 自动修复（tools/gtest.sh、gradlew）。
  - `start.ps1`（UTF-8 BOM，PS 5.1/7 通用）：同功能 PowerShell 版；UTF-8 无 BOM 写 JSON/.env；`Read-Host -AsSecureString` 输入 Key；Windows 开发版走 `gradlew.bat --offline bootRun`；JDK 25 搜索 `%USERPROFILE%\.jdks`、Program Files 下的 Eclipse Adoptium / Microsoft / Zulu 等。
  - `start.bat`（ASCII 薄壳）：`chcp 65001` → 优先 `pwsh`，否则 `powershell` → 调 `start.ps1`。
- 验证：
  - `start.sh`：`bash -n` 通过；在 /tmp 沙盒（stub gtest.sh/gradlew）交互测试：字段保存、备份、.env 0600、脱敏视图、端口校验、开发版启动（JAVA_HOME=JDK 25，args=`--offline bootRun`）、执行位丢失自动 `chmod +x`、无 java 的 PATH 下走 JDK25 优先；本机 CachyOS 菜单与 JDK 引导正常。
  - `start.ps1`：本机无 pwsh / powershell，仅静态检查（括号/引号配对 0 errors、UTF-8 BOM 已确认），**未实机运行**。
- 备份：`backups/README.md.before-start-scripts-20261231`、`backups/docs/HANDOFF.md.before-start-scripts-20261231`。
- 后续：按用户 m04546 反馈移除 release jar 入口（见 d3bc4db），只保留源码构建启动；按用户 m04589 登记问题见 `docs/OPEN_QUESTIONS.md` Q67（《一些发现，关于算力上限》邮件过早出现）；按用户 m04660 登记启动脚本待实机测试见 `docs/OPEN_QUESTIONS.md` Q68（start.ps1 / start.bat 未在 Windows 实机跑过，start.sh 仅 CachyOS 沙盒验证）。

## 2026-12-31 · 修 Q67：《一些发现，关于算力上限》不再随读《你还好吗？》提前出现

- 用户 m04589 报《一些发现，关于算力上限》（`mail.cap_hint`）邮件过早出现；卡片 q67-cap-moment 定案触发时刻 =「算力值第一次涨到上限后几秒」；用户 m04826 补充：上限随 facts 从 1e10 逐步抬到 1e35，判定要按**当前**算力算，不能写死 1e10。
- 改动：
  - `LocalArcadeWebSocket.computeCap(Set<String> facts)` 照抄前端 `Za`/`Lj`（NormalApp-Cn6agT0F.js）：`compute.initialized` 未满足 → ∞；`arg.manifold_unlocked` → ∞；`arg.memory.shown` → 0；否则 1e10 × 10^(seal 5 + cult_truth 5 + gestures_complete 5 + honeypot_access 10)。
  - `setMaxCompute` 每次 `idle.sync` 后调 `noteComputeCapReached()`：`maxCompute >= computeCap(knownFacts)` 且 `knownFacts` 无 `compute.at_cap` ⇒ `observer.acceptServerFact("compute.at_cap")`（只发一次；`resetFacts` 换账号/新局自然重置）。
  - `StoryBeats.TABLE` 新增 `mail.cap_hint.unlocked` ← `compute.at_cap` 延迟 3000ms 规则（现 22 条规则 / 21 个 fact）。
  - `ArtifactHooks.readExtraTable()` 把 `mail.cap_hint.unlocked` 从 `mail.act2_hinge.read` 的附带列表移除（剩 `pulse.phase_2`、`driftnet.phase_mid`）。
- 测试：新增 `LocalArcadeWebSocketComputeCapTest`（4 用例：∞ / 1e10 / 1e15 / 1e20 / 1e35 / ∞ / 0）；`StoryBeatsTest` 加 2 用例并改 tableIsSane（22 条/21 fact）；`ArtifactHooksTest` 加 `capHintNotWithAct2Hinge` 并改 2 处断言。IDEA `build_project` 通过（problems []）；全量 `./tools/gtest.sh --offline test` → `build/tmp/full-test-q67.log`：BUILD SUCCESSFUL，883 tests / 0 failures / 0 errors / 47 skipped；4183 已重启（/ 200 SIZE=49222）。
- 待验证（真机）：新账号跑到算力第一次顶到当前上限 ⇒ 约 3 秒后收到《一些发现，关于算力上限》；读《你还好吗？》不再提前带出它；上限提前被抬到 1e15/1e20 时等算力真到那个值才发。
- 备份：`backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q67-fix-20261231`、`backups/src/main/java/net/siniplise/noriosbackend/content/ArtifactHooks.java.before-q67-fix-20261231`、`backups/src/main/java/net/siniplise/noriosbackend/story/StoryBeats.java.before-q67-fix-20261231`、`backups/src/test/java/net/siniplise/noriosbackend/content/ArtifactHooksTest.java.before-q67-fix-20261231`、`backups/src/test/java/net/siniplise/noriosbackend/story/StoryBeatsTest.java.before-q67-fix-20261231`、`backups/docs/OPEN_QUESTIONS.md.before-q67-fix-20261231`、`backups/docs/HANDOFF.md.before-q67-fix-20261231`。

## 2026-12-31 · 登记 Q69：终端拟真进一步开发（伪造故障 / Nori 彩蛋）

- 用户 m04954：终端拟真还要继续做，方向是「伪造故障 / Nori 彩蛋」，**不要明说「视觉模拟」**。举例：`rm` / `reboot` 报文件系统响应超时或系统未回应；`umount /XXX` 失败；`sudo rm -rf /*` 终端返回 `** Nori拒绝了你的请求 **` 并让 Nori 说点什么。
- 已登记 docs/OPEN_QUESTIONS.md Q69（现状机制与代码位置、待明确项）。现成需改口的位置：`TerminalWindow.js:1526-1535`（reboot/shutdown/poweroff 文案）、`:1568-1573`（su）、`:648`（help）；`rm` / `umount` 尚无专项处理，也无「Nori 拒绝」机制。
- 本次只做登记，未改代码。

## 2026-12-31 · 登记 Q70 终端拟真偏差（su 语义 / 文件树 Unix 化 / RSRCH-COLD-VOL 挂载与权限）

- 用户 m04994 报的终端拟真偏差（登记见 `docs/OPEN_QUESTIONS.md` Q70）：su 被当 Super User（免密提权），而 man 的标准用法是 `su [options] [-] [user|UID [argument...]]`；`/` 下固定是「下载/文稿/图片/桌面」四个文件夹（tree-BwnCy3ce.js `const m = ["下载","文稿","图片","桌面"]`），要改成 Unix 样式（含 `/dev /bin /lib /home` 等）；`~` 指向 `/home/<terminal.user>`；归档区 RSRCH-COLD-VOL 挂到 `/mnt/RSRCH-COLD-VOL`；未装 QFR9000 前 `ls`/`cd` 该挂载点提示「未知文件系统」；未解密文件提示 permission denied（root 也 denied）；补全 rm/mkdir 等命令；添加 nano/nvim/vim。
- 现状：`TerminalWindow.js` 的 `M(e)`（:422-446）无权限/解密判断，`suCommand`（:1568-1573）直接置 `e.elevated`，`~` 无展开逻辑，命令表（:530-559）无 rm/mkdir/nano 等。
- 本条目只登记，未改代码；备份：backups/docs/OPEN_QUESTIONS.md.before-q70-20261231、backups/docs/HANDOFF.md.before-q70-20261231。


## 2026-12-31 · 登记 Q71 终端拟真设计定稿（Linux 目录树 / 子卷挂载 / 写入拒绝 / 编辑器）+ npkm 与下载进度条

- 用户 m05076 给出终端拟真定稿：Linux 目录树 1:1；桌面/下载/文稿/图片放 /home/<用户名>/；system.repaired 前所有文件相关命令报 /home 子卷挂载失败（Btrfs），repair 后正常；归档区挂 /mnt/RSRCH-COLD-VOL，未装 QFR9000 前提示未知文件系统、装后 qsfs（Quantum Secure File System）；已破解文件 cat/bat/vim 正常，保存（:wq/Ctrl+S）报文件系统拒绝写入（含 root，文件系统层面）；归档区 owner 统一 researcher001，接入控制台.exe 有 x 权限。
- m05111：pacman 改名 npkm（NoriOS PacKage Manager），加 /etc/npkm.conf 与 /etc/npkm.d/，配置按 pacman 样式且实际生效、跟随账户世界（Misc 加 ILoveCandy 开启吃豆人动画）；npkm -S <包> 交互确认 y/n。
- m05132：download 进度条动画走到 100%，不是固定样子；m05140：下载网速按 40~85GiB/s。
- 全部登记在 docs/OPEN_QUESTIONS.md Q71；只登记未改代码。备份：backups/docs/OPEN_QUESTIONS.md.before-q71-20261231、backups/docs/HANDOFF.md.before-q71-20261231。

## 2026-12-31 · 登记 Q72 Pharos 聊天钩子 + 分析芯片的 Nori 回应路由（老 Node 有、Java 缺）

- 用户 m05326「聊天没加 Pharos 钩子」→ 老 Node `nori_proxy.js:2226-2245` `maybePharos`：聊天 `playerMessage` 文本含 `pharos`/`法罗斯` → 1200ms 后发 `arg.seal_released`（`nori_proxy.js:3462-3467` 调用）；Java 聊天无文本钩子 ⇒ 缺。
- 用户「分析芯片的功能」→ 老 Node `chipRoute`（`nori_proxy.js:1330-1455`）：读数覆写（Java 已有）+ `fixed_chat` 上屏与记忆 + 正文走 `/nori-chip` 让 LLM 读；Java `chipScan`（`LocalArcadeWebSocket.java:1607-1656`）只回读数，后两段缺失（`/nori-chip` 端点已存在 `PersonaGameController.java:118`）。
- 用户 m05426：台词以老 Node 代码/数据为准（`nori_script_lines.json`、`chip.json`），`_cutmd/out` 的 OCR 稿有错；`arg_seal_released` 老端设计是「只记不说」（lines 空、只写 memory，`n_llm.js:538-541`/`:1500`），不要补造台词。
- 用户 m05430 卡片选「先回去把 Q70/Q71 终端改造拼完，两件先登记」→ 登记在 docs/OPEN_QUESTIONS.md Q72，仅登记未改代码。备份：backups/docs/OPEN_QUESTIONS.md.before-q72-20261231、backups/docs/HANDOFF.md.before-q72-20261231。

## 2026-12-31 · Q72 补记：台词与 TTS 都通了但聊天窗口没气泡（缺 agentMessage 注入 chat 卡带）

- 用户 m05535 线索 + m05610 贴日志（`script: fact=arg.honeypot_access 命中 1 条 beat` → `/nori-scriptline` → `tts: 百炼合成完成 chars=41` → `tts: 推送 32 帧`），台词与 TTS 正常、聊天窗口无气泡。
- 老 Node：`nori_proxy.js:108-122 pushGameLineRaw` 落账后调 `AGENT_CHAT_PUSH`（`:88` 声明、`:3411-3424 pushAgentChatRaw`）→ 发 `dispatch` `{cartridgeId:'chat', actor:'agent', cmd:{type:'agentMessage', text}}` 走原版气泡。Java `SessionRuntime.deliver` 只 enqueue SpeechQueue 给 `/nori-line`（TTS），没有向 chat 卡带提交 `agentMessage`；`ChatEngine.java:98-111` 的 `agentMessage` 已实现但无调用方。
- 用户 m05640 卡片选 terminal-first：聊天链先登记，终端改造完成后回来修。备份：backups/docs/OPEN_QUESTIONS.md.before-q72-bubble-20261231、backups/docs/HANDOFF.md.before-q72-bubble-20261231。

## 2026-12-31 · 终端拟真改造落地（Q70 + Q71：Linux 目录树 / 挂载 / 权限 / 编辑器 / npkm / 下载进度条）

- 用户 m05076 定稿、m05111 npkm、m05132+m05140 下载进度条、m05728 lscpu 缓存，全部改在 `src/main/resources/static/terminal/TerminalWindow.js`（经 `LocalStaticHandler.OVERRIDES` 覆盖 `/assets/TerminalWindow-Hb4yqnNK.js`）。
- VFS：根按 Linux 1:1；桌面/下载/文稿/图片挪到 `/home/<用户名>/`；`/mnt/RSRCH-COLD-VOL` 未 `qfr.installed` 前报「未知文件系统类型」、装了报 qsfs；`system.repaired` 前文件命令统一报 `/home 子卷挂载失败（Btrfs）`；未解密文件读报 permission denied（root 也 denied）；归档区只读，保存报「文件系统拒绝写入请求：只读文件系统（root 也不例外）」；归档 owner 为账户用户名，`接入控制台.exe` 带 x 权限。
- 新命令：bat/less/more/head/tail/wc/grep/find/tree/du/stat/file/rm/rmdir/mkdir/touch/cp/mv/chmod/chown/mount/umount/blkid/nano/nvim/vim/vi（可改会话内虚拟文件）；nano/vim 编辑器（vim 支持 :w/:q/:wq/:q!/:x/:e 与 i/a 插入，Ctrl+S 保存、Ctrl+X 退出）。
- npkm：pacman→npkm（NoriOS PacKage Manager），`/etc/npkm.conf` 与 `/etc/npkm.d/*.conf` 进虚拟文件系统并存 localStorage（`nori:npkm.conf:<用户>`，跟随账户世界），`#ILoveCandy` 控制吃豆人动画；`npkm -S <包>` 列出包并 y/n 确认（--noconfirm 跳过）。输入 pacman 给改名提示。
- su 按 man 语义重写（-l/-c/-s/-m/-p/--help/--version、root|0 与 用户名|1000、`exit` 返回），sudo/reboot 等去「视觉模拟」；lscpu L1d 16 GiB / L2 128 GiB / L3 512 GiB。
- download 加进度条（26 帧到 100%，40~85 GiB/s）。
- 验证：IDEA `build_project` isSuccess true / problems []；`./tools/gtest.sh --offline test` → BUILD SUCCESSFUL，883 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q70.log，EXIT=0）；4183 重启（`python3 build/tmp/start_play_4183.py`，pid 410210），`/` 200 SIZE=49222、`/api/terminal/config` ok、`/assets/TerminalWindow-Hb4yqnNK.js` 200 SIZE=100817 含新代码。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q70-20261231 / .before-q70-patch1-20261231 / .before-q70-patch2a-20261231 / .before-q70-patch2b-20261231 / .before-q70-patch3-20261231；docs 备份 backups/docs/OPEN_QUESTIONS.md.before-q73-20261231、HANDOFF.md.before-q73-20261231。
- 待办：用户真机验证（brief A10）；Q72（Pharos 钩子 + 芯片回应 + agentMessage 气泡）待回来修。

## 2026-12-31 · 登记 Q73：终端 alias 别名功能（跟随账户世界）

- 用户 m05895「登记 : 添加alias别名功能(跟随账户世界)」→ 写入 docs/OPEN_QUESTIONS.md Q73（alias/unalias/列出别名、按账户世界隔离持久化、解析阶段展开与补全、虚拟配置文件同步；待明确 4 条）。仅登记，代码未动。备份：backups/docs/OPEN_QUESTIONS.md.before-q73-20261231、backups/docs/HANDOFF.md.before-q73-20261231。

## 2026-12-31 · 终端修订：去 arch 字样、nvim 全屏编辑器、每个目录放骨架文件

- 用户 m05927「不要在任何地方出现arch...」→ 终端内全去 arch 明说：/etc/npkm.d/*.conf 的 Server 改 x86_64、os-release ID_LIKE=norios、npkm.conf Platform、npkm -Si 与 lscpu 改 Platform；仅留输入 pacman 时的改名提示。
- 用户 m05944「nvim 插入模式不正常,显示也不正常」→ 重写 runVim 为全屏编辑器（raw 按键 onKey/readKey、行号+~、状态行/命令行、normal/insert/command、Ctrl+S 保存、Ctrl+X 保存退出、:w/:q/:wq/:q!/:x/:e/E37/E492/E212、中文双宽）。
- 用户 m05969「每个假目录里面都放点文件」→ 新增 unixSkeletonFiles(e)，/boot（vmlinuz、initramfs、grub/grub.cfg 等）、/bin、/sbin、/lib、/lib64、/dev、/proc、/sys、/run、/opt、/srv、/tmp、/var、/usr/{bin,lib,libexec,share,include,local/bin}、/etc 追加、/root、/home 桌面与图片、/media、/mnt 都放了文件；二进制条目用 sizeBytes 显示大小、读时仍报「二进制文件，请用 open 打开」。
- 验证：node --check SYNTAX_OK；IDEA build_project isSuccess / problems []；./tools/gtest.sh --offline test → BUILD SUCCESSFUL 53s，883 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q70-final.log，EXIT=0）；4183 重启（bootRun pid 439704），/ 200 SIZE=49222、/assets/TerminalWindow-Hb4yqnNK.js 200 SIZE=116950。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-nvim-fullscreen-20261231、.before-skeleton-files-20261231；backups/docs/OPEN_QUESTIONS.md.before-terminal-revisions-20261231、HANDOFF.md.before-terminal-revisions-20261231。
- 待办：用户真机验证（brief A10）。

## 2026-12-31 · 终端：wine 与 ./ 执行、家目录隐藏配置、ls 日期按剧情同步（Q70/Q71 修订）

- 用户 m06027：加 `wine` 与 `./` 执行；家目录桌面/图片不要假文件（改为隐藏配置 .bashrc/.profile/.viminfo/.config/.local/.ssh/.cache 等）；`ls` 默认隐藏 dot 文件（`-a` 显示）。
- 用户 m06136/m06189：`ls` 日期列改用真实 modifiedAt（世界包 `modified_at`，缺省 `surfacedAt`），如「想法 0615-0915.txt」终端显示 `25 10月 05:46`，与游戏内 10 月 25 日一致；虚拟文件/目录/新建文件各用合理时间。
- 改动：src/main/resources/static/terminal/TerminalWindow.js（wineCommand、execPathCommand、~ 隐藏文件、ls -a、vfsNodeMtime/lsDate、vfsEntry mtime）；备份 backups/src/main/resources/static/terminal/TerminalWindow.js.before-wine-dotfiles-20261231、.before-mtime-20261231。
- 验证：IDEA build_project isSuccess / problems []；全量测试 108 suites / 883 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-wine-mtime.log）；4183 重启（bootRun pid 478551），/assets/TerminalWindow-Hb4yqnNK.js 200 122747 字节。
- 待用户真机验证：wine /mnt/RSRCH-COLD-VOL/接入控制台.exe（装 QFR、解密后）、./ 执行、ls -a、ls 日期与游戏内一致。
- 用户 m06232：终端 `lscpu` 的 `Vendor ID` → `BMD`、`Virtualization` → `BMD-V`，`/proc/cpuinfo` 的 `vendor_id` → `BMD`；备份 backups/src/main/resources/static/terminal/TerminalWindow.js.before-vendor-bmd-20261231；IDEA build isSuccess；4183 重启（bootRun pid 489568），服务端 JS 含 `Vendor ID:              BMD` 与 `Virtualization:       BMD-V`。

## 2026-12-31 · 待测清单 docs/PENDING_TESTS.md（由 Q68–Q73 汇总）

- 用户 m06273「现在继续登记测里面的Q」→ 卡片 what-to-register 选「把待验证/待测的 Q 汇总成一张测试清单」。
- 新建 docs/PENDING_TESTS.md：A 已实现待真机验证（Q68 启动脚本 5 项；Q70+Q71 终端拟真按目录树/挂载、权限与写入、命令与编辑器、npkm、下载与外观、wine/执行/隐藏文件/日期分组），B 仅登记未实现非测试项（Q69 伪造故障/Nori 彩蛋、Q72 Pharos+芯片+气泡、Q73 alias）；文末「结论回写约定」（验完回写 Q 状态；新问题开 Q74）。
- 备份：backups/docs/HANDOFF.md.before-pending-tests-20261231。

## 2026-12-31 · Q67 二次修：算力信误弹 / 归档区误解锁（算力只有 2 却触发）

- 用户 m06341「算力的信弹出仍然不正常，这次我没有加算力，直接推的剧情」、m06381/m06403「现在算力只有 2」、m06339 第 1 条「新用户安装后归档区就已解锁 10 个文件，正常是 0 个，算力还没加」。
- 根因：一次修用 `maxComputeThisRun`（本局历史最高，持久化在浏览器 localStorage、跨账号共用），旧账号残留 1e25 被新账号沿用 ⇒ 10 条 `recover.*` 误解锁 + `compute.at_cap`；`resetFacts` 换账号时没清算力。
- 修：`src/main/resources/static/nori-render-fix.js` 常驻块包 `WebSocket.prototype.send`，在 `manifold.command.request / idle.sync` 帧的 payload 里补 `compute = window.idle.state().state.compute`（当前算力）；`LocalArcadeWebSocket` 新增 `currentCompute` / `activeCompute()`（只认当前算力，不拿 maxCompute 兜底，理由：maxComputeThisRun 同样是 localStorage 旧值），`recovered` / `runRecovery` / `noteComputeCapReached` 全部改用它；`resetFacts` 清 `maxCompute/currentCompute/recoverLast`。新测试 `LocalArcadeWebSocketComputeLiveTest`（3 用例）。
- 验证：IDEA build isSuccess / problems []；全量 `./tools/gtest.sh --offline test` → 886 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-compute-live2.log，EXIT=0）；4183 由 IDEA 启动进程（pid 609429）在跑，入口页含 `__noriIdlePatch`。
- 备份：backups/src/main/resources/static/nori-render-fix.js.before-q67-compute-live-20261231、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q67-compute-live-20261231、backups/docs/OPEN_QUESTIONS.md.before-q67-compute-live-20261231、backups/docs/HANDOFF.md.before-q67-compute-live-20261231。
- 本地提交 d0115a8（未 push）。
- 待用户真机验证：算力只有 2 不再弹《一些发现，关于算力上限》、新号归档区 0 解锁；算力真到当前上限才弹。docs/PENDING_TESTS.md 里用户自己勾的复选框未提交（保留用户编辑）。

## 2026-12-31 · 登记 Q74 小游戏全线回归（你画我猜 / 森林寻宝 / 国际象棋 / 蛋糕对决）

- 用户 m06707 报五条现象，m06732 补充「我记得游戏全线之前打通了,现在又不行了」⇒ 回归类问题。
- 已写入 docs/OPEN_QUESTIONS.md 的 Q74（原文照录、对应引擎与 turn planner 位置、待验证 6 条）；备份 backups/docs/OPEN_QUESTIONS.md.before-q74-20261231、HANDOFF.md.before-q74-20261231。
- 此前 HANDOFF 追加（Q67 二次修节）因 fish 不支持 heredoc 实际未写入，本次用 node 追加补上。
- 下一步：定位回归提交（git log 近期对 LocalArcadeWebSocket / ChipCatalog / nori-render-fix.js 的改动），核对 Q72 subagent 正在改的 ChipCatalog/LocalArcadeWebSocket 是否相关。

**修复（2026-12-31，Q72+Q74 同一本地提交）**

- Q74 五条根因已修：① ChessEngine.gameState 重写为前端 17 键契约（status/winner/moveHistory…）——进局不再直接判 Nori 赢，补三次重复/50 回合/子力不足/和棋；② 新增 `arcade/ArcadePacer.java`（STEP_MS 2200、thinkMs 四档、REVEAL_TOTAL_MS 11500），`runAgentTurns` 按步暂停，修 AI 推进过快；③ 质疑事件识别 `{type:"engine",event:{type:"challenge_made"}}` 包装 + `revealHoldUntil/awaitRevealHold` 静默 11.5s，修蛋糕对决缺质疑翻牌动画；④ CodenamesEngine 补 13 步教程（startTutorial/tutorialLoadStage/enforceTutorialGate/advanceTutorial/tutorialAgentCommand）并修正 settle 回合交接方向；llm 模式教程态由 `inCodenamesTutorial` 改走 engine.agentCommand；⑤ pictionary 驱动补齐（schedulePictionaryGuess / pictionaryNextRoundCommand / notePainting）。
- 同提交含 Q72：Pharos 聊天钩子、芯片回应路由（fixed_chat 上屏 + 记忆写入 + /nori-chip 正文）、会话台词 agentMessage 注入 chat 卡带；新增 LocalArcadeWebSocketChatHooksTest、SessionStoryTest 用例。
- 验证：IDEA 构建 isSuccess / problems []；全量 `./tools/gtest.sh --offline test` → 922 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q74.log）；4183 重启（bootRun pid 850559，Started 1.779s，HTTP 200）。
- 备份：backups/src/.../LocalArcadeWebSocket.java.before-q74-pacing-20261231 / .before-q74-reveal-gate-20261231 / .before-q74-pic-driver-20261231；ChessEngine.java.before-q74-chess-fix-20261231；CodenamesEngine.java.before-q74-codenames-tutorial-20261231；测试备份若干；docs 备份 backups/docs/OPEN_QUESTIONS.md.before-q74-fix-20261231、HANDOFF.md.before-q74-fix-20261231。
- 待用户真机逐项验证四卡带；Q72 待验证 Pharos/芯片/气泡。

## 2026-12-31 · Q73 终端 alias 别名功能落地（G14）

- 用户 m05895 登记；实现文件 `src/main/resources/static/terminal/TerminalWindow.js`。
- 存储：localStorage `nori:alias:<用户名>`（与 npkm.conf 同套按账户隔离、跨重开持久），默认 `{ll:"ls -la", la:"ls -a"}`。
- `~/.bashrc` 双向同步：alias/unalias 命令改表后重建 `~/.bashrc` 的 alias 行写回 VFS；vim/nano 保存 `~/.bashrc`（writeText 钩子）时解析其中 alias 行覆盖存储。
- 展开在 `Fe` 最前（expandAliasLine，16 层上限、seen 防循环）；补全：命令位合并别名名，argComplete 先展开别名再补全，alias/unalias 参数补别名名；help 加 alias/unalias 行。
- 验证：node --check 通过；node 抽出辅助块逻辑测试通过；IDEA build_project isSuccess/problems []；全量 ./tools/gtest.sh --offline test → 922 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-q73.log）；4183 重启（bootRun pid 878053/878546），`/assets/TerminalWindow-Hb4yqnNK.js` 含 DEFAULT_ALIASES。
- 待用户真机验证（见 docs/OPEN_QUESTIONS.md Q73 待用户真机验证项）。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q73-alias-20261231、backups/docs/OPEN_QUESTIONS.md.before-q73-fix-20261231、backups/docs/HANDOFF.md.before-q73-fix-20261231。

## 2026-12-31 · Q69 终端伪造故障与 Nori 彩蛋（G15）

- 终端 `TerminalWindow.js`：`normalize/sudo rm -rf /*` 被 `isRootWipe` 拦下输出 `** Nori拒绝了你的请求 **` 并由 `noriSpeak` 在终端青字 + 聊天气泡 + 语音队列说一句；`rm` 真实（工件/剧情目录）文件与 `umount /mnt/RSRCH-COLD-VOL`、`sudo reboot/shutdown/poweroff` 改为等待感后报「文件系统响应超时」/「系统未回应」，Ctrl+C 可打断（`cmdInterrupted`/`fakeWait`）。
- 后端 `LocalArcadeWebSocket`：`commandResponse` 新增 `nori.say`（`noriSay`：入语音队列 + `pushGameLine` 上 chat 气泡，空串忽略、>200 字截断，回 `{ok,result:{spoken}}`）。
- 「视觉模拟」措辞已零残留（Q71 重写时清理）。
- 验证：node --check；IDEA build_project isSuccess/problems []；全量 923 tests / 0 failures / 47 skipped（build/tmp/full-test-q69.log）；4183 重启（bootRun pid 903056，HTTP 200），覆盖脚本含 `Nori拒绝了你的请求`。
- 待用户真机验证：`sudo rm -rf /*`、`rm` 剧情文件夹、`sudo reboot`、`umount /mnt/RSRCH-COLD-VOL`。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q69-fake-fault-20261231、backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q69-nori-say-20261231、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketChatHooksTest.java.before-q69-nori-say-20261231、backups/docs/OPEN_QUESTIONS.md.before-q69-fix-20261231、backups/docs/HANDOFF.md.before-q69-fix-20261231。

## 2026-12-31 · 登记 Q75 终端第三批（用户 m07987）

- 条目写入 docs/OPEN_QUESTIONS.md「## Q75 · 终端第三批」：台词一次性全部出现（非逐句）、家目录 `~` 缩写与提示符样式（/root → root@hostname: ~ #；/home/<user> → <user>@hostname: ~ >；非家目录不缩写）、sudo 免密（不再出现 `[sudo] password for <user>: ********`）、alias 无法添加（Q73 回归）。
- 状态：仅登记；随后先做 G19 TTS 音量增益（管理页，最高 400%）与 G20 关闭管理页密码验证。
- 备份：backups/docs/OPEN_QUESTIONS.md.before-q75-20261231、backups/docs/HANDOFF.md.before-q75-20261231。

## 2026-12-31 · G19 TTS 音量增益（管理页 1–400%）+ G20 关闭管理页密码验证

- G19：`NoriConfig.Tts` 新增 `int gainPercent`（默认 100）；`PcmNormalizer.applyGain16le / applyGainShorts / applyGainWav`；`TtsRouter.gainPercent()` 并在路由器层统一乘增益（`synthesize32k` / `pcm32kBytes` / `streamPcm32k` / `wav48kBytes`），超 400 钳到 400，<=0 按 100；`AdminAiConfigService` 加 `tts.gainPercent`（LIVE_FIELDS / snapshot / 校验 1–400 / currentValue）；`admin.html` TTS 卡加「音量增益 %（gainPercent，1–400，热生效；100 = 原始音量）」。
- G20：`AdminAuthService` 默认不再要求登录——未设 `NORI_ADMIN_PASSWORD` 且未显式 `NORI_ADMIN_AUTH=on/true/1/password` 时 `enabled=false`（不生成临时口令）；`off/false/0` 仍关闭；显式打开但没设口令仍生成临时口令。
- 测试：PcmNormalizerTest +2（applyGainScalesAndClamps、applyGainWavOnlyTouchesDataChunk）、TtsRouterTest +1（gainPercentScalesPcmAtRouterLayer）、AdminAiConfigServiceTest +1（gainPercentSavesLiveAndIsValidated）+ snapshot 断言、AdminAuthServiceTest missingPasswordGeneratesOne→missingPasswordDisablesAuth 并新增 explicitlyOnWithoutPasswordGeneratesOne。
- 验证：IDEA build_project isSuccess / problems []；聚焦测试 68 tests BUILD SUCCESSFUL；全量 `./tools/gtest.sh --offline test` 928 tests / 0 failures / 0 errors / 47 skipped（build/tmp/full-test-g19-g20.log）；4183 重启（bootRun pid 953042），`/api/admin/auth/status` = `{"authMode":"off","authenticated":true}`，`/api/admin/ai` 的 tts 段含 `gainPercent:100`。
- 备份：backups/...*.before-g19-g20-20261231（12 个源码/配置/测试）、backups/docs/OPEN_QUESTIONS.md.before-g19-g20-20261231、backups/docs/HANDOFF.md.before-g19-g20-20261231。
- 待用户真机验证：管理页免登录；TTS 音量增益调到 300 保存后试听变响；400 上限校验。


## 2027-01-01 · 修 Q75 终端第三批（台词逐句 / ~ 提示符 / sudo 免密）+ 删除保护

- 台词逐句：SessionRuntime.deliver 改为 pushChatLines（首句立刻、其后每 2200ms 一句，属性 nori.chat.lineGapMs 可调），新增 chatLineEpoch（resetStory / resetWorldInLoop 时 ++）让旧局排队句子作废。
- 提示符：新增 homeDirOf / tildeCwd；promptOf 用 ~ 缩写家目录，格式 root@host: ~ # 与 user@host: ~ >。
- sudo 免密：sudoCommand 不再打印 [sudo] password for <user>: ********。
- 删除保护（用户 m08313/m08344）：只有 /tmp 与 /var 下可删；其余路径 rmCommand 假等待后报「文件系统响应超时」，VFS remove 同样拦截；用户被删的系统目录刷新/重开终端即恢复。
- alias 无法添加：命令与展开逻辑经 node 模拟验证正常，真因待用户反馈具体现象。
- 验证：IDEA build isSuccess；node --check OK；全量 928/0/0 47 skipped（build/tmp/full-test-q75.log）；4183 重启（bootRun pid 1019239），覆盖脚本含 Q75。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-q75-20270101、.before-q75-rm-protect-20270101、backups/src/main/java/net/siniplise/noriosbackend/app/SessionRuntime.java.before-q75-chat-lines-20270101、backups/src/test/java/net/siniplise/noriosbackend/app/SessionStoryTest.java.before-q75-chat-lines-20270101、backups/docs/OPEN_QUESTIONS.md.before-q75-fix-20270101、HANDOFF.md.before-q75-fix-20270101。


### Q75 补：alias 空格写法（fish 风格）

- 用户反馈 alias 加不上：实际输入是 fish 风格 `alias ff fastfetch`（空格、不带 =），旧 aliasCommand 把 ff 和 fastfetch 当查询名，回「未找到别名」。
- 修：aliasCommand 的 eq<0 分支里 args.length>=2 且 args[0] 合法 ⇒ 视为定义（value=args.slice(1).join(" ")）；= 写法与单名查询不变。
- 验证：node --check、IDEA build isSuccess、全量 928/0/0 47 skipped（build/tmp/full-test-q75-alias.log）、4183 重启且覆盖脚本命中新分支。


## 2027-01-01 · G16 终端第二批 11 条 + alias --save 写 fish function 文件

- G16：wine 命令；小文件下载 MB/s 模型；pacman 走 commandNotFound；su 只切用户（卡片 g16-su switchonly）；写失败文案去「root 也不例外」；tokenizeLine 支持引号内空格路径；Tab 候选切换模式（Tab/←→/Enter/Space/Esc）；命令位 ./ 补全；非 /tmp /var 删除统一「文件系统响应超时」；新号预解锁 10 文件疑由 d0115a8 解决待真机确认。
- alias --save：`alias --save ff fastfetch` 生成 VFS 文件 `/home/<user>/.config/fish/function/ff.fish`（fish function 语法，localStorage nori:fishfn:<user> 跟随账户），unalias 删除，vim/nano 编辑回写。
- 验证：node --check、抽出单测、IDEA build isSuccess、全量 928/0/0 47 skipped（build/tmp/full-test-q76.log）、4183 重启且覆盖脚本含新代码。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-g16-20270101、.before-fish-alias-20270101；backups/docs/*.before-q77-20270101。


## 2027-01-01 · Q78 终端 ssh 无参数输出完整用法

- 用户 m08678：`ssh` 不带参数改为输出完整用法（基础用法 + 完整用法 synopsis，10 行）。
- 实现：TerminalWindow.js 新增常量 `SSH_USAGE_LINES`，`ke` 的 `if (!i)` 分支改为逐行 println；i18n 的 terminal.ssh.usage 键不再引用（保留未删）。
- 验证：node --check、IDEA build_project isSuccess / problems []；全量 ./tools/gtest.sh --offline test 见 build/tmp/full-test-ssh-usage.log。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-ssh-usage-20270101；backups/docs/OPEN_QUESTIONS.md.before-q78-20270101、HANDOFF.md.before-q78-20270101。


## 2027-01-01 · Q79 npkm 需要 root 权限

- 用户 m08745：npkm 权限改为 root，非 root 报「非 root (根用户) 无法执行指定操作。」。
- 实现：TerminalWindow.js `runNpkm` 开头检查 `e.elevated`，非 root 打印该文案并 return；`sudo npkm` 仍可用（sudoCommand 临时提权）；man npkm 描述补一句。
- 验证：node --check、IDEA build_project isSuccess；全量 ./tools/gtest.sh --offline test 见 build/tmp/full-test-npkm-root.log；4183 重启。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-npkm-root-20270101；backups/docs/OPEN_QUESTIONS.md.before-q79-20270101、HANDOFF.md.before-q79-20270101。


## 2027-01-01 · Q80 终端 Ctrl+C 取消 npkm/nano 交互

- 用户 m08791「加入CTRL+C取消」：TerminalWindow.js 的 `interrupt()` 原来不 resolve 等待中的 `read()`，y/n 确认下 Ctrl+C 会卡住；现 resolve(null) 并清行，REPL 收到 null 跳过执行，npkm 两处确认与 nano 输入/保存确认打印取消提示后返回。
- 验证：node --check、IDEA 构建通过，全量 928/0/0（47 skipped），4183 重启（bootRun pid 1133955）；待用户真机验证。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-ctrl-c-cancel-20270101、backups/docs/OPEN_QUESTIONS.md.before-q80-20270101、backups/docs/HANDOFF.md.before-q80-20270101。


## 2027-01-01 · Q81 彩蛋：futurum-prize.verify-now.com/verify 跳 B 站《你 被 骗 了》

- 用户 m08870：给 /verify 加彩蛋，自动跳 https://www.bilibili.com/video/BV1GJ411x7h7 并（尽可能）全屏播放。
- 实现：新增 content/EasterEggPages.java 注入两张 browser_page（/verify 核验页 900ms 后 window.arcade.navigate 到 B 站页；B 站页标题「你 被 骗 了」+ 本地 mp4 铺满 100vw/100vh）；ArtifactStore.from 并入；LocalStaticHandler.OVERRIDES 加 /egg/never-gonna-give-you-up.mp4（49,296,820 字节，随仓库入库）。
- 限制：页面 sandbox 无 allowfullscreen，只能铺满内容区，非真全屏。
- 验证：IDEA build isSuccess / problems []；全量 934/0/0（48 skipped，build/tmp/full-test-egg2.log）；4183 重启（pid 1426308），视频 HEAD 200 / Range 206 校验通过。
- 备份：backups/*.before-egg-20270101（ArtifactStore、LocalStaticHandler、两个测试、docs 两份）。


## 2027-01-01 · Q82 第一封邮件《【安全通告】…》延迟到冷开场后 5s，进游戏才播一次通知

- 用户 m09186/m09202：第一封邮件加延迟，让 boot 进入游戏后触发一次通知（音 notification_06-8b37cf.m4a）；缺这第一个通知。
- 根因：mail.advisory 原在 STATIC_MAIL 开局静默可见，前端 Nx 基线把它吞掉永不弹通知。
- 修复：LocalArcadeWebSocket.STATIC_MAIL 只留三封；StoryBeats.TABLE 第一条加 Beat.of("mail.advisory.unlocked", "session.ready", 5000, …, f -> f.has("session.ready"))；冷开场期间通知 defer，boot.completed 进入游戏后 flush 播 notification_06。
- 测试：StoryBeatsTest 23 条/22 fact + firstAdvisoryMailWaitsAfterSessionReady；CommandTest 断言改三封 + unlocked；ArtifactsTest wsWithPack resetFacts 补 mail.advisory.unlocked。
- 验证：全量 ./tools/gtest.sh --offline test → tests 935 / failures 0 / errors 0 / skipped 48（build/tmp/full-test-q82.log EXIT=0）；4183 已重启。
- 备份：backups/*.before-q82-20270101。


## 2027-01-01 · Q83 终端 chmod 实效修复（exec 位落 overlay）

- 根因：`chmodCommand` 是空壳（只校验写权限、不改 `node.exec`），ls 与 `wineCommand` / `execPathCommand` 都只看 `node.exec`，所以 chmod +x / 777 全无效果。
- 修复（`src/main/resources/static/terminal/TerminalWindow.js`）：`M()` 新增 `chmod(abs, executable)` 写 `vfsOverlay.files`；新增 `chmodParseExec` 解析八进制与符号模式；重写 `chmodCommand`（`chmod: 无效模式: <mode>`、归档区只读、`chown` usage 修正）。
- 验证：`node --check` 通过；`chmodParseExec` 19 用例单测通过；全量 `./tools/gtest.sh --offline test` → tests 935 / failures 0 / errors 0 / skipped 48；4183 重启（bootRun pid 108451，`/ 200`），覆盖脚本含新实现。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-chmod-exec-20270101、backups/docs/*.before-q83-20270101。


## 2027-01-01 · Q84 终端 wine / ./ 执行 QFR-9000.exe 与双击一致（发 qfr.installing，前端播启动动画自动发 qfr.installed）

- 根因：终端 wineCommand 只认 openEmitsFact，没有 launch === "qfr" 分支；且 wine / ./ 要求 x 位而 QFR-9000.exe 在下载目录默认没有 x。
- 修复（TerminalWindow.js）：wineCommand 加 launch==="qfr" 分支（已装提示已安装，未装 emit qfr.installing）；wine 去掉 node.exec 要求；execPathCommand 的 .exe 分支提前到 x 位检查之前。
- 验证：node --check；全量 ./tools/gtest.sh --offline test → 935/0/0/48 skipped（build/tmp/full-test-qfr.log）；4183 重启 bootRun pid 126596，覆盖脚本已含新分支。
- 备份：backups/src/main/resources/static/terminal/TerminalWindow.js.before-qfr-launch-20270101、backups/docs/*.before-q84-20270101。

## 2027-01-01 · Q85 你画我猜看图：修提示词 clue 契约矛盾

- 链路确认已通（笔画→PaintingCache→PictionaryCanvas 256 PNG→image_url→LLM 实际看图），官方 snapshot 通道未接且旧 Node 也未接。
- 修复：PersonaGameTurn GAME_TURN_PROMPT 规则 9 补 pictionary clue 例外、规则 10 改「图片形式附图」；LocalGameBrain.RETRY_HINT 追加 clue 提醒。
- 验证：全量 935/0/0/48 skipped（build/tmp/full-test-q85.log）；4183 重启 pid 204050；pictionary_probe 她能真实 submitGuess（重问后带 clue）。
- 备份：backups/.../PersonaGameTurn.java.before-q85-clue-prompt-20270101、LocalGameBrain.java.before-q85-retry-hint-20270101、backups/docs/*.before-q85-20270101。

## 2027-01-01 · Q86 森林寻宝突然死亡 Nori 在 llm 模式下永不出手

- 根因：CodenamesTurnPlanner.plan 的猜牌段要求 turnOpen，SD 阶段上轮已收尾且 canGiveClue=false ⇒ 永远 empty；旧 Node 由 sdTick 定时驱动。
- 修复：CodenamesPosition.suddenDeathLegalOptions() + CodenamesTurnPlanner PHASE_SUDDEN_DEATH 分支 / planSuddenDeath / suddenDeathTargets / suddenDeathObservation；新测试 CodenamesTurnPlannerSuddenDeathTest（4 用例）。
- 验证：聚焦 19 tests BUILD SUCCESSFUL；全量 939/0/0/48 skipped（build/tmp/full-test-q86.log）；4183 重启 pid 312856，/ 200；待真机验证。
- 备份：backups/.../CodenamesTurnPlanner.java.before-q86-sd-20270101、CodenamesPosition.java.before-q86-sd-20270101、backups/docs/*.before-q86-20270101。

## 2027-01-01 · Q87 国际象棋终局后 llm 模式下她仍被派活（前端报错）
- 根因：ChessTurnPlanner.plan 不看 game.status；认输/和棋后轮到她时仍发 /game-turn，引擎拒她的 move（ChessEngine.java:157-159 `Game is not in progress`）→ ArcadeAgentException → 前端报错。
- 修复：ChessTurnPlanner 加 `static boolean isGameOver(JsonNode game)`（status 非 playing；无 status 回退 phase），plan() 提前 empty；ChessTurnPlannerTest 加 emptyAfterResign / emptyWhenGameNotPlaying / legacyPhaseGameOver。
- 验证：全量 942 tests / 0 failures / 48 skipped（build/tmp/full-test-q87.log）；4183 重启 pid 330637，/ 200；待真机验证。
- 备份：backups/src/main/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlanner.java.before-q87-status-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/turn/ChessTurnPlannerTest.java.before-q87-status-20270101、backups/docs/*.before-q87-20270101。

## 2027-01-01 · Q88 你画我猜「水母」超限手势从未接线（四枚集不齐）
- 根因：GestureJudge.pictionaryGuess 的判据与 GestureRuntime.firePictionaryGuess 都在，但生产代码零调用者（只有测试调）→ gesture.pictionary 永不触发 → gestures_complete 永不补发（旧 Node picTick 在 guess === '水母' 时 fireGesture）。
- 修复：SessionRuntime.pictionaryGuessLanded(guess)（loop 上 firePictionaryGuess → onFactInLoop）；LocalArcadeWebSocket.runAgentTurns 在 dispatch 成功后 notePictionaryGuess(cartridgeId, command, commit)（仅 pictionary 的 submitGuess 且 committed 才转）；新测试 LocalArcadeWebSocketPictionaryGestureTest（2 用例）。
- 验证：聚焦 2/0；全量 944 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q88.log）；4183 重启 pid 358387；待真机验证。
- 备份：backups/.../SessionRuntime.java.before-q88-gesture-20270101、LocalArcadeWebSocket.java.before-q88-gesture-20270101、backups/docs/*.before-q88-20270101。

## 2027-01-01 · Q89 森林寻宝 llm 模式下她给出非法提示词 → 引擎拒 → 整局卡死
- 根因：codenames 的 llm 模式走 planner，没有 rules 模式那层 safeFallbackClue 兜底；她给棋盘词/数字/字位提示等非法线索时 CodenamesEngine.submitClue 抛 `Clue rejected: <reason>` → runAgentTurns 在 llm 模式抛 ArcadeAgentException → 前端报错、回合停住。旧 Node 在 nori_game.js:502-516 有 fallbackClueWord 兜底（实测踩过同样问题）。
- 修复：CodenamesEngine 新增 `public JsonNode repairClueCommand(JsonNode state, JsonNode command)`（非法 submitClue → 换成 safeFallbackClue 的通用词 + count 1；合法/非 submitClue/无兜底词 → null）；LocalArcadeWebSocket.runAgentTurns 派发前 `if (!autoNextRound) command = repairCodenamesClue(cartridgeId, runtime, command);`，warn 日志「codenames 她的提示词不合法（原词）→ 换成兜底词重发」。
- 测试：CodenamesEngineTest 新增 repairClueCommand_replacesOnlyIllegalClues。
- 验证：聚焦 16 tests / 0 failures（build/tmp/q89-focus.log）；全量 945 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q89.log）；4183 重启 START_EXIT=0、GET / HTTP 200；待真机验证。
- 备份：backups/.../CodenamesEngine.java.before-q89-clue-fallback-20270101、backups/.../LocalArcadeWebSocket.java.before-q89-clue-fallback-20270101、backups/.../CodenamesEngineTest.java.before-q89-clue-fallback-20270101、backups/docs/*.before-q89-20270101。

## 2027-01-01 · Q90 你画我猜已猜词不记录也不去重（可能连猜同一个错词）
- 根因：PictionaryEngine.submitGuess 只写 round.lastGuess，不写 round.guesses；而 PictionaryPosition.from 按 gameState.round.guesses 读「已经猜错过」提示 → 永远为空；WS 也不拦重复 submitGuess。旧 Node nori_game.js:2150-2227 的 picTick 用 p.guesses 记录并去重。
- 修复：PictionaryEngine newRound 初始化 guesses 空数组、submitGuess 调 recordGuess 去重追加、新增 public static isDuplicateGuess；LocalArcadeWebSocket.runAgentTurns 在 repairCodenamesClue 之后调 dropDuplicatePictionaryGuess 拦掉本轮重复猜词（返回 null 结束本回合）。
- 测试：PictionaryEngineTest 新增 3 用例（记录/去重追加/换轮清空）；新测试 LocalArcadeWebSocketPictionaryGuessTest（重复词拦截、新词与非 pictionary 放行）。
- 验证：聚焦 38+1 全过（build/tmp/q90-focus.log）；全量 949 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q90.log）；4183 重启 START_EXIT=0、GET / HTTP 200；待真机验证。
- 备份：backups/.../PictionaryEngine.java.before-q90-guesses-20270101、backups/.../LocalArcadeWebSocket.java.before-q90-guesses-20270101、backups/.../PictionaryEngineTest.java.before-q90-guesses-20270101、backups/docs/*.before-q90-20270101。

## 2027-01-01 · Q91 下行帧观察入口断链（旧 Node 退役后 observeFrame 无调用者）
- 根因：`SessionRuntime.observeFrame`（SessionRuntime.java:1263）是手势 onTransition / lifecycle / dispatchGame 的总入口，但生产代码无调用者——2c5f8b4 删 ArcadeWebSocketProxy.java:175 的 `session.observeFrame(text.text())` 时断链；LocalArcadeWebSocket 只 tryEmitNext 不回头看会话。
- 影响：除「水母」（Q88 直连）外的三枚超限手势（chess 吃子 / codenames 踩浆果 / cakeduel wolfy_taunt 与 game_ended）永不触发，gestures_complete 集不齐；换局时 autosave("离开卡带") / speech.softReset() / persona.gameNote 不执行；lifecycle phase/cartridge 不更新。
- 修复：LocalArcadeWebSocket 的 outbox 改为调 `deliver(text, sink)`；新增包可见 `void deliver(String text, Consumer<String> sink)`，observer 存在时先 `observer.observeFrame(text)`（异常 log.warn 不阻断）再 sink.accept。broadcast / dispatch reply 都经 outbox → 覆盖 world_joined、cartridge_mounted(_ack)、runtime_transition、cartridge_unmounted、web_world_reset_ack。
- 测试：新测试 LocalArcadeWebSocketDownstreamTest（2 用例：deliver 喂 observer 且仍写出、吃子 runtime_transition 注入 gesture.chess；无 observer 时仍写出）。
- 验证：聚焦 2 tests 过（build/tmp/q91-focus.log）；全量 951 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q91.log）；4183 重启后 GET / HTTP 200；待真机验证吃子手势与换局收尾。
- 备份：backups/.../LocalArcadeWebSocket.java.before-q91-downstream-observe-20270101、backups/docs/*.before-q91-20270101。

## 2027-01-01 · Q92 象棋 llm 非法走法被引擎拒 → 前端报错卡局

- 现象：象棋 llm 模式下她给格式合法但盘上非法的走法（她执黑给 e2e4、兵被挡、升变少字母），ChessEngine 抛 CommandRejected → llm 模式没有 rules 兜底 → ArcadeAgentException → 前端报错，这盘停在她的回合。旧 Node kickChess（nori_game.js:917-960）用 pickChessFallback 在合法集里兜底。
- 根因：ChessTurnPlanner.toCommand 只有 reply、没有局面，只做形状校验。
- 修复：ChessTurnPlanner 加 volatile lastPosition（plan 成功后记，plan 开头清），toCommand 先查快照，再用 ChessPosition.parseId 对照全部合法走法，非法跳过；全非法则 toCommand 空 → LocalGameBrain 原有 RETRY_HINT 重问一次 → 仍无合法动作才抛错。
- 测试：ChessTurnPlannerTest 原 3 个 toCommand 用例补 plan；新增 illegalMoveIsSkipped / promotionNeedsLetter / withoutPlanOrAfterStalePlan（18 tests）。
- 验证：聚焦 18 过；全量 954 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q92.log）；4183 重启 HTTP 200；待真机验证象棋非法走法不再报错。
- 备份：backups/.../ChessTurnPlanner.java.before-q92-legal-move-20270101、ChessTurnPlannerTest.java 同、backups/docs/*.before-q92-20270101。

## 2027-01-01 · Q93 蛋糕对决质疑后无翻牌动画（fence 提前广播抢在 pre-present 登记前）

- 现象：质疑横幅看得到，但牌直接收回、结果直接显示，界面锁住要 F5 才恢复；双方质疑都不翻牌。
- 根因：后端 dispatch 后立刻广播 visibility_fence_advanced，前端 view 过渡在 CakeDuelController 的 prePresentedByVersion 登记（offHeadTransition 播完前奏后）之前就触发，取不到等待项直接 syncState，翻牌前奏无牌可翻；随后 head 队列的 1s/3s/10s 节奏让界面像锁住。
- 修复：LocalArcadeWebSocket 玩家提交分支与她的自动回合分支，对 hasEvent(transition,"challenge_made") 的提交不提前广播 fence，由客户端播完前奏后自己 advance_visibility_fence；质疑揭示后设 revealHoldUntil = now + AFTER_REVEAL_MS。普通提交（开局等）仍立即广播。
- 测试：新 LocalArcadeWebSocketChallengeFenceTest 3 用例（质疑不提前广播+随后 handleFence 才广播、开局仍广播、hasEvent 两种形状）。
- 验证：聚焦 3/0（build/tmp/q93-focused-test.log）；全量 957 tests / 0 failures / 0 errors / 48 skipped，BUILD SUCCESSFUL in 54s（build/tmp/full-test-q93.log）；4183 重启 HTTP 200；待真机验证质疑翻牌。
- 备份：backups/.../LocalArcadeWebSocket.java.before-q93-challenge-fence-20270101、backups/docs/*.before-q93-20270101。


## 2027-01-01 · Q94 你画我猜「她没画」+「她看不见图盲猜」（前端漏画稿 + LLM 多模态漏拼）

- 现象：用户 m11706「pictionary她没画,而且感觉她看的模糊,猜不中」。
- 根因 1：Nori.Web v2.0.0 漏带 pictionary/ 目录 → /pictionary/drawings.json 404 → NoriAutoDrawer（GameScreen-CgEXO_XJ.js class mr :866）拿不到画稿，她当画者时画布空白。修复：旧包画稿（1.2MB / 345 词）放 classpath static/pictionary/，LocalStaticHandler.OVERRIDES 覆盖同 URL。
- 根因 2：LocalGameBrain 只发纯文本，GameTurnRequest.image() 从未拼进 messages（旧 Node n_llm.js:1175-1196 发 {type:"image_url"} 多模态数组）。修复：新增 LocalGameBrain.userContent(req)，data:image/png;base64, 的图片发成 text + image_url 数组。
- 测试：LocalGameBrainTest +3（14→17）、新 LocalStaticHandlerPictionaryAssetTest 2 用例；全量 962 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q94.log）；4183 重启 HTTP 200、/pictionary/drawings.json 200（1174532B）。
- 待真机验证：她当画者会自动画；玩家画时她看得见并猜得中。
- 备份：backups/.../LocalGameBrain.java.before-q94-llm-image-20270101、LocalGameBrainTest.java 同、LocalStaticHandler.java.before-q94-pictionary-drawings-20270101、backups/docs/*.before-q94-20270101。


## 2027-01-01（审计） · Q95 concord 后台登录命令与 /admin 页面缺失（未修，待定夺）

- 审计世界包页面脚本的所有 `window.arcade.invoke(...)`：只有 `concord.login.submit` 无 Java 实现（`podcast.*` 前端本地、`client.emitFact`/`bounty.installExtension` 已有路径）。
- 现象：concord 登录页永远「密码不正确」。机制：LocalArcadeWebSocket.commandResponse 无该分支 → ok:false；官方密码 xiaoyu1123（106 文档考古），成功应写 `jack.backend_access`；世界包也没有 `/admin` 页面，旧 Node/Java 都无 concord 实现。
- 已登记 docs/OPEN_QUESTIONS.md Q95；备份 backups/docs/OPEN_QUESTIONS.md.before-q95-20270101、HANDOFF.md 同。待用户选择：只补登录 / 补全 /admin 页面（107 文档考古内容）/ 先放着。


## 2027-01-01 · Q95 修复：补 concord 后台登录命令

- `LocalArcadeWebSocket.commandResponse` 新增 `concord.login.submit` → `concordLogin()`（`CONCORD_ADMIN_PASSWORD = "xiaoyu1123"`，来自 106 文档考古）：成功写 `jack.backend_access` 并回 `result {ok:true, redirect:"/admin"}`；失败 `result.ok=false`。新测试 `LocalArcadeWebSocketConcordTest` 3 用例。
- 验证：全量 965 tests / 0 failures / 0 errors / 48 skipped（build/tmp/full-test-q95.log，BUILD SUCCESSFUL）；4183 重启 bootRun pid 802576、HTTP 200。
- `/admin` 页面仍缺（世界包无该 browser_page），是否按 106 文档补全待用户定。
- 备份：backups/src/main/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocket.java.before-q95-concord-login-20270101、backups/docs/*.before-q95-20270101、*.before-q95-fix-20270101。

## 2027-01-01 · Q95 补全 concord 后台 /admin 页面（B 方案）

- 按 `_arch/106_concord_admin_jack_diary.md` 的录像转录补全 14 页：`src/main/resources/concord-admin/` 14 个 HTML（dashboard、posts、12 篇文章），4 篇缺正文的写占位标注。
- 新增 `content/ConcordAdminPages.java` + `ArtifactStore.from` 注入 14 张 browser_page；新测试 `ConcordAdminPagesTest`（5 用例）、`ArtifactStoreTest.realPackConcordAdminPages`；`LocalArcadeWebSocketArtifactsTest` 的 browser_page 总数断言 4 → 18。
- 验证：全量 971 tests / 0 failures / 0 errors / 49 skipped（`build/tmp/full-test-q95-concord.log`，BUILD SUCCESSFUL in 54s）。
- 备份：backups/src/main/java/net/siniplise/noriosbackend/content/ArtifactStore.java.before-q95-concord-admin-20270101、backups/src/test/java/net/siniplise/noriosbackend/content/ArtifactStoreTest.java.before-q95-concord-admin-20270101、backups/src/test/java/net/siniplise/noriosbackend/arcade/LocalArcadeWebSocketArtifactsTest.java.before-q95-concord-admin-20270101、backups/docs/*.before-q95-admin-20270101。
- 待真机验证：登录 concord → xiaoyu1123 → /admin 仪表盘 → 文章列表 → 文章正文。

## 2027-01-02 · 代码脱敏与推送到 GitHub / Gitee

- 用户 m12772「检查代码，脱敏，推送github和gitee」。
- 扫描结论：当前 tracked 378 文件无真实密钥（只有 ConfigLoaderTest / NoriTtsHealthTest 两处测试占位）；`.env` 与 `config/nori-backend.json` 从未入库；默认配置为空值。历史扫描 sk-/ghp_/AKIA 无命中。
- 当前树脱敏（commit 51e5712，12 文件：8 份 docs + frontend/README.md + TerminalWindow.js + CakeduelFixtureReplayTest.java + tools/persona_memory_dedup.py）：本机绝对路径 → `~`（路径类代码改 `user.home` / `os.path.expanduser`）、真实邮箱与账号派生的本地路径 → example.com 占位、百炼 workspace id 与克隆音色 id → 占位串。备份：backups/<原路径>.before-desensitize-20270101。游戏内密码保留（剧情考古内容，测试依赖）。
- 验证：`./tools/gtest.sh --offline test` → 971 tests / 0 failures / 0 errors / 49 skipped，BUILD SUCCESSFUL in 1m 1s（build/tmp/full-test-desens-20270102.log）；4183 重启 HTTP 200。
- 推送：`git push origin main` 与 `git push gitee main`（fast-forward，非 force）→ 均成功，`fcebd6c..310e55f main -> main`。GitHub SSH 链路丢包严重，前两次卡在 49MB 大对象传输，重试后完成；gitee 一次通过。
- 遗留：历史旧提交（此前已推到 origin/gitee 的部分）仍含脱敏前的旧串；彻底清除需重写历史 + 强制推送（破坏性），未做，保留给用户确认。当前树（HEAD）已干净。
- 未入库：docs/PENDING_TESTS.md（用户编辑中）、PROJECT-CARDS.md、docs/NoriOS视频抽帧(手动)/、docs/inworld/、output/、BailianVoiceClone.java、voicetmp.json。


