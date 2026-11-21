# 记忆污染清理（25503）· 只读盘点 + dry-run 方案

> 写于 2026-11-22。数据源：`NoriOSNew/Cleaned_Space_Current/01_runtime/persona/nori_llm_state.json`（264KB，只读解析）。
> **本文件是盘点与方案，不是执行记录。state 没有被修改，线上 25503 没有被碰。**
> 对应 `docs/PERSONA_25503_HANDOFF.md` §16 行 F。

---

## 1 · 精确数字（以解析结果为准）

| 项 | 数量 |
|---|---|
| 记忆总数 | **62** |
| `touch_head` 剧情卡 | **45**（15 次触发 × 3 条） |
| 契约自检卡（`__contract_probe_normal`） | **3** |
| 其他重复剧情卡（`s1_desktop`，同文 2 条） | 1 条多余 |
| 正常记忆（种子 3 + 对话 8 + 剧情 2 + 摸头代表 1） | 14 |
| **去重后剩余** | **14** |
| 计划删除 | **48**（42 更早的摸头触发 + 2 同一触发内合并 + 3 自检 + 1 s1 旧卡） |
| `links` 总数 / 其中涉及被删卡 | **1500 / 1425（95%）** |
| 去重后 `links` | 75 |

与任务书里的 62 / 45 / 3 一致；任务书说「45 张重复摸头卡」精确成立。

---

## 2 · 规律：45 张卡是怎么长出来的

不是「同一文本的 45 份拷贝」，而是 **15 次摸头触发 × 每次 3 句台词 = 45 张卡**。

| 触发时间（15 组） | 每组 3 条 |
|---|---|
| 11-08 11:29 / 11:39 / 11:45 / 12:06 | `[剧情] 一……` `[剧情] 二……` `[剧情] 三……` |
| 11-14 13:44 / 13:48 / 17:17 | 同上 |
| 11-15 02:21 / 02:57 / 03:27 / 03:40 / 04:10 / 04:17 / 04:49 / 05:44 | 同上 |

共同特征（这是去重键的依据）：

- `arg = {"kind":"script","beat":"touch_head"}` 完全相同；
- 同一组三条 `at` 相差 **0~2 秒**（同一次触发的三句台词）；
- `importance` 全是 **0.9**，`entities` 全是 `["touch_head"]`；
- `emb` 两两余弦：**mean 0.669 / max 1.000**，与正常记忆的余弦只有 **0.075**（几乎不相关，纯同质）。

**去重键 = `beat` + 触发时间窗（≤10s）**，不是文本、也不是 `trigger` 名单独——同一 beat 的不同触发要分成不同组，才能保留「最近一次」。

同一 beat 的跨天重复还有一例：`s1_desktop`「欢迎回来，我等你好久了。」出现在 11-08 12:01 与 11-15 00:19，同文不同时间 ⇒ 保留最新一条。

---

## 3 · 为什么必须清（机制层证据）

1. **links 被占满**：`S.links` 上限 1500，`linkCards()` 对每张新卡跑一遍全量余弦。
   45 张同质卡两两 `emotion_cluster` ⇒ **1425/1500 条边（95%）都连在摸头卡上**。
   `retrieve()` 的 `expand`（「被连带勾起的」）从 hit 的 2 条边里取 ⇒ 勾出来的基本还是摸头卡。
2. **检索被同质卡挤占**：`retrieve()`（`n_llm.js:429` 起）`topK=4`，打分
   `score = (0.30·sem + 0.25·emo + 0.20·rel + 0.15·(arg?1:0) + 0.10·time) × (0.4 + importance)`。
   摸头卡同时拿满 `plot 0.15`、`importance 0.9`（乘子 1.3）、最新的 `time` 衰减，而语义又与任何 query 无关 ⇒
   它们不靠语义也能压过真正相关的记忆。
