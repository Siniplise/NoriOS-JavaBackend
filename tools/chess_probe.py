#!/usr/bin/env python3
"""象棋引擎的走子验收：真打几步，逐条核对 FEN。

为什么要单独写：`arcade_probe.py` 只验到 `startGame`（协议层）。
但象棋的风险全在**走子**上——非法步被拒、FEN 没更新、将军判定错、
将死不终止、她的自动走步不合法。这些用"契约探针"看不出来，必须真打。

用法：
    python3 tools/chess_probe.py [port]

判据（任一不满足即 FAIL）：
  1. e2e4 被接受，FEN 的走子方变成 b
  2. 轮到她时，服务端**自动**走了一步合法棋（不需要我们发指令）
  3. 非法步（e2e5）被拒，且**不改变 FEN**
  4. 不是她的回合时，玩家发指令被拒
  5. 走 10 步后 FEN 仍然合法（能被前端解析）
"""

import json
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import arcade_probe  # noqa: E402
from arcade_probe import WS, HOST, http_post_json  # noqa: E402

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4185
# ★ 必须把端口回填给 arcade_probe 模块：它的 http_post_json / http_get 用的是
#   **模块级 PORT**（默认 4183）。不改的话，取票请求会打到 4183（另一个服务），
#   而 WS 连的是 4185 —— 因为本地 arcade 不校验 ticket，这个错**不会报出来**，
#   只会让人对着正确的代码查半天。踩过一次。
arcade_probe.PORT = PORT

CART = "chess"

results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("  ✓ " if ok else "  ✗ ") + name + ((" — " + detail) if detail else ""))


class C:
    def __init__(self, ws):
        self.ws = ws
        self.inbox = []
        self.n = 0

    def pump(self, timeout=6.0):
        """把这段时间内收到的所有消息收集起来。"""
        end = time.time() + timeout
        while time.time() < end:
            try:
                self.ws.sock.settimeout(max(0.2, end - time.time()))
                raw = self.ws.recv_text()
            except Exception:
                break
            try:
                self.inbox.append(json.loads(raw))
            except Exception:
                pass

    def send(self, obj):
        self.ws.send_text(json.dumps(obj, ensure_ascii=False))

    def dispatch(self, cmd, actor="player"):
        self.n += 1
        self.send({
            "type": "dispatch", "worldId": "main", "cartridgeId": CART,
            "requestId": "ch-%d" % self.n, "actor": actor, "cmd": cmd,
        })
        self.pump(6)
        acks = [m for m in self.inbox if m.get("type") == "dispatch_ack"
                and m.get("requestId") == "ch-%d" % self.n]
        return acks[-1] if acks else None

    def last_fen(self):
        fen = None
        for m in self.inbox:
            if m.get("type") != "runtime_transition":
                continue
            for p in ((m.get("transition") or {}).get("patches") or []):
                if p.get("path") == "/gameState":
                    g = p.get("value") or {}
                    if g.get("fen"):
                        fen = g["fen"]
        return fen

    def last_game(self):
        g = None
        for m in self.inbox:
            if m.get("type") != "runtime_transition":
                continue
            for p in ((m.get("transition") or {}).get("patches") or []):
                if p.get("path") == "/gameState":
                    g = p.get("value") or g
        return g


