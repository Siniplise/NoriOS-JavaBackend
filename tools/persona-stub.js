#!/usr/bin/env node
/**
 * 25503 临时替身（persona stub）—— **只验契约与链路，不验智能**。
 *
 * ══════════════════════════════════════════════════════════════════════
 * 这是什么
 * ══════════════════════════════════════════════════════════════════════
 * 真人格服务是 `NoriOSNew/Cleaned_Space_Current/01_runtime/persona/n_llm.js`
 * （Node + 真 prompt + 真 LLM）。那份启动依赖 key、上游网络、几千行状态机，
 * 排查"Java 那边写得对不对"时它是个黑盒：分不清是我请求发错了，还是它心情不好。
 *
 * 这个替身反过来：**行为可预测、请求全打印**。
 * 目的只有一个 —— 让 Java 后端与 exe 有个东西可连，从而把"链路通不通"
 * 与"她的智能"这两件事**拆开**验证。
 *
 * ⚠ 边界（别指望它）：
 *   · 不调 LLM ⇒ 台词是固定模板，不会真的读懂局面
 *   · 不读人格文件 ⇒ 没有真记忆、没有情绪演化
 *   · 不落盘（重启即空）—— 临时用，故意的
 *
 * ══════════════════════════════════════════════════════════════════════
 * 两套接口（用户要求：一套接 Java，一套开 25503）
 * ══════════════════════════════════════════════════════════════════════
 * 两组都开在同一个端口（默认 25503），因为**消费方不同、契约不同**：
 *
 *   【J 组】Java 后端（4183）实际调用的 —— 契约取自 Java 侧真实代码：
 *     GET  /state               → AdminPeekController / MemoryStore 读它
 *     POST /game-turn           → HttpGameBrain，形状见 GameTurnRequest/Reply
 *     POST /reset               → AdminOpsController（重置记忆）
 *     POST /nori-scriptline     → 注入"她刚说过这句"
 *     POST /game-note           → 台词被截断的通报（只记不答）
 *     GET  /v1/models           → Java 转发前自检 / exe 探活
 *     POST /v1/chat/completions → Java 转发的落点，也是 exe 的 LLM 出口
 *
 *   【O 组】25503 原版兼容 —— exe / nori_proxy.js 直接调的老路由：
 *     GET  /health, /           → 健康检查（原版首行就是这个）
 *     GET  /memories, /log      → 记忆与日志
 *     GET  /hub-echo            → 只读回执
 *     GET  /segment?text=...    → 分句
 *     POST /act, /reload, /seed → 切剧情阶段 / 重载标准记忆 / 种入初始记忆
 *     POST /nori-chip           → 芯片正文
 *
 * ══════════════════════════════════════════════════════════════════════
 * ★ 核心设计：严格，不做"好心的猜测"
 * ══════════════════════════════════════════════════════════════════════
 * /game-turn 只有在 `legal` 里**真的存在带 id 的项**时才给动作；
 * 否则返回 `actions: [] + ok: true`（这恰是原版"没看懂局面"的真实表现）。
 *
 * 为什么不做兜底猜测（比如"legal 空就随便给个 e2e4"）：
 *   那样 Java 即使把 observation 写成对象、legal 漏了 id，测试也会绿 ——
 *   替身就把唯一的鉴别力让给了运气。**替身太善良 = 测试失去意义。**
 *
 * 同理，cakeduel 不特判"别选 wolfy"：桩只挑第一个 claim:*。
 * 若 Java 错误地把 claim:2 排到前面，它会照选 ⇒ 测试红 ⇒ 问题被正确暴露。
 *
 * ══════════════════════════════════════════════════════════════════════
 * 跑起来
 * ══════════════════════════════════════════════════════════════════════
 *   node tools/persona-stub.js              # 默认 127.0.0.1:25503
 *   PORT=25504 node tools/persona-stub.js   # 换端口（不撞真服务时好用）
 *
 * 自检：
 *   curl 127.0.0.1:25503/health
 *   curl -X POST 127.0.0.1:25503/game-turn -H 'content-type: application/json' \
 *        -d '{"game":"chess","legal":[{"id":"e2e4","desc":"e4"}]}'
 */

