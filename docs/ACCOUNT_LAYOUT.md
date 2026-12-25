# 账号资产布局（uuid 目录 + manifest.json）

> 用户 2026-11-07 提出：**每个账号用自己的 uuid 做目录名，账号全部资产（记忆 / 世界 / 状态）都放在里面，
> 另有一个 `manifest.json` 记录「邮件 ↔ uuid」映射。**
>
> **状态：已实施（2026-11-07）。** 实施结果与偏差见文末 §8。

---

## 0 · 为什么要改（现在这套的具体毛病）

现在：

```
data/accounts/<slug>/          ← 目录名是邮件规整化后的 slug
  profile.json
  save.json
  save.bak.json
  backups/
data/memory/<memoryId>/        ← 记忆在**另一个根**下
```

四个具体问题：

| 问题 | 具体后果 |
|---|---|
| 目录名是 slug | 一是可读性用不上（谁看目录猜得到 `si-t1-futurum-com` 是谁？）；二是要维护撞车逻辑（`slugOf` + `shortHash` + 大小写不敏感文件系统） |
| 资产分散在两个根 | 归档 / 删除 / 备份要同时动 `accounts/` 与 `memory/`，**任一处漏掉就是"账号还在、记忆丢了"** |
| 没有索引 | 登录一次要 `Files.list` 扫目录、逐个读 `profile.json` 找邮件；管理页列 10 个账号要读 10 个文件 |
| `memoryId` 与账号是两套 id | 现在的 `memoryId` 是为了"将来多周目"预留的，但实际从没被写过。两套 id 只增加了心智负担 |

**目标**：一个 uuid 就是一个人，目录即档案，索引单独一份。

---

## 1 · 目标布局

```
data/
  manifest.json                        ← 唯一索引：邮件 ↔ uuid（人读 / 排障 / 迁移都用它）
  accounts/
    8f3c2b1a9d4e4f7a8b6c5d4e3f2a1b0c/  ← 目录名 = uuid32（无横线，与现在的 memoryId 同形）
      profile.json                     {email, uuid, slug, createdAt, lastSeenAt, memoryId}
      save.json                        SaveGame（world 状态 + fact + 台词闸门 + ui，schema 2）
      save.bak.json                    写坏时的自动回滚点（只留一份）
      backups/save-<ts>.json           手工历史版本（可多份）
      memory/
        state.json                     25503 的整份 /state 快照
        meta.json                      {memoryId, accountSlug, savedAt, bytes, ok}
  _bak/
    accounts/<uuid>-<ts>/              归档（整个账号目录挪走）
    accounts/deleted/…                 删除存档时的副本
    pre-uuid-<ts>/                     本次迁移前的全量快照（回滚点）
```

### 为什么 uuid 用「32 位无横线十六进制」

- 与现有 `MemoryStore.newMemoryId()` 同形，迁移时**老记忆目录名可以直接当 uuid 用**，不用改名。
- 无横线 ⇒ 不会和 Windows 路径里的东西冲突，也不会有大小写问题（全是 0-9a-f）。
- 128 位随机 ⇒ 永不撞车，`slugOf` / `shortHash` 那套撞车逻辑**整块删掉**。

### `manifest.json` 形状

```json
{
  "schemaVersion": 1,
  "updatedAt": "2026-11-07T08:30:00Z",
  "accounts": {
    "siniplise_tst@163.com": {
      "uuid": "8f3c2b1a9d4e4f7a8b6c5d4e3f2a1b0c",
      "createdAt": "2026-10-31T20:19:49Z",
      "lastSeenAt": "2026-11-07T08:29:59Z",
      "status": "active",
      "legacySlug": "siniplise-tst-163-com"
    }
  }
}
```

设计要点：

1. **键是规范化后的邮件**（小写 + 去空白）。登录走的就是「邮件 → uuid」，这是热路径，必须 O(1)。
2. **不存 uuid → 邮件 的反向表**：反向查读 `profile.json` 即可（它就在账号目录里，本来要开的）。
3. `status`: `active` / `archived`。**归档后 uuid 必须保留**——否则用户下次登录会拿到一个新 uuid，
   旧档案永远找不回来，而页面上看起来只是"进度没了"。
4. `legacySlug`：只为迁移留痕与排障，运行期不用。迁移完一轮就可以不写。
5. **manifest 是缓存/索引，不是真相**：真相永远是 `accounts/<uuid>/profile.json`。
   两者不一致时以目录为准，`reindex()` 扫目录重建 manifest。这条必须写进类注释，
   否则以后有人拿 manifest 当权威数据源，删一次就永远对不上。

### 为什么不再保留 `data/memory/` 这个根

