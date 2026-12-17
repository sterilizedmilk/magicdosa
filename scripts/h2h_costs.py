"""Mean minutes per match of every deck pair (either seat order) from finished self-play runs: a lane's matches end one
after another, so a match's duration is the gap between its last game file and the previous one's (the first one counts
from the unit log's creation). usage: h2h_costs.py <out file> <run dir>... (each with <unit>.schedule.txt, <unit>.log, <unit>/lane*/)"""
import sys,os,glob,re,collections,statistics as st
out,runs=sys.argv[1],sys.argv[2:]
D=collections.defaultdict(list)
for run in runs:
    for sched in sorted(glob.glob(f"{run}/*.schedule.txt")):
        u=os.path.basename(sched)[:-len(".schedule.txt")]
        if not os.path.exists(f"{run}/{u}.log"): continue
        S={}
        for l in open(sched):
            f=l.split()
            if len(f)==3 and not l.startswith('#'): S[int(f[0])]=(f[1],f[2])
        t0=os.path.getctime(f"{run}/{u}.log")
        for lane in glob.glob(f"{run}/{u}/lane*"):
            end={}
            for f in glob.glob(lane+"/*.pb.gz"):
                m=re.search(r"-(\d+)-g\d",f)
                if m: end[int(m[1])]=max(end.get(int(m[1]),0),os.path.getmtime(f))
            p=t0
            for k in sorted(end):
                if k in S and end[k]>p: D[tuple(sorted(S[k]))].append((end[k]-p)/60)
                p=max(p,end[k])
lines=["# deck0 deck1 mean-minutes per match (n matches); from "+" ".join(runs)]
for k,v in sorted(D.items(),key=lambda x:-st.mean(x[1])):
    lines.append(f"{k[0]} {k[1]} {st.mean(v):.2f}  # n={len(v)}")
open(out,"w").write("\n".join(lines)+"\n"); print("\n".join(lines))
