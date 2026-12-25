# 登录与账号（一个邮箱 = 一份存档）

> 2026-11-01 第二版。**第一版做错了**：我在 4183 前面加了一道闸门，把官方那个
> 「接入 AlephPro」页面整个替换成了自建页——那是把入口抢了。
> 现在的做法是：**入口保持官方原样**，只把"邮件验证码"这一步换成直接接入。

---

## 1 · 入口是官方的什么页面

4183（我们的反代）→ 4174（本地 exe）→ `iso/public/index.html` → React 应用。
未登录时应用自己会展示 **「接入 AlephPro」** 闸门（`#access-gate`），它长这样：

```
FUTURUM                                   ● 访客通道 GUEST
                    [ALEF 标记]
                    ALEPHPRO ACCESS
                     接入 AlephPro
                [ 使用 Google 账号接入 ]
                         或
                [ 邮箱地址                 ]
                   [ 发送验证码 ]
              （红字错误显示在按钮下方）
```

**它为什么进不去**：背后是 better-auth 的 email-OTP（发验证码 → 输码 → 登录），
而本地 exe 没有发信服务 ⇒ 永远「验证码发送失败，请稍后再试」。

## 2 · 证据（都是扒产物得来的，不是猜的）

页面 chunk：`iso/public/assets/LoginPage-*.js`

| 事实 | 位置 |
|---|---|
| 根节点 `id="access-gate"`，激活时加 class `show` | 组件 render |
| 邮箱输入 `input.field[type="email"]`，`autoComplete="email"` | 同上 |
| 「或」是 `<div class="split"><i/><span>或</span><i/></div>` | 同上 |
| 提交按钮 `button[type="submit"]`，文案 `send:"发送验证码"` | 同上 |
| 字符串表 `q`：`wordmark/visitorZh/visitorEn/statusMech/heading/google/googleBusy/or/emailPlaceholder/send/sending/sentTo/verify/verifying/entering/resend/back/errors` | 同上 |
| 错误文案（官方原文） | `errors`: `email_invalid:"请输入有效的邮箱地址"`、`invalid_code`、`code_expired`、`too_many_attempts`、`rate_limited`、`send_failed:"验证码发送失败，请稍后再试"`、`network:"网络错误，请重试"` |
| 前端判断登录态只看 `GET /api/auth/get-session` | `authClient-*.js` |
| 会话 cookie 名含 `.session_token`（better-auth 默认 `better-auth.session_token`） | 同上 |
| 接口路径 | `POST /api/auth/email-otp/send-verification-otp`、`POST /api/auth/sign-in/email-otp`、`GET /api/auth/get-session`、`POST /api/auth/sign-out` |

## 3 · 我们的做法（两块）

### ① 后端：把四个接口实现掉（`auth.AlephProAuthController`）

- `send-verification-otp` → **不发信**，直接 `{success:true}`；
- `sign-in/email-otp` → **不看验证码**，开户/取档，种 `better-auth.session_token`；
- `get-session` → 已登录回 `{session,user}`，未登录回 **200 + 字面量 `null`**
  （非 2xx 会被客户端当"网络错误"；空 body 和 `"null"` 都不行）；
- `sign-out` → 清 cookie。

token 形如 `<slug>.<随机>`，校验只看 slug 对应的账号还在不在。
**没有签名、没有过期**——单机本地后端，加签名只会让调试变麻烦；联网部署必须重做。

### ② 前端：注入脚本改 UI（`static/nori-alephpro-login.js`）

反代在 `GET /`（且上游返回 `text/html`）时，把
`<script src="/nori-alephpro-login.js">` 插到 `</body>` 前。脚本做四件事：

1. 隐藏「使用 Google 账号接入」那一栏和 `.split`（「或」）；
2. 提交按钮文案 `发送验证码` → `接入 AlephPro`（忙碌态 `正在发送…` → `正在接入…`）；
3. **接管发码请求**：拦 `fetch('/api/auth/email-otp/send-verification-otp')`，
   直接替它调 `sign-in/email-otp` → 成功后 `location.reload()`
   —— 验证码那一步根本不会出现；
