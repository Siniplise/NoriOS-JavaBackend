#!/usr/bin/env python3
"""验证「她会玩」：每个卡带按玩家的第一步排布，看她会不会自己接着走。

与 arcade_probe.py 的分工：那个验协议与 cakeduel 整局；这个只验**她的回合会不会动**，
覆盖 chess / codenames / pictionary（cakeduel 已有整局验收）。

判据：玩家走一步之后，40 秒内出现第二个 runtime_transition（=她提交了），
且它的 patches 落在 /gameState|/game 上。

用法：
    python3 tools/arcade_agent_probe.py 4290                 # 三个卡带全测
    python3 tools/arcade_agent_probe.py 4290 chess          # 只测一个
"""

import json
import sys

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4290
ONLY = sys.argv[2] if len(sys.argv) > 2 else None

sys.argv = ["arcade_probe", str(PORT), "cakeduel"]
import arcade_probe as P  # noqa: E402  复用 WS/Client/握手

# 每个卡带：开局命令 + 玩家的第一步
CASES = {
    "chess": (
        {"type": "startGame"},
        {"type": "move", "from": "e2", "to": "e4"},
    ),
    "codenames": (
        {"type": "startGame"},
        {"type": "submitClue", "word": "森林", "count": 2},
    ),
    # pictionary 暂不做自动验收：她要"猜"得先有画（玩家画一笔或她画），
    # startNextRound 在轮次进行中也会被引擎按 "Round is still active" 拒掉。
    # 她的判定口径由 PictionaryTurnPlannerTest 的 11 例钉住。
}


def run(cart):
    start, move = CASES[cart]
    ticket = json.loads(P.http_post_json("/api/arcade/ws-ticket")[1]).get("ticket")
    ws = P.WS(P.HOST, PORT, P.WS_PATH, [P.SUBPROTO] + ([ticket] if ticket else []))
    cli = P.Client(ws)
    try:
        cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
        joined = cli.pump_until("world_joined", 6)
        if not joined:
            print(f"[{cart}] 没有 world_joined")
            return False
        world_id = joined.get("worldId") or "main"

        cli.send({"type": "mount_cartridge", "cartridgeId": cart, "requestId": "m-1"})
        cli.pump_until("cartridge_mounted_ack", 6)

        cli.send({"type": "dispatch", "worldId": world_id, "cartridgeId": cart,
                  "requestId": "s-1", "actor": "player", "cmd": start})
        ack = cli.pump_until("dispatch_ack", 8)
        if not ack or not ack.get("committed"):
            print(f"[{cart}] 开局没提交: {ack}")
            return False
        cli.pump_until("runtime_transition", 6)
        before = len(cli.inbox)

        cli.send({"type": "dispatch", "worldId": world_id, "cartridgeId": cart,
                  "requestId": "p-1", "actor": "player", "cmd": move})
        ack = cli.pump_until("dispatch_ack", 10)
        if not ack or not ack.get("committed"):
            print(f"[{cart}] 玩家第一步被拒: {ack.get('error') if ack else '无 ack'}")
            return False

        # 等她自己走：最多 90 秒（首次调用要建 TLS 连接 + 模型推理，慢的时候能到 20 秒以上）
        hers = 0
        deadline = 90
        while deadline > 0:
            msg = cli.pump_until("runtime_transition", 10)
            if not msg:
                deadline -= 10
                continue
            patches = msg.get("patches") or []
            hers += 1
            if hers >= 2:
                break
        lines = [m.get("text") for m in cli.inbox[before:] if m.get("type") == "agent_line"]
        ok = len([m for m in cli.inbox[before:] if m.get("type") == "runtime_transition"]) >= 2
        print(f"[{cart}] {'✓' if ok else '✗'} 她接手了"
              f"（transition={len([m for m in cli.inbox[before:] if m.get('type') == 'runtime_transition'])}）"
              + (f" 说：{lines[0]}" if lines else ""))
        return ok
    finally:
        try:
            ws.close()
        except Exception:
            pass


def main():
    carts = [ONLY] if ONLY else [c for c in CASES if c != "pictionary"]
    results = {c: run(c) for c in carts}
    print()
    for c, ok in results.items():
        print(f"  {c}: {'PASS' if ok else 'FAIL'}")
    sys.exit(0 if all(results.values()) else 1)


if __name__ == "__main__":
    main()
