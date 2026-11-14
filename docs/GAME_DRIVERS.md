# 四个游戏的驱动要点（实现速查）

> 这份是**实现者视角**的要点表：每个卡带"怎么判断轮到她、我们发什么、哪里容易错"。
> 契约细节看 `CARTRIDGE.md §5.5`（`/game-turn`），问题记录看 `OPEN_QUESTIONS.md` Q22/Q26/Q32。

## 总览

| 卡带 | 中文名 | 触发点 | 她做什么 | 动作形状 | 状态 |
|---|---|---|---|---|---|
| `chess` | 国际象棋 | 下行 `/gameState`.turn | 走一步 | `{type:"move", from, to, promotion?}` | ✅ |
| `codenames` | 森林寻宝 | 下行 `history` 回合记录 | 翻牌（可多张）+ 收手 | `submitGuess` / `endTurn` / `submitClue` | ✅ 猜牌侧 |
| `cakeduel` | 蛋糕对决 | 下行 `phase` + 行动者 | 宣称/格挡/过牌 | `{type:"play", action:{...}}` | ✅ |
| `pictionary` | 你画我猜 | **上行** `submitStrokeBatch` | 看图猜词 | `{type:"submitGuess", atMs, text}` | ✅ |

共同点：**事后驱动**——玩家动作照常透传，我们看到新局面才替她出手。
所以不需要像 JS 那样"扣住玩家动作 + 推测相位"。

---

## 0 · 节奏闸门（**最容易从 JS 版带过来的问题**）

大脑回复只要 1 秒左右。拿到就立刻发指令，会同时坏两件事：

1. **观感上的"抢跑"**：玩家还在看她上一句台词/看动画，她的下一手已经生效了。
2. **更严重的：指令太密会让前端丢掉过渡** —— `gameState` 推进了、界面却停在旧状态，
   表现成「卡在 Nori 正在想提示」。这个症状极难归因，因为日志里我们**确实发出去了**。

所以有三个闸门（`game/driver/Pacer`），数值全部来自 `nori_game.js` 的实测常量：

| 闸门 | 值 | 说明 |
|---|---|---|
| 最短思考时间 | chess **2600** / codenames 1600 / cakeduel 1400 / pictionary 1200 | 从"轮到她"算起的总时长，不是额外延迟（大脑本身要 1~1.5s） |
| 多步动作间隔 | **2200** | 森林寻宝一次产出"翻牌+收手"，连着发前端来不及播翻牌动画 |
| 质疑揭示静默 | **11500** | 覆盖到**客户端交互真正恢复**，不是"横幅播完"。见下面「质疑静默：横幅时长 ≠ 交互恢复」。这期间玩家手牌也被 `activeEffect` 禁着 |
| 最短思考时间 | chess **2600** / codenames 1600 / cakeduel 1400 / pictionary 1200 | 从"轮到她"算起的总时长，不是额外延迟（大脑本身要 1~1.5s） |

**质疑静默是"等一会儿再来"而不是"跳过"**：跳过的后果是她一直不动，玩家会以为她卡了。

### ★ 质疑静默：横幅时长 ≠ 交互恢复（2026-11-15 第三次修正）

这个数改过三次，每次都是同一个错误换了个形式：**拿某个"看起来是结束"的东西当结束了**。

| 值 | 依据 | 错在哪 |
|---|---|---|
| 3600 | "前端 ≈4000，留点余量" | 3600 < 4000，是提前不是余量 |
| 4400 | 常量 `1000 + 3000 + 400` | 漏了「胜负」「第 N 局」两段 `BANNER_DURATION 2000` |
| 7800 | 实测横幅 7778ms | 那只是**视觉**结束 |
| **11500** | `PRE_REVEAL_PAUSE 1000 + 客户端看门狗 10000` | — |

**关键区别**：揭示期间 `activeEffect != null`，`GameScreen` 用它禁用手牌
（`C = l || !s || !v || R || u != null`）。effect 没清掉，玩家点不了，
我们推指令就是在"前端还没收尾"的中间态改局面 ⇒ 界面停在旧状态、必须 F5。

而 effect 什么时候清掉，**不由横幅决定**。前端编排是：

```
await banner("challenge")                  // 「质疑！」
await sleep(PRE_REVEAL_PAUSE 1000)
revealPileCards(...)
await kNe(effect)                          // ← 等 art() 来 resolve
await sleep(REVEAL_HOLD 3000)              // 「失败/胜利」
banner(boutEnd)                            // 「第 N 局」
```

`art()` 由翻牌组件 `or()` 排定：`(张数-1) * FLIP_STAGGER(400) + 220`。
**但它有一行早退 `if (!e || n === 0) return;` —— 牌堆为空时根本不排这个定时器**，
于是没人 resolve，只能等 bridge 自带的 10 秒看门狗：

```
[ChoreographyBridge] Watchdog: animation timed out after 10000 ms — force-completing
```

