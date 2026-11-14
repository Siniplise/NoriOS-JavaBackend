/*
 * 抓页面的网络失败（4xx/5xx + 请求失败），带时间戳与耗时。
 *
 * 为什么需要：开机卡在 logo 时，症状只有一个转圈；
 * 但真正的原因在**某一个失败的请求**上（比如 `/api/arcade/...` 502、
 * `/api/auth/get-session` 返回形状不对）。只看截图分不出来，
 * 看 console 又常常什么都没打（fetch 失败不一定上 console）。
 *
 * 用法（任意目录，带路径）：
 *   node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/cdp-net-fail.js 4183
 *   node tools/cdp-net-fail.js 4183 15     # 监听 15 秒
 *
 * 只读：只订阅 Network 事件，不改任何请求。
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 12);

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
  const ws = new WS(tab.webSocketDebuggerUrl, { perMessageDeflate: false, maxPayload: 64 * 1024 * 1024 });
  let id = 0;
  const pending = new Map();
  const t0 = Date.now();
  const reqById = new Map();
  const fails = [];
  const all = [];

  await new Promise((res, rej) => { ws.once('open', res); ws.once('error', rej); });
  ws.on('message', (buf) => {
    const m = JSON.parse(buf.toString());
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); return; }
    const p = m.params;
    if (m.method === 'Network.requestWillBeSent') {
      reqById.set(p.requestId, { url: p.request.url, method: p.request.method, at: Date.now() - t0 });
    } else if (m.method === 'Network.responseReceived') {
      const r = reqById.get(p.requestId);
      if (!r) return;
      r.status = p.response.status;
      r.type = p.type;
      const short = r.url.replace(/^https?:\/\/[^/]+/, '');
      all.push({ ...r, short });
      if (p.response.status >= 400) {
        fails.push({ ...r, short });
      }
    } else if (m.method === 'Network.loadingFailed') {
      const r = reqById.get(p.requestId);
      if (!r) return;
      const short = r.url.replace(/^https?:\/\/[^/]+/, '');
      fails.push({ ...r, short, status: 'FAILED', error: p.errorText });
    }
  });
  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    pending.set(myId, resolve);
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
  });

  await send('Network.enable');
  console.log(`监听 ${waitSec}s …（现在刷新页面/等它自己走）`);

  await new Promise((r) => setTimeout(r, waitSec * 1000));

  console.log(`\n=== 共 ${all.length} 个响应，失败 ${fails.length} 个 ===`);
  if (!fails.length) {
    console.log('✓ 没有 4xx/5xx/失败请求 —— 问题不在网络上，看 console 或 DOM');
  }
  for (const f of fails) {
    console.log(`  ${String(f.at).padStart(6)}ms  ${String(f.status).padEnd(7)} ${f.method} ${f.short.slice(0, 110)}${f.error ? '  (' + f.error + ')' : ''}`);
  }
  ws.close();
})();
