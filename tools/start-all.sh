#!/usr/bin/env sh
# ─────────────────────────────────────────────────────────────────────
# 一键拉起「非 Java」的部分；Java 由 IDEA 起（用户要求）。
#
#   25503  人格服务   01_runtime/persona/n_llm.js   ← 本脚本管
#   8880   TTS        01_runtime/tts/server.py      ← 本脚本管
#   4174   游戏本体    wine Nori.Web.noai.exe       ← 打印命令，手动起
#   4183   Java 后端   **在 IDEA 里跑**            ← 本脚本只检查，不起
#
# 为什么 Java 交给 IDEA：
#   1. 用户明确要求（2026-11-14）
#   2. WorkBuddy 沙箱有 ulimit -v 4GiB 与禁写 ~/.gradle/caches，Gradle 在里面
#      会假崩/假缺失；IDEA 进程树不受这些限制
#   3. 调试时能直接下断点
#   ⇒ 本脚本只管"Java 之外"的东西，Java 起来后用 --check 自检连通性。
#
# 用法：
#   tools/start-all.sh              # 起 25503 + 8880
#   tools/start-all.sh --no-tts     # 不起 TTS（只验文字）
#   tools/start-all.sh --stop       # 停掉本脚本起的那两个
#   tools/start-all.sh --check      # 只看状态
#
# KEY 来源：已存在的环境变量 > 本仓库 .env > Cleaned_Space_Current/.env
#   （已存在优先，方便临时换 key 试验，不必改文件）
#   ★ 全程只打印"有无/长度"，绝不打印值。
# ─────────────────────────────────────────────────────────────────────

set -eu

cd "$(dirname "$0")/.."
ROOT="$(pwd)"

PERSONA_DIR="${NORI_PERSONA_DIR:-/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/persona}"
TTS_DIR="${NORI_TTS_DIR:-/home/siniplise/WorkBuddy/NoriOSNew/Cleaned_Space_Current/01_runtime/tts}"
GAME_PORT="${GAME_PORT:-4183}"
PERSONA_PORT="${PERSONA_PORT:-25503}"
TTS_PORT="${TTS_PORT:-8880}"
STATE_DIR="${TMPDIR:-/tmp}/nori-stack"
mkdir -p "$STATE_DIR"

# ── 内存预检：这套栈会把 15G 机器顶到极限 ──────────────────────────────
# ★ 2026-11-14 这台机器被 OOM 杀过一整轮（人格/TTS/Java/游戏全挂）。
#   事后查到的实情：
#     · swap 100% 满，zram 里压着 14.6G 原始数据、实际吃物理内存 4.5G
#     · vm.swappiness = 150（常规上限 100）⇒ 内核极力把热数据换出去，
#       然后在 zram 里压缩、再换回来，反复折腾
#     · baloo_file_extr（KDE 文件索引）单进程 933MB，对这套栈毫无用处
#   所以启动前先看一眼，不够就**明确报错**——总比跑到一半被 kill 好排查。
mem_avail_mb() {
  awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 99999
}

swap_used_pct() {
  awk '/SwapTotal/{t=$2} /SwapFree/{f=$2} END{if(t>0) printf "%d", (t-f)*100/t; else print 0}' /proc/meminfo 2>/dev/null || echo 0
}

preflight_mem() {
  avail="$(mem_avail_mb)"
  sw="$(swap_used_pct)"
  echo "  可用内存 ${avail}MB，swap 已用 ${sw}%"

  # ★ swap 满要**独立报警**，不能只在"内存不足"时才提。
  #   这台机器的 zram 压了 14.6G 原始数据、实占物理内存 4.5G；
  #   swap 100% + MemAvailable 还有 2G 是最危险的组合：看着还有余量，
  #   实际上任何一次突发（编译、开一局游戏）都会直接触发 OOM Killer。
  if [ "$sw" -ge 95 ]; then
    echo ""
    echo "[警告] swap 已用 ${sw}%，几乎满了。"
    echo "       zram 压缩后仍占物理内存 ⇒ 看起来'还有可用内存'，但已经在悬崖边。"
    echo "       根因通常是 vm.swappiness 被调到 150（常规上限 100）——"
    echo "       内核会把热数据也换出去，再在 zram 里压缩、换回来，反复折腾。"
    echo "       root 可考虑：sysctl vm.swappiness=60"
    echo ""
  fi

  if [ "$avail" -lt 800 ]; then
    echo ""
    echo "[警告] 可用内存只有 ${avail}MB。这套栈（人格+Java+游戏+Edge）至少要 1.2G。"
    echo "       起得起但很可能中途被 OOM 杀掉，而症状是\"服务自己不见了\"，很难归因。"
    echo ""
    echo "       先腾内存（按收益排序，都不影响本项目）："
    echo "         1) balooctl6 disable          # KDE 文件索引，实测单进程 933MB"
    echo "         2) 关掉不用的日常浏览器窗口    # 33 个 msedge 进程里只有 1 个是我们的"
    echo ""
    echo "       继续启动？10 秒内 Ctrl-C 取消。"
    sleep 10
  fi
}

