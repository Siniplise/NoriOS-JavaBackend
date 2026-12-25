# 管理页改版设计（ADMIN_REDESIGN）

> 状态：调研完成，待评审；本文只描述设计，**不改任何生产代码**。
> 范围：`src/main/resources/static/admin.html` 与 `net.siniplise.noriosbackend.admin` 下的 6 个控制器。
> 关联：`docs/ACCOUNT_REDESIGN.md`（账户 = 世界 1:1 新模型，尚未落地）、`PROJECT-CARDS.md` R2（frontend/ 不改）。
> 术语：游戏内专有名词沿用现状（Nori、世界、存档、记忆、facts、台词进度、ColdOpen），不新造名字。

---

## 0. 结论先行

### 0.1 最重要的 5 个现状问题

1. **管理接口全部裸奔**：`/api/admin/**` 没有任何鉴权（无 Spring Security、无 WebFilter、无口令、不校验登录 cookie），危险动作唯一"刹车"是前端 `prompt("确认请输入 YES")` + 后端 body 里的 `{"confirm":"YES"}` 固定字符串。任何能连上管理端口的人都能抹记忆、删存档、归档账户。
2. **数据模型错位**：管理端仍读旧账户存储（`data/accounts/<uuid>/` + `data/manifest.json`，`AccountStore.list()`），页面看不到新模型的关键信息：worldId（`w-<uuid>`）、worldEpoch、persona 状态、save.json 结构、备份时间线。账户=世界 1:1 落地后，现有表格表达不了这套模型。
3. **缺少关键运维能力**：没有查看/解除活动账号锁的入口（两个账号互踢只能等重启或玩家登出）；没有"按账户抹除记忆"（现有 `reset-memory` 打的是 25503 人格服务，不按账户、不动存档/epoch）；没有账户详情、世界概览、恢复备份；`/api/admin/accounts/{id}/backups`、`/api/admin/accounts/migrate` 两个接口存在但页面从未调用。
4. **页面是"监控长卷"，不是"管理台"**：524 行单文件，8 个同级区块从上排到底（健康→运行时→账号→Nori→运维→配置），没导航、没搜索、没详情抽屉、没分页、没空/错/加载态。危险按钮（删除、不可撤销的运维动作）和只读指标并排；`alert/prompt` 打断操作，刷新即丢视图；页面还漏接了 `/api/admin/mods`。
5. **状态归属与数据新鲜度不清**：`/api/admin/ops` 与 `/api/admin/peek` 实际作用于"当前活动账号 + 25503 人格服务"，页面上没标"这是谁的"；没有活动账号时运维动作照样可点；只有健康 5 秒轮询（`setInterval(loadHealth, 5000)`），其余数据全靠手点刷新；健康列表与 peek 里的 `personaUp`、顶栏端口 pill 与 runtime 区块互相重复。

### 0.2 建议的最小可用改版范围（MVP）

**P0（安全止血）+ P1（纯前端重排）+ P1.5（解除活动锁）**，不依赖账户新模型：

- P0：新增管理端口令认证（`/api/admin/auth/{login,status,logout}` + `/api/admin/**` 统一 401），`admin.html` 加登录层与 401 拦截。
- P1：单文件内做左侧导航 + 顶栏状态 + 6 个视图卡片化重排；保留现有 14 个接口和全部功能；危险操作统一从 `prompt` 升级为 type-to-confirm 模态框；`mods`、`backups`、`migrate` 有只读入口。
- P1.5：`GET /api/admin/session` + `POST /api/admin/session/unlock`（直接调现有的 `SessionRuntime.closeWorld()`），解决第二个账号 409 的排障，不依赖 `ACCOUNT_REDESIGN` 的 S1/S2。
- P2（账户详情、抹除记忆、世界概览）与 `ACCOUNT_REDESIGN` 的账户存储改造同批实施，避免在旧存储上叠一层假接口。

---

## 1. 现状盘点

### 1.1 运行形态与权限现状

- 路由：`AdminUiController` 把 `GET /admin` 直接映射到 `classpath:static/admin.html`；页面是单文件、内联 CSS/JS、无构建链、无模板引擎。
- 鉴权：`admin/` 下 6 个控制器没有任何鉴权注解或过滤器；`grep` 全仓库没有 `SecurityWebFilterChain`、`HandlerInterceptor`、`adminToken` 之类配置。成员登录 cookie 是 `better-auth.session_token`（`AlephProAuthController.SESSION_COOKIE`，由 `AccountAuth.who()` 读取），管理端**不读**它。管理端安全性目前完全依赖"端口只绑本机/内网"这一部署假设。
- 存储现状：`AdminAccountController` 注入的是旧 `AccountStore`（根目录 `data/accounts`，另有 `data/manifest.json`；归档目录 `_bak/accounts`），不是 `docs/ACCOUNT_REDESIGN.md` 的 `accounts/<uuid>/profile.json + persona/ + save.json`。
- 会话现状：`SessionRuntime.activeAccount()` 返回当前活动账号 uuid；`setActiveAccount(uuid)`、`openWorld(uuid)`、`closeWorld()` 都能改这个锁。`closeWorld()` 会清 `activeAccount` 并把内存世界重置成空局（磁盘存档保留），是"解除活动锁"的现成落点。
- 静态资源目录（`src/main/resources/static/`）：`admin.html`、`nori-alephpro-login.js`、`admin.html.before-remove-legacy-account`。**`frontend/` 发行包不在这个目录，改 `admin.html` 不触犯 R2。**

### 1.2 现有页面分区（admin.html，524 行）

