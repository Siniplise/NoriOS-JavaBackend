#!/usr/bin/env node
/**
 * cdp-drive.js —— 用 CDP 直接驱动 Linux 版 Edge，绕开「浏览器 MCP」。
 *
 * ══════════════════════════════════════════════════════════════════════
 * 为什么不用现成的浏览器 MCP
 * ══════════════════════════════════════════════════════════════════════
 * 试过两个主流方案（web-mcp 扩展 / Playwright MCP / chrome-devtools-mcp），
 * 它们都靠**无障碍树快照**给模型"看页面"。
 * NoriOS 是 SPA + 虚拟桌面，DOM 巨大 ⇒ 快照遍历超时（web-mcp 实测必超时，
 * example.com 反而正常，说明是页面体量问题，不是服务坏了）。
 * 拿不到快照就拿不到 element ref ⇒ click / type 全都没法用。
 *
 * CDP 不走那条路：直接在页面里跑 JS，返回什么由我们自己挑。
 * 快、可控、且"大 DOM"只影响我查询的代价，不影响能不能跑。
 *
 * ══════════════════════════════════════════════════════════════════════
 * 用法
 * ══════════════════════════════════════════════════════════════════════
 *   node tools/cdp-drive.js <命令> [参数...]
 *
 * 命令：
 *   tabs                              列出标签
 *   open   <url>                      新开标签（返回 targetId）
 *   close  <targetId|url片段>         关标签
 *   eval   <url片段> <js表达式>       在页面里求值（表达式，不是语句块）
 *   shot   <url片段> [out.png]        截图存文件
 *   click  <url片段> <css选择器>      点元素（真实鼠标事件）
 *   type   <url片段> <css选择器> <文本> 聚焦并输入（真实按键流）
 *
 * 环境：
 *   CDP_PORT  默认 9333
 *
 * 前置（一次性）：
 *   /opt/microsoft/msedge/msedge --headless=new --no-sandbox \
 *     --disable-dev-shm-usage --remote-debugging-port=9333 \
 *     --user-data-dir=$HOME/nori-cdp-profile --remote-allow-origins='*' about:blank &
 *
 * ⚠ Linux 版 Edge 注意（踩过）：
 *   · 必须有 --no-sandbox（容器/无 root namespace 时否则直接退）
 *   · dbus 报错是噪音，不影响；判断"起没起"看 9333 有无响应，别看 stderr
 *   · 必须 --remote-allow-origins=*，否则 WebSocket 握手被拒
 *   · --user-data-dir 必须是**独立目录**，不要碰用户日常 profile
 */

'use strict';

const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');

// 复用 tools/golden 里已有的 ws，不额外装依赖
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);

function httpJson(p, method) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      host: '127.0.0.1', port: PORT, path: p, method: method || 'GET', timeout: 5000,
    }, (res) => {
      let buf = '';
      res.on('data', (d) => { buf += d; });
      res.on('end', () => {
        // 有些端点（关标签）返回纯文本 OK
        if (!buf.trim()) return resolve({});
        try { resolve(JSON.parse(buf)); } catch { resolve({ text: buf }); }
      });
    });
    req.on('error', reject);
    req.on('timeout', () => { req.destroy(new Error('CDP 无响应（' + PORT + '）；Edge 起了吗？')); });
    req.end();
  });
}

/** 打开一个页面的 CDP 连接。 */
async function attach(targetId) {
  const list = await httpJson('/json/list');
  const t = targetId
    ? list.find((x) => x.id === targetId)
    : list.find((x) => x.type === 'page');
  if (!t) throw new Error('找不到目标页面：' + (targetId || '(任意 page)'));
  if (!t.webSocketDebuggerUrl) throw new Error('该目标没有 webSocketDebuggerUrl：' + t.url);

  const ws = new WS(t.webSocketDebuggerUrl, { perMessageDeflate: false });
  await new Promise((res, rej) => {
    ws.once('open', res);
    ws.once('error', rej);
  });

  let id = 0;
  const pending = new Map();
  ws.on('message', (raw) => {
    let m;
    try { m = JSON.parse(raw.toString()); } catch { return; }
    if (m.id && pending.has(m.id)) {
      const { res, rej } = pending.get(m.id);
      pending.delete(m.id);
      if (m.error) rej(new Error(JSON.stringify(m.error)));
      else res(m.result);
    }
  });

  const send = (method, params) => new Promise((res, rej) => {
    const myId = ++id;
    pending.set(myId, { res, rej });
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
    // ★ .unref() —— 不加的话这个定时器会把进程钉住整整 30 秒。
    //   现象极像"CDP 很慢"：结果 11ms 就拿到了，但 node 进程 30s 后才退出，
    //   于是 `time` 一量就是 30 秒，让人误判成"求值慢/大 DOM 拖累"。
    //   实测：握手 6ms、evaluate 11ms，全是这个定时器在拖尾巴。
    setTimeout(() => {
      if (pending.has(myId)) { pending.delete(myId); rej(new Error(method + ' 超时')); }
    }, 20000).unref();
  });

  return { target: t, send, close: () => ws.close() };
}

