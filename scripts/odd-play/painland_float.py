"""Painful mana abilities (City of Brass) taken at a priority decision: was anything cast or activated with that mana
before the seat's next pass? LogText renderings; odd-play audit 2026-12-17; observation only.
python painland_float.py TXT_ROOT..."""
import collections, gzip, os, re, sys
dec = re.compile(r"^\s*> D(\d+) P(\d) (\w[\w ]*)")
chosen = re.compile(r"^\s+\* \d+ (.*?)(?:\s{2,}visits .*)?$")
PAIN = "mana ability City of Brass"
stat = collections.Counter(); life = collections.Counter(); examples = []
for root in sys.argv[1:]:
    for dp, _, fs in os.walk(root):
        for fn in fs:
            if not fn.endswith(".txt.gz"):
                continue
            L = gzip.open(os.path.join(dp, fn), "rt", encoding="utf-8", errors="replace").read().split("\n")
            ds = []  # (seat, type, chosen label, id)
            cur = None
            for l in L:
                m = dec.match(l)
                if m:
                    cur = [int(m.group(2)), m.group(3).strip(), None, int(m.group(1))]; ds.append(cur); continue
                if cur is not None and cur[2] is None:
                    c = chosen.match(l)
                    if c:
                        cur[2] = c.group(1)
            for i, (seat, typ, ch, did) in enumerate(ds):
                if typ != "priority" or not ch or not ch.startswith(PAIN):
                    continue
                used = None
                for s2, t2, c2, _ in ds[i + 1:]:
                    if s2 != seat:
                        continue
                    if t2 == "priority" and c2 and (c2.startswith("cast") or c2.startswith("activate") or c2.startswith("play")):
                        used = True; break
                    if t2 == "priority" and c2 == "pass":
                        used = False; break
                    if t2 in ("target", "choose option", "choose cards", "mana payment"):
                        continue
                k = "used" if used else ("passed unused" if used is False else "unknown")
                stat[k] += 1
                if used is False and len(examples) < 15:
                    examples.append(f"{fn} D{did} P{seat}")
print(dict(stat))
print("examples:", *examples, sep="\n  ")