'use strict';

const http = require('node:http');

const PORT = Number(process.env.PORT || 25503);
const HOST = process.env.HOST || '127.0.0.1';

/** 假装的模型名。Java 的 /v1/models 会把配置里的名字报出去，这里给个像样的。 */
const MODEL = process.env.OPENAI_MODEL || 'deepseek-v4-pro';

/** 请求体上限：与原版对齐（game-turn 1MB / nori-chip 80KB / 其它 10KB）。 */
const LIMIT_DEFAULT = 1e4;
const LIMIT_GAME = 1e6;
const LIMIT_CHIP = 8e4;

// ─────────────────────────────────────────────────────────────────────
// 状态：一份最小可用的 S（字段对齐原版 /state 的常用项）
// ─────────────────────────────────────────────────────────────────────

function freshState() {
  return {
    v: 2,
    service: 'nori-persona-stub',
    turns: 0,
    act: 0,
    persona: 'stub',
    card: '',
    digest: '',
    notes: '',
    memories: [],
    links: [],
    facts: [],
    working: [],
    log: [],
    gameLog: [],
    hubLog: [],
    startedAt: Date.now(),
  };
}

let S = freshState();

// ─────────────────────────────────────────────────────────────────────
// 小工具
// ─────────────────────────────────────────────────────────────────────

function json(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
  });
  res.end(body);
}

/** 读请求体。超限直接掐断（与原版一致，防止大包把内存吃满）。 */
function readBody(req, limit) {
  return new Promise((resolve) => {
    let raw = '';
    let done = false;
    req.on('data', (c) => {
      if (done) return;
      raw += c;
      if (raw.length > limit) {
        done = true;
        req.destroy();
        resolve('');
      }
    });
    req.on('end', () => {
      if (!done) resolve(raw);
    });
    req.on('error', () => {
      if (!done) resolve('');
    });
  });
}

function parseJson(raw) {
  try {
    return raw ? JSON.parse(raw) : {};
  } catch {
    return {};
  }
}

function ts() {
  return new Date().toTimeString().slice(0, 8);
}

function log(msg) {
  console.log('[' + ts() + '] ' + msg);
}

/** 把长字符串压成一行短摘要，日志里看形状用。 */
function brief(v, max) {
  const s = typeof v === 'string' ? v : JSON.stringify(v);
  if (s == null) return 'null';
  const one = s.replace(/\s+/g, ' ');
  return one.length > (max || 80) ? one.slice(0, max || 80) + '…' : one;
}

// ─────────────────────────────────────────────────────────────────────
// ★ 游戏大脑：/game-turn
// ─────────────────────────────────────────────────────────────────────

/**
 * 从 legal 里挑出**带 id** 的项。
 *
 * <p>这一步就是鉴别力所在：Java 若把 legal 发成 `["e2e4"]`（字符串数组）、
 * 或每项漏了 id，这里筛完就是空 ⇒ 后面老老实实回"没动作"。
 */
function legalWithId(legal) {
  if (!Array.isArray(legal)) return [];
  return legal.filter((x) => x && typeof x === 'object' && x.id != null && String(x.id) !== '');
}