# ── 端口探测：用 http_code 而不是 curl 退出码 ─────────────────────────
# ★ 这个环境里 curl 连接失败也返回 0（被包装过），
#   所以 `if curl ...` 恒真 ⇒ 把"没起"误判成"已起"，最后打印"就绪"却一个都没跑。
#   取 http_code 比字符串才确定：连不上时 curl 写 "000"。
#   也必须 --noproxy '*'：环境有 http_proxy，本地请求绕代理更不可靠。
port_up() {
  code="$(curl -s --noproxy '*' -m 2 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$1/" 2>/dev/null || true)"
  [ -n "$code" ] && [ "$code" != "000" ]
}

# ── 后台起进程：必须 setsid 脱离当前进程组 ────────────────────────────
# ★ 踩过：`( cmd & )` 起的进程随本脚本退出被 SIGHUP 收走，
#   表现是"脚本说就绪、端口短暂通、随后全没、日志还是空的"（重定向都没写成）。
#   setsid 让它自成会话，脚本退出不影响它。
spawn() {
  name="$1"; shift
  logf="$STATE_DIR/$name.log"
  : > "$logf"
  setsid "$@" >> "$logf" 2>&1 &
  echo $! > "$STATE_DIR/$name.pid"
}

wait_port() {
  p="$1"; tries="$2"; i=0
  while [ "$i" -lt "$tries" ]; do
    port_up "$p" && return 0
    i=$((i + 1))
    sleep 0.25
  done
  return 1
}

# ── 读 .env ───────────────────────────────────────────────────────────
load_env() {
  f="$1"
  [ -f "$f" ] || return 1
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|\#*) continue ;; esac
    case "$line" in
      *=*)
        k="${line%%=*}"
        v="$(printf '%s' "${line#*=}" | tr -d '\r')"
        case "$v" in \"*\") v="${v#\"}"; v="${v%\"}" ;; esac
        case "$v" in \'*\') v="${v#\'}"; v="${v%\'}" ;; esac
        case "$k" in *[!A-Za-z0-9_]*) continue ;; esac
        eval "cur=\${$k:-}"
        [ -z "$cur" ] && export "$k=$v"
        ;;
    esac
  done < "$f"
  return 0
}

ENV_USED=""
if load_env "$ROOT/.env"; then ENV_USED="$ROOT/.env"
elif load_env "$(dirname "$PERSONA_DIR")/../.env"; then ENV_USED="$(dirname "$PERSONA_DIR")/../.env"
fi

mask() { if [ -n "${1:-}" ]; then echo "已设置(${#1}字符)"; else echo "缺失"; fi; }

status() {
  echo "═══ 状态 ═══"
  for pair in "人格 25503" "TTS 8880" "Java 4183"; do
    n="${pair% *}"; p="${pair#* }"
    if port_up "$p"; then echo "  ✓ $n :$p"; else echo "  ✗ $n :$p"; fi
  done
}

case "${1:-}" in
  --stop)
    for n in persona tts; do
      f="$STATE_DIR/$n.pid"
      if [ -f "$f" ]; then
        pid="$(cat "$f")"
        kill "$pid" 2>/dev/null && echo "  停止 $n (pid $pid)" || true
        rm -f "$f"
      fi
    done
    echo "已停止（本脚本起的那些；Java 请在 IDEA 里停）"
    exit 0 ;;
  --check)
    status; exit 0 ;;
esac

NO_TTS=0
[ "${1:-}" = "--no-tts" ] && NO_TTS=1

