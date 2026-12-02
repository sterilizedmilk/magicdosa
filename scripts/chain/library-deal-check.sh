#!/bin/bash
# Check for every change to an anchored search copy's library deal (ForgeSearchGame.deal, Anchor.tops,
# ShadowGame.departures): SearchReplay with the root-observation check on a fixed set of Izzet imitation logs
# (reproducible, post trigger-order fix), every simulation's root compared with the real one.
#   library-deal-check.sh <classes dir: a worktree or a frozen build (__CLASSES__ of cp-template)> [extra -D options]
# The set (E:/magicdosa-runs/checks/library-deal, protocol 32, build 0a59126, seeds 6,852,000-6,852,009, prefix deal32-;
# the protocol-31 set is kept in old-p31/):
#   deal32-1-g1  a Bloodstained Mire put on the bottom, then fetch searches as anchored roots (the 5d4ce5d regression); 2 EI
#   deal32-1-g2  a surveil, then Expressive Iteration in the same turn (the anchor order 5d4ce5d fixed); 2 EI
#   deal32-6-g2, deal32-4-g1  two Expressive Iterations each, fetches and shuffles (6-g2 also bottoms an Arid Mesa)
# Pass: every log "decisions N matched N after recovery N searchSkipped 0" and "root observations checked=N different=0".
# The logs' protocol must match the build's (protocol 32 adds observation fields a protocol-31 log lacks): re-record the
# set when the protocol changes: RandomGames, reproducible, forge-ai both seats, fresh seeds recorded in the ledger
# (never reused), then pick logs that hit the cases above.
# Single thread, 2 GB: light enough to run beside training (coordinator, 12-02); takes about 5 minutes.
set -u
CLASSES=${1:?usage: library-deal-check.sh <classes dir> [-D options]}
shift
SET=/e/magicdosa-runs/checks/library-deal
OUT=${OUT:-$SET/last.log}
CP=$(python -c "import sys; print(open(sys.argv[1]).read().strip().replace('__CLASSES__', sys.argv[2]))" \
  E:/magicdosa-runs/chain/cp-template.txt "$(cygpath -w "$CLASSES")")
cd /e/workspace/magicdosa/forge/forge-gui
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -Dfollow=true -Dmagicdosa.search.algorithm=gumbel \
  -Dmagicdosa.search.checkRootObservation=true "$@" -cp "$CP" magicdosa.agent.shadow.SearchReplay 2 1 0 \
  $SET/deal32-1-g1.pb.gz $SET/deal32-1-g2.pb.gz $SET/deal32-6-g2.pb.gz $SET/deal32-4-g1.pb.gz > "$OUT" 2>&1
grep -E "pb.gz: decisions|shadow: decisions|checked=|content diff" "$OUT"
bad=$(grep -E "shadow: decisions" "$OUT" | grep -cvE "decisions ([0-9]+) matched \1 after recovery \1 searchSkipped 0")
diff=$(grep -oE "checked=[0-9]+ different=[0-9]+" "$OUT" | sed 's/.*different=//')
logs=$(grep -cE "pb.gz: decisions" "$OUT")
if [ "$logs" -eq 4 ] && [ "$bad" -eq 0 ] && [ "${diff:-1}" -eq 0 ]; then echo "RESULT PASS"; else echo "RESULT FAIL (logs $logs, shadow mismatches $bad, root differences ${diff:-?})"; exit 1; fi
