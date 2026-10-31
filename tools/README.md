# tools/ —— 运维脚本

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