echo "═══ 环境 ═══"
echo "  .env             : ${ENV_USED:-（没找到，将只用当前环境变量）}"
echo "  DEEPSEEK_API_KEY : $(mask "${DEEPSEEK_API_KEY:-}")"
echo "  INWORLD_API_KEY  : $(mask "${INWORLD_API_KEY:-}")"
preflight_mem
echo ""

if [ -z "${DEEPSEEK_API_KEY:-}" ]; then
  echo "[错误] DEEPSEEK_API_KEY 未取到 —— 人格服务起不来（它显式报错，不会静默降级）"
  echo "       写进 $ROOT/.env，或临时：DEEPSEEK_API_KEY=xx tools/start-all.sh"
  exit 1
fi

echo "═══ 启动（Java 除外，在 IDEA 里跑）═══"

# 25503 人格
if port_up "$PERSONA_PORT"; then
  echo "  [1/2] $PERSONA_PORT 已有服务在听 —— 跳过"
  echo "        ⚠ 若那是 tools/persona-stub.js（替身），先停：pkill -f persona-stub"
else
  echo "  [1/2] 人格服务 :$PERSONA_PORT …"
  spawn persona env NORI_LLM_PORT="$PERSONA_PORT" node "$PERSONA_DIR/n_llm.js"
  if wait_port "$PERSONA_PORT" 60; then
    echo "        就绪  日志 $STATE_DIR/persona.log"
  else
    echo "        [失败]"; tail -8 "$STATE_DIR/persona.log" 2>/dev/null || true; exit 1
  fi
fi

# 8880 TTS
if [ "$NO_TTS" = "1" ]; then
  echo "  [2/2] TTS 跳过（--no-tts）"
elif port_up "$TTS_PORT"; then
  echo "  [2/2] $TTS_PORT 已有服务在听 —— 跳过"
elif [ -z "${INWORLD_API_KEY:-}" ]; then
  echo "  [2/2] TTS 跳过：INWORLD_API_KEY 缺失"
elif [ ! -x "$TTS_DIR/.venv/bin/python" ]; then
  echo "  [2/2] TTS 跳过：venv 不在。先建："
  echo "        cd $TTS_DIR && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt"
else
  echo "  [2/2] TTS :$TTS_PORT …"
  # ★ 直接跑 server.py，不走 run_with_key.py —— 后者用 winreg 读 **Windows 注册表**，
  #   Linux 上没有 winreg（ModuleNotFoundError）。server.py 本身只从环境变量读
  #   INWORLD_API_KEY（config.api_key() 缺了就抛错，不静默降级），正是我们要的。
  spawn tts env NORI_TTS_PORT="$TTS_PORT" "$TTS_DIR/.venv/bin/python" "$TTS_DIR/server.py"
  if wait_port "$TTS_PORT" 120; then
    echo "        就绪  日志 $STATE_DIR/tts.log"
  else
    echo "        [失败]"; tail -10 "$STATE_DIR/tts.log" 2>/dev/null || true
  fi
fi

echo ""
status
echo ""
echo "═══ 下一步 ═══"
echo "  1) Java 在 IDEA 里跑（Run NoriBackendApplication / ./gradlew bootRun）"
echo "     ⚠ 本机有 SERVER__PORT=8942，会把端口顶掉 ⇒ 显式加 --server.port=$GAME_PORT"
echo "     起来后：tools/start-all.sh --check 应显示 Java ✓"
echo ""
echo "  2) 游戏本体（另开终端，走 Java 转发）："
echo "     PORT=4174 OPENAI_BASE_URL=http://127.0.0.1:$GAME_PORT/v1 \\"
echo "       OPENAI_MODEL=deepseek-chat OPENAI_API_KEY=local-java \\"
echo "       wine \"\$HOME/文档/Nori/Nori.Web-Windows-X64 (1)/Nori.Web-windows-x86_64/Nori.Web.noai.exe\""
echo ""
echo "  3) 浏览器验界面（headless 必须先设视口）："
echo "     tools/start-cdp-edge.sh"
echo "     node tools/cdp-drive.js size \"$GAME_PORT\" 1600 1000"
echo ""
echo "  日志：$STATE_DIR/{persona,tts}.log    停止：tools/start-all.sh --stop"
