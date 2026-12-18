"""Cumulative progress of the league (user directive 2026-11-29 item 8): one row per generation with its win rates
against plain Forge AI and FlatMC Forge AI, their Elo conversion, cumulative compute time (self-play / training /
evaluation) and whether it was promoted, plus a cumulative compute time vs Elo graph.

    python -m magicdosa.league_report <league root> [--runs E:/magicdosa-runs/league-runs]

Writes <root>/progress.md and <root>/progress.html (inline SVG, no external files). Rerun after every generation.

Compute time, in core-seconds:
- self-play and evaluation: summary_seconds of every runner summary.txt under the runs. A "process cpu" line when
  the runner writes one; otherwise the "throughput: <s> s" wall time times the games played at once (the stated
  concurrency, or loop.parallel.threads in threads mode; one game at a time in processes mode). Self-play runs
  are the league's add-selfplay records, counted toward the next generation registered after them; evaluation runs
  are the generation's promotion, benchmark, cycle and phase-4 gate runs.
- training: the finetune log (register --train-log): the last elapsed_s times the torch threads it ran with
  (an upper bound on its CPU time).
Elo: 400 log10(p / (1 - p)) of the match score p against that opponent (p clamped to [0.01, 0.99]); the opponent is 0.
"""
from __future__ import annotations

import argparse
import glob
import html
import json
import math
import os
import re
from pathlib import Path
from typing import Dict, List, Optional

from . import curse, league

THROUGHPUT = re.compile(r"^throughput: ([\d.]+) s,", re.M)
# concurrency the runner states on its throughput line ("1 match at a time on 1 thread", "8 matches at a time on 8
# threads") and process CPU time when the runner reports it ("process cpu: <s> s", runner JVM plus its agent-cores)
CONCURRENT = re.compile(r"(\d+) match(?:es)? at a time", re.M)
PROCESS_CPU = re.compile(r"^process cpu: ([\d.]+) s", re.M)
MATCH_LINE = re.compile(r"^match \S+: ", re.M)


def summary_seconds(text: str, threads: int = 1) -> float:
    """Core-seconds of one runner summary (direction A8). Process CPU time when the summary has it. Otherwise the
    wall-clock throughput seconds times the games played at once: the concurrency the throughput line states, or, when
    it states one match at a time but the run used threads mode (`threads` > 1, loop.parallel.mode), the smaller of
    `threads` and the matches the summary lists. Wall time alone counts one busy core and undercounts threads mode by
    about the thread count."""
    m = PROCESS_CPU.search(text)
    if m:
        return float(m.group(1))
    m = THROUGHPUT.search(text)
    if not m:
        return 0.0
    c = CONCURRENT.search(text)
    stated = int(c.group(1)) if c else 1
    if stated <= 1 and threads > 1:
        stated = max(1, min(threads, len(MATCH_LINE.findall(text)) or threads))
    return float(m.group(1)) * stated


def run_seconds(run_dir: str | Path, threads: int = 1) -> float:
    """Sum of the core-seconds (summary_seconds) of every summary.txt under a run folder."""
    total = 0.0
    for f in glob.glob(os.path.join(str(run_dir), "**", "summary.txt"), recursive=True):
        total += summary_seconds(Path(f).read_text(encoding="utf-8", errors="replace"), threads)
    return total


def loop_threads(lg: league.League) -> int:
    """Games played at once per runner JVM in this league's loop: loop.parallel.threads in threads mode, else 1."""
    par = (lg.config.get("loop") or {}).get("parallel") or {}
    return int(par.get("threads", 1)) if par.get("mode") == "threads" else 1


def training_seconds(log: Optional[str]) -> float:
    """Core-seconds of a finetune run: last elapsed_s x threads from its log.jsonl."""
    if not log or not Path(log).exists():
        return 0.0
    elapsed, threads = 0.0, 1
    for line in Path(log).read_text(encoding="utf-8").splitlines():
        e = json.loads(line)
        if e.get("event") == "start":
            threads = int(e.get("args", {}).get("threads", 1))
        elapsed = max(elapsed, float(e.get("elapsed_s", 0) or 0))
    return elapsed * threads


