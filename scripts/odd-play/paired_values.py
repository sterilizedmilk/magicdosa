"""Same-moment value sums: for each decision of one seat in a given turn, the other seat's nearest valued decision
before it with no event line between (so both saw the same public state). Odd-play audit 2026-12-17.
python paired_values.py combo-turns.tsv TXT_ROOT [all]"""
import gzip, os, re, sys
rows = [l.rstrip("\n").split("\t") for l in open(sys.argv[1], encoding="utf-8")][1:]
index = {fn.replace(".txt.gz", ""): os.path.join(dp, fn) for dp, _, fs in os.walk(sys.argv[2]) for fn in fs}
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
rv = re.compile(r"root_value=([\d.]+)")
allpairs = []
for g, s, t, *_ in rows:
    t = int(t); cur_t = 0; seat = None; did = None; last = {}; pairs = []
    for l in gzip.open(index[g], "rt", encoding="utf-8", errors="replace"):
        m = re.match(r"^=== Turn (\d+)", l)
        if m:
            cur_t = int(m.group(1)); last = {}; continue
        if cur_t != t:
            continue
        m = dec.match(l)
        if m:
            seat = int(m.group(2)); did = int(m.group(1)); continue
        if re.match(r"^    [A-Z]", l):
            last = {}  # an event: earlier values saw another state
            continue
        if seat is not None and l.startswith("      search nodes="):
            mv = rv.search(l); v = float(mv.group(1)) if mv else 0.0
            if 1 - seat in last:
                pairs.append((last[1 - seat][1], did, last[1 - seat][0] + v))
            last[seat] = (v, did)
    allpairs += [p[2] for p in pairs]
    if len(sys.argv) > 3 or any(abs(p[2] - 1) > 0.2 for p in pairs):
        print(g, "turn", t, "pairs (D, D, sum):", ", ".join(f"D{a}/D{b} {x:.3f}" for a, b, x in pairs) or "none")
if allpairs:
    allpairs.sort()
    print("same-moment pairs", len(allpairs), "median sum %.3f" % allpairs[len(allpairs) // 2],
          "> 1.2:", sum(x > 1.2 for x in allpairs), "< 0.8:", sum(x < 0.8 for x in allpairs))
