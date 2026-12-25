# 账户 × 世界 1:1 重设计草案

日期：2026-12-25
状态：**待确认**（确认后按第 6 节顺序改代码）

## 0. 定案（2026-12-25 两次问卡）

- **账户为根，账户和世界严格 1:1**：每个账户只允许拥有一个世界。账户想换世界，只能从游戏内设置界面点“抹除 Nori 的记忆”（界面文案“重置系统”）来重置世界。
- **人格状态归账户（= 归世界）**：情绪、信任、印象卡、记忆卡、长期记忆都跟账户走，账户之间完全不可见。
- **系统提示词所有账户共用**：静态的 PromptText 不变；每轮按**当前账户的世界状态**拼装动态块（标准记忆 → 印象 → 人格状态 → 此刻想起的事 → 最近对话 → hubState）。印象卡和记忆跟账户走，不是全局的。
- **worldId 按账号定**：同一账号固定，换账号才变。
- **单活动账号，拒绝第二个账号**：同一进程里已有一个账户活动时，其他账号登录被拒绝并提示“已有账户在使用”。（同一账号同一浏览器多标签仍可复用；另一浏览器拿新 cookie 登录也会被拒，需先登出。）
- **未登录/公开面**：AlephPro 推销网页对任何人开放，无需登录；从右下角或“接入AlephPro”入口进游戏时提示登录。登录先不要求密码/验证码，**输入邮箱即可**：已有账户直接登录，没有账户自动注册并进入 ColdOpen。
- 无跨账号共享的长期人格；没有多世界列表、没有存档槽。

## 1. 目标模型

```
Account (uuid, profile)
   │ 1 : 1
World (worldId = "w-" + uuid，另有 worldEpoch 每次抹除 +1)
   ├── 世界状态：facts、phase、剧情幕/台词闸门、speech、窗口布局、arcade 进度
   ├── 人格状态：PersonaState 全部字段（persona.*、valence/arousal、memories、links、facts、affect、working、log、notes、card/cardTurn、digest/digestTurn、gameLog、act、turns…）
   └── 系统提示词：共用 PromptText；每轮按上述状态动态拼 PromptBuilder
```

- 换账号 = 换整个包（人格 + 世界），没有共享区。
- 抹除记忆 = 拆掉包里的世界状态与人格状态，保留 Account 外壳（email/uuid/slug/createdAt/worldEpoch），worldEpoch+1，重新从 ColdOpen 开始。

## 2. 数据布局（目标）

```
data/
  manifest.json                        账户索引（{uuid: profile}），保持现有格式
  accounts/<uuid>/
    profile.json                       {email, uuid, slug, createdAt, lastSeenAt, worldEpoch}
    persona/state.json                 人格状态（PersonaState 当前字段原样落盘）
    save.json                          世界状态 + facts + 台词闸门 + 窗口布局（现有 SaveGame）
    save.bak.json
    backups/
```

- 人格状态现在是 `personaDir/nori_llm_state.json`（进程级单份），改为每个账户 `accounts/<uuid>/persona/state.json`。
- `accounts/<uuid>/memory/state.json`、`memory/meta.json` 与 `MemoryStore.snapshot` 从 25503 `/state` 拉快照这条链**退场**（Java 人格已落地，人格状态由 Java 自己按账号读写）。排障导出如有需要再单独做。
- 旧数据（测试账号、slot-1.json）已在本日移入回收站，无迁移负担；新布局直接生效。
- 全局 `data/nori-memory.db`（SqliteScriptStateStore，台词闸门）不再当跨账号共享源：账号档的 `save.json` 里已带台词闸门；启动未登录时不 load 任何闸门。

## 3. 标识：worldId 与 gen

