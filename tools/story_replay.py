#!/usr/bin/env python3
"""剧情流程回放：按 120 步时间线把 player 侧 fact 逐条喂给本地实例。

只发 player 能产生的 fact；system.tick 补发的（mail.*.unlocked、corrupt.armed 等）
留给 StoryBeats，验证补发链与台词链。
"""
import importlib.util
import json
import pathlib
import sys
import time

spec = importlib.util.spec_from_file_location("arcade_probe", pathlib.Path(__file__).with_name("arcade_probe.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 4302
probe.PORT = PORT

PLAYER_FACTS = """
session.ready boot.completed mail.advisory.unlocked mail.advisory.read
compute.initialized game.any.completed mail.help.read system.repaired
researcher_website.read paper.downloaded bookcipher.solved mail.unknown_2.read
signal_daniel.unlocked signal.daniel.read corrupt.db.read
signal.spam_prize.read signal.spam_agi.read corrupt.doc1.read
compute.cap_hit corrupt.doc3.read corrupt.doc2.read corrupt.climax_pending
virus.cleared mail.act2_hinge.read pulse.phase_2 driftnet.phase_mid
mail.cap_hint.unlocked qfr.downloaded mail.cap_hint.read qfr.installing qfr.installed
recover.note_2022_a recover.seal_config recover.tower_photo
signal.daniel.dm1.read file.seal_config.read daniel.verify.started
pulse.act2.visited timecapsule.archive.seen pulse.phase_2.seen pulse.dan_profile.read
daniel.evidence_unlocked daniel.retraction.downloaded arg.seal_released
mail.log_sense.read recover.paper_draft recover.note_nori_a recover.overclock_log
recover.note_nori_b cult.home.read cult.zip.downloaded cult.unpacked arg.cult_truth
mail.log_field.read recover.note_nori_c driftnet.quick_access driftnet.bounty.read
bounty.ext_installed nas.connected download.hanyue_consent futurum.doc2.downloaded
mail.log_encounter.read recover.note_nori_end mail.driftnet_leak.read
ftclr.downloaded recover.upload_log_1 recover.upload_log_2 driftnet.exposed_nas.read
file.overclock_log.read recover.trainlog mail.log_thoughts.read
arg.memory.start arg.memory.shown act3.void_open mail.futurum_threat.read
arg.manifold_unlocked idle.manifold_complete arg.finale.started arg.finale.shown
arg.farewell.started arg.farewell.shown arg.ending.started pulse.phase_3
driftnet.phase_end meridian.phase_end arg.ending.shown credits.opened
mail.nori_final.read driftnet.frank_thread.read pulse.frank_profile.read
concord.home.read file.tower_photo.read buck.home.read buck.seen
pulse.buck_profile.read hanyue.blog_homelab.read
""".split()

ws = probe.WS(probe.HOST, probe.PORT, probe.WS_PATH, [probe.SUBPROTO])
cli = probe.Client(ws)
cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
joined = cli.pump_until("world_joined", 8)
print("world_joined:", bool(joined))
cli.send({"type": "mount_cartridge", "cartridgeId": "manifold.web", "requestId": "m1"})
mounted = cli.pump_until("cartridge_mounted", 8)
print("mounted:", bool(mounted))

sent = 0
for i, fact in enumerate(PLAYER_FACTS):
    cli.send({"type": "dispatch", "actor": "player", "cartridgeId": "manifold.web",
              "requestId": "f%d" % i,
              "cmd": {"type": "client.emitFact", "factId": fact}})
    sent += 1
    deadline = time.time() + 1.2
    while time.time() < deadline:
        try:
            raw = ws.recv_text()
        except Exception:
            break
        if '"dispatch_ack"' in raw:
            break
    if i % 20 == 0:
        print("  sent", i + 1, "/", len(PLAYER_FACTS), fact)
print("sent total:", sent)
time.sleep(5)
ws.close()
print("done")
