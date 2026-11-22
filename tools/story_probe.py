#!/usr/bin/env python3
"""剧情/台词链路实测探针（task-9）。

它做的事和 `arcade_probe.py` 不同：那个验协议与卡带，这个验**剧情**——

    fact 进 onFactInLoop  →  台词表命中  →  /nori-line 出屏

所以判据不是"dispatch 回了 ack"，而是「`/nori-line` 真的取到了该说的那句」。
`dispatch_ack.success=true` 只说明帧被收下了，台词引擎完全可能一条没命中。

## 覆盖的待测项（docs/WaitingTest.md §G）

- G1 coldopen：按官方顺序发 `session.ready` → `boot.completed`，等 `s1_desktop`
  （台词表里 1200ms 延迟，一句「欢迎回来，我等你好久了。」）。
- G2 一次性 beat：先靠 G1 的 `boot.completed` 把台词闸门重置（新一局），
  再发 `virus.cleared`，`s4_after_d2` 应该重说一遍。
- G3 after.sentinel：先发 `cult.unpacked`，`s7_cult` 应**挂着不动**（等 `arg.cult_truth`）；
  再发 `arg.cult_truth`，它才被放行。正反两面都验。
- G4 补发链：5 份 `dirt.*` 材料齐 ⇒ `StoryBeats` 补发 `arg.honeypot_access`
  ⇒ 台词表 `arg_honeypot_access` 立即上屏。这条同时证明"补发的 fact 也喂回了台词引擎"。
- G5 算力只升不降：**客户端造不出"回灌旧快照"这个下行帧**，probe 只能看
  `world_joined` 里的初始 `variables.idle.maxCompute`；真正的只升不降由单测覆盖
  （`SessionRuntimeStoryTest`），这里明确标 SKIP 并说明原因。

## 台词表可能没配置

`script.linesFile` 默认是仓库外的相对名（见 `config/nori-backend.json`）。
探针按 admin 生效配置 → 本地 config → 默认名的顺序找表；**找不到就大声报
「台词表未配置」**，并给出改法，不会拿"台词没出"去冤枉剧情引擎。

## 用法

    # 先起服务（端口别撞）：
    #   NORI_ARCADE_LOCAL=on NORI_ARCADE_AGENT=off NORI_PORT=4292 NORI_ADMIN_PORT=4293 \
    #   NORI_PERSONA_DIR=... ./gradlew --offline bootRun 2>&1 | tee /tmp/story-boot.log
    python3 tools/story_probe.py --port 4292 --admin-port 4293 \
        --log-file /tmp/story-boot.log

`--log-file` 可省略；有的话探针会从日志里抓 `story: 补发 fact=` / `script: 哨兵 … 放行`
这些行，作为补发链的正面证据（/nori-line 看不到的事实只能这样看）。

退出码：0 = 全部 PASS/SKIP；1 = 有 FAIL。
"""

import argparse
import base64
import json
import os
import socket
import struct
import sys
import time
import urllib.request
from pathlib import Path

WS_PATH = "/api/arcade/web/v1"
SUBPROTO = "arcade.v1"

#: 台词表找不到时，按这些位置再找一遍（相对 NoriOSNew 根，或绝对路径）。
SCRATCH_CANDIDATES = [
    "Cleaned_Space_Current/01_runtime/proxy/backend/nori_script_lines.json",
    "Cleaned_Space_Current/90_scratch/txt/nori_script_lines.json",
    "iso/backend/data/nori_script_lines.json",
    "iso/nori_script_lines.json",
]

