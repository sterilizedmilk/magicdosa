#!/bin/bash
# odd-play: empty-board Solitude evokes; re-search with boundary=measure (synthetic turn-boundary value vs the copy's first request)
while [ -f /e/magicdosa-runs/perf/running/odd-play-1217.txt ] || [ "$(powershell -NoProfile -c '(Get-CimInstance Win32_OperatingSystem).FreeVirtualMemory' | tr -d '\r')" -lt 8000000 ] || [ -d /e/magicdosa-runs/perf/lock ] || [ -n "$(ls /e/magicdosa-runs/perf/timed-wanted 2>/dev/null)" ]; do sleep 60; done
echo "pid=$$" > /e/magicdosa-runs/perf/running/odd-play-1217.txt; echo "odd-play SearchReplay Solitude roots, boundary measure (non-timed): one JVM 2g" >> /e/magicdosa-runs/perf/running/odd-play-1217.txt
trap 'rm -f /e/magicdosa-runs/perf/running/odd-play-1217.txt' EXIT
cd /e/workspace/magicdosa/forge/forge-gui
run() { /e/jdk/jdk17/bin/java -Xmx2g -XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -Dfollow=true -Dmagicdosa.search.debug=true   -Dmagicdosa.search.checkRootObservation=true -Dmagicdosa.handicapMulligan=true -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy   -Dmagicdosa.search.qFloor=0.05 -Dmagicdosa.pregame.valueNetwork=true "${@:1:$#-1}" -cp "$(cat /e/magicdosa-runs/metrics/odd-play-1217/cp.txt)" magicdosa.agent.shadow.SearchReplay 12 1 0 "${@: -1}"; }
G0='-Dmagicdosa.search.leafModel=E:\magicdosa-runs\league-e12\generations\e12-gen0\model.onnx'
G1='-Dmagicdosa.search.leafModel=E:\magicdosa-runs\league-e12\generations\e12-gen1\model.onnx'
for b in on measure first-request; do
run "$G0" -Dmagicdosa.search.boundary=$b -Dmagicdosa.search.turnPlayoutMaxRequests=1 -Dmagicdosa.replayRoots=27 "E:/magicdosa-runs/metrics/odd-play-1217/sel/se12-gen1a-4-g2.pb.gz" > /e/magicdosa-runs/metrics/odd-play-1217/sb-gen1a4-$b.log 2>&1
run "$G1" -Dmagicdosa.search.boundary=$b -Dmagicdosa.replayRoots=37,38 "E:/magicdosa-runs/metrics/odd-play-1217/sel/hn3-4-g2.pb.gz" > /e/magicdosa-runs/metrics/odd-play-1217/sb-hn34-$b.log 2>&1
done
