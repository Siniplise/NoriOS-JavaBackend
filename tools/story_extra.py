#!/usr/bin/env python3
"""补测：手势 / 触摸 / DIRT5 蜜罐链 / gestures_complete → log_thoughts。"""
import importlib.util
import json
import pathlib
import sys
import time

spec = importlib.util.spec_from_file_location("arcade_probe", pathlib.Path(__file__).with_name("arcade_probe.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)
probe.PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4302

ws = probe.WS(probe.HOST, probe.PORT, probe.WS_PATH, [probe.SUBPROTO])
cli = probe.Client(ws)
cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
cli.pump_until("world_joined", 8)

facts = """gesture.chess gesture.pictionary gesture.codenames gesture.cakeduel
touch.head touch.tail arg.gestures_complete
dirt.daniel dirt.hanyue_ssh dirt.futurum_aleph_obs dirt.frank dirt.maggie
""".split()
for i, fact in enumerate(facts):
    cli.send({"type": "dispatch", "actor": "player", "cartridgeId": "manifold.web",
              "requestId": "x%d" % i,
              "cmd": {"type": "client.emitFact", "factId": fact}})
    deadline = time.time() + 1.2
    while time.time() < deadline:
        try:
            raw = ws.recv_text()
        except Exception:
            break
        if '"dispatch_ack"' in raw:
            break
    print("sent", fact)
time.sleep(3)
print("waiting 35s for delayed beats (log_encounter 3s / driftnet_leak 30s)...")
time.sleep(35)
ws.close()
print("done")
