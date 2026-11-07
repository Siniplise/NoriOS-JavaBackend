/*!
 * cdp_verify_4173.js —— 用真 Chrome 验证「浏览器不再需要 4173」。
 *
 * 为什么不是 curl：curl 只能证明"响应体里没有 4173 这个字符串"，
 * 证明不了**页面实际请求了哪里**。这里在页面任何脚本执行之前注入一个 fetch/XHR 钩子
 * （CDP 的 Page.addScriptToEvaluateOnNewDocument），把真正发出的 URL 全记下来。
 *
 * 用法：node cdp_verify_4173.js http://127.0.0.1:4183/
 * 前置：Chrome 带 --remote-debugging-port=9333 启动，且有一个空白标签。
 */
'use strict';

const http = require('http');
const path = require('path');
const WS = require(path.join(__dirname, 'golden', 'node_modules', 'ws'));

const PORT = Number(process.env.CDP_PORT || 9333);
const TARGET = process.argv[2] || 'http://127.0.0.1:4183/';

function getJson(p) {
  return new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: PORT, path: p, timeout: 3000 }, (res) => {
      let b = '';
      res.on('data', (d) => { b += d; });
      res.on('end', () => { try { resolve(JSON.parse(b)); } catch (e) { reject(e); } });
    }).on('error', reject);
  });
}

/** 在任何页面脚本之前跑：记录所有 fetch/XHR 的 URL。 */
const HOOK = `
(function () {
  window.__noriReq = [];
  var of = window.fetch;
  window.fetch = function (input, init) {
    try {
      var u = (typeof input === 'string') ? input : (input && input.url) || '';
      window.__noriReq.push('fetch ' + u);
    } catch (e) {}
    return of.apply(this, arguments);
  };
  var oo = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (m, u) {
    try { window.__noriReq.push('xhr ' + u); } catch (e) {}
    return oo.apply(this, arguments);
  };
})();
`;

(async () => {
  const list = await getJson('/json/list');
  const page = list.find((t) => t.type === 'page');
  if (!page) { console.error('没有可用标签页'); process.exit(2); }

  const ws = new WS(page.webSocketDebuggerUrl, { perMessageDeflate: false });
  let id = 0;
  const pending = new Map();
  ws.on('message', (raw) => {
    const msg = JSON.parse(raw);
    if (msg.id && pending.has(msg.id)) { pending.get(msg.id)(msg); pending.delete(msg.id); }
  });
  const send = (method, params) => new Promise((resolve) => {
    const myId = ++id;
    pending.set(myId, resolve);
    ws.send(JSON.stringify({ id: myId, method, params }));
  });

  ws.on('open', async () => {
    await send('Page.enable', {});
    await send('Runtime.enable', {});
    await send('Page.addScriptToEvaluateOnNewDocument', { source: HOOK });
    await send('Page.navigate', { url: TARGET });

    // 等页面把首屏脚本都跑完（含注入脚本 + React 首次渲染）
    await new Promise((r) => setTimeout(r, 9000));

    const probe = await send('Runtime.evaluate', {
      expression: `(async () => {
        const res = await fetch('/nori-prompt-inject.js');
        const status = res.status;
        const text = await res.text();
        const reqs = window.__noriReq || [];
        return JSON.stringify({
          title: document.title,
          promptInjectStatus: status,
          promptInjectHas4173: text.indexOf('4173') >= 0,
          promptInjectHasV1Relative: text.indexOf('NORI_LLM_BASE = "/v1"') >= 0,
          gateRendered: !!document.getElementById('access-gate'),
          injectedLoginScript: !!document.querySelector('script[src="/nori-alephpro-login.js"]'),
          totalReq: reqs.length,
          reqTo4173: reqs.filter(u => u.indexOf('4173') >= 0),
          reqSample: reqs.slice(0, 12)
        });
      })()`,
      returnByValue: true,
      awaitPromise: true,
    });

    const value = probe.result && probe.result.result && probe.result.result.value;
    console.log(value || JSON.stringify(probe.result));
    ws.close();
    process.exit(0);
  });
  ws.on('error', (e) => { console.error('WS:', e.message); process.exit(4); });
})().catch((e) => { console.error('失败:', e.message); process.exit(1); });
