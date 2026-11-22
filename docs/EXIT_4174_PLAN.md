# 脱离 4174（游戏本体 exe）：还差什么、按什么顺序删

> 只读调研的产物。**没有改任何代码**，所有结论都带可复查的文件:行号或实测命令。
> 上一份端口史见 `docs/EXIT_4173.md`（4174 是 `Nori.Web.noai.exe`，靠 `PORT` 环境变量决定端口；
> 不设 `PORT` 它会去听 4173，别反推）。
>
> 目标状态：`浏览器 → 4183(Java) → 全部自己答`，4174 与 wine 彻底不需要。
> 权威口径见 `docs/HANDOFF.md:208-237`（四步），本文档是第四步的施工图。

---

## 0 · 结论（TL;DR）

- **架构已经脱离，数据还没脱离。** 握手、静态资源、WS 通道、两个游戏的状态机都已本地化；
  欠的是**桌面内容**（6 类工件通道一条都没实现）和 **facts 的落地与推送**。
- 真正的阻塞项只有两个 P0：
  1. **工件通道缺失**（`manifold.artifacts.request` / `.fetch` / `manifold.command.request`）——
     邮件、文件、消息、浏览器页、桌面 app 注册表全部从这条通道来，没有它桌面是空的。
  2. **facts 恒空且没有增量推送**（`manifoldState()` 硬编码空对象；`transitionMessage` 不带 patches）——
     就算解锁条件写好了，前端也永远认为"什么都没解锁"。
- 这两个都**不是大工程**：数据源 `WorldPack` 已经把世界包扫过一遍（`WorldPack.java:154-202`），
  工件通道是在它旁边加一个"按 type 取列表"的存储；facts 是把 `LifecycleMachine` 的集合接进 snapshot + patch。
- 游戏侧：`chess` / `cakeduel` 有状态机可打；`codenames` / `pictionary` 只有空壳 state，
  删 4174 之前要么补状态机，要么在 UI 上明确"暂不可用"。
- 芯片（`manifold.chip.*`）是**可选的最后一块**，不影响删 4174。

---

## 1 · 现状矩阵

### 1.1 已经完全脱离 4174 的部分（删它不受影响）

| 能力 | 落点 | 判据 |
|---|---|---|
| 开机握手 `ws-ticket` / `entry-status` | `arcade/LocalArcadeController.java` | 本地模式由它应答 |
| HTTP 放行 | `gateway/HttpReverseProxy.java:135-137` | 本地模式只放行上面两条 |
| WS 主通道 + 媒体通道 | `arcade/LocalArcadeWebSocket.java` | `GatewayWebSocketConfig` 按 `ArcadeMode.isLocal()` 二选一 |
| 静态资源（183MB / 2491 文件） | `gateway/LocalStaticHandler.java:30` 起 | `paths.staticRoot` = `./frontend`，未命中才回退反代 |
| 上行帧旁路记账 | `LocalArcadeWebSocket.java:157-165` | 调 `SessionRuntime.observeUpstreamFrame`，2026-11-15 接线 |
| chess 规则 | `arcade/cartridge/ChessEngine.java` | 16 项端到端验收（git 168c7a2） |
| cakeduel 规则 | `arcade/cartridge/CakeduelEngine.java` | 四相位 attack/block/review/pick |

### 1.2 仍然指向 4174 的（删之前必须处理）

| # | 位置 | 内容 | 删 4174 后的表现 |
|---|---|---|---|
| 1 | `contract/NoriPorts.java:51` | `GAME_UPSTREAM = 4174` | 常量成为死值 |
| 2 | `config/ConfigLoader.java:67` | `NORI_GAME_EXE → upstreams.gameExe` | 配置项失去意义 |
| 3 | `config/nori-backend.json:12`、`src/main/resources/config/nori-backend.json:8` | 写死 `http://127.0.0.1:4174` | 同上 |
| 4 | `gateway/HttpReverseProxy.java:96`、`:162` | 未命中全部 forward 给 `gameExe` | 请求 502 |
| 5 | `gateway/ArcadeWebSocketProxy.java:95`、`:135` | WS 反代拼 `ws://127.0.0.1:4174` | 连接失败 |
| 6 | `arcade/ArcadeMode.java:67-75`、`:108-132` | 未设开关时 **TCP 探测**上游，连不上才本地 | 探测恒 false ⇒ 恒本地（行为正确，但每次启动白等最多 800ms、日志噪声） |
| 7 | `tools/start-all.sh` 顶部注释 | 4174"只打印命令，手动起" | **已经是这样了**，脚本不用改 |