4. **兜底**：capture 阶段拦 `form submit`（React 的 `onSubmit` 收不到）；
   万一还是走到了验证码页，自动填 `000000` 并点「验证并接入」。

错误提示沿用官方样式：**按钮下方一行红字**，文案用官方那套
（`email_invalid` / `network`；其余归到"接入失败，请稍后重试"）。

### ★ 三个必须记住的坑（都是实测踩出来的）

| 坑 | 现象 | 处理 |
|---|---|---|
| **不能用 `class="show"` 判"页面出现了"** | 补丁整段不生效：Google 还在、验证码照走 | 见着 `#access-gate` 就改，不判 class/可见性 |
| **原生校验会吞掉 submit** | 邮箱写错时点按钮**毫无反应**（浏览器弹自己的气泡），我们的红字和官方的都不出现 | `form.noValidate = true`，改由脚本自己判 |
| **React 会冲掉外面插的节点** | 红字闪一下就没了 | 记住 `pendingError`，`patch()` 每轮发现被冲掉就补回来 |

### 自述通道（`POST /api/auth/client-probe`）

改 DOM 这一层**服务端看不见**：只能 curl 到 HTML/JS 产物，看不到"React 跑完之后页面上有几个按钮"。
上一版就是在这里翻车的（选择器猜错、还以为改好了）。
所以脚本会 POST 一次「我看到了什么」（`stage / gateFound / buttons / googleHidden / buttonText`），
后端写日志并留最近 20 条：`GET /api/auth/client-probe`。

### 怎么自己验证（不用人眼）

这台机器上 Chrome 在 `%LOCALAPPDATA%\Google\Chrome\Application\chrome.exe`：

```bat
:: 1) 带调试端口开一个独立 profile 的窗口
chrome.exe --remote-debugging-port=9333 --user-data-dir=%TEMP%\NoriCDP http://127.0.0.1:4183/

:: 2) 读 DOM（tools/cdp_eval.js 复用 golden/ 里已装好的 ws，不额外装依赖）
node tools\cdp_eval.js 4183 "JSON.stringify({gate:!!document.getElementById('access-gate')})"
```

⚠ `--headless --dump-dom` 不行：headless 会被前端判成"浏览器不受支持"，
停在 `仍要进入` 那一屏，看不到真正的界面。

**2026-11-01 实测结果**（真窗口 + CDP）：

```
Google 按钮      vis:false h:0      ← 已隐藏
主按钮           接入 AlephPro      ← 已改名
合法邮箱 → 点击   loggedIn:true email=final.check@example.com gateGone:true
非法邮箱 → 点击   红字「请输入有效的邮箱地址」visible:true color:rgb(229,72,77)
```


**为什么是注入不是改源码**：`NoriOSNew` 是只读工作区，而且那是压缩产物。
`iso/public/index.html` 里本来已经有 6 个同类注入脚本（`nori-fresh-start.js` 等），
我们只是按同一个模式加第 7 个。

**为什么反代要"改写响应体"**：项目铁律是"转发原始字节、不重新序列化"，
那条防的是**无意**改写。这里是**有意**的一处注入，且只针对入口页一份 3KB 的 HTML，
解析失败就退化成原样输出。这是唯一破例的地方，写在这里备案。

## 4 · 账号目录（2026-11-07 改成 uuid + manifest）

```
data/
  manifest.json                 「邮件 → uuid」索引（只是索引，不是真相）
  accounts/<uuid32>/
    profile.json                {email, uuid, slug, createdAt, lastSeenAt, memoryId}
    save.json                   world + facts + 台词闸门 + 窗口布局
    save.bak.json               上次写入前的自动备份
    backups/save-<ts>.json      手工备份（可多份）
    memory/state.json           她的记忆快照（meta.json 旁边）
```