/** 按卡带决定她"做什么"。返回 {actions, clue} */
function decide(game, picks, body) {
  const ids = picks.map((x) => String(x.id));

  switch (game) {
    case 'chess':
      // 象棋：一次一步，取第一个合法走法
      return { actions: [ids[0]], clue: null };

    case 'cakeduel': {
      // 蛋糕对决：优先"宣称"（测试要求动作能翻成 play）。
      // ⚠ 不特判 wolfy：桩只按 legal 顺序挑第一个 claim:*，
      //   这样 Java 若把不该宣称的牌排前面，会被如实选出来 ⇒ 测试红 ⇒ 问题暴露。
      const claim = picks.find((x) => String(x.id).startsWith('claim:'));
      return { actions: [claim ? String(claim.id) : ids[0]], clue: null };
    }

    case 'codenames': {
      // 森林寻宝：给词模式返回 clue；否则翻一张没开过的格子
      if (body.clueMode) {
        return { actions: ['clue'], clue: { word: '水果', count: 2 } };
      }
      const cell = picks.find((x) => String(x.id).startsWith('cell:'));
      return { actions: [cell ? String(cell.id) : ids[0]], clue: null };
    }

    case 'pictionary':
      // 不会走到：gameTurn 里对 pictionary 早退（它不看 legal）。
      // 留着是为了 type 完整 —— 将来若给它加 legal（比如"要不要跳过"）能接上。
      return { actions: [], clue: { word: '三角形', count: 3 } };

    default:
      return { actions: [ids[0]], clue: null };
  }
}

/** 每个卡带一句"像她"的台词。台词不该上屏验证，但 lines 必须非空。 */
const LINES = {
  chess: ['这一步……我想想。', '落子了，你看好。'],
  cakeduel: ['这块蛋糕，我收下了。', '别急着反驳我。'],
  codenames: ['我猜这个。', '应该是它吧？'],
  pictionary: ['画的是……三角形？', '三条边，我认得出来。'],
  default: ['嗯，我看到了。'],
};

function gameTurn(body) {
  const t0 = Date.now();
  const game = String(body.game || '');

  // ── 请求形状体检（这段只打日志，不改变行为）──────────────────────
  // 之所以要打：用户的目标是判断"Java 写得对不对"。
  // 形状一歪，日志立刻能看出歪在哪，不用翻 Java 代码猜。
  const legal = Array.isArray(body.legal) ? body.legal : [];
  const picks = legalWithId(legal);
  const obsType = typeof body.observation;
  log('  · game=' + (game || '(空)')
    + ' observation=' + obsType + (obsType === 'string' ? '(' + body.observation.length + '字)' : '')
    + ' legal=' + legal.length + '项/有效' + picks.length + '项'
    + ' maxActions=' + body.maxActions
    + (body.clueMode ? ' clueMode' : '')
    + (body.image ? ' image=' + brief(body.image, 30) : ''));

  if (legal.length > 0 && picks.length === 0) {
    // 有 legal 但都没有 id —— 最典型的"形状发错"，单独喊一声
    log('  ⚠ legal 里有项但没有 id（Java 应当发 {id, desc}），本次按"没看懂局面"处理');
  }

  // ★ 你画我猜要先于"legal 是否为空"判断：
  //   它压根不选动作，只回一个词（clue），legal 为空是**正常**的。
  //   原先把它放在 legal 检查后面 ⇒ 合法的请求被误判成"看不懂局面"、clue 为 null，
  //   而 Java 的 guessOf() 优先读 clue.word ⇒ 她"说不出画的是什么"。
  if (game === 'pictionary') {
    const lines = LINES.pictionary;
    S.turns += 1;
    log('  → clue={"word":"三角形","count":3}（该卡带不看 legal）');
    return {
      ok: true,
      game,
      actions: [],
      clue: { word: '三角形', count: 3 },
      line: lines.join('\n'),
      lines: lines.slice(),
      emotion: 'curious',
      obeyed: true,
      reason: '替身对任何图都答"三角形"（读不懂图是它的已知局限）',
      ms: Date.now() - t0,
    };
  }

  if (!picks.length) {
    // 严格兜底：和原版一致 —— 看不懂就不动，别乱走
    const lines = ['唔……我看不懂现在的局面。', '你那边还好吗？'];
    return {
      ok: true,
      game: game || null,
      actions: [],
      clue: null,
      line: lines.join('\n'),
      lines,
      emotion: 'doubtful',
      obeyed: true,
      reason: '没有合法动作（legal 为空或无 id）',
      ms: Date.now() - t0,
    };
  }

  const { actions, clue } = decide(game, picks, body);
  const lines = LINES[game] || LINES.default;
  S.turns += 1;
  S.gameLog.push({ at: Date.now(), game, actions, clue });
  if (S.gameLog.length > 200) S.gameLog = S.gameLog.slice(-200);

  log('  → actions=' + JSON.stringify(actions) + (clue ? ' clue=' + brief(clue, 40) : ''));
  return {
    ok: true,
    game,
    actions,
    clue,
    line: lines.join('\n'),
    lines: lines.slice(),
    emotion: 'calm',
    obeyed: true,
    reason: '替身按 legal 顺序取第一个可用动作',
    ms: Date.now() - t0,
  };
}

