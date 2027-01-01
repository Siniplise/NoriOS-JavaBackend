#!/usr/bin/env python3
"""25503 记忆去重（dry-run 优先）。

背景：`/nori-scriptline` 的剧情卡（特别是 repeatable 的 touch_head）在
`transient` 机制落地之前，每次触发都会写一条长期记忆。结果是
`nori_llm_state.json` 里 45 张几乎同文的摸头卡 + 3 张契约自检卡，
把 `links`（上限 1500）挤到 93% 都是摸头卡之间的边，检索 topK=4 被同质卡占满。

本脚本只做一件事：按「beat + 时间窗」聚合同一次触发，把一组卡合并成 1 张，
同一 beat 的多次触发默认只保留最新一次（`--keep-per-beat` 可调），
并删除契约自检卡。**默认 dry-run，只打印；`--apply` 才写盘。**

用法：
    python3 tools/persona_memory_dedup.py                 # dry-run
    python3 tools/persona_memory_dedup.py --json          # 机器可读摘要
    python3 tools/persona_memory_dedup.py --apply         # ⚠ 真写（先停 25503）
    python3 tools/persona_memory_dedup.py --keep-per-beat 3

约束：
  · 只读写 `--state` 指定的 state 文件，默认线上 persona 目录的 state。
  · `--apply` 先备份到同目录 `nori_llm_state.dedup-<ts>.json.bak`，
    再用 tmp + rename 原子替换。
  · 合并后的代表卡沿用「被保留那一条」的 id，因此指向它的 links 不会断。
"""

import argparse
import json
import os
import shutil
import sys
import time
from collections import defaultdict

DEFAULT_STATE = os.path.expanduser(
    "~/WorkBuddy/NoriOSNew/Cleaned_Space_Current/"
    "01_runtime/persona/nori_llm_state.json"
)
WINDOW_SEC_DEFAULT = 10
KEEP_PER_BEAT_DEFAULT = 1
PROBE_MARK = "__contract_probe"


def beat_of(m):
    arg = m.get("arg") or {}
    if arg.get("kind") == "script":
        return str(arg.get("beat") or "")
    return ""


def is_probe(m):
    if PROBE_MARK in beat_of(m):
        return True
    if PROBE_MARK in " ".join(m.get("entities") or []):
        return True
    return str(m.get("summary") or "").startswith("（契约自检）")


def group_by_window(cards, window_sec):
    """同 beat 的卡按 at 升序，相邻差 <= window 的归为同一次触发。"""
    groups = []
    cur = []
    for m in sorted(cards, key=lambda x: x.get("at") or 0):
        if not cur:
            cur = [m]
            continue
        gap = (m.get("at") or 0) - (cur[-1].get("at") or 0)
        if gap <= window_sec * 1000:
            cur.append(m)
        else:
            groups.append(cur)
            cur = [m]
    if cur:
        groups.append(cur)
    return groups


def merge_group(group):
    """把一次触发里的多条台词卡合并成 1 张代表卡（取最新那条的 id/emb）。"""
    latest = max(group, key=lambda x: x.get("at") or 0)
    merged = dict(latest)

    # summary：去掉统一前缀后去重连接
    texts = []
    for m in group:
        s = str(m.get("summary") or "")
        if s.startswith("[剧情] "):
            s = s[len("[剧情] "):]
        if s and s not in texts:
            texts.append(s)
    merged["summary"] = "[剧情] " + " / ".join(texts) if texts else str(latest.get("summary") or "")

    # facts：保留各条台词摘要，去重，最多 6 条
    facts = []
    for m in group:
        for f in m.get("facts") or []:
            if f not in facts:
                facts.append(f)
    merged["facts"] = facts[:6]

    # entities / importance / access / turn 取并集或最大值
    ents = []
    for m in group:
        for e in m.get("entities") or []:
            if e not in ents:
                ents.append(e)
    if ents:
        merged["entities"] = ents
    merged["importance"] = max(float(m.get("importance") or 0) for m in group)
    merged["access"] = sum(int(m.get("access") or 0) for m in group)
    merged["turn"] = max(int(m.get("turn") or 0) for m in group)
    merged["at"] = max(int(m.get("at") or 0) for m in group)
    merged["_merged_from"] = [m.get("id") for m in group]
    return merged


