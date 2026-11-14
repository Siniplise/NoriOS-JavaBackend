# tools/ —— 运维脚本

## cdp-game.js（驱动游戏走一局）★ 验 driver / 卡带就靠它

棋盘画在 canvas 上（格子不是 DOM 元素），所以「选择器点格子」和「合成 .click()」
都不行，只能发真实鼠标事件 + 自己算像素。手算踩过两次错：换视角后同一列 x 变了、
rank 上下顺序记反——两次都表现为"点了没反应"，看着像界面卡死。

```sh
tools/start-cdp-edge.sh                 # 起独立 profile 的 headless Edge（CDP 9333）
node tools/cdp-game.js enter            # 走到游戏桌面（介绍页/登录门都能进）
node tools/cdp-game.js cart 国际象棋     # 点 dock 打开卡带
node tools/cdp-game.js chess-start white|black   # 开局（white=玩家执白）
node tools/cdp-game.js chess-state      # 读回合 / 走法
node tools/cdp-game.js sq e2 e4         # ★ 按**代数记谱**走子，不用算坐标
```

`sq` 的坐标是**查表**得来的（先读棋盘边缘 a~h / 1~8 标签，判断当前视角），
所以白/黑视角翻转后照样对。要排障就先 `node tools/cdp-game.js geom`。

## 其余 CDP 工具（排障用）

| 脚本 | 干什么 |
|---|---|
| `cdp-drive.js` | 通用：`tabs/open/close/eval/evalf/shot/click/tap/type/size`。`evalf` 从文件读表达式（躲开 shell 引号）；`tap` 按绝对坐标点（canvas 只能这么点） |
| `cdp-tabs-detail.js` | 列每个标签的**真实视口尺寸**。同一 url 可能有两个标签，`eval` 和 `size` 命中的可能不是同一个 —— 表现是"size 说 1600，eval 里还是 772" |
| `cdp-ws-check.js` | 抓页面实际连的 WebSocket 地址。**判它在 4183（经我们）还是 4174（直连游戏）**：直连则 driver 永远收不到帧，而界面一切正常 |
| `cdp-ws-frames.js` | 抓上下行帧（`Network.webSocketFrame*`）。driver 的所有判断都建立在"上游帧长什么样"上，靠猜代价极高 |

`cdp-ws-frames.js` 输出 jsonl，配合两个小解析器看帧：
`FRAME_OUT=build/frames/x.jsonl node tools/cdp-ws-frames.js 4183 20 chess`

## persona-stub.js（25503 临时替身）★ 用来验 Java，不验智能

真人格服务（`n_llm.js`）是个黑盒：它一慢一怪，你分不清是**我们请求发错了**
还是**它心情不好**。这个替身把两件事拆开——它行为可预测，且把收到的每个请求
形状打进日志。

```sh
node tools/persona-stub.js            # 127.0.0.1:25503
PORT=25504 node tools/persona-stub.js  # 不撞真服务时换端口
tools/start-stub.sh                   # 一键：替身 + Java（先探 25503 再起 Java）
tools/start-stub.sh --rebuild         # 改了代码先 bootJar
```

两套接口（同一端口，消费方不同）：

| 组 | 消费方 | 端点 |
|---|---|---|
| **J** | Java（4183） | `GET /state` · `POST /game-turn` · `/reset` · `/nori-scriptline` · `/game-note` · `GET /v1/models` · `POST /v1/chat/completions` |
| **O** | exe / 旧代理 | `GET /health` `/memories` `/log` `/hub-echo` `/segment` · `POST /act` `/reload` `/seed` `/nori-chip` |

**★ 它是严格的，故意不"好心猜测"**：`/game-turn` 只有在 `legal` 里真有带 `id` 的项
才给动作，否则老实回 `actions: []`。所以 Java 一旦把 `legal` 发成字符串数组、
或漏了 `id`，测试立刻红——替身太善良就等于把唯一的鉴别力让给运气。

⚠ 边界：不调 LLM、不读人格文件、不落盘。台词是固定模板。

用它验证时的**分辨法**：
```
exe → 4183/v1 → 25503    通 ⇒ Java 转发没问题
exe → 25503/v1（直连）   通、上面不通 ⇒ 问题在 Java 这一层
```

---

## nori-admin.bat（重置 / 归档 / 查看）

管理她的**记忆与剧情进度**。所有会改状态的动作都：**先备份 → 要求输入 `YES` → 写 `.tmp` 再替换 → 写完回读校验**。

```bat
tools\nori-admin.bat                   :: 列出所有命令
tools\nori-admin.bat peek              :: 只读：她在读哪份人格、此刻记得什么
tools\nori-admin.bat archive           :: 备份到 _bak\<时间戳>\（不删任何东西）
tools\nori-admin.bat reset-memory      :: POST /reset —— 清空记忆并重装档初记忆
tools\nori-admin.bat reset-facts       :: 只清长期事实列表，记忆卡保留
tools\nori-admin.bat reset-coldopen    :: 剧情幕切回 1（她按冷开场重新说话）
tools\nori-admin.bat reset-scriptstate :: 删台词闸门 sqlite（每句固定台词都能重播）
```

加 `-Yes` 可跳过 `YES` 确认（给自动化用）。

### 每条到底做了什么

