#!/bin/bash
# LogText of every run M and F log (02f97cf tools), sequential, one JVM each
C=/e/magicdosa-runs/chain
cp=$(cat $C/cp-template.txt); cp=${cp//__CLASSES__/$(cygpath -w $C/builds/02f97cf)}
OUT=/e/magicdosa-runs/metrics/search-noise-1205/text
cd /e/workspace/magicdosa/forge/forge-gui
for f in $(find /e/magicdosa-runs/gen0-c305/mixed-prior/M /e/magicdosa-runs/gen0-c305/mixed-prior/F -name '*.pb.gz' | sort); do
  run=$(basename $(dirname $(dirname $(dirname $f))) 2>/dev/null)
  case $f in */mixed-prior/M/*) run=M ;; *) run=F ;; esac
  o=$OUT/$run-$(basename $f .pb.gz).txt
  [ -s $o ] && continue
  /e/jdk/jdk17/bin/java -Xmx1g -XX:ParallelGCThreads=1 -Dfile.encoding=UTF-8 -cp "$cp" magicdosa.agent.tools.LogText "$(cygpath -w $f)" "$(cygpath -w $o)" > /dev/null 2>&1 || echo "failed $f"
done
echo done $(ls $OUT | wc -l)
