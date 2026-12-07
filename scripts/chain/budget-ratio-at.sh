#!/bin/bash
# Budget-randomization ratio measurement of one deck (user decision 2026-12-07, docs/league.md "Budget randomization
# per deck"): run once per deck before its p / f are chosen, to choose its p / f. Search vs search in the deck's mirror with
# one model (the champion, or MODEL=<generation>), side A on the full budget, side B randomized at each candidate of
# league.json budget_random.ratio.candidates, plus a full-vs-full run for the games-per-core-hour baseline. Each run is
# fixed length (budget_random.ratio.matches Bo3 matches, paired seeds, fresh league seed blocks recorded in the seed
# ledger, no shards). Its own run kind: never part of promotion, the benchmark or training.
# Starts game runs: only with the coordinator's go, holding the perf lock rules (perf/LOCK-RULES.md) since games per
# core-hour is the measure.
#   budget-ratio-at.sh <league root> <deck file> <build hash>
# Then: python -m magicdosa.league ratio-summary <league root> <deck file> --runs <runs dir> (also printed at the end),
# and set league.json budget_random.settings.<deck> = {"full_budget_p": p, "reduced_budget_fraction": f} by hand.
# Build: chain/builds/<hash> (freeze-build.sh). Cancel: chain/GATE-STOP or <league root>/STOP. LEAGUE_THREADS=N as in
# league-at.sh. Runs go to $RUNS/league-runs/league-ratio-<model>-<deck>-<full|p<p>-f<f>>/.
C=/e/magicdosa-runs/chain
RUNS=/e/magicdosa-runs
DECKS=${DECKS:-E:/workspace/magicdosa/decks}
FORGE_GUI=E:/workspace/magicdosa/forge/forge-gui
JAVA=/e/jdk/jdk17/bin/java
ROOT=$1 DECK=$2 B=$3
[ -n "$B" ] || { echo "usage: budget-ratio-at.sh <league root> <deck file> <build hash>"; exit 2; }
BUILD=$C/builds/$B
[ -d $BUILD ] || { echo "no build $BUILD"; exit 2; }
CP=$(cat $C/cp-template.txt); CP=${CP//__CLASSES__/$(cygpath -w $BUILD)}
log() { echo "$(date '+%F %T') $*" >> $C/diag.log; }
stop() { [ -f $C/GATE-STOP ] || [ -f "$(cygpath -u "$ROOT")/STOP" ]; }
. $C/sprt-gate.sh
THREAD_PROPS=""
if [ -n "${LEAGUE_THREADS:-}" ]; then
  SPRT_WORKERS=1 SPRT_CHUNK=$LEAGUE_THREADS THREAD_PROPS="-Dmagicdosa.h2hThreads=$LEAGUE_THREADS"
fi
MODEL_ARG=""
[ -n "${MODEL:-}" ] && MODEL_ARG="--model $MODEL"
OUT=$RUNS/league-runs
mkdir -p $OUT
log "budget-ratio-at: $DECK on build $B"
# shellcheck disable=SC2086
python -m magicdosa.league ratio-plan "$ROOT" "$DECK" $MODEL_ARG --runs "$(cygpath -w $OUT)" | tr -d '\r' \
  > $OUT/ratio-${DECK%.dck}-plan.tsv || exit 1
while IFS="$(printf '\t')" read -r dir seed kind prefix label notes props; do
  d=$(cygpath -u "$dir")
  [ -f $d/GATE-DONE ] && continue
  stop && { log "budget-ratio-at: stopped before $(basename $d)"; exit 0; }
  # shellcheck disable=SC2086
  sprt_gate_run $d $seed $kind $prefix $label "$notes" $props $THREAD_PROPS || { log "budget-ratio-at: $(basename $d) stopped"; exit 0; }
done < $OUT/ratio-${DECK%.dck}-plan.tsv
# shellcheck disable=SC2086
python -m magicdosa.league ratio-summary "$ROOT" "$DECK" $MODEL_ARG --runs "$(cygpath -w $OUT)" | tee -a $C/diag.log
