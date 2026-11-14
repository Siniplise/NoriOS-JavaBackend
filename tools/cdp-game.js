/*
 * 卡带操作器：进桌面、开卡带、按**代数记谱**点格子、读局面。
 *
 * <h2>为什么要有它</h2>
 * 棋盘是画在 canvas 上的（整块一块画布，格子不是 DOM 元素），所以：
 *   · 选择器点不中某个格子；
 *   · 合成的 .click() 也不认，必须发真实鼠标事件（Input.dispatchMouseEvent）。
 * 于是只能自己算像素坐标。而手算极易错——实测踩过两次：
 *   · 白方视角 e2 是 x=484，换到黑方视角（棋盘翻转）同一列变成 x=412；
 *   · 把 rank 的上下顺序记反，点到了自己不想动的那一格。
 * 两次都"点了没反应"，看起来像界面卡了。所以这里把「记谱 → 像素」固化：
 * 它**先读棋盘边缘的 a~h / 1~8 标签**判断当前视角，再换算，不靠假设。
 *
 * <h2>用法</h2>
 *   node tools/cdp-game.js enter                     走到游戏桌面（介绍页/登录门都能进）
 *   node tools/cdp-game.js cart 国际象棋              点 dock 图标打开卡带
 *   node tools/cdp-game.js chess-start white|black    开局（white=玩家执白）
 *   node tools/cdp-game.js chess-state                读回合 / 走法列表
 *   node tools/cdp-game.js geom                       打印棋盘几何（排障用）
 *   node tools/cdp-game.js sq e2                      选中 e2
 *   node tools/cdp-game.js sq e2 e4                   走 e2→e4
 *   node tools/cdp-game.js reload                     异步重载
 *
 * 环境：CDP_PORT 默认 9333；标签按 url 片段匹配（默认 4183）。
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const FRAG = process.env.FRAG || '4183';

// ── CDP 基础设施 ────────────────────────────────────────────────────

function httpJson(p) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: PORT, path: p, timeout: 15000 }, (res) => {
      let b = '';
      res.on('data', (d) => { b += d; });
      res.on('end', () => { try { resolve(JSON.parse(b)); } catch (e) { reject(new Error('非 JSON: ' + b.slice(0, 100))); } });
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('CDP 无响应（' + PORT + '）；Edge 起了吗？')));
    // ★ 必须 end()：漏了它请求根本没发出去，只会一路等到超时（踩过）
    req.end();
  });
}

async function attach() {
  const list = await httpJson('/json/list');
  const t = list.find((x) => x.type === 'page' && x.url.includes(FRAG));
  if (!t) throw new Error('没找到 url 含 "' + FRAG + '" 的标签（tabs 看看）');
  const ws = new WS(t.webSocketDebuggerUrl, { perMessageDeflate: false });
  let id = 0;
  const pending = new Map();
  await new Promise((res, rej) => {
    ws.on('open', res);
    ws.on('error', rej);
  });
  ws.on('message', (m) => {
    const j = JSON.parse(m.toString());
    if (j.id && pending.has(j.id)) {
      const p = pending.get(j.id); pending.delete(j.id);
      j.error ? p.rej(new Error(j.error.message)) : p.res(j.result);
    }
  });
  const send = (method, params) => new Promise((res, rej) => {
    const myId = ++id;
    pending.set(myId, { res, rej });
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
    const timer = setTimeout(() => {
      if (pending.has(myId)) { pending.delete(myId); rej(new Error(method + ' 超时')); }
    }, 15000);
    timer.unref();          // ★ 不 unref 会把进程钉住（踩过：每次调用白等 30s）
  });
  return { send, close: () => { try { ws.close(); } catch (e) { /* ignore */ } } };
}

