#!/bin/bash
# Search-noise fix SPRT (coordinator relay of the user's "고쳐", 2026-12-05): new root normalizer floor (side B, the
# build's default qFloor) vs old plain stretch (side A, -Dmagicdosa.search.qFloor=0). Both: Gumbel 1x, config B (policy
# prior + 0.2 uniform mix, turn playout policy, noise off), leaf C6-e11, Izzet mirror, seats alternating.
# SPRT win55 per Bo3 match (H0 .50 / H1 .60, alpha = beta = .05, cap 800 matches). Seeds 3,560,000-3,560,799, prefix qf-.
# Lock: gen0-queue handshake (perf/LOCK-RULES.md): a queue file while waiting, removed once the lock is held.
# usage: driver.sh <frozen build dir>
set -u
BUILD=$1
D=/e/magicdosa-runs/metrics/search-noise-1205/sprt
LEAF='E:\magicdosa-runs\f4-value\e11\C6-e11.onnx'
CP=$(sed "s#__CLASSES__#$(cygpath -m $BUILD)#g" /e/magicdosa-runs/chain/cp-template.txt | tr ';' '\n' | grep -vF '.m2\repository\magicdosa\' | paste -sd ';')
JAVA=/e/jdk/jdk17/bin/java
FG=/e/workspace/magicdosa/forge/forge-gui
DECKS=E:/workspace/magicdosa/decks
Q=/e/magicdosa-runs/perf/gen0-queue/search-measure.txt
BOTH=(-Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.priorMix=0.2
      -Dmagicdosa.search.turnPlayout=policy "-Dmagicdosa.search.leafModel=$LEAF")
SIDE() { for p in "${BOTH[@]}"; do echo "-Dmagicdosa.side$1.${p#-D}"; done; }
mapfile -t SA < <(SIDE A)
mapfile -t SB < <(SIDE B)
log() { echo "$(date '+%F %T') $*" | tee -a $D/driver.log; }
mkdir -p $D/run
echo "search-measure: SPRT qFloor new vs old (search-noise-1205), waiting for the lock" > $Q
until mkdir /e/magicdosa-runs/perf/lock 2>/dev/null; do sleep 30; done
rm -f $Q
echo "search-measure: non-timed SPRT qFloor new vs old (search-noise-1205), build $(basename $BUILD); started $(date '+%m-%d %H:%M'); up to 800 matches, released at the verdict" > /e/magicdosa-runs/perf/lock/owner.txt
trap 'rm -rf /e/magicdosa-runs/perf/lock' EXIT
log "start (lock taken), build $BUILD"
for first in $(seq 0 48 799); do
  n=$(( first + 48 > 800 ? 800 - first : 48 ))
  d=$D/run/c$first
  if [ -f $d/summary.txt ]; then continue; fi
  [ -d $d ] && mv $d $d.crashed.$(date +%s)
  log "chunk c$first ($n matches)"
  ( cd $FG && $JAVA -Xmx1g -XX:ParallelGCThreads=2 -Dfile.encoding=UTF-8 \
      "-Dmagicdosa.agentJvmArgs=-XX:+UseParallelGC -XX:ParallelGCThreads=4 -Xmn1280m" -Dmagicdosa.agentXmx=2g \
      -Dmagicdosa.timing=true -Dmagicdosa.seedLedger=E:/magicdosa-runs/seed-ledger.tsv \
      -Dmagicdosa.seedBase=3560000 -Dmagicdosa.firstMatch=$first -Dmagicdosa.h2hThreads=8 \
      -Dmagicdosa.agentBudgetPerCandidate=12 -Dmagicdosa.agentBudgetMultiplierA=1 -Dmagicdosa.agentBudgetMultiplierB=1 \
      -Dmagicdosa.search.gumbelNoise=false \
      -Dmagicdosa.agentPolicyA=search "${SA[@]}" -Dmagicdosa.sideA.magicdosa.search.qFloor=0 \
      -Dmagicdosa.agentPolicyB=search "${SB[@]}" \
      -cp "$CP" magicdosa.runner.forge.harness.HeadToHead $DECKS IzzetProwess.dck IzzetProwess.dck $n "$(cygpath -w $d)" qf- ) \
      > $d.log 2>&1
  log "chunk c$first exit $? ; $(python /e/magicdosa-runs/chain/sprt_status.py $D/run win55 --write | head -1)"
  python /e/magicdosa-runs/chain/sprt_status.py $D/run win55 >/dev/null && break
done
log "games done: $(head -2 $D/run/sprt.txt | tr '\n' ' ')"
rm -rf /e/magicdosa-runs/perf/lock
trap - EXIT
log "lock released"
touch $D/DONE
