import re, os, statistics as st
DBG = re.compile(r'search debug: decision (\d+) .*?visits=\[([^\]]*)\] q=\[([^\]]*)\].*?reuseMeasure=\[found[^\]]*piTop:(\S+) [^\]]*\] answer=\[([^\]]*)\](.*)')
gaps=[]; n=0; skip=0
for f in ('r0.log','r1.log'):
    for line in open(f,encoding='utf-8',errors='replace'):
        m=DBG.search(line)
        if not m: continue
        ans=[int(x) for x in m.group(5).split(',') if x.strip()]
        if len(ans)!=1 or m.group(4)=='-' or int(m.group(4))==ans[0]: continue
        v=[int(x) for x in m.group(2).split(',')]; q=[float(x) for x in m.group(3).split(',')]
        ncand=len(re.findall(r' \| \[\d+\]', m.group(6)))
        if len(q)!=ncand or ans[0]<0 or int(m.group(4))<0: skip+=1; continue
        a,t=ans[0],int(m.group(4))
        gaps.append((q[a]-q[t], v[a], v[t]))
print('disagreements with comparable arms', len(gaps), 'skipped (merged arms or done)', skip)
g=[x[0] for x in gaps]
print('new-search q(answer) - q(subtree top): median %.4f, quartiles %s' % (st.median(g), [round(x,4) for x in st.quantiles(g,n=4)]))
print('share within 0.02: %.0f%%, within 0.05: %.0f%%' % (100*sum(abs(x)<.02 for x in g)/len(g), 100*sum(abs(x)<.05 for x in g)/len(g)))
print('subtree top visited 0 in new search:', sum(1 for x in gaps if x[2]==0))
