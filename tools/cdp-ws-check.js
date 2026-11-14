/*
 * 抓页面实际打开的 WebSocket 地址。
 *
 * 为什么必须实测：driver 是靠**下行帧**工作的，帧只有经过我们的 WS 代理才会进 observe()。
 * 如果某一版 bundle 把 WS 地址写成了绝对 URL（直连 4174），driver 就永远收不到东西——
 * 而界面一切正常，看起来"游戏好好的"，极难归因。
 *
 * 做法：连 CDP → Network.enable → 重载页面 → 收集 Network.webSocketCreated。
 * 用法: node tools/cdp-ws-check.js [url片段] [等待秒数]
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 12);

function httpJson(p, method) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: PORT, path: p, method: method || 'GET', timeout: 15000 }, (res) => {
      let b = '';
      res.on('data', (d) => { b += d; });
      res.on('end', () => { try { resolve(JSON.parse(b)); } catch (e) { reject(new Error('非 JSON')); } });
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('CDP 无响应')));
    // ★ 必须 end()：不调用的话请求根本没发出去，只会一路等到 timeout
    //   （我第一次就漏了这句，表现为"CDP 无响应"，而 curl 明明通）
    req.end();
  });
}

(async () => {
  const list = await httpJson('/json/list');
  const t = list.find((x) => x.type === 'page' && x.url.includes(frag));
  if (!t) { console.error('没找到含 "' + frag + '" 的标签'); process.exit(1); }

  const ws = new WS(t.webSocketDebuggerUrl, { perMessageDeflate: false });
  let id = 0;
  const pending = new Map();
  const sockets = [];

  const send = (method, params) => new Promise((res, rej) => {
    const myId = ++id;
    pending.set(myId, { res, rej });
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
    const timer = setTimeout(() => {
      if (pending.has(myId)) { pending.delete(myId); rej(new Error(method + ' 超时')); }
    }, 10000);
    timer.unref();                       // ★ 不 unref 会把进程钉住（踩过）
  });

  await new Promise((r) => ws.on('open', r));
  ws.on('message', (m) => {
    const j = JSON.parse(m.toString());
    if (j.id && pending.has(j.id)) {
      const p = pending.get(j.id); pending.delete(j.id);
      j.error ? p.rej(new Error(j.error.message)) : p.res(j.result);
      return;
    }
    if (j.method === 'Network.webSocketCreated') sockets.push(j.params.url);
  });

  await send('Network.enable', {});
  await send('Page.enable', {});
  await send('Runtime.evaluate', { expression: 'location.reload()' }).catch(() => {});

  await new Promise((r) => setTimeout(r, waitSec * 1000));

  console.log('页面: ' + t.url);
  if (!sockets.length) {
    console.log('  (没有捕获到 WebSocket —— 可能还在加载，或这个页面确实不用 WS)');
  } else {
    for (const u of [...new Set(sockets)]) {
      const port = (u.match(/:(\d+)\//) || [])[1] || '?';
      const tag = port === '4183' ? '✓ 经我们（driver 能看到帧）'
        : port === '4174' ? '✗ 直连游戏（driver 永远收不到帧）' : '(其它)';
      console.log('  ' + u + '   ' + tag);
    }
  }
  try { ws.close(); } catch (e) { /* ignore */ }
  process.exit(0);
})();