3. **working 只有 6 格**：`workingBlock()` 取 `S.working.slice(-6)`（`n_llm.js:482`），
   滑窗本身上限 24。摸头触发会一次写 3 条 `【剧情·touch_head】` ⇒ 一次摸头挤掉一半可用的"最近的对话"。
4. **设计意图本来就是"只记一次"**：`n_llm.js` 的 `transient` 机制（2026-10-07，见 `/nori-scriptline` 注释）
   明确写着「摸 20 次头 = 20 张几乎一样的卡，把长期记忆塞满（正是 121 B4 要防的事）」，
   规则是**首次写正式 memory、之后只上屏**。这 45 张是 `transient` 生效前的历史数据
   （也可能是调用方没有传 `transient:true`），不是新 bug。

---

## 4 · 保留 / 删除建议

**保留**（14 条）：

- 种子 3 条（`mmutclbx*`，imp 0.85~0.95）
- 对话记忆 8 条（`mmwfx*`~`mmwgzm2*`，imp 0.3~0.5）
- 剧情 2 条：`s1_desktop` 最新一条（`mmwgm2sec33lb`）、`s2_repaired`（`mmw7b44f9ym5y`）
- **摸头代表 1 条**：取最新一次触发（11-15 05:44，id `mmwgxo3lwy5kz`），
  `summary` 合并为 `[剧情] 一…… / 二…… / 三……`，`at` 取最新、`importance` 取 max(0.9)、
  `access` 求和、`arg` 保持 `{"kind":"script","beat":"touch_head"}`。
  保留 1 条而不是 0 条，是为了让她仍「记得被摸过头」；选最新一次是因为它离当前心情最近。

**删除**（48 条）：

- 42 条更早触发的摸头卡（每 3 条一组整组删，不留「一……/二……/三……」的碎片）
- 2 条最新触发内被合并的（并入代表卡）
- 3 条契约自检卡（`__contract_probe_normal`：`arg.beat`、`entities`、`summary` 前缀「（契约自检）」三处都能识别）
- 1 条旧的 `s1_desktop`（`mmw7b2tx54szc`，保留 11-15 的 `mmwgm2sec33lb`）

**links 同步清理**：只保留两端都在 `keep` 里的边 ⇒ 1500 → 75。

---

## 5 · 风险与注意事项

| 风险 | 说明 |
|---|---|
| **working 不清** | 脚本只改 `S.memories` / `S.links`。`S.working` 是运行时滑窗（24 格），会自然滚出去；里面仍有 1 条摸头 + 1 条自检，**不需要也不应该**手工删（删了会让她「忘记刚说过的话」）。 |
| **importance 权重** | 40 条 imp 0.9 的卡同时消失，短期检索的"高重要度兜底"会减少；这是预期效果，不是损失。 |
| **access / `_lastHits`** | 合并卡的 `access` 取组内求和。`S._lastHits` 是上一回合 `retrieve()` 的命中缓存（里面是被删卡的**完整内存副本**）；`buildPrompt()` 每回合重建它，但 `consolidate()` 在重建前会读旧值（`n_llm.js:930`）⇒ `--apply` 会把它清成 `[]`（`last_hits_cleared` 会打印清掉了几个）。`retrieve()` 的 `expand` 对找不到的 id 有 `if (!mm) continue;`（`n_llm.js:449`），所以 links 清干净后不会崩。 |
| **必须先停 25503** | 它有 500ms 合并写 + `POST /flush`；运行中 `--apply` 会被它的下一次 `save()` 覆盖。顺序：`nori.sh stop persona` → `--apply` → `start persona`。 |
| **`--apply` 会备份** | 实际备份名 `nori_llm_state.json.dedup-<ts>.bak`（`<ts>` = `YYYYmmdd-HHMMSS`；同一秒内重复执行时追加 `-2`、`-3`，不覆盖旧备份）。写盘走 `.tmp` + `os.replace` 原子替换，`json.dump(separators=(",",":"))` 与 `save()` 的 `JSON.stringify(S)`（`n_llm.js:210` 注释「不带缩进」）一致。 |
| **不要动 `nori_llm_state.bak.json`** | 那是 `save()` 的滚动备份，旧内容，留着做回滚。 |
| **可回滚** | 先停进程，再 `cp nori_llm_state.json.dedup-<ts>.bak nori_llm_state.json`。 |