| 命令 | 动的文件 / 端点 | 会不会丢东西 |
|---|---|---|
| `peek` | 只读 `25503/health`、`25503/state`、`nori_llm.log` 尾部 | 不丢 |
| `archive` | 复制 `nori_llm_state.json` + `nori_memory.md` 到 `_bak\<时间戳>\` | 不丢 |
| `reset-memory` | `POST 25503/reset` | **会**：记忆/事实/上下文清零（先自动备份） |
| `reset-facts` | 改 `nori_llm_state.json` 里的 `facts` 数组 | 只清事实，记忆卡保留（先备份 + 校验记忆数不变） |
| `reset-coldopen` | `POST 25503/act {act:1}` | 幕次回退，记忆不删 |
| `reset-scriptstate` | 删 `data/nori-memory.db`（+ `-wal`/`-shm`） | **会**：台词闸门全清，所有 beat 可重播；**必须先停后端** |

### 为什么要先有 bat 而不是页面按钮

`/reset`、`/act`、`/reload` 是人格服务现成的端点，但「归档」「只清 fact」「清台词闸门」在
**我们的 Java 后端上还没有对应端点**。先把它们做成显式脚本：

- 每个动作一条命令，敲的时候看得见自己在干什么；
- 脚本自己做备份与校验，不依赖后端是否在跑；
- 等后端补上 `POST /api/admin/...` 之后，管理页再挂按钮，脚本可以留着当兜底。

### 编码注意

`.bat` / `.ps1` 的内容**全是 ASCII**。原因是 `cmd.exe` 和 Windows PowerShell 5.1 会按
系统 ANSI 代码页（中文 Windows 上是 GBK）读脚本文件，UTF-8 的中文会变成乱码。
中文说明放在这个 `.md` 里，脚本里只输出英文。

### 依赖

- `paths.personaDir` 必须指向人格服务的工作目录（`n_llm.js`、`nori_llm_state.json` 所在处）。
  默认配置里是**空**的（代码里不写死任何人的绝对路径），所以在 `config/nori-backend.json`
  里填一次，或设环境变量 `NORI_PERSONA_DIR`。

```json
{
  "paths": { "personaDir": "C:/Users/<你>/Desktop/NoriProject/persona" }
}
```

---

## 其它

- `diag_ws.js` —— 独立 WS 探针，用来确认子协议握手（`Server sent no subprotocol` 就是没回选）。
- `golden/` —— 帧录制/回放工具。**录制产物含真实对话与记忆，绝不入库**（见 `.gitignore`）。

---

## 蛋糕对决「卡住」时：先跑这一条

```sh
node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/cake-doctor.js
```

它会顺序做完三件事并**直接给结论**：读前端 fiber 的真实状态 → 扫 Java 日志的失败计数
→ 对比两边，告诉你"是前端僵住 / 是回合废了 / 还是本来就轮不到你"。

### ⚠ 所有命令都要带路径

这些脚本不是全局安装的。在 `~` 里直接 `node tools/xxx.js` 会报
`Cannot find module '/home/<你>/tools/xxx.js'`。两种写法都行：

```sh
cd /home/siniplise/WorkBuddy/NoriOS-JavaBackend
node tools/cake-doctor.js

# 或者从任何目录用绝对路径
node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/cake-doctor.js
```

### 想分开看细节时的三个工具

| 工具 | 看什么 |
|---|---|
| `probe-cake-fiber.js` | 前端真实状态：`frontendSaysPlayerTurn` / `uiTurnText` / `handCursor` / 合法动作 |
| `watch-console.js <frag> <秒>` | 带时间戳抓 console，判 `ChoreographyBridge` watchdog 有没有超时、有没有 `Invalid payload` |
| `cake-pick-card.js <frag> <第几张>` | 按手牌 `<img>` 找可点容器派发真实鼠标事件（比手算坐标可靠） |

共享的前端读取表达式在 `cake-state-expression.js`。
**别用"读源码 split 字符串"的方式复用它** —— 分隔符写错一次，整段变成 undefined，
而报错只会说"页面求值失败"，看起来像页面卡死（真踩过）。

### 判断"谁该动"的三个信号必须一起看

| 字段 | 说明 |
|---|---|
| `frontendSaysPlayerTurn` | 按**前端自己的规则**复算：该不该玩家动 |
| `uiTurnText` | 界面真实文案（「你的进攻回合」/「Nori 正在进攻」…） |
| `handCursor` | 手牌 `cursor`。`auto`=能点，`not-allowed`=不能点 |

- `frontendSaysPlayerTurn=true` 但文案不含「你的…」⇒ **前端自己僵住了**
  （`isMyTurn` 与 `runtimeState` 不同步）。这类只能 F5，driver 无解，见
  `docs/GAME_DRIVERS.md` §0.10。
- `handCursor` **不要靠截图判断**。手牌图像画出来是亮的，`cursor` 也可能是
  `not-allowed`（踩过，白绕一圈）。

### 日志里出现这两句就等于"回合已废"

```sh
grep -c "SpeechQueue 只能由属主线程" build/java-run.log   # 必须为 0
grep -c "大脑失败" build/java-run.log                      # 必须为 0
```

非 0 说明有代码在非 loop 线程碰了语音队列，异常吞掉了整回合的指令 ⇒ 她永久不动。
见 `docs/GAME_DRIVERS.md` §0.8 / §0.9。


