# Nori 后端（Java 重写版）

用 **Spring Boot 4 + WebFlux** 重写 Nori 的全部服务端：入口层、人格与记忆、四卡带的「她真会玩」、台词、语音。

> **前端一行不改。** MF-Dust 的 Nori.Web + 8 个注入脚本是唯一不可变契约——
> 它们怎么调接口、怎么读帧、怎么发命令，本项目就必须怎么实现。

---

## 这是什么

原来那几套 Node 进程同时干着 **WS 双向透传、台词引擎、语音队列、摸头判定、
生命周期状态机、四个游戏的行为劫持、人格记忆与提示词组装**。所有状态挂在全局变量上，
任何一处改动都要重新推演整条链。

Java 版把它们收进一个进程，**并且把每个进程边界都写成可测的类型**：卡带状态机、
回合翻译器、帧流驱动、节奏闸门、台词队列、人格状态、记忆检索各管一段，互不穿透。

### 三种运行形态

| 形态 | 怎么起 | 还需要什么 |
|---|---|---|
| **A 转发**（旧，需显式开） | 加 `--nori.persona.self-chat=false` | 4174 游戏 exe + 25503 人格服务（8880 可不用，TTS 默认直连 Inworld） |
| **B 本地卡带** | `NORI_ARCADE_LOCAL=on ./gradlew bootRun` | 只要一个 DeepSeek key（人格仍可切回 A） |
| **C 全 Java**（默认） | `./gradlew bootRun` | 只要一个 DeepSeek key + `NORI_PERSONA_DIR` 指向人格目录 |

C 形态是这个项目的目标形态，也是现在的默认：人格状态、记忆检索、提示词组装、LLM 调用、
四种游戏的对局决策、战报点评全部在本进程内，不再有跨进程人格服务。Node 版 `n_llm.js`
原样保留在 `NoriOSNew/` 里，但不再被调用；要退回转发形态加 `--nori.persona.self-chat=false` 即可。

### 判据

| 判据 | 处理 |
|---|---|
| 注释写「原来…导致…」「修正」「★坑」 | 抄**修好的那版**，别抄被改掉的样子 |
| 行为怪，但注释解释了「为什么必须这样」 | **意图** ⇒ 必须保留 |
| 行为怪且无解释 / 明显笔误 | **bug** ⇒ 在这里修掉，并写测试钉死 |
| 旧代码靠「轮询 + 兜底 + 重试」绕过 | 用**结构**解决（事件驱动、明确状态机） |

已经修掉的旧问题（不要抄回来）：

- 象棋的「吃子」判据读了个对象字符串，导致那枚判定**从未真正触发过**
- **「抢跑」**：拿到大脑回复立刻发指令 ⇒ 动画没播完她就出手；指令太密时前端**丢掉过渡**
- 蛋糕对决的思考时间盖不住质疑揭示动画（前端实测约 4 秒）
- 靠「本地假 AI + 停掉它」绕协议问题
- 她在 pick 相位回 `claim:0` 时**静默收手**，局面卡在"轮到她"、日志一行没有

必须保留的旧意图：寻宝猜完必收手、格挡过牌回攻击相位、你画我猜的底色是**纸色不是白色**。

## 快速开始

```bash
./gradlew build          # 编译 + 全部测试（当前 872 个用例）

# 启动（默认形态：卡带 + 人格都在进程内，只需要一个 DeepSeek key）
export NORI_PERSONA_DIR=/path/to/NoriOSNew/Cleaned_Space_Current/01_runtime/persona
./gradlew bootRun        # 默认端口 4183，管理页 /admin

./tools/gtest.sh test    # 只跑测试（带 flock，多个 agent 并发时不抢 build/）
```

> **`NORI_PERSONA_DIR` 必填**：人格状态（`nori_llm_state.json`）、性格提示词、`chip.json`
> 都在那个目录里。不设的话进程会新建一份空档——记忆、关系值、台词全部从零开始，
> 看起来就像"她把以前的事都忘了"。启动日志里 `persona: 共享 PersonaStore -> …`
> 指向哪，用的就是哪一份。

端口在 `src/main/resources/config/nori-backend.json` 里改，或用**环境变量** `NORI_PORT` 覆盖
（是环境变量，不是 `-D` 系统属性——这两个在本项目里是不同的通道）。
**注意本机若设了 `SERVER__PORT` 环境变量，它会把端口顶掉**——排查"配置了 4183 却起在别的端口"时先查它。

### 常用开关

