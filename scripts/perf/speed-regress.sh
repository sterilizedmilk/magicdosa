#!/bin/bash
# Speed regression bench (docs/speed-regress.md): searches a frozen root set with a fixed leaf model on one build and
# appends a row to E:/magicdosa-runs/perf/speed-regress.tsv, compared with the baseline row (a headline number 10% or
# more slower is reported). Measurement only: nothing goes to training or the league.
#
# usage: speed-regress.sh [--wait] [--quiet <hours>] [--baseline] [--note <text>] <classes root> <build label>
#   <classes root>: a frozen chain build (E:/magicdosa-runs/chain/builds/<sha>) or a compiled checkout (its
#                   */target/classes dirs); <build label>: the commit, e.g. c896875
#   --wait:      wait for the machine lock (E:/magicdosa-runs/perf/lock, perf/LOCK-RULES.md) instead of giving up
#   --quiet <h>: before taking the lock, wait up to <h> hours for a quiet machine (no perf/running entry with a live PID,
#                no other java/python process); past that it measures anyway and the row is marked loaded, which is
#                judged on thread CPU only, with a wider tolerance (docs/speed-regress.md "Load")
#   --baseline:  mark the row as the new baseline for later comparisons
#   GEN0_QUEUE=<perf/gen0-queue file>: removed once the lock is held (a gen0-blocker run, LOCK-RULES.md)
#   SPEED_REGRESS_JVM="-D..." : extra JVM options for a variant of the same build (recorded in the row's note)
# exit: 0 done (also when slower: the report says so), 2 setup problem or roots that no longer replay (no row),
#       3 locked (without --wait)
set -u
P=${PERF_DIR:-/e/magicdosa-runs/perf}
C=/e/magicdosa-runs/chain
ROOTS=${ROOTS:-$P/roots-v3}
WAIT=0; BASE=0; NOTE=""; QUIET_H=""
while [ $# -gt 0 ]; do
  case "$1" in
    --wait) WAIT=1; shift ;;
    --quiet) QUIET_H=$2; shift 2 ;;
    --baseline) BASE=1; shift ;;
    --note) NOTE=$2; shift 2 ;;
    *) break ;;
  esac
