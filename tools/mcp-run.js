#!/usr/bin/env node
/**
 * 批量调 web-mcp 工具的小壳子。
 *
 * 为什么单独写：tools/mcp-probe.js 每次调用都要重新握手（一个 SSE 连接只能探一次），
 * 验游戏要连续十几步（切标签 → 快照 → 点 → 输入 → 等 → 再快照），
 * 每步 3~5 秒握手太慢，而且中间态容易错位。
 * 这里一次握手跑完整串。
 *
 * 用法：
 *   node tools/mcp-run.js '<步骤 JSON>'
 *
 * 步骤 JSON 是一个数组，每项 { "tool": "...", "args": {...} }。
 * 也可以只给一个对象（单步）。
 */

'use strict';

const URL_SSE = process.env.MCP_URL ||
  'https://web-mcp.koyeb.app/sse/7f6c6648-e4da-4eff-ba5d-8727903592cf';

let steps = JSON.parse(process.argv[2] || '[]');
if (!Array.isArray(steps)) steps = [steps];

const origin = new URL(URL_SSE).origin;

function openSse() {
  return new Promise((resolve, reject) => {
    const pending = new Map();
    let buf = '';
    let sessionId = null;
    const ctrl = new AbortController();
    const timer = setTimeout(() => { reject(new Error('SSE 握手超时')); ctrl.abort(); }, 10000);

    fetch(URL_SSE, { headers: { accept: 'text/event-stream' }, signal: ctrl.signal })
      .then((res) => {
        if (!res.ok) { clearTimeout(timer); reject(new Error('HTTP ' + res.status)); return; }
        const reader = res.body.getReader();
        const dec = new TextDecoder();
        (async () => {
          try {
            for (;;) {
              const { done, value } = await reader.read();
              if (done) break;
              buf += dec.decode(value, { stream: true });
              let sep;
              while ((sep = buf.indexOf('\n\n')) >= 0) {
                const raw = buf.slice(0, sep);
                buf = buf.slice(sep + 2);
                let event = 'message';
                const data = [];
                for (const line of raw.split('\n')) {
                  if (line.startsWith('event:')) event = line.slice(6).trim();
                  else if (line.startsWith('data:')) data.push(line.slice(5).trim());
                }
                const payload = data.join('\n');
                if (event === 'endpoint') {
                  const sid = new URL(payload, origin).searchParams.get('sessionId');
                  if (!sessionId) {
                    sessionId = sid;
                    clearTimeout(timer);
                    resolve({ sessionId, waitFor, close: () => ctrl.abort() });
                  }
                } else if (event === 'message') {
                  try {
                    const msg = JSON.parse(payload);
                    const list = Array.isArray(msg) ? msg : [msg];
                    for (const m of list) {
                      const r = pending.get(m.id);
                      if (r) { pending.delete(m.id); r(m); }
                    }
                  } catch { /* 忽略非 JSON */ }
                }
              }
            }
          } catch (e) { if (e.name !== 'AbortError') reject(e); }
        })();
      })
      .catch((e) => { clearTimeout(timer); reject(e); });

    function waitFor(id, ms) {
      return new Promise((res, rej) => {
        pending.set(id, res);
        setTimeout(() => {
          if (pending.has(id)) { pending.delete(id); rej(new Error('等 id=' + id + ' 超时')); }
        }, ms || 60000);
      });
    }
  });
}

let nextId = 1;

async function main() {
  const sse = await openSse();

  const post = async (body) => {
    const res = await fetch(origin + '/message?sessionId=' + encodeURIComponent(sse.sessionId), {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (!res.ok) throw new Error('POST 失败 HTTP ' + res.status + ' ' + (await res.text()).slice(0, 200));
  };

  const rpc = async (method, params, ms) => {
    const id = nextId++;
    const w = sse.waitFor(id, ms);
    await post({ jsonrpc: '2.0', id, method, params });
    const r = await w;
    if (r.error) throw new Error(method + ' 报错: ' + JSON.stringify(r.error));
    return r.result;
  };

  await rpc('initialize', {
    protocolVersion: '2024-11-05',
    capabilities: {},
    clientInfo: { name: 'nori-run', version: '1.0.0' },
  }, 15000);
  await post({ jsonrpc: '2.0', method: 'notifications/initialized' });

  for (let i = 0; i < steps.length; i++) {
    const st = steps[i];
    const label = '[' + (i + 1) + '/' + steps.length + '] ' + st.tool +
      (st.args && Object.keys(st.args).length ? ' ' + JSON.stringify(st.args) : '');
    try {
      const r = await rpc('tools/call', { name: st.tool, arguments: st.args || {} }, 90000);
      const text = (r.content || []).map((c) => c.text || '').join('\n');
      console.log('\n=== ' + label);
      console.log(text.slice(0, (st.maxChars || 4000)));
    } catch (e) {
      console.log('\n=== ' + label);
      console.log('✗ ' + e.message);
    }
  }

  sse.close();
  process.exit(0);
}

main().catch((e) => { console.error('失败: ' + e.message); process.exit(1); });
