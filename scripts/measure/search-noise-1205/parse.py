"""Search-noise study 2026-12-05: parse LogText output of runs M and F into searched root decisions.

Measurement only. Each searched decision: candidates with N, Q, prior logit, chosen mark, the search settings needed
to recompute the Gumbel final pick (IsMcts.Halving.best: argmax over the last round's survivors of
logit + sigma(q_tilde), sigma over every root edge, arm members as unvisited edges completed with v_mix).
"""
import json
import math
import os
import re
import sys

DEC = re.compile(r'^\s+> D(\d+) P(\d) (.*?)\s+\[(.*)\]\s*$')
SEARCH = re.compile(r'^\s+search nodes=')
CAND = re.compile(r'^\s+(\*\s+)?(?:(\d+) )?(.*?)\s+visits (\d+)\s+mean_value (\S+)\s+prior (\S+)\s*$')
CHOOSE = re.compile(r'^\s+P(\d) chooses \(choose cards\) for ([^#:]+)(?:#\d+)?: ability 1#\d+: (.*?)\s+"chooseSingleCardForZoneChange"')
FETCHES = ('Arid Mesa', 'Scalding Tarn', 'Bloodstained Mire', 'Flooded Strand', 'Polluted Delta', 'Wooded Foothills',
           'Windswept Heath', 'Marsh Flats', 'Misty Rainforest', 'Verdant Catacombs', 'Prismatic Vista', 'Fabled Passage')


def kv(line):
    out = {}
    for tok in line.split(';')[0].split():
        if '=' in tok:
            k, v = tok.split('=', 1)
            out[k] = v
    return out


def parse(path):
    lines = open(path, encoding='utf-8').read().splitlines()
    name = os.path.basename(path)[:-4]
    run = name.split('-')[0]
    seats = {}
    for l in lines[:8]:
        m = re.match(r'^P(\d): (.*?)  (\S+)', l)
        if m:
            seats[int(m.group(1))] = l
    decisions, chooses = [], []
    i = 0
    cur = None
    while i < len(lines):
        l = lines[i]
        m = DEC.match(l)
        if m:
            cur = dict(game=name, run=run, id=int(m.group(1)), seat=int(m.group(2)), what=m.group(3),
                       decider=m.group(4))
            if i + 1 < len(lines) and SEARCH.match(lines[i + 1]):
                p = kv(lines[i + 1])
                cur['search'] = p
                cands = []
                j = i + 2
                while j < len(lines):
                    c = CAND.match(lines[j])
                    if not c:
                        break
                    q = c.group(5)
                    cands.append(dict(chosen=bool(c.group(1)), idx=c.group(2), label=c.group(3).strip(),
                                      n=int(c.group(4)), q=float(q) if q not in ('-', 'null') else float('nan'),
                                      prior=float(c.group(6))))
                    j += 1
                cur['cands'] = cands
                decisions.append(cur)
                i = j
                continue
            i += 1
            continue
        c = CHOOSE.match(l)
        if c and c.group(2).strip() in FETCHES:
            # the decision just before, if it is this seat's fetch choice
            searched = (cur is not None and cur['seat'] == int(c.group(1)) and 'choose cards for ' + c.group(2).strip()
                        in cur['what'] and 'search' in cur)
            chooses.append(dict(game=name, run=run, seat=int(c.group(1)), land=c.group(2).strip(),
                                found=c.group(3).strip() != 'nothing', pick=c.group(3).strip(),
                                decision=cur['id'] if searched else None,
                                decider=cur['decider'] if cur is not None and cur['seat'] == int(c.group(1)) else None))
        i += 1
    return dict(game=name, run=run, seats=seats, decisions=decisions, chooses=chooses)


def base(label):
    """Card label without its entity id: arm members share it."""
    return re.sub(r'#\d+', '', label)


if __name__ == '__main__':
    out = [parse(p) for p in sys.argv[2:]]
    json.dump(out, open(sys.argv[1], 'w'))
    print(len(out), 'games', sum(len(g['decisions']) for g in out), 'searched decisions',
          sum(len(g['chooses']) for g in out), 'fetch choices')
