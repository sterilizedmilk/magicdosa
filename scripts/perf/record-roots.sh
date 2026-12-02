#!/bin/bash
# Records a new root set for the speed regression bench (docs/speed-regress.md, "A new root set"): two Izzet mirror
# matches in reproducible mode with the gen0 self-play search settings and the bench leaf, on one build; the first game
# of each match becomes a root log. Takes the machine lock (perf/LOCK-RULES.md) as a heavy non-timed job.
#
# usage: record-roots.sh <classes root> <root set name, e.g. roots-v2> <seed base (fresh, ledger-checked)>
# GEN0_QUEUE=<perf/gen0-queue file>: removed once the lock is held (a gen0-blocker run)
set -u
[ $# -eq 3 ] || { sed -n 2,7p "$0"; exit 2; }
B=$1; NAME=$2; SEED=$3
P=${PERF_DIR:-/e/magicdosa-runs/perf}
C=/e/magicdosa-runs/chain
LEDGER=/e/magicdosa-runs/seed-ledger.tsv
OUT=$P/$NAME
[ -e "$OUT" ] && { echo "$OUT exists"; exit 2; }
awk -F'\t' -v s="$SEED" '$1 <= s + 99 && $2 >= s { found = 1 } END { exit !found }' "$LEDGER" \
  && { echo "seeds $SEED.. are in the ledger already"; exit 2; }
VOCAB=$(grep -m1 '^#version' "$B/agent-core/target/classes/magicdosa/agent/encoder/vocab.tsv" 2>/dev/null | awk '{print $2}')
ENCODER=$(/e/jdk/jdk17/bin/javap -constants -cp "$B/agent-core/target/classes" magicdosa.agent.AgentCore 2>/dev/null | grep -o 'ENCODER_VERSION = [0-9]*' | grep -o '[0-9]*$')
[ -n "$ENCODER" ] || { echo "no ENCODER_VERSION in $B/agent-core/target/classes"; exit 2; }
# the bench leaf per encoder and vocabulary version (docs/speed-regress.md), all the same weights
MODEL=$P/leaf/g1k-off-e$ENCODER-v$VOCAB.onnx
[ -f "$MODEL" ] || { echo "no bench leaf $MODEL (docs/speed-regress.md, \"A new vocabulary or encoder version\")"; exit 2; }

until mkdir "$P/lock" 2>/dev/null; do sleep 20; done
trap 'rm -rf "$P/lock"' EXIT
# a gen0-blocker run waits with a file in perf/gen0-queue (LOCK-RULES.md); it goes once the lock is held
[ -n "${GEN0_QUEUE:-}" ] && rm -f "$GEN0_QUEUE"
echo "non-timed: record-roots $NAME ($(basename "$B"), seeds $SEED), started $(date '+%F %T'), expected end $(date -d "+15 min" '+%T')" > "$P/lock/owner.txt"

CP=$(tr ';' '\n' < $C/cp-template.txt | grep -v '\\.m2\\repository\\magicdosa\\' | paste -sd ';')
CP=${CP//__CLASSES__/$(cygpath -w "$B")}
mkdir -p "$OUT/run"
W=$(cygpath -w "$OUT/run")
cd /e/workspace/magicdosa/forge/forge-gui
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -Dfile.encoding=UTF-8 \
  -Dmagicdosa.agentXmx=2g -Dmagicdosa.reproducible=true \
  -Dmagicdosa.seedLedger=$(cygpath -w "$LEDGER") -Dmagicdosa.seedBase=$SEED \
  -Dmagicdosa.agentBudgetPerCandidate=12 -Dmagicdosa.agentBudgetMultiplierA=1 -Dmagicdosa.agentBudgetMultiplierB=1 \
  -Dmagicdosa.agentPolicyA=search -Dmagicdosa.sideA.magicdosa.search.algorithm=gumbel "-Dmagicdosa.sideA.magicdosa.search.leafModel=$(cygpath -w "$MODEL")" \
  -Dmagicdosa.agentPolicyB=search -Dmagicdosa.sideB.magicdosa.search.algorithm=gumbel "-Dmagicdosa.sideB.magicdosa.search.leafModel=$(cygpath -w "$MODEL")" \
  -Dmagicdosa.search.gumbelNoise=true -Dmagicdosa.search.fullBudgetP=0.25 -Dmagicdosa.search.reducedBudgetFraction=0.25 \
  -Dmagicdosa.h2hThreads=2 -cp "$CP" magicdosa.runner.forge.harness.HeadToHead \
  E:/workspace/magicdosa/decks IzzetProwess.dck IzzetProwess.dck 2 "$W" rv- > "$OUT/run/run.log" 2>&1
CODE=$?
cd - > /dev/null
[ $CODE = 0 ] || { echo "HeadToHead failed ($CODE): $OUT/run/run.log"; tail -20 "$OUT/run/run.log"; exit 2; }
n=0
for f in $(find "$OUT/run" -name 'rv-*-g1.pb.gz' | sort); do cp "$f" "$OUT/"; n=$((n + 1)); done
[ $n = 2 ] || { echo "expected 2 first-game logs, found $n"; exit 2; }
(cd "$OUT" && sha256sum *.pb.gz > SHA256SUMS)
echo "$(date '+%F %T') $NAME recorded on $(basename "$B"), vocab $VOCAB leaf, seeds $SEED.., reproducible" > "$OUT/README.txt"
grep -E "RESULT|fallback|reject" "$OUT/run/run.log" | tail -5
ls "$OUT"