def elo(p: Optional[float]) -> Optional[float]:
    if p is None:
        return None
    p = min(0.99, max(0.01, p))
    return 400 * math.log10(p / (1 - p))


def _score(lg: league.League, run_dir: Path) -> Optional[Dict]:
    if not run_dir.exists():
        return None
    results, _ = league.run_results(lg, run_dir)
    return league.cell_score(results) if results else None


def rows(lg: league.League, runs: str | Path) -> List[Dict]:
    runs = Path(runs)
    gens = list(lg.state["generations"])
    selfplay = lg.state.get("selfplay", [])
    # self-play runs recorded before each registration (event order; selfplay entries are in the same order)
    before: Dict[str, List[str]] = {}
    pending: List[str] = []
    k = 0
    for e in lg.state["events"]:
        if e["event"] == "selfplay" and k < len(selfplay):
            pending += selfplay[k]["runs"]
            k += 1
        elif e["event"] == "registered":
            before[e["name"]], pending = pending, []
    out, cum = [], {"selfplay": 0.0, "training": 0.0, "evaluation": 0.0}
    threads = loop_threads(lg)
    for g in gens:
        info = lg.state["generations"][g]
        meta_f = lg.gen_dir(g) / "meta.json"
        meta = json.loads(meta_f.read_text(encoding="utf-8")) if meta_f.exists() else {}
        sp = sum(run_seconds(r, threads) for r in before.get(g, []))
        tr = training_seconds(meta.get("training_log"))
        ev = sum(run_seconds(runs / league.run_name(g, w), threads) for w in _eval_runs(lg, g))
        cum = {"selfplay": cum["selfplay"] + sp, "training": cum["training"] + tr, "evaluation": cum["evaluation"] + ev}
        plain = _score(lg, runs / league.run_name(g, "bench-forge-ai-search"))
        net = _score(lg, runs / league.run_name(g, "gate-net-net-argmax"))
        flat = _score(lg, runs / league.run_name(g, "gate-search-search"))
        out.append({"generation": g, "status": info["status"],
                    "promoted": any(e["event"] in ("promoted", "bootstrap") and e["name"] == g for e in lg.state["events"]),
                    "plain": plain, "net_plain": net, "flatmc": flat,
                    "elo_plain": elo(plain["score"]) if plain else None, "elo_flatmc": elo(flat["score"]) if flat else None,
                    "seconds": {"selfplay": sp, "training": tr, "evaluation": ev}, "cumulative": dict(cum)})
    return out


def _eval_runs(lg: league.League, g: str) -> List[str]:
    names = ["promote"] + [f"bench-{o}-{m}" for o in lg.config["benchmark"]["opponents"]
                           for m in lg.config["benchmark"]["modes"]]
    names += [f"cycle-{o}" for o, _ in league.cycle_opponents(lg, g)]
    names += [f"gate-{k}-{m}" for k, c in lg.config["phase4_gates"].items() if isinstance(c, dict) and "mode" in c
              for m in [c["mode"]] + c.get("report_only", [])]
    return names


def _pct(c: Optional[Dict]) -> str:
    return "-" if not c else f"{100 * c['score']:.1f}% ({c['matches']})"


def _elo(x: Optional[float]) -> str:
    return "-" if x is None else f"{x:+.0f}"


def _h(s: float) -> str:
    return f"{s / 3600:.1f}"