| 开关 | 作用 |
|---|---|
| `NORI_ARCADE_LOCAL=on` | 卡带引擎走进程内，不再探测 4174 |
| `NORI_ARCADE_AGENT=llm\|rules\|off` | 她怎么玩：LLM 决策（默认）/ 确定性规则 / 不玩 |
| `--nori.persona.self-chat=false` | 退回转发形态：聊天与人格交给 25503（默认是进程内自答） |
| `NORI_PERSONA_DIR=<dir>` | 人格目录（`nori_llm_state.json`、`chip.json`、`prompts/`） |
| `NORI_WORLD_PACK=<json>` | 工件通道的世界包（mail / file / signal / browser_page） |
| `NORI_GAME_PERSONA_BRIEF=1` | 游戏回合只发人格要点（默认关：省约 57% 提示词） |
| `-Dnori.game.driver=on` | 转发模式的帧流驱动（默认关，判错会污染对局） |

账户：登录即读该账号的档（没有就开新局），登出把当前世界清空、磁盘存档保留。多账号切换时剧情闸门与事实投影会一起重置。

## 架构一页

```
浏览器 ──► 4183 nori-backend (Spring Boot 4 + WebFlux)
              ├── 契约层：路径 / 端口 / DTO（前端一行不改的边界）
              ├── 会话线程：每会话一个串行 loop + 邮箱
              ├── 卡带引擎：chess / cakeduel / codenames / pictionary（状态机）
              │     └── 回合翻译器 → LocalGameBrain → DeepSeek → 命令
              ├── 人格：state / memory / prompt / llm / game-turn / chip
              ├── 台词：fact → beat（21 条规则）+ 语音队列 + TTS
              └── 转发：[A 形态] ──► 4174 exe / 25503 persona
```

**为什么是模块化单体**：所有玩法状态（台词进度、语音队列、生命周期、卡带、人格）
都围绕**同一个会话**，拆进程只会把「一次状态变更」变成跨网络事务。等边界稳定再谈拆。

三条不能违反的规则：

1. **每会话一个串行 loop**。绝不在这个线程上阻塞等待（睡一下就冻住台词上屏与音频推帧）。
2. **WS 文本帧不做 JSON 重序列化**，二进制帧零拷贝。
3. **写文件先读旧 → 算新 → 临时文件 → 原子替换**（人格 state 也照这条走）。

## 四个游戏

她不是靠规则 AI 兜底，而是**真的在玩**：每回合把局面翻译成自然语言请求，
带上合法动作 id，问一次大模型，再把回答翻译成卡带命令。

| 卡带 | 她做什么 | 命令形态 |
|---|---|---|
| 国际象棋 | 走子、应答悔棋/和棋 | `{"type":"move","from","to"}` |
| 蛋糕对决 | 宣称 / 拾取 / 格挡 / 过牌 | `{"type":"play","action":{"type":...}}` |
| 森林寻宝 | 给提示词、按提示翻牌 | `{"type":"submitClue","word","count"}` / `{"type":"submitGuess","cell"}` |
| 你画我猜 | 看玩家的画猜词；轮到她是画者时催重画 | `{"type":"submitGuess","text"}` / `{"type":"noriRedraw"}` |

两条跟"她会犯错"有关的约定：

- **动作不合法**：先带着提醒重问一次；仍不合法就抛异常、广播 `agent_error` 帧、日志带完整回复。
  **绝不允许静默收手**——那会表现为"局面卡在轮到她、玩家干等"。
- **战报是结构化的**：`GameReport`（lines + outcome）落 JSONL、点评单独问一次模型；
  下游一律读结构，不许对文本做正则。

象棋的走法生成是**自己写的**（不引第三方库），正确性由 perft 证明：
初始局面 4 层 197281 节点、经典测试局面 3 层 97862 节点，全部对上。

细节见 [`docs/GAME_DRIVERS.md`](docs/GAME_DRIVERS.md)、[`docs/CARTRIDGE.md`](docs/CARTRIDGE.md)。

## 目录

```
src/main/java/net/siniplise/noriosbackend/
├── app         启动、Spring 装配、会话编排
├── admin       /api/admin/*（配置 / 健康 / 存档），前端不感知
├── config      配置层：JSON 三层来源 + 环境变量
├── contract    前端契约：路径、端口、DTO（「前端一行不改」的边界）
├── gateway     HTTP + WS 入口；双向透传
├── runtime     线程模型：每会话串行 loop + 邮箱
├── lifecycle   生命周期状态机（演出 ↔ 游戏 ↔ 离开）
├── script      台词引擎（fact → beat）
├── speech      语音队列 + TTS 调度
├── tts         TTS 客户端（Inworld 直连 / HTTP 回退）
├── arcade      ★ 本地卡带实现
│   ├── cartridge  四个引擎 + 状态机 + 状态补丁
│   ├── turn       回合翻译器 + LocalGameBrain（问她这一手）
│   ├── report     结构化战报 + 点评
│   └── ChipCatalog 芯片读数表
├── game        转发模式的帧流驱动（四个卡带的节奏与判定）
├── persona     人格：state / memory / prompt / llm / web 端点 / game-turn
├── content     世界包与工件通道（artifacts request/fetch）
├── chat        /v1 出口（固定台词闸门 + 转发）
├── save        存档
└── obs         日志与可观测性
```

