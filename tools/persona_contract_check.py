#!/usr/bin/env python3
"""25503 契约自检：改完之后跑一遍，看"接上了没有"。

## 为什么需要这个脚本

改 25503 最危险的失败形态不是报错，是**静默不匹配**：

    Java 发 clueMode=true  →  25503 不读这个字段（但也不会报错）
    Java 等 clue.word      →  它靠 prompt 措辞碰运气
    ⇒ 我画你猜"她给提示词"偶发失效，日志里一个字都没有

同类还有：`transient` 以为生效其实没生效、`actions` 返回了 legal 里没有的 id
（Java 侧会静默过滤成空 → 兜底走 legal[0] → 看起来"她只会一种走法"）。

这些都**不会报错**，只有对着契约逐条验才看得见。所以有这个脚本。

## 用法

    python3 tools/persona_contract_check.py                  # 默认 25503
    python3 tools/persona_contract_check.py 25504            # 换端口
    python3 tools/persona_contract_check.py 25503 --llm      # 额外验 /game-turn（会真调 LLM）

默认**不**跑 /game-turn：它会真花 token、真写 gameLog。要验再加 --llm。

## 三条结论的含义

    ✓ 接上了      这一条契约满足
    ⚠ 未验证      需要 --llm 或需要特定状态才能验（不是失败）
    ✗ 接不上      这一条会静默出错，必须改

退出码 0 = 没有 ✗；1 = 有 ✗。
"""

import json
import sys
import time
import urllib.error
import urllib.request

HOST = "127.0.0.1"
PORT = 25503
args = [a for a in sys.argv[1:] if not a.startswith("--")]
if args:
    PORT = int(args[0])
CHECK_LLM = "--llm" in sys.argv

results = []


def note(status, name, detail=""):
    results.append((status, name, detail))
    print("  %s %s%s" % (status, name, (" — " + detail) if detail else ""))


def http(method, path, body=None, timeout=30):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(
        "http://%s:%d%s" % (HOST, PORT, path),
        data=data,
        method=method,
        headers={"Content-Type": "application/json"},
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout) as r:
        return r.status, json.loads(r.read().decode() or "{}")


def safe(method, path, body=None, timeout=30):
    try:
        return http(method, path, body, timeout)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except Exception:
            return e.code, {}
    except Exception as e:
        return None, {"__error": str(e)}


def memories():
    st, d = safe("GET", "/health", timeout=8)
    return d.get("memories") if st == 200 else None


