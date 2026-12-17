"""Random sideboarding (gen1 self-play): per deck and game number, the swaps taken and the land count change they made,
with the results; and whether game 3 starts from game 2's swapped deck (a card swapped in at game 2 offered as an out
at game 3). Match analysis 2026-12-18; observation only. Reads LogText renders (``*.txt.gz``).

    python sideboard_lands.py TXT_ROOT FORGE_CARDSFOLDER
"""
import collections
import gzip
import os
import re
import sys


def card_types(folder):
    types = {}
    for dp, _, fs in os.walk(folder):
        for fn in fs:
            if not fn.endswith(".txt"):
                continue
            name = t = None
            for line in open(os.path.join(dp, fn), encoding="utf-8", errors="replace"):
                if line.startswith("Name:") and name is None:
                    name = line[5:].strip()
                elif line.startswith("Types:") and t is None:
                    t = line[6:].strip()
                if line.startswith("ALTERNATE"):
                    break
            if name:
                types.setdefault(name, t or "")
    return types


def main():
    types = card_types(sys.argv[2])
    land = lambda n: "Land" in types.get(n, "")
    rows = []
    games = {}
    for dp, _, fs in os.walk(sys.argv[1]):
        for fn in sorted(fs):
            m = re.match(r"(.+)-g(\d)\.txt\.gz$", fn)
            if not m:
                continue
            lines = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
            decks = {mm.group(1): mm.group(2) for l in lines[:8] for mm in [re.match(r"^(P\d): (.+?)  agent", l)] if mm}
            res = next((l for l in lines[:8] if l.startswith("result:")), "")
            seat = None
            outs = collections.defaultdict(set)
            ins = collections.defaultdict(list)
            dland = collections.Counter()
            nsw = collections.Counter()
            for l in lines:
                if l.startswith("=== Turn"):
                    break
                mm = re.match(r"^\s+> D\d+ (P\d) sideboard", l)
                if mm:
                    seat = mm.group(1)
                    continue
                mm = re.match(r"^\s+(\*| ) \d+ swap in (.+), out (.+)$", l)
                if mm and seat:
                    outs[seat].add(mm.group(3))
                    if mm.group(1) == "*":
                        nsw[seat] += 1
                        ins[seat].append(mm.group(2))
                        dland[seat] += int(land(mm.group(2))) - int(land(mm.group(3)))
            for p in ("P0", "P1"):
                win = "W" if f"{p} wins" in res else "D" if "draw" in res else "L"
                rows.append((m.group(1), int(m.group(2)), p, decks.get(p, "?"), nsw[p], dland[p], win))
                games[(m.group(1), int(m.group(2)), p)] = (ins[p], outs[p])
    by = collections.defaultdict(list)
    for r in rows:
        by[(r[3][:10], r[1])].append(r)
    print("deck        game  seat-games  mean swaps  mean land change  fewer lands  W-L-D")
    for k in sorted(by):
        rs = by[k]
        n = len(rs)
        wld = collections.Counter(r[6] for r in rs)
        print(f"{k[0]:11s} {k[1]:4d}  {n:10d}  {sum(r[4] for r in rs) / n:10.2f}  {sum(r[5] for r in rs) / n:+16.2f}"
              f"  {sum(r[5] < 0 for r in rs) / n:11.1%}  {wld['W']}-{wld['L']}-{wld['D']}")
    carried = checked = 0
    for (match, g, p), (ins2, _) in games.items():
        if g != 2 or not ins2 or (match, 3, p) not in games:
            continue
        checked += 1
        outs3 = games[(match, 3, p)][1]
        carried += any(c in outs3 for c in ins2)
    print(f"game 3 offers a card swapped in at game 2 as an out: {carried}/{checked} seats (game 3 starts from game 2's deck)")


if __name__ == "__main__":
    main()