## 文档

| 文档 | 讲什么 |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | 组件职责、三条主链路、关键不变式、**日志规范** |
| [`docs/CARTRIDGE.md`](docs/CARTRIDGE.md) | 卡带状态机、`/game-turn` 契约 |
| [`docs/GAME_DRIVERS.md`](docs/GAME_DRIVERS.md) | 四卡带驱动要点 + **实测帧结构**（猜字段位置前必读） |
| [`docs/PERSONA_JAVA_PORT.md`](docs/PERSONA_JAVA_PORT.md) | 人格层 Java 化的阶段、端点对照、删除 25503 的清单 |
| [`docs/NORIFORGE_PLAN.md`](docs/NORIFORGE_PLAN.md) | 插件化（mod）规划，**暂缓不排期** |
| [`docs/EXIT_4174_PLAN.md`](docs/EXIT_4174_PLAN.md) | 彻底去掉 4174 的五步顺序与验收点 |
| [`docs/WaitingTest.md`](docs/WaitingTest.md) | **待测项与已知可疑点挂账**（H1–H31，实测时逐条销账） |
| [`docs/SMOKE_E2E_20261122.md`](docs/SMOKE_E2E_20261122.md) | 最近一次真机端到端冒烟报告 |
| [`docs/OPEN_QUESTIONS.md`](docs/OPEN_QUESTIONS.md) | 未决问题与踩坑记录 |

## 已知限制

- **默认仍是转发形态**。全 Java 化已经落地，但开关默认关：不传 `--nori.persona.self-chat=true`
  就走 25503。删 25503 的代码动作还没做（清单见 `PERSONA_JAVA_PORT.md` §8.6）。
- **4174 还没删**。本地模式已经不需要它，但删除顺序、回滚点、验收标准只写到文档，未执行。
- **你画我猜的"她画"** 是催前端重播预设画稿（`noriRedraw`），不是她即时生成线条。
- **芯片表 89 键里只有 2 条有读数**，其余命中后前端 5 秒超时会报一次扫描失败。
- **浏览器里的真人全流程回归未做**：自动化冒烟覆盖了四卡带对局、工件通道、芯片通道、
  人格端点，但"玩家在浏览器里从头玩到结尾"仍需人工过一遍。
- 蛋糕对决的 special 卡（牧师/天使等）**刻意未实现** —— 官方自己也没开这套。

---

## 来源与免责

**前端不是本项目的产物。** 它来自**第三方**项目
[`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web)（**MIT** 许可）——
一个对 Nori 官方网页端的仿制/重建。官方服务（`os.inori.ai`）已停止运营。

本项目只重写**服务端**，与前端通过 HTTP / WebSocket 对接：

- **不包含**任何前端代码、角色素材或语音资源
- **不绕过**任何付费、鉴权或访问限制
- 本项目与 Nori 官方**没有任何关联**，也未获其授权或背书

## 版权与许可

| 部分 | 归属 | 许可 |
|---|---|---|
| 前端（MF-Dust 发行包 + 注入脚本） | [`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web) | **MIT** |
| 上游游戏 exe / 卡带引擎 | 同上（第三方构建） | 见上游仓库 |
| **本仓库（Java 后端源码）** | 本仓库作者 | **MIT**（见根目录 [`LICENSE`](LICENSE)） |

本仓库以 **MIT** 许可发布：可以自由使用、修改、分发，**包括闭源商用**。
唯一要求是**保留版权声明与许可声明**。

**Nori 的角色形象、语音、剧情文本、商标**归各自权利人所有，**不随本仓库分发**。
本仓库仅包含与它们交互的**协议实现代码**，不包含任何原始素材。

### 免责声明

本项目仅用于**协议研究与个人学习**，按「现状」（AS IS）提供，不附带任何明示或暗示的担保，
包括但不限于适销性、特定用途适用性与不侵权担保。

- 使用本项目的风险由使用者自行承担。作者不对任何直接或间接损失负责。
- 使用者需自行确认其行为符合所在地法律、上游服务条款及第三方许可要求。
- 本项目不提供、不托管、不分发任何受版权保护的内容，也不对上游服务的可用性作任何承诺。
- 若权利人认为本仓库内容侵犯其权益，请通过仓库 Issue 联系，会尽快处理。

---

**技术栈**：JDK 21+（构建用 25）· Gradle 9.8.2 · Spring Boot 4.1.2（WebFlux）· Jackson 3 · Log4j2 · SQLite(WAL) · DeepSeek · Inworld TTS
