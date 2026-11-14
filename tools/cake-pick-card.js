/*
 * 蛋糕对决：按"手牌图片"找到真正可点的卡片容器并点它。
 *
 * 为什么不能直接 tap 坐标：手牌是 <img> 叠在可点容器里，坐标换算容易点到头像/空白边。
 * 这里从 img 往上找第一个"有 pointer 事件且尺寸接近单张卡"的祖先，点它的中心。
 *
 * 用法：node tools/cake-pick-card.js [url片段] [第几张，0开始]
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const index = Number(process.argv[3] || 0);

function httpJson(p) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: PORT, path: p, timeout: 8000 }, (res) => {
      let b = '';
      res.on('data', (d) => { b += d; });
      res.on('end', () => { try { resolve(JSON.parse(b)); } catch (e) { reject(new Error('非 JSON')); } });
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('CDP 无响应')));
    req.end();
  });
}

(async () => {
  const tabs = await httpJson('/json/list');
  const tab = tabs.find((t) => (t.url || '').includes(frag));
  if (!tab) {
    console.error(`没找到含 ${frag} 的标签`);
    process.exit(1);
  }
  const ws = new WS(tab.webSocketDebuggerUrl, { perMessageDeflate: false, maxPayload: 16 * 1024 * 1024 });
  let id = 0;
  const pending = new Map();

  await new Promise((res, rej) => { ws.once('open', res); ws.once('error', rej); });
  ws.on('message', (buf) => {
    const m = JSON.parse(buf.toString());
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
  });
  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    pending.set(myId, resolve);
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
  });

  const expr = `(() => {
    // 手牌卡：底部区域里宽 100~320、高 120~420 的图片（去重，只看最外层可见的那些）
    const seen = new Set();
    const cards = [];
    for (const img of document.querySelectorAll('img')) {
      const r = img.getBoundingClientRect();
      if (r.width < 100 || r.width > 320) continue;
      if (r.height < 120 || r.height > 420) continue;
      if (r.y < innerHeight * 0.55) continue;
      const key = Math.round(r.x) + ',' + Math.round(r.y);
      if (seen.has(key)) continue;
      seen.add(key);
      cards.push({ el: img, r });
    }
    cards.sort((a, b) => a.r.x - b.r.x);
    const pick = cards[${index}];
    if (!pick) return JSON.stringify({ error: '没找到第 ${index} 张手牌', count: cards.length });
    // 往上找可点容器：有 pointer 事件、且宽度不超过图片宽度 1.4 倍
    let target = pick.el;
    let p = pick.el.parentElement;
    for (let i = 0; i < 5 && p; i++) {
      const cs = getComputedStyle(p);
      const pr = p.getBoundingClientRect();
      const clickable = cs.cursor === 'pointer' || cs.cursor === 'grab' || cs.cursor === 'auto';
      if (clickable && pr.width <= pick.r.width * 1.5 && pr.width > 0) target = p;
      p = p.parentElement;
    }
    const tr = target.getBoundingClientRect();
    return JSON.stringify({
      count: cards.length,
      x: Math.round(tr.x + tr.width / 2),
      y: Math.round(tr.y + tr.height / 2),
      box: [Math.round(tr.x), Math.round(tr.y), Math.round(tr.width), Math.round(tr.height)],
      cursor: getComputedStyle(target).cursor,
    });
  })()`;

  const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  const raw = r.result && r.result.result && r.result.result.value;
  if (!raw) {
    console.error('求值失败（页面可能无响应）');
    ws.close();
    process.exit(1);
  }
  const info = JSON.parse(raw);
  if (info.error) {
    console.error(JSON.stringify(info));
    ws.close();
    process.exit(1);
  }
  console.log(`手牌 ${info.count} 张，点第 ${index} 张（${info.box.join(',')} cursor=${info.cursor}）`);

  // 真实鼠标事件（DOM .click() 对这些 Radix/framer 组件无效）
  for (const type of ['mousePressed', 'mouseReleased']) {
    await send('Input.dispatchMouseEvent', {
      type, x: info.x, y: info.y, button: 'left', clickCount: 1,
    });
  }
  ws.close();
  console.log(`已点击 (${info.x},${info.y})`);
})();
