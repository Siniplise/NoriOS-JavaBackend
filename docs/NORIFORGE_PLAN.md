# NoriForge 计划 · 把 NoriOS 变成 mod 平台

> 2026-11-22 立。目标：NoriOS 只剩框架（网络、会话、存档、桌面壳），
> 原版内容（四个游戏、剧情、桌面应用）全部作为**默认 mod** 安装。
> mod 以包为单位，入口与生命周期对齐 MinecraftForge 的直觉；Mixin 做类比叫 **NoriMixin**。

---

## 0 · 结论（TL;DR）

| 问题 | 结论 |
|---|---|
| mod 粒度 | 一个包 = 一个 mod，`ai.norios.<modid>`；jar 为载体，元数据 `nori.mod.json` |
| 加载器 | 现有 `mod/ModRegistry`（ServiceLoader + journal）升级为 **NoriForge Loader**：元数据 + 依赖排序 + 六阶段生命周期 + 失败隔离 |
| 原版内容 | `cakeduel` / `chess` / `pictionary` / `codenames` / `default_content` 五个默认 mod，随发行包安装 |
| NoriOS 内核 | 保留：gateway、WS 协议、session/lifecycle、save/store、persona 桥、静态托管、桌面壳；**不再认识任何具体游戏** |
| NoriMixin | 独立 `nori-inject-agent`：`-javaagent` + ASM，只做 `HEAD`/`RETURN`/`REPLACE` 三种注入，注解 `@Mixin/@Inject`，白名单目标类；不引入 Byte Buddy、不做 refmap、不做运行期 retransform |
| 构建 | 单模块 → 多模块 Gradle 的迁移分两步：先运行时 mod 化（不改构建），再拆 `nori-api` / `nori-forge` / `mods/*` |
| 最大难点 | 前端是打包后的静态 bundle（183MB）：应用清单固定在 bundle 里，mod 化前端需要“应用清单接口 + 动态加载”，单独列阶段 |

---

## 1 · 目标与边界

### 1.1 最终形态

```
NoriOS（内核）
├── gateway / WS 协议 / 握手 / 静态托管
├── session / lifecycle / save / store
├── persona 桥（25503 / chat）
├── 桌面壳（os-shell）：图标、窗口、应用清单
└── NoriForge Loader（mod 生命周期 + Mixin 调度）
        │
        ├── mods/cakeduel        ai.norios.cakeduel       （默认，随包安装）
        ├── mods/chess           ai.norios.chess
        ├── mods/pictionary      ai.norios.pictionary
        ├── mods/codenames       ai.norios.codenames
        └── mods/default-content ai.norios.default_content （剧情/台词/世界包/事实表）
```

### 1.2 边界规则（写进 API 文档）

1. 内核**不允许**出现 `"cakeduel".equals(...)` 这类分支（现状见 §2）。
2. mod 之间不直接 import 彼此实现类，只允许通过 `ai.norios.api` 与事件通信。
3. 一个 mod 失败不影响启动，只是 `/api/admin/mods` 里多一条 failure（沿用现有铁律）。
4. 不做热加载、不做 mod 沙箱（信任本地 jar）——与现有决策一致，见 `docs/MODS.md` §5。

---

## 2 · 现状差距（基于 2026-11-22 代码）

### 2.1 已有的接缝（可复用，不推翻）

| 组件 | 现状 | 结论 |
|---|---|---|
| `mod/NoriMod.java` | SPI 入口，`API_VERSION="1"`，`onLoad(ModContext)` | 保留语义，迁到 `ai.norios.api` |
| `mod/ModRegistry.java` | 扫 `mods/*.jar` + ServiceLoader + 失败记录 | 保留骨架，升级元数据/阶段/依赖 |
| `mod/ModContext.java` | 只给注册能力（cartridge/turnPolicy/static） | 扩充注册面（内容/事件/UI 清单） |
| `mod/CartridgePlugin.java` | 驱动三件套（observe/toCommands） | 保留 |
| `mod/TurnPolicy.java` | 覆盖“该谁动” | 保留 |

### 2.2 硬编码残留（迁移目标）

