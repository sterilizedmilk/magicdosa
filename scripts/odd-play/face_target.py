"""Player-target choices (own face / opponent face) for chosen cards, split by deciding seat, from LogText renderings.
Odd-play audit 2026-12-17; observation only.   python face_target.py TXT_ROOT..."""
import collections, gzip, os, re, sys
CARDS = "Orim's Chant|Thoughtseize|Lightning Bolt|Lava Dart|Inquisition of Kozilek"
dec = re.compile(r"^\s*> D(\d+) P(\d) target for (" + CARDS + r")#")
cand = re.compile(r"^\s+(\* |  )(\d+) target (P\d)\b(?:\s+visits (\d+)\s+mean_value ([\d.]+)(?:\s+prior (-?[\d.]+))?)?")
turn = re.compile(r"^=== Turn (\d+) \(P(\d)\)")
tab = collections.Counter(); pri = collections.defaultdict(list); qd = collections.defaultdict(list)
for root in sys.argv[1:]:
    for dp, _, fs in os.walk(root):
        for fn in fs:
            if not fn.endswith(".txt.gz"):
                continue
            L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
            active = -1; i = 0
            while i < len(L):
                mt = turn.match(L[i])
                if mt:
                    active = int(mt.group(2))
                m = dec.match(L[i])
                if not m:
                    i += 1; continue
                seat = int(m.group(2)); card = m.group(3)
                j = i + 1; got = {}; ch = None
                while j < len(L) and j < i + 60 and not re.match(r"^    \S", L[j]) and not L[j].startswith("    >"):
                    c = cand.match(L[j])
                    if c:
                        p = int(c.group(3)[1]); got[p] = c
                        if c.group(1) == "* ":
                            ch = p
                    j += 1
                if 0 in got and 1 in got:
                    who = "own" if ch == seat else ("opp" if ch == 1 - seat else "creature/other")
                    tab[(card, f"P{seat}", "own turn" if active == seat else "opp turn", who)] += 1
                    if got[seat].group(6) and got[1 - seat].group(6):
                        pri[(card, seat)].append(float(got[seat].group(6)) - float(got[1 - seat].group(6)))
                    if got[seat].group(5) and got[1 - seat].group(5):
                        qd[card].append(float(got[1 - seat].group(5)) - float(got[seat].group(5)))
                i = j
print("card | deciding seat | whose turn | chosen | n")
for k in sorted(tab):
    print(" | ".join(k), "|", tab[k])
print("\nprior logit own face - opp face (policy head)")
for k, v in sorted(pri.items()):
    v.sort()
    print(k, "n", len(v), "mean %.3f median %.3f own preferred %.1f%%" % (sum(v) / len(v), v[len(v) // 2], 100 * sum(x > 0 for x in v) / len(v)))
print("\nQ(opp face) - Q(own face)")
for k, v in sorted(qd.items()):
    v.sort()
    print(k, "n", len(v), "mean %.3f median %.3f p10 %.3f p90 %.3f" % (sum(v) / len(v), v[len(v) // 2], v[len(v) // 10], v[9 * len(v) // 10]))
