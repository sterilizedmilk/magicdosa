"""Evoked Solitudes with no creature on the opponent's side at the cast (odd-play audit 2026-12-17; observation only):
counts by matchup, and the search's chosen-minus-pass Q at that decision. python solitude_empty.py TXT_ROOT"""
import collections, gzip, os, re, sys
cnt = collections.Counter(); gaps = collections.defaultdict(list)
CREATURE_HINT = None
for dp, _, fs in os.walk(sys.argv[1]):
    for fn in fs:
        ds = os.path.relpath(dp, sys.argv[1]).split(os.sep)[0]
        L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
        decks = {m.group(1): m.group(2) for l in L[:8] for m in [re.match(r"^(P\d): (.+?)  agent", l)] if m}
        last_q = None
        for i, l in enumerate(L):
            m = re.match(r"^\s+> D\d+ (P\d) priority", l)
            if m:
                last_q = {"seat": m.group(1), "pass": None, "sol": None}
                continue
            if last_q is not None:
                m = re.match(r"^\s+(\*| ) \d+ (pass|cast Solitude#\d+ \(evoke).*mean_value ([\d.]+)", l)
                if m:
                    k = "pass" if m.group(2) == "pass" else "sol"
                    if last_q[k] is None:
                        last_q[k] = float(m.group(3))
            m = re.match(r"^    (P\d) casts Solitude#\d+ \(evoke", l)
            if not m:
                continue
            p = m.group(1)
            targeted = any(re.match(r"^    P\d puts Solitude#\d+: ability 1#\d+ on the stack -> ", L[k]) for k in range(i + 1, min(i + 60, len(L))))
            opp = "P1" if p == "P0" else "P0"
            mu = f"{decks.get(p, '?')[:10]} vs {decks.get(opp, '?')[:10]}"
            cnt[(ds, mu, targeted)] += 1
            if not targeted and last_q and last_q["seat"] == p and last_q["pass"] is not None and last_q["sol"] is not None:
                gaps[ds].append(last_q["sol"] - last_q["pass"])
for ds in sorted({k[0] for k in cnt}):
    for mu in sorted({k[1] for k in cnt if k[0] == ds}):
        n = cnt[(ds, mu, True)] + cnt[(ds, mu, False)]
        print(f"{ds:10s} {mu:26s} evokes {n:4d} no target {cnt[(ds, mu, False)]:4d}")
    g = sorted(gaps[ds])
    if g:
        print(f"{ds:10s} no-target evokes with a priority search: n={len(g)} Q(evoke)-Q(pass) median {g[len(g)//2]:+.3f}, >+0.05: {sum(x > 0.05 for x in g)}")
