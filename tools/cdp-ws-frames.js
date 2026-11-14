/*
 * 抓页面收到的 WebSocket 帧（Network.webSocketFrameReceived）。
 *
 * 为什么必须有它：
 *   driver 的全部判断都建立在"上游帧长什么样"之上（playerSide 在哪个字段、
 *   transition 里有几条 patches、version 怎么走）。这些关系一旦靠猜，
 *   代价就是"她说了一句话但棋子没动"这种极难归因的现象 —— 而帧里写得一清二楚。
 *
 * 用法:
 *   node tools/cdp-ws-frames.js [url片段] [秒数] [过滤关键词]
 *   node tools/cdp-ws-frames.js 4183 20 chess
 *
 * 只读：不发任何上行消息（除了自己主动 reload 那一句，可用 --no-reload 关掉）。
 */
const http = require('node:http');
const path = require('node:path');
const fs = require('node:fs');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 15);
const kw = process.argv[4] || '';
const noReload = process.argv.includes('--no-reload');
const outFile = process.env.FRAME_OUT || '/tmp/ws-frames.jsonl';

function httpJson(p) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: PORT, path: p, timeout: 15000 }, (res) => {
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
  const list = await httpJson('/json/list');
  const t = list.find((x) => x.type === 'page' && x.url.includes(frag));
  if (!t) { console.error('没找到含 "' + frag + '" 的标签'); process.exit(1); }

  const ws = new WS(t.webSocketDebuggerUrl, { perMessageDeflate: false });
  let id = 0;
  const pending = new Map();
  const frames = [];

  const send = (method, params) => new Promise((res, rej) => {
    const myId = ++id;
    pending.set(myId, { res, rej });
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
    const timer = setTimeout(() => {
      if (pending.has(myId)) { pending.delete(myId); rej(new Error(method + ' 超时')); }
    }, 10000);
    timer.unref();
  });

  await new Promise((r) => ws.on('open', r));
  ws.on('message', (m) => {
    const j = JSON.parse(m.toString());
    if (j.id && pending.has(j.id)) {
      const p = pending.get(j.id); pending.delete(j.id);
      j.error ? p.rej(new Error(j.error.message)) : p.res(j.result);
      return;
    }
    if (j.method === 'Network.webSocketFrameReceived') {
      frames.push({ dir: 'in', at: Date.now(), payload: j.params.response.payloadData });
    }
    if (j.method === 'Network.webSocketFrameSent') {
      frames.push({ dir: 'out', at: Date.now(), payload: j.params.response.payloadData });
    }
  });

  await send('Network.enable', {});
  if (!noReload) {
    await send('Page.enable', {});
    await send('Runtime.evaluate', { expression: 'location.reload()' }).catch(() => {});
    console.log('已重载页面，开始抓帧 ' + waitSec + 's …');
  } else {
    console.log('抓帧 ' + waitSec + 's（不重载）…');
  }

  await new Promise((r) => setTimeout(r, waitSec * 1000));

  fs.writeFileSync(outFile, frames.map((f) => JSON.stringify(f)).join('\n'));
  const hit = kw ? frames.filter((f) => f.payload.includes(kw)) : frames;
  console.log('共 ' + frames.length + ' 帧（匹配 "' + kw + '" 的 ' + hit.length + ' 帧），全文: ' + outFile);
  for (const f of hit.slice(0, 8)) {
    console.log('  [' + f.dir + '] ' + f.payload.slice(0, 260).replace(/\s+/g, ' '));
  }
  try { ws.close(); } catch (e) { /* ignore */ }
  process.exit(0);
})();