这句出现在用户控制台里（2026-11-15 截图）——是实测，不是推断。

**所以静默取客户端最坏情况 11500**。听起来长，但那段玩家自己也被禁着手牌，
本来就操作不了；而且台词已经提前播出（`onCardReply` 改成先说话再等落子），不是死寂。

**这一课的有效判据**：不要问"动画看起来多长"，要问**"玩家什么时候能再次操作"**。
前者靠眼睛，后者有明确信号（手牌 cursor / `activeEffect`）。

### ★ 静默必须排在"轮到她"之前（2026-11-14 真机死锁）

顺序错了会死锁，而且现象极具误导性：

```
质疑揭示那一刻：phase=attack，attackerIndex 还是**上一回合的值**
  ⇒ 算出 actor=玩家 ⇒ 轮不到她 ⇒ return
  ⇒ 静默分支根本没进 ⇒ 没有任何"结束后重判"的排程
  ⇒ 上游也不再推帧 ⇒ 她永久不动
```

界面上手牌 `cursor: not-allowed`（玩家也动不了），日志只有一句
"没轮到她（phase=attack attackerIndex=0）"——看着像判定逻辑错，
其实是**这一刻的帧本来就是旧的**（新一轮的 `attackerIndex` 要等揭示动画之后才重算）。

所以：静默检查提到 `isAgentTurn` **之前**，静默结束**无条件重判一次**。

### ★ 发指令前还要二次兜（`afterRevealQuiet`）

只在 `drive()` 入口挡是不够的。真实路径里她这一手的回复**可能早就在路上**
（动画前就问过大脑），reply 回来时只判 `version` ⇒ 正好在揭示动画里把牌打出去。
后果不只是抢跑：前端此时 `activeEffect` 禁用交互、动画自己在改视觉状态，
指令挤进去容易把过渡顶掉 —— 表现成"卡在 Nori 正在想"，而日志上是"已发出"。

`afterRevealQuiet(Runnable)` 在真正执行前再查一次剩余静默，不够就再排一轮
（可重入，因为剩余时间会变：同一帧可能又检测到一次质疑）。

**`afterRevealMs` 有硬下限**：`revealMs(raw)` 配得比 11500 小会**自动抬上来**。
调大永远安全（最多显得在思考）；调小是破坏性的。别指望人记住这个数——
IDEA 的 VM options 里配过 3000、4400、7800，三次都不够。

### ★ 发指令前还得再看一眼 head（2026-11-15 真机）

`head` 是**问大脑那一刻**的快照，而她这一想就是 1~2 秒。实测 **353ms 内**
局面就推进了（v=23 block → v=24 review，`blockingClaim` 已被填上）。此时两条路都是错的：

- 拿旧 `head` 发 ⇒ 上游期望新版本，**静默丢弃**（不报错、不回 ack）
- 拿新 `head` 发 ⇒ 相位已经变了，等于把过期动作硬塞进去

⇒ 唯一正确做法：**丢弃这条并按最新局面重判**。

只判 `isStale(version)` 拦不住——`turnVersion` 只在"轮到她"时写入，
而 v=24 这类"推进了但不轮到她"的帧不会更新它。

现象：她说了话、日志写"已 发出"，**牌面却没动**，而日志里一切正常。
配合 `tools/check-dispatch-acks.js` 才能分辨"发了 / 被丢了 / 根本没发"。

### ★ 局面键名因卡带而异

| 卡带 | `runtimes[].state` 里的局面键 |
|---|---|
| chess | `gameState` |
| **cakeduel** | **`game`**（顶层键是 `config / game / settings / tutorial / lastError`，**没有 gameState**） |

集中定义在 `GameStatePatcher.STATE_KEYS`，patcher 与挂载读取共用。
匹配按段且**长键优先**：`/gameState/phase` 不能被 `game` 先命中成 `pointer="State/phase"`。

蛋糕开局推的 patch 是 `[/config, /game, /settings]`，一个 `/gameState` 都没有 ——
只认 gameState 的话，她会**整局不动**，而日志只说"这一帧也没带 gameState"，
看起来像上游没发数据。

### ★ 判断"该谁动"别信界面文案

界面「Nori 正在进攻」指的是**她那一方发起了进攻宣言**，不是在说该谁操作。
`nX()` 里 `attackerIndex = _n(上一轮赢家)` —— 赢家转防守、**输家成为新攻击方**。

客观信号是**手牌 `cursor`**：`not-allowed` = 玩家不能出牌 = 轮不到玩家。
排障时把 `attackerIndex` + `players`（手牌数/蛋糕数）一起打出来对照，
别只打一句"没轮到她"。

**延迟之后必须重新校验**：等 2.6 秒的这段时间里局面可能已经变了
（玩家抢先动了、上游推了别的 transition）。所以发之前要比一次 `version`，
过期就丢弃——否则会发出一个基于旧局面的动作。