| 顺序 | 区块 / DOM | 数据来源 | 现有控件与展示 | 问题 |
|---|---|---|---|---|
| 1 | header 顶栏：`#port-game` `#port-admin` `#driver-state` `#updated` `#refresh` | `/api/admin/runtime` | 端口/驱动 pill、刷新按钮 | 与下方"驱动与节奏"重复；无页面导航，无全局状态/错误汇总 |
| 2 | 上游健康 `#health` | `GET /api/admin/health` | 探活卡片（up/ms/note） | 与 peek 的 `personaUp` 重复；只有它 5s 自动刷，其他区陈旧 |
| 3 | 驱动与节奏 `#runtime` | `GET /api/admin/runtime` | driver、ports、`nori.*` 属性；带 `-Dnori.game.driver=on -Dnori.game.stepMs=2200` 提示 | 属于"配置"却放在首屏；属性直接铺开 |
| 4 | 账号与存档 `#accounts` | `GET /api/admin/accounts` | 9 列表格（邮箱+uuid、最近进入、存档时间、阶段、facts、大小、记忆、备份、操作）；按钮 backup/archive/delete | 无活动标记列（返回里有 `active` 但页面没用）；无 worldId/worldEpoch/persona；无搜索/排序/分页；`backup` 无确认；`delete` 的确认文案与真实行为（先复制到 `_bak/accounts/deleted/` 再删）不一致；无详情 |
| 5 | Nori 现状 `#peek-*` | `GET /api/admin/peek` | 7 张指标卡 + 印象卡 + 注入预算层（PERSONA/CONTRACT/标准记忆字符数）+ 记忆/事实/最近上下文列表 + CONTRACT 全文 `<details>` | 不标"当前活动账号"；无活动账号时仍显示空/旧状态；全文长、无折叠/搜索；无自动刷新 |
| 6 | 运维 `#ops` | `GET /api/admin/ops` → `#ops` 卡片渲染 | 5 个动作按钮（label/hint/destructive 来自后端）；危险动作 `prompt` 输入 YES 后 `POST /api/admin/ops/{action}` body `{confirm:"YES"}`；结果写 `#op-result-<action>` | 不标作用域；无活动账号也能点；`prompt` 非安全机制；执行后只刷 peek，不刷 health/accounts |
| 7 | 生效中的配置 `#config` + `#config-meta` | `GET /api/admin/config`、`/config/meta` | 整棵 JSON 直接贴出；source/unknownKeys | 无折叠/搜索；长配置难读；无"只读"标记 |
| — | （无入口） | `GET /api/admin/mods` | 接口返回模组/失败信息 | **接口存在但页面未实现模组区** |
| — | （无入口） | `GET /api/admin/accounts/{id}/backups`、`POST /api/admin/accounts/migrate` | 备份清单、旧布局迁移 | **接口存在但页面从未调用** |

### 1.3 现有接口清单（全部无鉴权）

> 统一前缀 `/api/admin`。返回字段以源码为准；下表未列出的字段不要依赖。

| 方法 | 路径 | 作用 | 入参 | 返回要点 | 对应现状问题 |
|---|---|---|---|---|---|
| GET | `/admin` | 管理页 HTML | — | `static/admin.html` | 单页 8 区块无导航 |
| GET | `/api/admin/health` | 4 个上游串行探活（各 800ms，连上即 up，404 也算 up，空 url 记"未配置"） | — | `{at, items/hits:[{name,url,up,ms,note}]}` | 与 peek 的 personaUp 重复；5s 轮询 |
| GET | `/api/admin/runtime` | 驱动与运行参数 | — | `{driver, ports:{game,admin}, properties}`，properties 仅 `nori.*` 系统属性 | 顶栏重复；配置散落 |
| GET | `/api/admin/config` | 生效配置树（**不含密钥**，密钥只暴露 `*KeyEnv` 环境变量名） | — | 生效配置 JSON | 无折叠/搜索 |
| GET | `/api/admin/config/meta` | 配置来源与未知键 | — | `{source, unknownKeys}` | 信息少却占一块 |
| GET | `/api/admin/peek` | Nori 状态只读透视（人格服务 `/health`、`/state` 各 1.5s 超时；从 `nori_llm.log` 尾部 512KB 取 persona loaded；从 `n_llm.js` 提 CONTRACT；算标准记忆字符数） | — | `{at, personaUp, health, state, personaDir, personaFile, personaChars, personaVia, standardFile, standardChars, contract, contractItems, note}`；`state` 裁剪为 turns/act/persona/card/digest/valence/arousal/lastAt/_lastHits + linksCount/memoriesCount/factsCount + memories 末 40、facts 末 40、working 末 10 | 不标归属；无活动账号无空态；无刷新策略 |
| GET | `/api/admin/ops` | 运维动作目录（固定 5 条） | — | `[{action,label,hint,destructive}]`：`archive`、`reset-memory`、`reset-facts`、`reset-coldopen`、`reset-scriptstate` | hint 不说明"作用于当前活动账号" |
| POST | `/api/admin/ops/{action}` | 执行运维动作（在 `boundedElastic` 派发） | body `{"confirm":"YES"}` | `{ok, action, message, details:[...]}`；非 400 情况也可能 `ok:false` | `confirm` 非安全机制；不校验活动账号；页面只刷 peek |
| GET | `/api/admin/accounts` | 旧账户列表 | — | 数组，字段：`email,uuid,slug,createdAt,lastSeenAt,hasSave,savedAt,phase,facts,bytes,backups,memoryBytes,archived,active` | 旧存储；缺 worldId/worldEpoch/persona；`active` 页面未用 |
| GET | `/api/admin/accounts/{id}/backups` | 某账号备份列表 | path `id` | `{uuid, backups}` | 页面未接 |
| POST | `/api/admin/accounts/{id}/{action}` | 旧账户动作：`backup` / `archive` / `delete`（转到 `store.backup/archive/deleteSave`） | path `id`、`action`；body 被忽略 | `{ok, message}`；失败 400 也带 body；未知 action 返回 `ok:false` | 语义是旧模型；`delete` 实为先复制到 `_bak/accounts/deleted/` 再删存档（保留 profile）；`archive` 挪整个账号目录；页面只对 archive/delete 要 YES |
| POST | `/api/admin/accounts/migrate?dry=1` | 旧布局迁移：`dry=1`（默认）只看计划，`dry=0` 真搬（先全量备份） | query `dry`（0/1） | `{ok, applied, needed, backup, plans, warnings, summary}` | 页面未接 |
| GET | `/api/admin/mods` | 模组加载状态（失败可见） | — | `{apiVersion, mods:[{id,version}], cartridges, turnPolicies, staticRoots:[{mod,dir}], failures:[{source,reason}]}` | 页面未接 |
| GET | `/api/admin/accounts/{id}` | （现状不存在） | — | — | 无账户详情 |
| — | 会话/活动锁 | （现状不存在） | — | — | 无解锁入口 |