---

## 6 · 脚本

`tools/persona_memory_dedup.py`（**默认 dry-run**）：

```sh
# 只打印（安全，不写盘）
python3 tools/persona_memory_dedup.py

# 机器可读摘要（stdout 是纯 JSON，尾部提示走 stderr ⇒ 可直接喂 jq/python -m json.tool）
python3 tools/persona_memory_dedup.py --json

# 真写（必须）先停 25503
python3 tools/persona_memory_dedup.py --apply

# 换目标文件 / 调节：每个 beat 保留几次触发 / 时间窗
python3 tools/persona_memory_dedup.py --state /path/to/state.json --keep-per-beat 3 --window-sec 10
```

dry-run 输出（2026-11-22 实测）：

```
记忆 62 → 14（删除 48）
按原因：{"契约自检卡": 3, "beat=touch_head 更早的触发": 42,
        "beat=touch_head 同一触发内合并进 mmwgxo3lwy5kz": 2,
        "beat=s1_desktop 更早的触发": 1}
touch_head 卡 45 张；契约自检 3 张
links 1500 → 75（涉及被删卡 1425 条）
```

---

## 7 · 状态 / 下一步

- **没有执行 `--apply`**，线上 state 保持原样（62 条；`mtime` 仍是 2026-11-15 06:54:20，270,121 B）。
- 清理后**不会再生**：Java 侧已正确传 `transient`（见 §8.4，代码在 `24a421d` 2026-10-31），
  唯一的活跃调用方是 Java `deliver()`，一次 POST 传全部 `fire.lines()`。
- 执行步骤见 **§9 命令清单**；复验证据见 **§8**。
- 记录在案的两个后续可选项（都不阻塞清理）：
  1. `retrieve()` 的 `plot` 权重对"有 arg 的剧情卡"一律 +0.15，建议按 `arg.kind` 区分（`script` 剧情卡不该和真实剧情同权）；
  2. 未来若 `--keep-per-beat > 1` 把某 beat 的多次触发都留下，`links`（上限 1500）仍可能被同质边挤占，届时需要调 `linkCards()` 的去重策略。

---

## 8 · 只读复验结论（2026-11-22，DSH 重启后）

复验命令（全部只读）：

```sh
python3 tools/persona_memory_dedup.py            # 人类可读
python3 tools/persona_memory_dedup.py --json     # 纯 JSON（尾部提示走 stderr）
ls -l --time-style=+%Y-%m-%d_%H:%M:%S "$P/nori_llm_state.json"
```

### 8.1 数字复现（与首轮完全一致）

```
记忆 62 → 14（删除 48）
按原因：{"契约自检卡": 3, "beat=touch_head 更早的触发": 42,
        "beat=touch_head 同一触发内合并进 mmwgxo3lwy5kz": 2,
        "beat=s1_desktop 更早的触发": 1}
touch_head 卡 45 张；契约自检 3 张
links 1500 → 75（涉及被删卡 1425 条）
```

`keep_ids` 14 个，与首轮逐条一致。state 文件 `mtime` = `2026-11-15 06:54:20`、270,121 B —— **没被任何一次 dry-run 改过**（dry-run 只 `json.load` 不写）。真目录里也没有 `.dedup-*` / `.tmp` 残留。

### 8.2 时间窗去重键的误删风险：实测余量 26 倍

分组顺序是「先按 `beat`，再按时间窗」（`plan()` → `by_beat` → `group_by_window()`），
所以**跨 beat 永不合并**，只有同一 beat 的卡才可能被判成同一次触发。