def main():
    print("\n=== 0. 服务可达（%s:%d）" % (HOST, PORT))
    st, health = safe("GET", "/health", timeout=8)
    if st != 200:
        note("✗", "服务不可达", "先确认 25503 在跑（node n_llm.js）")
        return finish()
    note("✓", "服务可达", "model=%s turns=%s memories=%s" %
         (health.get("model"), health.get("turns"), health.get("memories")))

    # ── 人格与标准记忆的来源（脱离 V4.4 的判据）──
    print("\n=== 1. 人格材料来源（判据：PERSONA_PATHS 里不该有 V4.4）")
    std_file = health.get("stdFile") or ""
    note("✓" if std_file == "standard_memory.md" else "⚠",
         "标准记忆用恒定底座" if std_file == "standard_memory.md" else "标准记忆仍在按 act 分片",
         "stdFile=%s" % (std_file or "(空)"))
    note("⚠", "persona 来源需看启动日志",
         "日志里应是 `persona loaded .../prompts/public/personality_prompt.md 14057 chars`；"
         "若还是 `...V4.4.md 8975 chars` ⇒ 改了没重启")

    # ── /state 的结构（管理页直接读它）──
    print("\n=== 2. /state 结构（管理页与 AdminPeekController 直接读）")
    st, state = safe("GET", "/state", timeout=8)
    if st != 200:
        note("✗", "/state 不可读", "管理页会显示旧值")
    else:
        need = ["persona", "memories", "links", "log"]
        missing = [k for k in need if k not in state]
        note("✓" if not missing else "✗",
             "顶层键齐备" if not missing else "缺顶层键",
             ("缺=%s" % missing) if missing else "含 persona/memories/links/log，另有 %d 个扩展键" % (len(state) - 4))
        p = state.get("persona") or {}
        pneed = ["trust", "intimacy", "curiosity", "fear", "suspicion", "mood", "goal"]
        pmiss = [k for k in pneed if k not in p]
        note("✓" if not pmiss else "✗",
             "persona 子字段齐备" if not pmiss else "persona 缺字段",
             ("缺=%s（personaBlock() 会拼出 undefined）" % pmiss) if pmiss else "7 个字段都在")

    # ── /nori-scriptline 的 transient 语义 ──
    print("\n=== 3. /nori-scriptline：transient 必须真的不建卡")
    m0 = memories()
    if m0 is None:
        note("✗", "拿不到记忆数", "无法验证")
    else:
        st, r1 = safe("POST", "/nori-scriptline", {
            "beat": "__contract_probe_transient", "emotion": "neutral",
            "lines": ["（契约自检）"], "transient": True,
        }, timeout=10)
        m1 = memories()
        if st != 200:
            note("✗", "transient 请求失败", "HTTP %s %s" % (st, str(r1)[:80]))
        elif m1 is not None and m1 == m0:
            note("✓", "transient 不建卡", "记忆数 %s → %s 未变" % (m0, m1))
        else:
            note("✗", "transient 不生效（会挤满长期记忆）",
                 "记忆数 %s → %s；旧版把 importance 写死 0.9 且无视 transient" % (m0, m1))

        # 普通写入必须建卡（否则另一个方向的 bug：该记的没记）
        st, r2 = safe("POST", "/nori-scriptline", {
            "beat": "__contract_probe_normal", "emotion": "neutral",
            "lines": ["（契约自检）"], "memory": "（契约自检）这是一条应被记录的测试记忆",
            "importance": 0.5,
        }, timeout=10)
        m2 = memories()
        if st != 200:
            note("✗", "普通 scriptline 失败", "HTTP %s" % st)
        elif m2 is not None and m2 == (m1 or 0) + 1:
            note("✓", "普通写入建卡", "记忆数 %s → %s" % (m1, m2))
        else:
            note("✗", "普通写入没建卡（该记的没记）", "记忆数 %s → %s" % (m1, m2))

        # 响应里的字段名（Java 不读，但脚本/测试可能读）
        keys = sorted(r2.keys()) if isinstance(r2, dict) else []
        note("✓" if "memAdded" in keys else "⚠",
             "响应含 memAdded" if "memAdded" in keys else "响应无 memAdded",
             "键=%s" % ",".join(keys))

    # ── /game-note：只记不答 ──
    print("\n=== 4. /game-note：只记不答，不许产生台词")
    m_before = memories()
    st, r = safe("POST", "/game-note", {"game": "contract_probe", "dropped": 1}, timeout=10)
    if st != 200:
        note("✗", "/game-note 失败", "HTTP %s" % st)
    else:
        bad = [k for k in ("line", "lines", "text", "reply") if k in r]
        note("✓" if not bad else "✗",
             "不产生输出" if not bad else "产生了输出（会让她凭空插一句）",
             "键=%s" % ",".join(sorted(r.keys())))

    # ── /act：切阶段不炸 ──
    print("\n=== 5. /act：切阶段")
    st, act_state = safe("GET", "/state", timeout=8)
    cur_act = (act_state or {}).get("act")
    st, r = safe("POST", "/act", {"act": cur_act}, timeout=10)
    note("✓" if st == 200 else "✗",
         "切到当前 act 不报错" if st == 200 else "/act 失败",
         "act=%s HTTP %s" % (cur_act, st))

    # ── /game-turn：只在显式要求时验 ──
    print("\n=== 6. /game-turn：请求/响应形状")
    if not CHECK_LLM:
        note("⚠", "未验证（需 --llm）", "它会真花 token 并写 gameLog；加 --llm 才跑")
    else:
        legal = [{"id": "pass", "desc": "放行"}, {"id": "challenge", "desc": "戳穿谎言"}]
        payload = {
            "game": "cakeduel",
            "observation": "契约自检：第1局进攻阶段，你是防守方，对方声明第0张是士兵。",
            "directive": "",
            "legal": legal,
            "maxActions": 1,
            "clueMode": False,
        }
        t0 = time.time()
        st, r = safe("POST", "/game-turn", payload, timeout=40)
        dt = time.time() - t0
        if st != 200:
            note("✗", "/game-turn 失败", "HTTP %s %s" % (st, str(r)[:100]))
        else:
            note("✓", "/game-turn 通", "%.2fs" % dt)
            if not r.get("ok"):
                note("✗", "ok 不为 true", "Java 侧会当成'大脑宕了'抛异常")
            # actions 必须是 legal 里的 id
            acts = r.get("actions") or []
            ids = {x["id"] for x in legal}
            bogus = [a for a in acts if a not in ids]
            note("✓" if not bogus else "✗",
                 "actions 都在 legal 里" if not bogus else "actions 含非法 id（Java 会静默过滤）",
                 "actions=%s legal=%s%s" % (acts, sorted(ids), (" 非法=" + str(bogus)) if bogus else ""))
            # actions 非空（空会导致她不走）
            note("✓" if acts else "✗",
                 "actions 非空" if acts else "actions 为空（她不动）",
                 "len=%d" % len(acts))
            # lines / line 至少有一个
            has = bool(r.get("lines")) or bool(r.get("line"))
            note("✓" if has else "⚠",
                 "有台词" if has else "没有台词（能走但不出声）",
                 "lines=%s line=%r" % (r.get("lines"), str(r.get("line"))[:40]))
            # emotion 必须能归一化
            emo = r.get("emotion")
            note("✓" if emo else "⚠", "emotion 有值" if emo else "emotion 缺失",
                 "emotion=%s（缺失会降级 neutral；新增情绪词要同步 normEmo 白名单）" % emo)
            note("✓" if isinstance(r.get("ms"), (int, float)) else "⚠",
                 "ms 有值", "ms=%s" % r.get("ms"))

        # ★ clueMode：当前已知缺口，单独验
        print("\n=== 7. clueMode=true 时是否真的产出 clue")
        payload2 = dict(payload)
        payload2["game"] = "codenames"
        payload2["observation"] = ("森林寻宝。轮到你出提示词，你要让同伴猜出你方词。"
                                  "（契约自检：这一步必须给 clue）")
        payload2["legal"] = [{"id": "clue", "desc": "给你的提示词（写在 clue 字段里）"}]
        payload2["clueMode"] = True
        st, r2 = safe("POST", "/game-turn", payload2, timeout=40)
        if st != 200:
            note("⚠", "codenames 调用失败", "HTTP %s（可能是模型/内存问题，与契约无关）" % st)
        else:
            clue = r2.get("clue")
            ok_clue = isinstance(clue, dict) and isinstance(clue.get("word"), str) and clue.get("word")
            note("✓" if ok_clue else "✗",
                 "clueMode=true 产出了 clue" if ok_clue else
                 "clueMode=true 但没给 clue（Java 侧 clue.word 为空 ⇒ 这一手白走）",
                 "clue=%s" % json.dumps(clue, ensure_ascii=False)[:80])
            if not ok_clue:
                note("✗", "根因：25503 不读 clueMode",
                     "它靠 prompt 措辞判断'要不要出提示词'⇒ 偶发失效。"
                     "修法：在 gameTurn 里读 body.clueMode，为 true 时强制要求 JSON 带 clue")

    finish()


def finish():
    bad = [r for r in results if r[0] == "✗"]
    warn = [r for r in results if r[0] == "⚠"]
    print("\n══════ 结论 ══════")
    if not bad:
        print("✓ 没有'接不上'的项（%d 项通过，%d 项未验证）" % (len(results) - len(warn), len(warn)))
        sys.exit(0)
    print("✗ %d 项接不上：" % len(bad))
    for _, name, detail in bad:
        print("   - %s%s" % (name, (" : " + detail) if detail else ""))
    print("\n这些都不会报错，只会让功能静默失效。逐条改完再跑一次。")
    sys.exit(1)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("异常:", e)
        finish()
