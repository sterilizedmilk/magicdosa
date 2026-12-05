#!/bin/bash
# Search-noise study: replay chosen roots of run F (332dfb4 + measurement overlay), arm stats and paired probes.
# usage: replay.sh <roots file> <probes K> <out log> <log.pb.gz>...
S=/e/magicdosa-runs/metrics/search-noise-1205; C=/e/magicdosa-runs/chain
ROOTS=$1; K=$2; OUT=$3; shift 3
cp=$(cat $C/cp-template.txt); cp=${cp//__CLASSES__/$(cygpath -w $C/builds/332dfb4)}
cp=$(cygpath -w $S/overlay-332dfb4)";"$(tr ';' '\n' <<< "$cp" | grep -vF '.m2epositorymagicdosa' | paste -sd ';')
LEAF=$(cygpath -w /e/magicdosa-runs/gen0-c305/mixed-prior/C6-model.onnx)
LOGS=$(for f in "$@"; do cygpath -w "$f"; done)
cd /e/workspace/magicdosa/forge/forge-gui
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -Dfile.encoding=UTF-8 \
  -Dmagicdosa.reproducible=true -Dmagicdosa.search.debug=true -Dfollow=true \
  -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.priorMix=0.2 \
  -Dmagicdosa.search.turnPlayout=policy -Dmagicdosa.search.gumbelNoise=false -Dmagicdosa.search.qFloor=0 \
  "-Dmagicdosa.search.leafModel=$LEAF" -Dmagicdosa.search.armStats=true -Dmagicdosa.search.pairedProbe=$K \
  "-Dmagicdosa.replayRootsFile=$(cygpath -w $ROOTS)" \
  -cp "$cp" magicdosa.agent.shadow.SearchReplay 12 1 0 $LOGS > "$OUT" 2>&1
echo "exit $? $OUT"