- `worldId = "w-" + uuid`：按账号稳定；换账号才变；进程重启、重连、重登录都不变。
- `worldEpoch`：整数，新建账号=1，**每次“抹除 Nori 的记忆”+1**。抹除后 worldId 不变、epoch 变，前端据此清浏览器本地档并重新 boot。
- 前端现有两处世界代号：
  - `GET /nori-world-gen` 返回 `{gen, t0, mt}`（主实现 WorldGenController.java:119，现为 `(t0!=0?t0:mtime) + BOOT_GEN`，进程级）。改为：登录态按当前账户 `gen = f(worldId, worldEpoch)`（稳定、可比较、跨重启不变）；未登录返回 `gen: 0`（前端 nori-fresh-start 会据此清档/不启动游戏）。抹除后 gen 变，换账号 gen 变。
  - arcade WS 帧的 `worldId`：现在 `LocalArcadeWebSocket.java:66` 每个连接 `newWorldId()`（随机 UUID）。改为当前账户的 worldId；未登录的连接不允许 open_my_web_world。

## 4. 运行时：单活动账号 + 登录拒绝

- `SessionRuntime.activeAccount` 即“账号锁”。进程级、不持久化：**重启服务 = 释放锁**（所有浏览器需重新登录）。
- 登录（`POST /api/auth/sign-in/email-otp`，兼容现有前端）：
  - 锁空闲：按邮箱查/建账户（无则自动注册，`worldEpoch=1`、新档、act=1 的 ColdOpen 初态），openWorld(uuid)，种 cookie。
  - 锁被同一账号持有且请求携带当前会话 cookie：视为已登录，直接返回成功（同浏览器多标签）。
  - 锁被占用（不同账号，或同账号但新会话/新 cookie）：**409**，提示“已有账户在使用”。
- 登出：flush 人格状态 → 清空进程内世界/人格/脚本闸门 → 释放锁 → 清 cookie。之后再登录任何账号都行。
- 未登录：
  - AlephPro 推销页、静态资源、登录接口公开。
  - 游戏相关（arcade WS `open_my_web_world`、`/api/saves` 等账户接口）拒绝/401；前端已有登录页（LoginPage/LoginScreen）负责提示登录（R2：不在前端包上直接改，必要时走注入脚本）。
- 登录的验证码兼容：现有前端若仍要求验证码输入，服务端继续接受任意码/空码（`AlephProAuthController.java:101` 注释已是“任何 6 位验证码都接受”）；“只输入邮箱”是否可达取决于前端表单，S1 核对，必要时注入脚本隐藏/自动填。

## 5. “抹除 Nori 的记忆”（唯一换世界方式）

- 入口：游戏内 设置 → 系统 → “重置系统…” → 确认“抹除并重启”。
- 前端实际动作（NormalApp-Cn6agT0F.js:54629）：`await Dx().resetWorld()`（WS 命令 `reset_my_web_world`，见 :36029、:34473）→ `signOut()` → 清 localStorage → `location.reload()`。
- **现状缺口**：`reset_my_web_world` 只在 ArcadeProtocol 白名单里（ArcadeProtocol.java:26、应答 `web_world_reset_ack` 要求 `worldId`，:67）；LocalArcadeWebSocket.java:329 的 switch 里没有这个 case → 现在点按钮应当必然失败/报“重置失败”。待实测确认。
- 服务端流程（新增 WS case，另开 HTTP 兜底 `POST /api/account/erase`，同一实现）：
  1. 必须是当前活动账号本人（cookie 校验）。
  2. flush 当前世界，关闭弧带挂载。
  3. 删除该账号的 `persona/**`、`save.json`、`save.bak.json`、`backups/`、旧 `memory/**`；`worldEpoch += 1`；**保留** profile（email/uuid/slug/createdAt）。
  4. 重开该账号空世界（ColdOpen 初态，新人格 fresh 状态，无 facts，无台词闸门），生成新 worldId/gen。
  5. 回 `web_world_reset_ack {worldId: 新 id}`；随后前端自己 signOut + reload。