补充事实（写设计时必须记住）：

- `GET /api/admin/health` 的实现是串行探测 gameExe / TTS / persona(25503) / legacyProxy，单次最坏约 3.2s；5 秒轮询在慢上游时可能堆积请求，改版要加超时/防重入。
- `AdminOpsController` 的 `reset-memory` 调 `POST {persona}/reset`；`reset-facts` 调 `SessionRuntime.resetWorld("admin reset-facts")` 并改写 `paths.personaDir/nori_llm_state.json`（先归档到 `_bak/<yyyyMMdd_HHmmss>/`）；`reset-coldopen` 调 `POST {persona}/act {"act":1}`；`reset-scriptstate` 只清台词闸门。`paths.personaDir` 未配置时这些动作会抛异常——页面上表现成"点了没反应/报错"。
- `AccountStore` 的 `backups(id)` 条目结构、`AdminUiController` 的 `Cache-Control` 策略以源码为准，改版实现时再核对。

---

## 2. 目标设计

参考宝塔面板 / 1Panel 的信息架构：**左侧固定导航 + 顶栏全局状态 + 右侧卡片式工作区**；监控与操作分离；危险操作集中在明确的"危险区"并强制二次确认；列表→详情用抽屉，不跳页。

### 2.1 总体线框

```
┌───────────────┬──────────────────────────────────────────────────────────────┐
│ Nori 管理台    │ 顶栏：● 健康 4/4  │ 端口 8788/8789 │ 驱动 on      │ 活动账户 x │
│               │       [刷新] [退出]                                         │
│ ▸ 概览         ├──────────────────────────────────────────────────────────────┤
│ ▸ 账户管理     │ 视图标题 + 一句说明                                          │
│ ▸ 世界 / 存档  │ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐        │
│ ▸ Nori 状态    │ │ 上游健康   │ │ 当前活动   │ │ 世界       │ │ Nori 摘要  │        │
│ ▸ 运维操作     │ └──────────┘ └──────────┘ └──────────┘ └──────────┘        │
│ ▸ 配置与模组   │ ┌──────────────────── 卡片 / 表格 / 详情 ────────────────┐  │
│ ▸ 日志         │ │ ...                                                    │  │
│               │ └────────────────────────────────────────────────────────┘  │
│               │ ⚠ 危险操作区（红色描边，仅此处放不可逆动作）                  │
└───────────────┴──────────────────────────────────────────────────────────────┘
```

- 导航 7 项（日志可选，见 3.3 接口 12）：**概览 / 账户管理 / 世界·存档 / Nori 状态 / 运维操作 / 配置与模组 / 日志**。
- 顶栏全局状态：健康汇总（绿灯数/总数）、端口、驱动状态、当前活动账户（邮箱或"无"）、最近刷新时间、手动刷新、退出登录。健康红灯可点，跳到概览的健康详情。
- 每屏只承担一类任务；顶栏是**唯一**的全局状态源，页面内不再重复"端口 pill""personaUp"这类信息（可保留在详情里但降级为小字）。

### 2.2 各分区内容

