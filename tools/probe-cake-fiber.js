/*
 * 从 React fiber 里**逐字段**重建蛋糕对决的状态。
 *
 * 为什么不能直接找 store：zustand 的 useStore 在 fiber 里存的是
 * **selector 的结果值**（`b(y => y.isMyTurn)` 存的是一个布尔），不是 store 对象。
 * 所以按 `runtimeState` 这个键去找永远是空 —— 必须扫全部 hook 值，按特征认。
 *
 * 认什么：
 *   · 有 phase + attackerIndex 的对象          ⇒ game
 *   · 元素形如 {type:'claim'|'pass'|...} 的数组 ⇒ legalActions
 *   · 布尔值不好认，就不强求（改用 legalActions 长度推 isMyTurn）
 *
 * 用法：node tools/probe-cake-fiber.js [url片段]
 */
const http = require('node:http');
const path = require('node:path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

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

  const expr = `(() => {
    function fiberOf(el) {
      const k = Object.keys(el).find(x => x.startsWith('__reactFiber$'));
      return k ? el[k] : null;
    }
    let any = null;
    for (const el of document.querySelectorAll('*')) {
      const f = fiberOf(el);
      if (f) { any = f; break; }
    }
    if (!any) return JSON.stringify({ error: '找不到 react fiber' });
    let root = any;
    while (root.return) root = root.return;

    const isGame = (o) => o && typeof o === 'object' && !Array.isArray(o)
      && 'phase' in o && 'attackerIndex' in o && 'players' in o;
    // ★ 关键：store 里存的是 runtimeState = {game, tutorial, ...}，
    //   而真正要的是它里面的 .game。只认顶层会把整棵树扫遍也找不到（踩过）。
    const asGame = (o) => {
      if (isGame(o)) return o;
      if (o && typeof o === 'object' && !Array.isArray(o) && isGame(o.game)) return o.game;
      return null;
    };
    // 蛋糕的合法动作只有这几种；限定住才不会把邮件的 [{type:'mail',...}] 收进来
    const ACTION_TYPES = ['claim', 'pass', 'concede', 'challenge', 'pick'];
    const isActs = (a) => Array.isArray(a) && a.length > 0
      && a.every(x => x && typeof x === 'object' && ACTION_TYPES.indexOf(x.type) >= 0);

    const games = [], acts = [], effects = [], zones = [], booleans = [];
    const seen = new Set();
    let nodes = 0;

    (function walk(f) {
      if (!f || seen.has(f)) return;
      seen.add(f);
      nodes++;
      // hooks 链
      let h = f.memoizedState, guard = 0;
      while (h && guard++ < 100) {
        const v = h.memoizedState;
        const gv = asGame(v);
        if (gv) games.push(gv);
        else if (isActs(v)) acts.push(v);
        else if (typeof v === 'boolean') booleans.push(v);
        else if (v && typeof v === 'object' && !Array.isArray(v)) {
          if ('type' in v && typeof v.type === 'string' && 'pile' in v) effects.push(v);
          if ('playerHand' in v) zones.push(v);
        }
        h = h.next;
      }
      // props 里也可能挂着 game（某些组件直接收 props）
      const p = f.memoizedProps;
      if (p && typeof p === 'object') {
        const pg = asGame(p.game);
        if (pg) games.push(pg);
        if (isActs(p.legalActions)) acts.push(p.legalActions);
      }
      walk(f.child);
      walk(f.sibling);
    })(root);

    const out = { nodes, gameCount: games.length, actCount: acts.length };
    // ★ 把**每一份** game 都列出来：fiber 里同时存在多份（store 的、props 的、
    //   旧渲染残留的），只取"最后一个"可能取到陈旧的。要按 lastEventId 判断谁最新。
    out.games = games.map(g => ({
      lastEventId: g.lastEventId,
      phase: g.phase,
      attackerIndex: g.attackerIndex,
      boutWinners: g.boutWinners,
      gameEnded: 'gameEnded' in g ? g.gameEnded : 'MISSING',
      hands: (g.players || []).map(x => (x.hand || []).length),
      cakes: (g.players || []).map(x => x.cakes),
    }));
    if (games.length) {
      // 取 lastEventId 最大的那份（真正的当前局面）
      let g = games[0];
      for (const x of games) {
        if (typeof x.lastEventId === 'number' && typeof g.lastEventId === 'number'
            ? x.lastEventId > g.lastEventId : false) g = x;
      }
      out.game = {
        phase: g.phase,
        attackerIndex: g.attackerIndex,
        boutWinners: g.boutWinners,
        gameEnded: 'gameEnded' in g ? g.gameEnded : 'MISSING',
        attackingClaim: g.attackingClaim ? g.attackingClaim.claim : null,
        blockingClaim: g.blockingClaim ? g.blockingClaim.claim : null,
        players: (g.players || []).map(x => ({
          hand: (x.hand || []).length, cakes: x.cakes,
          bl: (x.claimBlacklist || []).length,
        })),
      };
    }
    if (acts.length) out.legalActionTypes = acts[acts.length - 1].map(a => a.type);
    else out.legalActionTypes = '(none)';
    out.booleanHookCount = booleans.length;
    if (zones.length) out.zoneHand = (zones[0].playerHand || []).length;
    if (effects.length) out.activeEffect = effects[0].type;

    // 前端的规则复算：Bs = 该谁动
    if (out.game) {
      const g = games[games.length - 1];
      const Bs = g.phase === 'attack' ? g.attackerIndex
        : g.phase === 'block' ? 1 - g.attackerIndex
        : g.phase === 'review' ? g.attackerIndex
        : (g.pickPhaseEffects && g.pickPhaseEffects[0] ? g.pickPhaseEffects[0].player : null);
      out.frontendActingIndex = Bs;
      out.frontendSaysPlayerTurn = Bs === 0;
      // rX() 第一行：if (t.gameEnded !== null) return []  —— 缺失也算"非 null"
      out.rXWouldReturnEmpty = ('gameEnded' in g) ? (g.gameEnded !== null) : true;
    }
    // 界面文案直接读，避免我再靠 isMyTurn 反推
    const banner = (document.body.innerText || '').replace(/\\s+/g, ' ');
    const turnText = ['你的进攻回合', 'Nori 正在进攻', '你的防守回合', 'Nori 正在防守',
                      '要质疑吗', 'Nori 正在考虑', '你的回合', 'Nori 回合',
                      '你的阶段', 'Nori 正在选']
      .filter(k => banner.indexOf(k) >= 0);
    out.uiTurnText = turnText;
    // 手牌是否可点（客观信号）
    const img = [...document.querySelectorAll('img')].find(i => {
      const r = i.getBoundingClientRect();
      return r.width > 100 && r.height > 120 && r.y > innerHeight * 0.55;
    });
    if (img) {
      const r = img.getBoundingClientRect();
      const hit = document.elementFromPoint(Math.round(r.x + r.width / 2), Math.round(r.y + r.height / 2));
      out.handCursor = hit ? getComputedStyle(hit).cursor : null;
    }
    return JSON.stringify(out, null, 1);
  })()`;

  const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  const raw = r.result && r.result.result && r.result.result.value;
  console.log(raw || JSON.stringify(r.result, null, 1).slice(0, 900));
  ws.close();
})();
