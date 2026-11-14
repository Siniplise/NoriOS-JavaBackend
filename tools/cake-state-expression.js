/*
 * 读蛋糕对决前端状态的 CDP 表达式（共享）。
 *
 * 为什么单独抽一个文件：probe-cake-fiber.js 和 cake-doctor.js 都要这段东西。
 * 早先 cake-doctor 用"读 probe 源码再 split 出模板字符串"的办法复用，
 * 分隔符写错了一次（`})()` 后面紧跟反引号，不是反引号加括号），
 * 结果整段表达式变成 undefined —— 而报错信息只会说"页面求值失败"，
 * 看起来像页面卡死。**共享代码就正常 require，别做字符串手术。**
 */
module.exports = `(() => {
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
  // store 里存的是 runtimeState = {game, tutorial, ...}，要的是里面的 .game
  const asGame = (o) => {
    if (isGame(o)) return o;
    if (o && typeof o === 'object' && !Array.isArray(o) && isGame(o.game)) return o.game;
    return null;
  };
  // 限定住动作类型，否则会把邮件的 [{type:'mail'}] 收进来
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
    const g = games[games.length - 1];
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
  const banner = (document.body.innerText || '').replace(/\\s+/g, ' ');
  out.uiTurnText = ['你的进攻回合', 'Nori 正在进攻', '你的防守回合', 'Nori 正在防守',
                    '要质疑吗', 'Nori 正在考虑', '你的回合', 'Nori 回合',
                    '你的阶段', 'Nori 正在选', 'Nori 正在进攻', '你输了', '你赢了']
    .filter(k => banner.indexOf(k) >= 0);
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