| beat | 卡数 | 10s 窗分出的组数 | 组内最大跨度 | 组间最小间隔 |
|---|---|---|---|---|
| `touch_head` | 45 | 15 | 2.6 s | **264.4 s** |
| `s1_desktop` | 2 | 2 | 0.0 s | 562,669 s（6.5 天） |
| `s2_repaired` | 1 | 1 | — | — |
| `__contract_probe_normal` | 3 | —（走探针规则全删，不参与窗口） | — | — |

- 判定阈值是 10 s，而真实组间最小间隔 264 s ⇒ **误合并概率为零**；组内 2.6 s 是"一次触发 3 句台词"的真实跨度。
- 反向风险（把一次触发拆成多组）也不存在：组内跨度 2.6 s < 10 s。
- 探针卡识别有三重标记（`arg.beat` 含 `__contract_probe` / `entities` 含 / `summary` 以「（契约自检）」开头），当前 3 张全部命中，且 14 条保留卡里没有一张沾这三条。
- `plain`（`arg.kind != 'script'` 或无 `beat`）13 条**永远不进删除集合**——脚本先分流再加组。

### 8.3 `--apply` 路径安全性：在 `/tmp` 副本上冒烟过，真 state 未动

用 `cp` 的一份副本当靶子（`--state` 指过去），跑完整 `--apply`，观察：

| 检查项 | 结果 |
|---|---|
| 备份 | 生成 `state.json.dedup-<ts>.bak`（**同一秒内连跑两次**得到 `…-044431.bak` 与 `…-044431-2.bak`，不覆盖） |
| 写盘 | `.tmp` + `os.replace` 原子替换；100,625 B，**无换行**（与 `n_llm.js:210` 的 `JSON.stringify(S)` 一致） |
| 结果 | `memories 62 → 14`、`links 1500 → 75`、`_lastHits 4 → 0`、无 `_merged_from` 残留 |
| 代表卡 | `[剧情] 一…… / 二…… / 三……`，`importance 0.9`、`arg={"kind":"script","beat":"touch_head"}` |
| 幂等 | 第二次 `--apply`：`14 → 14`、`75 → 75`、`dropped 0`（可安全重跑） |
| 不动字段 | `turns / act / persona / affect / card / digest / working / log / gameLog / seeded` 原样；`working` 24 格运行时滑窗**不清**（清了会让她"忘记刚说过的话"） |
| 异常路径 | 写盘前先 `copy2` 备份；dump 失败时原文件不动（只留 `.tmp`，可删）；回滚见 §9 第 6 步 |

顺带修掉的两处（都在脚本里，不影响 dry-run 输出）：
1. `--json` 的尾部提示改走 stderr ⇒ stdout 是可直接 `json.load` / `json.tool` 的纯 JSON；
2. `--apply` 把 `S._lastHits` 清成 `[]`（见 §5 表格）；备份名同秒冲突时追加 `-2`、`-3`。

### 8.4 清理之后会不会再长：已核实不会再长

- `HttpPersonaClient.java:55-56`：`if (write.transientOnly()) { body.put("transient", true); }`
- `SessionRuntime.java:917`：首次触发 `ScriptLineWrite.firstTime(...)`（建卡），repeatable 的后续触发走 `ScriptLineWrite.repeatOnly(...)`（`transientOnly=true` ⇒ 只上屏）。
- 测试覆盖：`SessionFactMemoryTest`（首次 `transientOnly=false`、第二次 `true`）、`HttpPersonaClientTest:82/95`；`ScriptLineWrite.java:11` 注释写明了「repeatable beat 的后续触发必须带它」。
- 这套实现来自 `24a421d`（2026-10-31 11:24），**早于** 11-08 第一批污染卡，所以那 45 张不是当前代码写的；而且现在 `deliver()` 一次 POST 就传全部 `fire.lines()`，即使 `transient` 失效，一次触发也只会建 **1** 张卡（历史上是 3 张 = 逐句 POST，3 次请求）。
- 结论：**不需要任何代码侧遗留动作**；清理不是"治标"。