| 位置 | 内容 |
|---|---|
| `game/driver/GameDriverService.java:332,428,431,448,495,773-774,825,941` | 四个游戏的 if 链：pictionary/chess/cakeduel/codenames |
| `game/GestureRuntime.java:171-232` | 手势/事件按 cartridgeId 分支 |
| `arcade/LocalArcadeWebSocket.java:568-575` | `initialStateFor` 按卡带硬编码 idle state |
| `arcade/cartridge/CartridgeRegistry.java:21-24` | 构造器里直接 `new CakeduelEngine()` / `new ChessEngine()` |
| `content/WorldPack.java` | 世界包 → fact 映射写死在代码里 |
| `story/StoryBeats.java:43` | `Facts` 谓词表硬编码，剧情钩子只能改内核 |
| `script/ScriptTable.java` | 台词表从 `nori_script_lines.json` 读（已是数据外置，但加载器不认识 mod 来源） |

### 2.3 前端

- `frontend/` 是打包产物（183MB），应用图标目录 `frontend/app-icons/{browser,cakeduel,chess,codenames,files,mail,...}` 是**构建期**产物。
- 桌面应用清单（开哪些应用、图标、入口）在 bundle 里，内核无法用 mod 增删。
- ⇒ 前端 mod 化需要新接口（见 §8），不能只加 jar。

---

## 3 · 架构

### 3.1 三个模块

| 模块 | 包 | 职责 |
|---|---|---|
| `nori-api` | `ai.norios.api` | 只有接口与注解，无实现、无 Spring；给 mod 作者 `compileOnly` |
| `nori-forge` | `ai.norios.forge` | Loader、元数据解析、生命周期、事件总线、注册表、Mixin 调度 |
| `nori-core` | `ai.norios.core`（现 `net.siniplise.noriosbackend` 逐步迁移） | 内核：gateway、session、save、persona、桌面壳 |

兼容期：`ai.norios.api` 的接口用 `default` 方法镜像现有 `mod/*` 接口，`ModRegistry` 同时识别旧 ServiceLoader 与新的 `nori.mod.json`，旧 jar 不重编译也能加载（标记 deprecated）。

### 3.2 mod 元数据

```json
{
  "id": "cakeduel",
  "name": "蛋糕对决",
  "version": "1.0.0",
  "apiVersion": ">=1.0 <2.0",
  "entry": "ai.norios.cakeduel.CakeDuelMod",
  "default": true,
  "depends": { "nori": ">=0.1" },
  "mixins": ["cakeduel.mixins.json"],
  "ui": { "appId": "cakeduel", "title": "蛋糕对决", "icon": "icon.png", "order": 10 }
}
```

- 放在 jar 根 `nori.mod.json`；没有元数据时回退到 ServiceLoader（旧行为）。
- `id` 唯一，重复只保留先加载的；`default:true` 表示随发行包安装（用户可卸载）。
- `apiVersion` 用范围表达式，Loader 内置一个极简的版本区间判断（不引第三方库）。

### 3.3 生命周期（对齐 FML 直觉）

```
discover   → 扫 mods/*.jar + 内置 mod 清单，读元数据
resolve    → 依赖排序（拓扑），缺依赖/环 ⇒ 该 mod failed，其余继续
construct  → 实例化入口类（隔离 ClassLoader，父加载器 = loader）
preInit    → onLoad/register*：卡带、内容、事件、UI 清单、静态资源
mixinInit  → 应用各 mod 声明的 mixins（§4）
init       → onInit：需要其它 mod 已注册的初始化
ready      → 广播 ready，开放 /api/admin/mods 与桌面清单
```

阶段失败只影响该 mod。事件顺序固定，写进 `docs/NORIFORGE_API.md`（阶段 2 产出）。

实现上不搞状态机框架：`NoriForgeLoader` 一个类按顺序调方法，六个阶段就是六个 `for` 循环 + 两个 Map。小项目不值得为“可扩展的阶段模型”付抽象税。

### 3.4 事件总线 × fact 桥（MC 事件驱动 + 现有 fact 驱动）

判断依据：现有 fact 已经是“发生在世界里的既定事实”——`client.emitFact` 在 `SessionRuntime.java:1129-1180` 解析，交给 `LifecycleMachine.observe`（`LifecycleMachine.java:120`），再驱动前端 `manifold.facts.changed`（`ArtifactHooks.java:38-39`）。它的语义是**只追加、不可撤销、可持久、跨进程**。MC 式 EventBus 补的正好是另一半：**强类型、进程内、可取消**。两者不是二选一，是分工：

