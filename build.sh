#!/usr/bin/env bash
# ════════════════════════════════════════════════════════
#  LocalFileSearch — 构建脚本 (Linux / macOS)
#
#  【配置说明】
#  如果系统未配置 JAVA_HOME，或存在多版本 JDK，
#  请取消注释并修改下方 JAVA_HOME 和 MAVEN_HOME 的值。
#
#  最低要求：Java 17+（推荐 Java 21/23）
# ════════════════════════════════════════════════════════

# ── 在此处填写你的 JDK 路径（留空=使用系统默认） ──────
JAVA_HOME_OVERRIDE=""
# Linux 示例：
# JAVA_HOME_OVERRIDE="/usr/lib/jvm/java-21-openjdk-amd64"
# JAVA_HOME_OVERRIDE="/opt/jdk-21"
# macOS (Homebrew) 示例：
# JAVA_HOME_OVERRIDE="/opt/homebrew/opt/openjdk@21"
# JAVA_HOME_OVERRIDE="/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home"

# ── 在此处填写你的 Maven 路径（留空=使用系统默认） ──────
MAVEN_HOME_OVERRIDE=""
# 示例：
# MAVEN_HOME_OVERRIDE="/opt/apache-maven-3.9.6"

# ════════════════════════════════════════════════════════
#   以下内容无需修改
# ════════════════════════════════════════════════════════
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="${SCRIPT_DIR}/target/local-file-search-1.0.0.jar"

echo ""
echo " ╔══════════════════════════════════════╗"
echo " ║  LocalFileSearch — Build Script    ║"
echo " ╚══════════════════════════════════════╝"
echo ""

# ── Step 1: 确定 JAVA_HOME ──────────────────────────────
if [ -n "$JAVA_HOME_OVERRIDE" ]; then
  if [ ! -x "${JAVA_HOME_OVERRIDE}/bin/java" ]; then
    echo "[ERROR] JAVA_HOME_OVERRIDE 路径无效: ${JAVA_HOME_OVERRIDE}"
    exit 1
  fi
  export JAVA_HOME="$JAVA_HOME_OVERRIDE"
  export PATH="${JAVA_HOME}/bin:${PATH}"
  echo "[OK] 使用指定 JDK: ${JAVA_HOME}"
elif [ -n "$JAVA_HOME" ]; then
  # 使用环境变量中已有的 JAVA_HOME
  if [ ! -x "${JAVA_HOME}/bin/java" ]; then
    echo "[WARN] 系统 JAVA_HOME 路径无效: ${JAVA_HOME}，尝试从 PATH 找 java..."
    unset JAVA_HOME
  else
    export PATH="${JAVA_HOME}/bin:${PATH}"
    echo "[OK] 使用系统 JAVA_HOME: ${JAVA_HOME}"
  fi
fi

# 若 JAVA_HOME 仍为空，尝试从 PATH 中的 java 反推
if [ -z "$JAVA_HOME" ]; then
  JAVA_BIN=$(command -v java 2>/dev/null)
  if [ -z "$JAVA_BIN" ]; then
    echo "[ERROR] 未找到 java 命令。请设置 JAVA_HOME_OVERRIDE 或将 Java 17+ 加入 PATH"
    exit 1
  fi
  # 跟随符号链接到真实路径
  JAVA_REAL=$(readlink -f "$JAVA_BIN" 2>/dev/null || readlink "$JAVA_BIN" 2>/dev/null || echo "$JAVA_BIN")
  JAVA_BIN_DIR=$(dirname "$JAVA_REAL")
  export JAVA_HOME=$(dirname "$JAVA_BIN_DIR")
  export PATH="${JAVA_HOME}/bin:${PATH}"
  echo "[OK] 从 PATH 推断 JAVA_HOME: ${JAVA_HOME}"
fi

# 版本检查（仅提示，不强制中止，可能 java -version 输出格式不一）
JAVA_VER=$("${JAVA_HOME}/bin/java" -version 2>&1 | head -1)
echo "[OK] Java 版本: ${JAVA_VER}"

# ── Step 2: 确定 Maven ──────────────────────────────────
MVN_CMD=""

if [ -n "$MAVEN_HOME_OVERRIDE" ]; then
  if [ -x "${MAVEN_HOME_OVERRIDE}/bin/mvn" ]; then
    MVN_CMD="${MAVEN_HOME_OVERRIDE}/bin/mvn"
    echo "[OK] 使用指定 Maven: ${MAVEN_HOME_OVERRIDE}"
  else
    echo "[ERROR] MAVEN_HOME_OVERRIDE 路径无效: ${MAVEN_HOME_OVERRIDE}"
    exit 1
  fi
fi

if [ -z "$MVN_CMD" ] && [ -n "$MAVEN_HOME" ] && [ -x "${MAVEN_HOME}/bin/mvn" ]; then
  MVN_CMD="${MAVEN_HOME}/bin/mvn"
  echo "[OK] 使用系统 MAVEN_HOME: ${MAVEN_HOME}"
fi

if [ -z "$MVN_CMD" ]; then
  MVN_CMD=$(command -v mvn 2>/dev/null)
  if [ -n "$MVN_CMD" ]; then
    echo "[OK] 使用 PATH 中的 Maven: ${MVN_CMD}"
  fi
fi

if [ -z "$MVN_CMD" ]; then
  echo "[ERROR] 未找到 Maven。请安装 Maven 3.6+ 或设置 MAVEN_HOME_OVERRIDE"
  echo "        Ubuntu/Debian: sudo apt install maven"
  echo "        macOS (Homebrew): brew install maven"
  exit 1
fi

MVN_VER=$("$MVN_CMD" --version 2>/dev/null | head -1)
echo "[OK] Maven: ${MVN_VER}"

# ── Step 3: 执行构建 ─────────────────────────────────────
echo ""
echo "[BUILD] 执行 mvn package -DskipTests ..."
echo "[BUILD] 首次构建会下载 Lucene/Tika 等依赖（约 100MB），请确保网络畅通"
echo ""

cd "$SCRIPT_DIR"
"$MVN_CMD" package -DskipTests

echo ""
echo " ══════════════════════════════════════════"
echo "  [SUCCESS] 构建成功！"
echo "  [OUTPUT]  ${JAR}"
echo " ══════════════════════════════════════════"
echo ""
echo "  运行方式："
echo "    ./run.sh                         （使用 claw.conf 配置）"
echo "    ./run.sh --root /data/docs"
echo "    ./run.sh --root /data/docs --doc-only"
echo ""