**实现注意**：延迟用 `Mono.delay`，**不能用 `Thread.sleep`**——这个调用在 `SessionLoop`
线程上，睡一下就冻住整条会话（台词、音频都停）。

**单测**：`setPacingEnabled(false)` 关掉闸门（否则每个用例都要真等 2.6 秒）。
生产环境永远开着。

## 0.5 · 真实帧形状（**实测 2026-10-31，别再猜**）

这一段是用 golden 逐字段核对出来的。**猜错任何一处，现象都是"她完全不动、日志里一片安静"**，
而原因根本看不出来。四个坑全是这么来的。

### `runtime_transition`

```
msg 顶层：  type / worldId / cartridgeId / version / transition
transition：actor / cmd / patches / events        ← 这里**没有** version
```

| 字段 | 正确位置 |
|---|---|
| `version` | **msg 顶层** `msg.version`；`transition.version` 是 **null** |
| `gameState` | `transition.patches[].value`（`path` 为 `/gameState`） |

### `cartridge_mounted`

```
msg 顶层：  type / worldId / cartridgeId / transition / runtimes
runtimes[0]：visibilityFenceId / headVersion / visibleVersion / state
state：    settings / gameState / drawOffer / takebackRequest / tutorial / …
```

| 字段 | 正确位置 | 踩过的坑 |
|---|---|---|
| `playerSide` | `runtimes[0].state.settings.playerSide` | **不在** gameState 里，也**不在** msg 顶层 |
| `headVersion` | `runtimes[0].headVersion` | **没人读它** ⇒ head 一直是 null ⇒ 所有指令都发不出去 |
| `gameState` | `runtimes[0].state.gameState`，但**实测是空对象** `{}` | 挂载时没有局面，要等 `game_started` 的 patch |

### chess 的 `gameState`

```
{fen, pgn, turn, phase, status, fullMoveNumber, halfMoveClock,
 isCheck, isCheckmate, isStalemate, isDraw, isInsufficientMaterial,
 isThreefoldRepetition, winner, moveHistory, startFen, openingMatch}
```

- **没有 `settings`**（所以 playerSide 绝不能从这里找）
- **`moveHistory` 是数组**（元素可能是 `{san}` 或纯字符串）

### ★ 最容易炸的一条：`text()` 不能读数组

```java
// ❌ ArrayNode.asString() 直接抛 JsonNodeException
String recent = text(gameState, "moveHistory");

// ✅ 按数组读
JsonNode mh = gameState.get("moveHistory");
if (mh != null && mh.isArray()) { ... }
```

这个异常会**打断整条 `observe`**，而 `SessionRuntime` 原来把它吞成 `debug` ⇒
日志里什么都看不到。现在 `GameEvents.text()` 对数组/对象一律返回 null（防御），
并且驱动异常改成 `warn`（可见）。

### 另外两条兜底

- transition **不带** `/gameState` 时（纯事件帧），沿用上一次缓存的局面；
  否则所有判定会在"纯事件帧"上直接放弃。
- 挂载消息里**带了非空** `gameState` 时要立刻收下（chess 是空的，但别的卡带可能给）。

---

## 0.6 ★ 局面增量：`patch` 必须**应用**，不能只认整块 `/gameState`

**这是 cakeduel「她完全不动」的根因（2026-11-01）。**

上游推进局面有两种粒度，而且**不同卡带不一样**：

| 形状 | 例 | 谁这么推 |
|---|---|---|
| 整块替换 | `{op:"replace", path:"/gameState", value:{…完整局面…}}` | chess（实测） |
| 整块替换（**键名不同**） | `{op:"replace", path:"/game", value:{…}}` | **cakeduel**（实测 2026-11-14） |
| 细粒度增量 | `{op:"replace", path:"/gameState/phase", value:"block"}`、`/gameState/players/0/hand` | 可能出现在任何卡带上 |

旧实现只认 `path == "/gameState"` 或 `endsWith("/gameState")` ⇒ 遇到第二种**一个字段都拿不到**
⇒ 快照一直是 null ⇒ 所有判定直接放弃。而日志只会说一句"这一帧没有 /gameState"——
看起来像上游没给局面，其实是**我们没接住**。

**2026-11-14 更正**：这条原先写"cakeduel 推 `/gameState/phase`"——**错的**。
抓帧实测 cakeduel 的局面键叫 **`game`**（顶层键 `config / game / settings / tutorial / lastError`），
开局推的是 `[/config, /game, /settings]`，**一个 `/gameState` 都没有**。
所以问题不只是"整块 vs 增量"，还有"键名各不相同"。
现在键名清单集中在 `GameStatePatcher.STATE_KEYS = [gameState, game]`，
patcher 与挂载读取共用一份，匹配按段且**长键优先**
（`/gameState/phase` 不能被 `game` 先命中成 `pointer="State/phase"`）。