| 维度 | Fact（保留） | Event（新增） |
|---|---|---|
| 粒度 | 字符串 subject（如 `mail.7.read`） | 强类型 Java 对象 |
| 跨进程 | 是（WS 协议、前端渲染、大脑） | 否（仅内核进程内） |
| 持久 | 是（世界状态 / LifecycleMachine） | 否（一次性） |
| 可取消 | 否（已发生） | 仅 dispatch 前 |
| 典型消费者 | 前端、大脑、剧情 | mod、内核扩展点 |

**桥接规则（双向，方向语义不同）**

1. **Event → Fact（写）**：mod 在监听器里调 `ctx.emitFact(subject, payload)`；或事件类标 `@EmitFact("game.chess.win")`，内核分发完自动发 fact。走现有 WS / 持久化链路，**零新协议**。
2. **Fact → Event（读）**：任何来源的 fact（客户端上报、游戏、内容包）先 `bus.post(new FactEvent(subject, payload, source))`，再交给 `LifecycleMachine` 与前端。订阅 `FactEvent("game.*")` 的 mod 能响应，但**不能取消**。
3. 顺序固定：`FactEvent` 先于 `LifecycleMachine.observe` 分发，剧情 mod 才能“先看到事实再做决定”。
4. 事件自身不落盘；需要留痕的，mod 显式 `emitFact`，由 fact 层负责持久与重放。

**命名空间**：mod 在 `nori.mod.json` 里声明 `facts: ["game.chess.*"]` 才能发该前缀；订阅可通配。内核保留 `story.* / desktop.* / session.* / manifold.*`。

**事件表**

| 事件 | 时机 | 可取消 | 落成 fact |
|---|---|---|---|
| `FactEvent` | 任意 fact 到达 | 否 | —（本身是 fact 的视图） |
| `ModLoadEvent` | 每个 mod preInit 前后 | 否 | 否 |
| `DispatchEvent` | 卡带 dispatch 前/后 | 前可取消 | 否 |
| `GameTurnEvent` | 驱动取回合前 | 可改 prompt | 否 |
| `SessionStartEvent` / `SessionEndEvent` | 会话 | 否 | 否 |

监听器用 `@Subscribe` + 方法签名校验（只允许声明的事件类型，避免任意反射调用）；`FactEvent` 的通配匹配只看 subject 前缀，不做字符串反射。

**顺带收益**：`story/StoryBeats.java:43` 的 `Facts` 接口现在是硬编码谓词表，迁到 `default_content` mod 后可以退役，改为订阅 `FactEvent`；剧情钩子从“改内核代码”变成“装一个 mod”。

---

## 4 · NoriMixin · 轻量注入器（不照搬 MC 的全量 mixin）

### 4.1 为什么可以更轻

| 维度 | Minecraft | NoriOS |
|---|---|---|
| 代码来源 | 闭源 + 混淆，需要 mappings / refmap | 自己写的、可读、无混淆 |
| 目标类 | 上千个类，结构随版本漂移 | 十几个内核类，与本仓库一起变 |
| 需求 | 改任意调用点/字段/返回值 | 多数是“方法前后加一段逻辑” |
| 失败代价 | 崩溃且难定位 | 只停用该 mod |

⇒ 不需要 refmap，不需要 `@Shadow` / `@Redirect` 级别的语义，也不需要运行期 retransform。名字沿用 NoriMixin，实现按小项目量级裁剪。

### 4.2 三层能力，按代价递增

| 层 | 机制 | 覆盖 | 代价 |
|---|---|---|---|
| L0 | 事件总线（§3.4） | 内核预留的钩子位置 | 零 |
| L1 | 扩展点接口（内核主动调 `XxxHook`） | 明确的扩展位 | 零 |
| L2 | 轻量注入器（本节的 NoriMixin） | 方法首尾插桩、整方法替换 | 一个 agent jar + ASM |

默认只鼓励 L0/L1；L2 是逃生舱，目标类白名单制。

### 4.3 实现：ASM + premain，只做两种注入

- 依赖 ASM 9（约 120KB），不引入 Byte Buddy（约 5MB 且传递依赖多）。
- `-javaagent:nori-inject-agent.jar`，启动期**一次性**转换（不做运行期 retransform），避免类加载竞态。
- 实现只有两个类：`InjectAgent`（premain + 类名过滤）与 `AdviceVisitor`（`ClassReader → ClassWriter(COMPUTE_FRAMES)`，在 `visitCode` 之后、每个 `RETURN` 之前插静态调用）。
- 定位：类名 + 方法名 + 描述符直接写死，没有混淆映射层。

