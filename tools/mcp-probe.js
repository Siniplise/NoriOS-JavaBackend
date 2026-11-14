#!/usr/bin/env node
/**
 * 用 MCP 协议直接探一个 SSE 端点：握手 → tools/list → 可选试调一个工具。
 *
 * 为什么需要这个：WorkBuddy 里的 MCP 要你先在 UI 上 Trust 才会把工具注入会话。
 * 在 Trust 之前，"这个 MCP 到底能不能用、有什么工具"是没法从界面看出来的。
 * 这个脚本绕开客户端，直接说协议，把答案拿出来。
 *
 * 用法：
 *   node tools/mcp-probe.js <sse-url>
 *   node tools/mcp-probe.js <sse-url> --call <toolName> '{"json":"args"}'
 *
 * 协议要点（SSE 传输）：
 *   ① GET  <sse-url>                   长连接，服务端先推 `event: endpoint`
 *                                        data: /message?sessionId=xxx
 *   ② POST <origin>/message?sessionId= 发 JSON-RPC（initialize / tools/list / tools/call）
 *   ③ 响应不回到 POST，而是从 ① 的 SSE 流里推回来（id 对应）
 *   ⇒ 所以必须先开流、再 POST，且要靠 id 匹配。
 */

'use strict';

const url = process.argv[2];
if (!url) {
  console.error('用法: node tools/mcp-probe.js <sse-url> [--call <tool> <json>]');
  process.exit(2);
}

const callIdx = process.argv.indexOf('--call');
const callTool = callIdx > 0 ? process.argv[callIdx + 1] : null;
let callArgs = {};
if (callIdx > 0 && process.argv[callIdx + 2]) {
  try {
    callArgs = JSON.parse(process.argv[callIdx + 2]);
  } catch (e) {
    console.error('--call 的参数不是合法 JSON:', e.message);
    process.exit(2);
  }
}

const origin = new URL(url).origin;

/** SSE 一条连接。resolve 出 sessionId 与一个"等某个 id 的响应"的函数。 */
function openSse() {
  return new Promise((resolve, reject) => {
    const pending = new Map(); // jsonrpc id → resolve
    let buf = '';
    let sessionId = null;
    const ctrl = new AbortController();

    const timer = setTimeout(() => {
      reject(new Error('SSE 握手超时（10s 内没拿到 endpoint 事件）'));
      ctrl.abort();
    }, 10000);

    fetch(url, {
      headers: { accept: 'text/event-stream' },
      signal: ctrl.signal,
    }).then((res) => {
      if (!res.ok) {
        clearTimeout(timer);
        reject(new Error('SSE 连接失败 HTTP ' + res.status));
        return;
      }
      const reader = res.body.getReader();
      const dec = new TextDecoder();

      (async () => {
        try {
          for (;;) {
            const { done, value } = await reader.read();
            if (done) break;
            buf += dec.decode(value, { stream: true });

            // SSE 以空行分隔事件
            let sep;
            while ((sep = buf.indexOf('\n\n')) >= 0) {
              const raw = buf.slice(0, sep);
              buf = buf.slice(sep + 2);

              let event = 'message';
              const dataLines = [];
              for (const line of raw.split('\n')) {
                if (line.startsWith('event:')) event = line.slice(6).trim();
                else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim());
              }
              const data = dataLines.join('\n');

              if (event === 'endpoint') {
                const sid = new URL(data, origin).searchParams.get('sessionId');
                if (!sessionId) {
                  sessionId = sid;
                  clearTimeout(timer);
                  resolve({ sessionId, waitFor, close: () => ctrl.abort() });
                }
              } else if (event === 'message' || event === 'message-batch' || !event) {
                try {
                  const msg = JSON.parse(data);
                  const list = Array.isArray(msg) ? msg : [msg];
                  for (const m of list) {
                    const r = pending.get(m.id);
                    if (r) {
                      pending.delete(m.id);
                      r(m);
                    }
                  }
                } catch { /* 非 JSON 的 message 忽略 */ }
              }
            }
          }
        } catch (e) {
          if (e.name !== 'AbortError') reject(e);
        }
      })();
    }).catch((e) => {
      clearTimeout(timer);
      reject(e);
    });

    function waitFor(id, ms) {
      return new Promise((res, rej) => {
        pending.set(id, res);
        setTimeout(() => {
          if (pending.has(id)) {
            pending.delete(id);
            rej(new Error('等 id=' + id + ' 的响应超时'));
          }
        }, ms || 15000);
      });
    }
  });
}

