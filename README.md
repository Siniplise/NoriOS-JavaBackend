# Nori 后端（Java 重写版）

用 **Spring Boot 4 + WebFlux** 重写 Nori 的全部服务端：入口层、人格与记忆、四卡带的「她真会玩」、台词、语音。

> **前端一行不改。** MF-Dust 的 Nori.Web 前端包 + 注入脚本是唯一不可变契约——
> 它们怎么调接口、怎么读帧、怎么发命令，本项目就必须怎么实现。
> 注入脚本在 `frontend/nori-*.js`（不入库）与 `src/main/resources/static/nori-render-fix.js`。
> 前端目录不入库（仓库只跟踪 `frontend/README.md` 与 `frontend/.gitkeep`），从上游拉取的版本与步骤见下文「获取前端（Nori.Web）」。

---

## 这是什么

原来那几套 Node 进程同时干着 **WS 双向透传、台词引擎、语音队列、摸头判定、
生命周期状态机、四个游戏的行为劫持、人格记忆与提示词组装**。所有状态挂在全局变量上，
任何一处改动都要重新推演整条链。

Java 版把它们收进一个进程，**并且把每个进程边界都写成可测的类型**：卡带状态机、
回合翻译器、帧流驱动、节奏闸门、台词队列、人格状态、记忆检索各管一段，互不穿透。

### 运行形态

一个进程、全 Java：入口层、人格与记忆、四种卡带的对局决策、战报点评、台词与 TTS 全在本进程内，
不再有跨进程人格服务或游戏 exe。旧的 Node 栈（4173 反代 / 4174 游戏 exe / 8880 TTS 桥 / 25503 人格服务）
已于 2026-12-25 退役，旧开关（`--nori.persona.self-chat=false`、`NORI_ARCADE_LOCAL`、`-Dnori.game.driver`）
一并移除；`NoriOSNew/` 里的 Node 代码仅作历史参照。

启动只需要一个 DeepSeek key + `NORI_PERSONA_DIR`；TTS 走 Inworld 或百炼（DashScope）直连。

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
./gradlew build          # 编译 + 全部测试（当前 876 个用例）

# 启动（默认形态：卡带 + 人格都在进程内，只需要一个 DeepSeek key）
export NORI_PERSONA_DIR=/path/to/NoriOSNew/Cleaned_Space_Current/01_runtime/persona
./gradlew bootRun        # 默认端口 4183，管理页 /admin