**现在**：`GameStatePatcher` 按 JSON Pointer 把 patch **应用到缓存快照**上
（整块替换 / 子路径 `replace` / `remove` 都支持；数组下标越界**不扩容**，宁可这条落空），
`drive()` 只读缓存。两种粒度都吃得下，日志也变成 `局面增量 N 条 → [paths]`，
一眼看出上游推的是什么。

### 为什么不照抄 JS 的 `Object.assign`

JS 对子路径的处理是"值是个对象就浅合并进 `this.gs`"——它**根本没解析 pointer**，
`/gameState/players/0/hand` 会被合并到错误的位置。那是权宜之计，不是意图。
而且它不支持 `remove` ⇒ "牌从手牌里消失"永远残留在快照里，手牌越算越多。

---

## 0.7 ★ 四个卡带的真机验证状态（2026-11-14）

| 卡带 | 局面键 | 真机验过 | 备注 |
|---|---|---|---|
| `chess` | `gameState`（整块） | ✅ 完整一局 | 挂载即驱动 / 换边 / 指纹去重都验过 |
| `cakeduel` | **`game`**（整块） | ✅ 完整一轮 + 质疑揭示 | 揭示静默 **11500ms**（覆盖客户端看门狗），见「质疑静默：横幅时长 ≠ 交互恢复」 |
| `codenames` | `gameState`（整块） | ✅ 提示→猜中 | 见下 |
| `pictionary` | `gameState`（含画布 PNG） | ✅ 带图猜词 | 她真的看懂了图（`img=yes`） |

### `codenames` 的实测链路

```
我高亮「王后」「金字塔」→ 点 Send guess（数量自动=2）
   ↓  上行 submitClue {word:"埃及", count:2}
v=2 局面增量 1 条 → [/gameState]
轮到她 cart=codenames 提示「埃及（2 个）」head=2 可选 27 个
   ↓  大脑：acts=["cell:6","cell:20"]
submitGuess cell=6 → 金字塔 → result: AGENT（猜中）
她的话：「埃及的话，金字塔肯定有呀。塔也沾一点边，Nori猜这两个哦。」
```

**`可选 27 个` 不是格子数**：25 个未翻开的格子 + `end` + `clue` = 27。
她猜完主动收手（`endTurn`），回合干净交回。

### 一个 headless 下的 UI 坑（不是我们的 bug）

森林寻宝给词界面的「数量」是个 Radix combobox：`.click()` 和真实鼠标点击都**不弹层**
（DOM 里查不到 `role=option`，`data-radix-popper-content-wrapper` 数量为 0）。
但**点宝箱卡片会按高亮数自动填数量** —— 所以走"点卡片 → Send guess"这条路即可，
不必去点那个下拉框。

---

## 0.8 ★ 碰 SpeechQueue 的调用必须在 loop 线程（我把卡带弄死过一次）

`onSpoken.accept(reply)` 看着只是"说句话"，实际动的是 `SpeechQueue` —— **loop 独占资源**。

2026-11-15 为了"揭示期别整段哑着"，我把它从 `loop.run(...)` 里挪到外面。它于是跑在
`reactor-http-epoll-*` 上：

```
game: 大脑失败 cart=cakeduel :
  java.lang.IllegalStateException: SpeechQueue 只能由属主线程 [nori-loop-main] 访问，
  当前线程是 [reactor-http-epoll-4]
```

异常没有停在原地，而是冒到 `subscribe` 的 error 分支 ⇒ `fail()` ⇒
**这一回合一条指令都没发** ⇒ 她永久不动 ⇒ 必须 F5。

**判据**：日志里出现 `SpeechQueue 只能由属主线程` **就等于** 那个回合废了，
不用再往下找别的解释。时间线也吻合：重启后第一次出现即是第一次卡死。

现在的写法（提前说话但不跨线程）：

```java
if (reply.hasLines()) {
    loop.run(() -> onSpoken.accept(reply));   // 排队，不阻塞
}
scheduleAfter(wait, () -> loop.run(() -> { ...落子... }));
```

六处 `onSpoken` 全部核对在 loop 内。测试 `speaksOnLoopThread` 用"进出置标志"的
假 loop 钉住线程归属 —— 用 `Runnable::run` 那种同步直跑的装配**测不出来**。

## 0.9 ★ 失败必须主动重试（等"下一帧"是个陷阱）

原 `fail()` 只清 `askedAt`，等下一帧重问。但**局面静止时上游根本不推帧**
（实测：`大脑失败` 之后日志再无新的 `v=xxx`）⇒ 一次失败 = 永久卡死。

现在按 1.5s / 3s 重试两次，超过就停（确定性失败重试没用），
"轮到她"时清零计数。测试 `retriesAfterBrainFailure` 钉住这条。

## 0.10 ★ 一种"前端自己僵住"的卡死（发行包问题，driver 无解）

真机上出现过：

