#!/bin/bash
# Imitation data for the new gen0 (user directive 11-29 item 2): Forge AI vs Forge AI, Izzet mirror, at least 1,000
# games, no pass-weight correction. PREPARED, NOT STARTED: it waits for the patched Forge build and the fixed network
# structure (encoder 6+). Start only with the coordinator's go:
#   [SEED_BASE=8000000] [OUT_DIR=$RUNS/imitation-gen0] [UNIT_XMX=2g] imitation-regen.sh <build hash> [units] [matches per unit]
# What plays: RandomGames with agent spec forge-ai and -Dmagicdosa.agentSeats=both, i.e. both seats are the real
# game's Forge AI answering through our decision layer (the fin4-layer teacher: every request recorded with its
# candidates and Forge AI's answer), so both seats' decisions are recorded (user decision 2026-11-29). Reproducible mode (Forge AI's time limit off), shards off (the converter writes them), full game logs.
# Seeds: fresh range 8,000,000+ (unit i: base 8,000,000 + 1000*i, match m: base + m); never used for training gates.
# Default 5 units x 84 matches = 420 Bo3 matches, about 1,000 games (2.4 games per match in fin4-layer).
# Parallel: one runner JVM per unit (process parallel, 2026-11-11 decision). Once the patched Forge (thread-safe
# ability IDs) is the pinned commit, set PARALLEL=threads to run the units as threads of one JVM instead (needs a
# runner entry point that runs RandomGames units on threads; not written yet, see docs/league.md "Imitation data").
# Then ImitationShards converts the logs to Arrow shards tagged source=imitation:forge-ai: one shard per game holding
# both seats' rows, each row with its seat and that seat's game result (ShardWriter: result = winner == row seat).
# --boundary (shard schema 12): also writes the turn-boundary rows that boundary-lambda value training needs.
# Audit S4 (the shadow Forge AI's chosen action was not a candidate, the layer answered pass): once the log marks those
# records, the converter sets the shard column not_teacher_choice and magicdosa.imitation drops them from the policy
# target (value target kept). Until the marker exists nothing is dropped. Out: $RUNS/imitation-gen0/{logs/u<i>, shards}.
set -u
C=/e/magicdosa-runs/chain
RUNS=/e/magicdosa-runs
DECKS=${DECKS:-E:/workspace/magicdosa/decks}
FORGE_GUI=E:/workspace/magicdosa/forge/forge-gui
JAVA=/e/jdk/jdk17/bin/java
B=${1:?usage: imitation-regen.sh <build hash> [units] [matches per unit]}
UNITS=${2:-5}
MATCHES=${3:-84}
[ "$MATCHES" -lt 1000 ] || { echo "at most 999 matches per unit (unit seed blocks are 1000 apart)"; exit 2; }
SEED=${SEED_BASE:-8000000}   # unit i: SEED + 1000*i; keep runs inside 8,000,000-8,999,999 and apart (the ledger checks)
PARALLEL=${PARALLEL:-processes}
BUILD=$C/builds/$B
[ -d $BUILD ] || { echo "no build $BUILD"; exit 2; }
[ "$PARALLEL" = processes ] || { echo "PARALLEL=$PARALLEL: thread mode needs the patched Forge and a runner entry point"; exit 2; }
CP=$(cat $C/cp-template.txt); CP=${CP//__CLASSES__/$(cygpath -w $BUILD)}
OUT=${OUT_DIR:-$RUNS/imitation-gen0}
mkdir -p $OUT/logs
log() { echo "$(date '+%F %T') $*" >> $C/diag.log; }
[ -f $OUT/seeds.txt ] || echo "seeds $SEED-$((SEED+1000*(UNITS-1)+MATCHES-1)) (unit i: $SEED+1000*i, matches 0-$((MATCHES-1))); Forge AI (decision layer) in both seats, IzzetProwess mirror, reproducible; build $B" > $OUT/seeds.txt
log "imitation-regen: $UNITS units x $MATCHES matches on build $B"
for i in $(seq 0 $((UNITS-1))); do
  u=$OUT/logs/u$i
  [ -f $u/summary.txt ] && continue
  [ -d $u ] && mv $u $u.crashed.$(date +%s)
  mkdir -p $u
  ( cd $FORGE_GUI && $JAVA -Xmx${UNIT_XMX:-2g} -XX:ParallelGCThreads=2 -Dfile.encoding=UTF-8 -Dmagicdosa.reproducible=true \
      -Dmagicdosa.agentSeats=both -Dmagicdosa.noShards=true -Dmagicdosa.seedLedger=${SEED_LEDGER:-E:/magicdosa-runs/seed-ledger.tsv} -Dmagicdosa.seedBase=$((SEED+1000*i)) -cp "$CP" magicdosa.runner.forge.harness.RandomGames \
      $DECKS IzzetProwess.dck IzzetProwess.dck $MATCHES "$(cygpath -w $u)" forge-ai im$i- > $u.log 2>&1 ) &
done
wait
# RandomGames saves its summary under <repo>/runs/<date>-RandomGames-<matches>/ (the same file for every unit), so a
# unit counts as finished when its stdout has the RESULT line; that unit's summary is kept as $u/summary.txt.
for i in $(seq 0 $((UNITS-1))); do
  u=$OUT/logs/u$i
  [ -f $u/summary.txt ] || ! grep -q '^RESULT ' $u.log 2>/dev/null || sed -n '/ matches=[0-9]* games=/,/^RESULT /p' $u.log > $u/summary.txt
done
ok=$(ls $OUT/logs/u*/summary.txt 2>/dev/null | wc -l)
[ "$ok" -eq "$UNITS" ] || { log "imitation-regen: only $ok of $UNITS units finished; rerun to resume"; exit 1; }
( cd $FORGE_GUI && $JAVA -Xmx4g --add-opens=java.base/java.nio=ALL-UNNAMED -Dfile.encoding=UTF-8 -cp "$CP" magicdosa.agent.tools.ImitationShards \
    "$(cygpath -w $OUT/logs)" "$(cygpath -w $OUT/shards)" 4 --boundary > $OUT/convert.log 2>&1 )
log "imitation-regen: done, $(tail -1 $OUT/convert.log)"
