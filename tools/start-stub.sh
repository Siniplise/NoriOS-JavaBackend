#!/usr/bin/env sh
# ─────────────────────────────────────────────────────────────────────
# 一键拉起「替身 + Java」两件套（Linux / macOS；Windows 见同目录 .bat）
#
#   25503  人格替身（tools/persona-stub.js）—— Java 的上游
#   4183   Java 后端（jar）               —— 浏览器/游戏入口
#
# 为什么要有这个脚本：
#   手工起这两样容易漏 —— 25503 没起时 Java 照常启动（日志只写一行
#   "persona: 客户端指向 ..."），要到真正对话时才发现连不上；
#   而那时你分不清是"替身没起"还是"Java 转发写错了"。
#   这个脚本先探 25503 再起 Java，把顺序固定死。
#
# 用法：
#   tools/start-stub.sh              # 用 build/libs 里最新的 jar
#   tools/start-stub.sh --rebuild    # 先 bootJar 再起（改了代码时用）
#
# 换端口：GAME_PORT=4184 tools/start-stub.sh
# ─────────────────────────────────────────────────────────────────────

set -eu

# 切到仓库根（脚本在 tools/ 下）
cd "$(dirname "$0")/.."

GAME_PORT="${GAME_PORT:-4183}"
STUB_PORT="${STUB_PORT:-25503}"
JAR_DIR="build/libs"

GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
export GRADLE_USER_HOME

# ── 选定 JDK ──────────────────────────────────────────────────────────
# jar 的字节码是 21（major=65），所以系统 java 是 21+ 就够，不必用 25。
# 构建才需要 25；这里只跑，不编，除非传了 --rebuild。
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA="java"
fi

# ── 可选：重新打包 ────────────────────────────────────────────────────
if [ "${1:-}" = "--rebuild" ] || [ "${REBUILD:-0}" = "1" ]; then
  echo "[1/4] bootJar…"
  # 构建要 JDK 25 toolchain；没设 JAVA_HOME 时用便携那份
  BUILD_JAVA_HOME="${BUILD_JAVA_HOME:-$HOME/.jdks/jdk-25.0.5+8}"
  if [ -d "$BUILD_JAVA_HOME" ]; then
    JAVA_HOME="$BUILD_JAVA_HOME" ./gradlew bootJar --console=plain -q
  else
    ./gradlew bootJar --console=plain -q
  fi
fi

# ── 找 jar ────────────────────────────────────────────────────────────
JAR="$(ls -1 "$JAR_DIR"/*.jar 2>/dev/null | grep -v -- '-sources' | head -1 || true)"
if [ -z "$JAR" ]; then
  echo "[错误] $JAR_DIR 里没有 jar。先打包："
  echo "        ./gradlew bootJar        （需要 JDK 25）"
  echo "       或：tools/start-stub.sh --rebuild"
  exit 1
fi

# ── 25503：已经在跑就复用，别重复起（EADDRINUSE 会让日志看起来很吓人）──
stub_pid=""
probe_stub() {
  # 用 bash 的 /dev/tcp 太依赖 bash；curl 更常见，且不读 ~/.ssh
  curl -s -m 2 -o /dev/null "http://127.0.0.1:$STUB_PORT/health" 2>/dev/null
}

if probe_stub; then
  echo "[2/4] 25503 已在运行，复用它"
else
  echo "[2/4] 启动替身 25503 …"
  PORT="$STUB_PORT" node tools/persona-stub.js &
  stub_pid=$!
  # 等它真的能应答再继续（直接 sleep 1 在慢机器上会偶发失败）
  i=0
  while [ $i -lt 40 ]; do
    if probe_stub; then break; fi
    i=$((i + 1))
    sleep 0.25
  done
  if ! probe_stub; then
    echo "[错误] 替身没起来（25503 无应答）。单独跑一下看日志："
    echo "        node tools/persona-stub.js"
    [ -n "$stub_pid" ] && kill "$stub_pid" 2>/dev/null || true
    exit 1
  fi
  echo "        替身就绪（pid $stub_pid）"
fi

# 退出时收掉自己起的替身（复用别人起的那份就别动）
cleanup() {
  if [ -n "$stub_pid" ]; then
    echo ""
    echo "停止替身（pid $stub_pid）…"
    kill "$stub_pid" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

# ── 4183：Java ────────────────────────────────────────────────────────
echo "[3/4] 启动 Java 后端 $GAME_PORT …"
echo "        浏览器入口：http://127.0.0.1:$GAME_PORT/"
echo "[4/4] 游戏本体（另开一个终端，wine）："
echo "        PORT=4174 \\"
echo "        OPENAI_BASE_URL=http://127.0.0.1:$GAME_PORT/v1 \\"
echo "        OPENAI_MODEL=deepseek-chat \\"
echo "        OPENAI_API_KEY=local-stub \\"
echo "        wine \"$HOME/文档/Nori/Nori.Web-Windows-X64 (1)/Nori.Web-windows-x86_64/Nori.Web.noai.exe\""
echo ""
# 注意：这里的括号/引号都用中文全角，避免 ASCII 引号把 echo 的字符串截断
echo "  ↑ 走 Java 转发（验 Java）。若想对照「绕过 Java 直连替身」："
echo "    OPENAI_BASE_URL=http://127.0.0.1:$STUB_PORT/v1"
echo "    直连通、经 Java 不通 ⇒ 问题在 Java 这一层。"
echo ""

# Java 前台跑：它的日志是判断"转发对不对"的主要依据
"$JAVA" -jar "$JAR" --server.port="$GAME_PORT"