def markdown(rs: List[Dict]) -> str:
    lines = ["# League progress", "",
             "Match scores (matches) of the search agent vs plain Forge AI (benchmark cell forge-ai/search), the network "
             "alone vs plain Forge AI (phase-4 gate a) and search 1x vs FlatMC Forge AI (gate b); Elo against that "
             "opponent; cumulative compute hours (self-play / training / evaluation; how they are counted: "
             "magicdosa/league_report.py).", "",
             "| generation | status | promoted | vs Forge AI | Elo | net vs Forge AI | vs FlatMC | Elo | "
             "self-play h | training h | evaluation h | total h |",
             "| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for r in rs:
        c = r["cumulative"]
        lines.append(f"| {r['generation']} | {r['status']} | {'yes' if r['promoted'] else 'no'} | {_pct(r['plain'])} | "
                     f"{_elo(r['elo_plain'])} | {_pct(r['net_plain'])} | {_pct(r['flatmc'])} | {_elo(r['elo_flatmc'])} | "
                     f"{_h(c['selfplay'])} | {_h(c['training'])} | {_h(c['evaluation'])} | {_h(sum(c.values()))} |")
    return "\n".join(lines) + "\n"


def budget_markdown(lg: league.League) -> str:
    """Budget randomization per deck (2026-12-07): on or off (league.json budget_random.on, set by hand), its p / f
    once chosen, and the latest per-deck reference cell (network alone vs plain Forge AI, same deck), which is a
    reference only: nothing turns on from it."""
    on = league.budget_on(lg)
    cfg = lg.config["budget_random"]
    ref = latest_deck_cells(lg)
    lines = ["", "## Budget randomization per deck", "",
             "Every deck is on the full budget until it is turned on by hand (league.json `budget_random.on`); "
             "self-play randomizes only the seat whose deck is on, once its p / f are set. The network-alone cell "
             "against plain Forge AI is a reference only: no alarm, no judgement, it turns nothing on.", "",
             "| deck | state | p / f | network alone vs Forge AI (reference) |", "| --- | --- | --- | --- |"]
    for deck in cfg["decks"]:
        pf = league.deck_settings(lg, deck)
        pf_text = "-" if pf is None else f"{pf[0]:g} / {pf[1]:g}"
        if deck not in on:
            state = "off"
        else:
            state = "on" if pf is not None else "on (p / f not set: full budget until the ratio measurement)"
        r = ref.get(deck)
        r_text = "-" if r is None else f"{r[0]} {100 * r[1]['score']:.1f}% ({r[1]['matches']} matches)"
        lines.append(f"| {deck} | {state} | {pf_text} | {r_text} |")
    return "\n".join(lines) + "\n"


def latest_deck_cells(lg: league.League) -> dict:
    """deck -> (generation, cell) of the latest registered generation whose benchmark.json has a finished cell for
    that deck with matches."""
    out = {}
    for g in reversed(list(lg.state.get("generations", []))):
        f = lg.gen_dir(g) / "benchmark.json"
        if not f.exists():
            continue
        for deck, c in json.loads(f.read_text(encoding="utf-8")).get("deck_cells", {}).items():
            if deck not in out and c and c.get("finished") and c.get("matches"):
                out[deck] = (g, c)
    return out


def matchup_markdown(lg: league.League) -> str:
    """Self-play by matchup (2026-12-07, multi-deck self-play): per recorded self-play entry (the champion that
    played it) and matchup, matches, games, the seat-0 game win rate (deck0 sits in seat 0) and, in a cross pair, the
    first deck's (name order) game win rate over both seatings. Read from the units' summaries."""
    lines = ["", "## Self-play by matchup", "",
             "Seat 0 rate: games won by the deck in seat 0. First deck rate (cross pairs): games won by the first "
             "deck of the matchup over both seatings (draws count against it).", "",
             "| played by | matchup | matches | games | seat 0 rate | first deck rate |",
             "| --- | --- | ---: | ---: | ---: | ---: |"]
    n = 0
    for e in lg.state.get("selfplay", []):
        for k, m in sorted(league.selfplay_matchups(e["runs"]).items()):
            first = "-" if m["first_rate"] is None else f"{100 * m['first_rate']:.1f}%"
            lines.append(f"| {e['generation']} | {k.replace('|', ' vs ')} | {m['matches']} | {m['games']} | "
                         f"{100 * m['seat0_rate']:.1f}% | {first} |")
            n += 1
    if not n:
        lines.append("| - | - | - | - | - | - |")
    return "\n".join(lines) + "\n"


def svg(rs: List[Dict], w: int = 640, h: int = 360) -> str:
    pts = [(sum(r["cumulative"].values()) / 3600, r[k], r["generation"], r["promoted"], k)
           for r in rs for k in ("elo_plain", "elo_flatmc") if r[k] is not None]
    pad = 48
    xmax = max([p[0] for p in pts] + [1e-9])
    ys = [p[1] for p in pts] or [0.0]
    ylo, yhi = min(ys + [0.0]) - 50, max(ys + [0.0]) + 50

    def X(x):
        return pad + (w - 2 * pad) * x / xmax

    def Y(y):
        return h - pad - (h - 2 * pad) * (y - ylo) / (yhi - ylo)

    parts = [f'<svg viewBox="0 0 {w} {h}" width="100%" role="img" aria-label="cumulative compute hours vs Elo">',
             f'<line x1="{pad}" y1="{h - pad}" x2="{w - pad}" y2="{h - pad}" class="axis"/>',
             f'<line x1="{pad}" y1="{pad}" x2="{pad}" y2="{h - pad}" class="axis"/>',
             f'<line x1="{pad}" y1="{Y(0):.1f}" x2="{w - pad}" y2="{Y(0):.1f}" class="zero"/>',
             f'<text x="{w / 2}" y="{h - 10}" class="label" text-anchor="middle">cumulative compute hours</text>',
             f'<text x="14" y="{h / 2}" class="label" transform="rotate(-90 14 {h / 2})" text-anchor="middle">Elo vs opponent</text>',
             f'<text x="{pad - 6}" y="{Y(yhi - 50):.1f}" class="tick" text-anchor="end">{yhi - 50:+.0f}</text>',
             f'<text x="{pad - 6}" y="{Y(ylo + 50):.1f}" class="tick" text-anchor="end">{ylo + 50:+.0f}</text>',
             f'<text x="{w - pad}" y="{h - pad + 16}" class="tick" text-anchor="end">{xmax:.1f}</text>']
    for k, cls in (("elo_plain", "plain"), ("elo_flatmc", "flat")):
        line = [(X(x), Y(y)) for x, y, _, _, kk in pts if kk == k]
        if len(line) > 1:
            parts.append(f'<polyline class="{cls}" fill="none" points="'
                         + " ".join(f"{a:.1f},{b:.1f}" for a, b in line) + '"/>')
    for x, y, g, promoted, k in pts:
        cls = "plain" if k == "elo_plain" else "flat"
        fill = "" if promoted else ' fill-opacity="0"'
        parts.append(f'<circle class="{cls} dot" cx="{X(x):.1f}" cy="{Y(y):.1f}" r="4"{fill}>'
                     f'<title>{html.escape(g)}: {y:+.0f} Elo at {x:.1f} h</title></circle>')
    parts.append("</svg>")
    return "\n".join(parts)


def page(rs: List[Dict]) -> str:
    return f"""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>League progress</title><style>
:root{{--bg:#fff;--fg:#1d1d1f;--muted:#6b6b70;--a:#2f6fd0;--b:#c2571a}}
@media (prefers-color-scheme:dark){{:root{{--bg:#16171a;--fg:#ececef;--muted:#9a9aa2;--a:#6ea2ff;--b:#f0904f}}}}
body{{background:var(--bg);color:var(--fg);font:14px system-ui,sans-serif;margin:16px;max-width:900px}}
.axis{{stroke:var(--muted)}} .zero{{stroke:var(--muted);stroke-dasharray:3 3}} .label,.tick{{fill:var(--muted);font-size:11px}}
.plain{{stroke:var(--a);fill:var(--a)}} .flat{{stroke:var(--b);fill:var(--b)}} polyline{{stroke-width:1.5}} .dot{{stroke-width:1.5}}
.key span{{margin-right:16px}} .key i{{display:inline-block;width:10px;height:10px;border-radius:5px;margin-right:4px}}
table{{border-collapse:collapse;font-size:12px}} td,th{{padding:3px 8px;border-bottom:1px solid var(--muted);text-align:right}}
td:first-child,th:first-child{{text-align:left}} .wrap{{overflow-x:auto}}
</style></head><body><h1>League progress</h1>
<p class="key"><span><i style="background:var(--a)"></i>vs plain Forge AI</span><span><i style="background:var(--b)"></i>vs FlatMC Forge AI</span>
<span>filled: promoted, hollow: not promoted</span></p>
{svg(rs)}
<div class="wrap">{_table_html(rs)}</div></body></html>
"""


def _table_html(rs: List[Dict]) -> str:
    head = ["generation", "status", "promoted", "vs Forge AI", "Elo", "net vs Forge AI", "vs FlatMC", "Elo",
            "self-play h", "training h", "evaluation h", "total h"]
    body = []
    for r in rs:
        c = r["cumulative"]
        cells = [r["generation"], r["status"], "yes" if r["promoted"] else "no", _pct(r["plain"]), _elo(r["elo_plain"]),
                 _pct(r["net_plain"]), _pct(r["flatmc"]), _elo(r["elo_flatmc"]), _h(c["selfplay"]), _h(c["training"]),
                 _h(c["evaluation"]), _h(sum(c.values()))]
        body.append("<tr>" + "".join(f"<td>{html.escape(str(x))}</td>" for x in cells) + "</tr>")
    return ("<table><tr>" + "".join(f"<th>{x}</th>" for x in head) + "</tr>" + "".join(body) + "</table>")


def pregame_section(lg: league.League) -> str:
    """The mulligan table (pregame_metrics, generations/<name>/pregame.json) for progress.md; empty without one."""
    from . import pregame_metrics as pm
    gens = [(g, json.loads((lg.gen_dir(g) / "pregame.json").read_text(encoding="utf-8")))
            for g in lg.state["generations"] if (lg.gen_dir(g) / "pregame.json").exists()]
    if not gens:
        return ""
    return "\n".join(["", "## Mulligan", "", pm.INTRO, ""] + pm.HEADER + pm.trend_rows(gens)) + "\n"


def calibration_section(lg: league.League, runs: str | Path) -> str:
    """Value calibration per matchup of each generation's evaluation runs (value_calibration, audit-1214 L6): the
    rows of league-<generation>-* runs whose leaf model is that generation's (its model.onnx SHA-256 prefix), so a run
    with two model sides counts only the generation's. Cached in <gen dir>/value-calibration.json and recomputed when
    the number of shard files changes. Empty when no generation has such rows."""
    from . import value_calibration as vc
    out = []
    for g in lg.state["generations"]:
        onnx = lg.model(g)
        if not onnx.exists():
            continue
        dirs = sorted(glob.glob(os.path.join(str(runs), league.run_name(g, "*"))))
        files = vc.shard_files(dirs)
        cache = lg.gen_dir(g) / "value-calibration.json"
        cached = json.loads(cache.read_text(encoding="utf-8")) if cache.exists() else {}
        if cached.get("files") != len(files):
            sha = vc.model_sha(onnx)
            cached = {"files": len(files), "model_sha": sha, "calibration": vc.calibrate(files, sha)}
            cache.write_text(json.dumps(cached, indent=1), encoding="utf-8")
        out += vc.rows_md(cached["calibration"], prefix=f"{g}: ")
    if not out:
        return ""
    return "\n".join(["", "## Value calibration", "",
                      "The network's root value (shard search_root_value = SearchRun.root_estimate, the value the "
                      "completed-Q target also uses) against the game result, on the first step of every searched "
                      "decision of the generation's evaluation runs (league-<generation>-*), per matchup. ECE: 10 "
                      "value bins, weighted by rows. Last column: games in which the value reached 0.9, and how many "
                      "of them were won. Observation only (python/magicdosa/value_calibration.py).", "",
                      vc.HEADER[0].replace("| matchup |", "| generation: matchup |"), vc.HEADER[1]] + out) + "\n"


def write(root: str | Path, runs: str | Path) -> List[Dict]:
    lg = league.League(root)
    rs = rows(lg, runs)
    from . import search_health
    health = search_health.markdown(lg.state.get("search_health", {}),
                                    lg.state.get("search_health_baseline")) if lg.state.get("search_health") else ""
    (lg.root / "progress.md").write_text(markdown(rs) + pregame_section(lg) + calibration_section(lg, runs) + budget_markdown(lg)
                                       + matchup_markdown(lg) + curse.markdown(lg) + ("\n" + health if health else ""),
                                       encoding="utf-8")
    (lg.root / "progress.html").write_text(page(rs), encoding="utf-8")
    return rs


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(prog="magicdosa.league_report")
    ap.add_argument("root")
    ap.add_argument("--runs", default="E:/magicdosa-runs/league-runs")
    a = ap.parse_args(argv)
    rs = write(a.root, a.runs)
    print(f"{len(rs)} generations: {Path(a.root) / 'progress.md'}, {Path(a.root) / 'progress.html'}")


if __name__ == "__main__":
    main()
