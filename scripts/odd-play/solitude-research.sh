#!/bin/bash
# odd-play: re-search hcn3 Solitude roots with the run's settings, qFloor 0.05 (as run) and 0; both seats' search settings as hcn3
while [ -f /e/magicdosa-runs/perf/running/odd-play-1217.txt ] || [ "$(powershell -NoProfile -c '(Get-CimInstance Win32_OperatingSystem).FreeVirtualMemory' | tr -d '\r')" -lt 8000000 ] || [ -d /e/magicdosa-runs/perf/lock ] || [ -n "$(ls /e/magicdosa-runs/perf/timed-wanted 2>/dev/null)" ]; do sleep 60; done
echo "pid=$$" > /e/magicdosa-runs/perf/running/odd-play-1217.txt; echo "odd-play SearchReplay of hcn3 Solitude roots, qFloor 0.05 and 0 (non-timed): one JVM 2g" >> /e/magicdosa-runs/perf/running/odd-play-1217.txt
trap 'rm -f /e/magicdosa-runs/perf/running/odd-play-1217.txt' EXIT
cd /e/workspace/magicdosa/forge/forge-gui
for f in 0.05 0; do for x in "hn3-1-g1 13,21" "hn3-4-g2 37,38,66"; do set -- $x
/e/jdk/jdk17/bin/java -Xmx2g -XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -Dfollow=true -Dmagicdosa.search.debug=true   -Dmagicdosa.replayRoots=$2 -Dmagicdosa.search.checkRootObservation=true -Dmagicdosa.handicapMulligan=true   -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.qFloor=$f -Dmagicdosa.pregame.valueNetwork=true   '-Dmagicdosa.search.leafModel=E:\magicdosa-runs\league-e12\generations\e12-gen1\model.onnx'   -cp "$(cat /e/magicdosa-runs/metrics/odd-play-1217/cp.txt)" magicdosa.agent.shadow.SearchReplay 12 1 0 "E:/magicdosa-runs/metrics/odd-play-1217/sel/$1.pb.gz" > /e/magicdosa-runs/metrics/odd-play-1217/sol-$1-q$f.log 2>&1
done; done
