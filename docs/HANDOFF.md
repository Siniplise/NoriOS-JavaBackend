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

### 第二步：让游戏能真打
```
☐ dispatch 真正执行（现在统一回 committed:false）
☐ cakeduel 状态机：开始决斗 → claim/block/review/pick 四相位
☐ runtime_transition 广播（events + patches，必须 apply）
☐ 用 golden 回放验等价
```

### 第三步：桌面内容
```
☐ manifold.web 的 facts 逐项实现（邮件/文件/浏览器/消息……）
☐ 芯片控制器（manifold.chip.*，注意 ChipPayloadSanitizer）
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