| 信号 | 值 |
|---|---|
| `game` | `{phase:attack, attackerIndex:0, gameEnded:null}`（前端与 Java **完全一致**） |
| 按前端自己的规则 `Bs` | `0` ⇒ 该**玩家**动 |
| 界面文案 | 「Nori 正在进攻」（=`isMyTurn === false`） |
| 手牌 `cursor` | `not-allowed` |

同一份局面，前端规则算"该玩家动"，它自己却禁用了手牌 ——
前端的 `isMyTurn` / `legalActions` 与 `runtimeState` 不同步。

### 机制（2026-11-15 读 bundle 定位，不是猜的）

`NormalApp` 里 `CakeDuelController` 的 `onTransition` 是这样的：

```js
e.onTransition(({ version: i, transition: s, prev: o, next: a }) => {
  (async () => {
    const f = await (this.prePresentedByVersion.get(i) ?? Promise.resolve(YNe));
    this.prePresentedByVersion.delete(i);
    if (l === r && (this.syncState(d), await this.applyPostPresentEffects(...), ...))
```

**`syncState`（也就是 UI 拿到新局面）排在 `await f` 之后。**
而 `f` 来自 `onHeadTransition` 里的 `waitForPrePresentedPacing(...)`，后者里有：

```js
const i = this.buildChallengeBoutEndBanner(e);
i && (await sS(i), ...)     // sS = 入队一条 banner，等它被「推进」才 resolve
```

`sS` 的 Promise 只有在 **UI 组件调用 `advanceBanner()`**（`BANNER_DURATION` 到期）时才 resolve。
所以链路是：

```
banner 没被渲染/推进  ⇒  sS 永不 resolve  ⇒  f 永不 resolve
  ⇒  onTransition 的 async 体卡在 await
  ⇒  syncState 永不执行  ⇒  UI 停在旧局面（isMyTurn/legalActions 都是旧的）
  ⇒  玩家点不了；driver 按新局面算"该玩家动"所以也不动
  ⇒  死锁，只能 F5（重挂时 attach 里那句 syncState 会补上）
```

**为什么 banner 会推不动**：先出现
`[ScreenContainer] Missing screen config for cakeduel:game:N` →
`[CakeDuelController] Destroyed` → `Attached`。窗口容器在 instanceId 与 screen 配置
对不上的那一瞬间渲染成 `null`，banner 组件不在树上，自然没人 `advanceBanner()`。

### 我们做了什么 / 没做什么

- **没改**发行包（那里一行都不能动）。
- 能做的只有：把死锁**认出来**，别在 driver 侧瞎改。判据：

```
frontendSaysPlayerTurn == true  但  uiTurnText 不含"你的…"
```

`node tools/cake-doctor.js` 一条命令就能读出这组信号。它会给"前端自己僵住"这个结论。

- **别只看截图**：我曾把"手牌看着是亮的"当成可操作，实际 `cursor` 是 `not-allowed`，
  白绕一大圈。判据要看 `handCursor`。
- 另测：**Esc 回桌面再进卡带会丢掉当前对局**（回到难度选择页），不能当缓解。
- **F5 是有效的**：局面在服务端，刷新只是重挂前端；实测刷新后立刻恢复
  （`cursor=auto`、合法动作齐全、比分与手牌都在）。

---

## 0.11 ★ 分析芯片报文要清洗（"原样透传"的唯一例外）

`ArcadeWebSocketProxy` 的铁律是**文本帧原样转发、不 parse 不 stringify**。
但 `manifold.chip.*` 这三个通道必须破例，因为上游和客户端的 schema 不一致，
而客户端是 `.strict()` 校验：

```
[arcade/client] Invalid payload for event channel "manifold.chip.status.result":
[{ "code": "unrecognized_keys", "keys": ["scanCount"], "message": "Invalid input" }]
```

后果不是"少显示一个字段"：监听器抛错 ⇒ 这次请求的 Promise **永不 resolve**
⇒ 界面卡在「解压中」。同一现象在旧 Node 版也踩过（那边有 `sanitizeChip`）。

Java 侧的处理是 `gateway/ChipPayloadSanitizer`，由
`ArcadeWebSocketProxy#rewriteIfChip` 挂在**下行文本帧**上：

- 只处理 `manifold.chip.status` / `.status.result` / `.status.changed` / `.scan.result`；
- 其余帧一个字节都不改（有测试钉着：局面报文、`dispatch_ack`、别的 `event` 都不许动）；
- 解析失败 / 脏数据一律返回 `null` ⇒ 原样转发，**绝不因为清洗失败而丢帧**；
- 干净的报文不重写（重写会改字段顺序，能少动就少动）。

schema 依据是旧 Node 版验证过的那份：
`status*: {capacity>0, heat>=0, coolEveryMs>0, nextCoolAtMs?>0, serverNowMs>0}`、
`scan.result: {kind: readout|unsupported|fried, text}`。