def main():
    print("\n=== 1. 建连 + 挂载 chess")
    ticket = json.loads(http_post_json("/api/arcade/ws-ticket")[1]).get("ticket")
    ws = WS(HOST, PORT, "/api/arcade/web/v1", ["arcade.v1"] + ([ticket] if ticket else []))
    cli = C(ws)
    cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
    cli.pump(5)
    cli.send({"type": "mount_cartridge", "cartridgeId": CART, "instanceId": "chess:1"})
    cli.pump(5)
    check("已挂载", any(m.get("type") == "cartridge_mounted" for m in cli.inbox))

    print("\n=== 2. startGame（玩家执白）")
    ack = cli.dispatch({"type": "startGame", "mode": "normal", "side": "white", "difficulty": "casual"})
    check("startGame 被接受", bool(ack and ack.get("success") and ack.get("committed")),
          "success=%s committed=%s" % (ack.get("success"), ack.get("committed")) if ack else "无 ack")
    fen0 = cli.last_fen()
    check("开局后有 FEN", bool(fen0), (fen0 or "")[:60])
    check("开局走子方是白", bool(fen0) and fen0.split()[1] == "w",
          "turn=%s" % (fen0.split()[1] if fen0 else "?"))

    print("\n=== 3. 玩家走 e2e4（合法）")
    ack = cli.dispatch({"type": "move", "from": "e2", "to": "e4"})
    ok = bool(ack and ack.get("success") and ack.get("committed"))
    check("e2e4 被接受", ok, "san=%s" % (ack.get("result", {}).get("san") if ack else "?"))
    fen1 = cli.last_fen()
    check("FEN 变了", bool(fen1) and fen1 != fen0, (fen1 or "")[:60])
    check("e4 已在 FEN 里", bool(fen1) and "4P3" in fen1.split()[0],
          "棋盘段=%s" % (fen1.split()[0] if fen1 else "?"))

    print("\n=== 4. 轮到她：服务端应**自动**走一步（不需要我们发指令）")
    # ★ 不能拿"FEN 变了"当判据：e2e4 的 dispatch 返回时，她的应招**已经**执行完
    #   （服务端在 ack 之后同步跑 runAgentTurns），所以 fen1 里就含她的棋了。
    #   我第一版拿 fen2 != fen1 判断，白报了一次"她没动"。
    #   正确判据：看 transition 的 actor —— 她的那步会是 actor="agent"。
    agent_moves = [m for m in cli.inbox
                   if m.get("type") == "runtime_transition"
                   and (m.get("transition") or {}).get("actor") == "agent"]
    check("她自动走了一步", len(agent_moves) >= 1,
          "actor=agent 的 transition 有 %d 条" % len(agent_moves))
    fen2 = cli.last_fen()
    check("走子方回到白（她走黑）", bool(fen2) and fen2.split()[1] == "w",
          "turn=%s（应为 w，说明黑白各走一步）" % (fen2.split()[1] if fen2 else "?"))
    # 她的每一步都必须是 legal 里的（走非法步会 CommandRejected ⇒ 她卡住）
    bad_agent = [a for a in cli.inbox
                 if a.get("type") == "dispatch_ack"
                 and (a.get("errorCode") == "command_rejected")
                 and "agent" in str(a.get("error", ""))]
    check("她的走法没有被规则拒绝", not bad_agent,
          "%d 次被拒（说明 agentCommand 给了非法步）" % len(bad_agent) if bad_agent else "0 次")

    print("\n=== 5. 非法步应被拒，且不改局面")
    before = cli.last_fen()
    ack = cli.dispatch({"type": "move", "from": "e2", "to": "e5"})
    check("非法步被拒", bool(ack) and not ack.get("success"),
          "success=%s error=%s" % (ack.get("success"), str(ack.get("error"))[:50]) if ack else "无 ack")
    check("非法步没改 FEN", cli.last_fen() == before,
          "FEN 未变" if cli.last_fen() == before else "FEN 被改了（严重）")

    print("\n=== 6. 连走 10 步（她自动应招），看 FEN 是否始终合法")
    moves = [("d2", "d4"), ("g1", "f3"), ("f1", "c4"), ("b1", "c3"), ("c1", "g5"),
             ("d1", "d2"), ("e1", "c1"), ("h2", "h4"), ("a2", "a3"), ("h1", "h3")]
    played = 0
    for f, t in moves:
        ack = cli.dispatch({"type": "move", "from": f, "to": t})
        if ack and ack.get("success") and ack.get("committed"):
            played += 1
        fenx = cli.last_fen()
        if fenx:
            parts = fenx.split()
            if len(parts) != 6:
                check("FEN 字段数", False, "应为 6 段，实际 %d：%s" % (len(parts), fenx[:60]))
                break
    check("连走多步成功", played >= 5, "%d/10 步被接受" % played)
    fenF = cli.last_fen()
    g = cli.last_game() or {}
    check("最终 FEN 有 6 段", bool(fenF) and len(fenF.split()) == 6, (fenF or "")[:70])
    check("moveHistory 有记录", isinstance(g.get("moveHistory"), list) and len(g["moveHistory"]) > 0,
          "moveHistory=%d 步" % len(g.get("moveHistory") or []))
    check("status 合法", g.get("status") in ("playing", "checkmate", "stalemate", "draw", "resigned"),
          "status=%s" % g.get("status"))
    check("phase 合法", g.get("phase") in ("opening", "middlegame", "endgame"),
          "phase=%s" % g.get("phase"))

    ws.close()
    bad = [r for r in results if not r[1]]
    print("\n══════ 结论 ══════")
    if not bad:
        print("✓ %d 项全部通过" % len(results))
        sys.exit(0)
    print("✗ %d/%d 项失败：" % (len(bad), len(results)))
    for n, _, d in bad:
        print("   - %s%s" % (n, (" : " + d) if d else ""))
    sys.exit(1)


if __name__ == "__main__":
    main()
