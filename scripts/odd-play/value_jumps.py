"""Large value jumps between a seat's consecutive valued decisions with no event line between them (LogText renderings).
Odd-play audit 2026-12-17; observation only.   python value_jumps.py OUT.tsv TXT_ROOT..."""
import gzip, os, re, sys
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
val = re.compile(r"root_value=([\d.]+)|net value ([\d.]+)")
turn = re.compile(r"^=== Turn (\d+)")
rows = []; total = 0
for root in sys.argv[2:]:
    for dp, _, fs in os.walk(root):
        for fn in fs:
            if not fn.endswith(".txt.gz"):
                continue
            L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
            last = {}; events = {0: 0, 1: 0}; seat = None; did = None; typ = ""; t = 0; got = False
            for l in L:
                mt = turn.match(l)
                if mt:
                    t = int(mt.group(1))
                md = dec.match(l)
                if md:
                    seat = int(md.group(2)); did = int(md.group(1)); typ = md.group(3); got = False
                    continue
                if re.match(r"^    [A-Z]", l) and not l.startswith("    >"):
                    events[0] += 1; events[1] += 1
                    continue
                if seat is None or got or not l.startswith("      ") or t == 0:
                    continue
                if "search nodes=" in l or "net value" in l:
                    m = val.search(l)
                    v = float(m.group(1) or m.group(2)) if m else 0.0
                    got = True
                    total += 1
                    if seat in last and events[seat] == 0 and abs(v - last[seat][0]) >= 0.6:
                        rows.append([os.path.relpath(os.path.join(dp, fn), root), seat, t, last[seat][1], did, typ,
                                     f"{last[seat][0]:.3f}", f"{v:.3f}", last[seat][2]])
                    last[seat] = (v, did, typ); events[seat] = 0
with open(sys.argv[1], "w", encoding="utf-8") as f:
    f.write("game\tseat\tturn\tfrom_decision\tto_decision\tto_type\tfrom_value\tto_value\tfrom_type\n")
    for r in rows:
        f.write("\t".join(map(str, r)) + "\n")
print("valued decisions", total, "jumps >= 0.6 with no event between", len(rows))
