#!/bin/bash
while [ "$(powershell -NoProfile -c '(Get-CimInstance Win32_OperatingSystem).FreeVirtualMemory' | tr -d '\r')" -lt 8000000 ] || [ -d /e/magicdosa-runs/perf/lock ] || [ -n "$(ls /e/magicdosa-runs/perf/timed-wanted 2>/dev/null)" ]; do sleep 60; done
echo "pid=$$" > /e/magicdosa-runs/perf/running/odd-play-1217.txt; echo "odd-play ShadowCheck --belief on 18 case games (non-timed): one JVM 2g, 1 thread" >> /e/magicdosa-runs/perf/running/odd-play-1217.txt
trap 'rm -f /e/magicdosa-runs/perf/running/odd-play-1217.txt' EXIT
cd /e/workspace/magicdosa/forge/forge-gui && /e/jdk/jdk17/bin/java -Xmx2g -XX:ActiveProcessorCount=1 -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -cp "$(cat /e/magicdosa-runs/metrics/odd-play-1217/cp.txt)" magicdosa.agent.shadow.ShadowCheck 'E:\magicdosa-runs\metrics\odd-play-1217\sel' --belief --threads 1 > /e/magicdosa-runs/metrics/odd-play-1217/shadowcheck.log 2>&1
