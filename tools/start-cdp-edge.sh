#!/usr/bin/env sh
# ─────────────────────────────────────────────────────────────────────
# 起一个**独立 profile** 的 Linux 版 Edge，开 CDP 端口，供 tools/cdp-drive.js 驱动。
#
# 为什么不用浏览器 MCP（实测结论，别走回头路）：
#   主流方案（web-mcp 扩展 / Playwright MCP / chrome-devtools-mcp）都靠
#   **无障碍树快照**让模型"看页面"。NoriOS 是 SPA + 虚拟桌面，DOM 体量一大，
#   快照遍历就超时（web-mcp 实测必超时；同一服务在 example.com 上正常，
#   所以是页面体量问题，不是服务坏了）。拿不到快照就拿不到 element ref，
#   click / type 全部失效。
#   CDP 直接在页面里跑 JS，快、可控、大 DOM 只影响查询代价，不影响能不能跑。
#
# ⚠ Linux 版 Edge 的三个硬要求（缺一个都起不来，且报错极具误导性）：
#   1. --no-sandbox        容器/无 user namespace 时不给就秒退
#   2. --remote-allow-origins=*  不给的话 WebSocket 握手被拒（脚本会报连接失败）
#   3. --user-data-dir 用**独立目录**，绝不碰用户日常 profile
#   另外：stderr 会刷一堆 "Failed to connect to the bus"（dbus）——
#   那是没有桌面会话的噪音，**不代表启动失败**。判断起没起只看 9333 有无响应。
#
# 用法：
#   tools/start-cdp-edge.sh           # 后台起，等到 CDP 就绪就返回
#   tools/start-cdp-edge.sh --stop    # 关掉
# ─────────────────────────────────────────────────────────────────────

set -eu

EDGE="${EDGE_BIN:-/opt/microsoft/msedge/msedge}"
PORT="${CDP_PORT:-9333}"
PROFILE="${CDP_PROFILE:-$HOME/nori-cdp-profile}"
LOG="${CDP_LOG:-/tmp/nori-cdp-edge.log}"

if [ "${1:-}" = "--stop" ]; then
  # 只杀我们自己那个 profile 的实例，别误伤用户日常浏览器
  pkill -f "user-data-dir=$PROFILE" 2>/dev/null && echo "已停止 CDP Edge" || echo "没有正在跑的 CDP Edge"
  exit 0
fi

if [ ! -x "$EDGE" ]; then
  echo "[错误] 找不到 Edge：$EDGE"
  echo "       Arch: pacman -S microsoft-edge-stable-bin"
  exit 1
fi

# 已经在跑就复用（重复起会 EADDRINUSE，且第二个实例会静默退出）
# ── 端口探测：**不能**用 `if curl ...` ────────────────────────────────
# ★ 踩过（两次，另一处在 start-all.sh）：这个环境里 curl 连不上也返回 0
#   （被一层包装影响），于是 `if curl` 恒真 ⇒ 脚本以为 Edge 已在跑，
#   直接"复用"退出，实际什么都没起，而且不报错。
#   判据必须取 http_code 比字符串：连不上时 curl 会写 "000"。
#   加 --noproxy '*'：环境里有 http_proxy，本地请求绕代理更不可靠。
port_up() {
  code=$(curl -s --noproxy '*' -m 2 -o /dev/null -w '%{http_code}' \
    "http://127.0.0.1:$PORT/json/version" 2>/dev/null || true)
  [ "$code" = "200" ]
}

if port_up; then
  echo "CDP 已在 $PORT 上运行，复用"
  exit 0
fi

echo "启动 Edge（headless，profile=$PROFILE，port=$PORT）…"
# 用 setsid 脱离当前 shell 的进程组：否则本脚本退出时它会被一起收走
#（踩过：用 & 起，脚本一结束 Edge 就没了，然后以为是"Edge 起不来"）
setsid "$EDGE" \
  --headless=new \
  --no-sandbox \
  --disable-dev-shm-usage \
  --remote-debugging-port="$PORT" \
  --user-data-dir="$PROFILE" \
  --remote-allow-origins='*' \
  --disable-gpu \
  --window-size=1600,1000 \
  about:blank > "$LOG" 2>&1 &

i=0
while [ $i -lt 60 ]; do
  if port_up; then
    V=$(curl -s -m 3 "http://127.0.0.1:$PORT/json/version" 2>/dev/null | tr -d '\n' | sed 's/.*"Browser": *"\([^"]*\)".*/\1/')
    echo "就绪：$V（日志 $LOG）"
    echo ""
    echo "  ⚠ headless 默认视口只有 772x496，NoriOS 会判定「窗口太小」不渲染桌面。"
    echo "    进页面后先执行：node tools/cdp-drive.js size \"4183\" 1600 1000"
    exit 0
  fi
  i=$((i + 1))
  sleep 0.25
done

echo "[错误] 15 秒内 CDP 没就绪。看日志：$LOG"
echo "       常见原因：缺 --no-sandbox / 端口被占 / profile 被另一个实例锁定"
tail -20 "$LOG" 2>/dev/null || true
exit 1