### 4.4 注解与配置

```java
@Mixin("ai.norios.core.game.GameDriverService")
public final class GameDriverServiceMixin {

    @Inject(method = "handleDispatch",
            desc = "(Ljava/lang/String;Lcom/fasterxml/jackson/databind/JsonNode;)V",
            at = At.HEAD)
    public static void beforeDispatch(Invocation inv) { ... }

    @Inject(method = "handleDispatch", desc = "...", at = At.RETURN)
    public static void afterDispatch(Invocation inv) { ... }
}
```

```json
{
  "targets": ["ai.norios.core.game.GameDriverService"],
  "mixins": ["ai.norios.cakeduel.mixin.GameDriverServiceMixin"]
}
```

- `Invocation` 只读：类名、方法名、参数数组。不给改参数、改返回值、拿 `this`——少一个能力就少一类事故。
- 要改返回值用 `at = At.REPLACE`（整方法替换，方法体自己写）；不做“原方法中间插一行”的精细定位。

### 4.5 规则

1. 只支持 `HEAD` / `RETURN` / `REPLACE` 三种注入点。
2. 目标类必须在 `nori-inject-targets.json` 白名单；JDK 与第三方库一律拒绝。
3. 同一方法同一注入点最多 4 个 listener。
4. 注入失败 ⇒ 该 mod failed，内核继续启动；原因写 `/api/admin/mods`。
5. 默认关闭：`-Dnori.forge.inject=true` 才加载 agent；关闭时声明了 mixin 的 mod 只告警。

### 4.6 什么时候才允许用 L2

写进 CONTRIBUTING：能用事件/扩展点解决的不准用注入；新增注入点必须在 PR 里说明“为什么 L0/L1 不行”，在白名单加条目，并加一个注入点契约测试（内核方法签名一变，测试就红）。

---

## 5 · 默认 mod 清单与包布局

| modid | 包 | 内容 | 依赖 |
|---|---|---|---|
| `cakeduel` | `ai.norios.cakeduel` | 引擎（现 `arcade/cartridge/CakeduelEngine`）+ 规则（`game/cakeduel/`）+ 驱动 prompt | nori-api |
| `chess` | `ai.norios.chess` | 同上（`ChessEngine` + `game/chess/`） | nori-api |
| `pictionary` | `ai.norios.pictionary` | `PictionaryEngine` + `game/pictionary/` + 笔画协议 | nori-api |
| `codenames` | `ai.norios.codenames` | `CodenamesEngine` + `game/codenames/` | nori-api |
| `default_content` | `ai.norios.default_content` | `script/` 台词表、`story/StoryBeats`、`content/WorldPack` 世界包与 fact 表、桌面事实数据 | nori-api |

每个游戏 mod 向内核注册四样东西：

```java
ctx.registerCartridgeEngine(engine);        // 服务端权威状态机（LocalArcadeWebSocket 用）
ctx.registerCartridgePlugin(plugin);        // 驱动 observe/toCommands（GameBrain 用）
ctx.registerTurnPolicy(id, policy);         // 该谁动
ctx.registerUiApp(appMeta);                 // 桌面应用清单（图标/标题/入口）
```

`default_content` 注册：

```java
ctx.registerScriptSource(Path);             // 多来源台词表合并
ctx.registerFactProvider(facts -> {...});   // WorldPack 的 fact 映射
ctx.registerDesktopFacts(...);              // 邮件/文件/信号等事实
```

---

## 6 · 构建结构：单模块 → 多模块

`settings.gradle.kts` 目前明确写着“单模块 + 按功能分包”（2026-10-30 决策，理由：单机单用户万行级）。NoriForge 要求包即 mod，需重新评估，但**分两步**，每步可回滚：

### 阶段 A（不改构建，先运行时 mod 化）

- 仍在单 Gradle 项目里，但新代码包名 `ai.norios.*`（与 `net.siniplise.noriosbackend` 并存）。
- 默认 mod 作为**内置 mod**：`BuiltinModSource` 从 classpath 读 `nori.mod.json`，与 `mods/*.jar` 走同一生命周期。
- 内核删除 if 链，改为查注册表。
- 收益：不碰构建、不搬 gradle，先验证生命周期与注册面。

