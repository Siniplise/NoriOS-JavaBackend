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
| **access / `_lastHits`** | 合并卡的 `access` 取组内求和；`S._lastHits` 是上一轮命中的引用，清理后可能指向被删 id，`rememberCard()` 会跳过找不到的（`for..of` 里没有 find），不会崩。 |
| **必须先停 25503** | 它有 500ms 合并写 + `POST /flush`；运行中 `--apply` 会被它的下一次 `save()` 覆盖。顺序：`nori.sh stop persona` → `--apply` → `start persona`。 |
| **`--apply` 会备份** | 备份名 `nori_llm_state.dedup-<ts>.bak`，写盘走 `.tmp` + `os.replace` 原子替换，JSON 保持 minified（与 `save()` 一致）。 |
| **不要动 `nori_llm_state.bak.json`** | 那是 `save()` 的滚动备份，旧内容，留着做回滚。 |
| **可回滚** | 出错直接 `cp nori_llm_state.dedup-<ts>.bak nori_llm_state.json`（先停进程）。 |

---

## 6 · 脚本

`tools/persona_memory_dedup.py`（**默认 dry-run**）：

```sh
# 只打印（安全，不写盘）
python3 tools/persona_memory_dedup.py

# 机器可读摘要
python3 tools/persona_memory_dedup.py --json

# 真写（本轮未执行；先停 25503）
python3 tools/persona_memory_dedup.py --apply

# 调节：每个 beat 保留几次触发 / 时间窗
python3 tools/persona_memory_dedup.py --keep-per-beat 3 --window-sec 10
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

## 7 · 未做 / 下一步

- **没有执行 `--apply`**，state 文件保持原样（62 条）。
- 建议顺序：先跑 `tools/persona_contract_check.py 25503`（不花 token）确认基线 →
  停 25503 → `--apply` → 启 25503 → 再跑一次契约检查，看 `memories` 是否 14、`links` 是否 75。
- 代码侧还有两件事（不在本任务范围，记录在此）：
  1. 调用方（Java `HttpPersonaClient`）对 repeatable beat 是否稳定传 `transient:true`——若没传，清理完还会再长；
  2. `retrieve()` 的 `plot` 权重对"有 arg 的剧情卡"一律 +0.15，建议按 `arg.kind` 区分（`script` 剧情卡不该和真实剧情同权）。
