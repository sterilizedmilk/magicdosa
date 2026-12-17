"""Yawgmoth combo-assembled turns (DeckMetrics stderr lines): each seat's mean search root value in that turn and the
sum. Odd-play audit 2026-12-17; observation only.   python combo_turn_values.py deck.err TXT_ROOT"""
import gzip, os, re, sys
turns = []
for l in open(sys.argv[1], encoding="utf-8"):
    m = re.match(r"combo assembled: game (\S+) seat (\d) turn (\d+)", l)
    if m and (m.group(1), int(m.group(2)), int(m.group(3))) not in turns:
        turns.append((m.group(1), int(m.group(2)), int(m.group(3))))
index = {fn.replace(".txt.gz", ""): os.path.join(dp, fn) for dp, _, fs in os.walk(sys.argv[2]) for fn in fs}
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
rv = re.compile(r"root_value=([\d.]+)")
print("game\tcombo_seat\tturn\tcombo_mean\topp_mean\tsum\tn_combo\tn_opp")
for g, s, t in turns:
    if g not in index:
        continue
    vals = {0: [], 1: []}; cur_t = 0; seat = None
    for l in gzip.open(index[g], "rt", encoding="utf-8", errors="replace"):
        m = re.match(r"^=== Turn (\d+)", l)
        if m:
            cur_t = int(m.group(1)); continue
        m = dec.match(l)
        if m:
            seat = int(m.group(2)); continue
        if cur_t == t and seat is not None and l.startswith("      search nodes="):
            mv = rv.search(l)
            vals[seat].append(float(mv.group(1)) if mv else 0.0)
    a = vals[s]; b = vals[1 - s]
    if a and b:
        ma, mb = sum(a) / len(a), sum(b) / len(b)
        print(f"{g}\t{s}\t{t}\t{ma:.3f}\t{mb:.3f}\t{ma+mb:.3f}\t{len(a)}\t{len(b)}")