> 注意第 6 条是好消息坏消息一体：删掉 4174 后**默认就会走本地**，
> 但"靠探测决定架构"这件事本身该退休——显式 `on` 更适合，见 §3 步骤 1。

### 1.3 已经接线、但行为不完整（最容易被误判成"已经好了"）

| 能力 | 现状 | 缺口 |
|---|---|---|
| `client.emitFact` | `SessionRuntime.observeUpstreamFrame` 能收到并写进 `LifecycleMachine`（`:1129-1160`） | 但 `CartridgeRuntime.dispatch` 对无引擎卡带直接 `committed:false`（`CartridgeRuntime.java:126-129`）⇒ **回执是失败的**，前端 `fr` 拿不到反馈，QFR 那条会反复重试 |
| 读信 / 下载补偿 | `ArtifactHooks.compensationFacts(...)`（`:171`）会把 `read_fact` / `download_fact` 补进 facts | 补偿只"记 fact"，**不产出工件内容** |
| facts 下发 | 前端从 runtime snapshot 的 `state.facts` 读 | `manifoldState()` 硬编码 `putObject("facts")` 空对象（`LocalArcadeWebSocket.java:522`），且 `transitionMessage`（`:434-441`）只带 `transition`，**没有任何 `/facts/*` patch** |
| 桌面 app 注册表 | 来自工件通道 `artifactType:"app"` | 未实现 ⇒ 桌面只有内置图标 |

---

## 2 · 阻塞项（按依赖深度排序）

### 2.1 P0-A｜工件通道（6 类）完全没有实现

**证据**：全仓 `grep -rn "artifacts" src/main/java` 只命中 `SessionRuntime.java:655-678`（转发模式发 `manifold.artifacts.invalidated`）与 `WorldPack` / `ArtifactHooks` 的注释；
`LocalArcadeWebSocket.dispatch` 的 switch（`:176-195`）里没有工件、也没有命令通道分支。

前端要的通道（`frontend/assets/NormalApp-Cn6agT0F.js`，schema 定义在 1239100 字符附近）：

```
manifold.artifacts.request  {artifactType, where?}   → {ok, artifacts:[{id,type,data,surfacedAt}]}
manifold.artifacts.fetch    {artifactType, lookup_key} → {ok, artifact} | {404|502}
manifold.command.request    {command, payload}        → {ok, result}
```

前端实际请求的 `artifactType`（全 bundle 实测，共 6 类）：

| type | 消费方 | 用途 |
|---|---|---|
| `mail` | `MailScreen-CHwo7Des.js`、`NormalApp`（未读数角标）、`Debug` | 收件箱 / 已发送 / 归档 |
| `file` | `NormalApp`、`TerminalWindow-Hb4yqnNK.js` | 卷内文件、下载 |
| `signal_thread` | `MessengerScreen-BaCtXRiF.js`、`NormalApp` | 会话列表 |
| `signal_message` | `MessengerScreen`、`NormalApp` | 单会话消息 |
| `app` | `SealedVolumeAlert-CLn2CcA9.js` | 桌面应用注册表（含 `read_fact` / `open_emits_fact` / `recover_when` / `tier_order` / `launch`） |
| `browser_page` | `BrowserPageView-drqjbn-z.js` | 内置网页（`meridianpost.com` 等） |

**数据源已经有了**：`content/WorldPack.java` 在启动时把世界包整份扫过，
`mail_artifacts` / `file_artifacts` / `signal_thread_artifacts` / `signal_message_artifacts`
四个数组的 **fact 映射** 已经落成 `artFacts()` / `fileGates()` / `fileDownloads()` / `threadFacts()` /
`threadMsgs()` / `msgFacts()`（`:154-202`）。

差的只是：**原始工件对象没有留下来**。做法（不动既有语义）：

