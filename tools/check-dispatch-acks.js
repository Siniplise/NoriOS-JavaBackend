/*
 * 从 cdp-ws-frames.js 抓的 jsonl 里，判断"我们发的 dispatch 有没有被上游静默丢弃"。
 *
 * 为什么需要：上游对 expectedHeadVersion 不对的 dispatch **不报错、不回 ack**，
 * 所以"发了没生效"在日志里完全看不出来（日志只会说"已 发出"）。
 * 唯一能分辨的证据是帧流：有 dispatch 无 dispatch_ack ⇒ 被丢了。
 *
 * 用法：node tools/check-dispatch-acks.js build/frames/xxx.jsonl
 */
const fs = require('node:fs');

const file = process.argv[2];
if (!file) {
  console.error('用法: node tools/check-dispatch-acks.js <frames.jsonl>');
  process.exit(1);
}

const out = []; // 我们发的 dispatch（只看 cakeduel）
const acks = new Set();
const trs = [];

for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
  if (!line.trim()) continue;
  let f;
  try {
    f = JSON.parse(line);
  } catch {
    continue;
  }
  let j;
  try {
    j = JSON.parse(f.payload || '{}');
  } catch {
    continue;
  }
  if (f.dir === 'out') {
    if (j.type === 'dispatch' && j.cartridgeId === 'cakeduel') {
      out.push({ id: j.requestId, head: j.expectedHeadVersion, cmd: JSON.stringify(j.cmd).slice(0, 90) });
    }
  } else {
    if (j.type === 'dispatch_ack') acks.add(j.requestId);
    if (j.type === 'runtime_transition') {
      trs.push({ v: j.version, ack: j.headVersion, cart: j.cartridgeId, actor: j.actor });
    }
  }
}

const trHeads = trs.filter((t) => t.cart === 'cakeduel').map((t) => t.v ?? t.ack).filter((v) => typeof v === 'number');

console.log(`cakeduel dispatch ${out.length} 条，dispatch_ack ${acks.size} 条`);
let bad = 0;
for (const d of out) {
  const ok = acks.has(d.id);
  if (!ok) bad++;
  console.log(`  ${ok ? '✓' : '✗ 无 ack'} head=${d.head}  ${d.cmd}`);
}
if (trHeads.length) {
  console.log(`cakeduel 期间见过的版本: ${Math.min(...trHeads)} → ${Math.max(...trHeads)}`);
}
console.log(bad === 0 ? '\n结论：全部有 ack（没有静默丢弃）' : `\n结论：${bad} 条无 ack ⇒ 很可能被上游静默丢弃（版本不对）`);
