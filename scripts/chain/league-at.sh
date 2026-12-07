#!/bin/bash
# League runs of one generation (phase 4 anti-degeneration, docs/league.md): the promotion match against the champion
# and the fixed benchmark cells, each played with sprt_gate_run from `python -m magicdosa.league plan`, then the
# benchmark summary, the alarms and the promotion decision. Starts game runs: only with the coordinator's go.
# The promotion run stops by SPRT (H0 45% / H1 55%, alpha = beta = 0.05, cap 800 games with the cap rule "match score
# >= 50%"): its kind is <league root>/promotion-sprt.json, written by `plan` from league.json. Failed matches are
# retried once and then excluded as in every sprt_gate_run. Benchmark cells are fixed length: 30 Bo3 matches (light), 100
# games (about 40 matches) every 3rd generation (full; <league root>/bench-<light|full>.json, league.json benchmark.*). A light cell whose alarm
# fired is re-checked alone with 100 games on fresh seeds (only=recheck, run ...-recheck) before the alarm holds the
# promotion. The cycle check (every 3rd generation, against the nets 2 and 3 generations back) is kind bench. The phase-4 gates are not played here:
# `league gate-plan` lists them once the policy health check passed, with the runner support they still need.
#   league-at.sh <league root> <generation> <build hash> [only: promote|bench|recheck|cycle]
# Build: chain/builds/<hash> (a frozen build, freeze-build.sh). Cancel: chain/GATE-STOP or <league root>/STOP (running
# chunks finish). Environment: NO_DECIDE=1 plays the runs only (the generation loop, magicdosa.loop, runs the summaries,
# alarms and the decision itself); LEAGUE_THREADS=N plays each chunk's N matches on N threads of one runner JVM
# (-Dmagicdosa.h2hThreads=N, needs the Forge 2.0.17 branch) instead of one JVM per chunk of 2 (SPRT_WORKERS processes).
# Scripts: sprt-gate.sh and its helpers come from this script's own folder (SPRT_SCRIPTS), so a frozen copy of scripts/chain
# (loop.chain_scripts) runs with its own versions; builds, cp-template.txt, diag.log and GATE-STOP stay in C.
# LEAGUE_AGENT_XMX=<size> sets each agent-core's heap in threads mode (default 2g from sprt-gate.sh; 12 games per
# agent-core need about 4g, metrics/search-copy-perf-1201.md).
# Runs go to $RUNS/league-runs/league-<generation>-<promote|bench-<opponent>-<mode>>/.
C=/e/magicdosa-runs/chain
SPRT_SCRIPTS=$(cd "$(dirname "$0")" && pwd)
RUNS=/e/magicdosa-runs
DECKS=${DECKS:-E:/workspace/magicdosa/decks}
FORGE_GUI=E:/workspace/magicdosa/forge/forge-gui
JAVA=/e/jdk/jdk17/bin/java
ROOT=$1 GEN=$2 B=$3 ONLY=${4:-}
[ -n "$B" ] || { echo "usage: league-at.sh <league root> <generation> <build hash> [promote|bench]"; exit 2; }
BUILD=$C/builds/$B
[ -d $BUILD ] || { echo "no build $BUILD"; exit 2; }
CP=$(cat $C/cp-template.txt); CP=${CP//__CLASSES__/$(cygpath -w $BUILD)}
G3=$ROOT/generations/$GEN/model.onnx  # seeds.txt records it; the models each side uses are in the run props
log() { echo "$(date '+%F %T') $*" >> $C/diag.log; }
stop() { [ -f $C/GATE-STOP ] || [ -f "$(cygpath -u "$ROOT")/STOP" ]; }
. $SPRT_SCRIPTS/sprt-gate.sh
THREAD_PROPS=""
if [ -n "${LEAGUE_THREADS:-}" ]; then
  SPRT_WORKERS=1 SPRT_CHUNK=$LEAGUE_THREADS THREAD_PROPS="-Dmagicdosa.h2hThreads=$LEAGUE_THREADS"
  [ -n "${LEAGUE_AGENT_XMX:-}" ] && THREAD_PROPS="$THREAD_PROPS -Dmagicdosa.agentXmx=$LEAGUE_AGENT_XMX"
fi
OUT=$RUNS/league-runs
mkdir -p $OUT
log "league-at: $GEN on build $B (${ONLY:-all runs})"
python -m magicdosa.league plan "$ROOT" $GEN --runs "$(cygpath -w $OUT)" | tr -d '\r' > $OUT/$GEN-plan.tsv || exit 1
while IFS="$(printf '\t')" read -r dir seed kind prefix label notes props; do
  d=$(cygpath -u "$dir")
  case "$ONLY:$(basename $d)" in
    :*|promote:*-promote|recheck:*-recheck|cycle:*-cycle-*) ;;
    bench:*-recheck) continue ;;
    bench:*-bench-*) ;;
    *) continue ;;
  esac
  [ -f $d/GATE-DONE ] && continue
  stop && { log "league-at: stopped before $(basename $d)"; exit 0; }
  # shellcheck disable=SC2086
  sprt_gate_run $d $seed $kind $prefix $label "$notes" $props $THREAD_PROPS || { log "league-at: $(basename $d) stopped"; exit 0; }
done < $OUT/$GEN-plan.tsv
[ -n "${NO_DECIDE:-}" ] && exit 0
[ "$ONLY" = promote ] || python -m magicdosa.league bench-summary "$ROOT" $GEN --runs "$(cygpath -w $OUT)" \
  --metrics "$(cygpath -w $RUNS/metrics)" > /dev/null
[ "$ONLY" = promote ] || python -m magicdosa.league cycle-summary "$ROOT" $GEN --runs "$(cygpath -w $OUT)" > /dev/null
python -m magicdosa.league alarms "$ROOT" $GEN >> $C/diag.log 2>&1
if [ "$ONLY" != promote ] && grep -q '"cell"' "$(cygpath -u "$ROOT")/generations/$GEN/alarms.json" 2>/dev/null; then
  # light cells with alarms: their full-length rechecks (now in the plan), then the summary and the alarms again
  NO_DECIDE=1 bash "$0" "$ROOT" $GEN $B recheck || exit 0
  python -m magicdosa.league bench-summary "$ROOT" $GEN --runs "$(cygpath -w $OUT)" \
    --metrics "$(cygpath -w $RUNS/metrics)" > /dev/null
  python -m magicdosa.league alarms "$ROOT" $GEN >> $C/diag.log 2>&1
fi
[ "$ONLY" = bench ] || log "league-at: $GEN $(python -m magicdosa.league promote "$ROOT" $GEN --runs "$(cygpath -w $OUT)" | head -1)"
