#!/usr/bin/env bash
# ============================================================
# Nori 后端 · 启动脚本（TUI）
#
# 说明：
#   - 本脚本启动的是「开发版」：从源码用 Gradle bootRun 拉起后端
#     （./tools/gtest.sh --offline bootRun）。
#   - 「正式版」要等 release 发布的 jar 包（GitHub / Gitee Releases）。
#     拿到 jar 后放到项目根目录或 release/ 目录，菜单里选
#     「启动（正式版 · release jar）」即可（等价于 java -jar）。
#   - 检查 Java：开发版构建需要 JDK 25（Gradle toolchain 固定 25），
#     运行 release jar 需要 JDK 21+；找不到时引导去下载对应版本 JDK。
#   - TUI 配置：LLM BaseURL / 模型 / API Key、Inworld TTS、
#     阿里云百炼 TTS、TTS 服务商、服务端口。
#       配置写 config/nori-backend.json（与出厂默认深合并，改前备份到
#       backups/config/）；API Key 只写 .env（0600，不入库，改前备份到
#       backups/.env.before-launcher-*）。
#   - 发行版兼容：Debian / Ubuntu / Linux Mint（apt）、Arch / Manjaro
#     （pacman）、Fedora（dnf）、openSUSE（zypper）；缺包/缺权限时按发行版
#     给出安装命令（apt/pacman 等需要 sudo；也给出无需 root 的 Temurin
#     解压到 ~/.jdks 方案）；tools/gtest.sh、gradlew 没执行位时尝试 chmod +x。
#
# 用法：./start.sh        （没有执行位时：chmod +x start.sh 或 bash start.sh）
# ============================================================
set -u

# set -u 下先给可能不存在的环境变量兜底
JAVA_HOME="${JAVA_HOME:-}"
NORI_JAR="${NORI_JAR:-}"

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT" || exit 1

CONFIG_FILE="$ROOT/config/nori-backend.json"
DEFAULT_CONFIG="$ROOT/src/main/resources/config/nori-backend.json"
ENV_FILE="$ROOT/.env"
BACKUP_DIR="$ROOT/backups"

if [ -t 1 ]; then
  C_RESET=$'\033[0m'
  C_BOLD=$'\033[1m'
  C_DIM=$'\033[2m'
  C_CYAN=$'\033[36m'
  C_GREEN=$'\033[32m'
  C_YELLOW=$'\033[33m'
  C_RED=$'\033[31m'
else
  C_RESET=''; C_BOLD=''; C_DIM=''; C_CYAN=''; C_GREEN=''; C_YELLOW=''; C_RED=''
fi

info() { printf '%s%s%s\n' "$C_CYAN" "$*" "$C_RESET"; }
ok()   { printf '%s%s%s\n' "$C_GREEN" "$*" "$C_RESET"; }
warn() { printf '%s%s%s\n' "$C_YELLOW" "$*" "$C_RESET"; }
err()  { printf '%s%s%s\n' "$C_RED" "$*" "$C_RESET"; }
dim()  { printf '%s%s%s\n' "$C_DIM" "$*" "$C_RESET"; }

clear_screen() { if [ -t 1 ]; then printf '\033[H\033[2J'; fi; }
header() { echo "$C_BOLD=== $* ===$C_RESET"; echo; }

# ---------- 发行版识别 ----------
OS_NAME="unknown"
PKG_FAMILY="unknown"
detect_os() {
  OS_NAME="$(uname -s 2>/dev/null || echo unknown)"
  local os_id="" os_like="" pretty=""
  if [ -r /etc/os-release ]; then
    os_id="$(sed -n 's/^ID=//p' /etc/os-release 2>/dev/null | head -n1 | tr -d '\"')"
    os_like="$(sed -n 's/^ID_LIKE=//p' /etc/os-release 2>/dev/null | head -n1 | tr -d '\"')"
    pretty="$(sed -n 's/^PRETTY_NAME=//p' /etc/os-release 2>/dev/null | head -n1 | tr -d '\"')"
  fi
  if [ -n "$pretty" ]; then OS_NAME="$pretty"; fi
  PKG_FAMILY="unknown"
  local key=" $os_id $os_like "
  case "$key" in
    *" debian "*|*" ubuntu "*|*" linuxmint "*) PKG_FAMILY="apt" ;;
    *" arch "*|*" manjaro "*) PKG_FAMILY="pacman" ;;
    *" fedora "*|*" rhel "*|*" centos "*) PKG_FAMILY="dnf" ;;
    *" opensuse "*|*" suse "*) PKG_FAMILY="zypper" ;;
  esac
  if [ "$PKG_FAMILY" = "unknown" ]; then
    local c
    for c in apt-get pacman dnf zypper; do
      if command -v "$c" >/dev/null 2>&1; then
        case "$c" in
          apt-get) PKG_FAMILY="apt" ;;
          pacman) PKG_FAMILY="pacman" ;;
          dnf) PKG_FAMILY="dnf" ;;
          zypper) PKG_FAMILY="zypper" ;;
        esac
        break
      fi
    done
  fi
}

