/*
 * 蛋糕对决「质疑揭示」全过程探针：把三个信号放在同一条时间轴上。
 *
 * 为什么必须三条一起看：
 *   1. console 的 `ChoreographyBridge ... timed out` —— 判"动画是自己播完的，
 *      还是卡满 10 秒被强制收尾的"。只看截图分不出这两者。
 *   2. 手牌是否禁用（cursor/disabled）—— 这是**玩家能不能操作**的客观信号，
 *      也是 activeEffect != null 的外显（GameScreen 里 `C = ... || activeEffect != null`）。
 *   3. 页面文本 —— 判断播到哪一段横幅（质疑! / 胜负 / 第 N 局）。
 *
 * 三者对齐之后，"静默窗口该多长"就不再靠推算，而是读出来。
 *
 * 用法：node tools/probe-cake-reveal.js [url片段] [秒数]
 */
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 24);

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

function argText(a) {
  if (!a) return '';
  if (a.type === 'string') return a.value;
  if (a.value !== undefined) return typeof a.value === 'string' ? a.value : JSON.stringify(a.value);
  return a.description || a.type || '';
}

// 采样：页面文本 + 手牌是否禁用（取第一张手牌卡的 cursor）
const SAMPLE = `(() => {
  const txt = (document.body.innerText || '').replace(/\\s+/g, ' ');
  // 手牌：找带 hand 语义的可点容器，退化成"任意 cursor:not-allowed 的卡"
  let disabled = null;
  const imgs = [...document.querySelectorAll('img')].filter(i => {
    const r = i.getBoundingClientRect();
    return r.width > 40 && r.height > 60 && r.y > innerHeight * 0.55;
  });
  if (imgs.length) {
    const el = imgs[0].closest('[class]') || imgs[0];
    const cs = getComputedStyle(el);
    const anc = imgs[0].parentElement ? getComputedStyle(imgs[0].parentElement) : cs;
    disabled = cs.cursor === 'not-allowed' || anc.cursor === 'not-allowed' || !!el.disabled;
  }
  return JSON.stringify({ now: Date.now(), txt: txt.slice(0, 300), disabled });
})()`;

const BANNER = ['质疑', '胜利', '失败', '第 1 局', '第 2 局', '第 3 局', '第 4 局', '第 5 局'];
const isBanner = (t) => BANNER.some((k) => t.includes(k)) && !t.includes('要质疑吗');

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
  const consoleLines = [];

  await new Promise((res, rej) => { ws.once('open', res); ws.once('error', rej); });
  ws.on('message', (buf) => {
    const m = JSON.parse(buf.toString());
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); return; }
    if (m.method === 'Runtime.consoleAPICalled') {
      const text = (m.params.args || []).map(argText).join(' ');
      if (/ChoreographyBridge|CakeDuel|timed out|Force-completing/i.test(text)) {
        consoleLines.push({ ms: Date.now() - t0, text: text.slice(0, 300) });
      }
    }
  });
  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    pending.set(myId, resolve);
    ws.send(JSON.stringify({ id: myId, method, params: params || {} }));
  });

  await send('Runtime.enable');
  console.log(`采样 ${waitSec}s，每 120ms 一次…（现在去点「戳穿谎言」）`);

  const samples = [];
  while (Date.now() - t0 < waitSec * 1000) {
    const r = await send('Runtime.evaluate', { expression: SAMPLE, returnByValue: true, timeout: 3000 });
    const raw = r && r.result && r.result.result && r.result.result.value;
    if (raw) {
      const s = JSON.parse(raw);
      samples.push({ ms: s.now - t0, txt: s.txt, disabled: s.disabled });
    } else {
      // 页面忙到求值超时：这本身就是"卡住"的证据，记下来
      samples.push({ ms: Date.now() - t0, txt: '(求值超时)', disabled: null });
    }
    await new Promise((r2) => setTimeout(r2, 120));
  }

  fs.writeFileSync('build/frames/reveal-probe.json',
    JSON.stringify({ samples, consoleLines }, null, 1));

  // ── 汇总 ─────────────────────────────────────────────
  console.log('\n=== console（与动画相关）===');
  for (const c of consoleLines) console.log(`  ${String(c.ms).padStart(6)}ms  ${c.text.slice(0, 130)}`);
  if (!consoleLines.length) console.log('  （无）');

  console.log('\n=== 横幅与手牌状态变化 ===');
  let prev = '';
  let prevDis = null;
  for (const s of samples) {
    const tag = isBanner(s.txt) ? 'BANNER' : 'clean';
    if (tag !== prev || s.disabled !== prevDis) {
      const b = (s.txt.match(/质疑|胜利|失败|第 \d 局/g) || []).join(',');
      console.log(`  ${String(s.ms).padStart(6)}ms  ${tag.padEnd(6)} disabled=${s.disabled}  ${b}`);
      prev = tag;
      prevDis = s.disabled;
    }
  }

  // 手牌从禁用恢复到可用的时间点 = 玩家真正能操作的时刻
  const firstDis = samples.find((s) => s.disabled === true);
  const back = firstDis && samples.find((s) => s.ms > firstDis.ms && s.disabled === false);
  const lastBanner = [...samples].reverse().find((s) => isBanner(s.txt));

  console.log('');
  if (firstDis && back) {
    console.log(`★ 手牌被禁用 ${firstDis.ms}ms → 恢复可用 ${back.ms}ms（共 ${back.ms - firstDis.ms}ms）`);
    console.log(`   ⇒ 这段时间玩家点不了，我们也不该发指令。静默窗口至少要覆盖到 ${back.ms - firstDis.ms}ms。`);
  } else if (firstDis) {
    console.log(`★ 手牌从 ${firstDis.ms}ms 起一直禁用，采样结束时还没恢复（窗口太短或真卡死）`);
  } else {
    console.log('这次没采到禁用态（可能没触发揭示，或动画太快）');
  }
  if (lastBanner) console.log(`   最后一段横幅出现在 ${lastBanner.ms}ms`);
  const wd = consoleLines.filter((c) => /timed out/i.test(c.text));
  console.log(wd.length
    ? `\n★ watchdog 触发 ${wd.length} 次 ⇒ 动画**没有自己播完**（等满了 10s 才被强制收尾）`
    : '\n✓ 无 watchdog 超时 ⇒ 动画自己播完了');
  ws.close();
})();
