import { j as U } from "./index-CyHAbkO5.js";
import { u as Y, r as d } from "./i18n-DtIC1LRi.js";
import { x as G, a as V } from "./xterm-HnSM_fe4.js";
import {
  aB as J,
  aC as Z,
  p as R,
  z as Q,
  aD as X,
  E as x,
  aE as ee,
  aF as j,
  I as te,
} from "./NormalApp-Cn6agT0F.js";
import { n as re } from "./downloads-xYYIzO4D.js";
import { r as z, b as ne } from "./tree-BwnCy3ce.js";
import "./download-BfBW5oEI.js";
async function se(e) {
  return J(await Z(e, { artifactType: "file" }));
}
const E = { cursor: { row: 0, col: 0 }, end: { row: 0, col: 0 } };
function ie(e) {
  if (e.length === 0) return "";
  let t = e[0];
  for (const r of e) {
    let n = 0;
    for (; n < t.length && n < r.length && t[n] === r[n];) n += 1;
    if (((t = t.slice(0, n)), !t)) break;
  }
  return t;
}
function oe(e) {
  return e < 32 || e === 127
    ? 0
    : (e >= 4352 && e <= 4447) ||
        e === 9001 ||
        e === 9002 ||
        (e >= 11904 && e <= 42191 && e !== 12351) ||
        (e >= 44032 && e <= 55203) ||
        (e >= 63744 && e <= 64255) ||
        (e >= 65040 && e <= 65049) ||
        (e >= 65072 && e <= 65135) ||
        (e >= 65280 && e <= 65376) ||
        (e >= 65504 && e <= 65510) ||
        (e >= 127744 && e <= 129791) ||
        (e >= 131072 && e <= 262141)
      ? 2
      : 1;
}
function stripAnsi(e) {
  return e.replace(/\x1B\[[0-9;?]*[ -/]*[@-~]/g, "");
}
function O(e, t, r) {
  const n = { row: t.row, col: t.col };
  for (const s of stripAnsi(e)) {
    if (
      s ===
      `
`
    ) {
      ((n.row += 1), (n.col = 0));
      continue;
    }
    const o = oe(s.codePointAt(0) ?? 0);
    ((n.col += o), n.col > r && ((n.row += 1), (n.col = o)));
  }
  return (r > 0 && n.col === r && ((n.col = 0), (n.row += 1)), n);
}
class ae {
  term;
  disposable;
  prompt = "";
  promptSize = { row: 0, col: 0 };
  chars = [];
  cursor = 0;
  layout = E;
  history = [];
  histIndex = 0;
  draft = "";
  active = null;
  completer = null;
  completing = !1;
  constructor(t) {
    ((this.term = t), (this.disposable = t.onData(this.onData)));
  }
  setCompleter(t) {
    this.completer = t;
  }
  dispose() {
    (this.disposable.dispose(), (this.active = null));
  }
  read(t) {
    return (
      (this.prompt = t),
      (this.promptSize = O(t, { row: 0, col: 0 }, this.cols())),
      (this.chars = []),
      (this.cursor = 0),
      (this.histIndex = this.history.length),
      (this.draft = ""),
      (this.layout = E),
      this.render(),
      new Promise((r) => {
        this.active = { resolve: r };
      })
    );
  }
  print(t) {
    this.term.write(
      t.replaceAll(
        /\r?\n/g,
        `\r
`,
      ),
    );
  }
  println(t) {
    this.term.write(`${t.replaceAll(
      /\r?\n/g,
      `\r
`,
    )}\r
`);
  }
  paste(t) {
    if (!this.active) return;
    const r = L(t);
    r && (this.insert(r), this.render());
  }
  interrupt() {
    this.active &&
      (this.term.write(
        this.cursorToEnd() +
          `^C\r
`,
      ),
      (this.chars = []),
      (this.cursor = 0),
      (this.histIndex = this.history.length),
      (this.draft = ""),
      (this.layout = E),
      this.render());
  }
  cols() {
    return this.term.cols > 0 ? this.term.cols : 80;
  }
  onData = (t) => {
    if (!this.active) return;
    switch (t) {
      case "\r":
      case `
`:
        this.submit();
        return;
      case "":
      case "\b":
        this.backspace();
        return;
      case "\x1B[D":
      case "\x1BOD":
        this.moveBy(-1);
        return;
      case "\x1B[C":
      case "\x1BOC":
        this.moveBy(1);
        return;
      case "\x1B[A":
      case "\x1BOA":
        this.historyPrev();
        return;
      case "\x1B[B":
      case "\x1BOB":
        this.historyNext();
        return;
      case "\x1B[H":
      case "\x1BOH":
      case "\x1B[1~":
      case "":
        this.moveTo(0);
        return;
      case "\x1B[F":
      case "\x1BOF":
      case "\x1B[4~":
      case "":
        this.moveTo(this.chars.length);
        return;
      case "\x1B[3~":
      case "":
        this.deleteForward();
        return;
      case "":
        this.interrupt();
        return;
      case "":
        this.killToStart();
        return;
      case "\v":
        this.killToEnd();
        return;
      case "":
        this.deleteWord();
        return;
      case "\f":
        this.clearScreen();
        return;
      case "	":
        this.complete();
        return;
    }
    const r = L(t);
    r &&
      (R("webapps-terminal-keystroke", { pitch: 0.92 + Math.random() * 0.16 }),
      this.insert(r),
      this.render());
  };
  async complete() {
    if (!(!this.completer || !this.active || this.completing)) {
      this.completing = !0;
      try {
        const t = this.chars.join(""),
          r = this.cursor,
          n = await this.completer(t, r);
        if (
          !this.active ||
          !n ||
          n.options.length === 0 ||
          this.chars.join("") !== t ||
          this.cursor !== r
        )
          return;
        const s = this.chars.slice(n.start, n.end).join("");
        if (n.options.length === 1) {
          (this.replaceSpan(n.start, n.end, n.options[0].value), this.render());
          return;
        }
        const o = ie(n.options.map((i) => i.value));
        if (o.length > s.length) {
          (this.replaceSpan(n.start, n.end, o), this.render());
          return;
        }
        this.listCandidates(n.options.map((i) => i.display));
      } finally {
        this.completing = !1;
      }
    }
  }
  replaceSpan(t, r, n) {
    const s = [...n];
    (this.chars.splice(t, r - t, ...s), (this.cursor = t + s.length));
  }
  listCandidates(t) {
    (this.term.write(`${this.cursorToEnd()}\r
${t.join("  ")}\r
`),
      (this.layout = E),
      this.render());
  }
  insert(t) {
    const r = [...t];
    (this.chars.splice(this.cursor, 0, ...r), (this.cursor += r.length));
  }
  backspace() {
    this.cursor !== 0 && (this.chars.splice(this.cursor - 1, 1), (this.cursor -= 1), this.render());
  }
  deleteForward() {
    this.cursor >= this.chars.length || (this.chars.splice(this.cursor, 1), this.render());
  }
  moveBy(t) {
    this.moveTo(this.cursor + t);
  }
  moveTo(t) {
    const r = Math.max(0, Math.min(this.chars.length, t));
    r !== this.cursor && ((this.cursor = r), this.render());
  }
  killToStart() {
    this.cursor !== 0 && (this.chars.splice(0, this.cursor), (this.cursor = 0), this.render());
  }
  killToEnd() {
    this.cursor >= this.chars.length || (this.chars.splice(this.cursor), this.render());
  }
  deleteWord() {
    if (this.cursor === 0) return;
    let t = this.cursor;
    for (; t > 0 && this.chars[t - 1] === " ";) t -= 1;
    for (; t > 0 && this.chars[t - 1] !== " ";) t -= 1;
    (this.chars.splice(t, this.cursor - t), (this.cursor = t), this.render());
  }
  clearScreen() {
    (this.term.write("\x1B[H\x1B[2J"), (this.layout = E), this.render());
  }
  setLine(t) {
    ((this.chars = [...t]), (this.cursor = this.chars.length), this.render());
  }
  historyPrev() {
    this.histIndex !== 0 &&
      (this.histIndex === this.history.length && (this.draft = this.chars.join("")),
      (this.histIndex -= 1),
      this.setLine(this.history[this.histIndex] ?? ""));
  }
  historyNext() {
    this.histIndex >= this.history.length ||
      ((this.histIndex += 1),
      this.setLine(
        this.histIndex === this.history.length ? this.draft : (this.history[this.histIndex] ?? ""),
      ));
  }
  submit() {
    const t = this.chars.join("");
    (this.term.write(
      this.cursorToEnd() +
        `\r
`,
    ),
      t.trim() && this.history.at(-1) !== t && this.history.push(t),
      (this.histIndex = this.history.length),
      (this.draft = ""));
    const r = this.active?.resolve;
    ((this.active = null), r?.(t));
  }
  render() {
    const t = this.cols(),
      r = this.chars.join(""),
      n = O(this.chars.slice(0, this.cursor).join(""), this.promptSize, t),
      s =
        this.cursor === this.chars.length
          ? { ...n }
          : O(this.chars.slice(this.cursor).join(""), n, t),
      o = { cursor: n, end: s };
    let i = this.clearOldRows(this.layout);
    ((i += this.prompt + r),
      o.end.col === 0 &&
        o.end.row > 0 &&
        r.at(-1) !==
          `
` &&
        (i += `
`));
    const a = o.end.row - o.cursor.row;
    (a > 0 && (i += `\x1B[${a}A`),
      (i += o.cursor.col > 0 ? `\r\x1B[${o.cursor.col}C` : "\r"),
      this.term.write(i),
      (this.layout = o));
  }
  clearOldRows(t) {
    let r = "";
    const n = Math.max(t.end.row - t.cursor.row, 0);
    n > 0 && (r += `\x1B[${n}B`);
    for (let s = 0; s < t.end.row; s += 1) r += "\r\x1B[0K\x1B[A";
    return ((r += "\r\x1B[0K"), r);
  }
  cursorToEnd() {
    let t = "";
    const r = this.layout.end.row - this.layout.cursor.row;
    return (
      r > 0 && (t += `\x1B[${r}B`),
      (t += le(this.layout.end.col)),
      (this.layout.cursor = { ...this.layout.end }),
      t
    );
  }
}
function le(e) {
  return e > 0 ? `\r\x1B[${e}C` : "\r";
}
const ce = 27;
function L(e) {
  let t = "",
    r = 0;
  for (; r < e.length;) {
    const n = e.charCodeAt(r);
    if (n === ce) {
      if (((r += 1), e[r] === "[")) {
        for (r += 1; r < e.length && /[0-9;]/.test(e[r]);) r += 1;
        r += 1;
      } else r += e[r] === "O" ? 2 : 1;
      continue;
    }
    if (n === 10 || n === 13) {
      for (t += " ", r += 1; r < e.length && (e.charCodeAt(r) === 10 || e.charCodeAt(r) === 13);)
        r += 1;
      continue;
    }
    if (n < 32 || n === 127) {
      r += 1;
      continue;
    }
    ((t += e[r]), (r += 1));
  }
  return t;
}
async function F(e, t, r) {
  const n = await e(t, r);
  if (!n.ok) throw new Error(n.error || "command failed");
  return n.result ?? { ok: !1 };
}
function _(e) {
  return {
    async list(t) {
      const r = await F(e, "nas.list", { path: t });
      return r.ok ? { ok: !0, entries: r.entries ?? [] } : { ok: !1, error: r.error };
    },
    async readText(t) {
      const r = await F(e, "nas.read", { path: t });
      return r.ok ? { ok: !0, text: r.text ?? "" } : { ok: !1, error: r.error };
    },
  };
}
function he(e, t) {
  return F(e, "nas.connect", { host: t });
}
function de(e, t) {
  return F(e, "nas.download", { path: t });
}
function W(e) {
  return e.replace(/^\/+/, "");
}
function N(e, t) {
  const r = W(t).split("/").filter(Boolean);
  if (r.length === 0) return null;
  const n = r.at(-1);
  return z(e, r.slice(0, -1).join("/"))?.files.find((o) => o.name === n) ?? null;
}
function M(e) {
  async function t() {
    return ne(await e(), []);
  }
  return {
    async list(r) {
      const n = z(await t(), W(r));
      if (!n) return { ok: !1, error: "没有那个文件或目录" };
      const s = [...n.folders.values()].map((i) => ({ name: i.name, kind: "dir" })),
        o = n.files.map((i) => ({ name: i.name, kind: "file" }));
      return { ok: !0, entries: [...s, ...o] };
    },
    async readText(r) {
      const n = N(await t(), r);
      return n
        ? n.kind !== "text"
          ? { ok: !1, error: "二进制文件，请用 open 打开" }
          : { ok: !0, text: n.content }
        : { ok: !1, error: "没有那个文件或目录" };
    },
    async resolveFile(r) {
      return N(await t(), r);
    },
  };
}
async function ue(e, t, r) {
  const n = [...e];
  let s = t;
  for (; s > 0 && n[s - 1] !== " ";) s -= 1;
  const o = n.slice(s, t).join(""),
    i = n.slice(0, s).join("").trim();
  if (i === "") {
    const h = r.commands
      .filter((f) => f.startsWith(o))
      .map((f) => ({ value: `${f} `, display: f }));
    return h.length > 0 ? { start: s, end: t, options: h } : null;
  }
  const a = i.split(/\s+/)[0];
  if (r.argComplete) {
    const extra = await r.argComplete(a, i.split(/\s+/).slice(1).concat(o), o);
    if (extra && extra.length > 0) {
      const seen = new Set();
      const opts = extra
        .filter((h) => h.startsWith(o) && !seen.has(h) && (seen.add(h), true))
        .map((h) => ({
          value: h.endsWith("/") || h.endsWith(" ") ? h : `${h} `,
          display: h,
        }));
      if (opts.length > 0) return { start: s, end: t, options: opts };
    }
  }
  if (!r.pathCommands.has(a)) return null;
  const c = o.lastIndexOf("/"),
    b = c >= 0 ? o.slice(0, c + 1) : "",
    S = c >= 0 ? o.slice(c + 1) : o,
    C = await r.listDir(r.resolveDir(b));
  if (!C) return null;
  let k = C.entries.filter((h) => h.name.startsWith(S));
  r.dirOnlyCommands.has(a) && (k = k.filter((h) => h.kind === "dir"));
  const u = k.map((h) => ({
    value: b + h.name + (h.kind === "dir" ? "/" : " "),
    display: h.name + (h.kind === "dir" ? "/" : ""),
  }));
  return u.length > 0 ? { start: s, end: t, options: u } : null;
}
const fe = {
  background: "#1e1e1e",
  foreground: "#d4d4d4",
  cursor: "#aeafad",
  selectionBackground: "#264f78",
  black: "#000000",
  red: "#cd3131",
  green: "#0dbc79",
  yellow: "#e5e510",
  blue: "#2472c8",
  magenta: "#bc3fbc",
  cyan: "#11a8cd",
  white: "#e5e5e5",
  brightBlack: "#666666",
  brightRed: "#f14c4c",
  brightGreen: "#23d18b",
  brightYellow: "#f5f543",
  brightBlue: "#3b8eea",
  brightMagenta: "#d670d6",
  brightCyan: "#29b8db",
  brightWhite: "#e5e5e5",
};
function B(e, t) {
  const n = (t.startsWith("/") ? "/" : e).split("/").filter(Boolean);
  for (const s of t.split("/"))
    if (!(s === "" || s === ".")) {
      if (s === "..") {
        n.pop();
        continue;
      }
      n.push(s);
    }
  return "/" + n.join("/");
}
const T = (e) => (t, r) => te(e, t, r),
  D = (e) => () => se(e),
  H = [
    "help",
    "clear",
    "ls",
    "cd",
    "cat",
    "ssh",
    "whoami",
    "hostname",
    "pwd",
    "id",
    "uname",
    "date",
    "uptime",
    "free",
    "df",
    "ps",
    "echo",
    "systemctl",
    "journalctl",
    "pacman",
    "fastfetch",
    "ping",
    "ip",
    "lsblk",
    "lscpu",
    "history",
    "env",
    "which",
    "man",
    "sudo",
    "su",
    "reboot",
    "shutdown",
    "poweroff",
    "logout",
  ],
  me = [...H, "open", "exit"],
  pe = [...H, "download", "exit"],
  we = new Set(["ls", "cd", "cat", "open", "download"]),
  ge = new Set(["cd"]);
function $(e, t, r) {
  const n = e.session;
  return n
    ? {
        fs: _(T(t)),
        cwd: n.cwd,
        commitCwd: (s) => {
          n.cwd = s;
        },
      }
    : e.getSynced()
      ? {
          fs: M(D(t)),
          cwd: e.localCwd,
          commitCwd: (s) => {
            e.localCwd = s;
          },
        }
      : (l(e, `${r}: ${e.t("terminal.filesLocked")}`), null);
}
function ye(e) {
  const t = e.session,
    r = t ? t.cwd : e.localCwd;
  const listDir = async (n) => {
    const s = e.getBinding();
    if (!s || (!t && !e.getSynced())) return null;
    const o = t ? _(T(s)) : M(D(s));
    try {
      const i = await o.list(n);
      return i.ok ? { entries: i.entries } : null;
    } catch {
      return null;
    }
  };
  return {
    commands: t ? pe : me,
    pathCommands: we,
    dirOnlyCommands: ge,
    resolveDir: (n) => B(r, n || "."),
    listDir,
    argComplete: (cmd, args, cur) =>
      argComplete(e, cmd, args, cur, {
        commands: t ? pe : me,
        cwd: r,
        resolveDir: (n) => B(r, n || "."),
        listDir,
      }),
  };
}
function be(e) {
  return (t, r) => ue(t, r, ye(e));
}
function l(e, t) {
  (R("webapps-terminal-error"), e.editor.println(t));
}
function p(e, t, r) {
  return `  ${t.padEnd(17)} - ${e.t(r)}`;
}
function ve(e) {
  const { editor: t } = e;
  t.println(e.t("terminal.help.title"));
  t.println(p(e, "help", "terminal.help.help"));
  t.println(p(e, "clear", "terminal.help.clear"));
  t.println(p(e, "ls [path]", "terminal.help.ls"));
  t.println(p(e, "cd <path>", "terminal.help.cd"));
  t.println(p(e, "cat <path>", "terminal.help.cat"));
  t.println(p(e, "ssh [user@]host", "terminal.help.ssh"));
  t.println(p(e, "ssh -i key.pem user@host", "使用私钥连接（Linux 语法）"));
  if (e.session) {
    t.println(p(e, "download <path>", "terminal.help.download"));
    t.println(p(e, "exit", "terminal.help.exit"));
  } else {
    t.println(p(e, "open <path>", "terminal.help.open"));
  }
  t.println("");
  t.println("Arch Linux 常用命令（视觉模拟，无实际系统副作用）:");
  const extra = [
    ["systemctl", "systemd 服务管理: status|start|stop|restart|enable|disable|list-units"],
    ["journalctl", "systemd 日志: -u <unit> -n <lines> -f"],
    ["pacman", "Arch 包管理: -Syu | -S <pkg> | -Q | -Qs <term> | -Si <pkg> | -R <pkg>"],
    ["whoami / hostname / pwd / id", "当前身份与目录"],
    ["uname / date / uptime", "系统与时间信息"],
    ["free / df / ps / lsblk / lscpu", "资源、磁盘与进程概览"],
    ["ip [a|r] / ping <host>", "网络信息"],
    ["sudo <cmd> / su", "提权（视觉模拟，提示符变金色）"],
    ["fastfetch", "Arch 系统信息与 logo"],
    ["history / env / which / man <cmd>", "Shell 实用命令"],
  ];
  for (const [cmd, desc] of extra) t.println(`  ${cmd.padEnd(34)} - ${desc}`);
}
function parseSshArgs(args) {
  let user = null,
    host = null;
  for (let i = 0; i < args.length; i += 1) {
    const a = args[i];
    if (a === "-i" || a === "-p" || a === "-l" || a === "-o" || a === "-F") {
      const v = args[i + 1];
      if (v === undefined) break;
      if (a === "-l") user = v;
      i += 1;
      continue;
    }
    if (a.startsWith("-")) continue;
    host = a;
  }
  if (host && host.includes("@")) {
    const parts = host.split("@");
    user = parts.shift();
    host = parts.join("@");
  }
  return { user: user || "root", host: host || "" };
}
async function ke(e, t) {
  const { editor: r } = e,
    { user: o, host: i } = parseSshArgs(t);
  if (!i) {
    l(e, e.t("terminal.ssh.usage"));
    return;
  }
  const a = e.getBinding();
  if (!a) {
    l(e, e.t("terminal.notReady", { cmd: "ssh" }));
    return;
  }
  r.println(e.t("terminal.ssh.connecting", { host: i }));
  try {
    const c = await he(T(a), i);
    if (!c.ok) {
      l(
        e,
        e.t("terminal.ssh.refused", {
          host: i,
          reason: c.error || e.t("terminal.reason.connectionRefused"),
        }),
      );
      return;
    }
    if ((R("webapps-terminal-ssh-connect"), (e.session = { user: o, host: i, cwd: "/" }), c.motd))
      for (const b of c.motd.split(`
`))
        r.println(b);
  } catch (c) {
    l(
      e,
      e.t("terminal.ssh.failed", {
        reason: c instanceof Error ? c.message : e.t("terminal.reason.connectionFailed"),
      }),
    );
  }
}
function hash32(s) {
  let h = 2166136261;
  for (let i = 0; i < s.length; i += 1) {
    h ^= s.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}
function humanSize(v) {
  if (v < 1024) return `${v}B`;
  if (v < 1024 * 1024) return `${Math.round(v / 1024)}k`;
  return `${(v / (1024 * 1024)).toFixed(1)}M`;
}
function colorPerms(p) {
  let out = "";
  for (const ch of p) {
    if (ch === "d") out += "\x1B[1;34md\x1B[0m";
    else if (ch === "r") out += "\x1B[32mr\x1B[0m";
    else if (ch === "w") out += "\x1B[33mw\x1B[0m";
    else if (ch === "x") out += "\x1B[32mx\x1B[0m";
    else out += "\x1B[90m-\x1B[0m";
  }
  return out;
}
function lsDate(h) {
  const now = new Date();
  const daysAgo = h % 30;
  const dd = new Date(now.getTime() - daysAgo * 86400000);
  const day = String(dd.getDate()).padStart(2, "0");
  const month = `${dd.getMonth() + 1}月`;
  const hh = String(8 + (h % 14)).padStart(2, "0");
  const mm = String((h >> 5) % 60).padStart(2, "0");
  return `${day} ${month} ${hh}:${mm}`;
}
function lsLine(entry, owner) {
  const h = hash32(entry.name);
  const isDir = entry.kind === "dir";
  let perms, size, nameCol;
  if (isDir) {
    perms = "drwxr-xr-x";
    size = "-";
    nameCol = "\x1B[1;34m";
  } else {
    const exe = /\.(sh|run|bin|AppImage)$/i.test(entry.name) || h % 9 === 0;
    perms = exe ? "-rwxr-xr-x" : "-rw-r--r--";
    size = humanSize(512 + (h % (2 * 1024 * 1024)));
    nameCol = exe ? "\x1B[1;32m" : "";
  }
  const name = isDir ? `${entry.name}/` : entry.name;
  return `${colorPerms(perms)} ${size.padStart(5)} \x1B[1;33m${owner}\x1B[0m \x1B[34m${lsDate(h)}\x1B[0m ${nameCol}${name}\x1B[0m`;
}
async function Be(e, t) {
  const { editor: r } = e,
    n = e.getBinding();
  if (!n) {
    l(e, e.t("terminal.notReady", { cmd: "ls" }));
    return;
  }
  const s = $(e, n, "ls");
  if (!s) return;
  const pathArg = t.find((a) => !a.startsWith("-"));
  const o = B(s.cwd, pathArg ?? ".");
  try {
    const i = await s.fs.list(o);
    if (!i.ok) {
      l(
        e,
        e.t("terminal.ls.cannotAccess", {
          path: o,
          reason: i.error || e.t("terminal.reason.noSuchFile"),
        }),
      );
      return;
    }
    if (i.entries.length === 0) return;
    const owner = e.elevated ? "root" : e.session?.user || (e.identity || cachedIdentity).user;
    const sorted = [...i.entries].sort((a, b) =>
      a.kind === b.kind ? a.name.localeCompare(b.name) : a.kind === "dir" ? -1 : 1,
    );
    for (const a of sorted) r.println(lsLine(a, owner));
  } catch (i) {
    l(
      e,
      e.t("terminal.ls.cannotAccess", {
        path: o,
        reason: i instanceof Error ? i.message : e.t("terminal.reason.failed"),
      }),
    );
  }
}
async function Ce(e, t) {
  const r = e.getBinding();
  if (!r) {
    l(e, e.t("terminal.notReady", { cmd: "cd" }));
    return;
  }
  const n = $(e, r, "cd");
  if (!n) return;
  const s = t[0] ?? "/",
    o = B(n.cwd, s);
  try {
    const i = await n.fs.list(o);
    if (!i.ok) {
      l(
        e,
        e.t("terminal.cd.error", {
          target: s,
          reason: i.error || e.t("terminal.reason.noSuchFile"),
        }),
      );
      return;
    }
    n.commitCwd(o);
  } catch (i) {
    l(
      e,
      e.t("terminal.cd.error", {
        target: s,
        reason: i instanceof Error ? i.message : e.t("terminal.reason.failed"),
      }),
    );
  }
}
async function Ee(e, t) {
  const { editor: r } = e,
    n = t[0];
  if (!n) {
    l(e, e.t("terminal.cat.usage"));
    return;
  }
  const virt = virtualFile(e, n);
  if (virt !== null) {
    for (const c of virt.split("\n")) r.println(c);
    return;
  }
  const s = e.getBinding();
  if (!s) {
    l(e, e.t("terminal.notReady", { cmd: "cat" }));
    return;
  }
  const o = $(e, s, "cat");
  if (!o) return;
  const i = B(o.cwd, n);
  try {
    const a = await o.fs.readText(i);
    if (!a.ok) {
      l(
        e,
        e.t("terminal.cat.error", {
          path: i,
          reason: a.error || e.t("terminal.reason.noSuchFile"),
        }),
      );
      return;
    }
    for (const c of a.text.split(`
`))
      r.println(c);
  } catch (a) {
    l(
      e,
      e.t("terminal.cat.error", {
        path: i,
        reason: a instanceof Error ? a.message : e.t("terminal.reason.failed"),
      }),
    );
  }
}
async function Se(e, t) {
  const { editor: r } = e,
    n = t[0];
  if (!n) {
    l(e, e.t("terminal.open.usage"));
    return;
  }
  if (e.session) {
    l(e, e.t("terminal.open.remoteOnly"));
    return;
  }
  if (!e.getSynced()) {
    l(e, `open: ${e.t("terminal.filesLocked")}`);
    return;
  }
  const s = e.getBinding();
  if (!s) {
    l(e, e.t("terminal.notReady", { cmd: "open" }));
    return;
  }
  const o = M(D(s)),
    i = B(e.localCwd, n);
  try {
    const a = await o.resolveFile(i);
    if (!a) {
      l(e, e.t("terminal.open.noSuchFile", { path: i }));
      return;
    }
    (e.launchPreview(a.id), r.println(e.t("terminal.open.opening", { name: a.name })));
  } catch {
    l(e, e.t("terminal.open.noSuchFile", { path: i }));
  }
}
async function Ae(e, t) {
  const { editor: r, session: n } = e;
  if (!n) {
    l(e, e.t("terminal.download.notConnected"));
    return;
  }
  const s = t[0];
  if (!s) {
    l(e, e.t("terminal.download.usage"));
    return;
  }
  const o = e.getBinding();
  if (!o) {
    l(e, e.t("terminal.notReady", { cmd: "download" }));
    return;
  }
  const i = B(n.cwd, s);
  r.println(e.t("terminal.download.downloading", { path: i }));
  try {
    const a = await de(T(o), i);
    if (!a.ok) {
      l(
        e,
        e.t("terminal.download.error", {
          path: i,
          reason: a.error || e.t("terminal.reason.cannotDownload"),
        }),
      );
      return;
    }
    (r.println(e.t("terminal.download.done", { filename: a.filename })),
      re(a.downloadFact, a.already));
  } catch (a) {
    l(
      e,
      e.t("terminal.download.error", {
        path: i,
        reason: a instanceof Error ? a.message : e.t("terminal.reason.failed"),
      }),
    );
  }
}
const ANSI = {
  reset: "\x1B[0m",
  green: "\x1B[1;32m",
  blue: "\x1B[1;34m",
  cyan: "\x1B[36m",
  gold: "\x1B[1;33m",
};
const IDENTITY_FALLBACK = { user: "nori", hostname: "norios" };
let cachedIdentity = { ...IDENTITY_FALLBACK };
const TOY = {
  kernel: "norios-1.2.0-lts",
  memGi: 256,
  diskTiB: 68,
  cpu: "BMD Ryzon 90 850X4D",
  cores: 256,
  threads: 512,
  gpu: "NVIDIY H9000 500GB PCIe",
};
async function refreshIdentity(e) {
  try {
    const res = await fetch("/api/terminal/config", { cache: "no-store" });
    if (!res.ok) return cachedIdentity;
    const data = await res.json();
    if (data && data.ok && data.user && data.hostname) {
      cachedIdentity = { user: String(data.user), hostname: String(data.hostname) };
      if (e) e.identity = cachedIdentity;
    }
  } catch {}
  return cachedIdentity;
}
function promptOf(e) {
  const ident = e.identity || cachedIdentity;
  const host = e.session ? e.session.host : ident.hostname;
  const cwd = e.session ? e.session.cwd : e.localCwd;
  if (e.elevated) {
    const u = e.elevatedUser || "root";
    return `${ANSI.gold}${u}@${host}${ANSI.reset}${ANSI.gold}:${cwd}# ${ANSI.reset}`;
  }
  const user = e.session ? e.session.user : ident.user;
  return `${ANSI.green}${user}${ANSI.reset}@${ANSI.blue}${host}${ANSI.reset}:${ANSI.cyan}${cwd}${ANSI.reset} > `;
}
function virtualFile(e, p) {
  const ident = e.identity || cachedIdentity;
  const n = p.startsWith("/") ? p : `/${p}`;
  if (n === "/etc/hostname") return ident.hostname;
  if (n === "/etc/os-release")
    return [
      'NAME="NoriOS"',
      'PRETTY_NAME="NoriOS 1.2 LTS"',
      "ID=norios",
      "ID_LIKE=arch",
      "BUILD_ID=rolling",
      'VERSION_ID="1.2"',
      'HOME_URL="https://norios.local/"',
      'BUG_REPORT_URL="https://norios.local/bugs"',
    ].join("\n");
  if (n === "/proc/version")
    return `norios-kernel version ${TOY.kernel} (nori@buildhost) (gcc (GCC) 14.2.1 20240910) #1 SMP PREEMPT_DYNAMIC Sat Dec 20 09:12:44 CST 2026`;
  if (n === "/proc/meminfo")
    return `MemTotal:       ${TOY.memGi * 1024 * 1024} kB\nMemFree:        155189248 kB\nMemAvailable:   182452224 kB\nSwapTotal:      8388608 kB\nSwapFree:       8388608 kB`;
  if (n === "/etc/passwd")
    return `root:x:0:0:root:/root:/usr/bin/fish\n${ident.user}:x:1000:1000:${ident.user}:/home/${ident.user}:/usr/bin/fish`;
  return null;
}
const SERVICE_STATE = {
  sshd: "active",
  NetworkManager: "active",
  "nori-persona": "active",
  "nori-tts": "active",
  "nori-backend": "active",
  nginx: "active",
  "systemd-journald": "active",
  "systemd-logind": "active",
  "systemd-udevd": "active",
  bluetooth: "active",
  pipewire: "active",
  wireplumber: "active",
  cronie: "inactive",
  docker: "inactive",
  cups: "inactive",
};
const SERVICE_DESC = {
  sshd: "OpenSSH Daemon",
  NetworkManager: "Network Manager",
  "nori-persona": "Nori Persona Service",
  "nori-tts": "Nori TTS Gateway",
  "nori-backend": "Nori Backend Service",
  nginx: "A high performance web server",
  "systemd-journald": "Journal Service",
  "systemd-logind": "User Login Management",
  "systemd-udevd": "Rule-based Device Node and Kernel Event Manager",
  bluetooth: "Bluetooth service",
  pipewire: "PipeWire Multimedia Service",
  wireplumber: "PipeWire Session Manager",
  cronie: "Periodic Command Scheduler",
  docker: "Docker Application Container Engine",
  cups: "CUPS Scheduler",
};
const PACKAGES_INSTALLED = [
  "nori-persona",
  "nori-tts",
  "nori-backend",
  "openssh",
  "nginx",
  "git",
  "neovim",
  "ripgrep",
  "fish",
  "starship",
  "fastfetch",
  "btop",
  "tmux",
  "nodejs",
  "gradle",
  "jdk-openjdk",
  "python",
  "docker",
  "cronie",
  "networkmanager",
];
const PACKAGES_AVAIL = [...PACKAGES_INSTALLED, "firefox", "code", "obsidian", "mpv", "ffmpeg", "rustup", "go", "kitty"];
const SSH_HOSTS = ["nas.hanyue.tech", "198.51.100.74"];
function svcBase(name) {
  return name.replace(/\.service$/, "");
}
function svcDesc(name) {
  return SERVICE_DESC[svcBase(name)] || "Nori System Service";
}
function optValue(args, flag) {
  const idx = args.indexOf(flag);
  return idx >= 0 && idx + 1 < args.length ? args[idx + 1] : null;
}
function runSystemctl(e, args) {
  const r = e.editor;
  const positional = args.filter((a) => !a.startsWith("-"));
  const sub = positional[0] || "list-units";
  const unit = positional[1];
  const name = unit ? svcBase(unit) : null;
  if (sub === "list-units" || sub === "list-unit-files") {
    r.println("  UNIT                       LOAD   ACTIVE   SUB     DESCRIPTION");
    for (const [n, st] of Object.entries(SERVICE_STATE)) {
      const unitName = `${n}.service`.padEnd(26);
      r.println(`● ${unitName} loaded ${st === "active" ? "active  " : "inactive"} ${st === "active" ? "running" : "dead   "} ${svcDesc(n)}`);
    }
    r.println(`
${Object.keys(SERVICE_STATE).length} loaded units listed.`);
    return;
  }
  if (sub === "daemon-reload") {
    r.println("Reloading system manager configuration...");
    return;
  }
  if (sub === "is-active" || sub === "is-enabled") {
    r.println(svcBase(name || "") in SERVICE_STATE ? (sub === "is-active" ? SERVICE_STATE[svcBase(name)] : "enabled") : "inactive");
    return;
  }
  if (!name || !(name in SERVICE_STATE)) {
    r.println(`Unit ${name ? `${name}.service` : ""} could not be found.`);
    return;
  }
  switch (sub) {
    case "status": {
      const st = SERVICE_STATE[name];
      r.println(`● ${name}.service - ${svcDesc(name)}`);
      r.println(`     Loaded: loaded (/usr/lib/systemd/system/${name}.service; enabled; preset: enabled)`);
      r.println(`     Active: ${st === "active" ? "active (running) since Sat 2026-12-20 09:12:44 CST; 6 days ago" : "inactive (dead)"}`);
      r.println(`   Main PID: ${1200 + (hash32(name) % 8000)} (${name})`);
      if (st === "active") {
        r.println("      Tasks: 14 (limit: 49152)");
        r.println("     Memory: 48.2M");
        r.println("        CPU: 1min 2.311s");
        r.println(`     CGroup: /system.slice/${name}.service`);
      }
      break;
    }
    case "start":
    case "stop":
    case "restart":
    case "reload": {
      r.println("==== AUTHENTICATING FOR org.freedesktop.systemd1.manage-units ====");
      r.println(`Authentication is required to ${sub} '${name}.service'.`);
      r.println("==== AUTHENTICATION COMPLETE ====");
      if (sub === "stop") SERVICE_STATE[name] = "inactive";
      else SERVICE_STATE[name] = "active";
      r.println(`${svcDesc(name)}: ${sub === "stop" ? "stopped" : "started"}.`);
      break;
    }
    case "enable": {
      r.println(`Created symlink '/etc/systemd/system/multi-user.target.wants/${name}.service' → '/usr/lib/systemd/system/${name}.service'.`);
      break;
    }
    case "disable": {
      r.println(`Removed '/etc/systemd/system/multi-user.target.wants/${name}.service'.`);
      break;
    }
    case "cat": {
      r.println(`# /usr/lib/systemd/system/${name}.service`);
      r.println("[Unit]");
      r.println(`Description=${svcDesc(name)}`);
      r.println("After=network.target");
      r.println("[Service]");
      r.println(`ExecStart=/usr/bin/${name}`);
      r.println("Restart=on-failure");
      r.println("[Install]");
      r.println("WantedBy=multi-user.target");
      break;
    }
    default:
      r.println(`Unknown operation ${sub}.`);
  }
}
function runJournalctl(e, args) {
  const r = e.editor;
  const unit = optValue(args, "-u");
  const nArg = optValue(args, "-n");
  const unitBase = unit ? svcBase(unit) : null;
  if (unitBase && !(unitBase in SERVICE_STATE)) {
    r.println("-- No entries --");
    return;
  }
  let count = nArg ? Math.max(1, parseInt(nArg, 10) || 10) : 8;
  count = Math.min(count, 200);
  if (args.includes("-f")) r.println("-- Logs begin at Sat 2026-12-20 09:12:44 CST. Press Ctrl+C to exit --");
  const ident = e.identity || cachedIdentity;
  const tag = unitBase ? `${unitBase}[${1000 + (hash32(unitBase) % 9000)}]` : "systemd";
  const msgs = [
    "Started NoriOS System Boot.",
    "Reached target Multi-User System.",
    "Listening on OpenSSH Daemon.",
    "Started Nori Persona Service.",
    "nori-backend: 已加载世界包，监听 4183 端口。",
    "nori-tts: TTS 网关就绪。",
    "systemd: 定时清理任务完成，释放 1.2 GiB。",
    "NetworkManager: 已连接 wlan0（192.168.1.42/24）。",
    "session: 用户会话已建立。",
    "background: 索引维护任务已结束。",
  ];
  for (let i = 0; i < count; i += 1) {
    const ts = `12月 27 ${String(1 + (i % 23)).padStart(2, "0")}:${String((i * 7) % 60).padStart(2, "0")}:${String((i * 13) % 60).padStart(2, "0")}`;
    r.println(`${ts} ${ident.hostname} ${tag}: ${msgs[i % msgs.length]}`);
  }
  if (args.includes("-f")) r.println("^C");
}
function runPacman(e, args) {
  const r = e.editor;
  const flag = args.find((a) => a.startsWith("-")) || "";
  const target = args.filter((a) => !a.startsWith("-"))[0];
  if (flag.startsWith("-Syu") || flag.startsWith("-Syyu")) {
    r.println(":: Synchronizing package databases...");
    r.println(" core is up to date");
    r.println(" extra is up to date");
    r.println(":: Starting full system upgrade...");
    r.println(" there is nothing to do");
    return;
  }
  if (flag.startsWith("-Ss")) {
    const term = target || "";
    const hits = PACKAGES_AVAIL.filter((p) => p.includes(term));
    for (const p of hits.slice(0, 6)) {
      r.println(`extra/${p} 1.2.0-1 [installed]`);
      r.println(`    ${p} — NoriOS 软件包`);
    }
    if (hits.length === 0) r.println("error: no targets found");
    return;
  }
  if (flag.startsWith("-Si")) {
    if (!target) {
      r.println("error: no targets specified (use -h for help)");
      return;
    }
    r.println(`Repository      : extra`);
    r.println(`Name            : ${target}`);
    r.println(`Version         : 1.2.0-1`);
    r.println(`Description     : ${target} — NoriOS 软件包`);
    r.println(`Architecture    : x86_64`);
    r.println(`Download Size   : 4.82 MiB`);
    r.println(`Installed Size  : 18.42 MiB`);
    return;
  }
  if (flag.startsWith("-S")) {
    if (!target) {
      r.println("error: no targets specified (use -h for help)");
      return;
    }
    r.println("resolving dependencies...");
    r.println("looking for conflicting packages...");
    r.println("");
    r.println("Packages (1) " + target + "-1.2.0-1");
    r.println("");
    r.println("Total Download Size:   4.82 MiB");
    r.println("Total Installed Size:  18.42 MiB");
    r.println("");
    r.println(":: Proceed with installation? [Y/n] y");
    r.println(":: Retrieving packages...");
    r.println(`${target}-1.2.0-1-x86_64 downloading...`);
    r.println("checking keys in keyring...");
    r.println("checking package integrity...");
    r.println("loading package files...");
    r.println("checking for file conflicts...");
    r.println("installing " + target + "...");
    if (!PACKAGES_INSTALLED.includes(target)) PACKAGES_INSTALLED.push(target);
    return;
  }
  if (flag.startsWith("-Q")) {
    if (flag === "-Qs" || flag === "-Q") {
      const list = flag === "-Qs" && target ? PACKAGES_INSTALLED.filter((p) => p.includes(target)) : PACKAGES_INSTALLED;
      for (const p of list) r.println(`${p} 1.2.0-1`);
      return;
    }
    if (target) r.println(`${target} 1.2.0-1`);
    return;
  }
  if (flag.startsWith("-R")) {
    if (!target) {
      r.println("error: no targets specified (use -h for help)");
      return;
    }
    const idx = PACKAGES_INSTALLED.indexOf(target);
    if (idx >= 0) PACKAGES_INSTALLED.splice(idx, 1);
    r.println("checking dependencies...");
    r.println("");
    r.println("Packages (1) " + target + "-1.2.0-1");
    r.println("");
    r.println("Total Removed Size:  18.42 MiB");
    r.println("");
    r.println(":: Do you want to remove these packages? [Y/n] y");
    r.println(":: Processing package changes...");
    r.println("removing " + target + "...");
    return;
  }
  r.println("usage: pacman <operation> [...operation targets...]");
  r.println("operations:");
  r.println("    pacman {-S --sync} [options] [package(s)]");
  r.println("    pacman {-Q --query} [options] [package(s)]");
  r.println("    pacman {-R --remove} [options] [package(s)]");
  r.println("use 'pacman -h' for more information");
}
async function toyCommand(e, cmd, args) {
  const r = e.editor;
  const ident = e.identity || cachedIdentity;
  const host = e.session ? e.session.host : ident.hostname;
  const user = e.elevated ? e.elevatedUser || "root" : e.session ? e.session.user : ident.user;
  const cwd = e.session ? e.session.cwd : e.localCwd;
  switch (cmd) {
    case "whoami":
      r.println(user);
      return true;
    case "hostname":
      r.println(host);
      return true;
    case "pwd":
      r.println(cwd);
      return true;
    case "id":
      r.println(`uid=1000(${user}) gid=1000(${user}) groups=1000(${user}),998(wheel)`);
      return true;
    case "uname": {
      const flag = args.find((a) => a.startsWith("-")) || "";
      if (flag.includes("a"))
        r.println(`norios ${host} ${TOY.kernel} #1 SMP PREEMPT_DYNAMIC Sat Dec 20 09:12:44 CST 2026 x86_64 GNU/norios`);
      else if (flag.includes("r")) r.println(TOY.kernel);
      else if (flag.includes("m")) r.println("x86_64");
      else if (flag.includes("n")) r.println(host);
      else if (flag.includes("s")) r.println("norios");
      else if (flag.includes("o")) r.println("GNU/norios");
      else if (flag.includes("v")) r.println("#1 SMP PREEMPT_DYNAMIC Sat Dec 20 09:12:44 CST 2026");
      else r.println("norios");
      return true;
    }
    case "date": {
      const now = new Date();
      const wd = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"][now.getDay()];
      const mo = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][now.getMonth()];
      r.println(`${wd} ${mo} ${String(now.getDate()).padStart(2, "0")} ${now.toTimeString().slice(0, 8)} CST ${now.getFullYear()}`);
      return true;
    }
    case "uptime":
      r.println(`${new Date().toTimeString().slice(0, 8)} up 12 days, 4:31, 1 user, load average: 0.42, 0.38, 0.35`);
      return true;
    case "free":
      r.println("               total        used        free      shared  buff/cache   available");
      r.println(`Mem:          ${TOY.memGi}Gi        62Gi       148Gi       1.2Gi        45Gi       174Gi`);
      r.println("Swap:             8Gi          0B         8Gi");
      return true;
    case "df":
      r.println("Filesystem      Size  Used Avail Use% Mounted on");
      r.println(`/dev/nvme0n1p2  ${TOY.diskTiB}T   21T   46T  32% /`);
      r.println("/dev/nvme0n1p1  512M  320M  192M  63% /boot");
      return true;
    case "ps": {
      r.println("USER       PID %CPU %MEM    VSZ   RSS TTY      STAT START   TIME COMMAND");
      const rows = [
        ["root", 1, "0.0", "systemd"],
        ["root", 412, "0.1", "/usr/lib/systemd/systemd-journald"],
        ["root", 588, "0.0", "/usr/bin/sshd -D"],
        ["root", 1024, "0.0", "nginx: master process /usr/bin/nginx"],
        [ident.user, 2310, "0.4", "/usr/bin/fish"],
        [ident.user, 2352, "1.2", "/usr/bin/norios-plasmashell"],
        ["nori", 2488, "2.1", "java -jar nori-backend.jar"],
        ["nori", 2521, "0.3", "nori-tts --provider bailian"],
      ];
      for (const [u, p, c, command] of rows)
        r.println(`${u.padEnd(10)} ${String(p).padStart(5)}  ${c}  0.2 2484312 102400 ?        Ssl  09:12   0:0${p % 9} ${command}`);
      return true;
    }
    case "echo":
      r.println(args.join(" "));
      return true;
    case "systemctl":
      runSystemctl(e, args);
      return true;
    case "journalctl":
      runJournalctl(e, args);
      return true;
    case "pacman":
      runPacman(e, args);
      return true;
    case "ip": {
      const sub = args[0] || "addr";
      if (sub.startsWith("r"))
        r.println("default via 192.168.1.1 dev wlan0 proto dhcp src 192.168.1.42 metric 600\n192.168.1.0/24 dev wlan0 proto kernel scope link src 192.168.1.42 metric 600");
      else if (sub.startsWith("l"))
        r.println("1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc noqueue state UNKNOWN group default qlen 1000\n2: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc noqueue state UP group default qlen 1000");
      else
        r.println(
          [
            "1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc noqueue state UNKNOWN group default qlen 1000",
            "    link/loopback 00:00:00:00:00:00 brd 00:00:00:00:00:00",
            "    inet 127.0.0.1/8 scope host lo",
            "2: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc noqueue state UP group default qlen 1000",
            "    link/ether 3c:52:82:1a:9f:04 brd ff:ff:ff:ff:ff:ff",
            "    inet 192.168.1.42/24 brd 192.168.1.255 scope global dynamic noprefixroute wlan0",
          ].join("\n"),
        );
      return true;
    }
    case "ping": {
      const target = args.find((a) => !a.startsWith("-"));
      if (!target) {
        l(e, "usage: ping [-c count] destination");
        return true;
      }
      r.println(`PING ${target} (198.51.100.74) 56(84) bytes of data.`);
      for (let i = 1; i <= 3; i += 1) r.println(`64 bytes from ${target} (198.51.100.74): icmp_seq=${i} ttl=57 time=${(12.4 + i * 0.7).toFixed(1)} ms`);
      r.println(`--- ${target} ping statistics ---`);
      r.println("3 packets transmitted, 3 received, 0% packet loss, time 2003ms");
      r.println("rtt min/avg/max/mdev = 12.4/13.1/14.0/0.6 ms");
      return true;
    }
    case "lsblk":
      r.println(
        [
          "NAME        MAJ:MIN RM   SIZE RO TYPE MOUNTPOINTS",
          "nvme0n1     259:0    0  68.0T  0 disk",
          "├─nvme0n1p1 259:1    0   512M  0 part /boot",
          "└─nvme0n1p2 259:2    0  68.0T  0 part /",
        ].join("\n"),
      );
      return true;
    case "lscpu":
      r.println(
        [
          "Architecture:             x86_64",
          "  CPU op-mode(s):         32-bit, 64-bit",
          "  Byte Order:             Little Endian",
          `CPU(s):                   ${TOY.threads}`,
          `  On-line CPU(s) list:    0-${TOY.threads - 1}`,
          "  Vendor ID:              AuthenticAMD",
          `  Model name:             ${TOY.cpu}`,
          "    CPU family:           26",
          "    Model:                2",
          "    Thread(s) per core:   2",
          `    Core(s) per socket:   ${TOY.cores / 2}`,
          "    Socket(s):            2",
          "    CPU max MHz:          4500.0000",
          "    Virtualization:       AMD-V",
          "Caches (sum of all):",
          "  L1d:                    8 MiB (256 instances)",
          "  L2:                     128 MiB (256 instances)",
          "  L3:                     512 MiB (16 instances)",
        ].join("\n"),
      );
      return true;
    case "history": {
      const items = ["ls", "cd /", "cat /etc/os-release", "uname -a", "free -h", "df -h", "systemctl status nori-backend", "journalctl -u nori-backend -n 20", "pacman -Syu", "nori-backend --status"];
      items.forEach((c, i) => r.println(`${String(i + 1).padStart(5)}  ${c}`));
      return true;
    }
    case "env":
      r.println(
        [
          `USER=${ident.user}`,
          `HOME=/home/${ident.user}`,
          `HOSTNAME=${host}`,
          "SHELL=/usr/bin/fish",
          "TERM=xterm-256color",
          "LANG=zh_CN.UTF-8",
          "XDG_SESSION_TYPE=wayland",
          "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/bin/site_perl:/usr/bin/vendor_perl:/usr/bin/core_perl",
        ].join("\n"),
      );
      return true;
    case "which": {
      const target = args.find((a) => !a.startsWith("-"));
      if (!target) {
        l(e, "usage: which command");
        return true;
      }
      r.println(`/usr/bin/${target}`);
      return true;
    }
    case "man": {
      const target = args.find((a) => !a.startsWith("-"));
      if (!target) {
        l(e, "What manual page do you want?");
        return true;
      }
      r.println(`${target.toUpperCase()}(1)                       User Commands                       ${target.toUpperCase()}(1)`);
      r.println("");
      r.println("NAME");
      r.println(`       ${target} - NoriOS 用户命令（视觉模拟）`);
      r.println("");
      r.println("SYNOPSIS");
      r.println(`       ${target} [OPTION]...`);
      r.println("");
      r.println("       （模拟手册页：此处不提供真实手册内容）");
      return true;
    }
    case "fastfetch": {
      // logo 由 /home/siniplise/文档/SystemSource/icon.png 转成的字符画
      const logo = [
        "         :+**+-          -*##+:",
        "        *@@@@@@%:      :%@@@@@@*",
        "       :@@@@@@@@@-    :@@@@@@@@@.",
        "        +@@@@@@@@@.   %@@@@@@@@+",
        "         .+%@@@@@@-  -@@@@@@%+.",
        "             :-===.   =+=-:.",
        "            .:-=+=   .===-:",
        "         :+%@@@@@@:  =@@@@@@%+.",
        "        +@@@@@@@@%   .@@@@@@@@@+",
        "       :@@@@@@@@@:    -@@@@@@@@@.",
        "        *@@@@@@%.      :%@@@@@@*",
        "         :+*#*-          -+**+:",
      ];
      const info = [
        `${ident.user}@${host}`,
        "-----------------",
        "OS: NoriOS 1.2 LTS x86_64",
        "Host: Nori Compute Engine v2",
        `Kernel: ${TOY.kernel}`,
        "Uptime: 12 days, 4 hours, 31 mins",
        "Packages: 1337 (pacman)",
        "Shell: fish 4.0.2",
        "Resolution: 3840x2160",
        "DE: Nori Plasma 6.5",
        "WM: norios-plasmashell (Wayland)",
        "Theme: Nori-Dark [GTK3]",
        `CPU: ${TOY.cpu} (${TOY.cores}C/${TOY.threads}T)`,
        `GPU: ${TOY.gpu}`,
        `Memory: ${TOY.memGi}GiB`,
        `Disk (/): 21T / ${TOY.diskTiB}T (32%)`,
      ];
      const n = Math.max(logo.length, info.length);
      for (let i = 0; i < n; i += 1) {
        const lch = (logo[i] || "").padEnd(42);
        r.println(`${ANSI.cyan}${lch}${ANSI.reset} ${info[i] || ""}`);
      }
      return true;
    }
    case "reboot":
    case "shutdown":
    case "poweroff":
      if (!e.elevated) {
        r.println(`Failed to ${cmd}: Interactive authentication required.`);
        r.println("（需要 sudo 提权；视觉模拟，不会真的重启）");
      } else {
        r.println(`${cmd}: 视觉模拟：已向系统发送 ${cmd} 指令（不会真的重启）。`);
      }
      return true;
    case "logout":
      await Fe(e, "exit");
      return true;
    default:
      return false;
  }
}
async function sudoCommand(e, a) {
  const r = e.editor;
  if (a.length === 0) {
    l(e, "usage: sudo <command>");
    return;
  }
  if (a[0] === "-i" || a[0] === "-s" || a[0] === "su" || a[0].startsWith("-")) {
    if (a[0] === "-i" || a[0] === "-s" || a[0] === "su") {
      e.elevated = true;
      e.elevatedUser = "root";
      r.println("[sudo] password for " + (e.identity || cachedIdentity).user + ": ********");
      return;
    }
  }
  const prev = e.elevated;
  e.elevated = true;
  e.elevatedUser = "root";
  const [c, ...rest] = a;
  try {
    if (!(await toyCommand(e, c.toLowerCase(), rest))) await Fe(e, a.join(" "));
  } finally {
    e.elevated = prev;
    if (!prev) e.elevatedUser = null;
  }
}
async function suCommand(e, a) {
  const target = a.find((x) => !x.startsWith("-")) || "root";
  e.elevated = true;
  e.elevatedUser = target;
  e.editor.println(`切换到 ${target}（视觉模拟）。输入 exit 返回。`);
}
async function completePath(ctx, cur) {
  const slash = cur.lastIndexOf("/");
  const dirPart = slash >= 0 ? cur.slice(0, slash + 1) : "";
  const base = slash >= 0 ? cur.slice(0, slash) || "/" : ".";
  const res = await ctx.listDir(ctx.resolveDir(base));
  if (!res) return [];
  return res.entries.map((h) => `${dirPart}${h.name}${h.kind === "dir" ? "/" : ""}`);
}
async function argComplete(e, cmd, args, cur, ctx) {
  const prev = args.length >= 2 ? args[args.length - 2] : null;
  const has = (arr) => arr.filter((x) => x.startsWith(cur));
  if (cmd === "systemctl") {
    const units = Object.keys(SERVICE_STATE);
    if (prev && ["status", "start", "stop", "restart", "reload", "enable", "disable", "is-active", "is-enabled", "cat", "show"].includes(prev))
      return has(units.map((u) => `${u}.service`));
    if (cur.startsWith("-")) return has(["--now", "--type=service", "--all", "--no-pager", "-l", "-q"]);
    return has([
      "status", "start", "stop", "restart", "reload", "enable", "disable",
      "is-active", "is-enabled", "list-units", "list-unit-files", "daemon-reload", "mask", "unmask", "cat", "show",
    ]);
  }
  if (cmd === "journalctl") {
    if (prev === "-u") return has(Object.keys(SERVICE_STATE));
    if (prev === "-n") return has(["10", "20", "50", "100", "200"]);
    return has(["-u", "-b", "-f", "-n", "--since", "--until", "-p", "--no-pager", "-k", "--quiet"]);
  }
  if (cmd === "pacman") {
    if (prev && ["-S", "-Si", "-Ss", "-R", "-Rns", "-Qi", "-Qs"].includes(prev)) return has(PACKAGES_AVAIL);
    if (cur.startsWith("-")) return has(["-Syu", "-S", "-Ss", "-Si", "-Q", "-Qs", "-Qi", "-Ql", "-R", "-Rns", "-Sc", "--noconfirm", "--needed"]);
    return has(PACKAGES_AVAIL);
  }
  if (cmd === "ssh") {
    if (prev === "-i" || cur.startsWith("./") || cur.startsWith("/") || cur.includes("/")) return completePath(ctx, cur);
    if (cur.startsWith("-")) return has(["-i", "-p", "-l", "-o", "-F", "-v", "-L", "-N"]);
    return has(SSH_HOSTS);
  }
  if (cmd === "sudo") {
    const rest = args.slice(0, -1);
    if (rest.length === 0) return ctx.commands.filter((c) => c !== "sudo");
    return argComplete(e, rest[0], args.slice(1), cur, ctx);
  }
  if (cmd === "su") return has(["root", "nori"]);
  if (cmd === "ip") return has(["addr", "a", "route", "r", "link", "show", "l"]);
  if (cmd === "ping") return cur.startsWith("-") ? has(["-c", "-i", "-W", "-s"]) : has(SSH_HOSTS);
  if (cmd === "man" || cmd === "which") return has(ctx.commands);
  if (cmd === "uname") return has(["-a", "-r", "-m", "-s", "-n", "-v", "-p", "-o"]);
  if (cmd === "systemd-analyze") return has(["time", "blame", "critical-chain"]);
  if (cmd === "ls") return has(["-a", "-l", "-la", "-lh", "-R", "-h"]);
  if (cmd === "cat" || cmd === "cd" || cmd === "open") return completePath(ctx, cur);
  return [];
}
async function Fe(e, t) {
  const { editor: r, terminal: n, session: s } = e,
    o = t.trim();
  if (!o) return;
  const [i, ...a] = o.split(/\s+/);
  switch (i.toLowerCase()) {
    case "help":
      ve(e);
      break;
    case "clear":
      n.clear();
      break;
    case "ssh":
      await ke(e, a);
      break;
    case "ls":
      await Be(e, a);
      break;
    case "cd":
      await Ce(e, a);
      break;
    case "cat":
      await Ee(e, a);
      break;
    case "open":
      await Se(e, a);
      break;
    case "download":
      await Ae(e, a);
      break;
    case "sudo":
      await sudoCommand(e, a);
      break;
    case "su":
      await suCommand(e, a);
      break;
    case "exit":
      if (e.elevated) {
        e.elevated = false;
        e.elevatedUser = null;
        r.println("已退出提权会话。");
      } else {
        s
          ? (r.println(e.t("terminal.exit.closed", { host: s.host })), (e.session = null))
          : l(e, e.t("terminal.exit.notConnected"));
      }
      break;
    default:
      if (await toyCommand(e, i.toLowerCase(), a)) break;
      l(e, e.t("terminal.commandNotFound", { cmd: i }));
  }
}
function Re(e) {
  return promptOf(e);
}
async function q(e) {
  try {
    await refreshIdentity(e);
    for (;;) {
      const t = await e.editor.read(Re(e));
      if (t.trim()) R("webapps-terminal-command-run");
      await Fe(e, t);
    }
  } catch {}
}
const Te = 1e3;
function Le({ instanceId: e }) {
  const { t } = Y(),
    r = Q(),
    n = X(e),
    s = x("system.repaired"),
    o = ee(),
    i = d.useRef(null),
    a = d.useRef(null),
    c = d.useRef(null),
    b = d.useRef(r),
    S = d.useRef(s),
    C = d.useRef(o),
    k = d.useRef(t);
  return (
    d.useEffect(() => {
      b.current = r;
    }, [r]),
    d.useEffect(() => {
      S.current = s;
    }, [s]),
    d.useEffect(() => {
      C.current = o;
    }, [o]),
    d.useEffect(() => {
      k.current = t;
    }, [t]),
    d.useEffect(() => {
      const u = i.current;
      if (!u) return;
      let h = null,
        f = null,
        v = null,
        w = !1;
      return (
        Promise.all([
          document.fonts.load("14px 'IBM Plex Mono'"),
          document.fonts.load("14px 'Noto Sans SC'"),
        ])
          .catch(() => {})
          .then(() => {
            if (w) return;
            const g = new G.Terminal({
                cursorBlink: !0,
                fontSize: 14,
                fontFamily: "'IBM Plex Mono', 'Noto Sans SC', 'Courier New', monospace",
                scrollback: 1e3,
                theme: fe,
              }),
              A = new V.FitAddon();
            (g.loadAddon(A), g.open(u));
            const y = new ae(g);
            ((h = g),
              (f = y),
              requestAnimationFrame(() => {
                requestAnimationFrame(() => {
                  w ||
                    (A.fit(),
                    setTimeout(() => {
                      w || A.fit();
                    }, 0));
                });
              }),
              (a.current = g),
              (c.current = A));
            const I = (m, K) => k.current(m, K);
            (y.println("Terminal v1.0"), y.println(I("terminal.ready")), y.println(""));
            const P = {
              editor: y,
              terminal: g,
              getBinding: () => b.current,
              session: null,
              localCwd: "/",
              getSynced: () => S.current,
              launchPreview: (m) => {
                C.current?.({ appId: "preview", mode: "launch", args: { fileId: m } });
              },
              identity: cachedIdentity,
              elevated: false,
              elevatedUser: null,
              t: I,
            };
            (y.setCompleter(be(P)),
              q(P),
              j.set(e, {
                copyOrInterrupt: () => {
                  const m = g.getSelection();
                  m
                    ? (navigator.clipboard?.writeText(m).catch(() => {}), g.clearSelection())
                    : y.interrupt();
                },
                paste: () => {
                  navigator.clipboard
                    ?.readText()
                    .then((m) => {
                      m && y.paste(m);
                    })
                    .catch(() => {});
                },
              }),
              (v = () => c.current?.fit()),
              window.addEventListener("resize", v));
          }),
        () => {
          ((w = !0),
            v && window.removeEventListener("resize", v),
            j.delete(e),
            f?.dispose(),
            h?.dispose(),
            (a.current = null),
            (c.current = null));
        }
      );
    }, [e]),
    d.useEffect(() => {
      if (!i.current) return;
      const u = new ResizeObserver(() => {
        requestAnimationFrame(() => c.current?.fit());
      });
      return (u.observe(i.current), () => u.disconnect());
    }, []),
    d.useEffect(() => {
      if (!n) return;
      let u = 0;
      const h = performance.now() + Te,
        f = () => {
          const v = a.current,
            w = i.current;
          (v &&
            w &&
            (w.contains(document.activeElement) ||
              (v.focus(), w.contains(document.activeElement)))) ||
            (performance.now() < h && (u = requestAnimationFrame(f)));
        };
      return ((u = requestAnimationFrame(f)), () => cancelAnimationFrame(u));
    }, [n]),
    U.jsx("div", {
      ref: i,
      className: "terminal-container",
      style: { width: "100%", height: "100%", margin: 0 },
    })
  );
}
export { Le as TerminalWindow };