/** 在页面里求值并返回结果（按值）。 */
async function evalIn(c, expr) {
  const r = await c.send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  if (r.exceptionDetails) {
    throw new Error('页面里抛异常：' + (r.exceptionDetails.exception && r.exceptionDetails.exception.description
      || r.exceptionDetails.text));
  }
  return r.result ? r.result.value : undefined;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ── 页面内执行的片段 ────────────────────────────────────────────────

/**
 * 棋盘几何：靠边缘的 a~h / 1~8 标签反推。
 *
 * 标签是真实 DOM（棋盘本身是 canvas），所以能读到；而且它自动反映了
 * "当前是白视角还是黑视角"——翻转后 fileOrder 会变成 hgfedcba。
 *
 * ★ 关键：**直接用标签中心当格子中心**，不去找"哪个 div 是棋盘"。
 *   实测标签中心与格子中心完全重合（黑视角下 a 列 x=701，棋盘 x=178..734，
 *   第八列中心 178+69.5*7.5≈699）。而按容器宽度算会踩两个坑：
 *   外层圆角容器 586 / 内层网格 576 / 现在又量到 556 —— 每层都不同，累积 8 格差 10px。
 *
 * ★ 必须排除干扰项：页面上还有**走法列表的行号**（1 2 3…），
 *   它们是 32x32 的正方形，而棋盘标签是 16x70 / 70x16 的瘦长条；
 *   且棋盘标签必然排成一列（rank）或一行（file），行号不是。
 *   不加这条筛选，rankOrder 会变成 "12312435678"（11 个）⇒ 几何全错。
 */
const GEOM_JS = `(() => {
  // 收集所有单字符候选
  const files = [], ranks = [];
  for (const e of document.querySelectorAll('*')) {
    if (e.children.length) continue;
    const t = (e.textContent || '').trim();
    if (t.length !== 1) continue;
    const isFile = 'abcdefgh'.indexOf(t) >= 0;
    const isRank = '12345678'.indexOf(t) >= 0;
    if (!isFile && !isRank) continue;
    const r = e.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) continue;
    // 瘦长判据：宽高比 >= 3 或 <= 1/3。行号那种正方形会在这里被挡掉。
    const ratio = r.width / r.height;
    if (ratio > 1 / 3 && ratio < 3) continue;
    const item = { t, cx: r.x + r.width / 2, cy: r.y + r.height / 2 };
    if (isFile) files.push(item); else ranks.push(item);
  }

  /** 同一列/行里挑出最大的 8 个（真标签共享同一个 cx 或 cy，容差 6px）。 */
  const columnOf = (arr, key) => {
    const groups = [];
    for (const it of arr) {
      let g = groups.find(x => Math.abs(x.at - it[key]) <= 6);
      if (!g) { g = { at: it[key], items: [] }; groups.push(g); }
      g.items.push(it);
    }
    groups.sort((a, b) => b.items.length - a.items.length);
    const g = groups[0];
    return g && g.items.length >= 8 ? g.items : null;
  };

  // file 标签排成一行 ⇒ 它们共享 cy，按 cy 聚类；rank 标签排成一列 ⇒ 共享 cx
  const F = columnOf(files, 'cy');
  const R = columnOf(ranks, 'cx');
  if (!F || !R) {
    return { error: '标签不成行/列', files: files.length, ranks: ranks.length,
             fileSet: files.map(x => x.t).join(''), rankSet: ranks.map(x => x.t).join('') };
  }

  F.sort((a, b) => a.cx - b.cx);      // 左 → 右
  R.sort((a, b) => a.cy - b.cy);      // 上 → 下
  return {
    // 直接给出 8 个列/行的中心坐标：查表即可，不需要 -x0/cell 换算
    fileX: F.map(x => Math.round(x.cx)),
    rankY: R.map(x => Math.round(x.cy)),
    fileOrder: F.map(x => x.t).join(''),
    rankOrder: R.map(x => x.t).join(''),
    cellX: Math.round((F[7].cx - F[0].cx) / 7),
    cellY: Math.round((R[7].cy - R[0].cy) / 7),
    vw: innerWidth, vh: innerHeight
  };
})()`;

/**
 * 记谱（如 e4）→ 像素中心。
 *
 * <p>直接查表：几何里已经给出每一列/每一行的中心坐标，视角翻转与否由
 * {@code fileOrder}/{@code rankOrder} 表达，所以不需要任何方向假设，
 * 也不需要 x0 + cell*i 的换算（那种算法在容器宽度取错时会整体偏移）。
 */
function squareToPoint(g, sq) {
  const m = /^([a-h])([1-8])$/i.exec(sq.trim());
  if (!m) throw new Error('不是合法格子：' + sq);
  const file = m[1].toLowerCase();
  const rank = m[2];
  const fi = g.fileOrder.indexOf(file);
  const ri = g.rankOrder.indexOf(rank);
  if (fi < 0 || ri < 0) {
    throw new Error('视角里找不到 ' + sq + '（fileOrder=' + g.fileOrder + ' rankOrder=' + g.rankOrder + '）');
  }
  if (!g.fileX || !g.rankY) throw new Error('几何缺 fileX/rankY，先跑 geom 看看');
  return { x: g.fileX[fi], y: g.rankY[ri] };
}

// ── 命令 ────────────────────────────────────────────────────────────

async function cmdGeom() {
  const c = await attach();
  try {
    const g = await evalIn(c, GEOM_JS);
    if (!g) throw new Error('读不到棋盘几何（不在象棋界面？）');
    console.log(JSON.stringify(g, null, 1));
    console.log('  白视角 = fileOrder=abcdefgh & rankOrder=87654321');
    console.log('  黑视角 = fileOrder=hgfedcba & rankOrder=12345678');
    return g;
  } finally { c.close(); }
}

/** 点一个格子；给了第二个参数就是"从 → 到"。 */
async function cmdSquare(from, to) {
  const c = await attach();
  try {
    const g = await evalIn(c, GEOM_JS);
    if (!g) throw new Error('读不到棋盘几何（不在象棋界面？）');
    const tap = async (pt) => {
      await c.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: pt.x, y: pt.y });
      for (const type of ['mousePressed', 'mouseReleased']) {
        await c.send('Input.dispatchMouseEvent', { type, x: pt.x, y: pt.y, button: 'left', clickCount: 1 });
      }
    };
    const a = squareToPoint(g, from);
    await tap(a);
    console.log('点 ' + from + ' @ (' + Math.round(a.x) + ',' + Math.round(a.y) + ')');
    if (to) {
      await sleep(700);       // 等选中态渲染，太快第二下会被吞
      const b = squareToPoint(g, to);
      await tap(b);
      console.log('点 ' + to + ' @ (' + Math.round(b.x) + ',' + Math.round(b.y) + ')');
    }
  } finally { c.close(); }
}