// ─────────────────────────────────────────────────────────────────────
// /v1/chat/completions：OpenAI 兼容（Java 转发落点 + exe 的 LLM 出口）
// ─────────────────────────────────────────────────────────────────────

/**
 * 生成一句回复。
 *
 * <p>刻意**回显**最后一条 user 消息的一部分：这样在 exe 里一眼就能看出
 * "确实是我的替身答的"，而不是 exe 自己兜底的固定文案 ——
 * 排查"到底走到哪一层"时这个区别非常关键。
 */
function chatText(body) {
  const msgs = Array.isArray(body.messages) ? body.messages : [];
  const lastUser = [...msgs].reverse().find((m) => m && m.role === 'user');
  const said = lastUser && typeof lastUser.content === 'string' ? lastUser.content : '';
  const echo = said.replace(/\s+/g, ' ').trim().slice(0, 30);
  const sysCount = msgs.filter((m) => m && m.role === 'system').length;

  S.turns += 1;
  log('  · messages=' + msgs.length + '（system ' + sysCount + '）model=' + (body.model || '(空)')
    + ' stream=' + !!body.stream + ' user=' + brief(echo || '(无)', 40));

  if (!echo) {
    return '（替身）我在。';
  }
  return '（替身）你说的「' + echo + '」我听到了。';
}

function chatCompletion(body) {
  const now = Math.floor(Date.now() / 1000);
  const text = chatText(body);
  return {
    id: 'chatcmpl-stub-' + now + '-' + (S.turns % 1000),
    object: 'chat.completion',
    created: now,
    model: body.model || MODEL,
    choices: [{
      index: 0,
      message: { role: 'assistant', content: text },
      finish_reason: 'stop',
    }],
    usage: {
      prompt_tokens: 1,
      completion_tokens: text.length,
      total_tokens: 1 + text.length,
    },
  };
}

/** 流式：按 OpenAI 的 SSE 形状逐字吐，最后 [DONE]。 */
function chatStream(res, body) {
  const full = chatCompletion(body);
  const text = full.choices[0].message.content;
  res.writeHead(200, {
    'content-type': 'text/event-stream; charset=utf-8',
    'cache-control': 'no-cache',
    connection: 'keep-alive',
  });

  const send = (obj) => res.write('data: ' + JSON.stringify(obj) + '\n\n');
  const chunk = (delta, finish) => ({
    id: full.id,
    object: 'chat.completion.chunk',
    created: full.created,
    model: full.model,
    choices: [{ index: 0, delta, finish_reason: finish || null }],
  });

  send(chunk({ role: 'assistant', content: '' }));
  // 少分几段即可：目的是"形状对、能拼回去"，不是模拟打字机
  const step = Math.max(1, Math.ceil(text.length / 4));
  for (let i = 0; i < text.length; i += step) {
    send(chunk({ content: text.slice(i, i + step) }));
  }
  send(chunk({}, 'stop'));
  res.write('data: [DONE]\n\n');
  res.end();
}

// ─────────────────────────────────────────────────────────────────────
// 路由
// ─────────────────────────────────────────────────────────────────────

