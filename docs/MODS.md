# MODS · 扩展点（为 NoriForge 预留）

> 2026-11-15 立。目标：**第三方不碰我们的源码，也能加玩法。**
> 现状：接缝已留好、可加载、可在 `/api/admin/mods` 看见；内置四个卡带**尚未**迁移到这套接口上。

---

## 1. 为什么要有这个东西

现在卡带逻辑是硬编码的：

```java
if ("chess".equals(cart))      ...
if ("cakeduel".equals(cart))   ...
if ("codenames".equals(cart))  ...
if ("pictionary".equals(cart)) ...
```

加一个新玩法要改驱动核心、重新编译、回归全量。这不叫扩展性。

mod 的目标就是把这个"if 链"变成**注册表**：

```
mods/*.jar  ──ServiceLoader──▶  ModRegistry  ──▶  驱动按 id 查表
```

---

## 2. 怎么做一个 mod（最小例子）

### 2.1 依赖

只需我们的接口：`net.siniplise.noriosbackend.mod.NoriMod` 等。
编译期把主程序当 `compileOnly` 依赖即可（不打进 mod jar）。

### 2.2 实现

```java
package com.example.mymod;

import java.util.List;
import net.siniplise.noriosbackend.mod.*;

public class MyMod implements NoriMod {
    @Override public String id()      { return "example.mymod"; }
    @Override public String name()    { return "我的新玩法"; }
    @Override public String version() { return "1.0.0"; }

    @Override
    public void onLoad(ModContext ctx) {
        // 1) 加一个卡带
        ctx.registerCartridge(new CartridgePlugin() {
            @Override public String cartridgeId() { return "mygame"; }

            @Override
            public String observe(JsonNode gameState, int agentIndex) {
                // 把局面写成给大脑看的一段话。只说能改变决策的东西，
                // 别贴原始 JSON —— 模型会开始逐字段复述。
                return "轮到你，手牌 3 张，比分 1:2";
            }

            @Override
            public List<JsonNode> toCommands(List<String> actions) {
                // 大脑的选择 → 协议指令。返回空列表 = 放弃本回合（调用方会记日志）。
                return List.of();
            }
        });

        // 2) 覆盖"该谁动"的判定（最常需要改的一处）
        ctx.registerTurnPolicy("cakeduel", gs ->
                "attack".equals(gs.path("phase").asString())
                        ? gs.path("attackerIndex").asInt(-1) : null);

        // 3) 自带前端资源，挂在 /_mods/example.mymod/ 下
        ctx.serveStaticFrom(ctx.originDir().resolve("web"));
    }
}
```

### 2.3 注册

```
mymod.jar
└── META-INF/
    └── services/
        └── net.siniplise.noriosbackend.mod.NoriMod     ← 一行：com.example.mymod.MyMod
```

用 Java 原生的 `ServiceLoader`，**不发明私有格式**。

### 2.4 安装

```sh
mkdir -p mods
cp mymod.jar mods/
# 重启服务即可
curl -s localhost:4183/api/admin/mods | python3 -m json.tool
```

---

## 3. 契约（会被长期兼容的部分）

| 项 | 说明 |
|---|---|
| `NoriMod.API_VERSION` | 当前 `"1"`。**不匹配一律拒绝加载**，不让半兼容的 mod 在运行期作乱 |
| `NoriMod#id()` | 唯一 id，建议 `作者.名字`。重复只保留先加载的 |
| `NoriMod#onLoad` | 加载期调一次。**不要在这里启动线程/读大文件**，它在启动路径上 |
| `CartridgePlugin#observe` | 返回给大脑看的文本。纯函数，别读全局状态 |
| `CartridgePlugin#toCommands` | 返回空列表 = 放弃本回合；**不许返回半截指令** |
| `TurnPolicy#actingIndex` | 纯函数，每帧都调，别打日志。返回 `null` = 没人该动 |
| `/_mods/{id}/…` | mod 静态资源的**唯一**入口。不许占用 `/assets/`（会和别的 mod 打架） |

---

## 4. 失败处理（重要）

**一个 mod 坏掉，不会影响 NoriOS 启动。** 所有失败被就地捕获，记进 `/api/admin/mods` 的 `failures`：

| 失败原因 | 你会看到 |
|---|---|
| jar 里没声明实现 | `jar 里没有 META-INF/services/...` |
| API 版本不匹配 | `API 版本不匹配：mod 要求 9，本服务是 1` |
| 缺依赖 | `缺少依赖 mod: xxx` |
| `onLoad` 抛异常 | `onLoad 失败: ...`（且它注册过的东西会被**撤销**，不留半装痕迹） |
| jar 本身坏了 | `解析 ... 失败: <具体异常>` |

设计取舍：宁可启动时吵一句、让人去 `/api/admin/mods` 看一眼，
也不要"整个服务起不来还不知道为什么"。

---

## 5. 现在**做不到**的事（诚实记录）

| 想做的 | 现状 |
|---|---|
| 加新卡带 | ✅ 可以（注册后驱动按 id 查表） |
| 覆盖"该谁动" | ✅ 可以 |
| 自带前端资源 | ✅ 可以（`/_mods/{id}/`） |
| **改内置四个卡带的规则** | ❌ 还不行，它们仍走硬编码分支 |
| 加剧情 / 台词 | ❌ 没有钩子（剧情在 `script/` 与 persona 侧） |
| 加 TTS 后处理 | ❌ 没有钩子 |
| 热加载 | ❌ 明确不做（重启只要 3 秒，热加载的坑要几十天） |

内置卡带迁移到 `CartridgePlugin` 是**独立的一步**，每迁一个都要用 golden 帧验等价
（见 `GAME_DRIVERS.md` §0.6 关于"局面增量必须 apply"的教训 ——
规则重写最容易出的错就是"大部分局面一致，个别相位不一致"）。

---

## 6. 与"脱离发行包"的关系

这两件事是同一个方向的两面：

```
静态托管（已完成）  →  页面不再依赖 exe
卡带规则自己实现     →  逻辑不再依赖 exe
mod 扩展点           →  将来加玩法不必改核心
```

静态托管已验证：上游指向死端口 `:9`，首页/JS/贴图/字体全部 200。
判据见 `LocalStaticHandler` 与 `LocalStaticHandlerTest`。

前端资源现在**随项目放在 `./frontend`**（183MB / 2491 文件，**不入库**，
见 `frontend/README.md`）。配置项 `paths.staticRoot` 或 env `NORI_STATIC_ROOT`；
留空即退回全量反代（安全回退开关）。

---

## 7. 文件索引

| 文件 | 作用 |
|---|---|
| `mod/NoriMod.java` | SPI 入口 |
| `mod/ModContext.java` | 加载期的注册能力（只给注册，不给读运行时状态） |
| `mod/CartridgePlugin.java` | 卡带三件套：观测 / 转指令 |
| `mod/TurnPolicy.java` | "该谁动" |
| `mod/ModRegistry.java` | ServiceLoader 加载 + 容错 + 查询 |
| `admin/AdminModsController.java` | `/api/admin/mods` |
| `gateway/LocalStaticHandler.java` | 静态托管，含 `/_mods/{id}/` |
