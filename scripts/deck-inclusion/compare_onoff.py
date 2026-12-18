"""deck-inclusion 12-18: compare SearchReplay runs with the deck redraw off and on (replay-onoff.sh output).

Per log: roots searched, roots whose answer differs, roots with more than one candidate, the deal cost
(timing search.copy ms per determinization), simulation cost (search.simulation), the redraw counts, the root
observation check, and the noise baseline (off against off with another seed salt, when a *-salt.log exists).
Usage: python compare_onoff.py <out dir>
"""
import glob
import os
import re
import sys

DEBUG = re.compile(r"^search debug: decision (\d+) (\S+) .*? answer=(\[[^\]]*\])")
CANDS = re.compile(r" \| \[(\d+)\]")
TIMING = re.compile(r"(search\.(?:copy|simulation|decision))=(\d+)ms/(\d+)")
ROOTOBS = re.compile(r"root observations checked=(\d+) different=(\d+)")
REDRAW = re.compile(r"deal: deck redraw(, sideboard cards drawn in)? = (\d+)")


def parse(path):
    answers, multi, timing, rootobs, redraw = {}, set(), {}, None, {}
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = DEBUG.match(line)
            if m:
                key = (int(m.group(1)), m.group(2))
                answers.setdefault(key, []).append(m.group(3))
                if len(CANDS.findall(line)) > 1:
                    multi.add(key)
                continue
            if line.startswith("timing"):
                for k, ms, n in TIMING.findall(line):
                    timing[k] = (int(ms), int(n))
            m = ROOTOBS.search(line)
            if m:
                rootobs = (int(m.group(1)), int(m.group(2)))
            for side, n in REDRAW.findall(line):
                redraw["in" if side else "deals"] = int(n)
    return answers, multi, timing, rootobs, redraw


def main(out):
    tot = dict(roots=0, multi=0, diff=0, diff_multi=0, salt_roots=0, salt_diff=0, salt_multi=0)
    cost = {"off": [0, 0, 0, 0], "on": [0, 0, 0, 0]}
    print("log | roots | multi | differ (multi) | copy ms/det off->on | sim ms off->on | redraw deals / sideboard in"
          " | rootobs on (checked, different) | off vs other seed differ")
    for off in sorted(glob.glob(os.path.join(out, "*-off.log"))):
        on = off[:-len("off.log")] + "on.log"
        if not os.path.exists(on):
            continue
        a0, m0, t0, _, _ = parse(off)
        a1, m1, t1, r1, d1 = parse(on)
        keys = sorted(set(a0) & set(a1))
        diff = [k for k in keys if a0[k] != a1[k]]
        dm = [k for k in diff if k in m0]
        tot["roots"] += len(keys)
        tot["multi"] += len([k for k in keys if k in m0])
        tot["diff"] += len(diff)
        tot["diff_multi"] += len(dm)
        salt = off[:-len("off.log")] + "salt.log"
        salt_txt = "-"
        if os.path.exists(salt):
            a2 = parse(salt)[0]
            ks = sorted(set(a0) & set(a2))
            sd = [k for k in ks if a0[k] != a2[k]]
            tot["salt_roots"] += len(ks)
            tot["salt_diff"] += len(sd)
            tot["salt_multi"] += len([k for k in sd if k in m0])
            salt_txt = "%d/%d" % (len(sd), len(ks))
        row = []
        for mode, t in (("off", t0), ("on", t1)):
            c = t.get("search.copy", (0, 0))
            s = t.get("search.simulation", (0, 0))
            cost[mode][0] += c[0]
            cost[mode][1] += c[1]
            cost[mode][2] += s[0]
            cost[mode][3] += s[1]
            row.append((c[0] / max(1, c[1]), s[0] / max(1, s[1])))
        print("%s | %d | %d | %d (%d) | %.1f->%.1f | %.1f->%.1f | %s / %s | %s | %s" % (
            os.path.basename(off)[:-8], len(keys), len([k for k in keys if k in m0]), len(diff), len(dm),
            row[0][0], row[1][0], row[0][1], row[1][1], d1.get("deals", 0), d1.get("in", 0), r1, salt_txt))
    print("total roots %(roots)d, with more than one candidate %(multi)d, answers differ %(diff)d (%(diff_multi)d of the multi)"
          % tot)
    print("noise baseline: off vs off with another seed salt, %(salt_diff)d of %(salt_roots)d roots differ"
          " (%(salt_multi)d of them multi)" % tot)
    for mode in ("off", "on"):
        c = cost[mode]
        print("%s: search.copy %.2f ms/determinization (%d), search.simulation %.2f ms (%d)" % (
            mode, c[0] / max(1, c[1]), c[1], c[2] / max(1, c[3]), c[3]))


if __name__ == "__main__":
    main(sys.argv[1])
