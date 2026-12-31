#!/usr/bin/env bash
# 将上游 Kunzisoft/KeePassDX 的更新合入 KeePassWD 的独立分支，并列出冲突热点。
# 用法：bash scripts/sync-upstream.sh [上游 tag，默认 upstream/master]
set -euo pipefail

cd "$(dirname "$0")/.."

if [[ -n "$(git status --porcelain)" ]]; then
  echo "工作区不干净，请先提交或暂存改动。" >&2
  exit 1
fi

git fetch upstream --tags

TARGET="${1:-upstream/master}"
BRANCH="sync/upstream-$(echo "$TARGET" | tr '/' '-')"

echo "==> 上游相对当前基线的提交："
git log --oneline "HEAD..$TARGET" | head -30 || true

echo "==> 创建分支 $BRANCH"
git checkout -b "$BRANCH" master

if git merge --no-ff --no-commit "$TARGET"; then
  echo "==> 无冲突，请检查合并结果后提交："
  git status --short
else
  echo "==> 存在冲突，冲突文件清单："
  git diff --name-only --diff-filter=U
  echo
  echo "==> 冲突热点处理策略见 UPSTREAM-SYNC.md 第三节。"
  echo "    database/.../webdav/* 与 WebDav*Activity 等本 fork 独占文件请保留本 fork 版本。"
  exit 2
fi
