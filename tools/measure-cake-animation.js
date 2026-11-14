/*
 * 精确测量蛋糕对决「质疑揭示动画」的真实时长。
 *
 * 为什么必须实测：前端 bundle 里的常量（1000+3000=4000）只覆盖了
 * 「质疑!」+「胜利/失败」两段，**没算**之后的「第 N 局」横幅。
 * 靠常量拍板会少算一整段，于是她在一半动画上就出手了（"抢"）。
 *
 * 做法：高频轮询页面文本，记录每个横幅出现的时刻，直到回到可操作界面。
 * 只读，不点任何东西。
 *
 * 用法：node tools/measure-cake-animation.js [秒数，默认 20]
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';
const waitSec = Number(process.argv[3] || 20);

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
  const ws = new WS(tab.webSocketDebuggerUrl, { perMessageDeflate: false, maxPayload: 256 * 1024 * 1024 });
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

  // 页面文本里出现的"横幅关键词"，按出现顺序排
  const KEYWORDS = ['质疑', '胜利', '失败', '正在进攻', '第 1 局', '第 2 局', '第 3 局',
    '你的进攻回合', '你的防守回合', '要质疑吗', 'Nori 正在进攻', 'Nori 正在防守'];

  const probe = `(() => {
    const t = (document.body.innerText || '').replace(/\\s+/g, ' ');
    return JSON.stringify({ now: Date.now(), text: t.slice(0, 400) });
  })()`;

  const t0 = Date.now();
  const samples = [];
  const marks = [];
  let lastTag = '';

  console.log(`测 ${waitSec}s，每 150ms 采样一次…（现在去点「戳穿谎言」）`);

  while (Date.now() - t0 < waitSec * 1000) {
    const r = await send('Runtime.evaluate', { expression: probe, returnByValue: true, awaitPromise: true });
    const raw = r && r.result && r.result.result && r.result.result.value;
    if (raw) {
      const { now, text } = JSON.parse(raw);
      const ms = now - t0;
      samples.push({ ms, text });
      const hits = KEYWORDS.filter((k) => text.includes(k));
      const tag = hits.join('|');
      if (tag !== lastTag) {
        marks.push({ ms, tag: tag || '(无关键词)' });
        console.log(`  ${String(ms).padStart(6)}ms  ${tag || '(无关键词)'}`);
        lastTag = tag;
      }
    }
    await new Promise((r2) => setTimeout(r2, 150));
  }

  // ★ 判定「动画段落」的正确方式：从第一次出现**横幅关键词**开始，
  //   到之后第一次**完全没有横幅关键词**（=回到可操作界面）为止。
  //
  //   原先的写法是找 tag 里含"回合"的样本作为结束点 —— 那是错的：
  //   动画结束后界面可能停在"Nori 正在进攻"（没有"回合"字样），于是一次也测不出来，
  //   只会打印"没测到完整一段"。而那恰恰是最需要数字的时候。
  //   踩过一次（2026-11-15），别再按界面文案找结束点。
  const BANNER = ['质疑', '胜利', '失败', '第 1 局', '第 2 局', '第 3 局', '第 4 局', '第 5 局'];
  const isBanner = (tag) => BANNER.some((k) => tag.includes(k)) && !tag.includes('要质疑吗');
  // 注意 "要质疑吗" 是**操作面板**（含"质疑"二字），不能算横幅。

  const first = marks.find((m) => isBanner(m.tag));
  // ★ 必须从**最后一段**横幅之后找结束点。
  //   动画是「质疑!」→「胜负」→「第 N 局」**多段**，段与段之间会有几十~几百毫秒的
  //   空档（横幅淡出、下一段还没淡入）。按"第一个干净样本"算会把 5741ms 低估成 2463ms
  //   —— 这个错比不测更危险：它会让下一个看数字的人把窗口配小。
  //   （2026-11-15 实测数据：4461 质疑! / 6924 空档 / 7492 失败 / 10202 干净）
  const bannerSamples = marks.filter((m) => isBanner(m.tag));
  const lastBanner = bannerSamples.length ? bannerSamples[bannerSamples.length - 1] : null;
  const end = lastBanner && marks.find((m) => m.ms > lastBanner.ms && !isBanner(m.tag));

  console.log('');
  if (first && end) {
    console.log(`首段横幅 ${first.ms}ms → 末段横幅 ${lastBanner.ms}ms → 画面干净 ${end.ms}ms`);
    console.log(`⇒ 动画总时长约 ${end.ms - first.ms}ms`);
    console.log('   （静默窗口必须 ≥ 这个数；Pacer.REVEAL_TOTAL_MS 的注释里记着实测值）');
  } else if (first) {
    console.log(`横幅从 ${first.ms}ms 开始，但采样结束时还没干净（窗口太短，加大秒数）`);
  } else {
    console.log('没测到横幅（可能这次没有触发揭示，或已错过起点）');
  }
  console.log('');
  console.log('所有标记：');
  for (const m of marks) {
    console.log(`  ${String(m.ms).padStart(6)}ms  ${m.tag}`);
  }
  ws.close();
})();
