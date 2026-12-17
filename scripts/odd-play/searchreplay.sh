#!/bin/bash
# odd-play: re-search every recorded root of four combo games, comparing each search copy's root observation with the real request
while [ "$(powershell -NoProfile -c '(Get-CimInstance Win32_OperatingSystem).FreeVirtualMemory' | tr -d '\r')" -lt 8000000 ] || [ -d /e/magicdosa-runs/perf/lock ] || [ -n "$(ls /e/magicdosa-runs/perf/timed-wanted 2>/dev/null)" ]; do sleep 60; done
echo "pid=$$" > /e/magicdosa-runs/perf/running/odd-play-1217.txt; echo "odd-play SearchReplay root-observation check, 4 games (non-timed): one JVM 2g, 1 search thread" >> /e/magicdosa-runs/perf/running/odd-play-1217.txt
trap 'rm -f /e/magicdosa-runs/perf/running/odd-play-1217.txt' EXIT
cd /e/workspace/magicdosa/forge/forge-gui
for g in se12-gen1a-253-g2 se12-gen1a-213-g1 se12-gen1a-270-g2 se12-gen1a-412-g3; do
/e/jdk/jdk17/bin/java -Xmx2g -XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -Dmagicdosa.reproducible=true -Dfollow=true   -Dmagicdosa.search.checkRootObservation=true -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.qFloor=0.05   -Dmagicdosa.search.turnPlayoutMaxRequests=1 -Dmagicdosa.search.turnPlayoutCutQuiet=true   '-Dmagicdosa.search.leafModel=E:\magicdosa-runs\league-e12\generations\e12-gen0\model.onnx'   -cp "$(cat /e/magicdosa-runs/metrics/odd-play-1217/cp.txt)" magicdosa.agent.shadow.SearchReplay 12 1 0 "E:/magicdosa-runs/metrics/odd-play-1217/sel/$g.pb.gz" > /e/magicdosa-runs/metrics/odd-play-1217/sr-$g.log 2>&1
grep -E "root observation|root observations checked" /e/magicdosa-runs/metrics/odd-play-1217/sr-$g.log | head -20 > /e/magicdosa-runs/metrics/odd-play-1217/sr-$g.sum
done