1. 在 `WorldPack` 的 `Acc` 里加 `Map<String, List<JsonNode>> byType`，把四个数组的完整元素按 type 存下来
   （现在只萃取 fact 字段，元素本身被丢掉了）。
2. 新增 `content/ArtifactStore`：`List<JsonNode> list(String type, Predicate<String> hasFact)`，
   按 fact 门控过滤（`ArtifactHooks.artifactTypesFor(fact)` 已有反向索引可用）。
3. `LocalArcadeWebSocket` 增三条命令分支，走同一份 `ArtifactStore`；
   回包形状照前端 schema，`ok:false` 时带 `error`，**不要**回 `unsupported`。

**验收**：本地模式下打开邮件 / 文件 / 消息三个窗口，DevTools 里
`manifold.artifacts.request` 全部 `ok:true` 且条数等于世界包对应数组长度（未解锁的除外）。

### 2.2 P0-B｜facts 的落地与增量推送

三个独立缺陷，缺一条就表现为"桌面什么都没解锁"：

| # | 缺陷 | 位置 | 修法 |
|---|---|---|---|
| B1 | 初始 facts 恒空 | `LocalArcadeWebSocket.java:520-547`（`static ObjectNode manifoldState()`） | 把 `LifecycleMachine` 的 facts 注入 snapshot。当前 `static` + 拿不到会话状态 ⇒ 改成实例方法，用已注入的 `observer`（`SessionRuntime`）暴露一个 `Set<String> facts()` 读口 |
| B2 | fact 变化没有增量下发 | `LocalArcadeWebSocket.transitionMessage`（`:434-441`） | fact 落地时补一条 `runtime_transition`：`transition.patches = [{op:"add", path:"/facts/<key>", value:true}]`，`events` 里放 `factEmitted`（前端靠它触发 `Cw()` 重取 Set，见 `NormalApp-Cn6agT0F.js` 的 `onTransition` 分支） |
| B3 | `client.emitFact` 回执失败 | `CartridgeRuntime.java:126-129` | 无引擎卡带对 `client.emitFact` 直接回 `committed:true, result:{ok:true}`（真正记账已由 `observeUpstreamFrame` 完成，这里只是别让前端以为失败） |

> 为什么必须是 patch 而不是整份 snapshot：前端 `onTransition` 里只在 `factEmitted|factRetracted`
> 时 `replace(Cw(E))`（重取整份 Set），`Cw(t) = hbe(t.getSnapshot())` 读的就是本地 binding 维护的
> `state.facts`。patch 是让 binding 更新的唯一途径。

### 2.3 P1｜`codenames` / `pictionary` 没有状态机

**证据**：`arcade/cartridge/` 下只有 `ChessEngine` / `CakeduelEngine`。
`LocalArcadeWebSocket.initialStateFor`（`:568-575`）给这两者的是"最小合法 state"（`gameState:null` 或空壳），
`CartridgeRuntime.stateless(...)` 的 dispatch 恒 `committed:false`（`:126-129`）⇒ 点了开始也不会动。

删 4174 之前必须二选一：

- **补状态机**（推荐）：照 `CakeduelEngine` 的四件套写 `PictionaryEngine` / `CodenamesEngine`，
  规则从前端 bundle 的 `getLegalActionsForPlayer` 抄行为（`HANDOFF.md:186` 明确要求"行为一致"），
  用 `golden/` 回放验等价（`HANDOFF.md:188-190`）。
- **明确降级**：桌面把这两个图标标灰 + i18n 提示，别让玩家点进去看到卡住的牌桌。

`docs/CARTRIDGE.md:196`（Q26）记录的 `nori_game.js`（2230 行）覆盖范围比这个大：
四游戏 AI、`/game-turn` 调用、pictionary PNG 编码。其中 chess/cakeduel 的规则已被我们的引擎替代，
**真正还没替代的是** pictionary 的笔画渲染数据与 codenames 的 AI 提示词路径。

### 2.4 P2｜芯片通道 `manifold.chip.*`

