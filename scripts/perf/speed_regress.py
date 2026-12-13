"""Row of the speed regression bench (docs/speed-regress.md) from one SearchReplay output, appended to the TSV and
compared with the baseline row. No third-party modules (runs with any python 3).

usage: speed_regress.py <SearchReplay output> <speed-regress.tsv> --build <label> [--vocab N] [--forge <jar sha>]
       [--others N] [--loaded] [--roots <name>] [--baseline] [--note <text>]
       speed_regress.py --compare <speed-regress.tsv>       (the last row against the baseline)
"""
import argparse
import datetime
import hashlib
import re
import sys

COLUMNS = ["date", "build", "baseline", "roots", "vocab", "forge_jar", "other_jobs", "searches", "simulations",
           "wall_s", "ms_per_decision", "ms_per_sim", "play_ms_per_sim", "thread_cpu_ms_per_sim",
           "process_cpu_ms_per_sim", "copy_ms_per_sim", "leaf_ms_per_sim", "observation_ms", "observations_per_sim",
           "gc_ms", "search_digest", "log", "note",
           # search health (2026-12-03 user decision B), standing columns after the note so older rows still read:
           # failure_rate and node_per_sim_share from every log; the depth columns from builds whose debug line has
           # depthHist (claude/gumbel-node-key, after 3de224a), empty before
           "failure_rate", "node_per_sim_share", "depth1_share", "depth_mean", "visits_per_depth"]
# headline numbers: a build 10% or more slower than the baseline on any of them is reported (lower is better)
HEADLINE = ["ms_per_decision", "ms_per_sim", "thread_cpu_ms_per_sim", "process_cpu_ms_per_sim", "copy_ms_per_sim",
            "observation_ms"]
SLOWER = 0.10
# a loaded row (measured beside other jobs: --loaded, or other_jobs > 0) is judged on thread CPU per simulation alone,
# 30% or more slower: load inflates wall times most but thread CPU too (2026-12-14: up to +100% on unchanged code with
# five or more other jobs), so a loaded flag only says "measure again on a quiet machine"
LOADED_HEADLINE = ["thread_cpu_ms_per_sim"]
LOADED_SLOWER = 0.30
LOADED_MARK = "[loaded]"


def loaded(row):
    return LOADED_MARK in row.get("note", "") or row.get("other_jobs", "") not in ("0", "")


def replay_problems(text):
    """Why a run did not search the whole root set: each root log must replay as recorded (follow mode plays the
    recorded answers, so none differs) and the shadow must match every decision without skipping a search. A root set
    of an older protocol stops replaying on a newer build (docs/speed-regress.md, "A new root set")."""
    logs = re.findall(r"^(\S+): decisions (\d+), answers different from the log (\d+)", text, re.M)
    shadows = re.findall(r"^  shadow: decisions (\d+) matched (\d+) after recovery \d+ searchSkipped (\d+)", text, re.M)
    if not logs or len(logs) != len(shadows):
        return ["no per-log replay summary (did SearchReplay finish every root log?)"]
    problems = []
    for (name, _, different), (decisions, matched, skipped) in zip(logs, shadows):
        if int(different) or int(matched) != int(decisions) or int(skipped):
            problems.append(f"{name}: answers different from the log {different}, shadow matched {matched} of "
                            f"{decisions} decisions, searches skipped {skipped}")
    return problems


