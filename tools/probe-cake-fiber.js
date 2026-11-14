/*
 * 从 React fiber 里**逐字段**重建蛋糕对决的状态（详细版）。
 *
 * 为什么不能直接找 store：zustand 的 useStore 在 fiber 里存的是
 * **selector 的结果值**（`b(y => y.isMyTurn)` 存的是一个布尔），不是 store 对象。
 * 所以按 `runtimeState` 这个键去找永远是空 —— 必须扫全部 hook 值，按特征认。
 *
 * 表达式本身在 `cake-state-expression.js`（cake-doctor.js 也用它）。
 *
 * 用法（任意目录，带路径）：
 *   node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/probe-cake-fiber.js 4183
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';

const expr = require(path.join(__dirname, 'cake-state-expression.js'));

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

  const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  const raw = r.result && r.result.result && r.result.result.value;
  console.log(raw || JSON.stringify(r.result, null, 1).slice(0, 900));
  ws.close();
})();