### 阶段 B（拆多模块）

```
settings.gradle.kts
├── :nori-api        （无 Spring，纯接口，可发布）
├── :nori-forge      （loader + mixin 调度）
├── :nori-core       （现单模块主体，包逐步迁到 ai.norios.core）
└── :mods:cakeduel / :mods:chess / :mods:pictionary / :mods:codenames / :mods:default-content
```

- 依赖方向：`mods/* → nori-api ← nori-core`，`nori-forge → nori-api`，`nori-core → nori-forge`。
- 默认 mod 构建产物为 `mods/*.jar` 随发行包发布；内置与外部走同一条加载路径（内置者也打成 jar，或 classpath 内嵌）。
- 回滚：阶段 B 只改构建文件与包名，git 回退到阶段 A 的 commit 即可。

---

## 7 · 分阶段实施计划

| 阶段 | 内容 | 验收 | 回滚 |
|---|---|---|---|
| **P0** | 写 API 文档 `docs/NORIFORGE_API.md` + `ai.norios.api` 接口骨架（不实现） | 接口能编译；旧 `mod/*` 保持可用 | 删包 |
| **P1** | Loader 升级：`nori.mod.json` + 依赖排序 + 六阶段 + 失败隔离 + 内置 mod 源 | 单测：缺依赖、环、入口缺失、onLoad 抛异常均不阻止启动 | 保留旧 `ModRegistry` 分支，配置开关回退 |
| **P2** | 注册面扩展：`registerCartridgeEngine` / `registerUiApp` / `registerScriptSource` | 内核可查表挂载；`/api/admin/mods` 显示四类注册 | 接口 default 方法，回退即空实现 |
| **P3** | 迁移 `cakeduel`：引擎+规则+驱动 prompt 进 `ai.norios.cakeduel`；`GameDriverService` if 链改查表 | golden 回放等价；定向测试全绿；禁用该 mod 后前端无“蛋糕对决”入口（若前端清单已接） | git revert 该 commit |
| **P4** | 迁移 `chess` / `pictionary` / `codenames`（复用 P3 模式） | 同上，每个 mod 单独 commit | 同上 |
| **P5** | `default_content`：台词表多来源、世界包/fact 表外置 | 剧情 beat 数量与 fact 命中与迁移前一致；`nori_script_lines.json` 可由 mod 提供 | 保留内置数据兜底 |
| **P6** | NoriMixin：agent + 注解 + 白名单 + 示例注入（给 `DispatchEvent` 以外的场景留逃生舱） | 示例 mixin 注入日志生效；无 agent 时降级告警；失败 mod 不影响启动 | 删除 agent 参数即回退 |
| **P7** | 前端应用清单：`/api/apps` + 桌面动态图标 + mod 提供 `ui.appId` | 加载/禁用 mod 后桌面图标数量变化；前端不崩 | 前端读取失败回退内置清单 |

P3 前置：当前 arcade 两条 lane 正在落 `CodenamesEngine` / `PictionaryEngine`，等它们合并后再迁移，避免重复搬文件。

---

## 8 · 前端应用清单（P7 细节）

现状问题：图标与入口固定在 bundle，内核无法增删。

方案（由浅入深，可分期）：

1. **清单接口**：内核 `GET /api/apps` 返回 `[{appId,title,iconUrl,entry,sort}]`，由已加载 mod 的 `ui` 元数据聚合。
2. **桌面壳读取**：前端桌面改为先请求清单再渲染（`app-icons/` 保留为兜底）。
3. **入口策略**：
   - v1：mod 应用用 iframe 指向 `/_mods/<id>/index.html`，窗口壳与权限仍由内核管；
   - v2：前端按清单动态 import 模块（Module Federation / 预构建远程 chunk），需要前端构建链改造。
4. 验收：装上/停掉 `cakeduel` mod，桌面图标与入口随之变化，且不影响其它应用。

---

## 9 · 风险与明确不做

