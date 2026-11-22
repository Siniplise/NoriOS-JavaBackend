# 本地模式的 facts 与工件通道（删 4174 的最后一公里）

本文只记**已经落地**的东西与**还差什么**，对应 `docs/HANDOFF.md:232` 与
`docs/EXIT_4174_PLAN.md` 里"工件通道 + facts 三缺陷"那一段。行号以本文件写作时为准。

## 1. 结论先写

- **工件通道六类全部打通**（`mail / file / signal_thread / signal_message / browser_page` 有真实数据，
  `app` 通道可用但真实世界包里没有 app 工件）。本地模式不再需要 4174 就能给出邮件正文、文件正文、
  消息正文、浏览器页 HTML。
- **B1 修了**：`manifold.web` 的 `facts` 不再是空对象，连接后由会话快照填充。
- **B2 修了**：facts 变化会发真实的 `runtime_transition`（patch `/facts` + `factEmitted/factRetracted`），
  外加 `manifold.facts.changed`。
- **B3 不改**：`client.emitFact` 在无引擎卡带上回 `committed:false`，这是诚实的；当前前端把它当
  `handled_noop`，不重试（详见 §5）。

## 2. 通道协议（照前端 schema 抄的，别改形状）

前端走的是 **event 帧**（`RuntimeBinding.publishEvent`），不是 dispatch：

```json
{"type":"event","channel":"manifold.artifacts.request",
 "cartridgeId":"manifold.web","requestId":"r-1",
 "payload":{"artifactType":"mail"}}
```

服务端回包**必须带 `cartridgeId`**——`RuntimeBinding.onEvent` 按它过滤，少了就静默丢弃，
表现是 `[arcade/client] World service 'manifold.artifacts.request' timed out`。

| 请求 channel | payload | 回包 channel / payload |
| --- | --- | --- |
| `manifold.artifacts.request` | `{artifactType, where?}` | `manifold.artifacts.response` `{ok:true, artifacts:[{id,type,data,surfacedAt?}]}` / `{ok:false,error}` |
| `manifold.artifacts.fetch` | `{artifactType, lookup_key}` | `manifold.artifacts.fetch.response` `{ok:true, artifact}` / `{ok:false, status:404}` |
| `manifold.command.request` | `{command, payload}` | `manifold.command.response` `{ok:true, result?}` / `{ok:false, error}` |

facts 下发：

- `runtime_transition`（`cartridgeId:"manifold.web"`）：`transition.patches` 里是
  `{op:"replace", path:"/facts", value:{...}}`（`JsonDiffs.topLevelPatch` 只做顶层 diff），
  `transition.events` 里是 `{type:"factEmitted"|"factRetracted", fact, version, index}`。
- `manifold.facts.changed`（`cartridgeId:"manifold.web"`）：
  `{emitted:[], retracted:[], snapshot:{fact:true}, changedArtifactTypes?[]}`。

## 3. 实现位置

| 位置 | 作用 |
| --- | --- |
| `WorldPack.java`（`captureRaw` / `typeOf` / `artifactsByType()`） | 加载世界包时**保留原始工件** `{id,type,data,surfacedAt?}`；`browser_pages` 元素没有 `type`，按数组名推出 `browser_page` |
| `content/ArtifactStore.java`（新） | 按类型/`lookup_key`/`where` 取工件；world 隔离；每类上限 1024 |
| `CartridgeRuntime.commitState(...)` | 无引擎卡带的权威状态更新，产真实 transition（版本 +1、事件补 `version/index`） |
| `LocalArcadeWebSocket.handleEvent(...)` | event 帧 → 三条命令通道 |
| `LocalArcadeWebSocket.syncFacts(...)` | 会话事实 → `manifold.web.state.facts` → transition/fence/facts.changed |
| `LocalArcadeWebSocket.requestFactsRefresh()` | 异步读 `SessionRuntime.snapshot()`；`AtomicBoolean` 合并并发刷新 |
| `SessionConfig.worldPack(...)` | 世界包做成 bean：内容层补偿与 WS 共用同一份解析结果 |
| `GatewayWebSocketConfig` | 本地模式装配时 `local.attachArtifacts(pack)` |

facts 刷新的触发点：`open_my_web_world`、`mount_cartridge`、`ping`、`dispatch`、`event`。
没有服务端定时器：客户端不发帧时，新事实要等下一次上行帧才下发（见 §5）。

## 4. 验证

```bash
./tools/gtest.sh --offline test --tests "*Artifacts*" --tests "*ArtifactStore*" \
  -Dnori.test.worldPack=/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/proxy/backend/data/live_world_pack.json
```

- `LocalArcadeWebSocketArtifactsTest`（7 例）：邮件正文/浏览器页正文可取、`_lookup` 不外泄、
  `fetch` 按 id/url/key 命中、无世界包时回空列表、`syncFacts` 产出 v1 transition + `/facts` patch
  + `factEmitted`、集合不变不重发、撤回发 `factRetracted`、`world_joined` 快照带 facts。
- `ArtifactStoreTest`（4 例）：真实包计数（mail 15 / file 46 / thread 6 / message 36 / browser_page 359）、
  `where` 过滤、容量截断、空包安全。
- 全量 `./tools/gtest.sh --offline test`：852 例通过、7 例跳过（LLM 真实调用，需 key）。

## 5. 还差什么 / 可疑点

1. **`app` 类无数据**：真实世界包没有任何 `"type":"app"` 工件（`vault_path/puzzle_id` 也是 0 次），
   通道能回空数组，桌面会退回内置图标。要看到 vault 应用，得先让世界包产出 app 工件。
2. **`signal.daniel.verify` 没实现**：`manifold.command.request` 对该命令回 `ok:false`。做了会误导
   （校验结果应当是剧情判断，不是我们编的）。
3. **facts 刷新依赖上行帧**：没有服务端定时器。纯挂机时新事实最晚要等下一次 ping/dispatch。
4. **`manifold.artifacts.invalidated` 缺 `cartridgeId`**：`SessionRuntime.sendArtifactInvalidate`
   （`app/SessionRuntime.java:676-681`）手拼的帧没有 `cartridgeId`，前端 `RuntimeBinding.onEvent`
   会丢掉它。**禁改文件，未修**。目前靠我们的 `manifold.facts.changed` 替代失效通知。
5. **`browser_page` 全量响应约 11 MB**：前端只在打开单页时用 `fetch`，不会整类拉；
   但协议允许整类拉，真拉了是一帧 11 MB。没有加字节上限。
6. **B3 的定性**：`committed:false` 仍保留。当前 bundle 对 `success:true && committed:false`
   返回 `handled_noop`，不抛不重试；事实由 `observeUpstreamFrame` 记账后经 transition 补发。
7. **未 commit**。
