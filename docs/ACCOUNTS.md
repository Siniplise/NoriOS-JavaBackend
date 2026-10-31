# 登录与账号（一个邮箱 = 一份存档）

## 一句话

未登录访问 4183 一律 302 到 `/login`；输一个邮箱就能进，**一个邮箱对应一份存档**；
存档的备份/归档/删除在管理页 `/admin`。

---

## 1 · 登录

### 视觉与文案的来源（不是"我觉得好看"）

对着 `os.inori.ai` 现网抓的 assets 复刻，取其真实值：

| 元素 | 取值 | 来源 |
|---|---|---|
| 背景 | `#070809` | bundle 里的 `xae` |
| 正文 / 次要 / 分隔线 | `#e8eef2` / `rgba(232,238,242,.34)` / `rgba(232,238,242,.13)` | `LT` / `ZC` / `P8` |
| 高光（光点、扫描线） | `#5eead4` | `.auth-live`、`.auth-sweep` 的渐变 |
| 字体 | IBM Plex Mono（英文标签）+ Noto Sans SC / LXGW WenKai（中文） | `S_` / `Sae` / `wr` |
| 顶栏 | `FUTURUM`（字距 `.42em`，13px/500）+ 呼吸光点 + `访客通道 GUEST` | 官方 gate 组件 |
| 中央标记 | ALEF 三层（halo 模糊 / ghost 漂移 / core 实心），`clamp(96px,15vh,148px)` | 官方 `tw` 路径 + `.auth-*` 样式 |
| 面板宽度 / 呼吸周期 | `min(340px, 86vw)` / 6.4s | `.auth-panel` / `@keyframes auth-*-breathe` |
| 文案 | `登录` / `登录中…` / `登录失败，请重试` | i18n 里的 `login.*`（中文那份 `md`） |

**唯一刻意的差异**：官方是「账号 + 密码」（`login.accountLabel` / `passwordLabel`），
这里是**只有账号那一栏**，并且按用户要求**不验证**。

### 规则

- 格式：`****@****.****` —— local 非空、域名至少两段、TLD ≥ 2 个字符。
  等价正则见 `AccountAuth.EMAIL`；前后空白与大小写会被规范化（`A@B.CO` 与 `a@b.co` 是同一个账号）。
- **不做任何存在性验证**（不发信、不查 MX、不查重）。
- 第一次用某个邮件登录 ⇒ **自动开户**（没有注册流程）。
- 登录只决定"你是谁"；存档要显式点存/读（`/api/saves/*`）。

### 闸门（`auth.LoginGate`）

- 顺序必须**早于** `HttpReverseProxy`（`LOWEST_PRECEDENCE`），否则请求已经转给上游 exe，302 发不出去。
- 放行：`/login`、`/login.html`、`/api/auth/**`、`/admin*`、`/api/admin/**`、`/error`、图标。
- 开关：`--nori.auth.gate=off`。**只给集成测试用**——那些测试验的是反代/控制器，
  没有 cookie，闸门会把它们全变成 302，看起来像"反代坏了"。生产环境别关。

### 它挡不住什么

- **WebSocket 通道没有拦**（`ArcadeWebSocketProxy` 是另一个 handler）。
  懂协议的人仍能绕过登录连游戏——但 `/api/saves/**` 每个端点都自己校验 cookie，
  所以绕过去也只能玩，不能把进度写到别人名下。
- 这是一台**本地单用户**后端，"登录"解决的是"这份档是谁的"，不是"防住互联网上的攻击者"。
  cookie 里只有 slug、没有签名。要联网部署，这套必须重做。

---

## 2 · 账号目录

```
data/accounts/
  <slug>/
    profile.json            {email, slug, createdAt, lastSeenAt}   ← 唯一记录真实邮件的地方
    save.json               存档主体（与槽位存档同一套 schemaVersion）
    save.bak.json           上一次写入前的自动备份（覆盖式，只留一份）
    backups/save-<ts>.json  手工"备份"出的快照（可多份）
```

**为什么目录名不是邮件**：邮件里有 `@`/`+`/大小写，Windows 还不允许若干字符，
且大小写不敏感的文件系统会让 `A@b.co` 与 `a@b.co` 撞到同一个目录。
所以目录名用规整化的 slug（`nori.fan@example.com` → `nori-fan-example-com`），
真实邮件只写在 `profile.json`；撞车时给 slug 补一段 6 位哈希（`AccountStore.shortHash`）。

**写盘**：tmp + `ATOMIC_MOVE`，覆盖前先留 `save.bak.json`。半个 JSON 的存档比没有存档更糟。

---

## 3 · 存档里有什么（按用户 2026-11-01 的决定）

**只带 world 与 fact**：`phase / cartridge / ended / seq / facts[]` + 台词闸门 + 待播队列。

**记忆不进去**：仍归人格服务（25503）统一持有。
所以换个邮箱登录**还是同一个她**，只是游戏进度不同。

> 要改成"每个账号各自一份记忆"，前提是给 25503 加一个"导入 state"的入口——
> 它现在只有 `/reset`、`/reload`、`/act`，没有 import。这条没做是**有意的取舍**，
> 不是漏了：见 `docs/OPEN_QUESTIONS.md` 的 Q35。

---

## 4 · 三个动作（管理页按钮 / 接口）

| 动作 | 接口 | 做什么 | 能找回吗 |
|---|---|---|---|
| 备份 | `POST /api/saves/backup`<br>`POST /api/admin/accounts/{slug}/backup` | 把当前 `save.json` 复制成 `backups/save-<ts>.json` | 能，且有**很多份** |
| 归档 | `POST /api/admin/accounts/{slug}/archive` | 把**整个账号目录**挪到 `data/_bak/accounts/<slug>-<ts>/` | 能；账号从列表消失，再登录是空档 |
| 删除 | `POST /api/saves/delete`<br>`POST /api/admin/accounts/{slug}/delete` | 先复制一份到 `data/_bak/accounts/deleted/`，再删 `save.json` | 能（副本还在） |

**为什么"删除"也要先复制**：它在页面上是一个按钮，误点一次不该让进度彻底消失。
真正的"删干净"应该由人去 `_bak/` 里手动清——那种操作不该有一个一键入口。

**"备份"与覆盖前自动留的 `save.bak.json` 不是一回事**：后者只留一份、随写随替换，是防"写坏了"；
前者是用户主动留的历史版本，可以有很多份。

---

## 5 · 排障

| 症状 | 先看什么 |
|---|---|
| 打开 4183 一直是登录页 | 浏览器有没有 `nori_account` cookie（HttpOnly，开发者工具的 Application 里能看到） |
| 登录后还是被弹回 | 邮箱格式是不是被后端拒了（400 会带原因）；`AccountAuth.validEmail` |
| 管理页账号列表是空的 | `data/accounts/` 有没有内容；`paths` 相关配置没动过就不该是空的 |
| 读档点了没反应 | 曾经是 `Mono.fromFuture(null)` 变空完成（200 + 空 body），已修；看日志有没有"已读档" |
