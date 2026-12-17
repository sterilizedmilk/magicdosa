"""Odd-play audit (2026-12-17): scan LogText renderings (*.txt.gz from LogTextBatch) for signs of bugs.

Observation only. Reads the text files, never the games. Writes one TSV per signal into OUT and a summary to stdout.

    python scan.py OUT TXT_ROOT [TXT_ROOT ...]

Signals (per agent decision unless said otherwise):
  ends        one row per game: dataset, matchup, result, reason, turns, decisions, fallbacks, rejections
  deleg       intended delegations of model decision types (not mana payment / trigger order / orderCosts / sideboard)
  reject      engine rejections and unintended fallbacks
  turns       turns with many agent decisions
  repeats     the same seat asked the same request (type, context, candidates) many times in a row, same answer
  activ       the same ability activated many times by one seat in one turn
  value       value against outcome: the winner's last value low, or the loser's high, or a sure value reversed
  skips       search skips by reason (net only (...)), failed simulations
"""
import collections
import gzip
import os
import re
import sys

DEC_HEAD = re.compile(r"^\s*> D(\d+) P(\d)( \(acting P\d\))? (.*)$")
DEC_DECIDER = re.compile(r"\[([^\[\]]*)\]((?:  \{kill check[^}]*\})?)\s*$")
DEC_TYPES = ("priority", "target", "declare attackers", "declare blockers", "choose option", "choose cards",
             "mana payment", "trigger order", "mulligan", "bottom cards", "play or draw", "sideboard", "name",
             "damage assignment")
TURN = re.compile(r"^=== Turn (\d+) \(P(\d)\) ===")
STEP = re.compile(r"^  -- (.*) --$")
RESULT = re.compile(r"^result: (.*)$")
PLAYER = re.compile(r"^P(\d): (.*?)  (agent|forge-ai\S*|\S+)  \[")
CAND = re.compile(r"^\s+(\* |  )(\d+|done) (.*?)(?:\s{2,}visits .*)?$")
VAL_SEARCH = re.compile(r"\bsearch nodes=")
ROOT_VALUE = re.compile(r"root_value=([\d.]+)")
FAILED = re.compile(r"\bfailed=(\d+)")
NET_VALUE = re.compile(r"net value ([\d.]+)")
NET_ONLY = re.compile(r"net only \(([^)]*)\)")
MAXREQ = re.compile(r"turn_playout_max_requests=(\d+)")
FORCED = re.compile(r"forced mulligans? (\S+)")

ROUTINE_DELEGATIONS = ("applyManaToCost", "orderSimultaneousSa", "sideboard")


def dataset_of(path, root):
    rel = os.path.relpath(path, root).replace("\\", "/")
    return rel.split("/")[0], rel


def parse(path):
    """Yields ('header', dict) once, then ('turn', n, seat), ('dec', dict), ('line', text), ('end', dict)."""
    with gzip.open(path, "rt", encoding="utf-8", errors="replace") as f:
        lines = f.read().split("\n")
    return lines


