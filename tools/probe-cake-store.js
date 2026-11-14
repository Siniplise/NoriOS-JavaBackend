/*
 * 从 React fiber 里读出蛋糕对决的实时 store 状态。
 *
 * 为什么要读 fiber：前端和 driver 可能对**同一份 gameState** 得出不同结论。
 * 只读 Java 日志只能看到一边；只截图看不出 isMyTurn / legalActions / activeEffect。
 * 而这三样恰恰是"手牌为什么点不动"的全部判据（GameScreen 里
 * C = actionPending || !isMyTurn || !hasClaim || R || activeEffect != null）。
 *
 * 做法：从某个 DOM 节点的 __reactFiber$* 往上走，找到 memoizedState 里带
 * runtimeState/isMyTurn 的那个 hook。只读，不改任何东西。
 *
 * 用法：node tools/probe-cake-store.js [url片段]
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
    // 找任意带 fiber 的 DOM 节点（生产构建里 key 形如 __reactFiber$xxx）
    function fiberOf(el) {
      const k = Object.keys(el).find(x => x.startsWith('__reactFiber$'));
      return k ? el[k] : null;
    }
    let rootFiber = null;
    for (const el of document.querySelectorAll('*')) {
      const f = fiberOf(el);
      if (f) { rootFiber = f; break; }
    }
    if (!rootFiber) return JSON.stringify({ error: '页面上找不到 react fiber' });

    // 先向上走到根（避免只看到子树）
    let root = rootFiber;
    while (root.return) root = root.return;

    const found = [];
    const seenFiber = new Set();
    function scanFiber(f) {
      if (!f || seenFiber.has(f)) return;
      seenFiber.add(f);
      // hooks 链
      let h = f.memoizedState, guard = 0;
      while (h && guard++ < 80) {
        const s = h.memoizedState;
        if (s && typeof s === 'object') {
          if ('runtimeState' in s && 'activeEffect' in s) found.push(s);
          else if (s.current && typeof s.current === 'object' && 'runtimeState' in s.current) found.push(s.current);
        }
        h = h.next;
      }
      // class 组件的 state（CakeDuelController 之类）
      if (f.stateNode && f.stateNode.state && typeof f.stateNode.state === 'object') {
        const st = f.stateNode.state;
        if ('runtimeState' in st) found.push(st);
      }
      scanFiber(f.child);
      scanFiber(f.sibling);
    }
    scanFiber(root);

    if (!found.length) {
      // 退一步：直接把所有 fiber 上能看到的 "phase/attackerIndex" 组合挖出来
      const guesses = [];
      const seen2 = new Set();
      (function deep(f) {
        if (!f || seen2.has(f)) return;
        seen2.add(f);
        const props = f.memoizedProps;
        if (props && typeof props === 'object' && props.game && typeof props.game === 'object'
            && 'phase' in props.game) {
          guesses.push(props.game);
        }
        deep(f.child); deep(f.sibling);
      })(root);
      if (guesses.length) {
        const g = guesses[0];
        return JSON.stringify({
          note: '没找到 store，但找到了带 game 的 props',
          phase: g.phase, attackerIndex: g.attackerIndex,
          gameEnded: g.gameEnded === undefined ? 'MISSING' : g.gameEnded,
          players: (g.players || []).map(p => ({ hand: (p.hand || []).length, cakes: p.cakes, bl: (p.claimBlacklist || []).length })),
        }, null, 1);
      }
      return JSON.stringify({ error: 'fiber 树里没有 runtimeState（可能不在蛋糕界面）' });
    }

    const st = found[0];
    const g = st.runtimeState && st.runtimeState.game;
    const hasClaim = (st.legalActions || []).some(a => a.type === 'claim');
    return JSON.stringify({
      isMyTurn: st.isMyTurn,
      actionPending: st.actionPending,
      activeEffect: st.activeEffect ? st.activeEffect.type : null,
      legalCount: (st.legalActions || []).length,
      legalTypes: (st.legalActions || []).map(a => a.type),
      handCount: (st.zoneCards && st.zoneCards.playerHand || []).length,
      phase: g ? g.phase : null,
      attackerIndex: g ? g.attackerIndex : null,
      gameEnded: g ? (g.gameEnded === undefined ? 'MISSING' : g.gameEnded) : null,
      boutWinners: g ? g.boutWinners : null,
      players: g ? (g.players || []).map(p => ({ hand: (p.hand || []).length, cakes: p.cakes, bl: (p.claimBlacklist || []).length })) : null,
      whyDisabled: {
        actionPending: !!st.actionPending,
        notMyTurn: !st.isMyTurn,
        noClaimAction: !hasClaim,
        activeEffect: st.activeEffect != null,
      },
    }, null, 1);
  })()`;

  const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  const raw = r.result && r.result.result && r.result.result.value;
  console.log(raw || JSON.stringify(r.result, null, 1).slice(0, 800));
  ws.close();
})();