def plan(state, window_sec, keep_per_beat):
    ms = state.get("memories") or []
    probes = [m for m in ms if is_probe(m)]
    script = [m for m in ms if not is_probe(m) and beat_of(m)]
    plain = [m for m in ms if not is_probe(m) and not beat_of(m)]

    keep, drop = [], []
    keep.extend(plain)
    for m in probes:
        drop.append({"m": m, "why": "契约自检卡（__contract_probe / （契约自检））"})

    by_beat = defaultdict(list)
    for m in script:
        by_beat[beat_of(m)].append(m)

    for beat, cards in by_beat.items():
        groups = group_by_window(cards, window_sec)
        # 最新 keep_per_beat 组保留，其余整组删
        keep_groups = groups[-keep_per_beat:] if keep_per_beat > 0 else []
        drop_groups = groups[: len(groups) - len(keep_groups)] if keep_per_beat > 0 else groups
        for g in drop_groups:
            for m in g:
                drop.append({
                    "m": m,
                    "why": "beat=%s 更早的触发（保留最新 %d 次）" % (beat, keep_per_beat),
                })
        for g in keep_groups:
            rep = merge_group(g) if len(g) > 1 else dict(g[0])
            keep.append(rep)
            for m in g:
                if len(g) > 1 and m.get("id") != rep.get("id"):
                    drop.append({"m": m, "why": "beat=%s 同一触发内合并进 %s" % (beat, rep.get("id"))})

    # 去重后按原顺序排（保持 state 里记忆的时间序）
    order = {m.get("id"): i for i, m in enumerate(ms)}
    keep.sort(key=lambda m: order.get(m.get("id"), 10**9))

    kept_ids = {m.get("id") for m in keep}
    drop_ids = {d["m"].get("id") for d in drop}
    assert not (kept_ids & drop_ids), "keep/drop 重叠：%s" % (kept_ids & drop_ids)
    return {"keep": keep, "drop": drop, "probes": probes, "script": script, "plain": plain}


def apply_plan(state, result):
    ms = state.get("memories") or []
    keep = result["keep"]
    kept_ids = {m.get("id") for m in keep}
    drop_ids = {d["m"].get("id") for d in result["drop"]}

    # 1) memories 换成 keep（去掉内部调试字段）
    state["memories"] = [
        {k: v for k, v in m.items() if not k.startswith("_")} for m in keep
    ]

    # 2) links：删掉指向被删卡的边（保留指向保留卡的边）
    links = state.get("links") or []
    state["links"] = [l for l in links if l.get("a") in kept_ids and l.get("b") in kept_ids]

    # 3) working 里若还压着被删卡的同名剧情条目，不动（那是运行时滑窗，由 n_llm.js 自己滚）

    # 4) `_lastHits` = 上一次 retrieve 的命中缓存（含被删卡的完整内存副本）。
    #    `buildPrompt()` 每回合都会重建它，但 `consolidate()` 在重建之前会读旧值
    #    （n_llm.js:930）⇒ 不清掉的话，删掉的卡还会被注入一次 prompt。
    #    清成 [] 让下一次 retrieve 重新算，成本可忽略。
    had_last_hits = len(state.get("_lastHits") or [])
    state["_lastHits"] = []
    return {
        "memories_before": len(ms),
        "memories_after": len(state["memories"]),
        "links_before": len(links),
        "links_after": len(state["links"]),
        "dropped": len(drop_ids),
        "last_hits_cleared": had_last_hits,
    }


def fmt_ts(ms):
    try:
        return time.strftime("%m-%d %H:%M:%S", time.localtime((ms or 0) / 1000))
    except Exception:
        return "?"