`gateway/ChipPayloadSanitizer.java` 只在转发路径生效，本地模式一条 chip 通道都没实现。
桌面芯片扫描（`Ret = {"mail","files","preview"}` / `Aet = {"browser","signal","terminal"}` 两组可扫描窗口）
在本地模式下会停在"离线"。

不影响删 4174：芯片 UI 自带降级文案（`chip.offline` / `chip.low_power` 都在这份 bundle 里）。
要补的话是独立一步，且注意 `HANDOFF.md:127-132` 的坑：`manifold.chip.status` 客户端用 `.strict()` 校验，
多一个字段就永久卡在"解压中"——清洗器必须同步。

---

## 3 · 可回滚删除顺序

原则：**每一步之后系统都还能跑**，出问题只回滚这一步。
每步都先在 `-Dnori.arcade.local=on` 下验完，再动默认值。

### 步骤 1｜开关显式化（可回滚，零风险）

- 改：`ArcadeMode` 默认值从"探测"改成显式 `on`（保留 `off` 逃生口 + 保留探测仅用于日志）；
  或最小改动：`src/main/resources/config/nori-backend.json` 里 `upstreams.gameExe` 留空 ⇒ `isReachable` 恒 false（`ArcadeMode.java:108-132` 已处理 null）。
- 判据：启动日志出现 `arcade: 本地实现（…）`，且 `curl -s localhost:4183/api/entry-status` 通。
- 回滚：改回探测 / 把 `gameExe` 填回去。
- 为什么先做这步：后面所有验证都在本地模式下进行，先让"本地"变成默认，免得每次忘传参数（`ArcadeMode.java:23-32` 记的就是这个教训）。

### 步骤 2｜补工件通道 + facts 落地（P0-A / P0-B）

- 改：`WorldPack` 存原始元素 → `ArtifactStore` → `LocalArcadeWebSocket` 三条命令分支；
  facts 三修（B1/B2/B3）。
- 判据：见 §5 的 V1–V4。
- 回滚：这一层是**新增**，把三条命令分支去掉即回到"桌面空"的旧状态，不影响握手与游戏。

### 步骤 3｜补 codenames / pictionary 状态机（或降级）

- 改：新增两个 `CartridgeEngine` + 注册；或桌面灰掉图标。
- 判据：两局都能从开始屏走到结算，`runtime_transition` 的 patch 序列与 `golden/` 一致。
- 回滚：删引擎类即回到 `initialStateFor` 的空壳路径（`:568-575` 仍在）。

### 步骤 4｜砍反代与配置（真正的"删"）

删的顺序按"谁引用谁"从外到内，每步编译都过：

1. `config/nori-backend.json:12` + `src/main/resources/config/nori-backend.json:8` 删 `gameExe`；
2. `ConfigLoader.java:67` 删 `NORI_GAME_EXE` 映射（`upstreams.gameExe` 字段若无人读就一起删）；
3. `NoriPorts.java:51` 删 `GAME_UPSTREAM`；
4. `HttpReverseProxy.java:96/:162` 删转发分支（本地模式的放行逻辑 `:135-137` 变成全量自己答）；
5. `ArcadeWebSocketProxy.java` 整类删（`GatewayWebSocketConfig` 里的二选一也塌缩成本地一条）；
6. `ArcadeMode.java` 降级成"恒本地"或整个删掉（同时删 `nori.arcade.local` 开关文档）。

- 判据：`grep -rn "4174\|gameExe\|GAME_UPSTREAM\|NORI_GAME_EXE" src/ config/ tools/` 零命中（除本文档与历史文档）。
- 回滚：**这一步不能整段回滚**，所以按 6 个小步逐个提交；每步单测 + 真浏览器走一遍。
  真要退回旧架构，就 `git revert` 到步骤 3 的末次提交。

### 步骤 5｜收尾

- `tools/start-all.sh` 顶部关于 4174 的注释删掉；`tools/start-nori-exe.bat` 标记为 historical 或删除；
- `docs/HANDOFF.md` §0/§3/§6 更新为"4174 已移除"；
- `docs/EXIT_4173.md` 顶部那张表第 2 行的"不能"改成"已移除"。

---

## 4 · 桌面 facts 清单与优先级

### 4.1 前端到底怎么读 fact（别猜，就这两条 API）