/**
 * 设置视口尺寸。
 *
 * <p>为什么需要：headless 默认视口只有 772×496，而 NoriOS 会检测窗口大小，
 * 小到一定程度直接显示"窗口太小 请调整窗口大小"，**不渲染桌面**。
 * 不是 bug，是它自己的界面策略 —— 所以必须先撑大再测。
 *
 * <p>顺带打开硬件加速相关的绕过：headless 下没有 GPU，它会提示
 * "未启用硬件加速…游戏将会非常卡顿"。这条只是提示，不影响功能验证。
 */
async function cmdSize(frag, w, h) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    await c.send('Emulation.setDeviceMetricsOverride', {
      width: Number(w) || 1600,
      height: Number(h) || 1000,
      deviceScaleFactor: 1,
      mobile: false,
    });
    const r = await c.send('Runtime.evaluate', {
      expression: 'JSON.stringify({w:innerWidth,h:innerHeight})',
      returnByValue: true,
    });
    console.log('视口已设为 ' + (r.result && r.result.value));
  } finally { c.close(); }
}

/** 按 url 片段找标签（含 about:blank 兜底）。 */
function pickByUrl(list, frag) {
  return list.find((x) => x.type === 'page' && x.url.includes(frag));
}

// ─────────────────────────────────────────────────────────────────────
// 命令
// ─────────────────────────────────────────────────────────────────────

async function cmdTabs() {
  const list = await httpJson('/json/list');
  const pages = list.filter((x) => x.type === 'page');
  if (!pages.length) { console.log('(没有标签)'); return; }
  for (const p of pages) {
    console.log(p.id + '  ' + (p.title || '(无标题)') + '  ' + p.url);
  }
}

async function cmdOpen(url) {
  // ★ 新版 Edge/Chrome 要求 PUT；GET 会返回
  //   "Using unsafe HTTP verb GET to invoke /json/new. This action supports only PUT verb."
  const r = await httpJson('/json/new?' + encodeURIComponent(url), 'PUT');
  console.log((r.id || '(无 id)') + '  ' + (r.url || url));
}

async function cmdClose(frag) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  await httpJson('/json/close/' + t.id);
  console.log('已关 ' + t.id + '  ' + t.url);
}

async function cmdEval(frag, expr) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    const r = await c.send('Runtime.evaluate', {
      expression: expr,
      returnByValue: true,
      awaitPromise: true,
    });
    if (r.exceptionDetails) {
      throw new Error('页面里抛异常：' + (r.exceptionDetails.exception && r.exceptionDetails.exception.description
        || r.exceptionDetails.text));
    }
    const v = r.result && r.result.value;
    console.log(typeof v === 'string' ? v : JSON.stringify(v, null, 2));
  } finally { c.close(); }
}

async function cmdShot(frag, out) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    const r = await c.send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
    const file = out || ('cdp-shot-' + Date.now() + '.png');
    fs.writeFileSync(file, Buffer.from(r.data, 'base64'));
    console.log('已存 ' + path.resolve(file));
  } finally { c.close(); }
}

/**
 * 真实点击：先 ScrollIntoView，再取盒模型中心，发 mousePressed/mouseReleased。
 *
 * 为什么不用 JS 的 element.click()：很多 SPA 只认真实的 pointer/mouse 事件序列，
 * 纯 .click() 会被忽略（React 合成事件挂在 document 上，但有些组件自己判 isTrusted）。
 * 走 Input.dispatchMouseEvent 产生的是**可信事件**，与真人点击等价。
 */