pkg_install_hint() { # $1 = 包名（按发行版给出命令）
  case "$PKG_FAMILY" in
    apt) echo "sudo apt update && sudo apt install -y $1" ;;
    pacman) echo "sudo pacman -S --needed $1" ;;
    dnf) echo "sudo dnf install -y $1" ;;
    zypper) echo "sudo zypper install -y $1" ;;
    *) echo "（未识别的包管理器；请用你的发行版的包管理器安装 $1）" ;;
  esac
}

python_pkg_name() {
  case "$PKG_FAMILY" in
    pacman) echo "python" ;;
    *) echo "python3" ;;
  esac
}

# ---------- python 助手：JSON 配置 ----------
py_cfg() {
python3 - "$ROOT" "$@" <<'PY'
import datetime
import json
import os
import shutil
import sys

root = sys.argv[1]
action = sys.argv[2]
cfg_path = os.path.join(root, "config", "nori-backend.json")
default_path = os.path.join(root, "src", "main", "resources", "config", "nori-backend.json")
backup_dir = os.path.join(root, "backups", "config")

INT_FIELDS = {"ports.game", "ports.admin"}
FLOAT_FIELDS = {"tts.inworld.speakingRate", "tts.inworld.temperature",
                "tts.bailian.rate", "tts.bailian.pitch", "tts.bailian.volume"}

def deep_get(node, path):
    cur = node
    for part in path.split("."):
        if isinstance(cur, dict) and part in cur:
            cur = cur[part]
        else:
            return None
    return cur

def deep_set(node, path, value):
    parts = path.split(".")
    cur = node
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = value

def load(path):
    if not os.path.isfile(path):
        return None
    with open(path, encoding="utf-8") as f:
        return json.load(f)

def stamp():
    return datetime.datetime.now().strftime("%Y%m%d-%H%M%S")

if action == "get":
    path = sys.argv[3]
    value = deep_get(load(cfg_path) or {}, path)
    if value is None:
        value = deep_get(load(default_path) or {}, path)
    if value is None:
        print("")
    elif isinstance(value, bool):
        print("true" if value else "false")
    else:
        print(value)
elif action == "set":
    path = sys.argv[3]
    raw = sys.argv[4]
    cfg = load(cfg_path)
    if cfg is None:
        cfg = load(default_path) or {"version": 1}
    if path in INT_FIELDS:
        try:
            value = int(raw)
        except ValueError:
            sys.stderr.write("不是整数: " + raw + "\n")
            sys.exit(2)
        if value < 1 or value > 65535:
            sys.stderr.write("端口需要在 1-65535 之间\n")
            sys.exit(2)
    elif path in FLOAT_FIELDS:
        try:
            value = float(raw)
        except ValueError:
            sys.stderr.write("不是数字: " + raw + "\n")
            sys.exit(2)
    else:
        value = raw
    deep_set(cfg, path, value)
    os.makedirs(os.path.dirname(cfg_path), exist_ok=True)
    if os.path.isfile(cfg_path):
        os.makedirs(backup_dir, exist_ok=True)
        bak = os.path.join(backup_dir, "nori-backend.json.before-launcher-" + stamp())
        shutil.copy2(cfg_path, bak)
        sys.stderr.write("已备份: " + bak + "\n")
    tmp = cfg_path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)
        f.write("\n")
    os.replace(tmp, cfg_path)
elif action == "show":
    if os.path.isfile(cfg_path):
        with open(cfg_path, encoding="utf-8") as f:
            sys.stdout.write(f.read())
    else:
        print("（config/nori-backend.json 还不存在；启动时会用出厂默认配置）")
PY
}