`frontend/assets/NormalApp-Cn6agT0F.js`：

```js
// 单键响应式布尔（页面里最常见的写法）
function fr(t){ const e=g.useContext(JR);
  return g.useSyncExternalStore(
    g.useCallback(n=>t?e.subscribeFact(t,n):()=>{},[t,e]),
    g.useCallback(()=>t?e.has(t):!1,[t,e]), ()=>!1); }

// 全量 Set（做批量判断 / 未读数）
function cs(){ const t=g.useContext(JR);
  return g.useSyncExternalStore(t.subscribe, t.getSnapshot, ()=>Au.getSnapshot); }

// 写 fact（唯一上行入口）
Bh() → binding.dispatch({type:"client.emitFact", factId})
```

数据形状：snapshot 的 `state.facts` 是 `{ "<key>": true }` 对象（`hbe` = 取 key 集合，
`foldPredicate` 里判定是 `e[n] === true`）。
**空对象是合法新世界**（`HANDOFF.md:144`），不是数据缺失。

### 4.2 清单（按"不实现会怎样"分级）

> 分级依据：消费方文件 + 语义链位置。**不是**官方分级，官方没有这份表。

#### P0 —— 不做则桌面空白或主线断链

| fact / 类型 | 被谁读 | 作用 |
|---|---|---|
| 工件 `app` | `SealedVolumeAlert` | 桌面应用注册表（含解锁条件 `read_fact` / `open_emits_fact`） |
| 工件 `mail` / `file` / `signal_thread` / `signal_message` / `browser_page` | `MailScreen` / `FilesScreen` / `MessengerScreen` / `TerminalWindow` / `BrowserPageView` | 桌面全部内容 |
| `boot.completed` | `NormalApp` | 冷开场结束的唯一 sentinel（`sentinel: "boot.completed"`） |
| `session.ready` | `NormalApp` | 冷开场 `trigger`，没有它开场不播 |
| `qfr.installed` | `FilesScreen`、`BountyFilePicker`、`NormalApp` | QFR 安装完成；文件屏与悬赏入口都挂它 |
| `system.repaired` | `NormalApp`、`FilesScreen`、`TerminalWindow` | 系统修复主链 |
| `virus.cleared` | `NormalApp` | 病毒清理，多处条件的前置 |
| `cult.unpacked` | `NormalApp`、`QfrDock` | 解压完成（ARG 主线起点） |

#### P1 —— 叙事锁（缺了剧情走不下去，但不影响开机）

`qfr.installing`、`bounty.ext_installed`、
`arg.honeypot_access`、`arg.seal_released`、`arg.cult_truth`、`arg.gestures_complete`、`arg.manifold_unlocked`、
`gesture.chess` / `gesture.codenames` / `gesture.pictionary` / `gesture.cakeduel`、
`dirt.daniel` / `dirt.hanyue_ssh` / `dirt.futurum_aleph_obs` / `dirt.jack` / `dirt.frank` / `dirt.maggie`、
`driftnet.quick_access`、`download.hanyue_consent`、`recover.seal_config`、`recover.overclock_log`、
`apps.signal`、`signal_daniel.unlocked`、`daniel.evidence_unlocked`、`act3.void_open`、
`arg.memory.start` / `arg.memory.shown`、
`arg.ending.started`、`arg.farewell.started`、`arg.finale.started` / `arg.finale.shown`、
`corrupt.armed` / `corrupt.climax_pending`

> `arg.gestures_complete` 由 `game/GestureFacts.java` 产出（手势 → `manifold.dev.jump.request` 带 `facts`），
> 这条链已经在 Java 侧，不用重做。

#### P2 —— 氛围与余额（可缺，缺了只是少彩蛋）

`compute.initialized`、`compute.at_cap`、`idle.complete`、`idle.manifold_complete`、
`pulse.social`、`pulse.phase_2`、`trojan.svc`、`keylog.d`、`r00t.shell`、`n0ri.eat`、
`corrupt.db.read`、`corrupt.doc1.read` / `doc2.read` / `doc3.read`（后者由前端 corruption 状态机自己 emit）

---

## 5 · 验收判据（可执行）

