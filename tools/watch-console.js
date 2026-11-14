/*
 * 带时间戳捕获页面 console 输出（含 warn/error）。
 *
 * 为什么需要：卡带里"动画没播完/卡住"这类问题，症状在画面上，
 * **判定依据在 console**（例如 ChoreographyBridge 的 watchdog 会明确打出
 * "animation timed out after 10000 ms — force-completing"）。
 * 只看截图无法区分"动画正常播完"和"卡满超时后被强制收尾"——
 * 两者在截图上的时长可能只差一两秒，但含以上完全不同。
 *
 * 用法：
 *   node tools/watch-console.js <url片段> <秒数> [输出文件]
 *   node tools/watch-console.js 4183 20 build/frames/console.jsonl
 *
 * 只读：只订阅 Runtime.consoleAPICalled / Log.entryAdded，不注入任何东西。
 */
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 15);
const outFile = process.argv[4] || '/tmp/console.jsonl';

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

/** 把 console 参数拼成一行文本（对象尽量序列化，失败就退化成 String）。 */
function argText(a) {
  if (!a) return '';
  if (a.type === 'string') return a.value;
  if (a.value !== undefined) return typeof a.value === 'string' ? a.value : JSON.stringify(a.value);
  if (a.description) return a.description;
  return a.type || '';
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
  const lines = [];
  const t0 = Date.now();

  await new Promise((res, rej) => { ws.once('open', res); ws.once('error', rej); });
  ws.on('message', (buf) => {
    const m = JSON.parse(buf.toString());
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); return; }
    if (m.method === 'Runtime.consoleAPICalled') {
      const p = m.params;
      const ms = Date.now() - t0;
      const text = (p.args || []).map(argText).join(' ');
      const level = p.type || 'log';
      // 只留可能有信息量的行，避免 Live2D 刷屏把关键行冲掉
      if (/ChoreographyBridge|CakeDuel|arcade\/client|ERROR|Error|error|watchdog|timed out|Force-completing|Invalid payload/i.test(text)) {
        lines.push({ ms, level, text: text.slice(0, 500) });
        console.log(`  ${String(ms).padStart(6)}ms [${level}] ${text.slice(0, 220)}`);
      }
    } else if (m.method === 'Log.entryAdded') {
      const e = m.params.entry;
      const ms = Date.now() - t0;
      if (/error|warn/i.test(e.level || '') && /arcade|CakeDuel|Invalid|timed out/i.test(e.text || '')) {
        lines.push({ ms, level: e.level, text: (e.text || '').slice(0, 500) });
        console.log(`  ${String(ms).padStart(6)}ms [${e.level}] ${(e.text || '').slice(0, 220)}`);
      }
    }
  });

  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    pending.set(myId, resolve);
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
  });

  await send('Runtime.enable');
  await send('Log.enable');
  console.log(`已接入 console，监听 ${waitSec}s…（现在去触发质疑）`);

  await new Promise((r) => setTimeout(r, waitSec * 1000));

  fs.writeFileSync(outFile, lines.map((l) => JSON.stringify(l)).join('\n') + (lines.length ? '\n' : ''));

  // 直接给出判据，不用人再读一遍
  const wd = lines.filter((l) => /timed out|watchdog/i.test(l.text));
  const forcec = lines.filter((l) => /Force-completing previous/i.test(l.text));
  console.log('');
  console.log(`命中 ${lines.length} 行，已存 ${outFile}`);
  console.log(wd.length
    ? `★ watchdog 触发 ${wd.length} 次 ⇒ 动画**没有自己播完**，是超时后被强制收尾：`
    : '✓ 没有 watchdog 超时 ⇒ 动画自己播完了');
  for (const w of wd) console.log(`   ${w.ms}ms  ${w.text.slice(0, 120)}`);
  if (forcec.length) {
    console.log(`★ 另有 ${forcec.length} 次「Force-completing previous」⇒ 上一个 effect 还没结束就又 play 了（说明串联时没等完）`);
  }
  ws.close();
})();