| 风险 | 处理 |
|---|---|
| 迁移期 if 链与注册表并存导致“两套真相” | 每个游戏迁移必须删干净旧分支，用 grep 断言（`"<id>".equals` 零命中） |
| Mixin 注入点随内核重构失效 | 白名单 + 启动校验 + 失败隔离；内核提供 `@Stable` 注解标记可注入点 |
| 默认 mod 与内核版本漂移 | `depends.nori` 范围 + 启动日志打印每个 mod 的 apiVersion |
| 前端动态加载改造成本高 | P7 单独排期，v1 用 iframe，不动 bundle |
| 包名迁移污染历史 | 阶段 B 一次性 rename + 保留 `net.siniplise` shim 一个版本 |

明确不做：热加载、mod 沙箱/权限、跨 mod 类共享、Mixin 注入 JDK 类、动态卸载。

---

## 10 · 验收总判据

1. 启动日志：`NoriForge: 5 个默认 mod / 0 failure`，`/api/admin/mods` 可见。
2. `grep -rn '"[a-z]*"\.equals(cart)' src/main/java` 在内核包零命中。
3. 卸载 `cakeduel` mod 后：桌面无该应用、WS dispatch 返回 rejected 而不是崩溃。
4. 每个游戏 mod 的定向测试 + golden 回放等价。
5. Mixin 示例：无 agent 时仅告警；有 agent 时注入生效且失败 mod 不影响启动。

---

## 11 · mod 开发者体验（刻意做薄）

思路学 MC，但开发者只需要碰三样东西：

**1. 一个元数据文件** `nori.mod.json`。除 `id` / `version` / `entry` 外全部可省：

```json
{ "id": "cakeduel", "version": "1.0.0", "entry": "ai.norios.cakeduel.CakeDuelMod" }
```

**2. 一个入口类**：

```java
package ai.norios.cakeduel;

public final class CakeDuelMod implements NoriMod {
    @Override
    public void onLoad(ModContext ctx) {
        ctx.registerCartridgeEngine(new CakeDuelEngine());
        ctx.registerUiApp(UiApp.of("cakeduel", "蛋糕对决", "icon.png", 10));
    }
}
```

**3. 一个模板工程**：`tools/new-mod.sh <modid>` 生成 `mods/<modid>/` 骨架（gradle 片段、元数据、入口类、空测试），`./gradlew :mods:<modid>:jar` 出 jar，丢进 `mods/` 即安装。

调试入口（不需要额外工具）：

- 启动日志一行一个：`[nori] + cakeduel 1.0.0 (api >=1.0 <2.0)` / `[nori] ! foo 加载失败: 缺依赖 bar`
- `GET /api/admin/mods`：id / version / state / 注册了哪些能力 / failures
- 只有 `-Dnori.forge.inject=true` 时日志才提 mixin 可用

不做：Gradle 插件、注解处理器、独立 dev server、热重载。装 mod = 放 jar，卸 mod = 删 jar，重启生效。

---

## 12 · DSH 式"一切皆插件"：内核该收到多小（2026-11-22 追加）

> **状态：暂缓。** 用户 2026-11-22 指示"先保持原计划，一切皆插件的等以后再说"。
> 当前路线仍是 §1–§11（运行时 mod 平台，单模块 + ServiceLoader + 轻量注入）。
> 本节留作将来内核下沉时的设计底稿，**不要按它排期**；若启用，从 §12.7 的 P0-a 开始。

> 用户原话：**"现在这套 forge 体系还能扩展吗，我想用 DSH 那个一切皆插件的思路。"**
> 这一节回答"能扩展成什么样"，以及"哪一步是真正的地基、哪一步只是包装"。

### 12.1 先说清楚 DSH 靠什么成立

DSH 的"一切皆插件"不是因为插件数量多，而是三件基础设施：

1. **最小内核**：会话日志 + 插件上下文 + 事件总线。离开这三样，工具、技能、提示词、UI 全都无从挂载。
2. **注册即 effect**：插件拿到的是 context，所有注册挂在 context 上；插件卸载 ⇒ context 回收 ⇒ 注册自动消失。没有"反注册要记得调"的漏网。
3. **扩展点有强弱梯度**：观察（listen）→ 注册（register 到空位）→ 拦截（waterfall，可改决策）→ 改写（mixin，改别人代码）。越强的钩子越少、越显式。

NoriOS 现在只有第 2 件的雏形：`ModContext` 有 4 个 `register*`，但没有 dispose、没有事件订阅、没有强弱区分。第 1 件和第 3 件基本没有。

### 12.2 现状盘点：哪些已经是插件，哪些还硬编码