done
[ $# -eq 2 ] || { sed -n 2,14p "$0"; exit 2; }
B=$1; LABEL=$2
HERE=$(cd "$(dirname "$0")" && pwd)

VOCAB=$(grep -m1 '^#version' "$B/agent-core/target/classes/magicdosa/agent/encoder/vocab.tsv" 2>/dev/null | awk '{print $2}')
[ -n "$VOCAB" ] || { echo "no vocab.tsv under $B/agent-core/target/classes"; exit 2; }
ENCODER=$(/e/jdk/jdk17/bin/javap -constants -cp "$B/agent-core/target/classes" magicdosa.agent.AgentCore 2>/dev/null | grep -o 'ENCODER_VERSION = [0-9]*' | grep -o '[0-9]*$')
[ -n "$ENCODER" ] || { echo "no ENCODER_VERSION in $B/agent-core/target/classes"; exit 2; }
# the bench leaf per encoder and vocabulary version (docs/speed-regress.md), all the same weights
# the build's model version (AgentCore.MODEL_VERSION; builds before it read 4): model 5 and later refuse older files, so
# their leaf is the same weights re-exported with a -m<model> suffix (bit-identical outputs, docs/speed-regress.md)
MODELV=$(/e/jdk/jdk17/bin/javap -constants -cp "$B/agent-core/target/classes" magicdosa.agent.AgentCore 2>/dev/null | grep -o 'MODEL_VERSION = [0-9]*' | grep -o '[0-9]*$')
MODELV=${MODELV:-4}
MODEL=$P/leaf/g1k-off-e$ENCODER-v$VOCAB$([ "$MODELV" -ge 5 ] && echo "-m$MODELV").onnx
if [ ! -f "$MODEL" ]; then
  echo "no bench leaf for encoder $ENCODER, vocab $VOCAB: make it with (python/ as the working directory, training venv)"
  echo "  python ../scripts/perf/bench_leaf.py $P/leaf/g1k-off-best.pt <any encoder-same shard> $MODEL g1k-off-bench-e$ENCODER-v$VOCAB"
  echo "  (model $MODELV: the python versions.py must be at model $MODELV; or re-export the model-4 file's metadata, same graph)"
  exit 2
fi
(cd "$ROOTS" && sha256sum -c --quiet SHA256SUMS) || { echo "root set $ROOTS changed (SHA256SUMS)"; exit 2; }

# other java/python processes (the bench's own JVM is not started yet; IntelliJ left out)
others() {
  powershell -NoProfile -Command "@(Get-CimInstance Win32_Process | Where-Object { (\$_.Name -eq 'java.exe' -or \$_.Name -eq 'python.exe') -and \$_.CommandLine -notlike '*jetbrains*' -and \$_.CommandLine -notlike '*IntelliJ*' }).Count" | tr -dc 0-9
}
# perf/running entries whose job is alive (pid=<n> on the first line, LOCK-RULES.md 12-13); stale ones do not count
live_running() {
  local n=0 f p
  for f in "$P"/running/*.txt; do
    [ -e "$f" ] || continue
    p=$(head -1 "$f" | sed -n 's/^pid=//p' | tr -dc 0-9)
    [ -n "$p" ] && tasklist //FI "PID eq $p" 2>/dev/null | grep -q " $p " && n=$((n + 1))
  done
  echo $n
}
# --quiet: a loaded machine roughly doubles every time per simulation, thread CPU too (2026-12-14 chain bench: 76d7288
# 57.8 ms/sim with five other jobs, 29.7 quiet, same digest), so wait for quiet, up to the cap
LOADED=0
if [ -n "$QUIET_H" ]; then
  until_s=$(( $(date +%s) + ${QUIET_H%.*} * 3600 ))
  while :; do
    r=$(live_running); o=$(others)
    [ "$r" = 0 ] && [ "${o:-0}" = 0 ] && break
    if [ $(date +%s) -ge $until_s ]; then
      echo "not quiet after $QUIET_H h ($r live perf/running entries, $o java/python processes): measuring anyway, row marked loaded"
      LOADED=1; break
    fi
    sleep 60
  done
fi

# the machine lock (perf/LOCK-RULES.md): loop on the atomic mkdir (never check, then start); held for the whole run,
# also when the freeze-build hook starts it
until mkdir "$P/lock" 2>/dev/null; do
  [ $WAIT = 1 ] || { echo "locked: $(cat "$P/lock/owner.txt" 2>/dev/null)"; exit 3; }
  sleep 60
done
trap 'rm -rf "$P/lock"' EXIT
# a gen0-blocker run waits with a file in perf/gen0-queue (LOCK-RULES.md); it goes once the lock is held
[ -n "${GEN0_QUEUE:-}" ] && rm -f "$GEN0_QUEUE"
echo "timed: speed-regress $LABEL (${SPEED_REGRESS_BY:-by hand}, $(basename "$B")): searching $ROOTS, started $(date '+%F %T'), expected end $(date -d "+5 min" '+%T')" > "$P/lock/owner.txt"

# other heavy jobs at the start (recorded in the row; the bench does not wait for them)
OTHERS=$(others)
# a row measured beside other jobs is marked loaded (judged on thread CPU only, docs/speed-regress.md "Load")
[ "${OTHERS:-0}" != 0 ] && LOADED=1

CP=$(tr ';' '\n' < $C/cp-template.txt | grep -v '\\.m2\\repository\\magicdosa\\' | paste -sd ';')
CP=${CP//__CLASSES__/$(cygpath -w "$B")}
FORGE_JAR=$(tr ';' '\n' < $C/cp-template.txt | grep -m1 'forge-game-' | tr '\\' '/' | sed 's|^C:|/c|')
FORGE_SHA=$(sha256sum "$FORGE_JAR" 2>/dev/null | cut -c1-10)
mkdir -p "$P/runs"
OUT=$P/runs/$LABEL-$(date '+%Y%m%d-%H%M%S').log
LOGS=$(ls "$ROOTS"/*.pb.gz | while read f; do cygpath -w "$f"; done)
cd /e/workspace/magicdosa/forge/forge-gui
# fixed settings: Gumbel x1, 12 per candidate, no Gumbel noise, no budget randomization, reproducible, the shadow
# plays the recorded answer after each search (follow) so every build searches the same roots
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -Dfile.encoding=UTF-8 \
  -Dmagicdosa.reproducible=true -Dmagicdosa.timing=true -Dmagicdosa.search.debug=true -Dfollow=true \
  -Dmagicdosa.replaySeat=0 -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.gumbelNoise=false \
  "-Dmagicdosa.search.leafModel=$(cygpath -w "$MODEL")" ${SPEED_REGRESS_JVM:-} \
  -cp "$CP" magicdosa.agent.shadow.SearchReplay 12 1 0 $LOGS > "$OUT" 2>&1
CODE=$?
cd - > /dev/null
[ $CODE = 0 ] || { echo "SearchReplay failed ($CODE): $OUT"; tail -20 "$OUT"; exit 2; }
python "$HERE/speed_regress.py" "$OUT" "$P/speed-regress.tsv" --build "$LABEL" --vocab "$VOCAB" --forge "$FORGE_SHA" \
  --others "${OTHERS:-0}" $([ $LOADED = 1 ] && echo --loaded) --roots "$(basename "$ROOTS")" ${BASE:+$([ $BASE = 1 ] && echo --baseline)} \
  --note "$NOTE${SPEED_REGRESS_JVM:+ [jvm: $SPEED_REGRESS_JVM]}" || exit 2
