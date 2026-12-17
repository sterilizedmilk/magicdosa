"""Value calibration from LogText renderings: each agent seat's first valued decision of every turn, binned, against
the game's result. Odd-play audit 2026-12-17; observation only.   python calib.py TXT_ROOT..."""
import collections, gzip, os, re, sys
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
val = re.compile(r"root_value=([\d.]+)|net value ([\d.]+)")
turn = re.compile(r"^=== Turn (\d+)")
bins = collections.defaultdict(lambda: [0, 0])
by_deck = collections.defaultdict(lambda: [0, 0])
for root in sys.argv[1:]:
    for dp, _, fs in os.walk(root):
        for fn in fs:
            if not fn.endswith(".txt.gz"):
                continue
            L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
            res = next((l for l in L[:10] if l.startswith("result:")), "")
            m = re.match(r"result: P(\d) wins", res)
            if not m:
                continue
            w = int(m.group(1))
            decks = {int(l[1]): l[4:].split("  ")[0] for l in L[:10] if re.match(r"^P\d: ", l)}
            t = 0; seat = None; seen = set(); typ = ""
            for l in L:
                mt = turn.match(l)
                if mt:
                    t = int(mt.group(1)); continue
                md = dec.match(l)
                if md:
                    seat = int(md.group(2)); typ = md.group(3); continue
                if seat is None or t == 0 or not l.startswith("      ") or typ.startswith("mana"):
                    continue
                mv = val.search(l)
                if (mv or "search nodes=" in l) and (t, seat) not in seen:
                    v = float(mv.group(1) or mv.group(2)) if mv else 0.0
                    seen.add((t, seat))
                    b = min(int(v * 10), 9)
                    bins[b][0] += 1; bins[b][1] += seat == w
                    if v >= 0.95:
                        by_deck[(decks.get(seat, "?"), decks.get(1 - seat, "?"))][0] += 1
                        by_deck[(decks.get(seat, "?"), decks.get(1 - seat, "?"))][1] += seat == w
print("value bin | turn-starts | won share")
for b in range(10):
    n, k = bins[b]
    print(f"{b/10:.1f}-{(b+1)/10:.1f} | {n} | {k/n if n else 0:.3f}")
print("\nvalue >= .95 by matchup (own vs opp): n, won share")
for k, (n, won) in sorted(by_deck.items(), key=lambda x: -x[1][0]):
    print(k, n, f"{won/n:.3f}")