| 能力 | 现在的扩展方式 | 判定 |
|---|---|---|
| 卡带玩法 | `CartridgeRegistry` 注册（内置四引擎在构造器里 new） | 🟡 已注册表化，但 `NoriMod.ModContext.registerCartridge` 是另一套接口，两套并存 |
| "该谁动"判定 | `registerTurnPolicy` 可覆盖 | ✅ 唯一一个有覆盖能力的点（但覆盖是隐式的） |
| 静态资源 | `serveStaticFrom` → `/_mods/{id}/` | ✅ |
| 事件 | **没有总线**。`LocalArcadeWebSocket.java:157-165` 解析 `client.emitFact` → `SessionRuntime.java:1122-1180` 直接分发 | ❌ 硬编码链路 |
| fact | 只能内核发；`nori.mod.json` 的 `facts:[...]` 声明还没实现 | ❌ mod 发不了 fact |
| 剧情 | `story/StoryBeats.java:40` 类内、`:43 interface Facts` 都是硬编码谓词 | ❌ |
| 桌面应用清单 | 前端 dist 里写死（`frontend/app-icons/` 是构建期产物），Java 侧无注册点 | ❌ |
| 语音 TTS | `InworldTtsClient` 直连 + 8880 `provider=http` 回退，配置切换 | 🟡 配置级，不是插件级 |
| 人格 / LLM | 外部进程 25503，HTTP 契约 | 🟡 进程级，天然可换 |
| 前端 UI | 整包 dist，无 slot | ❌ iframe 为主，拿不到主题 token / locale |
| 芯片 `manifold.chip.*` | Java 无实现 | ❌ |

结论：**现在这套 forge 是"游戏扩展层"，不是平台。** 能加玩法，改不了剧情、桌面、语音、UI。

### 12.3 内核最小集：只留五样

要往 DSH 走，先明确"什么不许再进内核"：

1. **会话生命周期** —— `SessionRuntime` + WS 连接（谁连上、谁说话、谁离线）
2. **事件总线** —— 新增 `NoriBus`（12.4-b）
3. **注册表** —— registry：cardridge / fact handler / app / story beat / tts provider / ui slot
4. **状态存储** —— `nori_llm_state.json` + 追加日志（12.6）
5. **插件加载器** —— `ModRegistry` + 依赖解析 + 生命周期

**明确移出内核**：卡带规则（cakeduel/chess/…）、剧情文案、桌面图标清单、语音厂商、人格拼接、前端组件。

### 12.4 必须先补的三件基础设施

#### (a) 生命周期：从"只有 register"到"有句柄可撤销"

```java
public interface ModContext extends AutoCloseable {
    <T> Registration<T> register(Kind<T> kind, T impl);   // 返回句柄
    Disposable on(Class<? extends NoriEvent> type, Consumer<? extends NoriEvent> fn);
    void override(String slot, String reason);            // 显式覆盖，要写理由
}
```

`Registration.close()` / `Disposable.dispose()` 必须由 Registry 统一回收。**没有这一步，"卸载 mod"永远是重启。**

现状 `ModContext` 只有 `registerCartridge` / `registerTurnPolicy` / `serveStaticFrom` / 查询四个方法，全部没有撤销路径——先补这个，成本最低、收益最直接。

#### (b) 事件总线：把现在散落的分发点收拢

现在的事实来源是 `LocalArcadeWebSocket` 收 WS 消息 → 自己 switch → 调 `SessionRuntime` 的方法。mod 想看"游戏结束了"只能去 mixin。

最小 `NoriBus`：

```java
bus.post(new NoriEvent("nori.game.over", payload, sourceModId));
```

- 事件类型用字符串，命名空间 `nori.*` 保留给内核，`<modid>.*` 归 mod
- 监听器只能读 payload，不能直接调别的 mod
- 内置监听器在启动时注册成 built-in mod，跟第三方走同一条路（这条是关键：**内核不允许有别人没有的特权**）

改造点：`LocalArcadeWebSocket.java:157-165` 与 `SessionRuntime.java:1122-1180` 的现有分支改成 `bus.post(...)`，原逻辑挪进 built-in 监听器。行为不变，但从此有扩展点。

#### (c) 强弱梯度：把"隐式覆盖"变成"显式覆盖"