**为什么目录名是 uuid 而不是 slug**：slug 会撞（`a.b@c.de` 与 `a+b@c.de` 规整成同一个名），
还要单独处理 Windows 大小写不敏感；而且换邮箱就等于换了个人。uuid 一次解决这三件事。
`slug` 仍写在 profile 里，只作**人读别名**（看日志时能认出是谁），不再用于定位。

**为什么记忆搬进账号目录**：放在外面时"归档一个账号"要搬两个目录，漏一处就是
"账号在、记忆丢了"，而页面上看不出异常。现在归档只挪一个目录。

**manifest 的定位**：登录是「邮件 → uuid」，热路径要 O(1)，所以有索引；
但真相永远是 `accounts/<uuid>/profile.json`——索引与目录不一致时**以目录为准**，
`reindex()` 扫目录重建。索引写失败只 log，不会让登录 500。

**归档后 uuid 必须留着**（`status: archived`）：不留的话下次登录生成新 uuid，
归档副本永远对不上人，而界面上看起来只是"进度没了"。
实测：归档 → 再登录 ⇒ 拿回**同一个 uuid** 的空档，`_bak` 副本仍在。

**记忆仍不按账号"生效"**（用户 2026-11-01 决定）：快照按账号存下来了，但登录时
**不会**把记忆换过去——25503 只有 `GET /state`，没有导入入口，见 `OPEN_QUESTIONS.md` Q35。

老布局（`accounts/<slug>/` + `data/memory/`）由 `save.AccountMigrator` 启动时自动迁移，
先全量复制到 `data/_bak/pre-uuid-<ts>/`，可重入，`-Dnori.accounts.migrate=off` 可关。
细节见 `docs/ACCOUNT_LAYOUT.md`。

### 自动存档（2026-11-01 补）

**为什么必须有它**：之前只有 `POST /api/saves` 会写存档，而游戏本身从不调它
⇒ 每个账号都是"无存档"⇒ 管理页的「备份 / 删除」**永远是灰的**（用户报的就是这个）。

| 时机 | 强制? | 理由 |
|---|---|---|
| 登录成功 | ✅ | 新账号在"冷开场还没播完"这段时间也该有档 |
| 页面加载时 `get-session` 认出账号 | ✅（仅当还没有档） | 老账号（自动存档上线前建的）靠这一步补上 |
| `boot.completed`（开新局） | ✅ | 这局从头开始就该有一份 |
| 离开卡带 | ✅ | 最有信息量的时刻（这一局打完了） |
| 其它 fact | ❌ 30 秒节流 | 跟着剧情推进慢慢更新 |

**两个实现约束**：
- 快照必须在**会话线程**（状态归它所有），写盘**不能**——否则一次磁盘抖动就冻住整条会话。
  所以 `autosave` 只取快照，丢给单线程 `saveWriter`（天然串行，不会两份档交叉写）。
- **谁在用这个进程**由 `get-session` 决定，不能只靠登录那一次：
  重启后端后 cookie 还有效，但进程不知道是谁 ⇒ `activeAccount` 为 null ⇒ 永远不存档。


## 4.5 · 存档结构（字段级体检，2026-11-07）

### 现在真实长这样

```json
{ "schemaVersion": 1, "slot": 1, "savedAt": "2026-10-31T21:03:08Z",
  "app":    { "name": "nori-backend", "version": "0.1.0-SNAPSHOT" },
  "game":   { "upstream": "", "bundle": "unknown", "exe": "" },
  "session":{ "phase": "idle", "cartridge": null, "ended": false, "seq": 0, "facts": [] },
  "script": { "done": {}, "rotation": { "touch_head": 15 }, "memoryWritten": ["touch_head"] },
  "speech": { "pending": [], "epoch": 0 },
  "persona":{ "provider": "", "stateDigest": "", "note": "自动存档（登录）：只含 world 与 fact" } }
```

