"""For ForcedOwn case lines, the deciding seat's value at the priority decision that put the spell or ability on the
stack (the last valued priority decision of that seat before the target decision). Odd-play audit 2026-12-17.
python case_values.py forced-own.txt TXT_ROOT"""
import collections, gzip, os, re, sys
cases = [re.match(r"case (\S+) D(\d+) P(\d) turn (\d+) (.*?) -> ", l) for l in open(sys.argv[1], encoding="utf-8")]
cases = [c for c in cases if c]
index = {}
for dp, _, fs in os.walk(sys.argv[2]):
    for fn in fs:
        index[fn.replace(".txt.gz", "")] = os.path.join(dp, fn)
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
val = re.compile(r"root_value=([\d.]+)|net value ([\d.]+)")
bins = collections.Counter(); per_card = collections.defaultdict(list)
for c in cases:
    game, did, seat, card = c.group(1), int(c.group(2)), int(c.group(3)), c.group(5)
    L = gzip.open(index[game], "rt", encoding="utf-8", errors="replace").read().split("\n")
    v = None; cur = None
    for l in L:
        m = dec.match(l)
        if m:
            if int(m.group(1)) == did:
                break
            cur = (int(m.group(2)), m.group(3).strip())
            continue
        if cur and cur[0] == seat and cur[1] == "priority" and l.startswith("      ") and ("search nodes=" in l or "net value" in l):
            mv = val.search(l)
            v = float(mv.group(1) or mv.group(2)) if mv else 0.0
    if v is None:
        bins["no value"] += 1; continue
    b = "<=0.10" if v <= 0.10 else (">=0.90" if v >= 0.90 else "0.10-0.90")
    bins[b] += 1; per_card[card].append(b)
print("value at the casting decision:", dict(bins), "of", len(cases))
for k, v in sorted(per_card.items()):
    cc = collections.Counter(v)
    print(f"  {k}: n {len(v)}, mid {cc['0.10-0.90']}, decided {cc['<=0.10'] + cc['>=0.90']}")
