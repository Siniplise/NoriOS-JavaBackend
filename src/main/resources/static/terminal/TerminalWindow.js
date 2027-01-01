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
  cand = null;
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
      (this.cand = null),
      (this.layout = E),
      this.render(),
      new Promise((r) => {
        this.active = { resolve: r };
      })
    );
  }
  readKey() {
    return new Promise((resolve) => {
      this.onKey = (t) => {
        this.onKey = null;
        resolve(t);
      };
    });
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
    cmdInterrupted = true;
    this.cand = null;
    if (this.active) {
      // Ctrl+C：中止正在等待的 read()（返回 null），调用方据此取消（如 npkm 的 y/n 确认）。
      const r = this.active.resolve;
      this.active = null;
      this.term.write(this.cursorToEnd() + "^C\r\n");
      this.chars = [];
      this.cursor = 0;
      this.histIndex = this.history.length;
      this.draft = "";
      this.layout = E;
      this.render();
      r?.(null);
    }
  }
  cols() {
    return this.term.cols > 0 ? this.term.cols : 80;
  }
  onData = (t) => {
    if (this.onKey) { this.onKey(t); return; }
    if (!this.active) return;
    // Q16：Tab 候选切换模式——Tab/→ 下一个、Shift+Tab/← 上一个、Enter/Space 确认、Esc 取消。
    if (this.cand) {
      const c = this.cand;
      const show = () => {
        this.replaceSpan(c.start, c.end, c.options[c.idx].value);
        c.end = c.start + c.options[c.idx].value.length;
        this.render();
      };
      if (t === "\t" || t === "\x1B[C" || t === "\x1BOC") { c.idx = (c.idx + 1) % c.options.length; show(); return; }
      if (t === "\x1B[Z" || t === "\x1B[D" || t === "\x1BOD") { c.idx = (c.idx - 1 + c.options.length) % c.options.length; show(); return; }
      if (t === "\r" || t === "\n" || t === " ") {
        const sp = t === " ";
        const val = c.options[c.idx].value;
        this.replaceSpan(c.start, c.end, val);
        this.cand = null;
        if (sp && !val.endsWith(" ")) this.insert(" ");
        this.render();
        return;
      }
      if (t === "\x1B") {
        this.replaceSpan(c.start, c.end, c.orig);
        this.cand = null;
        this.render();
        return;
      }
      this.replaceSpan(c.start, c.end, c.options[c.idx].value);
      this.cand = null;
    }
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
      case "":
        this.onSpecialKey && this.onSpecialKey("save");
        return;
      case "":
        this.onSpecialKey && this.onSpecialKey("exit");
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
        // Q16：多候选 → 进入候选切换模式（行内先显示第一个候选，Tab 切换，Enter/Space 确认）。
        this.cand = { options: n.options, start: n.start, end: n.end, idx: 0, orig: s };
        this.replaceSpan(n.start, n.end, n.options[0].value);
        this.cand.end = n.start + n.options[0].value.length;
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
    this.cand = null;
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

const ARCHIVE_FOLDER = "RSRCH-COLD-VOL";
const ARCHIVE_MOUNT = "/mnt/RSRCH-COLD-VOL";
const HOME_FOLDERS = ["桌面", "下载", "文稿", "图片"];
const UNIX_ROOT_DIRS = [
  "bin", "boot", "dev", "etc", "home", "lib", "lib64", "media", "mnt", "opt",
  "proc", "root", "run", "sbin", "srv", "sys", "tmp", "usr", "var",
];
const UNIX_SKELETON_DIRS = [
  "/usr/bin", "/usr/sbin", "/usr/lib", "/usr/libexec", "/usr/share", "/usr/local/bin",
  "/usr/include", "/etc/npkm.d", "/etc/systemd/system", "/var/log", "/var/tmp",
  "/var/cache/npkm", "/var/lib", "/tmp", "/opt", "/srv", "/root", "/media", "/boot",
  "/dev", "/proc", "/sys", "/run", "/mnt",
];
const HOME_MOUNT_ERROR = "/home 子卷挂载失败（Btrfs）";
const UNKNOWN_FS_ERROR = "未知文件系统类型";
const READ_DENIED_MSG = "Permission denied（文件尚未解密，root 也被拒绝）";
const WRITE_DENIED_MSG = "文件系统拒绝写入请求：只读文件系统";
// Q69：终端拟真——故障口吻的固定文案（不提"视觉模拟"）
const NORI_REJECT_MSG = "** Nori拒绝了你的请求 **";
const FS_TIMEOUT_MSG = "文件系统响应超时";
const SYS_NO_RESPONSE_MSG = "系统未回应";
/** Q69：Ctrl+C 中断标记（故障命令的等待感期间有效；每条命令开始时重置）。 */
let cmdInterrupted = false;
/** 等待 ms 毫秒；被 Ctrl+C 中断时提前返回 false。 */
async function fakeWait(ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    if (cmdInterrupted) return false;
    await new Promise((res) => setTimeout(res, Math.min(150, Math.max(1, end - Date.now()))));
  }
  return !cmdInterrupted;
}
/** Q69：Nori 开口——终端里显示一行她的台词，并在 chat 卡带/语音队列说同一句（后端 nori.say）。 */
async function noriSpeak(e, text) {
  e.editor.println(ANSI.cyan + "Nori: " + text + ANSI.reset);
  try {
    const b = e.getBinding && e.getBinding();
    if (b) await F(T(b), "nori.say", { text });
  } catch {}
}
function isRootWipe(args) {
  const flags = args.filter((a) => a.startsWith("-")).join("");
  if (!(flags.includes("r") || flags.includes("R"))) return false;
  return args.some((a) => a === "/" || a === "/*" || a === "/." || a === "/..");
}
const SYSTEM_MTIME = "2026-08-31T03:00:00";
const ACCOUNT_MTIME = "2026-09-01T09:00:00";
const NPMK_CONF_DEFAULT = [
  "#",
  "# /etc/npkm.conf",
  "#",
  "# NoriOS PacKage Manager configuration",
  "#",
  "",
  "[options]",
  "HoldPkg      = nori-persona nori-backend",
  "Platform     = auto",
  "CheckSpace",
  "ParallelDownloads = 5",
  "Color",
  "# Misc options",
  "#ILoveCandy",
  "#VerbosePkgLists",
  "",
  "[core]",
  "Include = /etc/npkm.d/core.conf",
  "",
  "[extra]",
  "Include = /etc/npkm.d/extra.conf",
].join("\n");
const NPMK_REPO_FILES = {
  "/etc/npkm.d/core.conf": "Server = https://mirrors.norios.local/core/os/x86_64\n",
  "/etc/npkm.d/extra.conf": "Server = https://mirrors.norios.local/extra/os/x86_64\n",
};
const vfsOverlay = { files: new Map(), dirs: new Set(), removed: new Set() };