async function cmdClick(frag, selector) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    const pos = await c.send('Runtime.evaluate', {
      expression: `(() => {
        const el = document.querySelector(${JSON.stringify(selector)});
        if (!el) return null;
        el.scrollIntoView({ block: 'center', inline: 'center' });
        const r = el.getBoundingClientRect();
        if (r.width === 0 || r.height === 0) return { error: '元素尺寸为 0（不可见？）' };
        return { x: r.left + r.width / 2, y: r.top + r.height / 2, w: r.width, h: r.height };
      })()`,
      returnByValue: true,
    });
    const p = pos.result && pos.result.value;
    if (!p) throw new Error('找不到元素：' + selector);
    if (p.error) throw new Error(p.error + '：' + selector);

    for (const type of ['mousePressed', 'mouseReleased']) {
      await c.send('Input.dispatchMouseEvent', {
        type, x: p.x, y: p.y, button: 'left', clickCount: 1,
      });
    }
    console.log('已点击 ' + selector + ' @ (' + Math.round(p.x) + ',' + Math.round(p.y) + ')');
  } finally { c.close(); }
}

/**
 * 按**绝对坐标**点击。
 *
 * <p>为什么需要它：page 上的 click 是按选择器点元素中心，而棋盘画在 canvas 上
 * （整块一块画布，格子不是 DOM 元素）⇒ 选择器点不到某个格子，只能按坐标打。
 * canvas 也不吃合成的 .click()，必须发真实鼠标事件（Input.dispatchMouseEvent）。
 *
 * @param frag 标签 url 片段
 * @param x    CSS 像素 x
 * @param y    CSS 像素 y
 */
async function cmdTap(frag, x, y) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    const px = Number(x), py = Number(y);
    if (!Number.isFinite(px) || !Number.isFinite(py)) throw new Error('坐标不是数字: ' + x + ',' + y);
    // 先移动再按下：有些 SPA 在 mousePressed 之前依赖 mousemove 做的 hover 态
    await c.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: px, y: py });
    for (const type of ['mousePressed', 'mouseReleased']) {
      await c.send('Input.dispatchMouseEvent', {
        type, x: px, y: py, button: 'left', clickCount: 1,
      });
    }
    console.log('已点击 (' + px + ',' + py + ')');
  } finally { c.close(); }
}

/** 输入：聚焦 → 逐字发 keyDown/char/keyUp（让 React 的 onChange 正常触发）。 */
async function cmdType(frag, selector, text) {
  const list = await httpJson('/json/list');
  const t = pickByUrl(list, frag);
  if (!t) throw new Error('没找到 url 含 "' + frag + '" 的标签');
  const c = await attach(t.id);
  try {
    const ok = await c.send('Runtime.evaluate', {
      expression: `(() => {
        const el = document.querySelector(${JSON.stringify(selector)});
        if (!el) return false;
        el.focus();
        return document.activeElement === el;
      })()`,
      returnByValue: true,
    });
    if (!ok.result || !ok.result.value) throw new Error('聚焦失败：' + selector);

    for (const ch of text) {
      await c.send('Input.dispatchKeyEvent', { type: 'char', text: ch });
    }
    console.log('已输入 ' + JSON.stringify(text) + ' → ' + selector);
  } finally { c.close(); }
}

// ─────────────────────────────────────────────────────────────────────

async function main() {
  const [cmd, ...args] = process.argv.slice(2);
  try {
    switch (cmd) {
      case 'tabs': return await cmdTabs();
      case 'open': return await cmdOpen(args[0]);
      case 'close': return await cmdClose(args[0]);
      case 'eval': return await cmdEval(args[0], args.slice(1).join(' '));
      // evalf：从文件读表达式。
      // ★ 为什么要它：探游戏局面要写多行 JS（含引号、反引号、正则），
      //   在 shell 里传参必然被各层引号规则撕碎（fish 直接报"引号不全"）。
      //   写进 .js 文件再读，绕开所有转义问题。
      case 'evalf': return await cmdEval(args[0], fs.readFileSync(args[1], 'utf8'));
      case 'shot': return await cmdShot(args[0], args[1]);
      case 'click': return await cmdClick(args[0], args[1]);
      // tap：按绝对坐标点（canvas 棋盘这类"没有 DOM 格子"的目标只能这么点）
      case 'tap': return await cmdTap(args[0], args[1], args[2]);
      case 'type': return await cmdType(args[0], args[1], args.slice(2).join(' '));
      case 'size': return await cmdSize(args[0], args[1], args[2]);
      default:
        console.log('用法: node tools/cdp-drive.js <tabs|open|close|eval|shot|click|type|size> ...');
        console.log('  eval  "4183"  "document.title"');
        console.log('  click "4183"  "button.prime"');
        console.log('  type  "4183"  "input.field" "hello"');
        console.log('  size  "4183"  1600 1000     # headless 默认视口只有 772x496，会被判定"窗口太小"');
        process.exit(cmd ? 1 : 0);
    }
  } catch (e) {
    console.error('✗ ' + e.message);
    process.exit(1);
  }
}

main();