# ---------- python 助手：.env ----------
py_env() {
python3 - "$ROOT" "$@" <<'PY'
import datetime
import os
import shlex
import shutil
import sys

root = sys.argv[1]
action = sys.argv[2]
env_path = os.path.join(root, ".env")
backup_dir = os.path.join(root, "backups")

def read_lines():
    if not os.path.isfile(env_path):
        return []
    with open(env_path, encoding="utf-8") as f:
        return f.read().splitlines()

def parse(lines):
    out = {}
    for line in lines:
        s = line.strip()
        if not s or s.startswith("#") or "=" not in s:
            continue
        if s.startswith("export "):
            s = s[len("export "):].strip()
        key, val = s.split("=", 1)
        key = key.strip()
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in "\"'":
            val = val[1:-1]
        out[key] = val
    return out

def stamp():
    return datetime.datetime.now().strftime("%Y%m%d-%H%M%S")

if action == "present":
    key = sys.argv[3]
    vals = parse(read_lines())
    val = os.environ.get(key)
    if val is None or val == "":
        val = vals.get(key, "")
    print("已设置" if val else "未设置")
elif action == "get":
    key = sys.argv[3]
    vals = parse(read_lines())
    print(vals.get(key, ""))
elif action == "set":
    key = sys.argv[3]
    val = sys.argv[4]
    if not key or "\n" in val or "\r" in val:
        sys.stderr.write("变量名或值不合法（不能有空行/换行）\n")
        sys.exit(2)
    lines = read_lines()
    found = False
    out = []
    for line in lines:
        s = line.strip()
        s2 = s[len("export "):].strip() if s.startswith("export ") else s
        if "=" in s2 and s2.split("=", 1)[0].strip() == key:
            out.append(key + "=" + val)
            found = True
        else:
            out.append(line)
    if not found:
        out.append(key + "=" + val)
    if os.path.isfile(env_path):
        os.makedirs(backup_dir, exist_ok=True)
        shutil.copy2(env_path, os.path.join(backup_dir, ".env.before-launcher-" + stamp()))
    tmp = env_path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write("\n".join(out) + "\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, env_path)
elif action == "export-sh":
    vals = parse(read_lines())
    for key, val in vals.items():
        if key in os.environ and os.environ[key] != "":
            continue
        val = val.replace("$PROJECT_DIR$", root)
        print("export " + key + "=" + shlex.quote(val))
PY
}

# 读取配置字段（允许为空），取不到时用默认
cfg_get() { py_cfg get "$1"; }
env_name() { # $1 配置路径，$2 默认变量名
  local n
  n="$(py_cfg get "$1")"
  if [ -z "$n" ]; then n="$2"; fi
  printf '%s' "$n"
}
apply_set() { # $1 path, $2 value
  local out rc
  out="$(py_cfg set "$1" "$2" 2>&1)"
  rc=$?
  if [ "$rc" -ne 0 ]; then err "  保存失败：$out"; return 1; fi
  if [ -n "$out" ]; then dim "  $out"; fi
  return 0
}
edit_text() { # $1 label, $2 path, $3 current
  local label="$1" path="$2" cur="$3" val
  printf '  %s [当前: %s]: ' "$label" "$cur"
  read -r val || return 0
  if [ -z "$val" ]; then dim "  （未修改）"; return 0; fi
  if [ "$val" = "-" ]; then val=""; fi
  if apply_set "$path" "$val"; then ok "  $label 已保存"; fi
}
set_secret() { # $1 envname, $2 label
  local name="$1" label="$2" val
  printf '  输入 %s（留空取消，不回显）: ' "$label"
  read -rs val
  echo
  if [ -z "$val" ]; then dim "  （未修改）"; return 0; fi
  if py_env set "$name" "$val" 2>/dev/null; then
    ok "  已写入 .env 的 $name（值不回显、不入库）"
  else
    err "  写入失败（值不能包含换行）"
  fi
  unset val
}

load_env() {
  if [ -f "$ENV_FILE" ]; then
    eval "$(py_env export-sh)"
    ok "已加载 .env 到本进程环境变量（$ENV_FILE）"
  else
    warn "没有 .env 文件；API Key 未加载（用菜单配置时会自动创建）"
  fi
}

# ---------- Java 检测 ----------
JAVA_MAJOR=""
JAVA_BIN=""
JDK25_HOME=""
java_major_of() {
  "$1" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1
}
detect_java() {
  JAVA_MAJOR=""
  JAVA_BIN=""
  JDK25_HOME=""
  local cand
  cand="$(command -v java 2>/dev/null || true)"
  if [ -n "$cand" ] && [ -x "$cand" ]; then
    JAVA_BIN="$cand"
    JAVA_MAJOR="$(java_major_of "$cand")"
  fi
  if [ -z "$JAVA_MAJOR" ] && [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
    JAVA_MAJOR="$(java_major_of "$JAVA_BIN")"
  fi
  if [ -z "$JAVA_MAJOR" ]; then JAVA_MAJOR="0"; fi
  # 找 JDK 25：JAVA_HOME、~/.jdks、发行版常见位置、SDKMAN
  local d m
  if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    m="$(java_major_of "$JAVA_HOME/bin/java")"
    if [ "$m" = "25" ]; then JDK25_HOME="$JAVA_HOME"; fi
  fi
  if [ -z "$JDK25_HOME" ]; then
    for d in "$HOME/.jdks"/jdk-25* "$HOME/.jdks"/25* /usr/lib/jvm/*25* /usr/lib/jvm/*-25-* /opt/*jdk*25* "$HOME/.sdkman/candidates/java"/25* "$HOME/.sdkman/candidates/java"/*-25*; do
      [ -x "$d/bin/java" ] || continue
      m="$(java_major_of "$d/bin/java")"
      if [ "$m" = "25" ]; then JDK25_HOME="$d"; break; fi
    done
  fi
  if [ -z "$JDK25_HOME" ] && [ "$JAVA_MAJOR" = "25" ] && [ -n "$JAVA_BIN" ]; then
    local real
    real="$(readlink -f "$JAVA_BIN" 2>/dev/null || true)"
    if [ -n "$real" ]; then JDK25_HOME="$(dirname "$(dirname "$real")")"; fi
  fi
}
print_java_status() {
  detect_java
  if [ "$JAVA_MAJOR" = "0" ]; then
    warn "Java：未检测到（PATH 与 JAVA_HOME 都没有 java）"
  elif [ "$JAVA_MAJOR" -ge 21 ]; then
    ok "Java：$JAVA_BIN（版本 $JAVA_MAJOR；满足 release jar 的 21+ 要求）"
  else
    err "Java：$JAVA_BIN（版本 $JAVA_MAJOR，低于 21，不满足要求）"
  fi
  if [ -n "$JDK25_HOME" ]; then
    ok "JDK 25 工具链：$JDK25_HOME（开发版会用这个 JAVA_HOME 启动 Gradle）"
  else
    warn "JDK 25 工具链：未找到（开发版 Gradle 工具链要求 JDK 25）"
  fi
}

menu_jdk_guide() {
  detect_os
  clear_screen
  header "如何安装 JDK（对应版本）"
  echo "当前系统：$OS_NAME"
  echo
  cat <<'TXT'
为什么需要 Java：
  - 开发版（源码启动，Gradle bootRun）：构建工具链固定为 JDK 25
    （build.gradle.kts 里 java.toolchain = 25）。Gradle 找不到 JDK 25 会报
    "No matching toolchains found for requested specification: {languageVersion=25}"。
  - 正式版（release 的 jar 包）：最低 JDK 21（jar 字节码目标是 21）。

推荐：Eclipse Temurin（Adoptium，免费开源）
  下载页：https://adoptium.net/temurin/releases/?version=25

  Windows（x64）：下载 .msi 双击安装，安装向导里勾选
        "Set JAVA_HOME variable" 和 "Add to PATH"；装完重新打开终端，再运行 start.bat。
  macOS：下载 .pkg 双击安装。
  Linux：下载 .tar.gz（不需要 root，解压到用户目录即可）：
        mkdir -p ~/.jdks
        tar -xzf ~/Downloads/OpenJDK25U-jdk_x64_linux_hotspot_*.tar.gz -C ~/.jdks
        export JAVA_HOME="$HOME/.jdks/<解压出来的目录名>"
        export PATH="$JAVA_HOME/bin:$PATH"
    把上面两行 export 写进你的 shell 配置文件（长期生效）：
        bash / zsh：~/.bashrc 或 ~/.zshrc
        fish（Arch 默认）：~/.config/fish/config.fish，语法是
            set -gx JAVA_HOME $HOME/.jdks/<目录名>
            set -gx PATH $JAVA_HOME/bin $PATH

验证：
    java -version      # 应显示 25.x（开发版）或 21.x 以上（仅跑 release jar）

备选：Microsoft Build of OpenJDK
  https://learn.microsoft.com/java/openjdk/download
TXT
  echo
  echo "按发行版的包管理器安装 JDK 25（需要管理员权限 / sudo）："
  case "$PKG_FAMILY" in
    apt)
      echo "  Debian 13+ / Ubuntu 25.04+ / Linux Mint 22+："
      echo "    sudo apt update && sudo apt install -y openjdk-25-jdk"
      echo "  如果提示找不到 openjdk-25-jdk（较老的 Debian/Ubuntu/Mint 源里没有 25）："
      echo "    用上面的 Temurin .tar.gz 解压到 ~/.jdks，不需要 root。"
      ;;
    pacman)
      echo "  Arch / Manjaro（滚动发行版，最新 jdk 一般为 25+）："
      echo "    sudo pacman -S --needed jdk-openjdk     # 或 jdk25-openjdk（若仓库里有）"
      echo "    pacman -Ss openjdk                      # 查看本仓库可用的版本"
      ;;
    dnf)
      echo "  Fedora："
      echo "    sudo dnf install -y java-25-openjdk-devel"
      echo "    dnf search openjdk                      # 若没有 java-25，查一下可用版本"
      ;;
    zypper)
      echo "  openSUSE："
      echo "    sudo zypper install -y java-25-openjdk-devel"
      ;;
    *)
      echo "  未识别的发行版：用系统包管理器装 JDK 25，或用上面的 Temurin 压缩包。"
      ;;
  esac
  echo
  echo "权限提示："
  echo "  - 包管理器安装（apt/pacman/dnf/zypper）需要 sudo 或管理员权限；"
  echo "    没有 sudo 权限（或不想改系统）时，用 Temurin .tar.gz 解压到 ~/.jdks（不改系统）。"
  echo "  - 解压后的 JDK 目录里 bin/java 要有执行权限（tar 一般自带；若丢了：chmod +x \"\$JAVA_HOME/bin/java\"）。"
  echo "  - 装好后重新打开终端；也可以直接回到菜单按 7 启动，脚本会自动找 ~/.jdks 下的 JDK 25。"
  echo
  read -r -p "回车返回..." _ || true
}

# ---------- 端口检查 ----------
port_in_use() {
  local port="$1"
  command -v ss >/dev/null 2>&1 || return 1
  ss -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]$port\$"
}

# ---------- 菜单 ----------
print_banner() {
  echo "$C_BOLD============================================================$C_RESET"
  echo "$C_BOLD Nori 后端 · 启动脚本（TUI）$C_RESET"
  echo " 当前启动项：$C_YELLOW开发版$C_RESET（从源码用 Gradle bootRun 启动）"
  echo " 正式版：要等 release 的 jar 包；发布后把 jar 放在项目根目录"
  echo "         或 release/ 目录，菜单里选「启动（正式版 · release jar）」。"
  echo "$C_BOLD============================================================$C_RESET"
  if [ ! -x "$ROOT/start.sh" ]; then
    warn "提示：start.sh 没有执行权限；可运行 bash start.sh，或先 chmod +x start.sh"
  fi
}

menu_llm() {
  while true; do
    clear_screen
    local keyname c
    keyname="$(env_name secrets.deepseekKeyEnv DEEPSEEK_API_KEY)"
    header "配置 LLM（OpenAI 兼容接口）"
    echo "  BaseURL : $(py_cfg get llm.baseUrl)"
    echo "  模型    : $(py_cfg get llm.model)"
    echo "  API Key : $(py_env present "$keyname")（.env 变量 $keyname，不显示值）"
    echo
    echo "  1) 修改 BaseURL（例如 https://api.deepseek.com）"
    echo "  2) 修改模型名（例如 deepseek-chat）"
    echo "  3) 设置 API Key（写入 .env，不进 git）"
    echo "  0) 返回（输入 - 可清空某个文本字段）"
    echo
    printf '请选择: '
    read -r c || return 0
    case "$c" in
      1) edit_text "BaseURL" "llm.baseUrl" "$(py_cfg get llm.baseUrl)" ;;
      2) edit_text "模型名" "llm.model" "$(py_cfg get llm.model)" ;;
      3) set_secret "$keyname" "LLM API Key" ;;
      0) return ;;
      *) warn "无效选择：$c" ;;
    esac
    echo
    read -r -p "回车继续..." _ || true
  done
}

menu_inworld() {
  while true; do
    clear_screen
    local keyname c
    keyname="$(env_name tts.inworld.keyEnv INWORLD_API_KEY)"
    header "配置 Inworld TTS"
    echo "  BaseURL   : $(py_cfg get tts.inworld.baseUrl)"
    echo "  模型      : $(py_cfg get tts.inworld.model)"
    echo "  音色      : $(py_cfg get tts.inworld.voice)"
    echo "  语言      : $(py_cfg get tts.inworld.language)"
    echo "  投递模式  : $(py_cfg get tts.inworld.deliveryMode)"
    echo "  语速      : $(py_cfg get tts.inworld.speakingRate)"
    echo "  API Key   : $(py_env present "$keyname")（.env 变量 $keyname，不显示值）"
    echo
    echo "  1) 修改 BaseURL"
    echo "  2) 修改模型（例如 inworld-tts-2）"
    echo "  3) 修改音色 voice"
    echo "  4) 修改语言（例如 zh-CN）"
    echo "  5) 修改投递模式（STABLE / BALANCED）"
    echo "  6) 修改语速 speakingRate（数字，如 1.0）"
    echo "  7) 设置 API Key（写入 .env）"
    echo "  0) 返回（输入 - 可清空某个文本字段）"
    echo
    printf '请选择: '
    read -r c || return 0
    case "$c" in
      1) edit_text "BaseURL" "tts.inworld.baseUrl" "$(py_cfg get tts.inworld.baseUrl)" ;;
      2) edit_text "模型" "tts.inworld.model" "$(py_cfg get tts.inworld.model)" ;;
      3) edit_text "音色" "tts.inworld.voice" "$(py_cfg get tts.inworld.voice)" ;;
      4) edit_text "语言" "tts.inworld.language" "$(py_cfg get tts.inworld.language)" ;;
      5) edit_text "投递模式" "tts.inworld.deliveryMode" "$(py_cfg get tts.inworld.deliveryMode)" ;;
      6) edit_text "语速" "tts.inworld.speakingRate" "$(py_cfg get tts.inworld.speakingRate)" ;;
      7) set_secret "$keyname" "Inworld API Key" ;;
      0) return ;;
      *) warn "无效选择：$c" ;;
    esac
    echo
    read -r -p "回车继续..." _ || true
  done
}

menu_bailian() {
  while true; do
    clear_screen
    local keyname c
    keyname="$(env_name tts.bailian.keyEnv DASHSCOPE_API_KEY)"
    header "配置阿里云百炼 TTS（DashScope）"
    echo "  BaseURL   : $(py_cfg get tts.bailian.baseUrl)"
    echo "  Workspace : $(py_cfg get tts.bailian.workspace)"
    echo "  模型      : $(py_cfg get tts.bailian.model)"
    echo "  音色      : $(py_cfg get tts.bailian.voice)"
    echo "  语言      : $(py_cfg get tts.bailian.language)"
    echo "  语速      : $(py_cfg get tts.bailian.rate)"
    echo "  API Key   : $(py_env present "$keyname")（.env 变量 $keyname，不显示值）"
    echo
    echo "  1) 修改 BaseURL（可留空；留空时按 workspace 推导）"
    echo "  2) 修改 Workspace（业务空间 id；BaseURL 留空时必填）"
    echo "  3) 修改模型（例如 qwen-audio-3.1-tts-plus）"
    echo "  4) 修改音色 voice"
    echo "  5) 修改语言（例如 zh）"
    echo "  6) 修改语速 rate（数字）"
    echo "  7) 设置 API Key（写入 .env）"
    echo "  0) 返回（输入 - 可清空某个文本字段）"
    echo
    echo "  BaseURL 留空且 Workspace 为空会报「百炼 TTS 未配置 baseUrl/workspace」。"
    echo "  更多参数（pitch / volume / instruction 等）可在管理页 /admin 或 config 文件里改。"
    echo
    printf '请选择: '
    read -r c || return 0
    case "$c" in
      1) edit_text "BaseURL" "tts.bailian.baseUrl" "$(py_cfg get tts.bailian.baseUrl)" ;;
      2) edit_text "Workspace" "tts.bailian.workspace" "$(py_cfg get tts.bailian.workspace)" ;;
      3) edit_text "模型" "tts.bailian.model" "$(py_cfg get tts.bailian.model)" ;;
      4) edit_text "音色" "tts.bailian.voice" "$(py_cfg get tts.bailian.voice)" ;;
      5) edit_text "语言" "tts.bailian.language" "$(py_cfg get tts.bailian.language)" ;;
      6) edit_text "语速 rate" "tts.bailian.rate" "$(py_cfg get tts.bailian.rate)" ;;
      7) set_secret "$keyname" "百炼（DashScope）API Key" ;;
      0) return ;;
      *) warn "无效选择：$c" ;;
    esac
    echo
    read -r -p "回车继续..." _ || true
  done
}

menu_provider() {
  clear_screen
  local cur c
  cur="$(py_cfg get tts.provider)"
  header "切换 TTS 服务商"
  echo "  当前服务商：$cur"
  echo
  echo "  1) inworld（Inworld TTS）"
  echo "  2) bailian（阿里云百炼 / DashScope）"
  echo "  0) 返回"
  echo
  printf '请选择: '
  read -r c || return 0
  case "$c" in
    1) if apply_set "tts.provider" "inworld"; then ok "  TTS 服务商已设为 inworld"; fi ;;
    2) if apply_set "tts.provider" "bailian"; then ok "  TTS 服务商已设为 bailian"; fi ;;
    0) return ;;
    *) warn "无效选择：$c" ;;
  esac
  echo
  read -r -p "回车返回..." _ || true
}

menu_ports() {
  clear_screen
  local c
  header "配置服务端口"
  echo "  game 端口（主站） : $(py_cfg get ports.game)"
  echo "  admin 端口（管理页）: $(py_cfg get ports.admin)"
  echo
  echo "  1) 修改 game 端口（默认 4183）"
  echo "  2) 修改 admin 端口（默认 4184）"
  echo "  0) 返回"
  echo
  echo "  注意：环境变量（如 SERVER_PORT / NORI_PORT）会覆盖这里的值。"
  echo
  printf '请选择: '
  read -r c || return 0
  case "$c" in
    1) edit_text "game 端口" "ports.game" "$(py_cfg get ports.game)" ;;
    2) edit_text "admin 端口" "ports.admin" "$(py_cfg get ports.admin)" ;;
    0) return ;;
    *) warn "无效选择：$c" ;;
  esac
  echo
  read -r -p "回车返回..." _ || true
}

menu_show() {
  clear_screen
  local k_llm k_inw k_bai
  k_llm="$(env_name secrets.deepseekKeyEnv DEEPSEEK_API_KEY)"
  k_inw="$(env_name tts.inworld.keyEnv INWORLD_API_KEY)"
  k_bai="$(env_name tts.bailian.keyEnv DASHSCOPE_API_KEY)"
  header "当前配置（脱敏：API Key 只显示是否已设置）"
  echo "--- 关键值（本地覆盖 + 出厂默认）---"
  echo "  LLM baseUrl=$(py_cfg get llm.baseUrl)  model=$(py_cfg get llm.model)"
  echo "  TTS provider=$(py_cfg get tts.provider)"
  echo "  Inworld  baseUrl=$(py_cfg get tts.inworld.baseUrl)  model=$(py_cfg get tts.inworld.model)  voice=$(py_cfg get tts.inworld.voice)  language=$(py_cfg get tts.inworld.language)  deliveryMode=$(py_cfg get tts.inworld.deliveryMode)  speakingRate=$(py_cfg get tts.inworld.speakingRate)"
  echo "  百炼     baseUrl=$(py_cfg get tts.bailian.baseUrl)  workspace=$(py_cfg get tts.bailian.workspace)  model=$(py_cfg get tts.bailian.model)  voice=$(py_cfg get tts.bailian.voice)  language=$(py_cfg get tts.bailian.language)  rate=$(py_cfg get tts.bailian.rate)"
  echo "  端口     game=$(py_cfg get ports.game)  admin=$(py_cfg get ports.admin)"
  echo
  echo "--- API Key 状态（.env / 环境变量）---"
  printf '  %-22s %s\n' "$k_llm" "$(py_env present "$k_llm")"
  printf '  %-22s %s\n' "$k_inw" "$(py_env present "$k_inw")"
  printf '  %-22s %s\n' "$k_bai" "$(py_env present "$k_bai")"
  echo
  echo "--- config/nori-backend.json 原文（不含密钥；密钥在 .env）---"
  py_cfg show
  echo
  read -r -p "回车返回..." _ || true
}

start_dev() {
  clear_screen
  header "启动（开发版 · Gradle bootRun）"
  warn "这是开发版：从源码构建并启动（Gradle bootRun）。正式版要等 release 的 jar 包。"
  echo

  detect_java
  local ans
  if [ -n "$JDK25_HOME" ]; then
    export JAVA_HOME="$JDK25_HOME"
    export PATH="$JDK25_HOME/bin:$PATH"
    ok "开发版使用 JDK 25：$JDK25_HOME"
  elif [ "$JAVA_MAJOR" = "0" ] || [ "$JAVA_MAJOR" -lt 21 ]; then
    err "未检测到可用的 Java（开发版构建需要 JDK 25；最低 21）。"
    echo
    read -r -p "查看 JDK 下载引导？[Y/n]: " ans || true
    case "$ans" in n|N) ;; *) menu_jdk_guide ;; esac
    return
  else
    warn "没有找到 JDK 25（开发版 Gradle 工具链要求 25；当前 java 是 $JAVA_MAJOR）。"
    echo "  Gradle 找不到 JDK 25 会报 No matching toolchains found ..."
    read -r -p "先看 JDK 安装引导？[Y/n]: " ans || true
    case "$ans" in n|N) ;; *) menu_jdk_guide ;; esac
    read -r -p "仍然尝试用当前 Java 启动吗？[y/N]: " ans || true
    case "$ans" in y|Y) ;; *) return ;; esac
  fi

  load_env
  echo
  echo "API Key 状态："
  local n
  n="$(env_name secrets.deepseekKeyEnv DEEPSEEK_API_KEY)"
  printf '  %-22s %s\n' "$n" "$(py_env present "$n")"
  n="$(env_name tts.inworld.keyEnv INWORLD_API_KEY)"
  printf '  %-22s %s\n' "$n" "$(py_env present "$n")"
  n="$(env_name tts.bailian.keyEnv DASHSCOPE_API_KEY)"
  printf '  %-22s %s\n' "$n" "$(py_env present "$n")"
  echo

  # 端口占用提示
  local port
  port="$(py_cfg get ports.game)"
  if [ -z "$port" ]; then port="4183"; fi
  if port_in_use "$port"; then
    warn "端口 $port 已有监听：可能已经有一个后端实例在跑（或 IDEA 里的 4183）。"
    read -r -p "继续启动吗？[y/N]: " ans || true
    case "$ans" in y|Y) ;; *) return ;; esac
  fi

  # 执行位检查（解压、跨系统拷贝可能丢 x 位），尝试修复
  local need_chmod=0
  if [ -f "$ROOT/tools/gtest.sh" ] && [ ! -x "$ROOT/tools/gtest.sh" ]; then
    need_chmod=1
  fi
  if [ -f "$ROOT/gradlew" ] && [ ! -x "$ROOT/gradlew" ]; then
    need_chmod=1
  fi
  if [ "$need_chmod" = "1" ]; then
    chmod +x "$ROOT/tools/gtest.sh" "$ROOT/gradlew" 2>/dev/null || true
    if [ ! -x "$ROOT/gradlew" ] || { [ -f "$ROOT/tools/gtest.sh" ] && [ ! -x "$ROOT/tools/gtest.sh" ]; }; then
      err "无法自动补上执行位（文件权限或文件系统不支持）。"
      echo "  请手动执行：chmod +x tools/gtest.sh gradlew"
      echo "  （本仓库文件归你所有时一般不需要 sudo；仍失败再试：sudo chmod +x tools/gtest.sh gradlew）"
      echo "  如果是 NTFS / FAT 等不支持 Unix 权限的挂载盘，请把项目放到 Linux 文件系统（如 ~/）再试。"
      read -r -p "仍要尝试用 bash 直接运行 gradlew 吗？[y/N]: " ans || true
      case "$ans" in y|Y) ;; *) return ;; esac
    fi
  fi

  # flock（tools/gtest.sh 依赖）
  if [ -f "$ROOT/tools/gtest.sh" ] && ! command -v flock >/dev/null 2>&1; then
    detect_os
    warn "未找到 flock（tools/gtest.sh 需要它，属于 util-linux）。"
    echo "  安装：$(pkg_install_hint util-linux)"
    read -r -p "继续尝试启动（可能会失败）？[y/N]: " ans || true
    case "$ans" in y|Y) ;; *) return ;; esac
  fi

  read -r -p "使用离线模式（--offline，已有依赖缓存时推荐；首次构建选 n）？[Y/n]: " ans || true
  local offline="--offline"
  case "$ans" in n|N) offline="" ;; esac

  echo
  info "运行：./tools/gtest.sh $offline bootRun   （Ctrl+C 停止）"
  echo
  local rc
  if [ -f "$ROOT/tools/gtest.sh" ] && [ -x "$ROOT/tools/gtest.sh" ]; then
    ./tools/gtest.sh $offline bootRun
    rc=$?
  elif [ -x "$ROOT/gradlew" ]; then
    ./gradlew $offline bootRun
    rc=$?
  elif [ -f "$ROOT/gradlew" ]; then
    bash "$ROOT/gradlew" $offline bootRun
    rc=$?
  else
    err "找不到 tools/gtest.sh 也找不到 gradlew：确认在项目根目录运行 start.sh。"
    read -r -p "回车返回..." _ || true
    return
  fi
  echo
  if [ "$rc" -eq 0 ]; then ok "后端已退出（正常）"; else err "后端退出码 $rc（非 0：看上面的报错）"; fi
  onexit_hint "$rc"
  read -r -p "回车返回菜单..." _ || true
}

onexit_hint() {
  local rc="$1"
  if [ "$rc" = "0" ]; then return 0; fi
  echo "  常见原因："
  echo "  - 缺 JDK 25（No matching toolchains found）→ 菜单 9 看安装引导"
  echo "  - 端口被占用（Address already in use）→ 先停掉 4183 上的旧进程"
  echo "  - 依赖没缓存（--offline 失败）→ 重新启动时选联网（离线模式选 n）"
  echo "  - API Key 未设置 → 回到菜单 1/2/3 配置"
}

find_release_jar() {
  local j
  if [ -n "$NORI_JAR" ] && [ -f "$NORI_JAR" ]; then
    printf '%s' "$NORI_JAR"
    return 0
  fi
  for j in "$ROOT"/*.jar "$ROOT"/release/*.jar "$ROOT"/build/libs/nori-backend-*.jar; do
    case "$j" in *-plain.jar|*-sources.jar|*-javadoc.jar) continue ;; esac
    if [ -f "$j" ]; then
      printf '%s' "$j"
      return 0
    fi
  done
  return 1
}

start_release() {
  clear_screen
  header "启动（正式版 · release jar）"
  echo "正式版 = release 发布的 jar 包（java -jar 启动，不经过 Gradle）。"
  echo
  local jar
  if ! jar="$(find_release_jar)"; then
    warn "没有找到 release jar 包。"
    echo "  正式版要等 release 发布（GitHub / Gitee Releases）。发布后把 jar 放到："
    echo "    - 项目根目录：nori-backend*.jar"
    echo "    - 或 release/ 目录"
    echo "  也可以设置环境变量 NORI_JAR=/path/to/nori-backend.jar"
    echo
    echo "  目前请先用菜单「启动（开发版 · Gradle bootRun）」（从源码启动）。"
    echo
    read -r -p "回车返回..." _ || true
    return
  fi
  echo "找到 jar：$jar"
  detect_java
  local ans
  if [ "$JAVA_MAJOR" = "0" ] || [ "$JAVA_MAJOR" -lt 21 ]; then
    err "运行 release jar 需要 JDK 21+，当前没有可用的 Java。"
    echo
    read -r -p "查看 JDK 下载引导？[Y/n]: " ans || true
    case "$ans" in n|N) ;; *) menu_jdk_guide ;; esac
    return
  fi
  load_env
  echo
  info "运行：$JAVA_BIN -jar $jar"
  echo
  "$JAVA_BIN" -jar "$jar"
  local rc=$?
  echo
  if [ "$rc" -eq 0 ]; then ok "后端已退出（正常）"; else err "后端退出码 $rc（非 0：看上面的报错）"; fi
  onexit_hint "$rc"
  read -r -p "回车返回菜单..." _ || true
}

# ---------- 环境自检 ----------
if ! command -v python3 >/dev/null 2>&1; then
  detect_os
  err "未找到 python3：本脚本用 python3 读写 JSON 配置和 .env。"
  echo "  安装命令（需要管理员权限 / sudo）："
  echo "    $(pkg_install_hint "$(python_pkg_name)")"
  echo "  或者手动编辑 config/nori-backend.json 与 .env，再用 ./tools/gtest.sh --offline bootRun 启动。"
  exit 1
fi

# ---------- 主菜单 ----------
while true; do
  clear_screen
  print_banner
  print_java_status
  echo
  echo "  1) 配置 LLM（BaseURL / 模型 / API Key）"
  echo "  2) 配置 Inworld TTS（BaseURL / 模型 / 音色 / 语速 / API Key）"
  echo "  3) 配置阿里云百炼 TTS（BaseURL / Workspace / 模型 / 音色 / API Key）"
  echo "  4) 切换当前 TTS 服务商（当前：$(py_cfg get tts.provider)）"
  echo "  5) 配置服务端口（当前 game=$(py_cfg get ports.game) admin=$(py_cfg get ports.admin)）"
  echo "  6) 查看当前配置（脱敏）"
  echo "  7) 启动（开发版 · Gradle bootRun）"
  echo "  8) 启动（正式版 · release jar）"
  echo "  9) 查看 JDK 安装引导（下载对应版本）"
  echo "  0) 退出"
  echo
  printf '请选择: '
  read -r choice || { echo; break; }
  case "$choice" in
    1) menu_llm ;;
    2) menu_inworld ;;
    3) menu_bailian ;;
    4) menu_provider ;;
    5) menu_ports ;;
    6) menu_show ;;
    7) start_dev ;;
    8) start_release ;;
    9) menu_jdk_guide ;;
    0|q|Q) break ;;
    *) warn "无效选择：$choice" ;;
  esac
done
echo "已退出。"