function vfsIdent(e) {
  const ident = e.identity || cachedIdentity;
  return { user: ident.user, hostname: ident.hostname };
}
function vfsWho(e) {
  return e.elevated ? e.elevatedUser || "root" : vfsIdent(e).user;
}
function npkmConfKey(user) {
  return "nori:npkm.conf:" + user;
}
function loadNpkmConf(user) {
  try {
    const v = localStorage.getItem(npkmConfKey(user));
    if (typeof v === "string" && v.length > 0) return v;
  } catch {}
  return NPMK_CONF_DEFAULT;
}
function saveNpkmConf(user, text) {
  try {
    localStorage.setItem(npkmConfKey(user), text);
    return true;
  } catch {
    return false;
  }
}
function npkmConfText(e) {
  const { user } = vfsIdent(e);
  const ov = vfsOverlay.files.get("/etc/npkm.conf");
  if (ov && typeof ov.virtual === "string") return ov.virtual;
  return loadNpkmConf(user);
}
function npkmILoveCandy(e) {
  const text = npkmConfText(e);
  return /^[ \t]*ILoveCandy[ \t]*(?:#.*)?$/m.test(text);
}
const DEFAULT_ALIASES = { ll: "ls -la", la: "ls -a" };
function aliasKey(user) {
  return "nori:alias:" + user;
}
function loadAliases(user) {
  try {
    const raw = localStorage.getItem(aliasKey(user));
    if (typeof raw === "string" && raw.length > 0) {
      const obj = JSON.parse(raw);
      if (obj && typeof obj === "object" && !Array.isArray(obj)) {
        const out = {};
        for (const [k, v] of Object.entries(obj)) if (typeof v === "string") out[k] = v;
        return out;
      }
    }
  } catch {}
  return { ...DEFAULT_ALIASES };
}
function saveAliases(user, map) {
  try {
    localStorage.setItem(aliasKey(user), JSON.stringify(map || {}));
    return true;
  } catch {
    return false;
  }
}
const FISH_FUNC_DIR = ".config/fish/function";
function fishFnKey(user) {
  return "nori:fishfn:" + user;
}
function loadFishFns(user) {
  try {
    const raw = localStorage.getItem(fishFnKey(user));
    if (typeof raw === "string" && raw.length > 0) {
      const obj = JSON.parse(raw);
      if (obj && typeof obj === "object" && !Array.isArray(obj)) {
        const out = {};
        for (const [k, v] of Object.entries(obj))
          if (v && typeof v.value === "string")
            out[k] = { value: v.value, description: typeof v.description === "string" ? v.description : "" };
        return out;
      }
    }
  } catch {}
  return {};
}
function saveFishFns(user, fns) {
  try {
    localStorage.setItem(fishFnKey(user), JSON.stringify(fns || {}));
    return true;
  } catch {
    return false;
  }
}
function fishFnPath(user, name) {
  return "/home/" + user + "/" + FISH_FUNC_DIR + "/" + name + ".fish";
}
// Q75/m08587：alias --save 写成 fish function 文件（~/.config/fish/function/<name>.fish）。
function fishFunctionText(name, value, description) {
  const desc = String(description == null ? "" : description).replace(/'/g, "\\'");
  return "function " + name + " --description '" + desc + "'\n        command " + value + "\nend\n";
}
function parseFishFunction(text) {
  const src = String(text || "").replace(/\r\n/g, "\n");
  const head = /^\s*function\s+([A-Za-z_][\w.-]*)\s*(?:--description\s+'((?:[^'\\]|\\.)*)')?[^\n]*$/m.exec(src);
  if (!head) return null;
  const cmd = /^\s*command\s+(.+?)\s*$/m.exec(src);
  if (!cmd) return null;
  return {
    name: head[1],
    description: (head[2] || "").replace(/\\'/g, "'"),
    value: cmd[1].replace(/\s+\$argv\s*$/, "").trim(),
  };
}
function hydrateFishFnsOverlay(e) {
  const { user } = vfsIdent(e);
  vfsOverlay.dirs.add("/home/" + user + "/.config/fish/function");
  for (const [name, fn] of Object.entries(loadFishFns(user))) {
    const abs = fishFnPath(user, name);
    vfsOverlay.files.set(abs, {
      mtime: new Date().toISOString(),
      virtual: fishFunctionText(name, fn.value, fn.description),
      owner: user,
      exec: false,
      file: null,
    });
  }
}
function persistFishAlias(user, name, value) {
  vfsOverlay.dirs.add("/home/" + user + "/.config/fish/function");
  const fns = loadFishFns(user);
  fns[name] = { value, description: "" };
  saveFishFns(user, fns);
  vfsOverlay.files.set(fishFnPath(user, name), {
    mtime: new Date().toISOString(),
    virtual: fishFunctionText(name, value, ""),
    owner: user,
    exec: false,
    file: null,
  });
}
function removeFishAlias(user, name) {
  const fns = loadFishFns(user);
  if (Object.prototype.hasOwnProperty.call(fns, name)) {
    delete fns[name];
    saveFishFns(user, fns);
  }
  vfsOverlay.files.delete(fishFnPath(user, name));
  vfsOverlay.removed.delete(fishFnPath(user, name));
}
function unquoteAliasValue(s) {
  const t = String(s).trim();
  if (t.length >= 2 && ((t[0] === "'" && t[t.length - 1] === "'") || (t[0] === '"' && t[t.length - 1] === '"')))
    return t.slice(1, -1);
  return t;
}
function parseAliasLines(text) {
  const out = {};
  for (const line of String(text || "").split("\n")) {
    const m = /^\s*alias\s+([A-Za-z_][\w.-]*)=(.+?)\s*$/.exec(line);
    if (m) out[m[1]] = unquoteAliasValue(m[2]);
  }
  return out;
}
function bashrcWithAliases(text, map) {
  const names = Object.keys(map || {});
  const aliasLines = names.map((n) => "alias " + n + "='" + String(map[n]).replace(/'/g, "'\\''") + "'");
  const lines = String(text ?? "").split("\n");
  const out = [];
  let done = false;
  for (const line of lines) {
    if (/^\s*alias\s+[A-Za-z_][\w.-]*=/.test(line)) {
      if (!done) {
        for (const a of aliasLines) out.push(a);
        done = true;
      }
      continue;
    }
    out.push(line);
  }
  if (!done) {
    out.unshift(...aliasLines);
    out.unshift("# ~/.bashrc");
  }
  return out.join("\n").replace(/\n+$/, "\n");
}
function splitFirstWord(s) {
  const m = /^\s*(\S+)(?:\s+([\s\S]*))?$/.exec(String(s));
  return m ? [m[1], (m[2] || "").trim()] : [null, ""];
}
function expandAliasLine(raw, map) {
  let line = String(raw).trim();
  const seen = new Set();
  for (let i = 0; i < 16; i += 1) {
    const [w, rest] = splitFirstWord(line);
    if (!w) return { line, error: null };
    const val = Object.prototype.hasOwnProperty.call(map, w) ? map[w] : null;
    if (typeof val !== "string" || val.length === 0) return { line, error: null };
    if (seen.has(w)) return { line, error: "alias: 检测到别名循环: " + w };
    seen.add(w);
    line = rest ? val + " " + rest : val;
  }
  return { line, error: "alias: 别名展开层级过深" };
}
async function syncBashrcAliases(e, map) {
  const binding = e.getBinding();
  if (!binding || !e.getSynced || !e.getSynced()) return;
  const { user } = vfsIdent(e);
  try {
    const fs = M(D(binding), e);
    const cur = await fs.readText("/home/" + user + "/.bashrc");
    const base = cur.ok ? cur.text : "# ~/.bashrc\n";
    await fs.writeText("/home/" + user + "/.bashrc", bashrcWithAliases(base, map));
  } catch {}
}
async function aliasCommand(e, args) {
  const { user } = vfsIdent(e);
  let map = loadAliases(user);
  let list = Array.isArray(args) ? args.slice() : [];
  let save = false;
  // Q75/m08587：`alias --save ff fastfetch` 会把别名写成 fish function 文件。
  list = list.filter((a) => {
    if (a === "--save" || a === "-s") {
      save = true;
      return false;
    }
    return true;
  });
  if (list.length === 0) {
    const names = Object.keys(map).sort();
    for (const n of names) e.editor.println("alias " + n + "='" + map[n] + "'");
    return;
  }
  const raw = list.join(" ");
  const eq = raw.indexOf("=");
  if (eq < 0) {
    // Q75：兼容 `alias ff fastfetch` 这种空格写法（bash 只认 =，但用户习惯这么写）。
    // 第一个词是合法的别名名、后面还有值 ⇒ 当作定义；否则当作查询。
    if (list.length >= 2 && /^[A-Za-z_][\w.-]*$/.test(list[0])) {
      const name = list[0];
      const value = unquoteAliasValue(list.slice(1).join(" "));
      if (!value) {
        l(e, "alias: " + name + ": 缺少别名值");
        return;
      }
      map[name] = value;
      saveAliases(user, map);
      await syncBashrcAliases(e, map);
      if (save) persistFishAlias(user, name, value);
      e.editor.println("alias " + name + "='" + value + "'");
      if (save) e.editor.println("已写入 " + fishFnPath(user, name));
      return;
    }
    const names = raw.split(/\s+/).filter(Boolean);
    for (const n of names) {
      if (Object.prototype.hasOwnProperty.call(map, n)) e.editor.println("alias " + n + "='" + map[n] + "'");
      else l(e, "alias: " + n + ": 未找到别名");
    }
    return;
  }
  const name = raw.slice(0, eq).trim();
  const value = unquoteAliasValue(raw.slice(eq + 1));
  if (!/^[A-Za-z_][\w.-]*$/.test(name)) {
    l(e, "alias: 无效的别名: " + name);
    return;
  }
  if (!value) {
    l(e, "alias: " + name + ": 缺少别名值");
    return;
  }
  map[name] = value;
  saveAliases(user, map);
  await syncBashrcAliases(e, map);
  if (save) persistFishAlias(user, name, value);
  e.editor.println("alias " + name + "='" + value + "'");
  if (save) e.editor.println("已写入 " + fishFnPath(user, name));
}
async function unaliasCommand(e, args) {
  const { user } = vfsIdent(e);
  const map = loadAliases(user);
  if (!args || args.length === 0) {
    l(e, "unalias: 需要给出别名名（或 -a 清除全部）");
    return;
  }
  if (args.includes("-a")) {
    saveAliases(user, {});
    await syncBashrcAliases(e, {});
    for (const n of Object.keys(loadFishFns(user))) removeFishAlias(user, n);
    return;
  }
  for (const n of args) {
    if (Object.prototype.hasOwnProperty.call(map, n)) {
      delete map[n];
      removeFishAlias(user, n);
    } else l(e, "unalias: " + n + ": 未找到别名");
  }
  saveAliases(user, map);
  await syncBashrcAliases(e, map);
}
function artifactBodyPresent(f) {
  if (!f) return false;
  if (f.kind === "text") return typeof f.content === "string" && f.content.length > 0;
  if (f.kind === "image") return !!f.imageSrc;
  if (f.kind === "pdf") return !!f.pdfSrc;
  if (f.kind === "training-log") return Array.isArray(f.items) && f.items.length > 0;
  return true;
}
function fileLocked(f) {
  return !!f && !!f.cipher && !artifactBodyPresent(f);
}
function unixStaticFiles(e) {
  const { user, hostname } = vfsIdent(e);
  const qfr = !!(e.getQfrInstalled && e.getQfrInstalled());
  return {
    "/etc/hostname": hostname + "\n",
    "/etc/os-release": [
      'NAME="NoriOS"',
      'PRETTY_NAME="NoriOS 1.2 LTS"',
      "ID=norios",
      "ID_LIKE=norios",
      "BUILD_ID=rolling",
      'VERSION_ID="1.2"',
      'HOME_URL="https://norios.local/"',
      'BUG_REPORT_URL="https://norios.local/bugs"',
    ].join("\n") + "\n",
    "/etc/passwd":
      "root:x:0:0:root:/root:/usr/bin/fish\n" +
      user + ":x:1000:1000:" + user + ":/home/" + user + ":/usr/bin/fish\n",
    "/etc/group": "root:x:0:root\nwheel:x:998:" + user + "\n" + user + ":x:1000:" + user + "\n",
    "/etc/hosts": "127.0.0.1 localhost\n::1 localhost\n127.0.1.1 " + hostname + ".local " + hostname + "\n",
    "/etc/shells": "/bin/sh\n/bin/bash\n/usr/bin/fish\n",
    "/etc/fstab": [
      "# /etc/fstab: static file system information",
      "# <file system> <dir> <type> <options> <dump> <pass>",
      "UUID=9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31 /          btrfs  rw,relatime,subvol=/@,compress=zstd:3        0 0",
      "UUID=9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31 /home      btrfs  rw,relatime,subvol=/@home,compress=zstd:3    0 0",
      "UUID=3C6A-92F1                            /boot      vfat   rw,relatime,fmask=0022,dmask=0022            0 2",
      "LABEL=RSRCH-COLD-VOL                      /mnt/RSRCH-COLD-VOL qsfs defaults,ro,nofail,x-systemd.automount 0 0",
    ].join("\n") + "\n",
    "/proc/version": "norios-kernel version " + TOY.kernel + " (nori@buildhost) (gcc (GCC) 14.2.1 20240910) #1 SMP PREEMPT_DYNAMIC Sat Dec 20 09:12:44 CST 2026\n",
    "/proc/meminfo": "MemTotal:       " + TOY.memGi * 1024 * 1024 + " kB\nMemFree:        155189248 kB\nMemAvailable:   182452224 kB\nSwapTotal:      8388608 kB\nSwapFree:       8388608 kB\n",
    "/proc/cpuinfo": "processor\t: 0\nvendor_id\t: BMD\nmodel name\t: " + TOY.cpu + "\ncpu cores\t: " + TOY.cores / 2 + "\n",
    "/proc/filesystems": "nodev\tsysfs\nnodev\tproc\nnodev\ttmpfs\nnodev\tbtrfs\nnodev\tvfat\n" + (qfr ? "\tqsfs\n" : ""),
    "/proc/mounts": [
      "/dev/nvme0n1p2 / btrfs rw,relatime,subvol=/@,compress=zstd:3 0 0",
      "/dev/nvme0n1p2 /home btrfs rw,relatime,subvol=/@home,compress=zstd:3 0 0",
      "/dev/nvme0n1p1 /boot vfat rw,relatime,fmask=0022,dmask=0022 0 0",
    ].concat(qfr ? ["RSRCH-COLD-VOL /mnt/RSRCH-COLD-VOL qsfs ro,relatime 0 0"] : []).join("\n") + "\n",
    "/etc/npkm.conf": npkmConfText(e) + "\n",
    "/etc/npkm.d/core.conf": NPMK_REPO_FILES["/etc/npkm.d/core.conf"],
    "/etc/npkm.d/extra.conf": NPMK_REPO_FILES["/etc/npkm.d/extra.conf"],
  };
}
function unixSkeletonFiles(e) {
  const { user } = vfsIdent(e);
  const home = "/home/" + user;
  const bin = (n) => ({ virtual: null, owner: "root", exec: true, sizeBytes: n, file: null });
  const ro = (t, exec) => ({ virtual: String(t).replace(/\n$/, ""), owner: "root", exec: !!exec, file: null });
  const out = {};
  const add = (p, v) => { out[p] = v; };
  const cmds = [
    ["sh", 125336], ["bash", 1265624], ["cat", 35216], ["ls", 142224], ["cp", 146128], ["mv", 146144],
    ["rm", 77792], ["mkdir", 63712], ["rmdir", 30864], ["ln", 63872], ["touch", 67872], ["chmod", 63808],
    ["chown", 84448], ["dd", 81008], ["echo", 35072], ["sed", 159792], ["grep", 217024], ["find", 236368],
    ["tar", 590880], ["gzip", 102400], ["less", 130048], ["pwd", 31000], ["kill", 39000], ["sleep", 31000],
    ["uname", 31000], ["head", 42800], ["tail", 42800], ["wc", 42800], ["sort", 88000], ["stat", 84000],
  ];
  for (const [n, sz] of cmds) add("/bin/" + n, bin(sz));
  add("/boot/vmlinuz-linux", bin(14434304));
  add("/boot/initramfs-linux.img", bin(50331648));
  add("/boot/initramfs-linux-fallback.img", bin(100663296));
  add("/boot/grub/grub.cfg", ro([
    "#",
    "# DO NOT EDIT THIS FILE",
    "#",
    'set default="NoriOS"',
    "set timeout=3",
    "insmod btrfs",
    "search --no-floppy --fs-uuid --set=root 9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31",
    "",
    "menuentry 'NoriOS' {",
    "    echo 'Loading Linux norios-kernel ...'",
    "    linux /boot/vmlinuz-linux root=UUID=9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31 rw rootflags=subvol=@ quiet",
    "    echo 'Loading initial ramdisk ...'",
    "    initrd /boot/initramfs-linux.img",
    "}",
    "",
    "menuentry 'NoriOS (fallback initramfs)' {",
    "    linux /boot/vmlinuz-linux root=UUID=9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31 rw rootflags=subvol=@",
    "    initrd /boot/initramfs-linux-fallback.img",
    "}",
  ].join("\n") + "\n"));
  add("/boot/grub/grubenv", ro("saved_entry=NoriOS\n"));
  add("/boot/grub/fonts/unicode.pf2", bin(241250));
  add("/boot/efi/EFI/norios/grubx64.efi", bin(1232896));
  for (const [n, sz] of [["init", 236544], ["fsck", 180224], ["fsck.btrfs", 113664], ["mkfs.btrfs", 604160],
    ["mkswap", 79920], ["swapon", 79968], ["swapoff", 79920], ["reboot", 79920], ["shutdown", 79920],
    ["ip", 400128], ["ldconfig", 686080], ["modprobe", 122000], ["blkid", 122000], ["fstrim", 63000]])
    add("/sbin/" + n, bin(sz));
  add("/lib/ld-linux-x86-64.so.2", bin(215136));
  add("/lib/systemd/systemd", bin(1768296));
  add("/lib/modules/" + TOY.kernel + "/modules.dep", ro("kernel/fs/btrfs/btrfs.ko.zst:\nkernel/drivers/gpu/norios-gpu.ko.zst:\n"));
  add("/lib/modules/" + TOY.kernel + "/modules.order", ro("kernel/fs/btrfs/btrfs.ko\nkernel/drivers/gpu/norios-gpu.ko\n"));
  add("/lib/modules/" + TOY.kernel + "/kernel/fs/btrfs/btrfs.ko.zst", bin(1264848));
  add("/lib/modules/" + TOY.kernel + "/kernel/drivers/gpu/norios-gpu.ko.zst", bin(8847360));
  add("/lib64/ld-linux-x86-64.so.2", bin(215136));
  for (const n of ["null", "zero", "tty", "random", "urandom", "console", "sda", "nvme0n1", "nvme1n1", "loop0"]) add("/dev/" + n, bin(0));
  add("/dev/pts/0", bin(0));
  add("/proc/uptime", ro("4321.87 8643.74\n"));
  add("/proc/loadavg", ro("0.42 0.38 0.31 2/1024 1337\n"));
  add("/sys/class/net/lo/address", ro("00:00:00:00:00:00\n"));
  add("/sys/class/net/lo/mtu", ro("65536\n"));
  add("/sys/class/net/lo/operstate", ro("unknown\n"));
  add("/sys/class/net/enp5s0/address", ro("3c:7c:3f:2a:9b:14\n"));
  add("/sys/class/net/enp5s0/mtu", ro("1500\n"));
  add("/sys/class/net/enp5s0/operstate", ro("up\n"));
  add("/sys/devices/system/cpu/online", ro("0-" + (TOY.threads - 1) + "\n"));
  add("/sys/kernel/mm/transparent_hugepage/enabled", ro("always [madvise] never\n"));
  add("/sys/class/dmi/id/product_name", ro("NORIOS-X9000\n"));
  add("/sys/class/dmi/id/sys_vendor", ro("NoriOS Foundation\n"));
  add("/run/systemd/private", bin(0));
  add("/run/user/1000/bus", bin(0));
  add("/run/norios-boot.log", ro("[ OK ] Mounted /boot\n[ OK ] Started NoriOS service manager\n"));
  add("/run/lock/npkm.lock", bin(0));
  add("/opt/nori-backend/nori-backend.jar", bin(48234496));
  add("/opt/nori-backend/README", ro("NoriOS 后端服务（Java）：/opt/nori-backend/nori-backend.jar\n"));
  add("/opt/nori-backend/config/nori-backend.json", ro('{"llm":{"baseUrl":"https://api.deepseek.com"},"tts":{"provider":"inworld"},"ports":{"web":4183,"game":4184}}\n'));
  add("/opt/nori-persona/persona.db", bin(2097152));
  add("/opt/nori-persona/README", ro("Nori 人格记忆存储\n"));
  add("/srv/nas/README", ro("NAS 共享目录（内部）\n"));
  add("/srv/git/norios.git/HEAD", ro("ref: refs/heads/main\n"));
  add("/srv/ftp/README", ro("FTP 镜像目录\n"));
  add("/tmp/.X11-unix/X0", bin(0));
  add("/tmp/norios-session.log", ro("session started\n"));
  add("/tmp/nori-tts-cache/README", ro("TTS 合成缓存\n"));
  add("/var/log/norios.log", ro("[ OK ] Reached target Multi-User System.\n"));
  add("/var/log/journal/system.journal", bin(8388608));
  add("/var/lib/npkm/local/ALPM_DB_VERSION", ro("9\n"));
  add("/var/lib/npkm/local/installed", ro("norios-release 1.2-1\nnorios-kernel " + TOY.kernel + "-1\nnpkm 6.5.0-1\n"));
  add("/var/cache/npkm/pkg/norios-release-1.2-1-x86_64.pkg.tar.zst", bin(1048576));
  add("/var/lib/systemd/random-seed", bin(512));
  add("/var/tmp/norios-cache.tmp", ro("tmp cache\n"));
  for (const [n, sz] of [["fish", 1250000], ["python3", 6424000], ["vim", 3210000], ["nvim", 4820000], ["nano", 280000],
    ["npkm", 512000], ["systemctl", 1360000], ["journalctl", 380000], ["ssh", 920000], ["git", 3220000],
    ["curl", 720000], ["fastfetch", 480000], ["htree", 0], ["bat", 2400000], ["file", 130000], ["man", 200000],
    ["less", 130000], ["tree", 90000], ["which", 31000], ["id", 31000], ["hostname", 31000], ["date", 43000],
    ["df", 43000], ["ps", 90000], ["free", 43000], ["lsblk", 90000], ["lscpu", 90000], ["ping", 90000],
    ["ip", 400000], ["sudo", 260000], ["su", 51000], ["env", 31000], ["wine", 920000]]) {
    if (sz > 0) add("/usr/bin/" + n, bin(sz));
  }
  add("/usr/lib/libc.so.6", bin(2200000));
  add("/usr/lib/libcrypto.so.3", bin(5300000));
  add("/usr/lib/libssl.so.3", bin(700000));
  add("/usr/lib/libsystemd.so.0", bin(900000));
  add("/usr/lib/libz.so.1", bin(120000));
  add("/usr/lib/libnpkm.so", bin(480000));
  add("/usr/lib/systemd/systemd-udevd", bin(320000));
  add("/usr/libexec/npkm-helper", bin(210000));
  add("/usr/libexec/norios-render-guard", bin(48000));
  add("/usr/share/doc/norios/README", ro("NoriOS 1.2 LTS\n基于 NoriOS 桌面环境与 Nori 人格服务。\n"));
  add("/usr/share/doc/norios/LICENSE", ro("NoriOS License\n"));
  add("/usr/share/zoneinfo/Asia/Shanghai", bin(114));
  add("/usr/share/misc/magic.mgc", bin(2400000));
  add("/usr/share/nano/nanorc.nanorc", ro("set autoindent\nset tabsize 4\n"));
  add("/usr/include/stdio.h", ro("#ifndef _STDIO_H\n#define _STDIO_H\nint printf(const char *fmt, ...);\n#endif\n"));
  add("/usr/include/stdlib.h", ro("#ifndef _STDLIB_H\n#define _STDLIB_H\nvoid *malloc(unsigned long n);\n#endif\n"));
  add("/usr/include/unistd.h", ro("#ifndef _UNISTD_H\n#define _UNISTD_H\nlong write(int fd, const void *buf, unsigned long n);\n#endif\n"));
  add("/usr/include/sys/types.h", ro("typedef unsigned long size_t;\ntypedef long ssize_t;\n"));
  add("/usr/include/linux/limits.h", ro("#define PATH_MAX 4096\n"));
  add("/usr/local/bin/nori-start", ro("#!/bin/sh\nexec /opt/nori-backend/nori-backend.jar\n", true));
  add("/usr/local/bin/nori-doctor", ro("#!/bin/sh\necho 'NoriOS health check'\n", true));
  add("/etc/resolv.conf", ro("nameserver 127.0.0.53\noptions edns0 trust-ad\n"));
  add("/etc/locale.conf", ro("LANG=zh_CN.UTF-8\n"));
  add("/etc/vconsole.conf", ro("KEYMAP=us\n"));
  add("/etc/machine-id", ro("9f1d0a2c4e7b4c11a0d38b5e2f6a7c31\n"));
  add("/etc/ld.so.conf", ro("/usr/local/lib\n/usr/lib\n"));
  add("/etc/profile", ro("export PATH=/usr/local/bin:/usr/bin:/bin\n"));
  add("/etc/systemd/system/nori-backend.service", ro("[Unit]\nDescription=NoriOS Backend\nAfter=network.target\n\n[Service]\nExecStart=/opt/nori-backend/nori-backend.jar\nRestart=on-failure\n\n[Install]\nWantedBy=multi-user.target\n"));
  add("/etc/systemd/system/nori-persona.service", ro("[Unit]\nDescription=Nori Persona Service\nAfter=network.target\n\n[Service]\nExecStart=/opt/nori-persona/persona.db\nRestart=on-failure\n\n[Install]\nWantedBy=multi-user.target\n"));
  add("/etc/ssh/sshd_config", ro("Port 22\nPermitRootLogin no\nPasswordAuthentication yes\n"));
  add("/etc/ssh/ssh_host_ed25519_key", bin(411));
  add("/etc/ssh/ssh_host_ed25519_key.pub", ro("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINoriosHostKeyPlaceholder0000000000000000000 root@norios\n"));
  add("/root/.bashrc", ro("# root shell config\nexport PS1='\\u@\\h:\\w# '\n"));
  add("/root/.profile", ro("export PATH=/usr/local/bin:/usr/bin:/bin\n"));
  // 家目录隐藏配置（桌面 / 下载 / 文稿 / 图片 是剧情目录，这里绝不放任何假文件）
  const homeFile = (t, exec) => ({ virtual: String(t).replace(/\n$/, ""), owner: user, exec: !!exec, file: null, mtime: ACCOUNT_MTIME });
  add(home + "/.bashrc", homeFile([
    "# ~/.bashrc",
    "alias ll='ls -la'",
    "alias la='ls -a'",
    "export PS1='\\u@\\h:\\w\\$ '",
  ].join("\n") + "\n"));
  add(home + "/.profile", homeFile("export PATH=/usr/local/bin:/usr/bin:/bin\n"));
  add(home + "/.bash_history", homeFile(""));
  add(home + "/.viminfo", homeFile(""));
  add(home + "/.config/norios/terminal.conf", homeFile("[terminal]\nfont = IBM Plex Mono\nfontSize = 14\n"));
  add(home + "/.config/npkm/npkm.conf", homeFile(NPMK_CONF_DEFAULT + "\n"));
  add(home + '/.local/bin/nori-run', homeFile('#!/bin/sh\nexec "$@"\n', true));
  add(home + "/.local/share/norios/history", homeFile(""));
  add(home + "/.ssh/config", homeFile("Host *\n    ServerAliveInterval 60\n    HashKnownHosts yes\n"));
  add(home + "/.ssh/known_hosts", homeFile("nas.hanyue.tech ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINoriosNasHostKeyPlaceholder00000000000000000\n"));
  add(home + "/.cache/norios/tts/cache.idx", homeFile(""));
  add("/media/cdrom/README.txt", ro("NoriOS 1.2 LTS 安装镜像\n"));
  add("/mnt/data/README.txt", ro("本地数据分区\n"));
  return out;
}
function vfsDirNode(name) {
  return { name, kind: "dir", children: new Map() };
}
function vfsLookup(root, abs) {
  let n = root;
  for (const part of abs.split("/").filter(Boolean)) {
    if (!n || n.kind !== "dir") return null;
    const c = n.children.get(part);
    if (!c) return null;
    n = c;
  }
  return n;
}
function vfsEnsureDir(root, abs) {
  let n = root;
  for (const part of abs.split("/").filter(Boolean)) {
    if (!n || n.kind !== "dir") return null;
    let c = n.children.get(part);
    if (!c) {
      c = vfsDirNode(part);
      n.children.set(part, c);
    }
    if (c.kind !== "dir") return null;
    n = c;
  }
  return n;
}
function vfsPutFile(root, abs, data) {
  const parts = abs.split("/").filter(Boolean);
  if (parts.length === 0) return;
  const name = parts.pop();
  const parent = vfsEnsureDir(root, "/" + parts.join("/"));
  if (!parent) return;
  parent.children.set(name, { name, kind: "file", ...data });
}
function vfsParent(root, abs) {
  const parts = abs.split("/").filter(Boolean);
  const name = parts.pop();
  const parent = vfsLookup(root, "/" + parts.join("/"));
  return name && parent && parent.kind === "dir" ? { parent, name } : null;
}
function vfsRemoveNode(root, abs) {
  const r = vfsParent(root, abs);
  if (r) r.parent.children.delete(r.name);
}
function artifactUnixPath(f, e) {
  const { user } = vfsIdent(e);
  const home = "/home/" + user;
  const fpRaw = String(f.folderPath || "文稿").replace(/^\/+/, "").replace(/\/+$/, "");
  let base;
  if (fpRaw === ARCHIVE_FOLDER || fpRaw.startsWith(ARCHIVE_FOLDER + "/")) {
    const rest = fpRaw.slice(ARCHIVE_FOLDER.length).replace(/^\/+/, "");
    base = rest ? ARCHIVE_MOUNT + "/" + rest : ARCHIVE_MOUNT;
  } else if (HOME_FOLDERS.some((d) => fpRaw === d || fpRaw.startsWith(d + "/"))) base = home + "/" + fpRaw;
  else base = home + "/文稿/" + fpRaw;
  return base + "/" + f.name;
}
function vfsNodeBytes(node) {
  if (!node || node.kind !== "file") return 0;
  if (typeof node.sizeBytes === "number" && node.sizeBytes > 0) return node.sizeBytes;
  if (node.file) {
    if (typeof node.file.sizeBytes === "number" && node.file.sizeBytes > 0) return node.file.sizeBytes;
    if (typeof node.file.content === "string") return node.file.content.length;
    return 0;
  }
  return typeof node.virtual === "string" ? node.virtual.length : 0;
}
function buildUnixTree(artifacts, e) {
  const { user } = vfsIdent(e);
  const root = vfsDirNode("/");
  for (const d of UNIX_ROOT_DIRS) root.children.set(d, vfsDirNode(d));
  for (const p of UNIX_SKELETON_DIRS) vfsEnsureDir(root, p);
  const home = "/home/" + user;
  vfsEnsureDir(root, home);
  for (const d of HOME_FOLDERS) vfsEnsureDir(root, home + "/" + d);
  vfsEnsureDir(root, ARCHIVE_MOUNT);
  for (const [path, content] of Object.entries(unixStaticFiles(e)))
    vfsPutFile(root, path, { virtual: content.replace(/\n$/, ""), owner: "root", exec: false, file: null });
  for (const [path, val] of Object.entries(unixSkeletonFiles(e))) {
    if (vfsLookup(root, path)) continue;
    vfsPutFile(root, path, val);
  }
  for (const f of artifacts || []) {
    if (!f || !f.name) continue;
    const path = artifactUnixPath(f, e);
    const inArchive = path === ARCHIVE_MOUNT || path.startsWith(ARCHIVE_MOUNT + "/");
    vfsPutFile(root, path, {
      file: f,
      virtual: null,
      owner: inArchive ? user : user,
      exec: inArchive && /\.exe$/i.test(f.name),
    });
  }
  for (const p of vfsOverlay.removed) vfsRemoveNode(root, p);
  const removed = [...vfsOverlay.removed];
  const underRemoved = (p) => removed.some((r) => p === r || p.startsWith(r + "/"));
  hydrateFishFnsOverlay(e);
  for (const p of vfsOverlay.dirs) {
    if (underRemoved(p)) continue;
    const dn = vfsEnsureDir(root, p);
    if (dn) dn.mtime = new Date().toISOString();
  }
  for (const [p, val] of vfsOverlay.files) {
    if (underRemoved(p)) continue;
    vfsPutFile(root, p, { ...val, file: val.file || null, exec: !!val.exec });
  }
  return root;
}
function vfsParseMtime(v) {
  if (v == null || v === "") return null;
  const d = typeof v === "number" ? new Date(v) : new Date(v);
  return isNaN(d.getTime()) ? null : d;
}
function vfsNodeMtime(node) {
  if (!node) return null;
  if (node.kind === "dir") {
    let best = null;
    for (const c of node.children.values()) {
      const m = vfsNodeMtime(c);
      if (m && (!best || m > best)) best = m;
    }
    return best;
  }
  if (node.file) return vfsParseMtime(node.file.modifiedAt);
  return vfsParseMtime(node.mtime || SYSTEM_MTIME);
}
function vfsEntry(node, parentAbs) {
  if (node.kind === "dir")
    return { name: node.name, kind: "dir", owner: node.owner || "root", perms: "drwxr-xr-x", size: "-", bytes: 0, mtime: vfsNodeMtime(node) };
  const bytes = vfsNodeBytes(node);
  return {
    name: node.name,
    kind: "file",
    owner: node.owner || "root",
    perms: node.exec ? "-rwxr-xr-x" : "-rw-r--r--",
    size: humanSize(bytes || 512),
    bytes,
    exec: !!node.exec,
    locked: !!node.file && fileLocked(node.file),
    mtime: vfsNodeMtime(node),
  };
}
function vfsWritePerm(e, abs, node) {
  if (abs === "/") return "Permission denied";
  if (abs === ARCHIVE_MOUNT || abs.startsWith(ARCHIVE_MOUNT + "/")) return WRITE_DENIED_MSG;
  for (const ro of ["/proc", "/sys", "/dev", "/boot"])
    if (abs === ro || abs.startsWith(ro + "/")) return WRITE_DENIED_MSG;
  const who = vfsWho(e);
  if (abs === "/etc" || abs.startsWith("/etc/")) return who === "root" ? null : "Permission denied";
  if (abs === "/root" || abs.startsWith("/root/")) return who === "root" ? null : "Permission denied";
  if (abs.startsWith("/home/")) {
    const homeUser = abs.split("/")[2];
    if (homeUser && homeUser !== who && who !== "root") return "Permission denied";
  }
  if (node && node.owner && node.owner !== who && who !== "root") return "Permission denied";
  return null;
}
function M(e, s) {
  async function tree() {
    return buildUnixTree(await e(), s);
  }
  function mountBlocked(abs) {
    return (abs === ARCHIVE_MOUNT || abs.startsWith(ARCHIVE_MOUNT + "/")) && !(s.getQfrInstalled && s.getQfrInstalled())
      ? UNKNOWN_FS_ERROR
      : null;
  }
  async function list(r) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    const n = vfsLookup(root, abs);
    if (!n) return { ok: false, error: "没有那个文件或目录" };
    if (n.kind !== "dir") return { ok: false, error: "不是目录" };
    const entries = [...n.children.values()].map((c) => vfsEntry(c, abs));
    return { ok: true, entries };
  }
  async function stat(r) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    const n = vfsLookup(root, abs);
    if (!n) return { ok: false, error: "没有那个文件或目录" };
    if (n.kind === "dir") return { ok: true, kind: "dir", node: n, abs };
    return { ok: true, kind: "file", node: n, abs, locked: !!n.file && fileLocked(n.file) };
  }
  async function readText(r) {
    const st = await stat(r);
    if (!st.ok) return st;
    if (st.kind !== "file") return { ok: false, error: "是一个目录" };
    if (st.locked) return { ok: false, error: READ_DENIED_MSG };
    const n = st.node;
    if (typeof n.virtual === "string") return { ok: true, text: n.virtual.replace(/\n$/, "") };
    if (!n.file || n.file.kind !== "text") return { ok: false, error: "二进制文件，请用 open 打开" };
    return { ok: true, text: (n.file.content || "").replace(/\n$/, "") };
  }
  async function writeText(r, text) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    const n = vfsLookup(root, abs);
    if (n && n.kind === "dir") return { ok: false, error: "是一个目录" };
    const perm = vfsWritePerm(s, abs, n);
    if (perm) return { ok: false, error: perm };
    if (!n && !vfsParent(root, abs)) return { ok: false, error: "没有那个文件或目录" };
    if (n && n.file && n.file.cipher && !n.virtual) return { ok: false, error: READ_DENIED_MSG };
    if (abs === "/etc/npkm.conf" && !(n && n.file)) {
      saveNpkmConf(vfsIdent(s).user, text);
      vfsOverlay.files.delete(abs);
      return { ok: true };
    }
    const bashrcOwner = /^\/home\/([^/]+)\/\.bashrc$/.exec(abs);
    if (bashrcOwner) saveAliases(bashrcOwner[1], parseAliasLines(text));
    // Q75/m08587：用 vim/nano 改 ~/.config/fish/function/<name>.fish 时回写别名表（只同步已存在的别名，避免把 app wrapper 当别名）。
    const fishOwner = /^\/home\/([^/]+)\/\.config\/fish\/function\/([^/]+)\.fish$/.exec(abs);
    if (fishOwner) {
      const fuser = fishOwner[1];
      const parsed = parseFishFunction(text);
      const existing = loadAliases(fuser);
      if (parsed && parsed.name === fishOwner[2] && Object.prototype.hasOwnProperty.call(existing, parsed.name)) {
        existing[parsed.name] = parsed.value;
        saveAliases(fuser, existing);
        const fns = loadFishFns(fuser);
        fns[parsed.name] = { value: parsed.value, description: parsed.description };
        saveFishFns(fuser, fns);
      }
    }
    vfsOverlay.files.set(abs, {
      mtime: new Date().toISOString(),
      virtual: text,
      owner: n?.owner || (abs.startsWith("/etc") ? "root" : vfsWho(s)),
      exec: !!n?.exec,
      file: n?.file || null,
    });
    return { ok: true };
  }
  async function mkdir(r, recursive) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    const perm = vfsWritePerm(s, abs, vfsLookup(root, abs));
    if (perm) return { ok: false, error: perm };
    if (vfsLookup(root, abs)) return { ok: false, error: "文件已存在" };
    if (!recursive) {
      const par = vfsParent(root, abs);
      if (!par) return { ok: false, error: "没有那个文件或目录" };
    }
    vfsOverlay.dirs.add(abs);
    return { ok: true };
  }
  async function touch(r) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    if (vfsLookup(root, abs)) return { ok: true };
    return writeText(r, "");
  }
  async function remove(r, opts) {
    opts = opts || {};
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    // Q75：只有 /tmp 与 /var 可删（VFS 层兜底，防 mv 等旁路把系统目录删掉）
    if (!(abs === "/tmp" || abs.startsWith("/tmp/") || abs === "/var" || abs.startsWith("/var/"))) {
      return { ok: false, error: FS_TIMEOUT_MSG };
    }
    const root = await tree();
    const n = vfsLookup(root, abs);
    if (!n) return opts.force ? { ok: true } : { ok: false, error: "没有那个文件或目录" };
    const perm = vfsWritePerm(s, abs, n);
    if (perm) return { ok: false, error: perm };
    if (n.kind === "dir") {
      if (!opts.recursive) {
        if (n.children.size > 0) return { ok: false, error: opts.rmdir ? "目录非空" : "是一个目录" };
      } else {
        for (const p of [...vfsOverlay.files.keys()]) if (p.startsWith(abs + "/")) vfsOverlay.files.delete(p);
        for (const p of [...vfsOverlay.dirs]) if (p === abs || p.startsWith(abs + "/")) vfsOverlay.dirs.delete(p);
      }
    }
    vfsOverlay.removed.add(abs);
    vfsOverlay.files.delete(abs);
    vfsOverlay.dirs.delete(abs);
    return { ok: true };
  }
  // 权限位（exec）落 overlay：Q80 后的 chmod 修复——之前 chmodCommand 是空壳，不改 exec，
  // 所以 ls 看不到 x 位、执行时仍报「权限不够」。
  async function chmod(r, executable) {
    const abs = B("/", r);
    const blocked = mountBlocked(abs);
    if (blocked) return { ok: false, error: blocked };
    const root = await tree();
    const n = vfsLookup(root, abs);
    if (!n) return { ok: false, error: "没有那个文件或目录" };
    if (n.kind !== "file") return { ok: false, error: "不是普通文件" };
    const perm = vfsWritePerm(s, abs, n);
    if (perm) return { ok: false, error: perm };
    vfsOverlay.files.set(abs, {
      mtime: n.mtime || new Date().toISOString(),
      virtual: typeof n.virtual === "string" ? n.virtual : null,
      owner: n.owner || vfsWho(s),
      exec: !!executable,
      file: n.file || null,
    });
    vfsOverlay.removed.delete(abs);
    return { ok: true };
  }
  async function copy(srcR, dstR, recursive) {
    const src = B("/", srcR);
    const dst = B("/", dstR);
    for (const p of [src, dst]) {
      const blocked = mountBlocked(p);
      if (blocked) return { ok: false, error: blocked };
    }
    const root = await tree();
    const sn = vfsLookup(root, src);
    if (!sn) return { ok: false, error: "没有那个文件或目录" };
    if (vfsLookup(root, dst)) return { ok: false, error: "目标已存在" };
    const perm = vfsWritePerm(s, dst, null);
    if (perm) return { ok: false, error: perm };
    const dstParent = vfsParent(root, dst);
    if (!dstParent) return { ok: false, error: "没有那个文件或目录" };
    const put = (node, path) => {
      if (node.kind === "dir") {
        vfsOverlay.dirs.add(path);
        for (const c of node.children.values()) put(c, path + "/" + c.name);
        return;
      }
      vfsOverlay.files.set(path, {
        virtual: typeof node.virtual === "string" ? node.virtual : node.file && node.file.kind === "text" ? node.file.content || "" : null,
        owner: vfsWho(s),
        exec: !!node.exec,
        file: node.file || null,
      });
      vfsOverlay.removed.delete(path);
    };
    if (sn.kind === "dir" && !recursive) return { ok: false, error: "略过目录" };
    put(sn, dst);
    return { ok: true };
  }
  return { archiveMount: ARCHIVE_MOUNT, list, stat, readText, writeText, mkdir, touch, remove, copy, chmod };
}