| 分区 | 目的 | 控件 | 展示数据 | 危险操作与二次确认 |
|---|---|---|---|---|
| **概览**（默认） | 5 秒看懂"现在能不能用、谁在线" | 健康卡、活动账户卡、世界摘要卡、Nori 摘要卡、快捷入口；"刷新" | 4 条探活（name/up/ms/note）；runtime 的 driver/端口；`session` 的 active（email/uuid/worldId/worldEpoch）；world overview 的 save/facts/阶段；peek 核心 4 指标（turns、mood、trust/intimacy、记忆/事实） | 无 |
| **账户管理** | 一眼看到所有账户及其"世界"状态，能安全地备份/归档/抹除/解锁 | 搜索（邮箱/uuid）、筛选（活动/有存档/已归档）、排序；表格行点击开详情抽屉；行内"备份"；抽屉内"备份 / 归档 / 抹除记忆 / 删除存档 / 解除活动锁"；"查看备份"；"迁移计划（旧布局）" | 表格列：邮箱（活动徽标）、uuid 短码、worldId、worldEpoch、最近进入、存档时间、阶段、facts、世界大小、persona 大小、记忆大小、备份数。抽屉：profile、save 摘要、persona 摘要、备份时间线、活跃锁状态 | **归档**（整目录移走，不可逆但留副本）：modal 列明去向 `_bak/accounts/` 与影响，输入"确认归档"；**抹除记忆**（不可恢复）：modal 写明删哪些目录、worldEpoch+1、玩家端重置、旧数据**不保留**，输入完整 uuid 才启用按钮；**删除存档**：modal 说明只删 save、保留 persona/profile，输入 uuid 后 6 位；**解除活动锁**：说明玩家会掉线/需重新登录 |
| **世界 / 存档** | 看当前世界处于哪一版、有哪些档 | 世界概览卡（worldId 稳定不变、epoch、阶段、facts、剧情进度）；备份时间线（时间、大小、来源）；"立即备份"；恢复备份（P3 待定） | `world/overview`；`accounts/{uuid}/backups`；save 的 phase/facts/scriptProgress（有多少展多少，不塞全文） | 恢复备份（若做）：red modal + 输入目标 epoch/时间戳；仅该账户当前活动时允许 |
| **Nori 状态透视** | 排查"她为什么这样" | 指标卡；印象卡；注入预算三行；记忆列表（倒序、importance 分色、可折叠）/facts 列表/最近上下文；"复制诊断信息"；手动刷新 | 全部来自 `GET /api/admin/peek`；顶部显式标注"当前活动账户：<email>（无则显示空态）" | 无（严格只读；按钮只要"刷新/复制"） |
| **运维操作** | 排障用的进程级动作，标明"非玩家入口" | 动作卡（label/hint/destructive 来自 `GET /ops`）；"执行中…"态；结果显示区；活动账户提示条；"解除活动锁"卡 | `ops` 目录与执行结果；`session` | 所有 `destructive=true` 动作：red modal，输入动作中文名；说明"作用于当前活动账户，先自动归档到 `_bak/`"；无活动账户时整区置灰并提示 |
| **配置与模组** | 只读核对运行配置与模组失败 | 配置树折叠 + 关键字过滤；source/unknownKeys；runtime 属性；模组表（id/version）、cartridges/turnPolicies/staticRoots、**失败列表高亮** | `config`、`config/meta`、`runtime`、`mods` | 无写操作（配置只读；本页不提供改配置入口） |
| **日志**（P3，可选） | 不用 SSH 也能看 `nori_llm.log` 尾巴 | 文件下拉（白名单）+ 行数 + 暂停/继续自动刷新 + 复制 | 见接口 12 | 无 |

### 2.3 危险动作统一规范

| 等级 | 例子 | 交互 | 后端兜底 |
|---|---|---|---|
| L0 只读 | 看健康、peek、config | 直接点 | — |
| L1 可逆留副本 | 备份、迁移 dry-run | 单击；toast 显示结果与副本位置 | 写前备份 |
| L2 破坏但留副本 | 归档、删除存档、重置类运维 | modal：标题、影响清单、去向/备份路径、"取消/确认"按钮；输入动作名或 uuid 后 6 位才启用确认 | 写前自动归档；记录审计日志 |
| L3 不可恢复 | 抹除记忆（按 `ACCOUNT_REDESIGN` 不保留抹除前备份）、删除账户 | 红色 modal：影响 + "不可恢复"红字 + 完整 uuid 输入校验 + 按钮执行中禁用 | 鉴权 + 目标存在校验 + 活动账户处理 + 审计日志 |

硬规则：

- **`confirm` 字段保留作为防误触/幂等标记，但绝不当作安全机制**；安全靠鉴权 + CSRF 防护 + 服务端校验。
- 所有确认文案必须与实际行为一致（文件名、目录、是否保留副本、worldEpoch 是否 +1），不准再出现"他会从列表消失"这类口语化猜测。
- 同一时刻同一动作按钮只允许一次请求（禁用 + 幂等）；失败时保留 modal 或显示可复制的错误原文。
- 操作结束后自动刷新受影响的视图（账户动作 → 账户+世界+概览；运维动作 → peek+概览；配置动作无）。

### 2.4 视觉与组件（低依赖）

- 延续现有深色变量（`--bg #0f1115`、`--panel #171a21`、`--panel-2 #1e222b`、`--line #2a2f3a`、`--accent #7c9cff`），新增语义色：`--ok`、`--warn`、`--bad`、`--danger-bg`。不引外部字体/CDN/组件库（管理页可能在无外网的内网使用）。
- 布局：CSS Grid 两栏（侧栏 208px + 主区）；≤960px 侧栏收到顶部横向滚动条，表格横向滚动。
- 组件只用原生：`<nav>`、`<table>`、`<details>`、`<dialog>`（或自绘 modal + 焦点管理）、`<template>`、CSS 变量；图标用内联 SVG 或字符，不引图标库。
- 表格行高、卡片间距、按钮 disabled/focus-visible 都要有状态；空态、加载态（骨架/占位）、错误态（含"重试"）三态统一。
- 长内容（CONTRACT、配置树、记忆）默认折叠并支持过滤；数字用 `toLocaleString`；时间统一 `MM-DD HH:mm` + 悬停显示完整 ISO。

---

## 3. 需要新增/调整的后端接口

### 3.1 总原则

- **鉴权先于一切**：除 `/api/admin/auth/{status,login}` 外，`/api/admin/**` 全部要求已认证（含 `/api/admin/mods`、`/api/admin/health`、`/api/admin/peek`、`/api/admin/ops`、`/api/admin/accounts/**`）。`GET /admin` 本身可公开返回壳页面（不含数据），页面登录后拿数据。
- **返回统一**：新增接口用 `{ok, message, data}`；旧接口保持现有形状并逐步加字段，避免一次性破坏前端/脚本。
- **作用域显式**：凡是作用于"当前活动账户"的接口，在响应里带 `scope: {uuid, email, worldId, worldEpoch}`（或 `scope:null`）；没有活动账户时写接口返回 409，而不是静默成功。
- **新模型对齐**：账户=世界 1:1 的路径常量建议集中到一个 `AccountPaths`：`accountsRoot/<uuid>/profile.json`、`persona/state.json`、`persona/**`、`save.json`、`save.bak.json`、`backups/`；`worldId = "w-" + uuid`；`worldEpoch` 存在 profile.json。接口实现不要各自拼路径。
- **审计**：所有写接口记一行结构化日志（时间、actor=admin、动作、目标 uuid、before/after epoch、结果）；可选新增 `GET /api/admin/audit?limit=50` 供页面展示最近操作。

