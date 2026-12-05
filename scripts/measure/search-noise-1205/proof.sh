#!/bin/bash
# Proof runs for e73f90e (root qFloor 0.05 default), in order, each under the machine lock (gen0-queue handshake):
# 1. speed bench roots-v3 on main 02f97cf and on e73f90e (timed; uniform prior, so the floor is inert: same digest)
# 2. search determinism: SearchReplay roots-v3 with config B (policy prior + mix 0.2, turn playout, C6-e11 leaf,
#    reproducible): e73f90e twice (must be identical), e73f90e with qFloor=0 and main 02f97cf (must be identical)
# 3. the SPRT (sprt/driver.sh)
set -u
S=/e/magicdosa-runs/metrics/search-noise-1205
P=/e/magicdosa-runs/perf
NEW=$S/build-e73f90e
OLD=/e/magicdosa-runs/chain/builds/02f97cf
Q=$P/gen0-queue/search-measure.txt
REPO=/e/workspace/magicdosa/.claude/worktrees/search-measure-78be2f
log() { echo "$(date '+%F %T') $*" | tee -a $S/proof/proof.log; }

# 1. speed bench (speed-regress.sh takes the lock itself and removes the queue file once it holds it)
for b in "$OLD 02f97cf" "$NEW e73f90e"; do
  set -- $b
  echo "search-measure: speed bench $2 (search-noise-1205 proof)" > $Q
  GEN0_QUEUE=$Q SPEED_REGRESS_BY=search-measure bash $REPO/scripts/perf/speed-regress.sh --wait --note "search-noise proof" $1 $2 \
    >> $S/proof/bench.txt 2>&1
  log "bench $2 exit $?"
done

# 2. search determinism
echo "search-measure: search determinism replays (search-noise-1205 proof)" > $Q
until mkdir $P/lock 2>/dev/null; do sleep 30; done
rm -f $Q
echo "search-measure: non-timed search determinism replays (4 x roots-v3), started $(date '+%m-%d %H:%M'), about 20 min" > $P/lock/owner.txt
LEAF=$(cygpath -w /e/magicdosa-runs/f4-value/e11/C6-e11.onnx)
LOGS=$(ls $P/roots-v3/*.pb.gz | while read f; do cygpath -w "$f"; done)
rep() {  # rep <build> <label> [-D...]
  local b=$1 label=$2; shift 2
  local cp=$(sed "s#__CLASSES__#$(cygpath -m $b)#g" /e/magicdosa-runs/chain/cp-template.txt | tr ';' '\n' | grep -vF '.m2\repository\magicdosa\' | paste -sd ';')
  ( cd /e/workspace/magicdosa/forge/forge-gui && /e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -Dfile.encoding=UTF-8 \
      -Dmagicdosa.reproducible=true -Dmagicdosa.search.debug=true -Dfollow=true -Dmagicdosa.replaySeat=0 \
      -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.gumbelNoise=false -Dmagicdosa.search.prior=policy \
      -Dmagicdosa.search.priorMix=0.2 -Dmagicdosa.search.turnPlayout=policy "-Dmagicdosa.search.leafModel=$LEAF" "$@" \
      -cp "$cp" magicdosa.agent.shadow.SearchReplay 12 1 0 $LOGS ) > $S/proof/det-$label.log 2>&1
  log "replay $label exit $?"
}
digest() { grep "search debug: decision" $1 | sed -E 's/ ms=[0-9]+ cpu=[0-9]+ pcpu=[0-9]+//' ; }
rep $NEW new-1
rep $NEW new-2
rep $NEW new-q0 -Dmagicdosa.search.qFloor=0
rep $OLD main
rm -rf $P/lock
for pair in "new-1 new-2" "new-q0 main" "new-1 main"; do
  set -- $pair
  n=$(diff <(digest $S/proof/det-$1.log) <(digest $S/proof/det-$2.log) | grep -c '^<')
  log "determinism $1 vs $2: searches $(digest $S/proof/det-$1.log | wc -l), different $n"
done

# 3. SPRT
bash $S/sprt/driver.sh $NEW
log "proof done"