async function ue(e, t, r) {
  const n = [...e];
  let s = t;
  for (; s > 0 && n[s - 1] !== " ";) s -= 1;
  const o = n.slice(s, t).join(""),
    i = n.slice(0, s).join("").trim();
  // Q16：命令位也支持 ./ ../ / 前缀的路径补全（执行 ./xxx 时 Tab 能列出来）。
  if (o.startsWith("./") || o.startsWith("../") || o.startsWith("/")) {
    const c0 = o.lastIndexOf("/");
    const b0 = o.slice(0, c0 + 1);
    const S0 = o.slice(c0 + 1);
    const C0 = await r.listDir(r.resolveDir(b0));
    if (C0) {
      const u0 = C0.entries
        .filter((h) => h.name.startsWith(S0))
        .map((h) => ({ value: b0 + h.name + (h.kind === "dir" ? "/" : " "), display: h.name + (h.kind === "dir" ? "/" : "") }));
      if (u0.length > 0) return { start: s, end: t, options: u0 };
    }
  }
  if (i === "") {
    const names = [...new Set([...r.commands, ...(r.aliases ? r.aliases() : [])])];
    const h = names
      .filter((f) => f.startsWith(o))
      .sort()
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
let vfsTildeHome = "/home/nori";
function expandTilde(t) {
  if (t === "~") return vfsTildeHome;
  if (t.startsWith("~/")) return vfsTildeHome + t.slice(1);
  return t;
}
function B(e, t) {
  t = expandTilde(t);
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
    "npkm",
    "fastfetch",
    "ping",
    "ip",
    "lsblk",
    "lscpu",
    "history",
    "env",
    "which",
    "man",
    "alias",
    "unalias",
    "sudo",
    "su",
    "reboot",
    "shutdown",
    "poweroff",
    "logout",
    "bat",
    "less",
    "more",
    "head",
    "tail",
    "wc",
    "grep",
    "find",
    "tree",
    "du",
    "stat",
    "file",
    "rm",
    "rmdir",
    "mkdir",
    "touch",
    "cp",
    "mv",
    "chmod",
    "chown",
    "nano",
    "nvim",
    "vim",
    "vi",
    "mount",
    "umount",
    "blkid",
    "wine",
  ],
  me = [...H, "open", "exit"],
  pe = [...H, "download", "exit"],
  we = new Set(["ls", "cd", "cat", "open", "download", "bat", "less", "more", "head", "tail", "wc", "grep", "stat", "file", "rm", "rmdir", "mkdir", "touch", "cp", "mv", "chmod", "chown", "nano", "nvim", "vim", "vi", "umount", "blkid", "find", "tree", "du", "wine"]),
  ge = new Set(["cd"]);
function $(e, t, r) {
  vfsTildeHome = "/home/" + (e.identity || cachedIdentity).user;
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
          fs: M(D(t), e),
          cwd: e.localCwd,
          commitCwd: (s) => {
            e.localCwd = s;
          },
        }
      : (l(e, `${r}: ${HOME_MOUNT_ERROR}`), null);
}
function ye(e) {
  const t = e.session,
    r = t ? t.cwd : e.localCwd;
  const listDir = async (n) => {
    const s = e.getBinding();
    if (!s || (!t && !e.getSynced())) return null;
    const o = t ? _(T(s)) : M(D(s), e);
    try {
      const i = await o.list(n);
      return i.ok ? { entries: i.entries } : null;
    } catch {
      return null;
    }
  };
  return {
    commands: t ? pe : me,
    aliases: () => Object.keys(loadAliases(vfsIdent(e).user)),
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
  t.println("NoriOS 常用命令:");
  const extra = [
    ["systemctl", "systemd 服务管理: status|start|stop|restart|enable|disable|list-units"],
    ["journalctl", "systemd 日志: -u <unit> -n <lines> -f"],
    ["npkm", "NoriOS PacKage Manager: -Syu | -S <pkg> | -Q | -Qs <term> | -Si <pkg> | -R <pkg>"],
    ["ls / cd / pwd / tree / du / stat / file", "目录与文件信息"],
    ["cat / bat / less / more / head / tail / wc / grep / find", "查看与检索文件"],
    ["rm / rmdir / mkdir / touch / cp / mv / chmod / chown", "文件操作"],
    ["nano / vim / nvim / vi", "文本编辑器"],
    ["mount / umount / blkid / df / lsblk", "文件系统与磁盘"],
    ["wine <程序.exe>", "运行 Windows 可执行文件（NoriOS 兼容子系统）"],
    ["whoami / hostname / id / uname / date / uptime", "当前身份与系统信息"],
    ["free / ps / lscpu", "资源与进程概览"],
    ["ip [a|r] / ping <host>", "网络信息"],
    ["alias / unalias", "查看、设置、删除命令别名（alias --save 写入 ~/.config/fish/function/<名>.fish，跟随账户）"],
    ["sudo <cmd> / su [options] [-] [user|UID]", "切换用户身份"],
    ["fastfetch", "系统信息与 logo"],
    ["history / env / which / man <cmd>", "Shell 实用命令"],
  ];
  for (const [cmd, desc] of extra) t.println("  " + cmd.padEnd(40) + " - " + desc);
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
const SSH_USAGE_LINES = [
  "基础用法:",
  "ssh 主机",
  "完整用法: ssh [-46AaCfGgKkMNnqsTtVvXxYyZ] [-B bind_interface] [-b bind_address]",
  "           [-c cipher_spec] [-D [bind_address:]port] [-E log_file]",
  "           [-e escape_char] [-F configfile] [-I pkcs11] [-i identity_file]",
  "           [-J destination] [-L address] [-l login_name] [-m mac_spec]",
  "           [-O ctl_cmd] [-o option] [-P tag] [-p port] [-R address]",
  "           [-S ctl_path] [-W host:port] [-w local_tun[:remote_tun]]",
  "           destination [command [argument ...]]",
  "       ssh [-Q query_option]",
];
async function ke(e, t) {
  const { editor: r } = e,
    { user: o, host: i } = parseSshArgs(t);
  if (!i) {
    for (const line of SSH_USAGE_LINES) r.println(line);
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
function lsDate(entry, h) {
  const mt = entry && entry.mtime;
  if (mt) {
    const d = mt instanceof Date ? mt : new Date(mt);
    if (!isNaN(d.getTime())) {
      const day = String(d.getDate()).padStart(2, "0");
      const month = (d.getMonth() + 1) + "月";
      const hh = String(d.getHours()).padStart(2, "0");
      const mm = String(d.getMinutes()).padStart(2, "0");
      return day + " " + month + " " + hh + ":" + mm;
    }
  }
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
    perms = entry.perms || "drwxr-xr-x";
    size = "-";
    nameCol = "\x1B[1;34m";
  } else {
    const exe = entry.exec !== undefined ? entry.exec : /\.(sh|run|bin|AppImage)$/i.test(entry.name) || h % 9 === 0;
    perms = entry.perms || (exe ? "-rwxr-xr-x" : "-rw-r--r--");
    size = entry.size || humanSize(512 + (h % (2 * 1024 * 1024)));
    nameCol = exe ? "\x1B[1;32m" : "";
  }
  const name = isDir ? `${entry.name}/` : entry.name;
  const who = entry.owner || owner;
  return `${colorPerms(perms)} ${size.padStart(5)} \x1B[1;33m${who}\x1B[0m \x1B[34m${lsDate(entry, h)}\x1B[0m ${nameCol}${name}\x1B[0m`;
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
    const showAll = t.some((a) => /^-[a-zA-Z]*a/.test(a));
    const sorted = [...i.entries].filter((a) => showAll || !a.name.startsWith(".")).sort((a, b) =>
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
    for (const c of a.text.split("\n")) r.println(c);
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
    l(e, `open: ${HOME_MOUNT_ERROR}`);
    return;
  }
  const s = e.getBinding();
  if (!s) {
    l(e, e.t("terminal.notReady", { cmd: "open" }));
    return;
  }
  const o = M(D(s), e),
    i = B(e.localCwd, n);
  try {
    const a = await o.stat(i);
    if (!a.ok) {
      l(e, e.t("terminal.open.noSuchFile", { path: i }));
      return;
    }
    if (a.kind !== "file") {
      l(e, `open: ${i}: 是一个目录`);
      return;
    }
    if (a.locked) {
      l(e, `open: ${i}: ${READ_DENIED_MSG}`);
      return;
    }
    if (!a.node.file || !a.node.file.id) {
      l(e, `open: ${i}: 不是可预览的文件`);
      return;
    }
    (r.println(e.t("terminal.open.opening", { name: a.node.name })), e.launchPreview(a.node.file.id));
  } catch {
    l(e, e.t("terminal.open.noSuchFile", { path: i }));
  }
}
async function downloadBar(r, bytes) {
  const sleep = (ms) => new Promise((res) => setTimeout(res, ms));
  const width = 28;
  const frames = 26;
  // Q16：按文件大小决定速度——小文件走 MB/s（别一律 40~85 GiB/s），大文件仍是 GiB/s。
  const known = Number(bytes) > 0;
  let unit = "GiB";
  let sizeVal = 0;
  let speedVal = 0;
  let seconds = 0;
  if (known && bytes < 100 * 1024 * 1024) {
    unit = "MB";
    sizeVal = bytes / (1024 * 1024);
    seconds = Math.min(1.1, Math.max(0.35, 0.25 + Math.random() * 0.5));
    speedVal = sizeVal / seconds;
  } else {
    seconds = 1.3 + Math.random() * 0.8;
    const speed = 40 + Math.random() * 45;
    sizeVal = known ? bytes / (1024 * 1024 * 1024) : speed * seconds;
    speedVal = speed;
    if (known && Math.abs(sizeVal / seconds - speed) > 1e-6) seconds = Math.min(2.6, Math.max(0.8, sizeVal / speed));
    speedVal = sizeVal / seconds;
  }
  const step = (seconds * 1000) / frames;
  for (let f = 0; f <= frames; f += 1) {
    const pct = f / frames;
    const filled = Math.max(0, Math.min(width, Math.round(width * pct)));
    const bar = "#".repeat(filled) + "-".repeat(width - filled);
    const line = "  [" + bar + "] " + String(Math.round(pct * 100)).padStart(3) + "%  " + (sizeVal * pct).toFixed(1) + "/" + sizeVal.toFixed(1) + " " + unit + "  " + (pct > 0 ? speedVal.toFixed(1) : "0.0") + " " + unit + "/s";
    r.print(String.fromCharCode(13) + line);
    await sleep(step);
  }
  r.print(String.fromCharCode(13) + String.fromCharCode(10));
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
  let fileBytes = 0;
  try {
    const st = await M(D(o), e).stat(i);
    if (st && st.ok && st.node) fileBytes = vfsNodeBytes(st.node);
  } catch {}
  await downloadBar(r, fileBytes);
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
function homeDirOf(user) {
  return user === "root" ? "/root" : "/home/" + user;
}
/** Q75：cwd 落在当前身份的家目录下时缩写为 ~（只在 /root 与 /home/<user> 精确匹配时缩写）。 */
function tildeCwd(cwd, user) {
  const c = String(cwd || "/");
  const home = homeDirOf(user);
  if (c === home) return "~";
  if (c.startsWith(home + "/")) return "~" + c.slice(home.length);
  return c;
}
function promptOf(e) {
  const ident = e.identity || cachedIdentity;
  const host = e.session ? e.session.host : ident.hostname;
  const cwd = e.session ? e.session.cwd : e.localCwd;
  if (e.elevated) {
    const u = e.elevatedUser || "root";
    const d = tildeCwd(cwd, u);
    return `${ANSI.gold}${u}@${host}${ANSI.reset}${ANSI.gold}: ${d} # ${ANSI.reset}`;
  }
  const user = e.session ? e.session.user : ident.user;
  const d = tildeCwd(cwd, user);
  return `${ANSI.green}${user}${ANSI.reset}@${ANSI.blue}${host}${ANSI.reset}: ${ANSI.cyan}${d}${ANSI.reset} > `;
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
const MANPAGES = {
  su: { name: "切换用户身份或以其身份执行命令", synopsis: ["su [options] [-] [user|UID [argument...]]"], desc: ["若未指定 user，默认切换为 root。", "- / -l / --login   以登录 shell 启动", "-c / --command    以目标用户执行一条命令", "-s / --shell      指定 shell", "-m / -p           保留环境变量"] },
  wine: { name: "运行 Windows 可执行文件（NoriOS 兼容子系统）", synopsis: ["wine [options] program.exe [arguments...]"], desc: ["兼容子系统把 .exe 当作本地程序运行：wine /mnt/RSRCH-COLD-VOL/接入控制台.exe", "--version 显示版本；.exe 需要可执行许可"] },
  npkm: { name: "NoriOS PacKage Manager", synopsis: ["npkm <operation> [...targets...]"], desc: ["-Syu 同步数据库并升级；-S <pkg> 安装；-Ss 搜索；-Si 信息；-Q 查询；-R 卸载", "配置文件 /etc/npkm.conf，仓库配置 /etc/npkm.d/", "需要 root 权限：非 root 执行会报「非 root (根用户) 无法执行指定操作。」，用 sudo npkm ..."] },
  vim: { name: "Vi IMproved，程序文本编辑器", synopsis: ["vim [options] [file...]"], desc: [":w 写入；:wq 保存并退出；:q! 强制退出；:wq! 强制写入", "i 进入插入模式，Esc 返回普通模式"] },
  nvim: { name: "Neovim，Vim 的现代重构版", synopsis: ["nvim [options] [file...]"], desc: ["与 vim 用法一致"] },
  nano: { name: "Nano 小型文本编辑器", synopsis: ["nano [options] [file...]"], desc: ["Ctrl+O 写入，Ctrl+X 退出"] },
  vi: { name: "Vi 文本编辑器", synopsis: ["vi [options] [file...]"], desc: ["vim 的经典别名"] },
  ls: { name: "列出目录内容", synopsis: ["ls [options] [path...]"], desc: ["-a 显示隐藏文件，-l 长格式"] },
  cat: { name: "连接并输出文件内容", synopsis: ["cat [options] [file...]"], desc: ["逐行输出文件内容"] },
  bat: { name: "带行号与高亮的 cat", synopsis: ["bat [options] [file...]"], desc: ["输出带行号的文本内容"] },
  rm: { name: "删除文件或目录", synopsis: ["rm [options] file..."], desc: ["-r 递归删除目录，-f 忽略不存在的文件，-d 删除空目录"] },
  mkdir: { name: "创建目录", synopsis: ["mkdir [options] directory..."], desc: ["-p 递归创建父目录"] },
  touch: { name: "创建空文件或更新时间戳", synopsis: ["touch [options] file..."], desc: ["文件不存在时创建空文件"] },
  mount: { name: "挂载文件系统", synopsis: ["mount [options] [device|label] [dir]"], desc: ["无参数时列出已挂载文件系统"] },
  umount: { name: "卸载文件系统", synopsis: ["umount [options] dir"], desc: [] },
  blkid: { name: "查看块设备的 UUID 与文件系统类型", synopsis: ["blkid [options] [device]"], desc: [] },
  df: { name: "报告文件系统磁盘空间使用", synopsis: ["df [options]"], desc: [] },
  lsblk: { name: "列出块设备", synopsis: ["lsblk [options]"], desc: [] },
  chmod: { name: "修改文件权限", synopsis: ["chmod [options] mode file..."], desc: ["归档区为只读文件系统，拒绝写入"] },
  chown: { name: "修改文件所有者", synopsis: ["chown [options] owner file..."], desc: [] },
  cd: { name: "切换当前目录", synopsis: ["cd [dir]"], desc: [] },
  pwd: { name: "显示当前目录", synopsis: ["pwd"], desc: [] },
  grep: { name: "输出匹配模式的行", synopsis: ["grep [options] pattern [file...]"], desc: ["-i 忽略大小写，-n 显示行号，-v 反向匹配，-r 递归"] },
  find: { name: "在目录树中查找文件", synopsis: ["find [path] [options]"], desc: ["-name 按名称匹配"] },
};
const sleepMs = (ms) => new Promise((res) => setTimeout(res, ms));
async function npkmCandy(r, width) {
  const total = Math.max(20, width || 36);
  for (let i = 0; i <= total; i += 1) {
    const bar = "-".repeat(i) + "C" + " ".repeat(total - i);
    r.print("\r " + bar + " " + Math.round((i / total) * 100) + "%");
    await sleepMs(45);
  }
  r.println("");
}
async function runNpkm(e, args) {
  const r = e.editor;
  // 用户 m08745：npkm 需要 root 权限，非 root 直接报错（sudo npkm ... 走 sudoCommand 临时提权）。
  if (!e.elevated) {
    r.println("非 root (根用户) 无法执行指定操作。");
    return;
  }
  const flag = args.find((a) => a.startsWith("-")) || "";
  const target = args.filter((a) => !a.startsWith("-"))[0];
  const noconfirm = args.includes("--noconfirm");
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
      r.println("extra/" + p + " 1.2.0-1 [installed]");
      r.println("    " + p + " — NoriOS 软件包");
    }
    if (hits.length === 0) r.println("error: no targets found");
    return;
  }
  if (flag.startsWith("-Si")) {
    if (!target) {
      r.println("error: no targets specified (use -h for help)");
      return;
    }
    r.println("Repository      : extra");
    r.println("Name            : " + target);
    r.println("Version         : 1.2.0-1");
    r.println("Description     : " + target + " — NoriOS 软件包");
    r.println("Platform        : x86_64");
    r.println("Download Size   : 4.82 MiB");
    r.println("Installed Size  : 18.42 MiB");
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
    let proceed = true;
    if (noconfirm) r.println(":: Proceed with installation? [Y/n] y");
    else {
      const raw = await r.read(":: Proceed with installation? [Y/n] ");
      if (raw === null) {
        r.println("");
        r.println(":: 已取消安装。");
        return;
      }
      const ans = raw.trim().toLowerCase();
      proceed = !(ans === "n" || ans === "no");
    }
    if (!proceed) {
      r.println(":: 已取消安装。");
      return;
    }
    r.println(":: Retrieving packages...");
    r.println(target + "-1.2.0-1-x86_64 downloading...");
    if (npkmILoveCandy(e)) await npkmCandy(r, 36);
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
      for (const p of list) r.println(p + " 1.2.0-1");
      return;
    }
    if (target) r.println(target + " 1.2.0-1");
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
    let proceed = true;
    if (!noconfirm) {
      const raw = await r.read(":: Do you want to remove these packages? [Y/n] ");
      if (raw === null) {
        r.println("");
        r.println(":: 已取消卸载。");
        return;
      }
      const ans = raw.trim().toLowerCase();
      proceed = !(ans === "n" || ans === "no");
    } else r.println(":: Do you want to remove these packages? [Y/n] y");
    if (!proceed) {
      r.println(":: 已取消卸载。");
      return;
    }
    r.println(":: Processing package changes...");
    r.println("removing " + target + "...");
    return;
  }
  r.println("usage: npkm <operation> [...operation targets...]");
  r.println("operations:");
  r.println("    npkm {-S --sync} [options] [package(s)]");
  r.println("    npkm {-Q --query} [options] [package(s)]");
  r.println("    npkm {-R --remove} [options] [package(s)]");
  r.println("use npkm -h for more information");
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
      if (e.elevated || user === "root") r.println("uid=0(root) gid=0(root) groups=0(root)");
      else r.println(`uid=1000(${user}) gid=1000(${user}) groups=1000(${user}),998(wheel)`);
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
    case "df": {
      const qfr = !!(e.getQfrInstalled && e.getQfrInstalled());
      r.println("Filesystem      Size  Used Avail Use% Mounted on");
      r.println("/dev/nvme0n1p2  " + TOY.diskTiB + "T   21T   46T  32% /");
      r.println("/dev/nvme0n1p2  " + TOY.diskTiB + "T   21T   46T  32% /home");
      r.println("/dev/nvme0n1p1  512M  320M  192M  63% /boot");
      if (qfr) r.println("RSRCH-COLD-VOL   64T   41T   23T  64% /mnt/RSRCH-COLD-VOL");
      return true;
    }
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
    case "npkm":
      await runNpkm(e, args);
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
    case "lsblk": {
      const qfr = !!(e.getQfrInstalled && e.getQfrInstalled());
      const lines = [
        "NAME        MAJ:MIN RM   SIZE RO TYPE MOUNTPOINTS",
        "nvme0n1     259:0    0  68.0T  0 disk",
        "├─nvme0n1p1 259:1    0   512M  0 part /boot",
        "└─nvme0n1p2 259:2    0  68.0T  0 part /home",
        "nvme1n1     259:3    0  64.0T  0 disk",
      ];
      lines.push(qfr ? "└─nvme1n1p1 259:4    0  64.0T  0 part /mnt/RSRCH-COLD-VOL" : "└─nvme1n1p1 259:4    0  64.0T  0 part");
      r.println(lines.join("\n"));
      return true;
    }
    case "lscpu":
      r.println(
        [
          "Platform:                 x86_64",
          "  CPU op-mode(s):         32-bit, 64-bit",
          "  Byte Order:             Little Endian",
          `CPU(s):                   ${TOY.threads}`,
          `  On-line CPU(s) list:    0-${TOY.threads - 1}`,
          "  Vendor ID:              BMD",
          `  Model name:             ${TOY.cpu}`,
          "    CPU family:           26",
          "    Model:                2",
          "    Thread(s) per core:   2",
          `    Core(s) per socket:   ${TOY.cores / 2}`,
          "    Socket(s):            2",
          "    CPU max MHz:          4500.0000",
          "    Virtualization:       BMD-V",
          "Caches (sum of all):",
          "  L1d:                    16 GiB (256 instances)",
          "  L2:                     128 GiB (256 instances)",
          "  L3:                     512 GiB (16 instances)",
        ].join("\n"),
      );
      return true;
    case "history": {
      const items = ["ls", "cd /", "cat /etc/os-release", "uname -a", "free -h", "df -h", "systemctl status nori-backend", "journalctl -u nori-backend -n 20", "npkm -Syu", "nori-backend --status"];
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
      const page = MANPAGES[target];
      if (!page) {
        r.println("No manual entry for " + target);
        return true;
      }
      r.println(target.toUpperCase() + "(1)                       User Commands                       " + target.toUpperCase() + "(1)");
      r.println("");
      r.println("NAME");
      r.println("       " + target + " - " + page.name);
      r.println("");
      r.println("SYNOPSIS");
      for (const line of page.synopsis) r.println("       " + line);
      r.println("");
      r.println("DESCRIPTION");
      for (const line of page.desc) r.println("       " + line);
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
        "Packages: 1337 (npkm)",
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
        r.println("（需要 root 权限）");
      } else {
        r.println(cmd + ": 正在通知 systemd 切换目标...");
        if (!(await fakeWait(1500))) return true;
        r.println(cmd + ": " + SYS_NO_RESPONSE_MSG + "（systemd 总线无响应）");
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
      // Q75：sudo 免密——不再打印 [sudo] password for <user>: ********，直接提权。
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
  const r = e.editor;
  const ident = e.identity || cachedIdentity;
  const whoBefore = e.elevated ? e.elevatedUser || "root" : ident.user;
  let login = false;
  let cmdStr = null;
  let target = null;
  let endOpts = false;
  for (let i = 0; i < a.length; i += 1) {
    const x = a[i];
    if (!endOpts && x === "--") { endOpts = true; continue; }
    if (!endOpts && (x === "-" || x === "-l" || x === "--login")) { login = true; continue; }
    if (!endOpts && x === "-c") { cmdStr = a[i + 1] !== undefined ? a[i + 1] : ""; i += 1; continue; }
    if (!endOpts && x.indexOf("--command=") === 0) { cmdStr = x.slice(10); continue; }
    if (!endOpts && (x === "-s" || x === "--shell" || x === "-g" || x === "--group" || x === "-G" || x === "-w")) { i += 1; continue; }
    if (!endOpts && (x === "-m" || x === "-p" || x === "--preserve-environment")) continue;
    if (!endOpts && (x === "-h" || x === "--help")) {
      r.println("用法：su [选项] [-] [用户|UID [参数...]]");
      r.println("");
      r.println("选项：");
      r.println("  -c, --command <命令>            以目标用户执行命令");
      r.println("  -l, --login                     以登录 shell 启动");
      r.println("  -m, -p, --preserve-environment  保留环境变量");
      r.println("  -s, --shell <shell>             指定 shell");
      r.println("  -, --                           结束选项");
      return;
    }
    if (!endOpts && (x === "-V" || x === "--version")) { r.println("su (util-linux) 2.40.2"); return; }
    if (!endOpts && x.length > 1 && x.charAt(0) === "-") {
      if (x.indexOf("--") === 0) { r.println("su: 无法识别的选项 " + x); return; }
      r.println("su: 无效选项 -- " + String.fromCharCode(39) + x.charAt(1) + String.fromCharCode(39));
      return;
    }
    if (!target) target = x;
  }
  const spec = target || "root";
  let acct = null;
  if (spec === "root" || spec === "0") acct = { name: "root", home: "/root" };
  else if (spec === ident.user || spec === "1000") acct = { name: ident.user, home: "/home/" + ident.user };
  if (!acct) { l(e, "su: 用户 " + spec + " 不存在"); return; }
  if (acct.name === whoBefore && !login && !cmdStr) {
    r.println("您已经以 " + acct.name + " 身份运行。");
    return;
  }
  // G16（用户卡片答复）：su 只用于切换用户，不是提权工具——切到 root 一律认证失败，提权走 sudo。
  if (acct.name === "root") {
    if (!(await fakeWait(700))) return;
    r.println("su: 认证失败");
    return;
  }
  const prev = { elevated: e.elevated, elevatedUser: e.elevatedUser, localCwd: e.localCwd };
  const apply = () => {
    e.elevated = false;
    e.elevatedUser = null;
    if (login) e.localCwd = acct.home;
  };
  if (cmdStr) {
    apply();
    if (cmdStr.trim()) await Fe(e, cmdStr);
    e.elevated = prev.elevated;
    e.elevatedUser = prev.elevatedUser;
    e.localCwd = prev.localCwd;
    return;
  }
  apply();
  e._suReturn = prev;
  r.println("已切换为 " + acct.name + "。输入 exit 返回。");
}
function needBinding(e, cmd) {
  const b = e.getBinding();
  if (!b) {
    l(e, e.t("terminal.notReady", { cmd }));
    return null;
  }
  return b;
}
async function viewCommand(e, cmd, args) {
  const { editor: r } = e;
  let n = cmd === "head" || cmd === "tail" ? 10 : 0;
  const files = [];
  for (let i = 0; i < args.length; i += 1) {
    const a = args[i];
    if (a === "-n") { n = parseInt(args[i + 1] || "10", 10); i += 1; continue; }
    if (/^-d+$/.test(a)) { n = parseInt(a.slice(1), 10); continue; }
    if (a.startsWith("-")) continue;
    files.push(a);
  }
  const target = files[0];
  if (!target) { l(e, "usage: " + cmd + " <file>"); return true; }
  const b = needBinding(e, cmd); if (!b) return true;
  const ctx = $(e, b, cmd); if (!ctx) return true;
  const abs = B(ctx.cwd, target);
  const rd = await ctx.fs.readText(abs);
  if (!rd.ok) { l(e, cmd + ": " + abs + ": " + (rd.error || "没有那个文件或目录")); return true; }
  let lines = rd.text.split("\n");
  if ((cmd === "head" || cmd === "tail") && n > 0) lines = cmd === "head" ? lines.slice(0, n) : lines.slice(-n);
  for (let i = 0; i < lines.length; i += 1) {
    if (cmd === "bat") r.println(ANSI.reset + String(i + 1).padStart(5) + "  " + ANSI.reset + lines[i]);
    else r.println(lines[i]);
  }
  return true;
}
async function wcCommand(e, args) {
  const { editor: r } = e;
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) { l(e, "usage: wc <file>"); return true; }
  const b = needBinding(e, "wc"); if (!b) return true;
  const ctx = $(e, b, "wc"); if (!ctx) return true;
  const abs = B(ctx.cwd, target);
  const rd = await ctx.fs.readText(abs);
  if (!rd.ok) { l(e, "wc: " + abs + ": " + (rd.error || "没有那个文件或目录")); return true; }
  const lines = rd.text.split("\n").length;
  const words = rd.text.trim() ? rd.text.trim().split(/\s+/).length : 0;
  r.println(String(lines).padStart(7) + String(words).padStart(8) + String(rd.text.length).padStart(8) + " " + abs);
  return true;
}
async function grepCommand(e, args) {
  const { editor: r } = e;
  let icase = false, num = false, inv = false;
  const files = [];
  for (const a of args) {
    if (a === "-n") num = true;
    else if (a === "-i") icase = true;
    else if (a === "-v") inv = true;
    else if (a.startsWith("-")) {}
    else files.push(a);
  }
  const pat = files.shift();
  if (!pat) { l(e, "usage: grep [options] pattern [file...]"); return true; }
  let re;
  try { re = new RegExp(pat, icase ? "i" : ""); } catch { l(e, "grep: 正则表达式无效"); return true; }
  const b = needBinding(e, "grep"); if (!b) return true;
  const ctx = $(e, b, "grep"); if (!ctx) return true;
  if (files.length === 0) files.push(".");
  for (const f of files) {
    const abs = B(ctx.cwd, f);
    const rd = await ctx.fs.readText(abs);
    if (!rd.ok) { l(e, "grep: " + abs + ": " + (rd.error || "没有那个文件或目录")); continue; }
    rd.text.split("\n").forEach((line, i) => {
      const hit = re.test(line);
      if (hit !== inv) r.println((files.length > 1 ? abs + ":" : "") + (num ? (i + 1) + ":" : "") + line);
    });
  }
  return true;
}
async function findCommand(e, args) {
  const { editor: r } = e;
  let start = ".";
  let name = null;
  for (let i = 0; i < args.length; i += 1) {
    const a = args[i];
    if (a === "-name") { name = args[i + 1] || ""; i += 1; continue; }
    if (a.startsWith("-")) continue;
    start = a;
  }
  const b = needBinding(e, "find"); if (!b) return true;
  const ctx = $(e, b, "find"); if (!ctx) return true;
  const root = B(ctx.cwd, start);
  const st = await ctx.fs.stat(root);
  if (!st.ok) { l(e, "find: " + root + ": " + (st.error || "没有那个文件或目录")); return true; }
  let re = null;
  if (name) {
    const glob = name.replace(/[.+^${}()|[]\]/g, "\$&").replace(/\*/g, ".*").replace(/\?/g, ".");
    re = new RegExp("^" + glob + "$");
  }
  const walk = async (abs) => {
    const ls = await ctx.fs.list(abs);
    if (!ls.ok) return;
    for (const ent of ls.entries) {
      const child = abs === "/" ? "/" + ent.name : abs + "/" + ent.name;
      if (!re || re.test(ent.name)) r.println(child);
      if (ent.kind === "dir") await walk(child);
    }
  };
  if (!re || re.test(root.split("/").filter(Boolean).pop() || "/")) r.println(root);
  await walk(root);
  return true;
}
async function treeCommand(e, args) {
  const { editor: r } = e;
  const start = args.find((a) => !a.startsWith("-")) || ".";
  const b = needBinding(e, "tree"); if (!b) return true;
  const ctx = $(e, b, "tree"); if (!ctx) return true;
  const abs = B(ctx.cwd, start);
  let dirs = 0, files = 0;
  const walk = async (p, prefix) => {
    const ls = await ctx.fs.list(p);
    if (!ls.ok) return;
    const ents = ls.entries;
    for (let i = 0; i < ents.length; i += 1) {
      const ent = ents[i];
      const last = i === ents.length - 1;
      r.println(prefix + (last ? "└── " : "├── ") + ent.name + (ent.kind === "dir" ? "/" : ""));
      if (ent.kind === "dir") { dirs += 1; await walk(p === "/" ? "/" + ent.name : p + "/" + ent.name, prefix + (last ? "    " : "│   ")); }
      else files += 1;
    }
  };
  r.println(abs);
  await walk(abs, "");
  r.println("");
  r.println(dirs + " directories, " + files + " files");
  return true;
}
async function duCommand(e, args) {
  const { editor: r } = e;
  const start = args.find((a) => !a.startsWith("-")) || ".";
  const b = needBinding(e, "du"); if (!b) return true;
  const ctx = $(e, b, "du"); if (!ctx) return true;
  const abs = B(ctx.cwd, start);
  let total = 0;
  const walk = async (p) => {
    const ls = await ctx.fs.list(p);
    if (!ls.ok) return;
    for (const ent of ls.entries) {
      if (ent.kind === "dir") await walk(p === "/" ? "/" + ent.name : p + "/" + ent.name);
      else total += ent.bytes || 0;
    }
  };
  const st = await ctx.fs.stat(abs);
  if (!st.ok) { l(e, "du: " + abs + ": " + (st.error || "没有那个文件或目录")); return true; }
  if (st.kind === "dir") await walk(abs);
  else total = vfsNodeBytes(st.node);
  r.println(humanSize(total) + "	" + abs);
  return true;
}
async function statCommand(e, args) {
  const { editor: r } = e;
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) { l(e, "usage: stat <file>"); return true; }
  const b = needBinding(e, "stat"); if (!b) return true;
  const ctx = $(e, b, "stat"); if (!ctx) return true;
  const abs = B(ctx.cwd, target);
  const a = await ctx.fs.stat(abs);
  if (!a.ok) { l(e, "stat: " + abs + ": " + (a.error || "没有那个文件或目录")); return true; }
  const isDir = a.kind === "dir";
  r.println("  File: " + abs);
  r.println("  Size: " + (isDir ? 4096 : vfsNodeBytes(a.node)) + "	Type: " + (isDir ? "directory" : a.node.exec ? "executable" : "regular file"));
  r.println("Owner: " + ((a.node && a.node.owner) || "root"));
  r.println("Access: " + (isDir ? "drwxr-xr-x" : a.node.exec ? "-rwxr-xr-x" : "-rw-r--r--"));
  if (a.locked) r.println("Locked: 文件尚未解密");
  return true;
}
async function fileTypeCommand(e, args) {
  const { editor: r } = e;
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) { l(e, "usage: file <file>"); return true; }
  const b = needBinding(e, "file"); if (!b) return true;
  const ctx = $(e, b, "file"); if (!ctx) return true;
  const abs = B(ctx.cwd, target);
  const st = await ctx.fs.stat(abs);
  if (!st.ok) { l(e, "file: " + abs + ": " + (st.error || "没有那个文件或目录")); return true; }
  let desc;
  if (st.kind === "dir") desc = "directory";
  else if (st.locked) desc = "data (文件尚未解密)";
  else if (st.node.virtual) desc = "UTF-8 text";
  else if (st.node.file && st.node.file.kind === "text") desc = "UTF-8 text";
  else desc = "binary data（请用 open 打开）";
  r.println(abs + ": " + desc);
  return true;
}
async function rmCommand(e, cmd, args) {
  const { editor: r } = e;
  const flags = args.filter((a) => a.startsWith("-")).join("");
  const recursive = flags.includes("r") || flags.includes("R");
  const force = flags.includes("f");
  const rmdir = cmd === "rmdir";
  const targets = args.filter((a) => !a.startsWith("-"));
  if (targets.length === 0) { l(e, "usage: " + cmd + " [options] file..."); return true; }
  if (cmd === "rm" && isRootWipe(args)) {
    await noriReject(e);
    return true;
  }
  const b = needBinding(e, cmd); if (!b) return true;
  const ctx = $(e, b, cmd); if (!ctx) return true;
  const ident = e.identity || cachedIdentity;
  const home = "/home/" + ident.user;
  const storyDirs = HOME_FOLDERS.map((f) => home + "/" + f);
  for (const t of targets) {
    const abs = B(ctx.cwd, t);
    // Q75（用户 m08344）：任何时候只有 /tmp 与 /var 下的路径可以删；其余一律按文件系统故障阻止，
    // 不能把 /usr、/etc 这类系统目录删掉（之前只拦了 /proc /sys /dev /boot，结果用户把别处删光了）。
    if (!(abs === "/tmp" || abs.startsWith("/tmp/") || abs === "/var" || abs.startsWith("/var/"))) {
      if (!(await fakeWait(900))) return true;
      r.println(cmd + ": " + abs + ": " + FS_TIMEOUT_MSG);
      continue;
    }
    const st = await ctx.fs.stat(abs);
    const protectedDir = abs === home || abs === "/home" || abs === ARCHIVE_MOUNT
      || storyDirs.includes(abs);
    if (protectedDir || (st.ok && st.node && !st.node.virtual && st.kind !== "dir")) {
      if (!(await fakeWait(900))) return true;
      r.println(cmd + ": " + abs + ": " + FS_TIMEOUT_MSG);
      continue;
    }
    const res = await ctx.fs.remove(abs, { recursive: rmdir ? false : recursive, force, rmdir });
    if (!res.ok) l(e, cmd + ": " + abs + ": " + res.error);
  }
  return true;
}
async function noriReject(e) {
  l(e, NORI_REJECT_MSG);
  await noriSpeak(e, "这个不行。根目录不能删——那边还有你的东西，也有我的档案。想清理什么的话，告诉我是什么，我们再想办法。");
}
async function mkdirCommand(e, args) {
  const { editor: r } = e;
  const rec = args.includes("-p");
  const targets = args.filter((a) => !a.startsWith("-"));
  if (targets.length === 0) { l(e, "usage: mkdir [options] directory..."); return true; }
  const b = needBinding(e, "mkdir"); if (!b) return true;
  const ctx = $(e, b, "mkdir"); if (!ctx) return true;
  for (const t of targets) {
    const abs = B(ctx.cwd, t);
    const res = await ctx.fs.mkdir(abs, rec);
    if (!res.ok) l(e, "mkdir: " + abs + ": " + res.error);
  }
  return true;
}
async function touchCommand(e, args) {
  const { editor: r } = e;
  const targets = args.filter((a) => !a.startsWith("-"));
  if (targets.length === 0) { l(e, "usage: touch [options] file..."); return true; }
  const b = needBinding(e, "touch"); if (!b) return true;
  const ctx = $(e, b, "touch"); if (!ctx) return true;
  for (const t of targets) {
    const abs = B(ctx.cwd, t);
    const res = await ctx.fs.touch(abs);
    if (!res.ok) l(e, "touch: " + abs + ": " + res.error);
  }
  return true;
}
async function cpCommand(e, cmd, args) {
  const { editor: r } = e;
  const rec = args.includes("-r") || args.includes("-R");
  const targets = args.filter((a) => !a.startsWith("-"));
  if (targets.length < 2) { l(e, "usage: " + cmd + " [options] src dst"); return true; }
  const src = targets[0], dst = targets[1];
  const b = needBinding(e, cmd); if (!b) return true;
  const ctx = $(e, b, cmd); if (!ctx) return true;
  const sa = B(ctx.cwd, src), da = B(ctx.cwd, dst);
  const res = await ctx.fs.copy(sa, da, rec);
  if (!res.ok) { l(e, cmd + ": " + sa + " -> " + da + ": " + res.error); return true; }
  if (cmd === "mv") {
    const rm = await ctx.fs.remove(sa, { recursive: true, force: false });
    if (!rm.ok) l(e, "mv: " + sa + ": " + rm.error);
  }
  return true;
}
// chmod 模式解析：返回「最终是否可执行」；null = 模式无效。
// VFS 只存一个 exec 位（ls 渲染固定 rwxr-xr-x / rw-r--r--），八进制值与符号模式都按真实语义折叠到这一位。
function chmodParseExec(mode, curExec) {
  if (/^[0-7]{3,4}$/.test(mode)) return (parseInt(mode.slice(-3), 8) & 0o111) !== 0;
  let bits = curExec ? 0o755 : 0o644;
  let any = false;
  for (const clause of String(mode).split(",")) {
    const m = /^([ugoa]*)([+\-=])([rwxXst]*)$/.exec(clause);
    if (!m) return null;
    any = true;
    const who = m[1] || "a";
    const op = m[2];
    let perms = m[3];
    if (perms.includes("X")) perms = perms.replace(/X/g, (bits & 0o111) ? "x" : "");
    const targets = [];
    if (who.includes("a")) targets.push(0, 1, 2);
    if (who.includes("u")) targets.push(0);
    if (who.includes("g")) targets.push(1);
    if (who.includes("o")) targets.push(2);
    for (const t of targets) {
      const shift = (2 - t) * 3;
      let mask = 0;
      if (perms.includes("r")) mask |= 4;
      if (perms.includes("w")) mask |= 2;
      if (perms.includes("x")) mask |= 1;
      if (op === "+") bits |= mask << shift;
      else if (op === "-") bits &= ~(mask << shift);
      else { bits &= ~(7 << shift); bits |= mask << shift; }
    }
  }
  return any ? (bits & 0o111) !== 0 : null;
}
async function chmodCommand(e, cmd, args) {
  const { editor: r } = e;
  const OPTS = new Set(["-R", "-v", "-c", "-f", "-H", "-L", "-P", "--"]);
  const rest = args.filter((a) => !OPTS.has(a));
  const b = needBinding(e, cmd); if (!b) return true;
  const ctx = $(e, b, cmd); if (!ctx) return true;
  if (cmd === "chown") {
    // chown 只校验目标可写（VFS 里所有者不在 chown 语义内统一改写）
    if (rest.length < 2) { l(e, "usage: chown owner file..."); return true; }
    for (const f of rest.slice(1)) {
      const abs = B(ctx.cwd, f);
      const st = await ctx.fs.stat(abs);
      if (!st.ok) { l(e, "chown: " + abs + ": " + (st.error || "没有那个文件或目录")); continue; }
      const perm = vfsWritePerm(e, abs, st.node);
      if (perm) l(e, "chown: " + abs + ": " + perm);
    }
    return true;
  }
  const mode = rest[0];
  const files = rest.slice(1);
  if (!mode || files.length === 0) { l(e, "usage: chmod [-R] MODE file..."); return true; }
  if (chmodParseExec(mode, false) === null) { l(e, "chmod: 无效模式: " + mode); return true; }
  for (const f of files) {
    const abs = B(ctx.cwd, f);
    const st = await ctx.fs.stat(abs);
    if (!st.ok) { l(e, "chmod: " + abs + ": " + (st.error || "没有那个文件或目录")); continue; }
    const perm = vfsWritePerm(e, abs, st.node);
    if (perm) { l(e, "chmod: " + abs + ": " + perm); continue; }
    if (typeof ctx.fs.chmod !== "function") { l(e, "chmod: " + abs + ": 不支持的操作"); continue; }
    const nextExec = chmodParseExec(mode, !!st.node.exec);
    const res = await ctx.fs.chmod(abs, nextExec);
    if (!res.ok) l(e, "chmod: " + abs + ": " + (res.error || "操作不允许"));
  }
  return true;
}
async function mountCommand(e, args) {
  const { editor: r } = e;
  const qfr = !!(e.getQfrInstalled && e.getQfrInstalled());
  const lines = [
    "/dev/nvme0n1p2 on / type btrfs (rw,relatime,subvol=/@,compress=zstd:3)",
    "/dev/nvme0n1p2 on /home type btrfs (rw,relatime,subvol=/@home,compress=zstd:3)",
    "/dev/nvme0n1p1 on /boot type vfat (rw,relatime,fmask=0022,dmask=0022)",
  ];
  if (qfr) lines.push("RSRCH-COLD-VOL on /mnt/RSRCH-COLD-VOL type qsfs (ro,relatime) (Quantum Secure File System)");
  const targets = args.filter((a) => !a.startsWith("-"));
  if (targets.length === 0) { for (const x of lines) r.println(x); return true; }
  const dir = targets[targets.length - 1];
  const abs = B(e.localCwd, dir);
  if (abs === ARCHIVE_MOUNT) {
    if (!qfr) l(e, "mount: " + abs + ": " + UNKNOWN_FS_ERROR);
    else r.println("mount: " + abs + " 已挂载（qsfs，只读）。");
    return true;
  }
  l(e, "mount: " + abs + ": 没有那个设备或挂载点");
  return true;
}
async function umountCommand(e, args) {
  const { editor: r } = e;
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) { l(e, "usage: umount [options] dir"); return true; }
  const abs = B(e.localCwd, target);
  if (abs === ARCHIVE_MOUNT) {
    r.println("umount: " + abs + ": 正在卸载...");
    if (!(await fakeWait(900))) return true;
    l(e, "umount: " + abs + ": " + FS_TIMEOUT_MSG);
    return true;
  }
  if (abs === "/" || abs === "/home" || abs === "/boot") {
    if (!(await fakeWait(500))) return true;
    l(e, "umount: " + abs + ": target is busy.");
    return true;
  }
  l(e, "umount: " + abs + ": not mounted.");
  return true;
}
async function blkidCommand(e, args) {
  const { editor: r } = e;
  const qfr = !!(e.getQfrInstalled && e.getQfrInstalled());
  r.println("/dev/nvme0n1p1: LABEL_FATBOOT=\"NORI-BOOT\" UUID=\"3C6A-92F1\" TYPE=\"vfat\"");
  r.println("/dev/nvme0n1p2: UUID=\"9f1d0a2c-4e7b-4c11-a0d3-8b5e2f6a7c31\" TYPE=\"btrfs\"");
  if (qfr) r.println("/dev/nvme1n1p1: LABEL=\"RSRCH-COLD-VOL\" UUID=\"7b1e0c94-2a6f-4d84-9d2a-51c3f0a6e8b7\" TYPE=\"qsfs\"");
  else r.println("/dev/nvme1n1p1: LABEL=\"RSRCH-COLD-VOL\" UUID=\"7b1e0c94-2a6f-4d84-9d2a-51c3f0a6e8b7\" TYPE=\"unknown\"");
  return true;
}async function editorCommand(e, cmd, args) {
  const { editor: r } = e;
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) { l(e, "usage: " + cmd + " <file>"); return true; }
  const b = needBinding(e, cmd); if (!b) return true;
  const ctx = $(e, b, cmd); if (!ctx) return true;
  const abs = B(ctx.cwd, target);
  const fs = ctx.fs;
  let lines = [];
  const st = await fs.stat(abs);
  if (st.ok) {
    if (st.kind === "dir") { l(e, cmd + ": " + abs + ": 是一个目录"); return true; }
    if (st.locked) { l(e, cmd + ": " + abs + ": " + READ_DENIED_MSG); return true; }
    const rd = await fs.readText(abs);
    if (!rd.ok) { l(e, cmd + ": " + abs + ": " + (rd.error || "无法打开")); return true; }
    lines = rd.text.length ? rd.text.split("\n") : [];
  }
  if (cmd === "nano") await runNano(e, r, abs, lines, fs);
  else await runVim(e, r, abs, lines, fs);
  return true;
}
async function runVim(e, r, abs, lines, fs) {
  const name = abs.split("/").filter(Boolean).pop() || abs;
  let buf = lines.length ? lines.slice() : [""];
  let cy = 0;
  let cx = 0;
  let top = 0;
  let mode = "normal";
  let cmdline = "";
  let msg = "";
  let dirty = false;
  let pendingG = false;
  let pendingD = false;
  let quit = false;

  const termRows = () => (r.term && r.term.rows > 0 ? r.term.rows : 24);
  const lineChars = (s) => [...String(s)];
  const lineWidth = (s) => {
    let w = 0;
    for (const ch of String(s)) w += oe(ch.codePointAt(0));
    return w;
  };
  const clampCursor = () => {
    if (cy < 0) cy = 0;
    if (cy >= buf.length) cy = buf.length - 1;
    if (cy < 0) cy = 0;
    const len = lineChars(buf[cy]).length;
    if (cx > len) cx = len;
    if (cx < 0) cx = 0;
  };
  const ensureVisible = () => {
    const body = Math.max(1, termRows() - 2);
    if (cy < top) top = cy;
    if (cy >= top + body) top = cy - body + 1;
    if (top < 0) top = 0;
  };
  const draw = () => {
    ensureVisible();
    const rows = termRows();
    const body = Math.max(1, rows - 2);
    let out = "\x1B[?25l";
    for (let i = 0; i < body; i += 1) {
      const idx = top + i;
      out += "\x1B[" + (i + 1) + ";1H\x1B[0K";
      if (idx < buf.length) {
        out += "\x1B[33m" + String(idx + 1).padStart(4, " ") + "\x1B[0m " + buf[idx];
      } else {
        out += "\x1B[34m    ~\x1B[0m";
      }
    }
    const statusRow = rows - 1;
    let status = "";
    if (mode === "insert") status = "-- INSERT --";
    else if (mode === "normal" && msg) status = msg;
    out += "\x1B[" + statusRow + ";1H\x1B[0K" + status;
    out += "\x1B[" + rows + ";1H\x1B[0K" + (mode === "cmd" ? ":" + cmdline : "");
    const sr = Math.min(cy - top, body - 1) + 1;
    const sc = 6 + lineWidth(lineChars(buf[cy]).slice(0, cx).join(""));
    out += "\x1B[" + sr + ";" + sc + "H\x1B[?25h";
    r.term.write(out);
  };
  const save = async () => {
    const res = await fs.writeText(abs, buf.join("\n"));
    if (res && res.ok) {
      dirty = false;
      msg = "\"" + name + "\" " + buf.length + "L, " + buf.join("").length + "C 已写入";
      return true;
    }
    msg = "E212: 无法打开或写入文件 '" + abs + "': " + (res && res.error ? res.error : "未知错误");
    return false;
  };
  const insertText = (txt) => {
    const chars = lineChars(buf[cy]);
    for (const ch of lineChars(txt)) {
      chars.splice(cx, 0, ch);
      cx += 1;
    }
    buf[cy] = chars.join("");
    dirty = true;
  };
  const backspaceInsert = () => {
    const chars = lineChars(buf[cy]);
    if (cx > 0) {
      chars.splice(cx - 1, 1);
      buf[cy] = chars.join("");
      cx -= 1;
      dirty = true;
    } else if (cy > 0) {
      const prev = lineChars(buf[cy - 1]);
      cx = prev.length;
      buf[cy - 1] = buf[cy - 1] + buf[cy];
      buf.splice(cy, 1);
      cy -= 1;
      dirty = true;
    }
  };
  const runCmd = async (raw) => {
    const c = raw.trim();
    mode = "normal";
    cmdline = "";
    if (c === "q") {
      if (dirty) { msg = "E37: 有未保存的修改 (加 ! 强制退出)"; return; }
      quit = true;
      return;
    }
    if (c === "q!") { quit = true; return; }
    if (c === "w" || c === "w!") { await save(); return; }
    if (c === "wq" || c === "wq!" || c === "x" || c === "xit" || c === "exit") {
      if (await save()) quit = true;
      return;
    }
    if (c === "e" || c === "e!") {
      const st = await fs.stat(abs);
      if (st.ok && !st.locked) {
        const rd = await fs.readText(abs);
        if (rd.ok) {
          buf = rd.text.length ? rd.text.split("\n") : [""];
          cy = 0; cx = 0; top = 0; dirty = false; msg = "";
          return;
        }
      }
      msg = "E32: 文件无法读取";
      return;
    }
    if (/^[0-9]+$/.test(c)) {
      const n = parseInt(c, 10);
      if (n >= 1) { cy = Math.min(buf.length - 1, n - 1); cx = 0; }
      return;
    }
    if (c === "") return;
    msg = "E492: 不是编辑器命令: " + c;
  };
  const isArrow = (t) => t === "\x1B[A" || t === "\x1BOA" || t === "\x1B[B" || t === "\x1BOB" || t === "\x1B[C" || t === "\x1BOC" || t === "\x1B[D" || t === "\x1BOD" || t === "\x1B[H" || t === "\x1BOH" || t === "\x1B[F" || t === "\x1BOF";
  const moveArrow = (t) => {
    if (t === "\x1B[A" || t === "\x1BOA") cy -= 1;
    else if (t === "\x1B[B" || t === "\x1BOB") cy += 1;
    else if (t === "\x1B[C" || t === "\x1BOC") cx += 1;
    else if (t === "\x1B[D" || t === "\x1BOD") cx -= 1;
    else if (t === "\x1B[H" || t === "\x1BOH") cx = 0;
    else if (t === "\x1B[F" || t === "\x1BOF") cx = lineChars(buf[cy]).length;
  };
  const handleKey = async (t) => {
    if (mode === "insert") {
      if (t === "\x1B" || t === "\x03") {
        mode = "normal";
        if (mode === "normal" && cx > 0) cx -= 1;
        msg = "";
        return;
      }
      if (t === "\r" || t === "\n") {
        const chars = lineChars(buf[cy]);
        const head = chars.slice(0, cx).join("");
        const tail = chars.slice(cx).join("");
        buf[cy] = head;
        buf.splice(cy + 1, 0, tail);
        cy += 1;
        cx = 0;
        dirty = true;
        return;
      }
      if (t === "\x7F" || t === "\b" || t === "\x08") { backspaceInsert(); return; }
      if (isArrow(t)) { moveArrow(t); clampCursor(); return; }
      if (t === "\x13") { await save(); return; }
      if (t === "\t") { insertText("    "); return; }
      if (t.length > 0) {
        const codes = [...t].map((ch) => ch.codePointAt(0));
        if (codes.every((c) => c >= 32 && c !== 127)) insertText(t);
      }
      return;
    }
    if (mode === "cmd") {
      if (t === "\r" || t === "\n") { await runCmd(cmdline); return; }
      if (t === "\x1B" || t === "\x03") { mode = "normal"; cmdline = ""; return; }
      if (t === "\x7F" || t === "\b" || t === "\x08") { cmdline = cmdline.slice(0, -1); return; }
      if (t.length > 0 && [...t].every((ch) => ch.codePointAt(0) >= 32)) { cmdline += t; return; }
      return;
    }
    // normal mode
    if (isArrow(t)) { moveArrow(t); clampCursor(); msg = ""; return; }
    if (t === "\x1B") { msg = ""; pendingD = false; pendingG = false; return; }
    if (t === "\x13") { await save(); return; }
    if (t === "\x18") { if (await save()) quit = true; return; }
    let ch = t;
    if (pendingG) {
      pendingG = false;
      if (ch === "g") { cy = 0; cx = 0; msg = ""; clampCursor(); return; }
    }
    if (pendingD) {
      pendingD = false;
      if (ch === "d") {
        if (buf.length > 1) { buf.splice(cy, 1); if (cy >= buf.length) cy = buf.length - 1; }
        else { buf[0] = ""; }
        clampCursor();
        dirty = true;
        return;
      }
    }
    if (ch === "i") { mode = "insert"; msg = ""; return; }
    if (ch === "a") { cx = Math.min(cx + 1, lineChars(buf[cy]).length); mode = "insert"; msg = ""; return; }
    if (ch === "I") { cx = 0; mode = "insert"; msg = ""; return; }
    if (ch === "A") { cx = lineChars(buf[cy]).length; mode = "insert"; msg = ""; return; }
    if (ch === "o") {
      buf.splice(cy + 1, 0, "");
      cy += 1;
      cx = 0;
      mode = "insert";
      dirty = true;
      msg = "";
      return;
    }
    if (ch === "O") {
      buf.splice(cy, 0, "");
      cx = 0;
      mode = "insert";
      dirty = true;
      msg = "";
      return;
    }
    if (ch === "h") { cx -= 1; clampCursor(); return; }
    if (ch === "l") { cx += 1; clampCursor(); return; }
    if (ch === "j") { cy += 1; clampCursor(); return; }
    if (ch === "k") { cy -= 1; clampCursor(); return; }
    if (ch === "0") { cx = 0; return; }
    if (ch === "$") { cx = lineChars(buf[cy]).length; return; }
    if (ch === "^") { const m = String(buf[cy]).match(/\S/); cx = m ? lineChars(String(buf[cy]).slice(0, m.index)).length : 0; return; }
    if (ch === "x") {
      const chars = lineChars(buf[cy]);
      if (cx < chars.length) { chars.splice(cx, 1); buf[cy] = chars.join(""); dirty = true; clampCursor(); }
      return;
    }
    if (ch === "D") {
      const chars = lineChars(buf[cy]);
      buf[cy] = chars.slice(0, cx).join("");
      dirty = true;
      clampCursor();
      return;
    }
    if (ch === "d") { pendingD = true; return; }
    if (ch === "g") { pendingG = true; return; }
    if (ch === "G") { cy = buf.length - 1; clampCursor(); return; }
    if (ch === ":") { mode = "cmd"; cmdline = ""; msg = ""; return; }
    msg = "";
  };
  r.term.write("\x1B[?25l\x1B[H\x1B[2J");
  r.prompt = "";
  r.chars = [];
  r.cursor = 0;
  r.layout = E;
  draw();
  while (!quit) {
    const t = await r.readKey();
    await handleKey(t);
    clampCursor();
    if (!quit) draw();
  }
  r.onKey = null;
  r.term.write("\x1B[?25h\x1B[0m\x1B[H\x1B[2J");
  r.layout = E;
}

