#!/bin/bash
# deck-inclusion 12-18: re-search the recorded roots of game-2/3 self-play logs with the search's deck redraw off and on
# (-Dmagicdosa.search.deckResample), same seeds, frozen classes; compares the root answers and the deal cost.
# Usage: [MODES='off on salt'] replay-onoff.sh <out dir> <log.pb.gz>...   (non-timed heavy job: one JVM at a time, 2 processors)
# salt: off with -Dmagicdosa.search.seedSalt=1, the noise baseline (other deals, same settings)
OUT=$1; shift
RUNS=/e/magicdosa-runs
while [ "$(powershell -NoProfile -c '(Get-CimInstance Win32_OperatingSystem).FreeVirtualMemory' | tr -d '\r')" -lt 6000000 ] \
    || [ -d $RUNS/perf/lock ] || [ -n "$(ls $RUNS/perf/timed-wanted 2>/dev/null)" ]; do sleep 60; done
echo "pid=$$" > $RUNS/perf/running/deck-inclusion-1218.txt
echo "deck-inclusion SearchReplay on/off, game-2/3 roots (non-timed): one JVM 2g, 2 processors" >> $RUNS/perf/running/deck-inclusion-1218.txt
trap 'rm -f $RUNS/perf/running/deck-inclusion-1218.txt' EXIT
mkdir -p "$OUT"
cd /e/workspace/magicdosa/forge/forge-gui
run() {
    /e/jdk/jdk17/bin/java -Xmx2g -XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -Dfollow=true \
        -Dmagicdosa.timing=true -Dmagicdosa.search.debug=true -Dmagicdosa.search.checkRootObservation=true \
        -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.qFloor=0.05 \
        -Dmagicdosa.pregame.valueNetwork=true -Dmagicdosa.search.turnPlayoutMaxRequests=1 -Dmagicdosa.search.turnPlayoutCutQuiet=true \
        '-Dmagicdosa.search.leafModel=E:\magicdosa-runs\league-e12\generations\e12-gen1\model.onnx' \
        "$@" -cp "$(cat $RUNS/metrics/deck-inclusion-1218/cp.txt)" magicdosa.agent.shadow.SearchReplay 12 1 0 "$LOG"
}
for LOG in "$@"; do
    g=$(basename "$LOG" .pb.gz)
    for mode in ${MODES:-off on}; do
        [ -s "$OUT/$g-$mode.log" ] && grep -q "^total " "$OUT/$g-$mode.log" && continue
        run -Dmagicdosa.search.deckResample=$( [ $mode = on ] && echo true || echo false ) \
            -Dmagicdosa.search.seedSalt=$( [ $mode = salt ] && echo 1 || echo 0 ) > "$OUT/$g-$mode.log" 2>&1
    done
done
