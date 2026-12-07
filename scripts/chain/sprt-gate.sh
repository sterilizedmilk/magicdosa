#!/bin/bash
# SPRT gate runs (user decision 2026-11-29). Source this from a gate script that sets C, RUNS, DECKS, FORGE_GUI, JAVA,
# CP (classpath), B (build hash, required), G3 (leaf model path, optional; seeds.txt records both) and defines log()
# and stop(), then call
#   sprt_gate_run <dir> <seed base> <gate kind> <match prefix ending in -> <side-B label> <notes> [-D props...]
# Matches come from one shared queue in chunks of SPRT_CHUNK (default 2) matches, at most SPRT_WORKERS (default 5) chunks
# at a time, one HeadToHead runner JVM per chunk (its agent-core JVMs beside it; one game per JVM, as before). Match j
# always has seed <seed base>+j, seat by j (A in seat 0 when j is even) and ID <prefix>j, whichever chunk and worker play
# it, so seeds are fixed and recorded (seeds.txt) and a run resumes or reproduces match by match. A chunk plays matches
# first..first+n-1 in <dir>/c<first>/ (log c<first>.log). After every finished chunk, sprt_status.py reads the matches
# in index order up to the first unfinished one and stops the run when a bound is crossed or the game cap is reached:
# running chunks are killed (their unfinished folders move to <dir>.unfinished/) and no new chunk starts. The gate kind
# (p0, p1, alpha, beta, cap, counting unit, draws) is set in python/magicdosa/sprt.py GATE_KINDS.
# Resumable: finished chunks (summary.txt) are kept; a chunk without one is moved to c<first>.crashed.<n> and played
# again (3 tries). GATE-STOP / DIAG-STOP (stop()): no new chunks, running ones finish, the run returns 1.
# Outputs: <dir>/sprt.txt (verdict), gate-summary.txt (verdict + eval summary + search stats of all finished chunks),
# metrics/<run>.md, log-samples/<run>/, <dir>/GATE-DONE.
# Heap (2026-11-29, gate1-gumbel-4x-vs-1x): each agent-core gets 2g by default (-Dmagicdosa.agentXmx); a later -D in the
# props wins, and -Dmagicdosa.sideA./sideB.magicdosa.agentXmx=<size> sets one side. A Gumbel 1x agent-core peaked at about
# 2.0 GB, a 4x one at 2.9-3.4 GB (2g ran out of memory once), so give 4x sides -Dmagicdosa.sideB.magicdosa.agentXmx=3500m.
# A chunk commits about 1g (runner) + both agent-core heaps; check the PC's commit limit (RAM 32 GB + pagefile 16 GB)
# against SPRT_WORKERS x that sum before a run, and run 4x gates on fewer workers (e.g. SPRT_WORKERS=3).
# Failed matches (a match the runner gave up on, e.g. an agent-core crash, inside a chunk that still finished): the match
# is played again alone in r<match>.<try>/ with the same seed, its partial logs and shards moved to
# <dir>.unfinished/failed-<match>/ first; if the chunk log shows an OutOfMemoryError, both agent-cores of the retry get
# SPRT_RETRY_XMX (default 4g). If the retry also ends without a result (or 3 retry JVMs crash), the match goes to
# <dir>/excluded.txt with the cause, the SPRT prefix skips it, and sprt.txt and the eval summary's A3 line count it.
# Helper scripts (sprt_status.py, eval_summary.py, gate_stats.py, samples.py) come from SPRT_SCRIPTS, the folder the sourcing
# script sets for its own copy of the chain scripts (league-at.sh: its own folder); C by default.
SPRT_SCRIPTS=${SPRT_SCRIPTS:-$C}
SPRT_WORKERS=${SPRT_WORKERS:-5}
SPRT_CHUNK=${SPRT_CHUNK:-2}
SPRT_RETRY_XMX=${SPRT_RETRY_XMX:-4g}

sprt_py() { python "$(cygpath -w $SPRT_SCRIPTS/sprt_status.py)" "$@"; }