async function runNano(e, r, abs, lines, fs) {
  const name = abs.split("/").filter(Boolean).pop() || abs;
  let buf = [...lines];
  r.println("");
  r.println("  GNU nano 8.0                          " + name);
  for (let i = 0; i < buf.length; i += 1) r.println(String(i + 1).padStart(3) + "  " + buf[i]);
  r.println("");
  r.println("逐行输入新内容（单独一行 . 结束；直接 . 则保持原内容）");
  const ins = [];
  for (;;) {
    const t = await r.read("> ");
    if (t === null) {
      r.println("");
      r.println("已取消。");
      return;
    }
    if (t === ".") break;
    ins.push(t);
  }
  if (ins.length > 0) buf = ins;
  r.println("");
  const rawAns = await r.read("保存并退出? (y/n) ");
  if (rawAns === null) {
    r.println("");
    r.println("已取消。");
    return;
  }
  const ans = rawAns.trim().toLowerCase();
  if (ans === "y" || ans === "yes" || ans === "") {
    const res = await fs.writeText(abs, buf.join("\n"));
    if (res.ok) r.println(String.fromCharCode(34) + name + String.fromCharCode(34) + " 已写入 " + buf.length + "L");
    else r.println("无法写入文件 " + abs + ": " + res.error);
  } else {
    r.println("已取消。");
  }
}
async function wineCommand(e, args) {
  const { editor: r } = e;
  if (args.includes("--version") || args.includes("-v")) {
    r.println("wine-10.0 (NoriOS 兼容子系统)");
    return;
  }
  if (args.includes("--help") || args.includes("-h") || args.length === 0) {
    r.println("用法: wine <程序.exe> [参数...]");
    r.println("  wine --version   显示版本");
    return;
  }
  const binding = e.getBinding();
  if (!binding) {
    l(e, e.t("terminal.notReady", { cmd: "wine" }));
    return;
  }
  const target = args.find((a) => !a.startsWith("-"));
  if (!target) {
    l(e, "wine: 缺少可执行文件名");
    return;
  }
  const fs = M(D(binding), e);
  const abs = B(e.localCwd, target);
  let st;
  try {
    st = await fs.stat(abs);
  } catch {
    st = null;
  }
  if (!st || !st.ok) {
    l(e, "wine: " + abs + ": " + ((st && st.error) || "没有那个文件或目录"));
    return;
  }
  if (st.kind !== "file") {
    l(e, "wine: " + abs + ": 不是可执行文件");
    return;
  }
  if (st.locked) {
    l(e, "wine: " + abs + ": " + READ_DENIED_MSG);
    return;
  }
  if (!/\.exe$/i.test(abs)) {
    l(e, "wine: " + abs + ": 不是有效的 Win32 可执行文件（Bad EXE format）");
    return;
  }
  const node = st.node;
  // Q84：wine 直接跑 .exe 不需要 +x（真实 wine 如此）；与双击一致，只做存在/锁定校验。
  const file = node.file;
  // Q84：QFR-9000.exe 双击走 launch==="qfr" 的安装流程（前端监听 qfr.installing 播启动动画，动画结束自动发 qfr.installed）。
  // 终端 wine / ./ 执行要与双击一致：未安装就发 qfr.installing；已安装提示归档区已挂载。
  if (file && file.launch === "qfr") {
    if (e.getQfrInstalled && e.getQfrInstalled()) {
      r.println("wine: QFR-9000 已安装（归档区挂载于 " + ARCHIVE_MOUNT + "）");
      return;
    }
    r.println("wine: 兼容子系统正在加载 " + node.name + " ...");
    try {
      await F(T(binding), "client.emitFact", { factId: "qfr.installing" });
    } catch (err) {
      l(e, "wine: " + node.name + " 启动失败: " + (err instanceof Error ? err.message : String(err)));
      return;
    }
    r.println("wine: " + node.name + " 已启动");
    return;
  }
  r.println("wine: 兼容子系统正在加载 " + node.name + " ...");
  if (file && file.openEmitsFact) {
    try {
      await F(T(binding), "client.emitFact", { factId: file.openEmitsFact });
    } catch (err) {
      l(e, "wine: " + node.name + " 启动失败: " + (err instanceof Error ? err.message : String(err)));
      return;
    }
  }
  r.println("wine: " + node.name + " 已启动");
}
async function execPathCommand(e, token, args) {
  const { editor: r } = e;
  const binding = e.getBinding();
  if (!binding) {
    l(e, e.t("terminal.notReady", { cmd: token }));
    return;
  }
  const fs = M(D(binding), e);
  const abs = B(e.localCwd, token);
  let st;
  try {
    st = await fs.stat(abs);
  } catch {
    st = null;
  }
  if (!st || !st.ok) {
    l(e, token + ": " + ((st && st.error) || "没有那个文件或目录"));
    return;
  }
  if (st.kind !== "file") {
    l(e, token + ": 是一个目录");
    return;
  }
  if (st.locked) {
    l(e, token + ": " + READ_DENIED_MSG);
    return;
  }
  // Q84：./xxx.exe 与双击一致——走 wine 运行时，不要求 x 位（普通脚本/二进制仍要求）。
  if (/\.exe$/i.test(abs)) {
    await wineCommand(e, [abs, ...args]);
    return;
  }
  if (!st.node.exec) {
    l(e, token + ": 权限不够");
    return;
  }
  const txt = st.node.virtual;
  if (typeof txt === "string" && txt.startsWith("#!")) {
    r.println("已执行 " + st.node.name);
    return;
  }
  l(e, token + ": 无法执行二进制文件");
}
async function fileCommand(e, cmd, args) {
  switch (cmd) {
    case "bat": case "less": case "more": case "head": case "tail": return viewCommand(e, cmd, args);
    case "wc": return wcCommand(e, args);
    case "grep": return grepCommand(e, args);
    case "find": return findCommand(e, args);
    case "tree": return treeCommand(e, args);
    case "du": return duCommand(e, args);
    case "stat": return statCommand(e, args);
    case "file": return fileTypeCommand(e, args);
    case "rm": case "rmdir": return rmCommand(e, cmd, args);
    case "mkdir": return mkdirCommand(e, args);
    case "touch": return touchCommand(e, args);
    case "cp": case "mv": return cpCommand(e, cmd, args);
    case "chmod": case "chown": return chmodCommand(e, cmd, args);
    case "nano": case "nvim": case "vim": case "vi": return editorCommand(e, cmd, args);
    case "mount": return mountCommand(e, args);
    case "umount": return umountCommand(e, args);
    case "blkid": return blkidCommand(e, args);
    case "wine": await wineCommand(e, args); return true;
    default: return false;
  }
}
async function completePath(ctx, cur) {
  const slash = cur.lastIndexOf("/");
  const dirPart = slash >= 0 ? cur.slice(0, slash + 1) : "";
  const base = slash >= 0 ? cur.slice(0, slash) || "/" : ".";
  const res = await ctx.listDir(ctx.resolveDir(base));
  if (!res) return [];
  return res.entries.map((h) => `${dirPart}${h.name}${h.kind === "dir" ? "/" : ""}`);
}
async function argComplete(e, cmd, args, cur, ctx, depth) {
  const prev = args.length >= 2 ? args[args.length - 2] : null;
  const has = (arr) => arr.filter((x) => x.startsWith(cur));
  const aliasMap = loadAliases((e.identity || cachedIdentity).user);
  if ((depth || 0) < 8 && Object.prototype.hasOwnProperty.call(aliasMap, cmd)) {
    const [w, rest] = splitFirstWord(aliasMap[cmd]);
    if (w && w !== cmd) {
      const head = rest ? rest.split(/\s+/) : [];
      return argComplete(e, w, [...head, ...args], cur, ctx, (depth || 0) + 1);
    }
  }
  if (cmd === "alias" || cmd === "unalias") return has(Object.keys(aliasMap));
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
  if (cmd === "npkm") {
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
  if (cmd === "su") {
    const me = (e.identity || cachedIdentity).user;
    if (cur.startsWith("-")) return has(["-l", "-c", "-s", "-m", "-p", "--help", "--version"]);
    return has(["root", me]);
  }
  if (cmd === "ip") return has(["addr", "a", "route", "r", "link", "show", "l"]);
  if (cmd === "ping") return cur.startsWith("-") ? has(["-c", "-i", "-W", "-s"]) : has(SSH_HOSTS);
  if (cmd === "man" || cmd === "which") return has(ctx.commands);
  if (cmd === "uname") return has(["-a", "-r", "-m", "-s", "-n", "-v", "-p", "-o"]);
  if (cmd === "systemd-analyze") return has(["time", "blame", "critical-chain"]);
  if (cmd === "ls") return has(["-a", "-l", "-la", "-lh", "-R", "-h"]);
  if (["cat", "cd", "open", "bat", "less", "more", "head", "tail", "wc", "grep", "stat", "file", "rm", "rmdir", "mkdir", "touch", "cp", "mv", "chmod", "chown", "nano", "nvim", "vim", "vi", "tree", "du", "find", "wine"].includes(cmd)) return completePath(ctx, cur);
  return [];
}
/** Q16：按 shell 词法切词——支持单/双引号与反斜杠转义（引号内空格保留在同一个参数里）。 */
function tokenizeLine(line) {
  const out = [];
  let cur = "";
  let inWord = false;
  let quote = null;
  const s = String(line || "");
  for (let i = 0; i < s.length; i += 1) {
    const ch = s[i];
    if (quote) {
      if (ch === quote) quote = null;
      else if (quote === '"' && ch === "\\" && i + 1 < s.length) { cur += s[i + 1]; i += 1; }
      else cur += ch;
    } else if (ch === '"' || ch === "'") { quote = ch; inWord = true; }
    else if (ch === "\\" && i + 1 < s.length) { cur += s[i + 1]; inWord = true; i += 1; }
    else if (/\s/.test(ch)) { if (inWord) { out.push(cur); cur = ""; inWord = false; } }
    else { cur += ch; inWord = true; }
  }
  if (inWord) out.push(cur);
  return out;
}
async function Fe(e, t) {
  const { editor: r, terminal: n, session: s } = e;
  let o = t.trim();
  if (!o) return;
  const expanded = expandAliasLine(o, loadAliases(vfsIdent(e).user));
  if (expanded.error) {
    l(e, expanded.error);
    return;
  }
  o = expanded.line;
  const [i, ...a] = tokenizeLine(o);
  if (!i) return;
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
    case "alias":
      await aliasCommand(e, a);
      break;
    case "unalias":
      await unaliasCommand(e, a);
      break;
    case "sudo":
      await sudoCommand(e, a);
      break;
    case "su":
      await suCommand(e, a);
      break;
    case "exit":
      if (e._suReturn) {
        e.elevated = e._suReturn.elevated;
        e.elevatedUser = e._suReturn.elevatedUser;
        e.localCwd = e._suReturn.localCwd;
        e._suReturn = null;
        r.println("已退出 su 会话。");
      } else if (e.elevated) {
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
      if (i.startsWith("./") || i.startsWith("../") || (i.startsWith("/") && i.length > 1)) {
        await execPathCommand(e, i, a);
        break;
      }
      if (await toyCommand(e, i.toLowerCase(), a)) break;
      if (await fileCommand(e, i.toLowerCase(), a)) break;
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
      cmdInterrupted = false;
      if (t == null) continue;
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
    qf = x("qfr.installed"),
    o = ee(),
    i = d.useRef(null),
    a = d.useRef(null),
    c = d.useRef(null),
    b = d.useRef(r),
    S = d.useRef(s),
    Z = d.useRef(qf),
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
      Z.current = qf;
    }, [qf]),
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
              getQfrInstalled: () => Z.current,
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