> **判据**：以后再遇到"某通道报 unrecognized_keys"，先看是不是**本地 exe 多带了字段**。
> 不要改客户端、也不要把整个 WS 改成"过滤所有未知字段"——那会让局面报文也处于风险中。

---

## 1 · 国际象棋（`chess`）

**怎么判"轮到她"**：`gameState.fen` 解析出来的 `turn` 与她的颜色一致。
她的颜色 = 玩家颜色（`settings.playerSide`）的**反面**。

**必须同时满足**（任一不满足就返回空）：
1. 有合法 `fen`；
2. `turn` 是她的；
3. `status` / `phase` 不是终局（`checkmate`/`ended`/`draw`/`resigned`…）；
4. 她**还有棋可走**（将死/逼和时不问，省一次推理）。

**要点**
- 走法生成靠自研引擎，正确性由 **perft** 证明（初始局面 4 层 197281、Kiwipete 3 层 97862）。
- `desc` 必须是 `SAN (from→to)`；大脑靠 SAN 理解棋，靠 `id` 回填动作。
- 合法走法只列前 80 条，但 `parseId` **认得全部**——截断不等于非法。
- 升变要带 `promotion` 字母（`q`/`r`/`b`/`n`）。

**易错点**
- 方向搞反（她执哪方 vs 现在轮到谁）——`ChessPosition` 的方法特意叫 `turnIsWhite()` 而不是 `sheIsWhite()`。
- 忘了剔除"自己王被将"的走法 → perft 立刻对不上。

---

---

## 1.5 · 非走子类请求（悔棋 / 和棋）—— 通道归我们，决策归 LLM

**事件**：`request_takeback`（求悔棋）、`draw_offer`（提和）。
**应答命令**：`respondTakeback{accept}` / `respondDraw{accept}`。

### 为什么必须问 LLM

答不答应是**人格决策**，不是规则决策——取决于她跟玩家什么关系、当前谁占优、她心情如何。
硬编码 `always accept` 就把这个角色毁了。

**关键在于：这不用改 25503。** `n_llm.js#gameTurn` 完全通用：

```js
const g = String(body.game || 'game').slice(0, 24);   // 任意字符串，不校验
```

`game` 只是个标签，`legal` 是自由列表。所以悔棋应答**就是一次普通的 `/game-turn`**，
只是 observation 换成"他点了求悔棋"、legal 换成 `[{accept, refuse}]`。

已实测（2026-10-31）她回：

```json
{"ok":true,"actions":["accept"],
 "lines":["唔...悔棋呀，那好吧。","不过下次Nori可不一定让着你哦。"],
 "emotion":"doubtful","reason":"他主动求悔棋，让一步也无妨"}
```

`reason` 是她自己的判断，不是我们写的 if/else。

### 三条实现约束

1. **与走子互斥**：处理了 meta 就 `return`，同一个 transition 不能既应答又走子（局面会被推两次）。
2. **只认明确 accept**：`actions` 里没有 `accept` 就一律按拒绝。拒绝不改变局面，是更安全的默认。
3. **嵌套事件也要认**：cakeduel 的事件会被 `engine` 包裹，用 `GameEvents.type()`（内部 flatten）。

### 已知的风险点（未验证）

- `request_takeback` 的**真实 payload 形状未知**。文档只说 exe 里有这个串（`@65157233`），
  全量日志里出现过 1 次。现在的实现**只依赖事件类型**、不读 payload，所以形状未知也不影响应答——
  但如果它带了"哪一步"之类的参数，我们没法回显给她。
- **`history_rewound` 之后要重算局面**：悔棋生效后上游会推进局面，我们的 `lastStates` 靠
  `transition.patches` 更新，所以会自动跟上；但如果上游**不广播**新 gameState，本地 fen 就会脱节。

## 2 · 森林寻宝（`codenames`）

**怎么判"轮到她猜牌"**：
- `history` 最后一条**未结束**（没有 `endedBy`）；
- 且给词方**不是她**（`clueGiver` 是玩家）。

**提示词从哪来**：`history[].clue`（上游权威记录），不自己另记一份——提示词是玩家发的上行命令，我们没拦。

**要点**
- `maxActions` 是 **9**（一次能连猜多张），但实测通常只猜 1~2 张。
- 动作 id：`cell:N`（翻第 N 格）/ `end`（收手）/ `clue`（顺带给词）。
- **猜完必须 `endTurn` 收手**：本地对手会在"仍是她的回合"时替她连猜，而且它**读得到答案**。
  所以只要猜了牌、她又没主动选 `end`，我们**自动补一个** `endTurn`。
- `clue` 但没给词 ⇒ **跳过该动作**（曾用「诺莉」兜底，那是假 AI 的占位词，一触发玩家就以为假 AI 又活了）。

**易错点**
- `bystanderMarks` 每格只有两个槽，会互相覆盖 ⇒ 判"连续踩浆果"要**逐次累加事件**，不能只看终态。