| # | 判据 | 怎么验 |
|---|---|---|
| V1 | 工件通道全绿 | 本地模式开邮件/文件/消息，DevTools Network 里无 `unsupported channel`；`manifold.artifacts.request` 每个 type 都 `ok:true` |
| V2 | facts 初始可见 | 新账号进桌面，`window.__arcade` 之外直接看 binding snapshot：`state.facts` 里至少有 `boot.completed`；未解锁的 app 不出现 |
| V3 | facts 增量实时 | 触发一次 `qfr.installed`（文件屏装 QFR），**不刷新页面**，`QfrDock` 立刻出现且 `state.facts` 多一条 |
| V4 | `emitFact` 不报错 | Console 无 `client.emitFact` 失败重试（QFR splash 的 retry 日志消失） |
| V5 | 无 4174 也能开机 | 起 4183（本地模式），不启 4174：进桌面 / 开邮件 / 开 chess 开局 / 进 cakeduel 打一局，零失败请求 |
| V6 | 引用清零 | `grep -rn "4174\|gameExe" src/ config/ tools/` 无命中（历史文档除外） |
| V7 | 游戏等价 | `golden/` 回放：cakeduel 与 chess 的 patch 序列逐帧一致；新增的 codenames/pictionary 同标准 |

---

## 6 · 风险与明确不做的事

**风险**

1. **patch 顺序敏感**：事实 patch 与游戏 transition 共用一条版本线（`CartridgeRuntime.headVersion`）。
   facts patch 走 `manifold.web` 卡带的版本，别塞进游戏卡带的版本里，否则前端乐观锁（`expectedHeadVersion`，`:273-282`）会误判冲突。
2. **`manifold.web` 目前是 stateless 挂载**：给它加"可写 facts"意味着它从"只读空壳"变成有状态的卡带，
   `CartridgeRuntime.stateless` 那条路径要改成 `of(engine)`，否则 B2 的 patch 无处落地。
3. **世界包大小**：`ArtifactStore` 若把 6 类工件的完整 JSON 全驻内存，启动内存会明显上涨（当前 183MB 前端资源已在盘上，不进内存）。
   建议懒加载：只存 id → JSON 节点引用，请求时按 type 过滤。
4. **`frontend/` 不入库**（`docs/MODS.md:164-166`）：所有前端证据都是"当前这份 bundle"，
   上游若换包，`artifactType` 与 fact 键可能变。改前先 `git log -- frontend/README.md` 确认版本。
5. **两套真值风险**：facts 现在同时存在于 `LifecycleMachine`（Java）和前端 binding（内存）。
   任何绕过 `client.emitFact` / 补偿逻辑直接改前端的操作都会导致两边不一致——不要提供这种旁路。

**明确不做**

- 不把内置四卡带的规则迁到 `CartridgePlugin`（`docs/MODS.md:140` 写明现在还不行），
  那是独立一步，跟删 4174 无因果关系。
- 不为了"看起来完整"伪造工件内容：`WorldPack` 里没有的东西就是没有，宁可空列表。
- 不在本地模式实现 chip 通道之前，把芯片 UI 标成"可用"。

---

## 7 · 一句话交接

> 删 4174 的工程量集中在"**桌面内容从哪来**"（工件通道）和"**解锁状态怎么同步**"（facts patch），
> 而不是握手/静态/游戏规则——后三者已经做完了。先做 §2.1 + §2.2，桌面就活了；
> 再做 §2.3 决定 codenames/pictionary 是补还是降级；反代和配置最后一次性砍掉。

---

## 8 · 第一步已落地：探测显式化（task-13，2026-11-22）

> 对应 §3 步骤 1。只改了 `arcade/ArcadeMode.java` 与本文档，没有 commit、没有动反代三件套
> （`GatewayWebSocketConfig` / `HttpReverseProxy` / `ArcadeWebSocketProxy`）。

### 8.1 新开关

| 开关 | 取值 | 默认 | 作用 |
|---|---|---|---|
| `-Dnori.arcade.probe` / `NORI_ARCADE_PROBE` | `on` `auto` `off` | **`off`** | 要不要探测 `upstreams.gameExe`，以及探不通怎么办 |
| `-Dnori.arcade.local` / `NORI_ARCADE_LOCAL`（既有） | `on` `off`（兼容 `true/false/1/0`） | 不设 | **最高优先**：显式选边，设了就不看 probe |