#: 场景表。`expect_beat=None` 表示"这一步不该有台词上屏"。
SCENARIOS = [
    {
        "id": "G1-coldopen",
        "facts": ["session.ready", "boot.completed"],
        "expect_beat": "s1_desktop",
        "why": "冷开场：两枚 fact 按官方顺序到，s1_desktop 1200ms 后开口",
    },
    {
        "id": "G2-once-beat",
        "facts": ["virus.cleared"],
        "expect_beat": "s4_after_d2",
        "why": "一次性 beat：G1 的 boot.completed 已重置闸门，这里应重说（2000ms）",
    },
    {
        "id": "G3-sentinel-before",
        "facts": ["cult.unpacked"],
        "expect_beat": None,
        "why": "s7_cult 挂着等 arg.cult_truth —— 哨兵没到，这句不该出屏",
    },
    {
        "id": "G3-sentinel-after",
        "facts": ["arg.cult_truth"],
        "expect_beat": "s7_cult",
        "why": "哨兵到达 ⇒ 挂起的 s7_cult 被放行（delay 0，应立即上屏）",
    },
    {
        "id": "G4-honeypot",
        "facts": ["dirt.daniel", "dirt.hanyue_ssh", "dirt.futurum_aleph_obs",
                  "dirt.frank", "dirt.maggie"],
        "expect_beat": "arg_honeypot_access",
        "why": "DIRT5 齐 ⇒ StoryBeats 补发 arg.honeypot_access ⇒ 台词立即上屏",
    },
    {
        "id": "G4-mail-help",
        "facts": ["compute.initialized"],
        "expect_beat": None,
        "why": "补发 mail.help.unlocked：台词表里没有它，只在日志/事实层可证",
    },
    {
        "id": "G4-void-open",
        "facts": ["arg.memory.shown"],
        "expect_beat": "s10a_takeover",
        "why": "act3 开场（回忆过场结束）800ms 后上屏",
    },
]


class Report:
    """收集 PASS / FAIL / SKIP 并决定退出码。"""

    def __init__(self):
        self.rows = []

    def add(self, name, status, detail=""):
        self.rows.append((name, status, detail))
        mark = {"PASS": "\u2713", "FAIL": "\u2717", "SKIP": "\u2014"}[status]
        print("  %s %s%s" % (mark, name, (" \u2014 " + detail) if detail else ""))

    def counts(self):
        out = {"PASS": 0, "FAIL": 0, "SKIP": 0}
        for _, status, _ in self.rows:
            out[status] = out.get(status, 0) + 1
        return out

    def failed(self):
        return any(s == "FAIL" for _, s, _ in self.rows)


# ── HTTP（必须绕开系统代理：本机有代理时 127.0.0.1 也会被劫） ─────────────


def http_get(port, path, timeout=8):
    req = urllib.request.Request("http://127.0.0.1:%d%s" % (port, path))
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout) as r:
        return r.status, r.read().decode("utf-8", "replace")


def http_post_json(port, path, body=None, timeout=8):
    data = json.dumps(body).encode() if body is not None else b""
    req = urllib.request.Request(
        "http://127.0.0.1:%d%s" % (port, path),
        data=data,
        method="POST",
        headers={"Content-Type": "application/json", "Content-Length": str(len(data))},
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout) as r:
        return r.status, r.read().decode("utf-8", "replace")


def can_connect(port, timeout=1.5):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=timeout):
            return True
    except OSError:
        return False


# ── WebSocket（RFC 6455 手写；握手方式照抄 tools/arcade_probe.py） ────────


class WS:
    """只够用的客户端：文本帧 + 掩码 + ping/pong + 关闭。"""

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

        # 逐字节读响应头，避免吃掉紧跟其后的帧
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
        if opcode == 0x9:  # ping → 跳过，继续读下一帧
            return self.recv_text()
        return data.decode("utf-8", "replace")

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


class Client:
    def __init__(self, ws):
        self.ws = ws
        self.inbox = []

    def pump_until(self, want, timeout=6.0):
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
                return None
            except Exception as e:  # noqa: BLE001 - 探针要报告而不是崩
                print("    [ws] 读帧异常:", e)
                return None
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            msg["_raw"] = raw
            self.inbox.append(msg)
            if msg.get("type") == want and not msg.get("_used"):
                msg["_used"] = True
                return msg
        return None

    def collect(self, seconds):
        """把接下来 seconds 内的帧都收进 inbox（不阻塞式解析）。"""
        deadline = time.time() + seconds
        frames = []
        while time.time() < deadline:
            try:
                self.ws.sock.settimeout(max(0.1, deadline - time.time()))
                raw = self.ws.recv_text()
            except socket.timeout:
                break
            except Exception:  # noqa: BLE001
                break
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            msg["_raw"] = raw
            self.inbox.append(msg)
            frames.append(msg)
        return frames

    def send(self, obj):
        self.ws.send_text(json.dumps(obj, ensure_ascii=False))