### 3.2 鉴权设计

推荐方案（改动最小、可运维）：

| 项 | 设计 |
|---|---|
| 凭据来源 | 配置项 `admin.passwordEnv`（默认 `NORI_ADMIN_PASSWORD`）指向的环境变量；**不把口令写进不入库的配置文件明文**。环境变量缺失时：若 `admin.auth.enabled` 为 true 则启动失败并明确报错（不静默放开），为 false 才禁用鉴权（仅本机调试）。 |
| 会话 | 登录成功发 `Set-Cookie: nori_admin_session=<随机token>; Path=/; HttpOnly; SameSite=Strict`（HTTPS 下加 `Secure`）。会话存内存（重启失效）或服务端文件（可选 TTL，默认 12h）。 |
| 脚本通道 | Header `X-Admin-Token: <token>`（独立随机 token，配置 `admin.apiTokenEnv`，默认关闭）供 curl/自动化使用；无 cookie 时也认它。 |
| CSRF | 变更请求要求 `Content-Type: application/json` 且带 `X-Requested-With: admin`；配合 `SameSite=Strict` 与 Origin 校验。 |
| 限流 | 登录失败按来源 IP 简单节流（如 5 次/分钟，内存计数）；只记条数不记口令。 |
| 生效范围 | 优先级：`/api/admin/auth/**` 放行；其余 `/api/admin/**` 全部校验；`/admin` 静态壳放行。 |

新增/调整接口：

| 方法 | 路径 | 入参 | 返回 | 鉴权 |
|---|---|---|---|---|
| GET | `/api/admin/auth/status` | — | `{authenticated:boolean, authMode:"cookie"\|"token"\|"off", expiresAt?}` | 放行 |
| POST | `/api/admin/auth/login` | `{password}` | 200 `{ok:true, expiresAt}` + Set-Cookie；401 `{ok:false, message}` | 放行 |
| POST | `/api/admin/auth/logout` | — | `{ok:true}` + 清 cookie | 需登录 |

### 3.3 新增与调整接口

> 下列 P2 接口依赖 `ACCOUNT_REDESIGN` 的 S1（AccountStore 新布局）/S2（PersonaStore）落地；P1.5 的 session 接口不依赖新模型，可先做。

| # | 方法 | 路径 | 阶段 | 入参 | 返回要点 | 鉴权 | 说明 |
|---|---|---|---|---|---|---|---|
| 1 | GET | `/api/admin/session` | P1.5 | — | `{active:{uuid,email,worldId,worldEpoch,lastSeenAt}\|null, startedAt, ports:{game,admin}}` | 需登录 | 读 `SessionRuntime.activeAccount()` + `AccountStore.profile`；**不泄漏**其他账号信息 |
| 2 | POST | `/api/admin/session/unlock` | P1.5 | 无 body（可选 `{confirm:"YES"}`） | `{ok:true, wasActive:{uuid,email,worldId,worldEpoch}\|null, message}` | 需登录 | 调 `SessionRuntime.closeWorld()`：清 `activeAccount`、内存世界重置为空局（磁盘存档保留）。不主动清玩家 cookie；页面提示"玩家需重新登录"。若实现幂等：无活动账户时返回 `{ok:true, wasActive:null}` |
| 3 | GET | `/api/admin/accounts` | P2（调整） | — | 现有字段 **+** `worldId, worldEpoch, personaExists, personaBytes, worldBytes, locked`；保留 `active` 兼容 | 需登录 | 数据源切到新账户布局；`locked` = 该 uuid 是否 `activeAccount`；旧字段在迁移期保留 |
| 4 | GET | `/api/admin/accounts/{uuid}` | P2（新增） | path uuid | `{profile:{email,uuid,slug,createdAt,lastSeenAt,worldEpoch}, worldId, worldEpoch, save:{exists,savedAt,bytes,phase?,facts?,scriptProgress?}, persona:{exists,bytes,mood?,turns?,act?}, memory:{bytes?,memories?}, backups:[...], active:boolean}` | 需登录 | 聚合只读；**不返回**完整 persona state / 全文记忆（走 peek 的裁剪视图）；不存在返回 404 |
| 5 | POST | `/api/admin/accounts/{uuid}/erase-memory` | P2（新增） | `{confirm:"YES", confirmUuid:"<uuid>"}` | `{ok:true, action:"erase-memory", uuid, worldId, worldEpoch, wasActive:boolean}` | 需登录 | 复用账户设计里的抹除服务（清 `persona/**`、`save.json`、`save.bak.json`、`backups/`、旧 `memory/**`；profile 保留；`worldEpoch+1`；**按设计不保留抹除前备份**）。若该账户是活动账户：先 `closeWorld()`，再执行；保存后若原本活动，视实现决定是否重开空世界（建议：不自动重开，让玩家重新登录触发 ColdOpen）。`confirmUuid` 必须等于目标 uuid，防止 POST 到错行 |
| 6 | POST | `/api/admin/accounts/{uuid}/{action}` | P2（调整） | path `action` ∈ `backup\|archive\|delete` | 保持 `{ok, message}`；失败 400 带 body | 需登录 | 语义对齐新模型：**backup**=复制 `save.json`+`persona/state.json`（+现有等价物）到 `accounts/<uuid>/backups/<时间戳>/`；**archive**=整账户目录移到 `_bak/accounts/`（profile 一起走，列表消失）；**delete**=只删存档（`save.json`、`save.bak.json`、`backups/`），保留 profile/persona，**不动 worldEpoch**。抹除记忆只走 #5，避免两个入口语义打架 |
| 7 | GET | `/api/admin/accounts/{uuid}/backups` | P2（调整/保留） | path uuid | `{uuid, backups:[{name\|at, bytes}]}` | 需登录 | 新布局 `accounts/<uuid>/backups/`；具体条目结构以实现为准，页面按"时间+大小"渲染 |
| 8 | GET | `/api/admin/world/overview` | P2（新增） | — | `{active:{uuid,email,worldId,worldEpoch,save:{exists,savedAt,bytes,phase?,facts?,scriptProgress?},persona:{exists,bytes,...},backups:n,lastSeenAt}\|null}` | 需登录 | 无活动账户返回 `{active:null}`（200），页面显示空态 |
| 9 | POST | `/api/admin/ops/{action}` | P1 可选/P2（调整） | 保持 `{confirm:"YES"}`；action ∈ 现有 5 个 | `{ok, action, message, details, scope:{uuid,worldId,worldEpoch}}`；无活动账户 409 `{ok:false, message}` | 需登录 | 入口校验活动账户；`scope` 用于前端回显"作用在谁身上"；现有动作行为不变（仍打 25503/内存世界/state 文件），页面明确"非玩家入口、不替代账户级抹除" |
| 10 | GET | `/api/admin/mods` | P1（接入） | — | 不变 | 需登录 | 页面新增模组区与失败高亮 |
| 11 | POST | `/api/admin/accounts/migrate?dry=1` | P1（接入） | query `dry` | 不变 | 需登录 | 页面提供"查看迁移计划/执行（dry=0）"，执行走 L2 确认；旧布局迁移完后可隐藏 |
| 12 | GET | `/api/admin/logs?file=<name>&lines=200` | P3（可选新增） | query `file`（白名单）、`lines`（1–2000，默认 200） | `{file, lines:[string], truncated:boolean, bytes}`；未配置日志目录返回 `{available:false}`；非白名单 400 | 需登录 | 只读尾部；白名单至少 `nori_llm.log`，路径从 `paths.personaDir` 推导；不要把任意文件读做成通用接口 |