### 「她给提示词」（已实现，2026-11-01）

`whoseTurnToGive` 指向她时**不能再跳过**——跳过就意味着这一轮永远不动。
现在走 `CodenamesClueSpec`：把 `key` 地图摊给她看，让她出 `{word, count}`，
然后发 `submitClue`。

**★ 取哪一侧的 key：`key[她]` 的 `AGENT` 项 = 他要找的宝箱**

这处语义**和直觉相反**，是 JS 里用户当面定过的（原话：「她给不给提示由**我的**剩余宝箱决定」）。
直觉会以为那是"她自己的宝箱"——**按直觉改就是错的**。
推论：这一侧没有 `AGENT` 项 ⇒ 他没得找了 ⇒ **她不必给词**，直接返回 null 让回合过去。

**三条实现要点**

1. **信息不对称必须写清**：observation 里画出整张 5×5 地图（★=要他猜的、X=怪兽、
   `（已翻开）`），并反复强调"他屏幕上**没有**这些标记"。不说这句，模型会默认"他都看见了"，
   于是给一个指不到目标的词。
2. **发出去之前本地先校验**（复刻引擎 `_validate_clue`）：非字符串 / **含空白或数字** /
   **词在棋盘上**（大小写不敏感）都会被引擎拒，被拒的表现是"这一轮白给"（不报错也不推进）。
   不合法就换兜底词（`词语/东西/事情/…`，与 JS 的 `CODEX_FALLBACK_CLUES` 同表）。
   ⚠ 兜底词**不能**用「诺莉」——那是本地假 AI 的占位词，玩家看到会以为假 AI 又活了。
3. **她没给 `clue` 字段就不发**：这只是一个可选动作，硬编一个词比跳过更糟。

**待真机确认**：她是哪一侧（`A`/`B`）。取值顺序 `gameState.agentSide` → `-Dnori.codenames.agentSide`
→ 默认 `B`。key 里没有这一侧时会**放弃**（而不是拿另一侧的图去给词——那会把怪兽指给他，直接输）。

---

## 3 · 蛋糕对决（`cakeduel`）

**怎么判"轮到她"**：看 `phase` 推出的**行动者**是不是她。这是四个卡带里最容易写错的一处：

| 相位 | 行动者 | 说明 |
|---|---|---|
| `attack` | 攻击方 | |
| `block` | **被攻击方**（`1 - attackerIndex`） | 是他要格挡，不是攻击方 |
| `review` | 攻击方 | 回应对面的格挡 |
| `pick` | `pickPhaseEffects[0].player` | 两边都可能挑，**不能按攻击方算** |
| 其它 | -1 | 没人该动 |

**要点**
- 卡牌：`wolfy` **不能宣称**（ARG 剧情节点）；`defender` 只挡物理、`scientist` 只挡魔法。
- 格挡可选牌要**按伤害类型匹配**（`attackType`）。
- `pick` 相位**没有 pass**（必须挑一张）。
- 动作映射：`claim:i` → `play.action.{type:"claim", handIndices:[i], claim:<牌名>}`；
  `i` 是**手牌下标**，不是牌表下标（容易混）。
- 一次只取**第一个**合法 id（多给会连发两个动作搞乱相位）。

**易错点（JS 里改出来的两条，不要"简化"回去）**
- `block` 相位过牌 → 回 **attack**，不是 `review`。写错会让 actor 算错 ⇒ 我方漏补位 ⇒ 整局卡死。
- `challenge` → 直接 **bout_end**，不存在"挑战完接着 attack"。

### ⛔ special 卡：**整块剔除**（已实现 2026-11-01）

卡池里有一组特殊能力牌：`priest` / `angel` / `baacrates` / `quartermaster` / `oracle` /
`summoner` / `agent_u` / `pierrot`。它们不是"攻击 1 点"这种普通效果，而是改规则的
（召唤额外牌、预言对方手牌）。

**官方自己没开这套**（exe 里 sleep 掉了），所以实战中根本不会出现。
`91_roadmap.md` 已写明「⛔ special/promo 全套 已锁定不做」，`96` 写「special 整块剔除」。

**我们抄 JS 表时把三条 bug 一起抄来了**（`80_bug_registry.md`）：

| ID | 内容 |
|---|---|
| B-006 | 格挡条件写成 `atkType === 'all_types'`，应为 `meta.blockType === 'all_types'` |
| B-007 | `priest` / `angel` 应是 **blocker**、`baacrates` 应 **unclaimable** |
| B-008 | 漏 `claimBlacklist` 过滤（witch 的 `name_and_blacklist`） |

**为什么当年它们会"真能打出来"**：这几张在表里写成 `attack: 0`（不是 `null`），
而可宣称判据是 `attack != null` ⇒ 它们变成"可宣称的 0 伤牌"。
⚠ 注意：**不能**用"JS 里就是这么写的"给它们翻案——那份表本身带 bug（B-006/7/8），
不构成"意图"。