def parse(path):
    text = open(path, encoding="utf-8", errors="replace").read()
    problems = replay_problems(text)
    if problems:
        raise SystemExit(f"{path}: the root set does not replay on this build, so its searches are not the bench's "
                         "searches; no row written. Make a root set for this protocol (docs/speed-regress.md, "
                         "\"A new root set\").\n  " + "\n  ".join(problems))
    timing = {}
    for line in text.splitlines():
        if line.startswith("timing "):
            for k, ms, n in re.findall(r" ([\w.]+)=(\d+)ms/(\d+)", line):
                timing[k] = (int(ms), int(n))
    obs = re.search(r"observation\.build=(\d+)ms/(\d+)", text)
    cpu = pcpu = 0
    digest = hashlib.sha256()
    searches = 0
    started = failed = node_per_sim = 0
    depth_searches = depth1 = 0
    depth_sum = depth_walks = 0
    reach = []   # reach[d]: walks of all searches that reached tree step d + 1
    for line in text.splitlines():
        m = re.match(r"search debug: (.*) ms=\d+ cpu=(\d+) pcpu=(\d+)", line)
        if m:
            searches += 1
            cpu += int(m.group(2))
            pcpu += int(m.group(3))
            # what the search computed (visits, root value, answer), without its times and the request's candidates;
            # the depth fields and q are left out too, so digests compare with rows from before they were printed
            # since 12-05 the line names the leaf network when a model is loaded; before, it printed the setting a run
            # without a model uses (forge-static in the bench): the digest keeps that text so rows still compare
            said = re.sub(r", leaf network(-boundary)?,", ", leaf forge-static,", m.group(1))
            digest.update(re.sub(r" (seed|depth|depthHist|q)=\S+", "", said).encode())
            h = health(m.group(1))
            if h:
                started += h["started"]
                failed += h["failed"]
                node_per_sim += h["node_per_sim"]
                if h["hist"] is not None:
                    hist = h["hist"]
                    depth_searches += 1
                    depth1 += max((d for d, n in enumerate(hist) if n), default=0) <= 1
                    depth_sum += sum(d * n for d, n in enumerate(hist))
                    depth_walks += sum(hist)
                    for d in range(1, len(hist)):
                        while len(reach) < d:
                            reach.append(0)
                        reach[d - 1] += sum(hist[d:])
    total = re.search(r"total ([\d.]+) s, gc (\d+) ms", text)
    if not searches or "search.simulation" not in timing:
        raise SystemExit(f"{path}: no searches (run with -Dmagicdosa.search.debug=true -Dmagicdosa.timing=true)")
    sims = timing["search.simulation"][1]
    dec_ms, dec_n = timing["search.decision"]
    row = {
        "searches": searches, "simulations": sims,
        "wall_s": float(total.group(1)) if total else "",
        "ms_per_decision": dec_ms / dec_n,
        "ms_per_sim": dec_ms / sims,                       # all in: copy, play and evaluation
        "play_ms_per_sim": timing["search.simulation"][0] / sims,
        "thread_cpu_ms_per_sim": cpu / sims,
        "process_cpu_ms_per_sim": pcpu / sims,
        "copy_ms_per_sim": timing.get("search.copy", (0, 0))[0] / sims,
        "leaf_ms_per_sim": (timing.get("search.leafNetwork", (0, 0))[0] + timing.get("search.boundaryValue", (0, 0))[0]) / sims,
        "observation_ms": int(obs.group(1)) / int(obs.group(2)) if obs and int(obs.group(2)) else "",
        "observations_per_sim": int(obs.group(2)) / sims if obs else "",
        "gc_ms": int(total.group(2)) if total else "",
        "search_digest": digest.hexdigest()[:12],
        "failure_rate": failed / started if started else "",
        "node_per_sim_share": node_per_sim / searches,
        "depth1_share": depth1 / depth_searches if depth_searches else "",
        "depth_mean": depth_sum / depth_walks if depth_walks else "",
        # mean walks per search reaching tree step 1, 2, 3, ... (the visits each depth gets), to the deepest reached
        "visits_per_depth": "/".join(f"{n / depth_searches:.1f}" for n in reach) if depth_searches else "",
    }
    return row


def health(line):
    """One search's health numbers from its debug line: simulations started (backed up, no sample, root mismatch,
    failed), those not backed up, whether every backed-up simulation made a node (nodes - 1 >= backed up: a tree that
    never grows, audit G5) and its depth histogram (walks by tree steps; None on builds that do not print it)."""
    m = re.search(r"backedUp=(\d+) noSample=(\d+) rootMismatch=(\d+) failures=(\d+) nodes=(\d+)", line)
    if not m:
        return None
    backed, no_sample, mismatch, failures, nodes = (int(x) for x in m.groups())
    h = re.search(r"depthHist=\[([\d,]*)\]", line)
    return {"started": backed + no_sample + mismatch + failures, "failed": no_sample + mismatch + failures,
            "node_per_sim": int(backed > 0 and nodes - 1 >= backed),
            "hist": [int(x) for x in h.group(1).split(",")] if h and h.group(1) else None}


def fmt(v):
    return f"{v:.3f}" if isinstance(v, float) else str(v)