用户要的是"账号所有资产在一个目录里"。记忆留在外面，`archive` 就还是"搬两个地方"，
而"搬两个地方"正是现在最容易出错的地方（搬到一半崩了 = 账号在、记忆在别处）。

`profile.memoryId` **继续保留**，但迁移后等于 `uuid`。理由：schema 2 的 `persona.memoryId`
已经指向它，将来做多周目时，多份记忆应该是 `save.persona.memoryId` 指向
`accounts/<uuid>/memory/<sub>/`，而不是给每个账号换一个 uuid。

---

## 2 · 数据流（改完之后）

```
登录  POST /api/auth/sign-in/email-otp {email}
  └─ AccountStore.ensure(email)
       ├─ manifest.accounts[email] 有？ ─ 有 → 取 uuid，目录不在就重建空目录（归档过的情况）
       └─ 没有 → 新 uuid → mkdir accounts/<uuid> → 写 profile.json → 写 manifest
  └─ token = <uuid> + "." + <随机>   ⇒ cookie better-auth.session_token

请求  GET /api/saves
  └─ AccountAuth.who(): 取 token 前缀 = uuid → AccountStore.profile(uuid)
  └─ store.save(uuid) → accounts/<uuid>/save.json

自动存档（会话线程只取快照）
  └─ saveWriter 单线程
       ├─ store.putSave(uuid, game)        ← tmp + 原子替换，覆盖前留 save.bak.json
       └─ memories.snapshot(uuid, uuid)    ← accounts/<uuid>/memory/state.json（5 分钟节流）
```

---

## 3 · 代码改动清单

### 3.1 新增 `save/AccountManifest.java`

| 方法 | 作用 |
|---|---|
| `Optional<String> uuidOf(String email)` | 登录热路径 |
| `Entry entry(String uuid)` | 反查（含 email / status / createdAt） |
| `void upsert(String email, Entry e)` | 写一条（内存 + 落盘） |
| `void touch(String email, String lastSeenAt)` | 只更新最近活动 |
| `void markArchived(String uuid)` | 归档标记（uuid 保留） |
| `List<Entry> all()` | 管理页列表（不必开 N 个文件） |
| `int reindex(Path accountsRoot)` | 扫目录重建（manifest 丢了/坏了时的兜底） |

- 加载：构造时读一次；文件不存在 = 空索引（首次启动）；解析失败 → `log.warn` + 空索引 + 等 `reindex()`。
- 写入：`synchronized` 单写 + `tmp` + `ATOMIC_MOVE`。manifest 只有几 KB，不需要队列。
- **不能抛**：manifest 写失败只 log.error，账号目录仍是真相，下次 `reindex()` 能补回来。
  抛异常会让登录直接 500 —— 那比索引暂时不准严重得多。

### 3.2 改 `save/AccountStore.java`

| 现在 | 改成 |
|---|---|
| `root = <data>/accounts`，目录名 slug | 同 root，目录名 **uuid** |
| `ensure(email)` 里做撞车判断 | 删掉撞车逻辑，改查 manifest |
| `profile(String slug)` | `profile(String uuid)`（名字改语义，行为不变：读 `profile.json`） |
| 新增 | `profileByEmail(String email)`、`dirOf(String uuid)`、`accountDir(UUID)` |
| `slugOf` / `shortHash` | **删除**（slug 只保留写入 `profile.json` 作可读别名） |
| `list()` | 改成从 `manifest.all()` + 各目录 `save.json` 汇总；`AccountInfo` 加 `uuid` 字段 |
| `archive(slug)` | `archive(uuid)`：搬目录 + `manifest.markArchived(uuid)` |
| `deleteSave(slug)` | `deleteSave(uuid)`：语义不变（只删 save 与 backup，**不动 memory**） |

`Profile` 增加 `uuid` 字段（旧档没有 → 迁移时补齐；读不到时用目录名兜底）。

### 3.3 改 `save/MemoryStore.java`

- 构造参数从 `root(data/memory)` 改成 `accountsRoot(data/accounts)`；
- `dirOf(memoryId)` → `accountsRoot.resolve(uuid).resolve("memory")`；
- 剩余逻辑（拉 `/state`、8MB 上限、拉不到保留旧档、tmp 原子替换）**一行不改**。

### 3.4 改认证三处

| 文件 | 改动 |
|---|---|
| `auth/AlephProAuthController` | token 前缀 `profile.uuid()`（原 `slug`）；`get-session` 里 `p.slug()` 全换 `p.uuid()` |
| `auth/AccountAuth` | `who()` 用 token 前缀当 uuid；`cookie(...)` 参数改名 |
| `auth/AuthController` | 同上（这个是我们早期自建的，**2026-12-25 已删除**，见 docs/HANDOFF.md） |

