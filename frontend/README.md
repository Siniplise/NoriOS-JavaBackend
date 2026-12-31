# frontend/ · 前端静态资源（不入库）

**这个目录的内容不在 git 里**（仓库只跟踪本文件与 `.gitkeep`）。 它由第三方 Nori 前端（React + Live2D + 四个卡带）的构建产物组成，
约 **208MB / 3017 个文件**。

---

## 这是什么

来源：第三方 [`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web) 仓库的 `public/` 目录。

**本机 `frontend/` 对应的上游版本：提交 `3867a8e5fd73ab92909eb529115b30e324dbba37`**
（2026-10-11，`package.json` 版本 **2.0.0**）。该提交 `public/` 下的 3004 个文件与本目录逐文件哈希一致；
其余是本机独有的差异文件（见「本地差异清单」）。

> 上游仓库没有 release / tag；`master` 已前进（2026-11-22 的 `b93d66a`，`public/` 变成 2892 个文件），
> **不要直接拿 master**。详细说明见项目根 `README.md` 的「来源与免责 → 获取前端（Nori.Web）」。

它由 `gateway/LocalStaticHandler` 直接对外提供 —— 也就是说，
**这些文件是我们自己发的，不再经过上游 exe 转发。**

---

## 为什么放在项目里，却不入库

**放在项目里**：它是"自己托管静态资源"的直接输入。以前它散在
`NoriOSNew/.../game/dist/public`，靠 exe 转发；现在路径必须是项目的确定输入，
不能再指向一个随时可能被移动、被清理的外部目录。

**不入库**：208MB 会让仓库从几 MB 变成两百多 MB，clone 与 diff 都变难受，
而且这些文件我们**从不手改**（是构建产物）。
`README.md` 里写着"前端一行不改"，那条约束正好也说明它不该进版本控制。

---

## 怎么恢复（新 clone 之后）

```sh
# 1. 拉上游对应提交的 public/ 全量
git clone https://github.com/MF-Dust/Nori.Web.git /tmp/Nori.Web
git -C /tmp/Nori.Web checkout 3867a8e5fd73ab92909eb529115b30e324dbba37
rsync -a /tmp/Nori.Web/public/ frontend/
```

已有 clone 的可以省掉克隆：
`git -C /path/to/Nori.Web fetch origin 3867a8e5fd73ab92909eb529115b30e324dbba37 && git -C /path/to/Nori.Web checkout FETCH_HEAD`，
再 `rsync -a /path/to/Nori.Web/public/ frontend/`。

```sh
# 2. 补回本地差异文件（上游 public/ 没有，见下面清单）
```

**本地差异清单**（上游没有、删了就要补回）：

- `index.html`：上游 `index.html` + 本地合并的注入 `<script src="/nori-*.js">` 行
  （`nori-crypto-fix.js`、`nori-audio-worklet-fix.js`、`nori-fresh-start.js`、`nori-runtime-shims.js`、
  `nori-chat-fix.js`、`nori-game-voice.js`、`nori-audio-fix.js`），并去掉了上游原有的
  `nori-ai-settings.js` / `nori-ai-provider-switch.js` / `nori-tts-settings.js` / `nori-ui-settings.js` /
  `nori-wallpaper-mode.js` / `nori-settings-glass.css` 引用
- 注入脚本：`nori-audio-fix.js`、`nori-audio-worklet-fix.js`、`nori-chat-fix.js`、`nori-crypto-fix.js`、
  `nori-fresh-start.js`、`nori-game-voice.js`（另有旧备份 `nori-game-voice.js.before-g17-speak-20261226`）
- 剧情 PDF：`webAssets/docs/futurum-aleph-unk.pdf`、`webAssets/docs/futurum-si-eval.pdf`
- 忆链头像：`webAssets/memorychain/`（`avatar-frank-anomaly.png`、`avatar-mags-anomaly.png`）
- `README.md`（本文件）、`.gitkeep`

> `index.html` 的本地历史版本备份在 `backups/frontend/index.html.before-*`（4 份）；
> `nori-*.js` 注入脚本没有单独的 `backups/` 备份，改之前请自行复制一份。
> `rsync` 不带 `--delete` 不会删掉上述文件，但在空目录重拉时要一并补回。

复制完确认一下：

```sh
ls frontend/index.html frontend/assets/NormalApp-*.js   # 能列出文件名（*.js 用通配符或直接看 assets/ 下实际文件名）
du -sh frontend          # 应该是 208M 左右
```

然后启动服务，日志里应出现：

```
static: 自己托管静态资源 /home/.../NoriOS-JavaBackend/frontend
```

---

## 配置

优先级：环境变量 > `config/nori-backend.json` > 默认（空 = 不接管，退回全量反代）

```json
{
  "paths": { "staticRoot": "/home/siniplise/WorkBuddy/NoriOS-JavaBackend/frontend" }
}
```

```sh
NORI_STATIC_ROOT=/abs/path/to/frontend
```

> **留空是安全的**：没配就保持原来的"全量反代"行为，一切照旧。
> 这是刻意设计的回退开关 —— 静态托管出问题时，清掉这一项重启即可回到旧路径。

---

## 目录里有什么（大致）

| 目录 | 大小 | 内容 |
|---|---|---|
| `webAssets/` | 46M | 网页类素材（邮件、文件、浏览器页面的图） |
| `audio/` | 41M | BGM / 音效 / 语音素材 |
| `datasea/` | 28M | 数据海场景资源 |
| `Nori_web/` | 17M | Nori 模型（非 Live2D 用） |
| `assets/` | 17M | **打包后的 JS/CSS**（`NormalApp-*.js` 3.3MB 在这里） |
| `ARGNori_web/` | 14M | **Live2D 模型**（`ARGNori.moc3` + 4096 贴图，单张 3~4MB） |
| `icons/` | 7.0M | 图标 |
| `cakeduel/` | 5.1M | 蛋糕对决卡面 |
| `fonts/` | 26M | 字体（`sarasa-fixed-sc.woff2` 等） |
| `index.html` | 3KB | 入口页（本地合并了注入脚本引用，见「本地差异清单」） |

---

## 两个容易踩的坑

**① `index.html` 被本地改过，别整份覆盖回上游版。**
顺手从上游拷 `index.html` 会丢掉那 7 行注入 `<script>`（crypto / audio worklet 等启动修复），
表现是页面黑屏或启动卡在「正在连接到 FUTURUM」。重拉前端时 `index.html` 要么排除，要么按清单重新合并。

**② 别把它当成"可以随便改的前端源码"。**
`assets/*.js` 是压缩后的 bundle，改不动的。要修前端行为，走**注入脚本**
（`frontend/nori-*.js` 与 `src/main/resources/static/nori-*.js`），不要动这里。

> 旧说明里的 `nori-prompt-inject.js` 已退役：本地没有这个文件，`/nori-prompt-inject.js` 走 404
> （见 `HttpProxyTest`）。旧「坑①」删除（2026-12-31）。