def scan_game(path, root, out):
    ds, rel = dataset_of(path, root)
    lines = parse(path)
    decks = {}
    kinds = {}
    result = ""
    proto = ""
    turn = 0
    active = -1
    step = ""
    decisions = []
    cur = None
    for i, ln in enumerate(lines):
        m = PLAYER.match(ln)
        if m and i < 12:
            decks[int(m.group(1))] = m.group(2)
            kinds[int(m.group(1))] = m.group(3)
            continue
        if ln.startswith("protocol ") and i < 6:
            proto = ln.split()[1]
            continue
        m = RESULT.match(ln)
        if m and i < 14:
            result = m.group(1)
            continue
        m = TURN.match(ln)
        if m:
            turn, active = int(m.group(1)), int(m.group(2))
            continue
        if ln.startswith("=== Pregame"):
            turn, active = 0, -1
            continue
        m = STEP.match(ln)
        if m:
            step = m.group(1)
            continue
        m = DEC_HEAD.match(ln)
        if m:
            body = m.group(4)
            dm = DEC_DECIDER.search(body)
            decider = dm.group(1) if dm else ""
            body = body[:dm.start()] if dm else body
            typ = next((t for t in DEC_TYPES if body.startswith(t)), body.split("  ")[0])
            src = re.search(r" for (.*?)(?:  \"|  pick |\s*$)", body)
            pr = re.search(r'  "(.*?)"', body)
            cur = dict(id=int(m.group(1)), seat=int(m.group(2)), acting=bool(m.group(3)), type=typ,
                       source=(src.group(1).strip() if src else ""), prompt=(pr.group(1) if pr else ""),
                       decider=decider, rest=(dm.group(2) if dm else ""),
                       turn=turn, active=active, step=step, cands=[], chosen=[], method="", value=None,
                       failed=0, skip="", maxreq=None, rejected=False, line=i + 1)
            decisions.append(cur)
            continue
        if cur is None:
            continue
        s = ln.strip()
        if s.startswith("engine rejected") or s.startswith("rejected earlier"):
            cur["rejected"] = True
            continue
        if VAL_SEARCH.search(ln) or s.startswith("net only"):
            cur["method"] = s[:40]
            if VAL_SEARCH.search(ln):
                rv = ROOT_VALUE.search(ln)
                cur["value"] = float(rv.group(1)) if rv else 0.0
                fm = FAILED.search(ln)
                cur["failed"] = int(fm.group(1)) if fm else 0
                mr = MAXREQ.search(ln)
                cur["maxreq"] = int(mr.group(1)) if mr else None
                cur["search"] = True
            nm = NET_ONLY.search(ln)
            if nm:
                cur["skip"] = nm.group(1)
            nv = NET_VALUE.search(ln)
            if nv and cur["value"] is None:
                cur["value"] = float(nv.group(1))
            continue
        if "prior learned head" in ln or "prior uniform" in ln:
            nv = NET_VALUE.search(ln)
            if nv and cur["value"] is None:
                cur["value"] = float(nv.group(1))
        m = CAND.match(ln)
        if m and ln.startswith("      "):
            label = re.sub(r"\s+visits .*$", "", m.group(3)).strip()
            cur["cands"].append(label)
            if m.group(1) == "* ":
                cur["chosen"].append(label)
            continue
        if re.match(r"^    \S", ln) or ln.startswith("  --") or ln.startswith("==="):
            cur = None

    # ---- game row
    reason = re.search(r"\((\w+)\)", result)
    winner = re.match(r"P(\d) wins", result)
    tm = re.search(r"after (\d+) turns", result)
    agent_seats = [s for s, k in kinds.items() if k == "agent"]
    matchup = f"{decks.get(0, '?')} | {decks.get(1, '?')}"
    maxreqs = collections.defaultdict(set)
    for d in decisions:
        if d.get("search"):
            maxreqs[d["seat"]].add(d["maxreq"])
    modes = ",".join(f"P{s}:{'cap' + str(min(x for x in v if x is not None)) if any(x is not None for x in v) else 'nocap'}"
                     for s, v in sorted(maxreqs.items()))
    n_fb = sum(1 for d in decisions if "unintended" in d["decider"])
    n_rej = sum(1 for d in decisions if d["rejected"])
    out["ends"].append([ds, rel, proto, matchup, modes, result, reason.group(1) if reason else "", tm.group(1) if tm else "",
                        len(decisions), n_fb, n_rej])

    # ---- delegations / rejections
    for d in decisions:
        if "intended delegation" in d["decider"] and "unintended" not in d["decider"]:
            meth = d["decider"].split(",")[-1].strip()
            if meth not in ROUTINE_DELEGATIONS and d["type"] not in ("mana payment", "trigger order", "sideboard"):
                out["deleg"].append([ds, rel, d["id"], d["seat"], d["turn"], d["type"], d["source"], d["prompt"], meth,
                                     len(d["cands"]), "; ".join(d["chosen"])[:120]])
        if "unintended" in d["decider"] or d["rejected"]:
            out["reject"].append([ds, rel, d["id"], d["seat"], d["turn"], d["type"], d["source"], d["decider"], d["rejected"]])

    # ---- per-turn decision counts (model decisions of each seat)
    per_turn = collections.Counter((d["turn"], d["seat"]) for d in decisions)
    for (t, s), n in per_turn.items():
        if n >= 150:
            out["turns"].append([ds, rel, t, s, n, decks.get(s, "?")])

    # ---- repeats: same seat, same type/source/prompt/candidates, same chosen, consecutive among that seat's decisions
    by_seat = collections.defaultdict(list)
    for d in decisions:
        by_seat[d["seat"]].append(d)
    for s, ds_ in by_seat.items():
        run = 1
        for a, b in zip(ds_, ds_[1:]):
            same = (a["type"], a["source"], a["prompt"], tuple(a["cands"]), tuple(a["chosen"]), a["turn"]) == \
                   (b["type"], b["source"], b["prompt"], tuple(b["cands"]), tuple(b["chosen"]), b["turn"])
            if same and a["type"] != "mana payment":
                run += 1
            else:
                if run >= 4:
                    out["repeats"].append([ds, rel, s, a["turn"], a["type"], a["source"], a["prompt"][:60], run,
                                           "; ".join(a["chosen"])[:100], a["id"] - 0])
                run = 1
        # same ability activated many times in one turn
        act = collections.Counter()
        for d in ds_:
            if d["type"] == "priority":
                for c in d["chosen"]:
                    if c.startswith("activate "):
                        act[(d["turn"], re.sub(r"#\d+", "", c))] += 1
        for (t, c), n in act.items():
            if n >= 6:
                out["activ"].append([ds, rel, s, t, c, n, decks.get(s, "?")])

    # ---- value against outcome
    if winner and reason:
        w = int(winner.group(1))
        for s in agent_seats:
            vals = [(d["turn"], d["value"], d["id"]) for d in by_seat.get(s, []) if d["value"] is not None
                    and d["type"] not in ("mulligan", "play or draw", "bottom cards")]
            if not vals:
                continue
            last = vals[-1]
            won = s == w
            if won and last[1] <= 0.15:
                out["value"].append([ds, rel, s, "winner's last value low", last[0], f"{last[1]:.3f}", last[2], reason.group(1), decks.get(s)])
            if not won and last[1] >= 0.85:
                out["value"].append([ds, rel, s, "loser's last value high", last[0], f"{last[1]:.3f}", last[2], reason.group(1), decks.get(s)])
            # sure value, then the other result, with at least 3 decisions at >= .97 / <= .03
            hi = [v for v in vals if v[1] >= 0.97]
            lo = [v for v in vals if v[1] <= 0.03]
            if not won and len(hi) >= 3:
                out["value"].append([ds, rel, s, f"lost after {len(hi)} values >= .97", hi[0][0], f"{hi[0][1]:.3f}", hi[0][2], reason.group(1), decks.get(s)])
            if won and len(lo) >= 3:
                out["value"].append([ds, rel, s, f"won after {len(lo)} values <= .03", lo[0][0], f"{lo[0][1]:.3f}", lo[0][2], reason.group(1), decks.get(s)])

    # ---- skips
    for d in decisions:
        if d["skip"] or d["failed"]:
            out["skips"].append([ds, rel, d["id"], d["seat"], d["turn"], d["type"], d["skip"], d["failed"]])


