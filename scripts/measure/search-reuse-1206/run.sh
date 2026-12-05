#!/bin/bash
# Item E measurement (search-reuse-1206): replay the agent decisions of the 10 logread-1205 games (run F, 332dfb4 +
# overlay with -Dmagicdosa.search.reuseMeasure), config B as run F (qFloor 0, inheritance off), and print at each root
# what the seat's previous search held below the played arm. usage: run.sh <label> <roots file>
R=/e/magicdosa-runs/metrics/search-reuse-1206; C=/e/magicdosa-runs/chain
label=$1; roots=$2
cp=$(cat $C/cp-template.txt); cp=${cp//__CLASSES__/$(cygpath -w $C/builds/332dfb4)}
cp=$(cygpath -w $R/overlay)";"$(tr ';' '\n' <<< "$cp" | grep -vF '.m2\repository\magicdosa\' | paste -sd ';')
LEAF=$(cygpath -w /e/magicdosa-runs/gen0-c305/mixed-prior/C6-model.onnx)
LOGS=$(awk '{print $1}' $roots | while read g; do grep "/$g\$" /e/magicdosa-runs/metrics/logread-1205/picked.txt; done | while read f; do cygpath -w "$f"; done)
cd /e/workspace/magicdosa/forge/forge-gui
/e/jdk/jdk17/bin/java -Xmx2g -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -Dfile.encoding=UTF-8 \
  -Dmagicdosa.reproducible=true -Dmagicdosa.search.debug=true -Dfollow=true \
  -Dmagicdosa.search.algorithm=gumbel -Dmagicdosa.search.prior=policy -Dmagicdosa.search.priorMix=0.2 \
  -Dmagicdosa.search.turnPlayout=policy -Dmagicdosa.search.gumbelNoise=false -Dmagicdosa.search.qFloor=0 \
  -Dmagicdosa.search.inheritPrior=off -Dmagicdosa.search.reuseMeasure=true \
  "-Dmagicdosa.search.leafModel=$LEAF" "-Dmagicdosa.replayRootsFile=$(cygpath -w $roots)" \
  -cp "$cp" magicdosa.agent.shadow.SearchReplay 12 1 0 $LOGS > $R/$label.log 2>&1
echo "$label exit $?"
