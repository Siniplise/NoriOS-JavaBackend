# frontend/ · 前端静态资源（不入库）

**这个目录的内容不在 git 里。** 这里只有说明和 `.gitkeep`。

---

## 这是什么

Nori 前端（React + Live2D + 四个卡带）的构建产物，约 **183MB / 2491 个文件**。

来源：第三方 [`MF-Dust/Nori.Web`](https://github.com/MF-Dust/Nori.Web)（**MIT**）的发行包，
取自 `NoriOSNew/Cleaned_Space_Current/01_runtime/game/dist/public`。
详见项目根 `README.md` 的「来源与免责」。

它由 `gateway/LocalStaticHandler` 直接对外提供 —— 也就是说，
**这些文件是我们自己发的，不再经过上游 exe 转发。**

---

## 为什么放在项目里，却不入库

**放在项目里**：它是"自己托管静态资源"的直接输入。以前它散在
`NoriOSNew/.../game/dist/public`，靠 exe 转发；现在路径必须是项目的确定输入，
不能再指向一个随时可能被移动、被清理的外部目录。

**不入库**：183MB 会让仓库从几 MB 变成两百多 MB，clone 与 diff 都变难受，
而且这些文件我们**从不手改**（是构建产物）。
`README.md` 里写着"前端一行不改"，那条约束正好也说明它不该进版本控制。

---

## 怎么恢复（新 clone 之后）

```sh
# 从发行包复制
rsync -a /path/to/Nori.Web/dist/public/ frontend/

# 或者（如果你把发行包放在原位）
rsync -a ~/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/game/dist/public/ frontend/
```

复制完确认一下：

```sh
ls frontend/index.html frontend/assets/NormalApp-*.js
du -sh frontend          # 应该是 183M 左右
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
| `webAssets/` | 44M | 网页类素材（邮件、文件、浏览器页面的图） |
| `audio/` | 41M | BGM / 音效 / 语音素材 |
| `datasea/` | 28M | 数据海场景资源 |
| `Nori_web/` | 17M | Nori 模型（非 Live2D 用） |
| `assets/` | 17M | **打包后的 JS/CSS**（`NormalApp-*.js` 3.3MB 在这里） |
| `ARGNori_web/` | 14M | **Live2D 模型**（`ARGNori.moc3` + 4096 贴图，单张 3~4MB） |
| `icons/` | 7M | 图标 |
| `cakeduel/` | 5.1M | 蛋糕对决卡面 |
| `fonts/` | 3.9M | 字体（`sarasa-fixed-sc.woff2` 1.2MB） |
| `index.html` | 3KB | 入口页（会被注入 `nori-alephpro-login.js`） |

---

## 两个容易踩的坑

**① `nori-prompt-inject.js` 不能直接发原件。**
它就在这个目录里，扩展名是 `.js`，看着像普通静态资源 —— 但 `HttpReverseProxy`
需要对它做**内容改写**（把已废弃的 `http://127.0.0.1:4173/v1` 换成同源）。
`LocalStaticHandler.handles()` 里有一条显式让位：这类脚本一律交给反代路径处理。

漏了这条的后果极具误导性：**页面能打开、看起来正常，只是功能全不工作**。
（2026-11-15 真的踩到过，`LocalStaticHandlerTest#letsRewritableScriptsThrough` 现在钉着它。）

**② 别把它当成"可以随便改的前端源码"。**
`assets/*.js` 是压缩后的 bundle，改不动的。要修前端行为，走**注入脚本**
（`src/main/resources/static/nori-*.js`），不要动这里。
