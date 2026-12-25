# tools/

> **2026-12-25 node 时代清理**：node 启动脚本、CDP / cake 探针、`golden/` 帧录制工具与
> `nori-admin.bat/ps1` 已从 `tools/` 移走，归档在 `backups/node-era-cleanup-20261225/`
> （`backups/` 已 gitignore，不入库）。
>
> 现在起服务全在 IDEA 里：运行配置 `NoriBackendApplication`（端口 4183），管理动作走管理页
> 或后端 `/api/admin/ops/<action>`（见 `docs/SCRIPT_AND_TTS.md`）。
> 还原：`cp -a backups/node-era-cleanup-20261225/tools/. tools/`，`golden/` 用
> `cp -a backups/node-era-cleanup-20261225/golden tools/golden`。

## 构建 / 测试

`gtest.sh` —— Gradle 包装脚本（flock 串行，避免两个构建互相踩）。
`./tools/gtest.sh --offline test` 全量测试；`./tools/gtest.sh build` 构建。

## 剧情回放与探针（Python 3，只用标准库）

| 脚本 | 用途 | 用法 |
|---|---|---|
| `story_replay.py` | 按 120 步玩家时间线把 player 侧 fact 逐条喂给本地实例；`system.tick` 补发的 fact 留给 StoryBeats 验补发链 | `python3 tools/story_replay.py [port]`（默认 4302） |
| `story_extra.py` | 补测：手势 / 触摸 / DIRT5 蜜罐链 / `gestures_complete → log_thoughts` | `python3 tools/story_extra.py [port]`（默认 4302） |
| `story_probe.py` | 剧情/台词链路实测：fact → 台词表 → `/nori-line` | `python3 tools/story_probe.py --port 4292 --admin-port 4293 [--log-file /tmp/story-boot.log]` |
| `arcade_probe.py` | 最小 WS 客户端 + arcade 协议探针（同时被其余探针 import 复用） | `python3 tools/arcade_probe.py [port] [cartridge]` |
| `arcade_agent_probe.py` | 「她会玩」：玩家走一步后 40 秒内是否出现她的 `runtime_transition` | `python3 tools/arcade_agent_probe.py 4290 [chess]` |
| `chess_probe.py` | 象棋走子验收（逐条核对 FEN） | `python3 tools/chess_probe.py [port]` |
| `chip_probe.py` | 芯片通道 `manifold.chip.scan` / `status` 回包 | `python3 tools/chip_probe.py [port]` |
| `artifacts_probe.py` | 工件通道 `manifold.artifacts.request` / `fetch` 与 facts 投影 | `python3 tools/artifacts_probe.py [port] [type]` |

端口要按当前跑的实例传；更细的说明见各脚本头部 docstring。

## 25503 时代保留（服务已下线，脚本留作历史参考）

| 脚本 | 用途 |
|---|---|
| `persona_contract_check.py` | 25503 契约自检：`python3 tools/persona_contract_check.py 25503 --llm` |
| `persona_memory_dedup.py` | 25503 记忆去重：默认 dry-run，`--apply` 才写（先停 25503） |
