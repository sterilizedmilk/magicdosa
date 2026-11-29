"""SPRT verdict of a gate run from its match lines ("match <id>: ... games won <A> <n>, <B> <n>"). Usage:
  sprt_status.py <run dir> <gate kind> [--write]
Chunked runs (c<first match>/summary.txt, retries r<match>.<try>/summary.txt, see sprt-gate.sh) are read in
match-index order over the contiguous finished prefix, so the stopping point does not depend on which worker finished
first; matches listed in <run dir>/excluded.txt (failed twice) are skipped in that prefix and counted on the
"excluded matches" line. sprt_status.py --missing <run dir> prints the matches that failed inside a finished chunk and
are neither retried nor excluded. Unit runs
(n<i>/summary.txt, fixed matches per unit) are read interleaved by match index (n0 m0, n1 m0, ..., n0 m1, ...) as a
stand-in for parallel completion order (dry runs on finished logs). sprt_status.py --max-matches <kind> prints the
most matches a run of that kind can need (its seed range). Prints the verdict line and, for a unit run, the
matches read at the stop. --write also writes <run dir>/sprt.txt. Exit code: 0 decided, 3 still running."""
import glob
import os
import re
import sys

try:
    from magicdosa import sprt
except ImportError:  # the installed checkout predates sprt.py: use this checkout's python/
    for name in [k for k in sys.modules if k == "magicdosa" or k.startswith("magicdosa.")]:
        del sys.modules[name]
    sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "python"))
    from magicdosa import sprt

# The match index is the number after the prefix's last "-" (or after a prefix without digits: "h12").
MATCH = re.compile(r"^match ((?:\S*-)|[^\d\s]*)(\d+): .*games won \S+ (\d+), \S+ (\d+)\s*$")


def matches_of(path):
    out = {}
    if not os.path.exists(path):
        return out
    for line in open(path, encoding="utf-8", errors="replace"):
        m = MATCH.match(line)
        if m:
            out[int(m.group(2))] = (int(m.group(3)), int(m.group(4)))
    return out


def excluded_of(root):
    """Matches given up on (<run dir>/excluded.txt, one "<match> <reason>" per line), match -> reason."""
    out = {}
    path = os.path.join(root, "excluded.txt")
    if os.path.exists(path):
        for line in open(path, encoding="utf-8", errors="replace"):
            parts = line.strip().split(" ", 1)
            if parts and parts[0].isdigit():
                out[int(parts[0])] = parts[1] if len(parts) > 1 else ""
    return out


def chunk_state(root):
    """State of a chunked run: (results in match order up to the first gap, skipping excluded matches; finished count;
    missing matches; excluded matches). A chunk c<first> plays the matches its c<first>.range file names
    ("<first> <count>"); a match of a finished chunk (summary.txt) without a match line failed inside the runner
    (agent-core crash) and is missing until a retry r<match>.<try>/ has its line or it is excluded."""
    done, attempted = {}, set()
    for d in glob.glob(os.path.join(root, "*")):
        name = os.path.basename(d)
        if not (re.fullmatch(r"c\d+|r\d+\.\d+", name) and os.path.isdir(d)):
            continue
        summary = os.path.join(d, "summary.txt")
        if not os.path.exists(summary):
            continue
        done.update(matches_of(summary))
        rng = os.path.join(root, name + ".range")
        if name.startswith("c") and os.path.exists(rng):
            first, count = (int(x) for x in open(rng).read().split()[:2])
            attempted.update(range(first, first + count))
    excluded = excluded_of(root)
    missing = sorted(attempted - set(done) - set(excluded))
    out, j = [], 0
    while j in done or j in excluded:
        if j in done:
            out.append(done[j])
        j += 1
    return out, len(done), missing, excluded


def unit_results(root):
    units = [matches_of(f) for f in sorted(glob.glob(os.path.join(root, "n[0-9]*", "summary.txt")))]
    out = []
    for m in range(max((max(u) + 1 for u in units if u), default=0)):
        out += [u[m] for u in units if m in u]
    return out


def main():
    if sys.argv[1] == "--max-matches":  # most matches a run of this kind can need (every match >= 2 games)
        print(sprt.Settings.of(sys.argv[2]).cap_games // 2)
        return
    if sys.argv[1] == "--missing":  # matches of finished chunks with no result, not excluded
        print(" ".join(str(j) for j in chunk_state(sys.argv[2])[2]))
        return
    root, kind = sys.argv[1], sys.argv[2]
    s = sprt.Settings.of(kind)
    chunked = bool(glob.glob(os.path.join(root, "c[0-9]*")))
    missing, excluded = [], {}
    if chunked:
        results, finished, missing, excluded = chunk_state(root)
    else:
        results = unit_results(root)
        finished = len(results)
    v = sprt.run(results, s)
    lines = [v.line(),
             f"gate kind {kind}: p0 {s.p0}, p1 {s.p1}, alpha {s.alpha}, beta {s.beta}, cap {s.cap_games} games, "
             f"unit {s.unit}, draws {s.draw}; read {v.stopped_at} of {len(results)} matches in order "
             f"({finished} finished)"]
    if chunked:
        lines.append(f"excluded matches: {len(excluded)}"
                     + "".join(f"; {j} {r}" for j, r in sorted(excluded.items()))
                     + f"; missing (failed, awaiting retry): {' '.join(map(str, missing)) or 'none'}")
    print("\n".join(lines))
    if "--write" in sys.argv:
        with open(os.path.join(root, "sprt.txt"), "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
    sys.exit(3 if v.result == "running" else 0)


if __name__ == "__main__":
    main()
