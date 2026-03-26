#!/usr/bin/env bash
# LocalFileSearch 项目清理脚本 (Linux / macOS)
# 用法：bash cleanup.sh [--yes]
#   --yes  跳过所有交互确认（CI 友好）

set -euo pipefail

BASE="$(cd "$(dirname "$0")" && pwd)"
AUTO=false
[[ "${1:-}" == "--yes" ]] && AUTO=true

# 颜色
if [[ -t 1 ]]; then
  BOLD="\033[1m"; GREEN="\033[32m"; YELLOW="\033[33m"; RED="\033[31m"; RESET="\033[0m"
else
  BOLD=""; GREEN=""; YELLOW=""; RED=""; RESET=""
fi

echo -e "${BOLD}============================================================${RESET}"
echo -e "${BOLD} LocalFileSearch 项目清理脚本 (Linux/macOS)${RESET}"
echo -e " 目录: $BASE"
echo -e "${BOLD}============================================================${RESET}"
echo

TOTAL=0
BYTES=0

_rm() {
  local f="$1"
  if [[ -f "$f" ]]; then
    BYTES=$(( BYTES + $(stat -c%s "$f" 2>/dev/null || stat -f%z "$f" 2>/dev/null || echo 0) ))
    echo -e "  ${GREEN}删除:${RESET} $(basename "$f")"
    rm -f "$f"
    TOTAL=$(( TOTAL + 1 ))
  fi
}

# ──────────────────────────────────────────────────────────────
# 步骤 1：logback 归档日志（保留当前 claw.log / claw-large-files.log / claw-parse-errors.log）
# ──────────────────────────────────────────────────────────────
echo -e "${BOLD}[1/4] 清理 logback 归档日志...${RESET}"
shopt -s nullglob
for f in \
    "$BASE"/claw.2[0-9][0-9][0-9]-*.log \
    "$BASE"/claw-large-files.2[0-9][0-9][0-9]-*.log \
    "$BASE"/claw-parse-errors.2[0-9][0-9][0-9]-*.log \
    "$BASE"/claw-index-errors.log; do
  _rm "$f"
done
shopt -u nullglob
echo "  完成"

# ──────────────────────────────────────────────────────────────
# 步骤 2：构建临时输出文件
# ──────────────────────────────────────────────────────────────
echo
echo -e "${BOLD}[2/4] 清理构建临时输出文件...${RESET}"
shopt -s nullglob
for f in "$BASE"/build_out*.txt "$BASE"/build_out.txt; do
  _rm "$f"
done
shopt -u nullglob
echo "  完成"

# ──────────────────────────────────────────────────────────────
# 步骤 3：OnlyOffice 日志
# ──────────────────────────────────────────────────────────────
echo
echo -e "${BOLD}[3/4] 清理 OnlyOffice 日志...${RESET}"
OO_LOG="$BASE/onlyoffice/data/logs"
if [[ -d "$OO_LOG" ]]; then
  while IFS= read -r -d '' f; do
    _rm "$f"
  done < <(find "$OO_LOG" -type f -name "*.log" -print0)
  echo "  完成"
else
  echo "  (onlyoffice/data/logs 不存在，跳过)"
fi

# ──────────────────────────────────────────────────────────────
# 步骤 4：target/ 构建产物（单独询问）
# ──────────────────────────────────────────────────────────────
echo
echo -e "${BOLD}[4/4] target/ 构建产物...${RESET}"
if [[ -d "$BASE/target" ]]; then
  if $AUTO; then
    echo -e "  ${YELLOW}--yes 模式：跳过 target/（需手动传 --clean-target 参数才删除）${RESET}"
  else
    read -rp "  target/ 目录存在，是否删除？(约 100MB) [y/N] " ans
    if [[ "$ans" =~ ^[Yy]$ ]]; then
      echo "  正在删除 target/..."
      rm -rf "$BASE/target"
      echo -e "  ${GREEN}target/ 已删除${RESET}"
      TOTAL=$(( TOTAL + 1 ))
    else
      echo "  跳过 target/"
    fi
  fi
else
  echo "  (target/ 不存在，跳过)"
fi

# ──────────────────────────────────────────────────────────────
# 汇总
# ──────────────────────────────────────────────────────────────
echo
echo -e "${BOLD}============================================================${RESET}"
MB=$(( BYTES / 1024 / 1024 ))
KB=$(( BYTES / 1024 ))
echo -e "${BOLD} 清理完成：共删除 ${TOTAL} 个文件，释放约 ${MB} MB (${BYTES} bytes)${RESET}"
echo -e "${BOLD}============================================================${RESET}"