HEAD = {
    "ends": "dataset game protocol matchup modes result reason turns decisions fallbacks rejections",
    "deleg": "dataset game decision seat turn type source prompt method candidates chosen",
    "reject": "dataset game decision seat turn type source decider rejected",
    "turns": "dataset game turn seat decisions deck",
    "repeats": "dataset game seat turn type source prompt run chosen last_decision",
    "activ": "dataset game seat turn ability count deck",
    "value": "dataset game seat kind turn value decision reason deck",
    "skips": "dataset game decision seat turn type skip failed",
}


def main():
    out_dir = sys.argv[1]
    os.makedirs(out_dir, exist_ok=True)
    out = {k: [] for k in HEAD}
    n = 0
    for root in sys.argv[2:]:
        root = os.path.abspath(root)
        parent = os.path.dirname(root)
        for dp, _, fs in os.walk(root):
            for fn in sorted(fs):
                if fn.endswith(".txt.gz"):
                    try:
                        scan_game(os.path.join(dp, fn), parent, out)
                    except Exception as e:  # keep going; report
                        print("FAILED", fn, e, file=sys.stderr)
                    n += 1
    for k, rows in out.items():
        with open(os.path.join(out_dir, k + ".tsv"), "w", encoding="utf-8") as f:
            f.write("\t".join(HEAD[k].split()) + "\n")
            for r in rows:
                f.write("\t".join(str(x) for x in r) + "\n")
    print(f"games {n}; " + ", ".join(f"{k} {len(v)}" for k, v in out.items()))


if __name__ == "__main__":
    main()