**现在的处理**：`CakeduelRules` 里这 8 张（连 `robot`）一律 `("special", null, null)`——
不可宣称、不可格挡。不去逐条修，因为默认不开，修了也没收益，还会留下"修了一半"的状态。
测试 `specialCardsAreExcluded` / `normalCardsUntouched` 把两侧都钉住，
防止以后有人"顺手把它们改回 0 伤可宣称"。

---

## 4 · 你画我猜（`pictionary`）

**怎么判"轮到她"**：`roles.guesser == "agent"`。没有 `roles` 字段时**保守判定为不猜**（宁可不动，不抢玩家回合）。

**触发点是上行**：笔画来自玩家的 `submitStrokeBatch` 命令，上游**不会**为它广播局面变化。
所以要给 `browser.receive()` 加旁路观察，攒进 `PictionaryBoard`，然后**停笔去抖 700ms** 再看图。

### ★ 去抖必须是"重置定时器"，不是"距上次够久就问"（2026-11-01 修）

玩家画一笔会分**多批**上行，批间隔常常 > 700ms。旧写法在每批到达时判一次
"距上次问超过 700ms 了吗"：

- 画到一半就问一次 ⇒ 拿到半成品；
- 玩家**真正停笔**那一刻不会再有笔画帧 ⇒ 再也不触发 ⇒ 观感是"她猜到一半就没动静了"。

现在每次来笔画都**重排**一个延迟任务（令牌自增，醒来发现令牌变了就作废），
停笔满 700ms 才问一次。另外：

- **看图期间又来笔画** ⇒ 记 `picDirty`，她回来后再看**最终画面**一眼
  （不补这一眼，她永远停在"第一眼看到的那张"，越画越对不上）；
- **同一时间只允许一次在飞**（`picBusy`），否则会连发两个猜测；
- 新一局要清掉 `lastPicGuess` / 去抖状态，否则同一张图在新局里给同样答案会被当"重复"挡掉。

**要点**
- 渲染 256×256：底色是**纸色 `#EDE3CB`**（不是白色！前端橡皮画的就是纸色），
  笔刷半径 `clamp(round(width/400·S/2+1), 1, 9)`，相邻采样点**必须插值**。
- 一笔没画 ⇒ **不发请求**（空白画面猜出来必然是瞎猜）。
- 回复的答案在 **`clue.word`**（不是 `actions`）；`clueMode=true` 在这里的含义是"答案写进 clue"，
  与森林寻宝的"给提示词"**同名不同义**。
- 同一个词不重发（她会对同一张图连给同样答案）。

**易错点**
- 旁路观察必须放在 `toUpstreamFrame` **之后**（frame 已复制字节）；
  直接在 `WebSocketMessage` 上读文本会消费 payload，导致转发出去是空的。
- 上行帧很密（画画时每秒几十帧）⇒ 先用便宜的 `contains` 预筛，只有笔画帧才排进 SessionLoop。

---

## 共同的两个防呆（不是优化，是正确性）

1. **同一 `version` 只问一次**：上游按连接数广播 3 份（Q27），我们也会重连——不去重她会连走三步。
2. **没有 `headVersion` 就不发**：`expectedHeadVersion` 不对时上游**静默丢弃**（不报错、不回 ack），
   "她为什么不动"会变成查不出原因的谜。

## 报文形状：两种 dispatch 不一样

| 发送方 | 报文 |
|---|---|
| **玩家** | `{type, cartridgeId, actor:"player", requestId, expectedHeadVersion, cmd}` |
| **我们（agent）** | `{type, worldId, cartridgeId, actor:"agent", visibilityFenceId, cmd, expectedHeadVersion, requestId}` |

依据：玩家的是 golden 实测，agent 的是 `nori_game.js#sendAgent`。**两者不同这点很容易漏**。

## 开关

默认**关闭**，`-Dnori.game.driver=on` 打开。这条链路会替她往上游发命令，判错就是污染对局。

## 未验证 / 待校准

| 项 | 状态 |
|---|---|
| `chess` / `cakeduel` / `codenames` 的 `gameState` 字段名 | 从 JS 源码推，**未用真实帧核对** |
| `cakeduel` 的局面到底走整块还是子路径 patch | 已改成两种都吃（`GameStatePatcher`），**待真机看 `局面增量` 那行日志确认** |
| `pictionary` 的 `roles/guesses/pinyin` | 已实测 `roles` 在 `round` 里；其余仍未核对 |
| `submitStrokeBatch` 的封装（`cmd.batch` vs 顶层 `batch`） | 两种都试了，**未确认** |
| 整条驱动链路的真机效果 | `chess` / `codenames`(猜牌) ✅ 真机跑通；`cakeduel` / `pictionary` **未验证** |
| 寻宝「她给提示词」 | ✅ 已实现（`CodenamesClueSpec`），**待真机确认她属于哪一侧（A/B）** |