### 8.5 现场状态（复验时）

- 25503 **没有监听**（`curl` 无响应、`ss` 无 `:25503`）。
- 注意有一个 `node n_llm.js` 测试实例在跑：PID 329115，`NORI_LLM_PORT=25504`，`cwd=…/NoriOS-JavaBackend/build/persona-c`。它**不是**线上实例，`pgrep -af n_llm.js` 会误命中它——判断 25503 是否停止要用 `ss -ltn | grep :25503`，不要用 pgrep。

---

## 9 · `--apply` 执行命令清单（待批准后执行）

全程在 `/home/siniplise/WorkBuddy/NoriOS-JavaBackend` 下跑。`P` / `NORI` 先设好：

```sh
NORI=/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/02_scripts/linux/nori.sh
P=/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/persona
cd /home/siniplise/WorkBuddy/NoriOS-JavaBackend
```

### 1) 基线（只读，不花 token）

```sh
python3 tools/persona_contract_check.py 25503            # 记录 memories / links 基线
python3 tools/persona_memory_dedup.py --json \
  | python3 -c "import json,sys;d=json.load(sys.stdin);print(d['total_before'],'->',d['total_after'],'links',d['links_before'],'->',d['links_before']-d['links_involving_drop'])"
```

### 2) 停 25503，并**确认端口真的没了**

```sh
echo "NORI_LLM_PORT=${NORI_LLM_PORT:-（未设，默认 25503）}"   # 设过的话会改 stop 的目标端口
bash "$NORI" stop persona
sleep 1
curl -s -m 2 http://127.0.0.1:25503/health >/dev/null && echo "⚠ 还在响应，先别继续" || echo "ok: 25503 无响应"
ss -ltn 2>/dev/null | grep -q ':25503' && echo "⚠ 25503 仍在监听" || echo "ok: 25503 未监听"
# 注意：不要用 pgrep -af n_llm.js 判断——build/persona-c 下有个 25504 的测试实例会被误命中
```

### 3) 写盘（备份 + 原子替换在同一条命令里）

```sh
python3 tools/persona_memory_dedup.py --apply
# 记下它打印的备份路径，形如：
#   $P/nori_llm_state.json.dedup-20261122-HHMMSS.bak
```

### 4) 校验

```sh
python3 - "$P/nori_llm_state.json" <<'EOF'
import json, sys
S = json.load(open(sys.argv[1], encoding='utf-8'))
print("memories:", len(S["memories"]), "links:", len(S["links"]),
      "_lastHits:", len(S.get("_lastHits") or []))
EOF
# 期望：memories: 14 links: 75 _lastHits: 0

python3 tools/persona_memory_dedup.py --json \
  | python3 -c "import json,sys;d=json.load(sys.stdin);print('再跑一次应为 14 -> 14：',d['total_before'],'->',d['total_after'])"
```

### 5) 起 25503，复跑契约检查

```sh
bash "$NORI" start persona
curl -s -m 3 http://127.0.0.1:25503/health
python3 tools/persona_contract_check.py 25503            # 期望 memories=14、links=75
```

### 6) 回滚（仅当第 4/5 步不符合预期）

```sh
bash "$NORI" stop persona
cp "$P/nori_llm_state.json.dedup-<ts>.bak" "$P/nori_llm_state.json"
bash "$NORI" start persona
```

### 7) 收尾

- 不 commit 本次改动（`docs/MEMORY_CLEANUP.md`、`tools/persona_memory_dedup.py`）除非另行批准。
- 保留 `nori_llm_state.json.dedup-<ts>.bak` 至少一轮验收，确认她的对话/检索正常后再删。