# ── 台词表 / 状态 / 台词队列 ───────────────────────────────────────────


def _read_json(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def effective_config(args):
    """取生效配置。优先 admin 的 /api/admin/config（服务真的读到的那份）。

    注意：管理端点有时挂在**主端口**上（本地实测 4292 也能答 /api/admin/config，
    4293 没单独监听），所以两个端口都试，再回退到工作目录里的配置文件。
    """
    for port, label in ((args.admin_port, "admin 端口"), (args.port, "主端口")):
        if not can_connect(port):
            continue
        try:
            st, body = http_get(port, "/api/admin/config")
            if st == 200:
                return json.loads(body), "%s /api/admin/config" % label
        except Exception as e:  # noqa: BLE001
            print("    [config] %s 配置读取失败: %s" % (label, e))
    local = args.repo / "config" / "nori-backend.json"
    cfg = _read_json(local)
    if cfg is not None:
        return cfg, str(local)
    return None, None


def resolve_lines_file(args, cfg, cfg_src):
    """返回 (path or None, 说明, 已配置的原始值)。"""
    configured = None
    if cfg:
        configured = ((cfg.get("script") or {}).get("linesFile"))
    if args.lines_file:
        p = Path(args.lines_file).expanduser()
        if not p.is_absolute():
            p = (args.repo / p).resolve()
        return (p if p.is_file() else None), "--lines-file", str(p)
    if configured:
        p = Path(configured).expanduser()
        if not p.is_absolute():
            p = (args.repo / p).resolve()
        if p.is_file():
            return p, "script.linesFile（来源 %s）" % cfg_src, configured
    # 兜底：仓库外常见位置
    norios_new = args.repo.parent / "NoriOSNew"
    for rel in SCRATCH_CANDIDATES:
        p = norios_new / rel
        if p.is_file():
            return p, "兜底搜索", str(p)
    return None, "未找到", configured


def load_table(path):
    """读台词表 → (beats 列表, 错误)。支持根数组与 {beats:[…]}。"""
    data = _read_json(path)
    if data is None:
        return [], "解析失败或文件不可读"
    beats = data if isinstance(data, list) else data.get("beats")
    if not isinstance(beats, list):
        return [], "缺少 beats 数组"
    return beats, None


def beats_for(beats, fact):
    return [b for b in beats if fact in (b.get("when") or [])]


def read_script_state(db_path):
    """读 SQLite 里的台词状态（只读）。服务在跑也能读 WAL。返回 dict 或 None。"""
    if not db_path.is_file():
        return None
    try:
        import sqlite3  # 延迟导入：只在需要时用

        con = sqlite3.connect("file:%s?mode=ro" % db_path, uri=True, timeout=2)
        try:
            row = con.execute("select json from script_state where id=1").fetchone()
        finally:
            con.close()
        return json.loads(row[0]) if row else None
    except Exception:  # noqa: BLE001
        return None


def fetch_lines(port):
    try:
        st, body = http_get(port, "/nori-line")
        if st != 200:
            return []
        return (json.loads(body) or {}).get("lines") or []
    except Exception:  # noqa: BLE001
        return []


def drain_lines(port):
    """把队列里残留的台词取走（探针只关心自己触发的那几条）。"""
    got = fetch_lines(port)
    time.sleep(0.05)
    got += fetch_lines(port)
    return got


def poll_lines(port, seconds):
    """轮询 /nori-line 直到时限；返回收集到的全部台词（去重按 qid#qpart）。"""
    got = []
    seen = set()
    deadline = time.time() + seconds
    while time.time() < deadline:
        for line in fetch_lines(port):
            key = line.get("id") or (line.get("text"), line.get("qid"), line.get("qpart"))
            if key in seen:
                continue
            seen.add(key)
            got.append(line)
        time.sleep(0.2)
    return got


# ── 场景执行 ──────────────────────────────────────────────────────────


def delay_of(beats):
    """一张 beat 列表里最长的 delayMs（决定要等多久）。"""
    return max([int((b.get("after") or {}).get("delayMs") or 0) for b in beats] or [0])


def run_scenario(args, cli, sc, table, state, report):
    name = sc["id"]
    facts = sc["facts"]
    expect = sc["expect_beat"]
    expect_beats = [b for b in table if b.get("id") == expect] if expect else []
    print("\n--- %s" % name)
    print("    %s" % sc["why"])
    print("    facts: %s" % ", ".join(facts))

    # 预测：这一步哪些 fact 应该在本地台词表里命中（含 delay / sentinel）
    for fact in facts:
        hit = beats_for(table, fact)
        if hit:
            for b in hit:
                aft = b.get("after") or {}
                print("    预测 %-28s → beat=%-18s delay=%sms sentinel=%s" % (
                    fact, b.get("id"), aft.get("delayMs") or 0, aft.get("sentinel")))
        else:
            print("    预测 %-28s → （本地台词表无 beat，只推进事实/补发）" % fact)

    # 清掉上一场景的残留，避免把别人的台词算到自己头上
    stale = drain_lines(args.port)
    if stale:
        print("    清掉残留台词 %d 条（不属于本场景）" % len(stale))

    t0 = time.time()
    acks = []
    for fact in facts:
        world_id = cli.world_id or "main"
        req = "story-%s-%d" % (fact.replace(".", "-"), int(time.time() * 1000))
        cli.send({
            "type": "dispatch",
            "worldId": world_id,
            "cartridgeId": "manifold.web",
            "requestId": req,
            "actor": "player",
            "cmd": {"type": "client.emitFact", "factId": fact},
        })
        ack = cli.pump_until("dispatch_ack", 5)
        acks.append((fact, ack))
        ok = bool(ack) and ack.get("success") is not False
        print("    emitFact %-28s ack=%s" % (
            fact,
            ("success=%s committed=%s" % (ack.get("success"), ack.get("committed")))
            if ack else "超时"))
        if not ok and ack is None:
            report.add("%s/%s ack" % (name, fact), "FAIL", "emitFact 没有回执（帧没被收下）")
            return
        time.sleep(0.15)

    # 等台词：max(预测延迟, 场景下限) + 余量。s7_cult 的 delay 是 0，但它要等前面挂起的那条。
    wait_s = min(12.0, max(3.0, delay_of(expect_beats) / 1000.0 + 3.0))
    lines = poll_lines(args.port, wait_s)
    elapsed = time.time() - t0
    texts = [str(l.get("text", "")) for l in lines]

    if expect_beats:
        want_lines = set()
        for b in expect_beats:
            for x in (b.get("lines") or []):
                want_lines.add(x)
        hit = [t for t in texts if t in want_lines]
        if hit:
            report.add(name, "PASS",
                       "%s 上屏（%.1fs）：%r" % (expect, elapsed, hit[0][:40]))
        elif texts:
            report.add(name, "FAIL",
                       "出了台词但不是 %s 的句子：%r" % (expect, " / ".join(x[:30] for x in texts[:3])))
        else:
            # 一次性 beat：状态里有就说明"此前说过"，不算台词链路的错。
            # 但本场景自己发过 boot.completed 时不能这么解释——那会把闸门重置，
            # 该说的没说就是 FAIL，不能用旧状态掩盖。
            done = (state or {}).get("done") or {}
            if expect in done and "boot.completed" not in facts:
                report.add(name, "SKIP",
                           "%s 之前已经说过（state.done），本次不重复；"
                           "要实测请先让 boot.completed 重置闸门" % expect)
            else:
                hint = ""
                # 5 分钟内重跑探针时，boot.completed 会落在 runResetCooldownMs 窗口内，
                # 闸门**故意**不重开 —— 这不是剧情坏了，别去改台词表。
                if "boot.completed" in facts and args.log_file:
                    recent = grep_log(args.log_file, {"冷却": "开机事实在冷却窗口内"})
                    if recent.get("冷却"):
                        hint = "（日志：boot.completed 落在冷却窗口内，闸门没重开；" \
                               "等冷却过去或重启服务再跑）"
                report.add(name, "FAIL",
                           "等 %.1fs 仍无台词 ⇒ fact 没进台词引擎 / beat id 不匹配 / 台词表没读到%s"
                           % (wait_s, hint))
    else:
        # 这一步不该有台词。若出了，说明前置条件（哨兵/guard）没拦住。
        if texts:
            report.add(name, "FAIL",
                       "不该上屏却有台词：%r" % " / ".join(x[:30] for x in texts[:3]))
        else:
            report.add(name, "PASS", "%.1fs 内无台词（符合预期）" % elapsed)

    return lines


def grep_log(log_file, patterns, tail_bytes=400_000):
    """从服务日志里抓关键行（补发链只能这样看）。"""
    if not log_file or not Path(log_file).is_file():
        return {}
    try:
        size = Path(log_file).stat().st_size
        with open(log_file, "rb") as f:
            if size > tail_bytes:
                f.seek(size - tail_bytes)
            text = f.read().decode("utf-8", "replace")
    except OSError:
        return {}
    out = {}
    for key, needle in patterns.items():
        hits = [ln for ln in text.splitlines() if needle in ln]
        if hits:
            out[key] = hits[-5:]
    return out


# ── 主流程 ────────────────────────────────────────────────────────────


def main(argv):
    ap = argparse.ArgumentParser(description="剧情/台词链路实测探针（task-9）")
    ap.add_argument("--port", type=int, default=4292, help="游戏端口（默认 4292）")
    ap.add_argument("--admin-port", type=int, default=4293, help="管理端口（默认 4293）")
    ap.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent),
                    help="仓库根（默认脚本上一级）")
    ap.add_argument("--lines-file", default=None, help="显式指定台词表路径")
    ap.add_argument("--db", default=None,
                    help="台词状态 sqlite（默认 <repo>/data/nori-memory.db）")
    ap.add_argument("--log-file", default=None, help="bootRun 输出文件（可选）")
    ap.add_argument("--dry-run", action="store_true",
                    help="只做离线预检（台词表/状态/端口），不连 WS、不发 fact")
    args = ap.parse_args(argv)
    args.repo = Path(args.repo).resolve()
    args.db = Path(args.db) if args.db else args.repo / "data" / "nori-memory.db"

    report = Report()
    print("=== 0. 预检")

    cfg, cfg_src = effective_config(args)
    lines_file, how, configured = resolve_lines_file(args, cfg, cfg_src)
    if lines_file is None:
        print("    \u2717 台词表未配置：script.linesFile=%r（来源 %s）解析不到文件。"
              % (configured, cfg_src or "无"))
        print("      台词系统会以空表启动 ⇒ 她一句都不会说，但这**不是剧情引擎的错**。")
        print("      改法：把 config/nori-backend.json 的 script.linesFile 指向")
        print("            %s" % (args.repo.parent / "NoriOSNew" / SCRATCH_CANDIDATES[0]))
        print("      或给本探针 --lines-file <路径> 先做静态对照。")
        report.add("台词表已配置", "SKIP", "未找到文件，后续台词断言无意义")
        table = []
    else:
        table, err = load_table(lines_file)
        if err:
            print("    \u2717 台词表解析失败 %s: %s" % (lines_file, err))
            report.add("台词表可解析", "SKIP", err)
            table = []
        else:
            report.add("台词表 %s（%d beat，来源 %s）" % (lines_file, len(table), how), "PASS")

    state = read_script_state(args.db)
    if state:
        done = sorted((state.get("done") or {}).keys())
        print("    台词状态（%s）：已说 %d 个 beat%s" % (
            args.db, len(done), ("：" + ", ".join(done[:8]) + ("…" if len(done) > 8 else ""))
            if done else ""))
    else:
        print("    台词状态：读不到（%s）—— 不影响实测，只是没法解释「这句之前说过没」" % args.db)

    # G5 的实测边界：客户端造不出"回灌旧快照"的下行帧
    report.add("G5 只升不降（probe）", "SKIP",
               "客户端无法构造回灌帧；由单测 app.SessionStoryTest 覆盖")

    if args.dry_run:
        print("\n（--dry-run：预检到此为止）")
        return finish(report)

    print("\n=== 1. 握手与进世界")
    if not can_connect(args.port):
        print("    \u2717 端口 %d 连不上 —— 先把服务起起来：" % args.port)
        print("      NORI_ARCADE_LOCAL=on NORI_ARCADE_AGENT=off NORI_PORT=%d NORI_ADMIN_PORT=%d \\"
              % (args.port, args.admin_port))
        print("      NORI_PERSONA_DIR=<persona 目录> ./gradlew --offline bootRun")
        report.add("端口 %d 可连" % args.port, "FAIL", "服务没起")
        return finish(report)
    report.add("端口 %d 可连" % args.port, "PASS")
    ticket = None
    try:
        st, body = http_post_json(args.port, "/api/arcade/ws-ticket")
        j = json.loads(body) if body else {}
        ticket = j.get("ticket")
        report.add("ws-ticket", "PASS" if (st == 200 and ticket) else "FAIL",
                   "HTTP %d ticket=%s" % (st, (ticket[:8] + "…") if ticket else "(空)"))
    except Exception as e:  # noqa: BLE001
        report.add("ws-ticket", "FAIL", str(e))
    try:
        st, body = http_get(args.port, "/api/entry-status")
        ok = st == 200 and (json.loads(body or "{}").get("status") == "ok")
        report.add("entry-status", "PASS" if ok else "FAIL", "HTTP %d" % st)
    except Exception as e:  # noqa: BLE001
        report.add("entry-status", "FAIL", str(e))

    protos = [SUBPROTO] + ([ticket] if ticket else [])
    try:
        ws = WS("127.0.0.1", args.port, WS_PATH, protos)
    except Exception as e:  # noqa: BLE001
        report.add("WS 握手", "FAIL", str(e))
        return finish(report)
    report.add("WS 握手 101", "PASS" if ws.status == 101 else "FAIL", "HTTP %d" % ws.status)

    cli = Client(ws)
    cli.world_id = None
    cli.send({"type": "open_my_web_world", "locale": "zh-CN"})
    joined = cli.pump_until("world_joined", 8)
    if not joined:
        report.add("world_joined", "FAIL", "超时")
        ws.close()
        return finish(report)
    world = joined.get("world") or {}
    cli.world_id = joined.get("worldId") or world.get("worldId") or "main"
    vars_ = world.get("variables") or {}
    idle = vars_.get("idle") if isinstance(vars_.get("idle"), dict) else {}
    mc = (idle or {}).get("maxCompute")
    print("    worldId=%s，初始 variables.idle.maxCompute=%s" % (
        cli.world_id,
        mc if mc is not None else "（world_joined 未带；它出现在世界状态帧里）"))
    report.add("world_joined", "PASS", "worldId=%s" % cli.world_id)

    # 台词表与状态是静态对照，场景跑完后再看日志证据
    print("\n=== 2. 场景")
    for sc in SCENARIOS:
        run_scenario(args, cli, sc, table, state, report)

    print("\n=== 3. 日志证据（补发链的事实侧）")
    if args.log_file:
        hits = grep_log(args.log_file, {
            "补发": "story: 补发 fact=",
            "哨兵": "script: 哨兵",
            "开机重置": "script: 开机",
            "台词命中": "script: fact=",
        })
        if not hits:
            report.add("日志证据", "SKIP", "日志里没有剧情关键字（服务没开 story.beats？）")
        for key, lines in hits.items():
            print("    [%s]" % key)
            for ln in lines:
                print("      " + ln.strip()[:160])
            report.add("日志: %s" % key, "PASS", "%d 行" % len(lines))
    else:
        report.add("日志证据", "SKIP", "未给 --log-file；补发链只能看 /nori-line 的间接结果")

    ws.close()
    return finish(report)


def finish(report):
    c = report.counts()
    print("\n=== 汇总: PASS %d / FAIL %d / SKIP %d" % (c["PASS"], c["FAIL"], c["SKIP"]))
    if report.failed():
        print("    有 FAIL ⇒ 见上面逐条证据")
        return 1
    print("    没有 FAIL")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
