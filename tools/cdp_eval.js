/*!
 * cdp_eval.js —— 通过 CDP 在页面里跑一小段 JS 并打印结果。
 *
 * 为什么自己写：这个环境里的浏览器 MCP 取不到 DOM 快照（返回空），
 * 而 --dump-dom 在 headless 下会被"浏览器不受支持"拦在门口，看不到真正的界面。
 * 真 Chrome 窗口 + remote debugging 是唯一能看到"跑完 JS 之后长什么样"的办法。
 *
 * 用法：node cdp_eval.js <url片段> "<js 表达式>"
 *   node cdp_eval.js 4199 "document.querySelectorAll('#access-gate button').length"
 */
'use strict';

const http = require('http');
const path = require('path');

// 复用 tools/golden 里已经装好的 ws（不额外装依赖）
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const match = process.argv[2] || '';
const expr = process.argv[3] || 'document.title';

function getJson(p) {
  return new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: PORT, path: p, timeout: 3000 }, (res) => {
      let buf = '';
      res.on('data', (d) => { buf += d; });
      res.on('end', () => {
        try { resolve(JSON.parse(buf)); } catch (e) { reject(e); }
      });
    }).on('error', reject);
  });
}

(async () => {
  const list = await getJson('/json/list');
  const page = list.find((t) => t.type === 'page' && (!match || t.url.indexOf(match) >= 0));
  if (!page) {
    console.error('没有匹配的页面。当前标签：');
    list.forEach((t) => console.error(' -', t.type, t.url));
    process.exit(2);
  }
  const ws = new WS(page.webSocketDebuggerUrl, { perMessageDeflate: false });
  let id = 0;
  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    const onMsg = (raw) => {
      const msg = JSON.parse(raw);
      if (msg.id !== myId) return;
      ws.off('message', onMsg);
      resolve(msg);
    };
    ws.on('message', onMsg);
    ws.send(JSON.stringify({ id: myId, method, params }));
  });

  ws.on('open', async () => {
    const res = await send('Runtime.evaluate', {
      expression: expr,
      returnByValue: true,
      awaitPromise: true,
      userGesture: true,
    });
    if (res.result && res.result.exceptionDetails) {
      console.error('EXCEPTION:', JSON.stringify(res.result.exceptionDetails.exception, null, 2));
      ws.close();
      process.exit(3);
    }
    const value = res.result && res.result.result ? res.result.result.value : undefined;
    console.log(typeof value === 'string' ? value : JSON.stringify(value, null, 2));
    ws.close();
    process.exit(0);
  });
  ws.on('error', (e) => { console.error('WS error:', e.message); process.exit(4); });
})().catch((e) => { console.error('失败:', e.message); process.exit(1); });