补充：

- `GET /api/admin/health`、`/runtime`、`/config`、`/config/meta`、`/peek` 不改形状，只加鉴权；前端改为按视图懒加载。
- `GET /api/admin/peek` 可以加一个可选 query `?uuid=` 以支持"看某个非活动账户的裁剪状态"吗？**MVP 不做**：peek 数据来自 25503 活状态，按非活动账户没有意义；页面只展示"当前活动账户"，并在无活动账户时明确空态。
- 所有新接口的鉴权失败统一 `401 {ok:false, message:"未登录或会话已过期"}`；权限/来源不符 `403`；目标不存在 `404`；状态冲突（无活动账户、已被归档、uuid 不匹配）`409`；参数非法 `400`。

### 3.4 与 ACCOUNT_REDESIGN 的实现依赖

- P1.5 只依赖现有 `SessionRuntime.closeWorld()` 与 `SessionRuntime.activeAccount()`，**不依赖**新存储，可先于账户重设计上线。
- P2 的 #3–#8 依赖 S1/S2 的 `AccountStore`/`AccountPaths`/`PersonaStore` 与抹除服务；**不要**在旧 `AccountStore` 上先造"erase-memory"（会把 epoch 写进错误的位置）。建议 P2 与账户重设计合批，接口字段按 3.3 冻结后再改页面。
- 旧模型下 `/api/admin/accounts/migrate` 存在；新模型落地后该入口保留只读计划或移除，页面按返回的 `warnings` 处理。

---

## 4. 前端实现建议

### 4.1 文件形态

- **首选**：继续单文件 `src/main/resources/static/admin.html`，内联 `<style>` + `<script>`，零构建链、零外部依赖。当前 524 行，目标控制到约 1000–1200 行；超过 ~1400 行或需要多人并行改时再拆。
- **拆分方案（备选，不改 R2）**：`static/admin/admin.css`、`static/admin/admin.js`、`static/admin/admin.app.js`，页面用相对路径引用；`GET /admin` 仍由 `AdminUiController` 返回壳 HTML，静态资源走 Spring Boot 默认静态映射（`/**`），与 `/admin` 精确映射不冲突。**不要**把 `frontend/` 发行包纳入改动，也不要在 `frontend/` 下新增文件。
- **备份**：动 `admin.html` 前先复制 `admin.html.before-admin-redesign`（同目录）；还原即覆盖回原名。新控制器/过滤器独立成文件，回退只删新增文件 + 还原配置开关。

### 4.2 路由与视图

- 用 **hash 路由**：`#/overview`、`#/accounts`、`#/accounts?uuid=<uuid>`、`#/world`、`#/nori`、`#/ops`、`#/config`、`#/mods`、`#/logs`。无需改后端路由，刷新保持当前视图，直接打开 `/admin#/accounts` 可定位。
- 视图切换用 `hidden` 属性控制容器（保留 DOM 状态），不重建整页；数组渲染用 `textContent`/`esc()`，**禁止把接口数据直接拼进 innerHTML 而不转义**（现状已有 `esc()`，延续）。
- 侧栏当前项用 `aria-current="page"`；支持键盘 Tab/Enter 与 Esc 关 modal；移动端侧栏折叠为抽屉，表格加横向滚动容器。

### 4.3 与现有 /admin 路由、鉴权衔接