def read(tsv):
    try:
        lines = open(tsv, encoding="utf-8").read().splitlines()
    except FileNotFoundError:
        return []
    rows = []
    for line in lines[1:]:
        if line and not line.startswith("#"):
            rows.append(dict(zip(COLUMNS, line.split("\t"))))
    return rows


def compare(rows):
    if not rows:
        return "no rows"
    last = rows[-1]
    base = [r for r in rows[:-1] if r["baseline"] == "1" and r["roots"] == last["roots"]]
    if last["baseline"] == "1" or not base:
        return f"{last['build']}: baseline row (nothing to compare)"
    b = base[-1]
    out = [f"{last['build']} against baseline {b['build']} ({b['date']}):"]
    slow = []
    heavy = loaded(last)
    judged, limit = (LOADED_HEADLINE, LOADED_SLOWER) if heavy else (HEADLINE, SLOWER)
    for k in HEADLINE:
        try:
            x, y = float(last[k]), float(b[k])
        except ValueError:
            out.append(f"  {k}: {last[k] or '-'} (baseline {b[k] or '-'})")
            continue
        d = x / y - 1 if y else 0.0
        mark = ("  SLOWER" if d >= limit else "") if k in judged else ("  (not judged: loaded)" if d >= SLOWER else "")
        out.append(f"  {k}: {x:.3f} vs {y:.3f} ({d:+.1%}){mark}")
        if mark == "  SLOWER":
            slow.append(k)
    out.append(f"  searches: {'same' if last['search_digest'] == b['search_digest'] else 'DIFFERENT'} results "
               f"(digest {last['search_digest']} vs {b['search_digest']})")
    if last["forge_jar"] != b["forge_jar"]:
        out.append(f"  Forge jar differs ({last['forge_jar']} vs {b['forge_jar']}): a Forge change may explain a difference")
    if heavy:
        out.append(f"  LOADED: {last['other_jobs'] or '?'} other java/python processes at the start; judged on thread CPU per "
                   f"simulation only, {LOADED_SLOWER:.0%} or more slower (load alone has doubled it on unchanged code)")
        out.append(("POSSIBLE REGRESSION (loaded): " + ", ".join(slow) + f" at least {LOADED_SLOWER:.0%} slower; measure "
                    "again on a quiet machine before looking for a cause")
                   if slow else f"loaded run: thread CPU per simulation within {LOADED_SLOWER:.0%}; the other numbers are not judged")
    else:
        out.append(("REGRESSION: " + ", ".join(slow) + f" at least {SLOWER:.0%} slower; find the cause at this step")
                   if slow else "no headline number 10% or more slower")
    return "\n".join(out)


def main(argv):
    p = argparse.ArgumentParser()
    p.add_argument("log", nargs="?")
    p.add_argument("tsv", nargs="?")
    p.add_argument("--compare")
    p.add_argument("--build")
    p.add_argument("--vocab", default="")
    p.add_argument("--forge", default="")
    p.add_argument("--others", default="")
    p.add_argument("--roots", default="roots-v1")
    p.add_argument("--baseline", action="store_true")
    p.add_argument("--loaded", action="store_true", help="measured beside other jobs: marks the note, thread CPU judged only")
    p.add_argument("--note", default="")
    a = p.parse_args(argv)
    if a.compare:
        print(compare(read(a.compare)))
        return
    row = parse(a.log)
    row.update({"date": datetime.datetime.now().strftime("%Y-%m-%d %H:%M"), "build": a.build,
                "baseline": "1" if a.baseline else "0", "roots": a.roots, "vocab": a.vocab, "forge_jar": a.forge,
                "other_jobs": a.others, "log": a.log,
                "note": ((LOADED_MARK + " ") if a.loaded else "") + a.note.replace("\t", " ")})
    new = not read(a.tsv) and not _exists(a.tsv)
    with open(a.tsv, "a", encoding="utf-8") as f:
        if new:
            f.write("\t".join(COLUMNS) + "\n")
        f.write("\t".join(fmt(row[c]) for c in COLUMNS) + "\n")
    print(compare(read(a.tsv)))


def _exists(path):
    try:
        open(path).close()
        return True
    except FileNotFoundError:
        return False


if __name__ == "__main__":
    main(sys.argv[1:])