| 字段 | 状态 | 说明 |
|---|---|---|
| `session.phase/cartridge/ended/seq` | ✅ | 世界推进状态 |
| `session.facts[]` | ✅ | **世界事实**（业务判定用） |
| `script.*` | ✅ | 台词闸门、轮换游标、记忆已写标记 |
| `speech.pending` | ⚠️ **永远空** | autosave 写的是 `List.of()`，真实待播台词没存 |
| `game.bundle/exe` | ⚠️ 空串 | 占位，没填 |
| `persona.*` | ❌ **全空** | 三个字段都是占位符 —— 这就是"没给记忆留位置"的具体表现 |

**彻底没有的**：记忆快照、记忆版本、账号 uuid、多周目、游玩时长、**UI 状态（窗口）**。

### 两套 facts 不能混

| | 在哪 | 是什么 |
|---|---|---|
| `save.session.facts[]` | 我们的存档 | **世界事实**：`boot.completed` / `virus.cleared`… 决定剧情与卡带 |
| persona state 里的 `facts`/`links`/`memories` | 25503（实测 349KB / 42 记忆 / 40 事实 / 813 联想） | **她的记忆**：对话沉淀、关系值、卡片 |

### 记忆按 uuid 落盘（已实现，2026-11-07）

```
data/
  accounts/<uuid>/profile.json     {email, uuid, slug, memoryId, createdAt, lastSeenAt}
  accounts/<uuid>/save.json        schemaVersion 2（persona 段只留 memoryId 引用）
  memory/<uuid>/state.json         25503 的整份 state 快照
  memory/<uuid>/memory.md          可读版（她"记得什么"）
  memory/<uuid>/meta.json          {accountSlug, savedAt, turns, memories, bytes}
```

存档里 `persona` 段：

```json
"persona": { "memoryId": "8f3c…", "stateDigest": "sha256:ab12…", "turns": 20 }
```

**为什么用 uuid 而不是 slug**：slug 会变（换邮箱/改名）；一个账号将来要挂**多周目**记忆时
uuid 才是"记忆的身份证"；归档/删除按 uuid 搬目录，不会因为 slug 撞车动到别人的记忆。
`stateDigest` 用来判断"这份档引用的记忆和磁盘上的是不是同一版"——没有它，读档时无法发现记忆被换过。

**存储侧已经能用**（`save.MemoryStore`）：

| 项 | 实现 |
|---|---|
| 目录 | `data/accounts/<uuid>/memory/state.json` + `meta.json`（tmp + 原子替换） |
| 写入时机 | 跟"强制存档"走（登录 / 开新局 / 离开卡带），且**额外节流 5 分钟** |
| 为什么节流 | 记忆是 300KB 级；跟着 30 秒一次的自动存档等于每分钟往磁盘拍 600KB |
| 拉不到怎么办 | **保留旧快照**，绝不写空的——用空记忆覆盖真记忆是最坏的失败方式 |
| 上限 | 单份 8MB；超了拒绝写入（说明拉到的不是状态） |

**仍然没做的是"切换"**：25503 只有 `GET /state`，没有导入入口。所以登录时**不会**把记忆换过去
（见下面卡点）。

### ⚠ 卡点：25503 没有"导入 state"

它现有 16 个端点：`/`、`/act`、`/game-note`、`/game-turn`、`/health`、`/hub-echo`、`/log`、
`/memories`、`/models`、`/nori-chip`、`/nori-scriptline`、`/reload`、`/reset`、`/seed`、
`/segment`、`/state`（GET）。**有 GET /state，没有写入**。所以现在能**存**记忆快照、**不能切**。

| 路线 | 代价 |
|---|---|
| A. 给 `n_llm.js` 加 `POST /state/import`（约 8 行） | 改仓库外那个文件（先备份）；唯一能做到"切账号即换记忆"且不重启 |
| B. 写回 `nori_llm_state.json` + 调 `restart_persona.bat` | 不动代码，每次切账号 1~2 秒、打断当前对话 |
| C. 只存不切 | 能备份/导出，但登录不恢复记忆 |