let nextId = 1;

async function rpc(sessionId, method, params, ms) {
  const id = nextId++;
  const p = new Promise(async (resolve, reject) => {
    // 先把 waitFor 挂上，再 POST —— 顺序反了会漏掉"回得太快"的响应
    try {
      const respWait = globalThis.__waiters.get(sessionId);
      const r = respWait(id, ms || 15000);
      const res = await fetch(origin + '/message?sessionId=' + encodeURIComponent(sessionId), {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ jsonrpc: '2.0', id, method, params }),
      });
      if (!res.ok) {
        reject(new Error('POST /message 失败 HTTP ' + res.status + ' ' + (await res.text()).slice(0, 200)));
        return;
      }
      resolve(await r);
    } catch (e) {
      reject(e);
    }
  });
  return p;
}

async function main() {
  console.log('探测 ' + url);
  const sse = await openSse();
  console.log('  握手 OK，sessionId=' + sse.sessionId);
  globalThis.__waiters = new Map([[sse.sessionId, sse.waitFor]]);

  // ① initialize
  const init = await rpc(sse.sessionId, 'initialize', {
    protocolVersion: '2024-11-05',
    capabilities: {},
    clientInfo: { name: 'nori-probe', version: '1.0.0' },
  }, 15000);
  if (init.error) {
    console.log('  initialize 报错: ' + JSON.stringify(init.error));
    sse.close();
    process.exit(1);
  }
  const si = (init.result && init.result.serverInfo) || {};
  console.log('  服务端: ' + (si.name || '?') + ' ' + (si.version || '') +
    '  protocol=' + (init.result && init.result.protocolVersion));
  if (init.result && init.result.capabilities) {
    console.log('  能力: ' + Object.keys(init.result.capabilities).join(', '));
  }

  // 协议要求：初始化后必须发 initialized 通知（无 id，不等响应）
  await fetch(origin + '/message?sessionId=' + encodeURIComponent(sse.sessionId), {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }),
  }).catch(() => {});

  // ② tools/list
  const tl = await rpc(sse.sessionId, 'tools/list', {}, 15000);
  if (tl.error) {
    console.log('  tools/list 报错: ' + JSON.stringify(tl.error));
  } else {
    const tools = (tl.result && tl.result.tools) || [];
    console.log('  工具数: ' + tools.length);
    for (const t of tools) {
      const desc = (t.description || '').replace(/\s+/g, ' ').slice(0, 100);
      console.log('    · ' + t.name + (desc ? '  — ' + desc : ''));
      const props = t.inputSchema && t.inputSchema.properties;
      if (props) {
        const keys = Object.keys(props);
        const req = (t.inputSchema.required || []);
        console.log('        参数: ' + keys.map((k) => req.includes(k) ? k + '*' : k).join(', '));
      }
    }
  }

  // ③ 可选：试调
  if (callTool) {
    console.log('\n试调 ' + callTool + ' 参数=' + JSON.stringify(callArgs));
    const r = await rpc(sse.sessionId, 'tools/call', { name: callTool, arguments: callArgs }, 60000);
    console.log(JSON.stringify(r.result || r.error, null, 2).slice(0, 3000));
  }

  sse.close();
  process.exit(0);
}

main().catch((e) => {
  console.error('失败: ' + e.message);
  process.exit(1);
});