const server = http.createServer(async (req, res) => {
  const url = req.url.split('?')[0];
  const method = req.method;
  const t0 = Date.now();

  // 统一出口日志：哪怕下面 throw 了，也能看到"请求来过、耗时多少"
  res.on('finish', () => {
    log('← ' + method + ' ' + url + ' → ' + res.statusCode + ' (' + (Date.now() - t0) + 'ms)');
  });

  try {
    // ═══════════════════════════════════════════════════════════════
    // 【J 组】Java 契约
    // ═══════════════════════════════════════════════════════════════

    if (method === 'GET' && url === '/state') {
      return json(res, 200, S);
    }

    if (method === 'POST' && url === '/game-turn') {
      const body = parseJson(await readBody(req, LIMIT_GAME));
      return json(res, 200, gameTurn(body));
    }

    if (method === 'POST' && url === '/reset') {
      S = freshState();
      log('  · 状态已重置');
      return json(res, 200, { ok: true });
    }

    if (method === 'POST' && url === '/nori-scriptline') {
      const body = parseJson(await readBody(req, 2e4));
      const beat = String(body.beat || '').slice(0, 40);
      const lines = (Array.isArray(body.lines) ? body.lines : [])
        .filter((s) => typeof s === 'string' && s.trim())
        .slice(0, 12);
      // 原版的要点：必须写 working，否则她"不知道"自己说过这句
      S.working.push({
        u: '[台词·' + (beat || '?') + ']',
        a: lines.join(' / ').slice(0, 100),
        e: String(body.emotion || 'neutral').slice(0, 16),
        at: Date.now(),
        src: 'script',
      });
      if (S.working.length > 24) S.working = S.working.slice(-24);
      return json(res, 200, { ok: true, beat, lines: lines.length });
    }

    if (method === 'POST' && url === '/game-note') {
      const body = parseJson(await readBody(req, LIMIT_DEFAULT));
      const game = String(body.game || '').slice(0, 24);
      const dropped = Math.max(0, Math.min(99, Number(body.dropped) || 0));
      const note = '（他退出「' + (game || '游戏') + '」时，Nori 还有 ' + dropped + ' 句没说完）';
      S.gameLog.push({ at: Date.now(), src: 'truncated', game, dropped, out: note });
      if (S.gameLog.length > 200) S.gameLog = S.gameLog.slice(-200);
      S.working.push({ u: '[对局·' + (game || '游戏') + ']', a: note.slice(0, 100), e: 'neutral', at: Date.now(), src: 'truncated' });
      if (S.working.length > 24) S.working = S.working.slice(-24);
      return json(res, 200, { ok: true, game, dropped, working: true, gameLogLen: S.gameLog.length });
    }

    // ★ exe 的 LLM 出口会打这里；Java 的 /v1 也转发到这里
    if (method === 'GET' && (url === '/v1/models' || url === '/models')) {
      // 去重：MODEL 若本身就叫 deepseek-v4-pro，硬编码第二条会得到两条同名，
      // 前端做 select 时会看到重复项（原版也有这个小瑕疵，这里顺手不带过去）
      const ids = [...new Set([MODEL, 'deepseek-v4-pro'])];
      return json(res, 200, {
        object: 'list',
        data: ids.map((id) => ({ id, object: 'model', owned_by: 'nori-stub' })),
      });
    }

    if (method === 'POST' && (url === '/v1/chat/completions' || url === '/chat/completions')) {
      const body = parseJson(await readBody(req, LIMIT_GAME));
      if (body.stream) {
        return chatStream(res, body);
      }
      return json(res, 200, chatCompletion(body));
    }

    // ═══════════════════════════════════════════════════════════════
    // 【O 组】25503 原版兼容（exe / nori_proxy.js 用）
    // ═══════════════════════════════════════════════════════════════

    if (method === 'GET' && (url === '/health' || url === '/')) {
      return json(res, 200, {
        ok: true,
        service: 'nori-persona-stub',
        v: 2,
        up: 'stub（不连 LLM）',
        model: MODEL,
        turns: S.turns,
        act: S.act,
        stdFile: 'stub',
        memories: S.memories.length,
        links: S.links.length,
        recalls: 0,
        notesLen: S.notes.length,
        persona: S.persona,
        card: S.card,
        digest: S.digest,
      });
    }

    if (method === 'GET' && url === '/memories') {
      return json(res, 200, { memories: S.memories, links: S.links, facts: S.facts });
    }

    if (method === 'GET' && url === '/log') {
      return json(res, 200, { log: S.log, gameLog: S.gameLog, hubLog: S.hubLog });
    }

    if (method === 'GET' && url === '/hub-echo') {
      return json(res, 200, {
        on: false,
        marks: 0,
        echo: { cardChanged: false, clean: true },
        hubLogTail: S.hubLog.slice(-5),
        workingTail: S.working.slice(-4),
        card: S.card,
        digest: S.digest,
      });
    }

    if (method === 'GET' && url === '/segment') {
      const q = decodeURIComponent((req.url.split('?')[1] || '').replace(/^text=/, ''));
      // 简单按句末标点切：够用即可，真正的分句逻辑在 Java 侧
      const segments = q.split(/(?<=[。！？!?…\n])/).map((s) => s.trim()).filter(Boolean);
      return json(res, 200, { segments });
    }

    if (method === 'POST' && url === '/act') {
      const body = parseJson(await readBody(req, 1e3));
      const act = Math.max(0, Math.min(99, Number(body.act) || 0));
      const prev = S.act;
      S.act = act;
      return json(res, 200, { ok: true, act, prev, notesLen: S.notes.length, file: 'stub-act-' + act });
    }

    if (method === 'POST' && url === '/reload') {
      return json(res, 200, { ok: true, notesLen: S.notes.length });
    }

    if (method === 'POST' && url === '/seed') {
      const seeded = [
        { at: Date.now(), text: '（替身）初始记忆：这是一条占位记忆', src: 'seed' },
      ];
      S.memories.push(...seeded);
      return json(res, 200, { ok: true, added: seeded.length, memories: S.memories.length });
    }

    if (method === 'POST' && url === '/nori-chip') {
      const body = parseJson(await readBody(req, LIMIT_CHIP));
      const title = String(body.title || body.key || '某个窗口').slice(0, 40);
      const lines = ['（替身）我看到了「' + title + '」。'];
      return json(res, 200, { ok: true, lines, line: lines.join('\n'), emotion: 'curious' });
    }

    // ── 兜底：404 要说清是谁的 404 ──
    return json(res, 404, {
      ok: false,
      error: 'stub 没有这个端点：' + method + ' ' + url,
      hint: 'J 组见文件头【J 组】清单；若这是新加的调用，需要先在桩里补路由',
    });
  } catch (e) {
    log('✗ ' + method + ' ' + url + ' 异常: ' + (e && e.message));
    if (!res.headersSent) {
      return json(res, 500, { ok: false, error: String(e && e.message) });
    }
    res.end();
  }
});

server.listen(PORT, HOST, () => {
  log('nori persona stub on http://' + HOST + ':' + PORT + '  model=' + MODEL);
  log('  【J 组·Java】  GET /state · POST /game-turn · POST /reset · POST /nori-scriptline');
  log('                 POST /game-note · GET /v1/models · POST /v1/chat/completions');
  log('  【O 组·原版】  GET /health · /memories · /log · /hub-echo · /segment');
  log('                 POST /act · /reload · /seed · /nori-chip');
  log('  ⚠ 这是替身：不调 LLM、不读人格文件、不落盘。只验契约与链路。');
});

// Ctrl+C 干净退出（免得占着 25503 让下次启动 EADDRINUSE）
for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    log('收到 ' + sig + '，退出');
    server.close(() => process.exit(0));
    setTimeout(() => process.exit(0), 500).unref();
  });
}