def main():
    ap = argparse.ArgumentParser(description="25503 记忆去重（默认 dry-run）")
    ap.add_argument("--state", default=DEFAULT_STATE, help="state 文件路径")
    ap.add_argument("--apply", action="store_true", help="真写盘（默认只打印）")
    ap.add_argument("--json", action="store_true", help="输出机器可读摘要")
    ap.add_argument("--window-sec", type=float, default=WINDOW_SEC_DEFAULT,
                    help="同一次触发的时间窗（秒），默认 %d" % WINDOW_SEC_DEFAULT)
    ap.add_argument("--keep-per-beat", type=int, default=KEEP_PER_BEAT_DEFAULT,
                    help="每个 beat 保留最近几次触发，默认 %d" % KEEP_PER_BEAT_DEFAULT)
    args = ap.parse_args()

    if not os.path.isfile(args.state):
        sys.exit("state 不存在：%s" % args.state)
    with open(args.state, "r", encoding="utf-8") as f:
        state = json.load(f)

    result = plan(state, args.window_sec, args.keep_per_beat)
    keep, drop = result["keep"], result["drop"]

    by_why = defaultdict(int)
    for d in drop:
        by_why[d["why"].split("（")[0]] += 1

    summary = {
        "state": args.state,
        "total_before": len(state.get("memories") or []),
        "total_after": len(keep),
        "drop_count": len(drop),
        "drop_by_reason": dict(by_why),
        "touch_head": sum(1 for m in result["script"] if beat_of(m) == "touch_head"),
        "probe": len(result["probes"]),
        "links_before": len(state.get("links") or []),
        "links_involving_drop": sum(
            1 for l in (state.get("links") or [])
            if l.get("a") in {d["m"].get("id") for d in drop}
            or l.get("b") in {d["m"].get("id") for d in drop}
        ),
        "keep_ids": [m.get("id") for m in keep],
        "mode": "apply" if args.apply else "dry-run",
    }

    if args.json:
        print(json.dumps(summary, ensure_ascii=False, indent=2))
    else:
        print("=== 25503 记忆去重 · %s ===" % summary["mode"])
        print("state: %s" % args.state)
        print("记忆 %d → %d（删除 %d）" % (summary["total_before"], summary["total_after"], summary["drop_count"]))
        print("按原因：%s" % json.dumps(summary["drop_by_reason"], ensure_ascii=False))
        print("touch_head 卡 %d 张；契约自检 %d 张" % (summary["touch_head"], summary["probe"]))
        print("links %d → %d（涉及被删卡 %d 条）" % (
            summary["links_before"], summary["links_before"] - summary["links_involving_drop"],
            summary["links_involving_drop"]))
        print()
        print("--- 将删除 ---")
        for d in sorted(drop, key=lambda x: (x["m"].get("at") or 0)):
            m = d["m"]
            print("  %s  %s  beat=%-22s imp=%-4s %s" % (
                m.get("id"), fmt_ts(m.get("at")), beat_of(m) or "-",
                m.get("importance"), str(m.get("summary") or "")[:44]))
        print()
        print("--- 保留 ---")
        for m in keep:
            extra = ""
            if m.get("_merged_from"):
                extra = "  (合并 %d 条: %s)" % (len(m["_merged_from"]), ",".join(m["_merged_from"]))
            print("  %s  %s  beat=%-22s imp=%-4s %s%s" % (
                m.get("id"), fmt_ts(m.get("at")), beat_of(m) or "-",
                m.get("importance"), str(m.get("summary") or "")[:44], extra))

    if not args.apply:
        hint = "(dry-run：未写盘。确认后加 --apply，且先停 25503)"
        print(hint, file=sys.stderr if args.json else sys.stdout)
        return

    # ---- apply ----
    ts = time.strftime("%Y%m%d-%H%M%S")
    backup = args.state + ".dedup-%s.bak" % ts
    n = 1
    while os.path.exists(backup):           # 同一秒内连跑两次也不覆盖上一份备份
        n += 1
        backup = args.state + ".dedup-%s-%d.bak" % (ts, n)
    shutil.copy2(args.state, backup)
    stats = apply_plan(state, result)
    tmp = args.state + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, args.state)
    print("\n[apply] 已写盘：%s" % args.state)
    print("[apply] 备份：%s" % backup)
    print("[apply] %s" % json.dumps(stats, ensure_ascii=False))


if __name__ == "__main__":
    main()
