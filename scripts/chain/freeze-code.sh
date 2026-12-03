#!/bin/bash
# Freezes the non-Java code a run reads (Python package, chain scripts, encoder resources) of one commit into a folder,
# so a long run keeps using that code while the checkout moves on. The Java side is frozen by freeze-build.sh.
# Usage: freeze-code.sh <commit> <dest> [repo]
# Writes <dest>/python, <dest>/scripts/chain, <dest>/agent-core/src/main/resources/magicdosa/agent/encoder and
# <dest>/commit.txt. Refuses when a file the run needs is missing, so a partial archive (12-03: gen0-c305/code had no
# sprt_status.py, and the acceptance summary crashed after the games) cannot be used.
set -e
COMMIT=${1:?usage: freeze-code.sh <commit> <dest> [repo]}
DEST=${2:?usage: freeze-code.sh <commit> <dest> [repo]}
REPO=${3:-/e/workspace/magicdosa}
PATHS="python scripts/chain agent-core/src/main/resources/magicdosa/agent/encoder"
# read by league.py (sprt_status.py through chain_dir), the gate and regen scripts and the loop
NEEDED="python/magicdosa/league.py python/magicdosa/loop.py python/magicdosa/pretrain.py python/magicdosa/finetune.py
  python/magicdosa/versions.py scripts/chain/sprt_status.py scripts/chain/sprt-gate.sh scripts/chain/imitation-regen.sh"
FULL=$(git -C "$REPO" rev-parse --verify "$COMMIT^{commit}")
rm -rf "$DEST.tmp"; mkdir -p "$DEST.tmp"
trap 'rm -rf "$DEST.tmp"' ERR
git -C "$REPO" archive "$FULL" $PATHS | tar -x -C "$DEST.tmp"
for f in $NEEDED; do
  [ -f "$DEST.tmp/$f" ] || { echo "refused: $f missing in $COMMIT"; rm -rf "$DEST.tmp"; exit 1; }
done
echo "$FULL $(git -C "$REPO" log -1 --format=%cI "$FULL") frozen $(date '+%F %T')" > "$DEST.tmp/commit.txt"
rm -rf "$DEST" && mv "$DEST.tmp" "$DEST"
echo "frozen code $DEST at ${FULL:0:7}"
