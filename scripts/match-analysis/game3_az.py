"""Azorius game 3s in gen1 self-play: who chose play or draw and what, mulligans, result, turns, and the seats' last
search root values (match analysis 2026-12-18; observation only). python game3_az.py TXT_ROOT..."""
import gzip, os, re, sys
print("game\taz_seat\topponent\tchooser\tchoice\taz_on\taz_mulls\topp_mulls\tresult\tturns\taz_last\topp_last\tgame1\tgame2")
for root in sys.argv[1:]:
    for dp, _, fs in os.walk(root):
        for fn in sorted(fs):
            m = re.match(r"(.+)-g3\.txt\.gz$", fn)
            if not m:
                continue
            def load(g):
                p = os.path.join(dp, f"{m.group(1)}-g{g}.txt.gz")
                return gzip.open(p, "rt", encoding="utf-8", errors="replace").read().split("\n") if os.path.exists(p) else []
            L = load(3)
            decks = {mm.group(1): mm.group(2) for l in L[:8] for mm in [re.match(r"^(P\d): (.+?)  agent", l)] if mm}
            az = [p for p, d in decks.items() if d.startswith("Azorius")]
            if not az or len(az) == 2:
                continue
            a = az[0]; o = "P1" if a == "P0" else "P0"
            res = next((l for l in L[:8] if l.startswith("result:")), "")
            chooser = choice = None; mulls = {"P0": 0, "P1": 0}; last = {}; seat = None; kind = None
            for i, l in enumerate(L):
                mm = re.match(r"^\s+> D\d+ (P\d) (play or draw|mulligan|\w)", l)
                if mm:
                    seat, kind = mm.group(1), mm.group(2)
                    if kind == "play or draw":
                        chooser = seat
                    continue
                mm = re.match(r"^\s+\* \d+ (play first|draw first|keep|mulligan)\b", l)
                if mm and kind in ("play or draw", "mulligan"):
                    if kind == "play or draw":
                        choice = mm.group(1)
                    elif mm.group(1) == "mulligan":
                        mulls[seat] += 1
                mv = re.search(r"root_value=([\d.]+)", l)
                if mv and seat:
                    last[seat] = float(mv.group(1))
            plays = chooser if choice == "play first" else ({"P0": "P1", "P1": "P0"}.get(chooser) if chooser else None)
            res_az = "W" if f"{a} wins" in res else "D" if "draw" in res else "L"
            turns = re.search(r"after (\d+) turns", res)
            prev = []
            for g in (1, 2):
                r2 = next((l for l in load(g)[:8] if l.startswith("result:")), "")
                prev.append("W" if f"{a} wins" in r2 else "D" if "draw" in r2 else "L")
            print("\t".join(map(str, [m.group(1), a, decks[o][:10], "az" if chooser == a else "opp" if chooser else "-",
                choice or "-", "play" if plays == a else "draw" if plays else "-", mulls[a], mulls[o], res_az,
                turns.group(1) if turns else "?", last.get(a, "-"), last.get(o, "-"), prev[0], prev[1]])))