const STATE_JS = `(() => {
  const txt = (document.body.innerText || '').replace(/\\s+/g, ' ');
  const block = (txt.match(/走法\\s*(.{0,160}?)\\s*(请求悔棋|$)/) || [])[1] || null;
  const status = (txt.match(/状态\\s*([^走]*?)\\s*走法/) || [])[1] || null;
  return { status: status ? status.trim() : null, moves: block ? block.trim() : null };
})()`;

async function cmdState() {
  const c = await attach();
  try {
    const s = await evalIn(c, STATE_JS);
    console.log(JSON.stringify(s, null, 1));
  } finally { c.close(); }
}

/** 走到游戏桌面：介绍页 → 登录门 → 桌面。选择器驱动，无硬编码坐标。 */
const ENTER_JS = `(async () => {
  const sleep = (ms) => new Promise(r => setTimeout(r, ms));
  const steps = [];
  const btn = (re) => [...document.querySelectorAll('button')].find(b => re.test((b.textContent||'').trim()));
  const gate = () => document.getElementById('access-gate');
  const gateOpen = () => { const g = gate(); return g && getComputedStyle(g).visibility !== 'hidden' && g.className.indexOf('show') >= 0; };

  if (btn(/立即体验|TRY NOW/)) { btn(/立即体验|TRY NOW/).click(); steps.push('立即体验'); await sleep(3500); }
  if (btn(/仍要进入/)) { btn(/仍要进入/).click(); steps.push('仍要进入'); await sleep(2500); }
  if (!gateOpen() && btn(/登录，开启|开启完整/)) { btn(/登录，开启|开启完整/).click(); steps.push('登录'); await sleep(2500); }

  if (gateOpen()) {
    const g = gate();
    const input = g.querySelector('form input.field') || g.querySelector('input.field') || g.querySelector('input');
    if (input) {
      const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
      setter.call(input, 'tester');
      input.dispatchEvent(new Event('input', { bubbles: true }));
      await sleep(600);
      const sub = g.querySelector('button[type=submit]') || btn(/直接接入|接入/);
      if (sub) { sub.click(); steps.push('接入'); }
    }
  }
  return JSON.stringify({ steps, dock: !!document.querySelector('.nori-dock-container') });
})()`;

async function cmdEnter() {
  const c = await attach();
  try {
    // 提交会触发 reload ⇒ 求值会话被打断，属正常，结果从 dock 是否出现判断
    const r = await evalIn(c, ENTER_JS).catch((e) => '（页面已跳转：' + e.message.slice(0, 40) + '）');
    console.log(typeof r === 'string' ? r : JSON.stringify(r));
  } finally { c.close(); }
  await sleep(9000);
  const c2 = await attach();
  try {
    const ok = await evalIn(c2, `JSON.stringify({ dock: !!document.querySelector('.nori-dock-container'),
      gate: (() => { const g = document.getElementById('access-gate'); return g ? getComputedStyle(g).visibility : 'none'; })() })`);
    console.log('结果：' + ok);
  } finally { c2.close(); }
}