- `GET /admin` 保持现状（直接返回 `admin.html`），不在服务端做登录跳转，避免把页面缓存/退出逻辑复杂化。
- 页面启动顺序：`GET /api/admin/auth/status` → 已认证：渲染主界面并进入 hash 视图；未认证：显示口令登录层（覆盖全屏，不请求业务接口）。登录 `POST /api/admin/auth/login` 成功后重跑启动流程；失败显示后端 `message`，保留输入框并清空口令。
- 统一 `api(url, opts)` 封装：
  - 默认 `credentials: "same-origin"`、`Accept: application/json`；
  - 写请求加 `Content-Type: application/json`、`X-Requested-With: admin`；
  - `401`：清空界面数据、回到登录层，保留当前 hash 以便登录后回到原视图；
  - 其他非 2xx：抛出带 `status` 与后端 `message` 的错误，页面按视图渲染错误卡/重试按钮，**不再用 `alert`**；
  - 超时（AbortController，如 15s）与并发防重入（按 URL/动作去重，避免健康轮询堆积）。
- 登录态只依赖服务端 `HttpOnly` cookie；**不把口令写入 localStorage/sessionStorage**（如为"记住我"做本地保存，只能存不可逆标记或干脆不做）。退出调 `/api/admin/auth/logout` 后回登录层。
- 如果同时启用 `X-Admin-Token` 脚本通道：页面仍走 cookie，token 仅在 curl 文档里说明，不在浏览器里展示/保存。

### 4.4 刷新与数据策略

- 进入视图时懒加载该视图所需接口；`#/overview` 每 5s 轮询 `health`（页面不可见时暂停，`visibilitychange`），其他数据 30s 或手动刷新；`#/peek` 手动 + 可选 30s；账户/世界/配置不自动轮询，避免打断操作。
- 每次请求带"上次更新"时间；失败时保留旧数据并标"数据可能过期"，不要整屏清空。
- 写操作成功后刷新相关视图（封装的 `refreshAfter(action)` 映射表）；写操作进行中禁用按钮并显示 loading。
- 危险操作 modal 用统一组件：`openConfirm({title, lines, confirmWord, danger, onConfirm})`；`confirmWord` 未匹配时按钮 disabled；执行中显示"执行中…"；失败把错误原文放进 modal（可复制）。

### 4.5 现状代码的复用与保留

- 保留 `esc/num/metric/ts/rel/fmtBytes/getJson/postJson` 等工具函数（补 `postJson` 的 `X-Requested-With`、401 处理与超时）；保留现有视觉变量与深色风格。
- `refreshAll()` 拆成按视图加载；`setInterval(loadHealth, 5000)` 迁到概览视图生命周期并加暂停逻辑。
- 现有 UI 文案（"还没有人登录过""未配置 paths.personaDir"等）可保留，但新增/改写的说明必须准确标出"作用于当前活动账户/不可恢复/目录去向"。

---

## 5. 分阶段实施清单与验收点

### 阶段 P0：鉴权与安全刹车（约 1 天）

改动：新增 `AdminAuthFilter`（或等价 WebFilter）+ `AdminAuthController`（`/api/admin/auth/{status,login,logout}`）；`admin.html` 增加登录层、401 拦截、退出按钮；配置里补 `admin.passwordEnv`/`admin.apiTokenEnv`/`admin.auth.enabled`（默认 true，缺环境变量启动失败）；所有 `/api/admin/**` 除 auth 外校验。

浏览器/命令行验收：

1. 无凭据：`curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:<admin端口>/api/admin/accounts` → `401`；同一命令带 `-H "X-Admin-Token: $NORI_ADMIN_API_TOKEN"` → `200`。
2. 浏览器打开 `/admin`：先出现登录层且**没有**任何业务接口成功响应；错误口令 → 明确报错、输入框仍可用；正确口令 → 进入概览。
3. 刷新页面仍保持登录（cookie 生效）；退出后回登录层，再请求接口 401；重启服务后旧 cookie 失效（内存会话）或按 TTL 失效。
4. 故意改坏口令/删环境变量重启：服务明确报"管理口令未配置"，不静默放开。
5. 鉴权开启后，原有 14 个接口带上 cookie/脚本 token 仍全部可用（现有功能回归）。

### 阶段 P1：信息架构重构（接口不变，约 1–2 天）

改动：左侧导航 + 顶栏 + 7 视图；把现有健康/runtime/accounts/peek/ops/config 全部迁入对应视图；危险操作从 `prompt` 改统一 modal；接入 `mods` 只读区；错误/空/加载态统一；`backups` 列表与 `migrate` 入口（调用现有接口，不做新后端）。

浏览器验收：

1. 7 个导航项都能到达且 hash 可刷新；桌面 1440×900 与窄屏 390×844 无横向溢出（表格可横滑）。
2. 概览健康卡与旧 `#health` 完全一致（4 项），5s 更新；切走视图后轮询暂停（Network 面板可见）。
3. 账户表所有旧列与按钮都能用：backup 成功、archive/delete 走 modal 输字后成功；取消则**不发请求**（Network 面板核对）；`active` 账号有徽标（若接口已返回）。
4. peek 视图字段与旧页一致（指标卡、card、三行注入预算、记忆/facts/working、CONTRACT 折叠）；无活动账号时显示空态而非报错。
5. ops 视图 5 个动作按钮均由 `GET /api/admin/ops` 渲染；危险动作 modal 输错字按钮不可用，输对后成功并刷新 peek；`destructive=false` 的动作可单击。
6. config 视图可折叠/搜索，密钥位置只显示 `*KeyEnv` 名称；mods 视图能显示 `failures`（若为空显示"无失败"）。
7. 控制台无未捕获异常；所有旧功能在不改后端的前提下可用。

### 阶段 P1.5：活动锁查看与解除（不依赖账户新模型，约 0.5–1 天）

