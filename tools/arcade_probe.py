#!/usr/bin/env python3
"""最小 WebSocket 客户端 + arcade 协议探针（只用标准库）。

为什么不用 Node 的 WebSocket：这个沙箱内存紧张，undici 内部用 wasm 的 llhttp
在实例化时 OOM，报错却是 "non-101 status code"，**看起来像服务端拒绝升级**，
极易误判。用标准库手写反而更可靠，还能直接打印服务端返回的每一个响应头。

用法：
    python3 tools/arcade_probe.py [port] [cartridge]
    python3 tools/arcade_probe.py 4183 cakeduel --headers   # 只看握手头

判据（任一不满足即 FAIL）：
  1. POST /api/arcade/ws-ticket → {ticket}
  2. WS 握手 101，且回选了子协议（不回选时浏览器会直接断）
  3. open_my_web_world → world_joined（含 session、world.mountedCartridges）
  4. mount_cartridge → cartridge_mounted + cartridge_mounted_ack
  5. dispatch → dispatch_ack，且 **success 在顶层**（嵌套 ack 会被前端 Zod 拒收）
  6. ping → pong
"""

import base64
import json
import os
import socket
import ssl
import struct
import sys
import time
import urllib.request

HOST = "127.0.0.1"
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4183
CART = sys.argv[2] if len(sys.argv) > 2 else "cakeduel"
SHOW_HEADERS = "--headers" in sys.argv
PLAY = "--play" in sys.argv
BOOT = "--boot" in sys.argv

WS_PATH = "/api/arcade/web/v1"
SUBPROTO = "arcade.v1"

# 各卡带的 state 形状（全部来自 golden 的 cartridge_mounted 实测，不是猜的）：
#   board    = "还没开局"那个字段的名字（null 表示未开局）
#   settings = 前端**无保护读取**的键，缺了会抛 `Cannot read properties of undefined`
# ★ 之前一套断言套所有卡带 ⇒ 对 chess/pictionary 报假失败，害人改错地方。
STATE_SPEC = {
    "cakeduel": {"board": "game", "settings": ["difficulty", "roundsToWin", "seed"]},
    "chess": {"board": "gameState",
              "settings": ["playerSide", "difficulty", "locale"]},
    "pictionary": {"board": "gameState",
                   "settings": ["sessionDurationMs", "inferenceMode", "locale"]},
    # codenames 没有 golden 依据（录制那次没人玩过）；只要求"有 settings 对象"
    "codenames": {"board": "gameState", "settings": []},
}

results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("  \u2713 " if ok else "  \u2717 ") + name + ((" \u2014 " + detail) if detail else ""))
    return ok


def http_post_json(path, body=None):
    data = json.dumps(body).encode() if body is not None else b""
    req = urllib.request.Request(
        "http://%s:%d%s" % (HOST, PORT, path),
        data=data,
        method="POST",
        headers={"Content-Type": "application/json", "Content-Length": str(len(data))},
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=8) as r:
        return r.status, r.read().decode("utf-8", "replace")


def http_get(path):
    req = urllib.request.Request("http://%s:%d%s" % (HOST, PORT, path))
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=8) as r:
        return r.status, r.read().decode("utf-8", "replace")


