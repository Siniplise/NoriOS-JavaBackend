/*
 * 列出所有标签的**真实视口尺寸**。
 *
 * 为什么需要：/json/list 里同一个 url 可能有两个标签（之前的会话留下的），
 * 而 cdp-drive 的 eval/size 都是"按 url 片段取第一个" ⇒ 两个命令可能命中不同标签，
 * 表现是"size 返回 1600x1000，但 eval 里 innerWidth 还是 772"。
 * 排障时先看清有几个、各自多大，再决定用哪个。
 *
 * 用法: node tools/cdp-tabs-detail.js
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);

function httpJson(p) {
  return new Promise((resolve, reject) => {
    const req = http.get({ host: '127.0.0.1', port: PORT, path: p, timeout: 5000 }, (res) => {
      let b = '';
      res.on('data', (d) => { b += d; });
      res.on('end', () => {
        try { resolve(JSON.parse(b)); } catch (e) { reject(new Error('非 JSON: ' + b.slice(0, 120))); }
      });
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('CDP 无响应')));
  });
}

function evalIn(wsUrl, expr) {
  return new Promise((resolve) => {
    const ws = new WS(wsUrl, { perMessageDeflate: false });
    const timer = setTimeout(() => { try { ws.close(); } catch (e) { /* ignore */ } resolve(null); }, 4000);
    timer.unref();                       // ★ 不 unref 会把进程钉住直到超时（踩过）
    ws.on('open', () => {
      ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate',
        params: { expression: expr, returnByValue: true } }));
    });
    ws.on('message', (m) => {
      const j = JSON.parse(m.toString());
      if (j.id !== 1) return;
      clearTimeout(timer);
      resolve(j.result && j.result.result ? j.result.result.value : null);
      try { ws.close(); } catch (e) { /* ignore */ }
    });
    ws.on('error', () => { clearTimeout(timer); resolve(null); });
  });
}

(async () => {
  const list = await httpJson('/json/list');
  const pages = list.filter((t) => t.type === 'page');
  console.log('共 ' + pages.length + ' 个页面标签');
  for (const t of pages) {
    const v = await evalIn(t.webSocketDebuggerUrl,
      'JSON.stringify({w:innerWidth,h:innerHeight,veil:!!document.querySelector(".sys-veil"),gate:(()=>{const g=document.getElementById("access-gate");return g?getComputedStyle(g).visibility:"none"})()})');
    const o = v ? JSON.parse(v) : {};
    console.log('  ' + t.id.slice(0, 12) + '  ' + String(t.url).slice(0, 42).padEnd(42)
      + '  ' + (o.w || '?') + 'x' + (o.h || '?')
      + '  veil=' + (o.veil ? 'YES' : 'no')
      + '  gate=' + (o.gate || '?'));
  }
})();