改动：`GET /api/admin/session`、`POST /api/admin/session/unlock`（调 `closeWorld()`）；概览/顶栏显示活动账户；账户行显示"活动"列；提供"解除活动锁"按钮（L2 modal）。

验收：

1. 玩家登录账号 A：顶栏与概览显示 A（email、uuid）；`GET /api/admin/session` 返回 A。
2. 第二浏览器/账号 B 登录被 409 时：管理页点"解除活动锁"→ 接口 `{ok:true, wasActive:{...A...}}`；随后 B 再登录成功；A 的旧页面操作被拒或按现有设计提示重新登录（以实际登录实现为准）。
3. 无活动账户时解锁返回 `{ok:true, wasActive:null}`，按钮可置灰但接口幂等；不会误删任何存档（核对 `accounts/<uuid>/save.json` 仍在）。
4. 解锁后管理页 `peek` 显示无活动账户空态；`session` 为 null。

### 阶段 P2：账户=世界模型（与 `ACCOUNT_REDESIGN` 同批，约 2–3 天）

改动：`/accounts` 加字段、`/accounts/{uuid}`、`/world/overview`、`/accounts/{uuid}/erase-memory`；`backup/archive/delete` 语义对齐新布局；`ops` 加活动账户校验与 `scope`；页面账户详情抽屉、抹除记忆（L3 输入完整 uuid）、世界概览、备份时间线。

验收（按 `ACCOUNT_REDESIGN` 的验收一起做）：

1. 账户行显示 `worldId=w-<uuid>`、`worldEpoch`、persona/save 大小；活动账户 `locked=true`；`/api/admin/accounts/{uuid}` 返回与磁盘 `accounts/<uuid>/` 结构一致（浏览器打开 `#/accounts?uuid=...`）。
2. 抹除记忆：modal 必须输入完整 uuid 才可点；执行后该行 `worldEpoch+1`、`save` 不存在、`persona` 重新初始化、`profile` 仍在；这是活动账户时，玩家侧走到冷开场（按账户设计验收）；磁盘上 `persona/**`、`save.json`、`save.bak.json`、`backups/`、旧 `memory/**` 已清、`profile.json` 的 epoch 递增。
3. 抹除后不残留旧世界：`GET /api/admin/world/overview` 的 epoch/facts 正确；`GET /api/admin/peek` 在玩家重新登录前为空态/旧值清零（以实际实现为准，必须验证）。
4. 无活动账户时点 `ops`/抹除：页面置灰或收到 409，且磁盘无变化（对比文件 mtime）。
5. `backup`/`archive`/`delete` 在新布局下分别验证：backup 写进 `accounts/<uuid>/backups/`；archive 把整目录移到 `_bak/accounts/`（含 profile）；delete 只删存档、profile/persona 与 epoch 不变。
6. 旧布局迁移入口（若保留）在页面可查看计划，`dry=1` 不改磁盘；`dry=0` 走 L2 确认且先备份。

### 阶段 P3：完善（约 1–2 天）

改动：日志视图（接口 12，若做）、审计尾（可选）、配置搜索/折叠优化、模组失败详情、移动端与可访问性、复制诊断信息、必要的空/错/加载态收尾。

验收：

1. 日志视图能切换白名单文件、暂停/继续刷新、复制；非白名单文件名返回 400 并在页面提示。
2. 配置搜索命中高亮；折叠状态刷新后保持（sessionStorage 仅存 UI 偏好，不存任何凭据）。
3. 键盘可完成：打开 modal、Esc 取消、Tab 不逃出 modal、Enter 触发确认（输入匹配后）。
4. 慢上游（停掉 25503）时健康区不卡死其他视图；错误有重试；无未捕获异常。

### 总验收与回滚

- 每阶段完成后：`git status` 只包含预期的文件（`admin.html`、`admin/` 下新增类、配置文档/样例、本设计文档）；不跑构建、不改 `frontend/`。
- 回滚：还原 `admin.html.before-admin-redesign`；删除新增的鉴权过滤器/控制器并把 `admin.auth.enabled` 置 false（仅限本机排障，默认保持 true）；P2 接口未上线时页面按 `/auth/status` 与接口可用性降级隐藏。
- 遗留决策（需评审时确认）：`delete` 是否保留"仅删存档"语义（本文建议保留）；`erase-memory` 后活动会话是否自动重开空世界（本文建议不自动重开，让玩家重新登录）；`ops` 五个动作在新模型下是保留为 25503 排障还是改为账户级操作（本文建议保留现状 + 明确标注作用域，账户级统一走账户页）。


## 实施状态（2026-12-25）

- P0 鉴权：`AdminAuthController` / `AdminAuthFilter` / `AdminAuthService` 已落地；`/api/admin/**` 未登录 401，口令来自 `NORI_ADMIN_PASSWORD`，未设置时启动生成临时口令。
- P1 布局：`src/main/resources/static/admin.html` 已重写（侧栏 + 顶栏 + 分区 + 详情抽屉 + 模态确认 + 搜索/筛选 + 超时/空态）；已接入 `/api/admin/mods`、账户备份、旧布局迁移（dry-run/执行）。
- P1.5：`GET /api/admin/session`、`POST /api/admin/session/unlock` 已落地；`unlock` 的空响应 bug 已修。
- P2：账户详情 `GET /api/admin/accounts/{uuid}`、按账户抹除、世界概览 `GET /api/admin/world/overview` 已落地。
- 浏览器实测记录见 `docs/HANDOFF.md` 2026-12-25 节；全量测试 894 / 0 failures。
- 仍遗留：`AdminPeekController` 读 25503 `/state` 与账户人格目录不一致；运维确认措辞/按钮在后端拒绝时仍会提交（由返回 `ok=false` 展示）。