# $1 chunk dir, $2 seed base, $3 first match, $4 matches, $5 prefix; rest: -D props
sprt_chunk() {
  local out=$1 seed=$2 first=$3 n=$4 prefix=$5 rc deck=IzzetProwess.dck a; shift 5
  # -Dmagicdosa.mirrorDeck=<deck file> (league deck cells, budget ratio runs): both seats play that deck
  for a in "$@"; do case $a in -Dmagicdosa.mirrorDeck=*) deck=${a#-Dmagicdosa.mirrorDeck=} ;; esac; done
  mkdir -p $out
  echo "$first $n" > $out.range
  ( cd $FORGE_GUI && exec $JAVA -Xmx1g -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -Dfile.encoding=UTF-8 -Dmagicdosa.reproducible=true \
      "-Dmagicdosa.agentJvmArgs=-XX:ParallelGCThreads=2 -XX:ConcGCThreads=1" -Dmagicdosa.agentXmx=2g -Dmagicdosa.timing=true \
      -Dmagicdosa.seedLedger=${SEED_LEDGER:-E:/magicdosa-runs/seed-ledger.tsv} -Dmagicdosa.seedBase=$seed -Dmagicdosa.firstMatch=$first "$@" \
      -cp "$CP" magicdosa.runner.forge.harness.HeadToHead $DECKS $deck $deck $n "$(cygpath -w $out)" $prefix \
      > $out.log 2>&1 )
  rc=$?
  echo "$(basename $out) exit $rc $(date '+%T')" >> $(dirname $out)/done.txt
}

# Kills a running chunk's process tree: the process whose command line holds the chunk folder (the runner JVM, by the
# log-dir argument followed by a space) and, through taskkill /T, its agent-core JVMs.
sprt_kill() {
  local w
  w=$(cygpath -w $1)
  powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { \$_.ProcessId -ne \$PID -and \$_.CommandLine -like '*$w *' } | ForEach-Object { taskkill /F /T /PID \$_.ProcessId }" > /dev/null 2>&1
}

# Chunk folder (c<first>) that played match $2 of run $1, from the .range files.
sprt_chunk_of() {
  local r f c
  for r in $1/c*.range; do
    [ -f "$r" ] || continue
    read -r f c < $r
    [ $2 -ge $f ] && [ $2 -lt $((f+c)) ] && { echo ${r%.range}; return; }
  done
}

# Next step for failed match $3 of run $1 (prefix $2), echoed: "retry <dir> [extra props]" or "exclude <reason>".
sprt_failed() {
  local dir=$1 prefix=$2 j=$3 ch cause="" n tries=0 done_tries=0 d f
  ch=$(sprt_chunk_of $dir $j)
  [ -n "$ch" ] && grep -q "OutOfMemoryError" $ch.log 2>/dev/null && cause=OOM
  for d in $dir/r$j.*; do
    [ -d $d ] || continue
    tries=$((tries+1))
    [ -f $d/summary.txt ] && done_tries=$((done_tries+1))
    grep -q "OutOfMemoryError" $d.log 2>/dev/null && cause=OOM
  done
  if [ $done_tries -ge 1 ] || [ $tries -ge 3 ]; then
    echo "exclude failed twice (${cause:-cause unknown}; $(basename "$ch"), retries $tries)"; return
  fi
  if [ $tries -eq 0 ] && [ -n "$ch" ]; then  # move the failed attempt's partial logs and shards aside
    mkdir -p $dir.unfinished/failed-$j
    for f in $ch/$prefix$j-g* $ch/shards-*/$prefix$j-g*; do
      [ -e "$f" ] && mv "$f" $dir.unfinished/failed-$j/$(basename $(dirname "$f"))-$(basename "$f")
    done
  fi
  n=$((tries+1))
  if [ "$cause" = OOM ]; then
    echo "retry $dir/r$j.$n -Dmagicdosa.sideA.magicdosa.agentXmx=$SPRT_RETRY_XMX -Dmagicdosa.sideB.magicdosa.agentXmx=$SPRT_RETRY_XMX"
  else
    echo "retry $dir/r$j.$n"
  fi
}