**副作用（必须告知用户）**：现有 cookie 的 token 前缀是 slug，改完**全部失效**，
需要重新登录一次（输邮箱即可，没有密码，成本=一次点击）。这是可接受的，
但要在提交信息里写清，免得以为"存档丢了"。

### 3.5 改 `app/SessionRuntime.java`

`activeAccount` 的语义从 slug 变成 uuid（字段名不变，注释改）。
`memoryIdOf(uuid)` 直接返回 `AccountStore.profile(uuid).memoryId()`，迁移后它等于 uuid。

### 3.6 改 `admin/AdminAccountController` + `admin.html`

- 路径参数 `{slug}` → `{uuid}`（`/api/admin/accounts/{uuid}/{action}`）；
- 列表多一列 uuid（截断显示，hover 全串）、多一列"记忆大小"；
- 保留按钮：备份 / 归档 / 删除，行为不变。

### 3.7 新增 `save/AccountMigrator.java`（一次性，但必须可重入）

```
dryRun():  List<Plan>     ← 只算不改，给端点看
apply():   Report         ← 先全量备份，再逐个搬
```

每个账号的步骤（顺序不能换）：

1. 读 `accounts/<slug>/profile.json`；
2. 定 uuid：`profile.memoryId` 若是合法 32hex → 用它（这样老记忆目录名天然对上）；否则新生成；
3. 备份（见下）；
4. `mv accounts/<slug>` → `accounts/<uuid>`；
5. 若 `data/memory/<memoryId>/state.json` 存在 → `mv` 到 `accounts/<uuid>/memory/`；
6. 重写 `profile.json`（补 `uuid`，`memoryId` = uuid，保留 `slug` 作 legacy）；
7. 累积进新 manifest，**全部账号处理完后一次性写**；
8. `data/memory/` 空了就删掉（留着会让人以为还有第二份）。

**可重入**：`accounts/<uuid>` 已存在或目录名本身就是 32hex 且 `profile.uuid` 对得上 ⇒ 跳过该账号。
中途崩溃后重跑不会重复搬。

**备份**：`apply()` 第一步把整个 `data/accounts/` + `data/memory/` 复制到
`data/_bak/pre-uuid-<ts>/`（不是 move）。磁盘代价 = 现在全部账号约 1.5KB + 记忆上限几 MB，可以忽略。
回滚 = 把这个目录复制回去 + 删 `manifest.json`。

### 3.8 触发方式

- 启动时：若发现「存在非 32hex 命名的账号目录」或「`data/memory/` 非空」⇒ 自动 `apply()`，
  并在日志里打一行 `save: 账号布局迁移完成（N 个账号，备份在 …）`。
- 若 `--nori.accounts.migrate=off` ⇒ 只 warn 不迁移，服务照常起（老布局仍然可读，见 §4）。
- 另开 `POST /api/admin/accounts/migrate?dry=1` 看计划、`?dry=0` 手动执行。

> **为什么默认自动而不是手动**：不自动的话，升级后打开 4183 会看到"一个账号都没有"，
> 第一反应是数据丢了。自动迁移 + 明确日志 + 全量备份，是这三者里最不容易被误解的组合。

---

## 4 · 兼容与回滚

| 场景 | 处理 |
|---|---|
| 迁移没跑（`migrate=off`） | 读路径保留"目录名不是 32hex 就当 slug 用"的兜底 ⇒ 老布局仍可玩，只是仍是老布局 |
| manifest 丢失/损坏 | `reindex()` 扫 `accounts/*/profile.json` 重建；登录不依赖 manifest 的正确性（miss 时扫一次目录） |
| 迁移中途崩溃 | 重跑即可（每账号幂等）；`pre-uuid-<ts>/` 是回滚点 |
| 归档后 uuid 还在 manifest | 下次登录重建**同 uuid** 的空目录，日志提示"该账号曾归档，副本在 …" |
| 老 cookie | 失效，需重新登录一次 |
| 想整体回退代码 | 迁移是**数据层**改动，回退 jar 后老代码会把 uuid 目录当 slug 读 —— 能读（`profile.json` 里有 email），等价于"每个账号换了个难看的名字"，数据不丢 |

---

## 5 · 测试计划

| 测试 | 覆盖 |
|---|---|
| `AccountManifestTest`（新） | upsert/反查/邮箱规范化/atomic 写/损坏文件 → 空索引/`reindex` 从目录重建 |
| `AccountStoreTest`（改） | 目录名是 uuid；同邮箱二次 `ensure` 不新建；`profileByEmail`；`list()` 带 uuid |
| `AccountMigratorTest`（新） | 造 3 个 slug 目录 + 1 个 `data/memory/<id>` → 迁移后布局正确；**再跑一次是 no-op**；备份目录存在 |
| `MemoryStoreTest`（改） | 记忆落在 `accounts/<uuid>/memory/` |
| `SaveGameV2Test` | 不改（`memoryId` 语义不变） |
| `HttpProxyTest` / 其余集成测试 | 只需跑通，不应受影响 |