### UI 状态（窗口）：一个字都没存

存档 8 个 section 里没有 UI 相关字段。前端本身有一套窗口机制
（`zIndex` 出现 136 次、`tearoff` 2 次、还有 close/focus/minimize/snap 的音效键），
但它就算持久化，也是存在**浏览器**里（跟浏览器 profile 绑定），
**跟邮箱账号无关** —— 换账号、换浏览器、清缓存就没了。

要存进存档，得让注入脚本把窗口快照（`{id, x, y, w, h, z, minimized, tearoff}` 列表）
POST 给我们，读档时再回灌。**这是独立一块，没做。**

做的时候有四条硬约束（先写下来，免得返工）：

| 约束 | 为什么 |
|---|---|
| **窗口标识要稳定** | 用 DOM 生成的 id 刷新后就对不上；必须用应用自己的窗口类型/id（explorer / mail / terminal…） |
| **坐标要归一化** | 存 `x/视口宽` 而不是绝对像素，否则 2560 宽的屏幕换到 1366 笔记本会跑到屏幕外 |
| **恢复要挑时机** | 必须等冷开场动画结束后再摆窗口，否则被动画覆盖 |
| **对不上就整体回默认** | 任一窗口类型不存在/坐标越界 ⇒ 全部回默认布局，不能摆出一半 |

---

## 5 · 三个动作
| 动作 | 接口 | 做什么 | 能找回吗 |
|---|---|---|---|
| 备份 | `POST /api/saves/backup` | 复制成 `backups/save-<ts>.json` | 能，可多份 |
| 归档 | `POST /api/admin/accounts/{slug}/archive` | 整个账号目录挪到 `data/_bak/accounts/` | 能；账号从列表消失 |
| 删除 | `POST /api/saves/delete` | 先复制到 `data/_bak/accounts/deleted/` 再删 | 能 |

## 6 · 排障

| 症状 | 先看什么 |
|---|---|
| 页面还是显示「发送验证码」/ 还有 Google | 浏览器有没有加载 `/nori-alephpro-login.js`（DevTools → Network）；反代是不是在跑；入口页 HTML 里有没有那一行 `<script>` |
| 点了「接入 AlephPro」没反应 | Console 有没有报错；`POST /api/auth/sign-in/email-otp` 的响应（400 = 邮箱格式被拒） |
| 登录后又被弹回闸门 | `GET /api/auth/get-session` 带 cookie 时是不是返回了 `null`（token 的 slug 前缀对不上账号） |
| 想恢复官方行为 | 把反代里的注入关掉（删掉 `needsLoginInjection` 那一段）即可，前端产物没动过 |

---

## 7 · 2026-12-25 旧系统收口（以新系统为准）

- 已删除旧登录接口 `auth/AuthController`（`/api/auth/login`、`/api/auth/logout`、`/api/auth/me`）与 `nori_account` cookie 兼容分支；`AccountAuth.who()` 现在只认官方 `better-auth.session_token`。
- 已删除旧槽位存档链：`save/SaveController`（`/api/admin/saves*`）、`save/FileSaveStore` 及管理页对应面板；现存唯一存档链是 `/api/saves`（`AccountSaveController`）+ `/api/admin/accounts`（`AdminAccountController`）。
- 旧数据（`data/accounts` 10 个测试账号、`data/saves/slot-1.json`、`data/_bak`）已移入回收站 `/home/siniplise/.dsh/omni/trash/legacy-account-20261225/`；`data/manifest.json` 只剩空 `accounts`。
- 隔离口径：cookie 机制不变；不同账号必须隔离 **profile / 人格 / 世界 / 剧情 fact 进度 / uuid / 名称**。当前 `openWorld` / `restoreInLoop` 已能按账号恢复世界、facts 与台词闸门；剩余审计项记在 `docs/OPEN_QUESTIONS.md`。