class WS:
    """RFC 6455 客户端，只够用：文本帧 + 掩码 + 关闭。"""

    def __init__(self, host, port, path, subprotocol):
        self.sock = socket.create_connection((host, port), timeout=10)
        key = base64.b64encode(os.urandom(16)).decode()
        lines = [
            "GET %s HTTP/1.1" % path,
            "Host: %s:%d" % (host, port),
            "Upgrade: websocket",
            "Connection: Upgrade",
            "Sec-WebSocket-Key: %s" % key,
            "Sec-WebSocket-Version: 13",
            "Origin: http://%s:%d" % (host, port),
        ]
        if subprotocol:
            # 前端正是这样发的：业务协议 + ticket 协议
            lines.append("Sec-WebSocket-Protocol: %s" % ", ".join(subprotocol))
        self.sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())

        # 读响应头（逐字节，直到 \r\n\r\n；避免吃掉后续帧的字节）
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(1)
            if not chunk:
                raise RuntimeError("握手期间连接被关闭，已收到: %r" % buf[:200])
            buf += chunk
        head, _, rest = buf.partition(b"\r\n\r\n")
        self.raw_head = head.decode("utf-8", "replace")
        self.pending = rest
        first = self.raw_head.split("\r\n")[0]
        self.status = int(first.split()[1]) if len(first.split()) > 1 else 0
        self.headers = {}
        for line in self.raw_head.split("\r\n")[1:]:
            k, _, v = line.partition(":")
            self.headers[k.strip().lower()] = v.strip()
        if self.status != 101:
            raise RuntimeError("握手失败: %s" % first)

    def _recv_exact(self, n):
        out = b""
        while len(out) < n:
            if self.pending:
                take = self.pending[: n - len(out)]
                self.pending = self.pending[len(take):]
                out += take
            else:
                chunk = self.sock.recv(n - len(out))
                if not chunk:
                    raise RuntimeError("连接已关闭")
                out += chunk
        return out

    def send_text(self, text):
        payload = text.encode("utf-8")
        mask = os.urandom(4)
        n = len(payload)
        header = bytearray([0x81])
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        header += mask
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def recv_text(self):
        b1, b2 = self._recv_exact(2)
        opcode = b1 & 0x0F
        masked = b2 & 0x80
        n = b2 & 0x7F
        if n == 126:
            n = struct.unpack(">H", self._recv_exact(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", self._recv_exact(8))[0]
        mk = self._recv_exact(4) if masked else b"\0\0\0\0"
        data = self._recv_exact(n) if n else b""
        if masked:
            data = bytes(b ^ mk[i % 4] for i, b in enumerate(data))
        if opcode == 0x8:
            raise RuntimeError("服务端关闭连接")
        if opcode == 0x9:  # ping → 回 pong
            return self.recv_text()
        return data.decode("utf-8", "replace")

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


class Client:
    def __init__(self, ws):
        self.ws = ws
        self.inbox = []

    def pump_until(self, want, timeout=6.0):
        """读到出现 want 类型为止，返回那条消息（或 None）。"""
        deadline = time.time() + timeout
        for m in self.inbox:
            if m.get("type") == want and not m.get("_used"):
                m["_used"] = True
                return m
        while time.time() < deadline:
            try:
                self.ws.sock.settimeout(max(0.2, deadline - time.time()))
                raw = self.ws.recv_text()
            except socket.timeout:
                break
            except Exception as e:
                print("    [ws] 异常:", e)
                break
            try:
                msg = json.loads(raw)
            except Exception:
                continue
            msg["_raw"] = raw
            self.inbox.append(msg)
            if msg.get("type") == want and not msg.get("_used"):
                msg["_used"] = True
                return msg
        return None

    def send(self, obj):
        self.ws.send_text(json.dumps(obj, ensure_ascii=False))


def main():
    print("\n=== 1. POST /api/arcade/ws-ticket")
    ticket = None
    try:
        st, body = http_post_json("/api/arcade/ws-ticket")
        j = json.loads(body) if body else {}
        ticket = j.get("ticket")
        check("ws-ticket 返回票据", st == 200 and isinstance(ticket, str) and len(ticket) > 8,
              "HTTP %d ticket=%s" % (st, (ticket[:10] + "\u2026") if ticket else "(空)"))
    except Exception as e:
        check("ws-ticket 返回票据", False, str(e))
        return finish()

    print("\n=== 2. GET /api/entry-status")
    try:
        st, body = http_get("/api/entry-status")
        j = json.loads(body) if body else {}
        check("entry-status = ok", st == 200 and j.get("status") == "ok",
              "HTTP %d body=%s" % (st, body[:60]))
    except Exception as e:
        check("entry-status = ok", False, str(e))

    print("\n=== 3. WS 握手 %s" % WS_PATH)
    protos = [SUBPROTO] + ([ticket] if ticket else [])
    try:
        ws = WS(HOST, PORT, WS_PATH, protos)
    except Exception as e:
        check("WS 握手 101", False, str(e))
        return finish()
    if SHOW_HEADERS:
        print("    --- 响应头 ---")
        for line in ws.raw_head.split("\r\n"):
            print("    " + line)
    check("WS 握手 101", ws.status == 101, "HTTP %d" % ws.status)
    selected = ws.headers.get("sec-websocket-protocol")
    check("服务端回选了子协议", bool(selected),
          ("回选=%s" % selected) if selected
          else "未回选（浏览器会直接断开，见 SubProtocolHandshakeService）")

    cli = Client(ws)

    print("\n=== 4. open_my_web_world")
    cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
    joined = cli.pump_until("world_joined", 6)
    if not joined:
        check("收到 world_joined", False, "超时")
        ws.close()
        return finish()
    world = joined.get("world") or {}
    mounted = world.get("mountedCartridges") or []
    session = joined.get("session")
    check("收到 world_joined", True,
          "worldId=%s 已挂卡带=%d" % (joined.get("worldId") or world.get("worldId") or "?", len(mounted)))
    check("world_joined 含 session", isinstance(session, dict),
          "键=%s" % (",".join(list(session.keys())[:6]) if isinstance(session, dict) else "无"))
    carts = [m.get("cartridgeId") for m in mounted]
    # ★ 游戏卡带**不在** world_joined 里，是客户端按需 mount 的
    #   （golden 实测：world_joined 只有 chat + manifold.web）。
    #   所以这里只断言桌面两个在，游戏卡带留给第 5 步验证。
    check("world_joined 含 chat 与 manifold.web",
          "chat" in carts and "manifold.web" in carts,
          "实际=[%s]" % ",".join(str(c) for c in carts))

    print("\n=== 5. mount_cartridge %s" % CART)
    cli.send({"type": "mount_cartridge", "cartridgeId": CART, "instanceId": "%s:1" % CART})
    cm = cli.pump_until("cartridge_mounted", 5)
    cma = cli.pump_until("cartridge_mounted_ack", 5)
    # ★ state 在 runtimes[0].state 里，不是顶层（第一次探针就栽在这，白报一个"空 state"）
    state = None
    if cm:
        rts = cm.get("runtimes") or []
        if rts:
            state = rts[0].get("state")
    check("收到 cartridge_mounted", bool(cm),
          ("runtimes=%d state 键=%s" % (len(cm.get("runtimes") or []),
                                        ",".join(state.keys()) if isinstance(state, dict) else "?"))
          if cm else "超时")
    check("收到 cartridge_mounted_ack", bool(cma), "" if cma else "超时")
    if isinstance(state, dict):
        # ★★ 断言必须**按卡带**，不能一套套所有卡带（2026-11-15 修）。
        #   之前一律断言 `state.game` 和 `state.settings.difficulty`，
        #   但 golden 实测：
        #     cakeduel   → game        + settings{difficulty,roundsToWin,seed}
        #     chess      → gameState   + settings{playerSide,difficulty,locale}
        #     pictionary → gameState   + settings{sessionDurationMs,inferenceMode,locale}
        #   ⇒ 对 chess/pictionary 报"缺 game / 缺 difficulty"是**探针的错**，
        #     不是代码的错。这种假失败比漏报更坏：会让人去改本来对的东西。
        spec = STATE_SPEC.get(CART, {"board": None, "settings": []})
        board_key = spec["board"]
        if board_key:
            check("state 有「未开局」的 %s 字段" % board_key, board_key in state,
                  "%s=null（未开局，正确）" % board_key if state.get(board_key) is None
                  else "%s=%s" % (board_key, type(state.get(board_key)).__name__))
        else:
            check("state 至少要有个 dict 形状", bool(state), "键=%s" % ",".join(state.keys()))

        settings = state.get("settings")
        if not isinstance(settings, dict):
            check("state.settings 是对象", False,
                  "缺失 → 前端读 settings.xxx 会抛 'Cannot read properties of undefined'")
        else:
            missing = [k for k in spec["settings"] if k not in settings]
            check("state.settings 必需键齐备", not missing,
                  ("缺=%s（前端无保护读取，缺了炸窗）" % missing) if missing
                  else "含 %s" % ",".join(sorted(settings.keys())))
    elif cm:
        check("mount 返回了 state", False, "runtimes[0].state 不存在")

    print("\n=== 6. dispatch startGame（点开始决斗就是它）")
    req_id = "probe-%d" % int(time.time() * 1000)
    # ★ 命令名是驼峰 startGame，不是 start_game（golden 实测；我第一版写成下划线，白报一个"被拒"）
    cli.send({
        "type": "dispatch",
        "worldId": joined.get("worldId") or world.get("worldId") or "main",
        "cartridgeId": CART,
        "requestId": req_id,
        "cmd": {"type": "startGame", "mode": "normal", "difficulty": "soldier"},
    })
    ack = cli.pump_until("dispatch_ack", 6)
    if not ack:
        check("收到 dispatch_ack", False, "超时（前端会重发 3 次后报 dispatch_ack_lost）")
    else:
        check("收到 dispatch_ack", True, "requestId 匹配=%s" % (ack.get("requestId") == req_id))
        # ★ 最关键：success 必须在顶层。嵌套 ack 会被前端 Zod 拒收（踩过）
        flat = "success" in ack
        check("dispatch_ack.success 在顶层（不是嵌在 ack 里）", flat,
              ("success=%s committed=%s" % (ack.get("success"), ack.get("committed"))) if flat
              else "实际键=[%s]" % ",".join(ack.keys()))
        check("requestId 原样回传", ack.get("requestId") == req_id, "收到=%s" % ack.get("requestId"))
        if not ack.get("success"):
            check("startGame 被接受", False,
                  "errorCode=%s error=%s" % (ack.get("errorCode"), str(ack.get("error"))[:120]))

    print("\n=== 6b. 是否有 runtime_transition（开局后局面要推进）")
    tr = cli.pump_until("runtime_transition", 6)
    if tr:
        patch_paths = [p.get("path") for p in ((tr.get("transition") or {}).get("patches") or [])]
        check("收到 runtime_transition", True,
              "version=%s patches=%s" % (tr.get("version"), patch_paths[:6]))
        game = None
        for p in ((tr.get("transition") or {}).get("patches") or []):
            if p.get("path") == "/game":
                game = p.get("value")
        if game:
            check("开局后 game 有 phase", bool(game.get("phase")),
                  "phase=%s attackerIndex=%s boutWinners=%s" %
                  (game.get("phase"), game.get("attackerIndex"), game.get("boutWinners")))
    else:
        check("收到 runtime_transition", False, "超时（前端会停在难度选择页，点开始没反应）")

    print("\n=== 7. ping")
    cli.send({"type": "ping", "t": int(time.time() * 1000)})
    pong = cli.pump_until("pong", 4)
    check("收到 pong", bool(pong), "" if pong else "超时")

    if PLAY:
        play_round(cli, joined)

    if BOOT:
        trigger_boot(cli, joined)

    print("\n=== 9. 本轮收到的消息类型")
    types = {}
    for m in cli.inbox:
        t = m.get("type", "?")
        types[t] = types.get(t, 0) + 1
    print("    " + json.dumps(types, ensure_ascii=False))

    ws.close()
    finish()


def trigger_boot(cli, joined):
    """发 client.emitFact boot.completed，验证剧情链真的接上了。

    这是"她说不说话"的判据：fact 进了 SessionRuntime 才会推进 ScriptTable，
    台词才会进 /nori-line 的队列。**只验证协议应答是不够的** ——
    dispatch 回了 200/committed 也可能是空操作（stateless 卡带就这样）。
    """
    print("\n=== 8b. 触发剧情（client.emitFact boot.completed）")
    world_id = joined.get("worldId") or "main"
    before = line_count()
    print("    发 fact 前 /nori-line 条数: %s" % before)
    cli.send({
        "type": "dispatch", "worldId": world_id, "cartridgeId": "manifold.web",
        "requestId": "boot-%d" % int(time.time() * 1000),
        "actor": "player",
        "cmd": {"type": "client.emitFact", "factId": "boot.completed"},
    })
    ack = cli.pump_until("dispatch_ack", 5)
    check("boot.completed 有回执", bool(ack),
          ("success=%s committed=%s" % (ack.get("success"), ack.get("committed"))) if ack else "超时")

    # 台词是异步产生的（要过 SessionLoop + 可能调人格服务），给它几秒
    got = []
    for _ in range(12):
        time.sleep(1.0)
        got = fetch_lines()
        if got:
            break
    check("/nori-line 出现了台词", bool(got),
          ("%d 条，首条=%r" % (len(got), str(got[0])[:80])) if got
          else "仍为空 ⇒ fact 没进剧情引擎，或 ScriptTable 没命中 beat")


def fetch_lines():
    try:
        st, body = http_get("/nori-line")
        j = json.loads(body) if body else {}
        return j.get("lines") or []
    except Exception:
        return []


def line_count():
    return len(fetch_lines())


def game_from(messages):
    """从 transition 的 patches 里重建 game（局面**只在 patches 里**，不能整块取）。"""
    g = None
    for m in messages:
        if m.get("type") != "runtime_transition":
            continue
        for p in ((m.get("transition") or {}).get("patches") or []):
            if p.get("path") == "/game":
                g = p.get("value")
    return g


def play_round(cli, joined):
    """把一局打完：玩家反复 claim/pass，她的回合由后端 agent 自动走。

    这一步才是真正的"接线"验收 —— 握手通了但打不了局，等于没用。
    """
    print("\n=== 8. 打完一整局（--play）")
    world_id = joined.get("worldId") or "main"
    g = game_from(cli.inbox)
    if not g:
        check("开局后有 game", False, "没读到 /game patch")
        return
    steps = 0
    committed = 0
    rejected = []
    waited = 0   # 轮到她时玩家发命令被拒 —— 这是正常的，不该算失败
    claimed_once = False
    while steps < 80:
        phase = g.get("phase")
        ended = g.get("gameEnded")
        if ended is not None:
            winner = (ended or {}).get("winner")
            check("打到了 gameEnded", True, "winner=%s（%s）" % (winner, "玩家赢" if winner == 0 else "她赢"))
            break
        steps += 1
        # 简单策略：能声明就先声明一次，之后尽量 pass；被拒就换 pass
        if not claimed_once and phase == "attack":
            action = {"type": "claim", "handIndices": [0], "claim": "soldier"}
        else:
            action = {"type": "pass"}
        req = "play-%d" % steps
        before = len(cli.inbox)
        cli.send({
            "type": "dispatch", "worldId": world_id, "cartridgeId": CART,
            "requestId": req, "actor": "player",
            "cmd": {"type": "play", "action": action},
        })
        ack = cli.pump_until("dispatch_ack", 5)
        if not ack:
            rejected.append("step%d 无 ack" % steps)
            break
        if ack.get("committed"):
            committed += 1
            if action["type"] == "claim":
                claimed_once = True
        else:
            err = str(ack.get("error"))
            if "Not the phasing player" in err:
                # 现在轮到她：她正在后端走一步（可能要等 LLM）。等她的 transition 再继续。
                waited += 1
                cli.pump_until("runtime_transition", 25)
                g = game_from(cli.inbox[before:]) or g
                continue
            rejected.append("step%d %s: %s" % (steps, action["type"], err[:40]))
            if action["type"] == "claim":
                claimed_once = True   # 别死磕，下一步换 pass
        # 收集这一步之后的新 transition
        cli.pump_until("__nothing__", 0.4)
        g = game_from(cli.inbox[before:]) or g
    else:
        check("打到了 gameEnded", False, "80 步内没结束（phase=%s）" % g.get("phase"))

    check("中途有提交成功", committed > 0, "committed=%d 步" % committed)
    check("她在自己回合接手（玩家被拒属正常）", waited <= 60, "%d 次让路" % waited)
    check("被拒次数不多（≤3）", len(rejected) <= 3,
          ("%d 次: %s" % (len(rejected), rejected[:3])) if rejected else "0 次")
    print("    最终 phase=%s boutWinners=%s" % (g.get("phase"), g.get("boutWinners")))


def finish():
    bad = [r for r in results if not r[1]]
    print("\n\u2550\u2550\u2550\u2550\u2550\u2550 \u7ed3\u8bba \u2550\u2550\u2550\u2550\u2550\u2550")
    if not bad:
        print("\u2713 %d 项全部通过" % len(results))
        sys.exit(0)
    print("\u2717 %d/%d 项失败：" % (len(bad), len(results)))
    for name, _, detail in bad:
        print("   - %s%s" % (name, (" : " + detail) if detail else ""))
    sys.exit(1)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("异常:", e)
        finish()