---

## 6 · 实施顺序（每步可独立提交）

| 步 | 内容 | 前置 |
|---|---|---|
| 1 | `AccountManifest` + 单测 | 无 |
| 2 | `AccountStore` 改 uuid（`ensure` / `profile` / `dirOf` / `list`），`MemoryStore` 跟着改 | 1 |
| 3 | 认证三处 token 前缀换 uuid（**会登出所有人**） | 2 |
| 4 | `AccountMigrator` + 启动自动迁移 + dry-run 端点 + 单测 | 2 |
| 5 | 管理页加 uuid / 记忆大小，端点参数换 uuid | 2 |
| 6 | 真机：迁移 → 登录 → 存档 → 备份 → 归档 → 再登录（应重建空档且 uuid 不变） | 全部 |
| 7 | 更新 `docs/ACCOUNTS.md`、`memory/MEMORY.md` | 6 |

估时：1~2 是主体（约 300 行 + 测试），3 是机械替换，4 是风险最高的一步（搬文件），5 是页面小改。

---

## 7 · 当初待确认的三点（已定）

1. **老 cookie 失效** —— 用户 2026-11-07 确认接受。token 前缀改 uuid，旧 cookie 一律 401，重新登录一次。
2. **「世界」= 世界状态** —— `save.json` 里的 phase / cartridge / facts；
   世界**包**（`live_world_pack.json`）是全局内容，不进账号目录。
3. **迁移默认自动** —— 已实现为启动时自动（`-Dnori.accounts.migrate=off` 可关）。


---

## 8 · 实施结果（2026-11-07）

### 实际落成的样子

```
data/
  manifest.json
  accounts/<uuid32>/{profile.json, save.json, save.bak.json, backups/, memory/}
  _bak/pre-uuid-20261107_171152/{accounts,memory}    ← 迁移前全量快照
  _bak/accounts/<uuid>-<ts>/                          ← 归档副本
```

新增/改动的类：

| 文件 | 作用 |
|---|---|
| `save/AccountIds` | `newUuid()` / `isUuid()` / `normalizeEmail()`（三处共用，避免判定漂移） |
| `save/AccountManifest` | 索引；**只 log 不抛**；`reindex()` 保留已归档条目 |
| `save/AccountStore` | uuid 目录；`ensure` 三种情况（正常/目录被搬走/索引丢失）；`list` 带 uuid + 记忆大小 |
| `save/AccountMigrator` | 备份 → 改名 → 搬记忆 → 重写 profile → 重建索引；`Boot` 启动自动跑 |
| `save/MemoryStore` | 根从 `data/memory` 改成 `data/accounts`，写入位置 `accounts/<uuid>/memory/` |

### 实测（4199，真数据 9 个账号）

```
迁移：9 个 slug 目录 → 9 个 uuid 目录；备份 data/_bak/pre-uuid-20261107_171152
登录：token 前缀 = 84631d32…（32 位），/api/saves 200
老格式 cookie（slug 前缀）：401  ← 预期，需重新登录
手动存档：save.json 911B；备份 save-20261107_171814.json
记忆快照：假人格服务 → accounts/<uuid>/memory/state.json 105B + meta
归档：目录消失、status=archived、副本在 _bak；再登录 ⇒ **同一个 uuid**、空档、status=active
管理页（Chrome 实读）：9 列表头、uuid 短串、记忆列 105 B
```

### 顺手修的两件（不在原计划里，但必须修）

1. **★ 测试会动真数据**：集成测试启动真 Spring 上下文，用默认配置 ⇒ 数据根是仓库的 `data/`。
   实测中它**在跑测试时把真实数据迁了**（虽然成功且有备份，但那是运气好）。
   已加 `-Dnori.save.dir` / `NORI_SAVE_DIR` 覆盖，`build.gradle.kts` 把测试数据固定到
   `build/test-data/` 并在每次测试前清空。
2. **手动存档丢待播台词**：`POST /api/saves` 原来写 `speech.pending = []`（与 autosave 同一个 bug，
   上一轮只修了 autosave）。新增 `SessionRuntime.speechSnapshot()`（走 `onLoop`，
   队列归会话线程所有，不能在 reactor 线程读），手动存档改用真实快照。

### 遗留

- 老布局的兜底读取（`profile(String id)` 用目录名当 id）保留了 —— 关掉自动迁移时仍能跑。
- `profile.slug` 保留为可读别名，**不参与定位**；将来若要做"换邮箱继承进度"，改 manifest 一行即可。
- 记忆"切换"仍未做（25503 没有导入入口，Q35）——存得下、取不回。