| 级别 | 机制 | 例子 | 允许范围 |
|---|---|---|---|
| L0 观察 | `bus.on` | 记日志、发通知 | 任何 mod |
| L1 注册 | `register(kind, impl)`，空位才成功 | 新卡带、新 app、新剧情 | 任何 mod |
| L2 覆盖 | `override(slot, reason)`，显式声明 | 换 turn policy、换 TTS provider | 需在 `nori.mod.json` 声明 `overrides` |
| L3 改写 | NoriMixin（§4） | 给现有方法塞 hook | 需 `-Dnori.forge.inject=true` |

现在的 `registerTurnPolicy` 其实是 L2，但调用方看不出自己在覆盖别人。补 `override` 语义，并在 `/api/admin/mods` 把"覆盖了谁"列出来。

### 12.5 前端：slot 替代 iframe（不要求一次改完）

DSH 的原则很明确：**插件 UI 是宿主 UI 的一部分**，用主题 token 和 locale，不用 iframe。NoriOS 现在反过来——每个卡带一个 iframe，拿不到 `--nori-*` 变量，切主题会脱节。

MVP（不改构建流程）：

```js
// 宿主页暴露，任何 /_mods/{id}/client.js 都能用
window.NoriForge.registerSlot("desktop.icon", (container) => { ... });
window.NoriForge.registerSlot("panel.right", (container) => { ... });
```

- 宿主在启动时动态 `import()` 每个 mod 的 `client.js`
- 只给 3 个 slot：`desktop.icon`、`panel.right`、`chat.toolbar`
- 老卡带的 iframe 原样保留（整页应用），新 mod 走 slot——两条路并存，不推倒

不做：sandbox iframe 通信协议、CSS 隔离、热更新。

### 12.6 最重的一步：append-only journal（也是真正的地基）

DSH 能 replay / fork，是因为会话日志是唯一真相，状态是派生物。NoriOS 反过来：`nori_llm_state.json` 是整份快照（270 KB），`patches` 只发给前端、不落盘。

要"插件能参与会话"，必须让状态可重建：

```
journal/<session>.jsonl  每行 {seq, ts, actor, cmd, patches, events, stateHash}
state.json               物化视图，可随时从 journal 重建
```

- 每次 `reduce` 追加一行；`apply` 失败即熔断（说明状态机有 bug）
- 启动时可选 replay 校验：重建出的 state 哈希 ≠ 磁盘 state ⇒ 报警不覆盖
- 有了 journal，"回放一局棋给 mod 看"“审计某回合是谁改的”才成立

这是 P1 里最重的一步，但它决定了 forge 是"加载器"还是"平台"。

### 12.7 迁移顺序（每步单独可验收）

| 步 | 内容 | 验收 |
|---|---|---|
| P0-a | `ModContext` 补 dispose + `bus.on`；四个内置卡带改造成 built-in mod（写进 `ModRegistry`，不再构造器 new） | `./gradlew --offline test` 全绿；`/api/admin/mods` 列出 4 个 builtin |
| P0-b | 合并 `CartridgePlugin` 与 `CartridgeEngine` 两套接口 | `CartridgeRegistry` 只剩一层；四引擎行为不变 |
| P1-a | 剧情 → `registerStoryBeat`（谓词匹配 fact subject） | 默认剧情线照跑；`StoryBeats.Facts` 退役 |
| P1-b | 桌面应用 → `registerApp`，前端从 `/api/apps` 拉 | 四个图标不变，新 mod 能加一个 |
| P1-c | TTS / LLM → `registerProvider(kind, id)` | 8880 回退仍可用 |
| P1-d | journal 落地 + replay 校验 | 重建 state 哈希一致 |
| P2 | 前端 slot | 新 mod 用 slot 挂图标，主题切换不脱节 |

### 12.8 三个诚实提醒

1. **Java 没有 cordis 的 IoC**：dispose 靠约定，不靠容器。但只要 Registry 持有句柄、卸载时统一 close，就能做到"注册随 mod 走"。不需要引入 Spring。
2. **mod 之间没有类隔离**：同一个 ClassLoader，A 改的静态状态 B 能看到。跟 MC 一样可接受，但要写进 API 文档，并禁止 mod 改全局配置（`ConfigLoader` 只读）。
3. **别一次拆多模块**：先把运行时注册表化做完（P0/P1），构建拆分成 `api/forge/core`（§6 阶段 B）等 P2 再说。拆早了只会得到四个互相 import 的模块。
