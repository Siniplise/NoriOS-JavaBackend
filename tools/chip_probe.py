#!/usr/bin/env python3
"""芯片通道探针：本地模式下 `manifold.chip.scan` / `manifold.chip.status` 的回包。

用法：
    python3 tools/chip_probe.py [port]

复用 `arcade_probe.py` 手写的 WS 客户端（握手细节已验证）。

判据：
  1. WS 握手 101 + 回选子协议
  2. `manifold.chip.scan` + `contentKey=nori:self` → `manifold.chip.scan.result`，
     `payload.kind=="readout"`、`payload.text` 非空、`requestId` 原样回带
  3. 不存在的 contentKey（`browser:page:https://nope.example/`）→ **一帧 chip.scan.result 都不回**
     （本地模式没有 4174 的官方读数可透传，不能编一句假 text）
  4. `manifold.chip.status` → `manifold.chip.status.result`，含
     `capacity/heat/coolEveryMs/serverNowMs`，且**没有** `nextCoolAtMs`（本地不扣充能，给了就是假倒计时）
"""

import importlib.util
import json
import pathlib
import sys
import time

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4300

# arcade_probe 在模块级读 argv，必须先摆好
sys.argv = ["arcade_probe.py", str(PORT), "manifold"]
_spec = importlib.util.spec_from_file_location(
    "arcade_probe", pathlib.Path(__file__).with_name("arcade_probe.py"))
probe = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(probe)

OK = 0
FAIL = 0


def check(name, ok, detail=""):
    global OK, FAIL
    if ok:
        OK += 1
        print("  [PASS] %s%s" % (name, ("  " + detail) if detail else ""))
    else:
        FAIL += 1
        print("  [FAIL] %s%s" % (name, ("  " + detail) if detail else ""))


def pump_channel(cli, channel, timeout=10.0):
    """收到 `type=event` 且 `channel` 匹配的帧为止（先翻 inbox）。"""
    for m in cli.inbox:
        if m.get("type") == "event" and m.get("channel") == channel and not m.get("_used"):
            m["_used"] = True
            return m
    deadline = time.time() + timeout
    while time.time() < deadline:
        cli.ws.sock.settimeout(max(0.2, deadline - time.time()))
        try:
            raw = cli.ws.recv_text()
        except Exception:
            break
        try:
            msg = json.loads(raw)
        except Exception:
            continue
        cli.inbox.append(msg)
        if msg.get("type") == "event" and msg.get("channel") == channel and not msg.get("_used"):
            msg["_used"] = True
            return msg
    return None


def drain(cli, seconds):
    """把接下来 N 秒内到的一切帧都收进 inbox（用于断言「一帧都不回」）。"""
    deadline = time.time() + seconds
    while time.time() < deadline:
        cli.ws.sock.settimeout(max(0.2, deadline - time.time()))
        try:
            raw = cli.ws.recv_text()
        except Exception:
            break
        try:
            msg = json.loads(raw)
        except Exception:
            continue
        cli.inbox.append(msg)


def main():
    print("\n=== 1. ws-ticket + 握手")
    st, body = probe.http_post_json("/api/arcade/ws-ticket")
    ticket = json.loads(body).get("ticket")
    check("ws-ticket 返回票据", st == 200 and bool(ticket), "HTTP %d" % st)

    try:
        ws = probe.WS(probe.HOST, PORT, probe.WS_PATH,
                      [probe.SUBPROTO] + ([ticket] if ticket else []))
    except Exception as e:
        check("WS 握手 101", False, str(e))
        return finish()
    check("WS 握手 101", ws.status == 101,
          "subprotocol=%r" % ws.headers.get("sec-websocket-protocol"))
    cli = probe.Client(ws)

    cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
    joined = cli.pump_until("world_joined", 8)
    check("收到 world_joined", bool(joined), "超时" if not joined else "")

    print("\n=== 2. chip.scan 命中（nori:self）")
    cli.send({"type": "event", "channel": "manifold.chip.scan",
              "cartridgeId": "manifold.web", "requestId": "r1",
              "payload": {"appId": "nori", "windowType": "desktop",
                          "contentKey": "nori:self"}})
    scan = pump_channel(cli, "manifold.chip.scan.result", 12)
    if not scan:
        check("收到 chip.scan.result", False, "超时（前端会走 chip.scan_failed）")
    else:
        p = scan.get("payload") or {}
        check("收到 chip.scan.result", True, "channel=%s" % scan.get("channel"))
        check("payload.kind == readout", p.get("kind") == "readout", "kind=%r" % p.get("kind"))
        text = p.get("text")
        check("payload.text 非空", isinstance(text, str) and len(text.strip()) > 0,
              "len=%s 首段=%r" % (len(text or ""), (text or "")[:60]))
        check("requestId 原样回带", scan.get("requestId") == "r1",
              "收到=%r" % scan.get("requestId"))
        check("cartridgeId == manifold.web", scan.get("cartridgeId") == "manifold.web",
              "收到=%r" % scan.get("cartridgeId"))

    print("\n=== 3. chip.scan 未命中（不存在 contentKey）")
    before = len(cli.inbox)
    cli.send({"type": "event", "channel": "manifold.chip.scan",
              "cartridgeId": "manifold.web", "requestId": "r-nope",
              "payload": {"appId": "browser", "windowType": "page",
                          "contentKey": "browser:page:https://nope.example/"}})
    drain(cli, 6.0)
    new_frames = cli.inbox[before:]
    scan_frames = [m for m in new_frames
                   if m.get("type") == "event"
                   and m.get("channel") in ("manifold.chip.scan.result",
                                            "manifold.chip.scan.failed")]
    check("未命中 contentKey 不回 scan 帧", not scan_frames,
          ("收到 %d 帧: %s" % (len(scan_frames),
                              [m.get("channel") for m in scan_frames])) if scan_frames
          else "0 帧（6s 内其它帧 %d 条，均非 chip.scan）" % len(new_frames))
    if new_frames:
        types = {}
        for m in new_frames:
            k = "%s/%s" % (m.get("type"), m.get("channel"))
            types[k] = types.get(k, 0) + 1
        print("    期间收到的帧: " + json.dumps(types, ensure_ascii=False))

    print("\n=== 4. chip.status")
    cli.send({"type": "event", "channel": "manifold.chip.status",
              "cartridgeId": "manifold.web", "requestId": "s1", "payload": {}})
    status = pump_channel(cli, "manifold.chip.status.result", 10)
    if not status:
        check("收到 chip.status.result", False, "超时")
    else:
        p = status.get("payload") or {}
        check("收到 chip.status.result", True, "requestId=%r" % status.get("requestId"))
        need = ["capacity", "heat", "coolEveryMs", "serverNowMs"]
        missing = [k for k in need if k not in p]
        check("四键齐备 capacity/heat/coolEveryMs/serverNowMs", not missing,
              ("缺=%s" % missing) if missing else "capacity=%s heat=%s coolEveryMs=%s" %
              (p.get("capacity"), p.get("heat"), p.get("coolEveryMs")))
        check("没有 nextCoolAtMs（本地不扣充能）", "nextCoolAtMs" not in p,
              "payload 键=%s" % sorted(p.keys()))

    ws.close()
    return finish()


def finish():
    print("\n=== 结果: %d PASS / %d FAIL" % (OK, FAIL))
    sys.exit(0 if FAIL == 0 else 1)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("异常:", e)
        finish()