./tools/gtest.sh test    # 只跑测试（带 flock，多个 agent 并发时不抢 build/）
```

### 启动脚本（不想手动敲 Gradle 命令时用）

仓库自带 TUI 启动脚本，不需要 Node，也没有额外依赖：

| 系统 | 怎么启动 | 依赖 |
|---|---|---|
| Linux / macOS | `./start.sh`（丢了执行位就 `bash start.sh`） | bash、python3（Arch 包名 `python`） |
| Windows | 双击 `start.bat`，或 `powershell -ExecutionPolicy Bypass -File start.ps1` | Windows PowerShell 5.1（系统自带）；PowerShell 7 也行 |

脚本能做的事：

- 读写 `config/nori-backend.json`：LLM 的 baseUrl / 模型、Inworld TTS、阿里云百炼 TTS、端口、切换 `tts.provider`
- 写 `.env`：`DEEPSEEK_API_KEY` / `INWORLD_API_KEY` / `DASHSCOPE_API_KEY`（输入不回显；界面里 Key 只显示「已设置 / 未设置」）
- 检查 Java：没有 Java 或版本低于 21 时给出 Temurin / Microsoft OpenJDK 下载页和按发行版的安装命令；开发版需要 JDK 25（脚本会去找 `~/.jdks/jdk-25*`、`/usr/lib/jvm/*25*`、Windows 的 `%USERPROFILE%\.jdks\jdk-25*`、`C:\Program Files\Eclipse Adoptium\jdk-25*` 等）
- 启动开发版（Linux/macOS：`./tools/gtest.sh --offline bootRun`；Windows：`gradlew.bat --offline bootRun`），或启动 release jar（放项目根目录 / `release/` / `build/libs/nori-backend-*.jar`，或设 `NORI_JAR`）

要注意的：

- 脚本会改文件，但改前自动备份：`backups/config/nori-backend.json.before-launcher-<时间>`、`backups/.env.before-launcher-<时间>`。
- **Linux 执行位**：从 git 检出或解压后的文件可能没有 `+x`，`./start.sh` 报 Permission denied 时直接 `bash start.sh`，或 `chmod +x start.sh tools/gtest.sh gradlew`。启动时 `tools/gtest.sh` / `gradlew` 丢执行位，脚本会自动 `chmod +x`；失败会提示你手动改。在 NTFS/FAT 挂载盘上权限位不生效，请先搬到 Linux 分区。
- Linux 脚本按发行版识别包管理器（Debian / Ubuntu / Mint 用 `apt`，Arch / Manjaro 用 `pacman`，Fedora / RHEL 用 `dnf`，openSUSE 用 `zypper`）给出安装提示；需要 `sudo` 时会明说，不会自己提权。
- Windows 的 `start.bat` 只是薄壳：`chcp 65001` 后调用 `start.ps1`（优先 `pwsh`，否则 `powershell`）。
- **未验证项**：`start.ps1` / `start.bat` 没有在真 Windows 上跑过（开发机是 Linux，没有 PowerShell），第一次用请留意报错。

> **`NORI_PERSONA_DIR` 必填**：人格状态（`nori_llm_state.json`）、性格提示词、`chip.json`
> 都在那个目录里。不设的话进程会新建一份空档——记忆、关系值、台词全部从零开始，
> 看起来就像"她把以前的事都忘了"。启动日志里 `persona: 共享 PersonaStore -> …`
> 指向哪，用的就是哪一份。

端口在 `src/main/resources/config/nori-backend.json` 里改，或用**环境变量** `NORI_PORT` 覆盖
（是环境变量，不是 `-D` 系统属性——这两个在本项目里是不同的通道）。
**注意本机若设了 `SERVER__PORT` 环境变量，它会把端口顶掉**——排查"配置了 4183 却起在别的端口"时先查它。

## 已实现的能力（2026-12 现状）

| 领域 | 现状 |
|---|---|
| 剧情主线 | ColdOpen → 主线事实投影；2026-12-27 用户真机跑通主线 |
| 游戏内终端 | bash 风格（提示符配色、ls 权限列、Arch 命令模版、Tab 补全、`ssh nas.hanyue.tech` 虚拟服务器剧情），hostname/user 在管理页配置 |
| 信息 / 邮件 / 文件 / 浏览器 / 信号 | 事实投影（facts）驱动；下载的 PDF 进「文件」并可打开；忆链页按官方录屏抽帧重做 |
| 渲染修复 | `nori-render-fix.js` 入口页注入：修游戏内黑条（背景 shader `pow` 负底数 NaN）与桌面壳黑屏（boot-shroud 重播）；`?renderprobe=diag` 开探针 |
| 管理页 | `/admin`：AI / TTS（Inworld、百炼）配置热生效、终端配置、渲染探针 |
| 账号 | 账户 × 世界 1:1：登录读档、登出清当前世界（磁盘存档保留）、切号重置剧情闸门与事实投影 |
| 测试 | 全量 `./tools/gtest.sh --offline test`：876 tests / 0 failures（2026-12-31） |

### 常用开关

| 开关 | 作用 |
|---|---|
| `NORI_ARCADE_AGENT=llm\|rules\|off` | 她怎么玩：LLM 决策（默认）/ 确定性规则 / 不玩 |
| `NORI_PERSONA_DIR=<dir>` | 人格目录（`nori_llm_state.json`、`chip.json`、`prompts/`） |
| `NORI_WORLD_PACK=<json>` | 工件通道的世界包（mail / file / signal / browser_page） |
| `NORI_GAME_PERSONA_BRIEF=1` | 游戏回合只发人格要点（默认关：省约 57% 提示词） |
| `NORI_TTS_PROVIDER=inworld\|bailian` | 当前 TTS 服务商（也可在管理页切换） |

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
              ├── TTS：Inworld 直连 / 百炼（DashScope）直连
              └── 注入：nori-render-fix.js（shader NaN / boot-shroud 渲染修正）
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
├── tts         TTS 客户端（Inworld / 百炼 DashScope，TtsProvider 独立实现）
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
| [`docs/HANDOFF.md`](docs/HANDOFF.md) | **里程碑与交接记录**（最新状态先看这里） |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | 组件职责、三条主链路、关键不变式、**日志规范** |
| [`docs/CARTRIDGE.md`](docs/CARTRIDGE.md) | 卡带状态机、`/game-turn` 契约 |
| [`docs/GAME_DRIVERS.md`](docs/GAME_DRIVERS.md) | 四卡带驱动要点 + **实测帧结构**（猜字段位置前必读） |
| [`docs/ADMIN_REDESIGN.md`](docs/ADMIN_REDESIGN.md) | 管理页改版设计（AI / TTS / 终端配置） |
| [`docs/ACCOUNTS.md`](docs/ACCOUNTS.md) | 登录与账号（一个邮箱 = 一份存档） |
| [`docs/TTS_JAVA_DIRECT.md`](docs/TTS_JAVA_DIRECT.md) | TTS Java 直连（Inworld；百炼接入见 HANDOFF 2026-12-26） |
| [`docs/WaitingTest.md`](docs/WaitingTest.md) | **待测项与已知可疑点挂账**（实测时逐条销账） |
| [`docs/SMOKE_E2E_20261122.md`](docs/SMOKE_E2E_20261122.md) | 端到端冒烟报告（历史） |
| [`docs/OPEN_QUESTIONS.md`](docs/OPEN_QUESTIONS.md) | 未决问题与踩坑记录（按 Q 编号） |
| [`docs/PERSONA_JAVA_PORT.md`](docs/PERSONA_JAVA_PORT.md) / [`docs/EXIT_4174_PLAN.md`](docs/EXIT_4174_PLAN.md) | 历史计划（25503 / 4174 退役已执行） |
| [`docs/NORIFORGE_PLAN.md`](docs/NORIFORGE_PLAN.md) | 插件化（mod）规划，**暂缓不排期** |

## 已知限制

- **桌面壁纸黑条未修**：桌面壁纸是 QtWebEngine 的本地页面，不走 4183 的注入脚本；
  游戏内的黑条与黑屏已在 `nori-render-fix.js` 修复，壁纸按用户决定等上游。
- **你画我猜的"她画"** 是催前端重播预设画稿（`noriRedraw`），不是她即时生成线条。
- **芯片表 89 键里只有 2 条有读数**，其余命中后前端 5 秒超时会报一次扫描失败。
- **浏览器里的真人全流程回归靠人工**：2026-12-27 用户真机跑通了 ColdOpen 主线，
  但台词 / 动画 / 音频仍没有自动化 E2E；大改后要人工过一遍。
- 蛋糕对决的 special 卡（牧师/天使等）**刻意未实现** —— 官方自己也没开这套。

---

## 来源与免责

**前端不是本项目的产物。** 它来自**第三方**项目
[`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web)（**GPL-3.0-or-later** 许可）——
一个对 Nori 官方网页端的仿制/重建。

本项目只重写**服务端**，与前端通过 HTTP / WebSocket 对接：

- **不包含**任何前端代码、角色素材或语音资源
- **不绕过**任何付费、鉴权或访问限制
- 本项目与 Nori 官方**没有任何关联**，也未获其授权或背书

### 获取前端（Nori.Web）

`frontend/` 不入库（仓库只跟踪 `frontend/README.md` 与 `frontend/.gitkeep`），需要按版本从上游手动拉取。上游仓库（`MF-Dust/Nori.Web`）没有发布
release / tag，前端静态素材在仓库的 `public/` 目录里。本仓库对应的版本是
**`3867a8e5fd73ab92909eb529115b30e324dbba37`**（2026-10-11，`package.json` 版本 2.0.0）：

```sh
git clone https://github.com/MF-Dust/Nori.Web.git /tmp/Nori.Web
git -C /tmp/Nori.Web checkout 3867a8e5fd73ab92909eb529115b30e324dbba37
rsync -a /tmp/Nori.Web/public/ frontend/
```

已有 clone 的可以省掉克隆：

```sh
git -C /path/to/Nori.Web fetch origin 3867a8e5fd73ab92909eb529115b30e324dbba37
git -C /path/to/Nori.Web checkout FETCH_HEAD
rsync -a /path/to/Nori.Web/public/ frontend/
```

也可以直接下该提交的压缩包
（`https://github.com/MF-Dust/Nori.Web/archive/3867a8e5fd73ab92909eb529115b30e324dbba37.tar.gz`），
把包里的 `public/` 拷贝进 `frontend/`。

- 这份 `public/` 共 3004 个文件，与本机 `frontend/` 逐文件哈希一致；`frontend/` 里另有本地独有
  的文件（清单见 `frontend/README.md`）：`index.html`（本地合并了注入 `<script>`）、
  `nori-audio-fix.js`、`nori-audio-worklet-fix.js`、`nori-chat-fix.js`、`nori-crypto-fix.js`、
  `nori-fresh-start.js`、`nori-game-voice.js`、`webAssets/docs/futurum-*.pdf`、`webAssets/memorychain/`、
  `README.md`、`.gitkeep`。`rsync` 不会删它们，但在空目录重拉时要一并补回；
  `index.html` 若被上游版本覆盖，会丢掉那 7 行注入脚本，页面会黑屏或卡在「正在连接到 FUTURUM」。
- **别直接拿 master**：上游 `master` 已前进（2026-11-22 的 `b93d66a`，`public/` 变成 2892 个文件），
  和本仓库用的是两套不同版本，先 checkout 上面那个提交。
- 拉完重启后端并刷新页面；`?renderprobe=diag` 可确认注入脚本生效（`<html>` 上应有
  `data-nori-render-fix` 标记）。

## 版权与许可

| 部分 | 归属 | 许可 |
|---|---|---|
| 前端（MF-Dust 发行包 + 注入脚本） | [`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web) | **GPL-3.0-or-later**（上游 `package.json`；GitHub 元数据标 GPL-3.0） |
| 上游游戏 exe / 卡带引擎 | 同上（第三方构建） | 见上游仓库 |
| **本仓库（Java 后端源码）** | 本仓库作者 | **MIT**（见根目录 [`LICENSE`](LICENSE)） |

本仓库以 **MIT** 许可发布：可以自由使用、修改、分发，**包括闭源商用**。
唯一要求是**保留版权声明与许可声明**。

> 前端**不随本仓库分发**（`frontend/` 不入库）；上游 `MF-Dust/Nori.Web` 的许可是 **GPL-3.0-or-later**（其 `package.json` 的 `license` 字段；GitHub 仓库元数据标为 GPL-3.0）。
> 使用、修改或再分发前端时，请遵守其许可。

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

**技术栈**：JDK 21+（构建用 25）· Gradle 9.8.2 · Spring Boot 4.1.2（WebFlux）· Jackson 3 · Log4j2 · SQLite(WAL) · DeepSeek · Inworld TTS · 百炼 TTS（DashScope SDK 3.0.2）· Bouncy Castle 1.87（Gradle constraints 钉版本，修 4 条 CVE）
