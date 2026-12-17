"""Solitude casts and whether its enter trigger got a target (odd-play audit 2026-12-17; observation only).
python solitude_targets.py TXT_ROOT"""
import collections, gzip, os, re, sys
tab = collections.Counter(); ex = collections.defaultdict(list)
for dp, _, fs in os.walk(sys.argv[1]):
    for fn in fs:
        ds = os.path.relpath(dp, sys.argv[1]).split(os.sep)[0]
        L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
        turn = 0
        for i, l in enumerate(L):
            m = re.match(r"^=== Turn (\d+)", l)
            if m:
                turn = int(m.group(1))
            m = re.match(r"^    (P\d) casts Solitude#(\d+)( \(evoke)?", l)
            if not m:
                continue
            kind = "evoke" if m.group(3) else "hard"
            targeted = False
            for k in range(i + 1, min(i + 60, len(L))):
                if re.match(r"^    P\d puts Solitude#\d+: ability 1#\d+ on the stack -> ", L[k]):
                    targeted = True; break
                if L[k].startswith("=== Turn"):
                    break
            tab[(ds, kind, targeted)] += 1
            if not targeted:
                ex[(ds, kind)].append(f"{fn.replace('.txt.gz','')} T{turn}")
for ds in sorted({k[0] for k in tab}):
    for kind in ("evoke", "hard"):
        n = tab[(ds, kind, True)] + tab[(ds, kind, False)]
        if n:
            print(f"{ds:10s} {kind:5s} casts {n:5d}  no target {tab[(ds, kind, False)]:4d} ({100*tab[(ds, kind, False)]/n:.1f}%)  e.g. {', '.join(ex[(ds, kind)][:4])}")