优先级：`nori.arcade.local`（系统属性 > 环境变量）> `nori.arcade.probe`（系统属性 > 环境变量）> 默认 `off`。

`auto` / `on` 的 TCP 探测超时从 800ms 降到 **300ms**（`ArcadeMode.PROBE_TIMEOUT_MS`）；
本机 localhost 实测正常 < 5ms，300ms 只影响“端口静默丢包”这种极端情况。

### 8.2 开关矩阵

| 4174 状态 | `probe=off`（默认） | `probe=auto` | `probe=on` |
|---|---|---|---|
| 没起 / 端口没人听 | **本地**，完全不探测 | 本地（探测失败，日志带目标与耗时） | **启动失败**：`IllegalStateException`，消息含“4174 未就绪” |
| 端口在听 | **本地**（仍不探测） | 转发上游 | 转发上游 |
| 显式 `NORI_ARCADE_LOCAL=on` | 本地 | 本地 | 本地（local 开关优先，不探测） |
| 显式 `NORI_ARCADE_LOCAL=off` | 转发 | 转发 | 转发（local 开关优先，不探测） |

### 8.3 日志样

`probe=off`（默认，一句定音，不再白等）：
```
arcade: 未探测上游，按本地实现启动（NORI_ARCADE_PROBE=off）
```

`probe=auto`，上游在听：
```
arcade: 转发上游（自动探测：上游 http://127.0.0.1:4174 在线（TCP 300ms，耗时 2ms））；要强制本地加 -Dnori.arcade.local=on
```

`probe=auto`，上游没起：
```
arcade: 本地实现（自动探测：上游 http://127.0.0.1:4174 连不上（TCP 300ms，耗时 1ms））；要强制转发加 -Dnori.arcade.local=off
```

`probe=on`，上游没起（启动失败，异常原文）：
```
arcade: 4174 未就绪 —— NORI_ARCADE_PROBE=on 要求上游可用，但 http://127.0.0.1:4174 连不上（TCP 300ms 内无应答，耗时 1ms）。请先启动 4174，或把 NORI_ARCADE_PROBE 改成 auto/off。
```

无法识别的 `NORI_ARCADE_PROBE` 值会 `WARN` 一次并按 `off` 处理（不静默吞掉拼写错误）。

### 8.4 测试与回滚

- 验证：`./tools/gtest.sh --offline test --tests "*ArcadeMode*"`；既有 `ArcadeModeTest` 5 条全绿
  （`isReachable` 的公开签名与语义未变，超时收紧仍在 `doesNotHang` 的 3000ms 预算内）。
- 回滚（不改代码）：`NORI_ARCADE_PROBE=auto` 即回到 2026-11-15 的探测行为（只是超时 300ms）；
  要恢复 800ms 旧超时则回滚本文件。
- 回滚（改代码）：`git checkout -- src/main/java/net/siniplise/noriosbackend/arcade/ArcadeMode.java`
  （本次未 commit，工作区版本可直接丢弃）；`NORI_ARCADE_LOCAL` 语义未动，无需迁移配置。

### 8.5 彻底删 4174 还差哪几步

1. ~~开关显式化~~（本节，已完成；默认已不依赖 4174）。
2. **P0-A 工件通道 + P0-B facts 落地/增量推送**（§2.1 / §2.2）——桌面内容与解锁状态，删 4174 的真正阻塞项。
3. **codenames / pictionary 状态机或明确降级**（§2.3）。
4. **砍反代与配置**（§3 步骤 4 的 6 个小步：配置 `gameExe` → `NORI_GAME_EXE` → `GAME_UPSTREAM`
   → `HttpReverseProxy` 转发分支 → `ArcadeWebSocketProxy` 整类 → `ArcadeMode` 降级/删除）。
   到第 4 步最后才删 `ArcadeMode`；在此之前 `probe=on` 正是回归反代路径的开关。
5. **收尾**（§3 步骤 5）：`start-all.sh` 注释、`HANDOFF.md`、`EXIT_4173.md`。
