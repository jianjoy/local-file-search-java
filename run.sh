#!/usr/bin/env bash
# ════════════════════════════════════════════════════════
#  LocalFileSearch — 启动脚本 (Linux / macOS)
#
#  【配置说明】
#  如果系统未配置 JAVA_HOME，或存在多版本 JDK，
#  请取消注释并修改下方 JAVA_HOME_OVERRIDE 的值。
#
#  用法:
#    ./run.sh                           使用 claw.conf 中的目录
#    ./run.sh --root /data/docs         指定目录
#    ./run.sh --root /data --doc-only   只索引文档类型
#    ./run.sh --no-index                不重建索引，直接启动
#    ./run.sh --port 8080               指定端口（默认 18080）
# ════════════════════════════════════════════════════════

# ── 在此处填写你的 JDK 路径（留空=使用系统默认） ──────
JAVA_HOME_OVERRIDE=""
# Linux 示例：
# JAVA_HOME_OVERRIDE="/usr/lib/jvm/java-21-openjdk-amd64"
# JAVA_HOME_OVERRIDE="/opt/jdk-21"
# macOS (Homebrew) 示例：
# JAVA_HOME_OVERRIDE="/opt/homebrew/opt/openjdk@21"
# JAVA_HOME_OVERRIDE="/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home"
# ────────────────────────────────────────────────────────

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="${SCRIPT_DIR}/target/local-file-search-1.0.0.jar"
LIB="${SCRIPT_DIR}/target/lib"
PORT=18080

# JVM 参数与 run.bat 保持对齐：
#   -Xmx1024m / -Xms256m / -Xss512k  — 堆栈控制
#   -XX:HeapBaseMinAddress=6g         — 仅在 64-bit Linux/macOS 有效，忽略则无副作用
#   --add-opens                       — Lucene 9 MMapDirectory 在 Java 21+ 需要访问 java.nio 内部
JVM_OPTS="-Xmx1024m -Xms256m -Xss512k \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED"

# ── 确定 JAVA_HOME ──────────────────────────────────────
if [ -n "$JAVA_HOME_OVERRIDE" ]; then
  if [ ! -x "${JAVA_HOME_OVERRIDE}/bin/java" ]; then
    echo "[ERROR] JAVA_HOME_OVERRIDE 路径无效: ${JAVA_HOME_OVERRIDE}"
    exit 1
  fi
  export JAVA_HOME="$JAVA_HOME_OVERRIDE"
  export PATH="${JAVA_HOME}/bin:${PATH}"
elif [ -n "$JAVA_HOME" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
  export PATH="${JAVA_HOME}/bin:${PATH}"
else
  # 从 PATH 中的 java 反推 JAVA_HOME
  JAVA_BIN=$(command -v java 2>/dev/null)
  if [ -z "$JAVA_BIN" ]; then
    echo "[ERROR] 未找到 java 命令。请设置 JAVA_HOME_OVERRIDE 或将 Java 17+ 加入 PATH"
    exit 1
  fi
  JAVA_REAL=$(readlink -f "$JAVA_BIN" 2>/dev/null || readlink "$JAVA_BIN" 2>/dev/null || echo "$JAVA_BIN")
  JAVA_BIN_DIR=$(dirname "$JAVA_REAL")
  export JAVA_HOME=$(dirname "$JAVA_BIN_DIR")
  export PATH="${JAVA_HOME}/bin:${PATH}"
fi

JAVA_EXE="${JAVA_HOME}/bin/java"
if [ ! -x "$JAVA_EXE" ]; then
  echo "[ERROR] java 可执行文件不存在: ${JAVA_EXE}"
  exit 1
fi

# ── 检查 JAR ─────────────────────────────────────────────
if [ ! -f "$JAR" ]; then
  echo "[ERROR] 未找到 JAR: ${JAR}"
  echo "        请先运行 ./build.sh 构建项目"
  exit 1
fi

# ── 启动 ─────────────────────────────────────────────────
echo ""
echo " [Java]  ${JAVA_HOME}"
echo " [启动]  LocalFileSearch 启动中..."
echo " [地址]  http://localhost:${PORT}"
echo " [停止]  按 Ctrl+C"
echo ""

cd "$SCRIPT_DIR"

# 使用 -cp JAR:lib/* 而非 -jar，以便正确加载 target/lib/ 下的所有依赖
# （-jar 模式会忽略 -cp，导致 sqlite-jdbc 等外部 jar 无法加载）
exec "$JAVA_EXE" $JVM_OPTS \
  -cp "${JAR}:${LIB}/*" \
  com.claw.server.ClawServer "$@"