sprt_gate_run() {
  local dir=$1 seed=$2 kind=$3 prefix=$4 label=$5 notes=$6 name max first n rc verdict k j act rout
  shift 6
  name=$(basename $dir)
  case $prefix in *-) ;; *) log "$name: refused, match prefix '$prefix' must end in -"; return 1 ;; esac
  # seeds.txt records the build and the leaf model (12-07: a gate script that set neither wrote "leaf  ; build ")
  [ -n "${B:-}" ] || { log "$name: refused, B (build hash) is not set"; return 1; }
  local leaf="not set (the models each side uses are in the run props)"
  if [ -n "${G3:-}" ]; then
    [ -f "$(cygpath -u "$G3")" ] || { log "$name: refused, G3 (leaf model) '$G3' is not a file"; return 1; }
    leaf="$G3 $(sha256sum "$(cygpath -u "$G3")" | cut -c1-16)"
  fi
  max=$(sprt_py --max-matches $kind | tr -d '\r') || { log "$name: unknown gate kind $kind"; return 1; }
  mkdir -p $dir
  [ -f $dir/seeds.txt ] || echo "seeds $seed-$((seed+max-1)) (match j: seed $seed+j, ID $prefix""j, A in seat 0 when j is even); SPRT gate kind $kind, chunks of $SPRT_CHUNK matches, $SPRT_WORKERS workers; $notes; leaf $leaf; build $B" > $dir/seeds.txt
  declare -A pid tries rdir
  local next=0 decided=0 stopped=0
  log "$name: SPRT gate $kind, matches 0-$((max-1)) in chunks of $SPRT_CHUNK, $SPRT_WORKERS workers"
  while :; do
    # reap finished chunks
    for first in "${!pid[@]}"; do
      kill -0 ${pid[$first]} 2>/dev/null && continue
      wait ${pid[$first]} 2>/dev/null
      unset "pid[$first]"
      case $first in r*) unset "rdir[$first]"; continue ;; esac  # retries: see the failed-match pass below
      if [ ! -f $dir/c$first/summary.txt ]; then
        tries[$first]=$(( ${tries[$first]:-0} + 1 ))
        mv $dir/c$first $dir/c$first.crashed.${tries[$first]}; mv $dir/c$first.log $dir/c$first.crashed.${tries[$first]}.log 2>/dev/null
        if [ ${tries[$first]} -ge 3 ]; then log "$name: chunk c$first crashed 3 times, stopping"; stopped=1; fi
      fi
    done
    # failed matches: retry once alone (same seed), then exclude
    for j in $(sprt_py --missing "$(cygpath -w $dir)" | tr -d '\r'); do
      [ -n "${pid[r$j]}" ] && continue
      act=$(sprt_failed $dir $prefix $j)
      case $act in
        exclude*)
          echo "$j ${act#exclude }" >> $dir/excluded.txt; log "$name: match $j excluded, ${act#exclude }"
          mkdir -p $dir.unfinished/failed-$j  # the retries' partial games stay out of metrics and samples
          for k in $dir/r$j.*; do [ -e $k ] && mv $k $dir.unfinished/failed-$j/; done ;;
        retry*)
          { [ $stopped -eq 1 ] || [ ${#pid[@]} -ge $SPRT_WORKERS ]; } && continue
          rout=$(echo $act | cut -d' ' -f2)
          log "$name: match $j failed, retrying alone in $(basename $rout)"
          sprt_chunk $rout $seed $j 1 $prefix "$@" $(echo $act | cut -d' ' -f3-) &
          pid[r$j]=$!; rdir[r$j]=$(basename $rout) ;;
      esac
    done
    verdict=$(sprt_py "$(cygpath -w $dir)" $kind --write | head -1 | tr -d '\r')
    case $verdict in "SPRT PASS"*|"SPRT FAIL"*) decided=1 ;; esac
    [ $decided -eq 1 ] && break
    stop && stopped=1
    # fill free worker slots: crashed chunks first (lowest match index), then new ones
    while [ $stopped -eq 0 ] && [ ${#pid[@]} -lt $SPRT_WORKERS ]; do
      first=""
      for f in "${!tries[@]}"; do
        [ -z "${pid[$f]}" ] && [ ! -f $dir/c$f/summary.txt ] && [ ${tries[$f]} -lt 3 ] && { [ -z "$first" ] || [ $f -lt $first ]; } && first=$f
      done
      if [ -z "$first" ]; then
        while [ $next -lt $max ] && { [ -f $dir/c$next/summary.txt ] || [ -n "${pid[$next]}" ]; }; do next=$((next+SPRT_CHUNK)); done
        [ $next -ge $max ] && break
        first=$next; next=$((next+SPRT_CHUNK))
        if [ -d $dir/c$first ]; then  # left over from an interrupted run
          tries[$first]=$(( ${tries[$first]:-0} + 1 ))
          mv $dir/c$first $dir/c$first.crashed.${tries[$first]}; mv $dir/c$first.log $dir/c$first.crashed.${tries[$first]}.log 2>/dev/null
        fi
      fi
      n=$SPRT_CHUNK; [ $((first+n)) -gt $max ] && n=$((max-first))
      sprt_chunk $dir/c$first $seed $first $n $prefix "$@" &
      pid[$first]=$!
    done
    if [ ${#pid[@]} -eq 0 ]; then
      [ $stopped -eq 1 ] && { log "$name: stopped ($verdict)"; return 1; }
      log "$name: queue exhausted without a verdict ($verdict)"; return 1
    fi
    wait -n 2>/dev/null
  done
  for k in "${!pid[@]}"; do
    case $k in r*) sprt_kill $dir/${rdir[$k]} ;; *) sprt_kill $dir/c$k ;; esac
  done
  wait
  if ls -d $dir/[cr][0-9]* > /dev/null 2>&1; then
    for d in $dir/[cr][0-9]*; do
      [ -d $d ] && [ ! -f $d/summary.txt ] && case $d in *.crashed.*) ;; *)
        mkdir -p $dir.unfinished; mv $d $dir.unfinished/; mv $d.log $dir.unfinished/ 2>/dev/null ;; esac
    done
  fi
  sprt_py "$(cygpath -w $dir)" $kind --write > /dev/null
  log "$name: $(head -1 $dir/sprt.txt)"
  sprt_reports $dir $label
}

# Eval summary, search stats, BehaviorMetrics and LogText samples of a finished SPRT run (as gate-at.sh's gate_run).
sprt_reports() {
  local dir=$1 label=$2 name other
  name=$(basename $dir)
  { cat $dir/sprt.txt
    python "$(cygpath -w $SPRT_SCRIPTS/eval_summary.py)" "$(cygpath -w $dir)" | sed "s/trained (B)/$label (B)/; s/trained won/$label won/"
    python "$(cygpath -w $SPRT_SCRIPTS/gate_stats.py)" "$(cygpath -w $dir)" $label
    other=$(ls -d $dir/[cr][0-9]*/shards-* 2>/dev/null | xargs -n1 basename | sed 's/^shards-//' | sort -u | grep -v "^$label$" | head -1)
    [ -n "$other" ] && python "$(cygpath -w $SPRT_SCRIPTS/gate_stats.py)" "$(cygpath -w $dir)" $other
  } > $dir/gate-summary.txt 2>&1
  mkdir -p $RUNS/metrics $RUNS/log-samples/$name
  ( cd $FORGE_GUI && $JAVA -Xmx1g -Dfile.encoding=UTF-8 -cp "$CP" magicdosa.agent.tools.BehaviorMetrics \
      --label $name --out "$(cygpath -w $RUNS/metrics/$name.md)" "$(cygpath -w $dir)" > $dir/metrics.log 2>&1 )
  python "$(cygpath -w $SPRT_SCRIPTS/samples.py)" "$(cygpath -w $dir)" $label 3 | tr -d '\r' | while IFS="$(printf '\t')" read -r lg out; do
    ( cd $FORGE_GUI && $JAVA -Xmx1g -Dfile.encoding=UTF-8 -cp "$CP" magicdosa.agent.tools.LogText "$lg" \
        "$(cygpath -w $RUNS/log-samples/$name/$out)" >> $dir/metrics.log 2>&1 )
  done
  touch $dir/GATE-DONE
  log "$name done: $(head -1 $dir/sprt.txt)"
}
