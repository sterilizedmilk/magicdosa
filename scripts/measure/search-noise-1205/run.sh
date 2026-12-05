#!/bin/bash
# replay roots with a search variant (332dfb4 + measurement overlay, config B, C6 leaf): run.sh <label> <roots file> <log dir> <extra -D...>
S=/e/magicdosa-runs/metrics/search-noise-1205; C=/e/magicdosa-runs/chain
label=$1; roots=$2; dir=$3; shift 3
cp=$(cat $C/cp-template.txt); cp=${cp//__CLASSES__/$(cygpath -w $C/builds/332dfb4)}
cp=$(cygpath -w $S/overlay-332dfb4)";"$(tr ';' '\n' <<< "$cp" | grep -vF '.m2\repository\magicdosa\' | paste -sd ';')
LEAF=$(cygpath -w /e/magicdosa-runs/gen0-c305/mixed-prior/C6-model.onnx)
LOGS=$(find $dir -name '*.pb.gz' | sort | while read f; do cygpath -w "$f"; done)
cd /e/workspace/magicdosa/forge/forge-gui
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -Dfile.encoding=UTF-8 \
  -Dmagicdosa.reproducible=true -Dmagicdosa.search.debug=true -Dfollow=true \
  -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.priorMix=0.2 \
  -Dmagicdosa.search.turnPlayout=policy -Dmagicdosa.search.gumbelNoise=false \
  "-Dmagicdosa.search.leafModel=$LEAF" -Dmagicdosa.search.armStats=true "$@" \
  "-Dmagicdosa.replayRootsFile=$(cygpath -w $roots)" \
  -cp "$cp" magicdosa.agent.shadow.SearchReplay 12 1 0 $LOGS > $S/variants/$label.log 2>&1
echo "$label exit $?"