- 清除清单（对应用户口径“清除所有数据”）：世界状态、facts、剧情进度、台词闸门、speech；Nori 情绪/数值、印象卡、记忆卡、长期记忆、log、notes、关系。**不是**删除账户本身（uuid/email 保留，可再登录）。
- 不保留抹除前备份（前端文案写明“无法恢复”）；操作前二次确认由前端弹窗完成。
- 管理端 `AdminOpsController`（archive / reset-memory / reset-facts / reset-coldopen / reset-scriptstate）保留为排障工具，改为作用于当前活动账号的文件；文档标注“非玩家入口”。

## 6. 代码改动清单（按依赖顺序）

| 阶段 | 范围 | 主要文件 | 内容 |
|---|---|---|---|
| S1 数据层 | AccountStore | save/AccountStore.java | Profile 加 worldEpoch；新增 loadPersonaState/savePersonaState(uuid)、eraseWorldData(uuid)（清 persona + save + backups，epoch+1）；删/废弃 memory 快照读写 |
| S2 人格切换 | PersonaStore / PersonaService | persona/state/PersonaStore.java、persona/PersonaService.java | 单例固定文件 → 可按账户 load/flush；`switchAccount(uuid)`（flush 旧→load 新，会话线程内）、`unload()`（flush + 清内存）；启动不再 load 全局文件；PromptText 共用不动，PromptBuilder 仍读当前 state |
| S3 世界会话 | SessionRuntime | app/SessionRuntime.java | openWorld 装 persona + world；closeWorld flush persona + 释放锁；启动无账号（不恢复 script、不读 data/nori-memory.db）；autosave 不再调 MemoryStore.snapshot；resetWorldInLoop 清 script gates（现在不清）；restoreInLoop 只在有档时恢复该账号闸门 |
| S4 世界代号 | worldId/gen | arcade/LocalArcadeWebSocket.java、arcade/LocalArcadeController.java、content/WorldGenController.java | worldId 改当前账号稳定 id；gen 改按 worldId+worldEpoch，未登录 gen=0；WS 帧 worldId 同步 |
| S5 账号锁与登录 | 登录/登出 | auth/AlephProAuthController.java、app/SessionRuntime.java | 409 拒绝第二账号；邮箱即登录+无账户自动注册进 ColdOpen；登出释放锁；get-session 未登录语义核对 |
| S6 抹除入口 | WS + HTTP | arcade/LocalArcadeWebSocket.java、auth 或新控制器、admin/AdminOpsController.java | 新增 `reset_my_web_world` case → 调 S1/S3 的 erase；`POST /api/account/erase`；admin 操作对齐当前账号 |
| S7 验证与文档 | 测试 + docs | src/test/java/**、docs/ACCOUNTS.md、docs/HANDOFF.md、docs/OPEN_QUESTIONS.md | 单测 + 端到端脚本 + 文档同步（R8） |

## 7. 验收

单测：
- AccountStore：新布局读写、worldEpoch 递增、eraseWorldData 只清 world+persona 保留 profile。
- PersonaService：A 状态 flush → 切 B（fresh/空）→ 切回 A 数值一致。
- SessionRuntime：未登录启动世界为空；登出清空；锁被占的登录被拒。
- worldId/gen：按账号稳定；抹除后 epoch/gen 变、worldId 不变。

端到端（单进程）：
1. 注册/登录 A（邮箱即登录）→ 进 ColdOpen → 产生 facts、聊几句、产生印象卡/记忆。
2. 第二个浏览器登录 B → 409“已有账户在使用”。
3. A 登出 → 登录 B → B 看不到 A 的任何 fact/台词/情绪/记忆/印象卡；B 是新 ColdOpen。
4. B 登出 → 登录 A → A 原样恢复。
5. A 游戏内“重置系统” → 确认 → 只有 profile 还在，worldEpoch+1，世界回 ColdOpen，情绪/印象卡/记忆/facts 全空，worldId 不变 gen 变。
6. 未登录访问游戏页 → 要求登录；AlephPro 推销页仍可访问。

## 8. 待核 / 风险

- 前端登录表单是否必须验证码（不改前端包的前提下“只输邮箱”能否成立）——S1 先核对。
- `reset_my_web_world` 前端确实发、服务端确实没处理——S6 前实测确认。
- 用户所说“名称对应”具体指什么：profile 现在没有显示名字段，暂按 email/slug/uuid 处理，如需显示名再加字段。
- 单进程只服务一个活动账号是已知限制（用户已选“拒绝后登录”）；同一账号同浏览器多标签共用同一世界。
- 启动时不再读全局 `data/nori-memory.db`：要确认没有其他功能依赖它做跨账号状态。
- 抹除不可恢复；开发期如需恢复只能依赖手工备份，不做自动备份。
- 单活动账号状态下，HTTP 接口的未登录/非当前账号请求统一 401/409，避免 A 的 cookie 在 B 活动期间误改 B 的世界（get-session 现有自动 openWorld 逻辑要一并改）。

## 9. 实施状态（2026-12-25）

| 阶段 | 状态 | 落地情况 |
|---|---|---|
| S1 数据层 | 完成 | `AccountStore`：Profile.worldEpoch（旧档缺字段按 1）、worldId()/worldStamp()、personaDirOf/personaStateFile、`erasePersona`、`eraseWorldData`；`AccountMigrator` 补第 7 参。未新增 load/savePersonaState：人格状态直接由 PersonaStore 按 persona/state.json 读写。 |
| S2 人格切换 | 完成 | `PersonaStore` 可未绑定共享；`PersonaService.switchAccount(Path)` / `unload()`；启动不再读全局 nori_llm_state.json。 |
| S3 世界会话 | 完成 | `SessionRuntime`：`attachPersonaService`、openWorld 校验锁+切人格、closeWorld 先 autosave 再 unload+清空；生产 `SessionConfig` 给 scriptStore 传 null（台词闸门随 save.json）。**偏差**：autosave 仍调 `maybeSnapshotMemory` 写 `accounts/<uuid>/memory/state.json`（只写不读，抹除时随 memory/ 删除），未彻底移除。 |
| S4 世界代号 | 完成 | gen = (t0/mtime) + FNV-1a(worldId@epoch)，未登录 0；WS worldId 动态取当前账户，未登录 open_my_web_world 回 unauthenticated。 |
| S5 账号锁与登录 | 完成 | 409 ACCOUNT_IN_USE（signIn 与 openWorld 异常两处）；get-session 被别的活动账号占用返回 null；sign-out 只释放自己。 |
| S6 抹除入口 | 完成 | WS reset_my_web_world（成功 web_world_reset_ack；未登录 error）；POST /api/account/erase（AccountEraseController）；AdminOps erase-world + reset-memory 改为当前账号人格（先归档）。 |
| S7 验证与文档 | 单测完成，端到端待做 | 新增 `AccountWorldEraseTest`（3）、`LocalArcadeWebSocketTest.resetWorldWithoutLoginIsRejected`；`WorldGenControllerTest` 改 5 例；全量 886 tests / 0 failures / 0 errors / 51 skipped（files=109）。§7 的 6 步端到端尚未真机/起服实测。 |

尚未收口：管理页重做（见 `docs/ADMIN_REDESIGN.md`；/api/admin/** 仍无鉴权）、AdminOps 的 reset-coldopen / reset-facts 仍走旧 25503 路径、前端“只输邮箱”登录流程真机确认、25503 退场（E9）。



## 10. 管理页与运维收口（2026-12-25 补充）

- 管理页（`docs/ADMIN_REDESIGN.md`）已实现并浏览器实测；`AdminOpsController` 的 archive / reset-facts / reset-coldopen 已按当前活动账号执行，不再读写全局 `nori_llm_state.json`（`PersonaService.clearFacts()` / `setAct(int)`）。
- 仍遗留：`AdminPeekController` 读 25503；`/api/admin/**` 口令为进程级临时口令；端到端六步尚未实测。
