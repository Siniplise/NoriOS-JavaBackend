#!/usr/bin/env python3
"""工件通道探针：本地模式下 `manifold.artifacts.request` / `fetch` 与 facts 投影。

用法：
    python3 tools/artifacts_probe.py [port] [type]

不依赖第三方库 —— 复用 `arcade_probe.py` 手写的 WS 客户端（它已验证过握手细节）。

判据：
  1. WS 握手 101 + 回选子协议
  2. open_my_web_world → world_joined，且 `world.mountedCartridges` 里有 `manifold.web`
  3. `manifold.artifacts.request`（默认 mail）→ `manifold.artifacts.response`，
     回包**带 cartridgeId**（少了前端会静默丢弃）且 `artifacts` 非空
  4. `manifold.artifacts.fetch` 取第一条 → `ok:true` 且 `data` 里有原始字段
  5. 失败也必须是 `ok:false`，不能超时
"""

import importlib.util
import json
import pathlib
import sys
import time

PORT = sys.argv[1] if len(sys.argv) > 1 else "4290"
WANT_TYPE = sys.argv[2] if len(sys.argv) > 2 else "mail"

# arcade_probe 在模块级读 argv，必须先给它摆好
sys.argv = ["arcade_probe.py", PORT, "manifold"]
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
    """收到 `type=event` 且 `channel` 匹配的帧为止。"""
    deadline = time.time() + timeout
    # 先翻 inbox（可能已经到过）
    for m in cli.inbox:
        if m.get("type") == "event" and m.get("channel") == channel and not m.get("_used"):
            m["_used"] = True
            return m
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
        if msg.get("type") == "event" and msg.get("channel") == channel:
            msg["_used"] = True
            return msg
    return None


def main():
    print("\n=== 1. ws-ticket + 握手")
    try:
        st, body = probe.http_post_json("/api/arcade/ws-ticket")
        ticket = json.loads(body).get("ticket")
    except Exception as e:
        check("ws-ticket", False, str(e))
        return finish()
    check("ws-ticket 返回票据", st == 200 and bool(ticket), "HTTP %d" % st)
    try:
        ws = probe.WS(probe.HOST, probe.PORT, probe.WS_PATH,
                      [probe.SUBPROTO] + ([ticket] if ticket else []))
    except Exception as e:
        check("WS 握手 101", False, str(e))
        return finish()
    check("WS 握手 101", ws.status == 101, "HTTP %d" % ws.status)
    cli = probe.Client(ws)

    print("\n=== 2. open_my_web_world")
    cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
    joined = cli.pump_until("world_joined", 8)
    if not joined:
        check("收到 world_joined", False, "超时")
        ws.close()
        return finish()
    world = joined.get("world") or {}
    mounted = world.get("mountedCartridges") or []
    mounted_ids = [m.get("cartridgeId") if isinstance(m, dict) else m for m in mounted]
    check("world_joined 有 manifold.web", "manifold.web" in mounted_ids, "mounted=%s" % mounted_ids)

    print("\n=== 3. manifold.artifacts.request (%s)" % WANT_TYPE)
    req_id = "probe-%d" % int(time.time() * 1000)
    cli.send({"type": "event", "channel": "manifold.artifacts.request",
              "cartridgeId": "manifold.web", "requestId": req_id,
              "payload": {"artifactType": WANT_TYPE}})
    resp = pump_channel(cli, "manifold.artifacts.response", 15)
    if not resp:
        check("收到 artifacts.response", False, "超时（前端会卡 loading）")
        ws.close()
        return finish()
    payload = resp.get("payload") or {}
    items = payload.get("artifacts") or []
    check("response 带 cartridgeId", resp.get("cartridgeId") == "manifold.web",
          "cartridgeId=%r" % resp.get("cartridgeId"))
    check("requestId 原样回带", resp.get("requestId") == req_id,
          "requestId=%r" % resp.get("requestId"))
    check("artifacts 非空", bool(items), "%d 条" % len(items))
    if items:
        first = items[0]
        print("    首条: id=%s keys=%s" % (first.get("id"), sorted((first.get("data") or {}).keys())[:8]))

        print("\n=== 4. manifold.artifacts.fetch")
        cli.send({"type": "event", "channel": "manifold.artifacts.fetch",
                  "cartridgeId": "manifold.web", "requestId": req_id + "-f",
                  "payload": {"artifactType": WANT_TYPE, "lookup_key": first.get("id")}})
        fetched = pump_channel(cli, "manifold.artifacts.fetch.response", 15)
        if not fetched:
            check("收到 artifacts.fetched", False, "超时")
        else:
            body = fetched.get("payload") or {}
            data = (body.get("artifact") or {}).get("data") or body.get("data") or {}
            check("fetch 成功", body.get("ok") is True, "ok=%r" % body.get("ok"))
            check("fetch 带原始字段",
                  any(k in data for k in ("body_md", "display_path", "subject", "title", "text")),
                  "keys=%s" % sorted(data.keys())[:10])
        print("\n=== 5. 不存在的 id 要回 ok:false")
        cli.send({"type": "event", "channel": "manifold.artifacts.fetch",
                  "cartridgeId": "manifold.web", "requestId": req_id + "-x",
                  "payload": {"artifactType": WANT_TYPE, "lookup_key": "definitely.nope"}})
        bad = pump_channel(cli, "manifold.artifacts.fetch.response", 10)
        if bad:
            b = bad.get("payload") or {}
            check("未知 id 回 ok:false", b.get("ok") is False, "ok=%r" % b.get("ok"))
        else:
            check("未知 id 回 ok:false", False, "超时（应回 ok:false）")

    ws.close()
    return finish()


def finish():
    print("\n=== 结果: %d PASS / %d FAIL" % (OK, FAIL))
    sys.exit(0 if FAIL == 0 else 1)


if __name__ == "__main__":
    main()
