/*
 * 蛋糕对决「卡住」一键诊断。
 *
 * 为什么不让你记三个工具：卡住时人心急，最容易漏跑其中一个，然后拿着半个证据
 * 又猜一轮（这两天已经来回好几趟了）。这个脚本把三件事顺序做完并直接给结论：
 *
 *   ① 读前端 fiber 的真实状态  → 判"谁该动"（前端规则 vs 界面文案 vs 手牌 cursor）
 *   ② 扫 Java 日志             → 判"回合有没有废掉"（SpeechQueue 越界 / 大脑失败）
 *   ③ 对比两边                → 给出一个结论，并说下一步该看什么
 *
 * 用法（任意目录都行，带绝对路径）：
 *   node /home/siniplise/WorkBuddy/NoriOS-JavaBackend/tools/cake-doctor.js
 *   node tools/cake-doctor.js 4183          # 指定端口片段
 *
 * 只读：不点任何东西、不改局面。
 */
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const ROOT = path.resolve(__dirname, '..');
const PORT = Number(process.env.CDP_PORT || 9333);
const frag = process.argv[2] || '4183';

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

const FIBER_EXPR = require(path.join(__dirname, 'cake-state-expression.js'));

async function readFrontend() {
  const tabs = await httpJson('/json/list');
  const tab = tabs.find((t) => (t.url || '').includes(frag));
  if (!tab) throw new Error(`没找到含 ${frag} 的标签（Edge 没起？）`);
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
  const r = await send('Runtime.evaluate', { expression: FIBER_EXPR, returnByValue: true, awaitPromise: true });
  const raw = r.result && r.result.result && r.result.result.value;
  ws.close();
  if (!raw) throw new Error('页面求值失败（JS 线程可能被卡死 —— 这本身就是"卡住"的证据）');
  return JSON.parse(raw);
}

function scanLog() {
  const p = path.join(ROOT, 'build', 'run-log-path.txt');
  let logFile = path.join(ROOT, 'build', 'java-run.log');
  try {
    const t = fs.readFileSync(p, 'utf8').trim();
    if (t) logFile = t;
  } catch { /* 用默认路径 */ }
  if (!fs.existsSync(logFile)) {
    return { ok: false, logFile, note: '日志文件不存在（IDEA 2026.3 不再写 ij_run_*.log，见 README）' };
  }
  const text = fs.readFileSync(logFile, 'utf8');
  const lines = text.split('\n');
  const count = (s) => lines.filter((l) => l.includes(s)).length;
  // 只看最后一次启动之后的部分：找最后一条 Started
  let start = 0;
  for (let i = lines.length - 1; i >= 0; i--) {
    if (lines[i].includes('Started NoriBackendApplication')) { start = i; break; }
  }
  const tail = lines.slice(start);
  const tcount = (s) => tail.filter((l) => l.includes(s)).length;
  return {
    ok: true,
    logFile,
    speechQueueViolations: tcount('SpeechQueue 只能由属主线程'),
    brainFailures: tcount('大脑失败'),
    retries: tcount('后重试问大脑'),
    lastDriverLines: tail.filter((l) => l.includes('driver.GameDriverService')).slice(-4),
  };
}

(async () => {
  console.log('══════ 蛋糕对决诊断 ══════\n');

  // ① 前端
  console.log('① 前端真实状态');
  let fe = null;
  try {
    fe = await readFrontend();
    if (fe.error) {
      console.log(`   ⚠ ${fe.error}`);
    } else {
      const g = fe.game || {};
      console.log(`   phase=${g.phase} attackerIndex=${g.attackerIndex} gameEnded=${g.gameEnded}`);
      console.log(`   前端规则复算：该 ${fe.frontendSaysPlayerTurn ? '玩家' : 'Nori'} 动`);
      console.log(`   界面文案    ：${(fe.uiTurnText || []).join(' / ') || '(没识别到)'}`);
      console.log(`   手牌 cursor ：${fe.handCursor}`);
      console.log(`   合法动作    ：${JSON.stringify(fe.legalActionTypes)}`);
    }
  } catch (e) {
    console.log(`   ⚠ ${e.message}`);
  }

  // ② Java 日志
  console.log('\n② Java 日志（本次启动以来）');
  const log = scanLog();
  if (!log.ok) {
    console.log(`   ⚠ ${log.note}`);
  } else {
    console.log(`   日志：${log.logFile}`);
    console.log(`   SpeechQueue 越界：${log.speechQueueViolations}`);
    console.log(`   大脑失败        ：${log.brainFailures}（其中主动重试 ${log.retries} 次）`);
    for (const l of log.lastDriverLines) console.log(`   · ${l.replace(/^.*driver\.GameDriverService:\d+ - /, '')}`);
  }

  // ③ 结论
  console.log('\n══════ 结论 ══════');
  const s = log.ok ? log.speechQueueViolations : 0;
  if (s > 0) {
    console.log('★ 回合已废：日志里有 SpeechQueue 跨线程越界。');
    console.log('  说明有代码在非 loop 线程碰了语音队列，异常吞掉了整回合的指令。');
    console.log('  看 docs/GAME_DRIVERS.md §0.8。');
  } else if (fe && !fe.error && fe.frontendSaysPlayerTurn && !(fe.uiTurnText || []).some((t) => t.includes('你的'))) {
    console.log('★ 前端自己僵住：按前端规则该玩家动，但界面不给你操作。');
    console.log('  这是发行包 isMyTurn/runtimeState 不同步（见 §0.10），driver 无解。');
    console.log('  只能 F5。复发时请把这整段输出发出来。');
  } else if (fe && !fe.error && fe.frontendSaysPlayerTurn && fe.handCursor === 'not-allowed') {
    console.log('★ 前端禁了手牌但规则说该你动 —— 同上，发行包侧问题。');
  } else if (fe && !fe.error && !fe.frontendSaysPlayerTurn) {
    console.log('● 现在轮不到你（按规则该 Nori 动）。');
    console.log('  若她一直不动，看上面 ② 的失败计数；为 0 就等一会儿再跑一次这个脚本。');
  } else if (fe && !fe.error) {
    console.log('✓ 现在该你操作，界面也正常。没有卡住。');
  } else {
    console.log('⚠ 拿不到前端状态，无法下结论。先确认 Edge 9333 活着、页面在蛋糕对决里。');
  }
  console.log('');
})();