/** 点 dock 图标打开卡带（槽位 pointer-events-none，要点里面的 .dock-ic）。 */
async function cmdCart(name) {
  const c = await attach();
  try {
    const r = await evalIn(c, `(() => {
      let slot = null;
      for (const e of document.querySelectorAll('.dock-item-slot, [class*="dock-item-slot"]')) {
        if ((e.textContent || '').indexOf(${JSON.stringify(name)}) >= 0) { slot = e; break; }
      }
      if (!slot) return JSON.stringify({ error: 'dock 上找不到 ' + ${JSON.stringify(name)} });
      const ic = slot.querySelector('.dock-ic') || slot;
      ic.click();
      return JSON.stringify({ clicked: String(ic.className).slice(0, 30) });
    })()`);
    console.log(r);
  } finally { c.close(); }
  await sleep(6000);
}

/** 象棋开局：选边 → 开始。 */
async function cmdChessStart(side) {
  const want = (side || 'white').toLowerCase() === 'black' ? 'black' : 'white';
  const label = want === 'black' ? '执黑' : '执白';
  const c = await attach();
  try {
    // ★ 正则必须**写在页面脚本里**，不能从 Node 侧 JSON.stringify 传进来：
    //   那会变成字符串 "/^执黑$/" ⇒ 页面里 `re.test is not a function`（踩过）。
    const r = await evalIn(c, `(async () => {
      const sleep = (ms) => new Promise(r => setTimeout(r, ms));
      const steps = [];
      const btn = (re) => [...document.querySelectorAll('button, [role=button]')]
        .filter(b => re.test((b.textContent||'').trim())).pop();

      // 已在局中 ⇒ 先认输回到设置页，再「再来一局」
      if (btn(/^认输$/)) { btn(/^认输$/).click(); steps.push('认输'); await sleep(2200); }
      if (btn(/再来一局/)) { btn(/再来一局/).click(); steps.push('再来一局'); await sleep(2800); }

      const pickRe = ${JSON.stringify(want === 'black')} ? /^执黑$/ : /^执白$/;
      const pick = btn(pickRe);
      if (!pick) {
        return JSON.stringify({ steps, error: '没有「${label}」按钮（当前可能不在设置页）',
          text: (document.body.innerText||'').replace(/\\s+/g,' ').slice(0,120) });
      }
      pick.click(); steps.push('${label}'); await sleep(900);

      const start = btn(/开始游戏/);
      if (!start) return JSON.stringify({ steps, error: '没有开始游戏' });
      start.click(); steps.push('开始'); await sleep(5000);

      const txt = (document.body.innerText || '').replace(/\\s+/g, ' ');
      return JSON.stringify({ steps, text: txt.slice(0, 120) });
    })()`);
    console.log(r);
  } finally { c.close(); }
}

async function cmdReload() {
  const c = await attach();
  try {
    // 异步 reload：先返回结果，再触发导航（否则求值本身会因导航报错）
    console.log(await evalIn(c, `(() => { setTimeout(() => location.reload(), 50); return 'reload scheduled'; })()`));
  } finally { c.close(); }
}

// ── 入口 ────────────────────────────────────────────────────────────

(async () => {
  const [cmd, ...args] = process.argv.slice(2);
  try {
    switch (cmd) {
      case 'enter': return await cmdEnter();
      case 'cart': return await cmdCart(args[0] || '国际象棋');
      case 'chess-start': return await cmdChessStart(args[0]);
      case 'chess-state': return await cmdState();
      case 'geom': return await cmdGeom();
      case 'sq': return await cmdSquare(args[0], args[1]);
      case 'reload': return await cmdReload();
      default:
        console.log('用法: node tools/cdp-game.js <enter|cart|chess-start|chess-state|geom|sq|reload> ...');
        console.log('  enter                         走到游戏桌面');
        console.log('  cart 国际象棋                  打开卡带');
        console.log('  chess-start white|black       开局（white=玩家执白）');
        console.log('  chess-state                   读回合与走法');
        console.log('  geom                          打印棋盘几何');
        console.log('  sq e2 / sq e2 e4              选中 / 走子');
        console.log('  reload                        重载页面');
        process.exit(cmd ? 1 : 0);
    }
  } catch (e) {
    console.error('✗ ' + e.message);
    process.exit(1);
  }
})();
