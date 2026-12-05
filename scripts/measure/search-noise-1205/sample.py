"""Pick the run F roots to replay (measurement): every searched fetch root, a random share of land-vs-pass priority
roots and of the other searched roots. Writes the roots file for replay.sh, split into N parts by game."""
import json
import random
import sys
from collections import defaultdict

from analyze import edges_of

FETCH = ('Arid Mesa', 'Scalding Tarn', 'Bloodstained Mire')


def category(d):
    w = d['what']
    if w.startswith('choose cards for ') and any(f in w for f in FETCH) and 'Select a card from your library' in w:
        return 'fetch'
    labels = [c['label'] for c in d['cands']]
    if w == 'priority' and 'pass' in labels and any(l.startswith('play ') for l in labels):
        return 'land-vs-pass'
    if w == 'priority':
        return 'priority-other'
    if w.startswith('declare attackers') or w.startswith('declare blockers'):
        return 'combat'
    return 'other-choice'


if __name__ == '__main__':
    games = json.load(open(sys.argv[1]))
    parts = int(sys.argv[3])
    rnd = random.Random(1205)
    take = defaultdict(set)
    count = defaultdict(int)
    for g in games:
        if g['run'] != 'F':
            continue
        for d in g['decisions']:
            if len({e['arm'] for e in edges_of(d) if not e['member']}) < 2:
                continue
            c = category(d)
            p = {'fetch': 1.0, 'land-vs-pass': 0.08, 'priority-other': 0.012, 'combat': 0.10,
                 'other-choice': 0.03}[c]
            if rnd.random() < p:
                take[g['game'][2:]].add(d['id'])
                count[c] += 1
    print(dict(count), sum(count.values()), 'roots in', len(take), 'games')
    names = sorted(take)
    for k in range(parts):
        with open(f'{sys.argv[2]}-{k}.txt', 'w') as f:
            for n in names[k::parts]:
                f.write(f'{n}.pb.gz {",".join(str(x) for x in sorted(take[n]))}\n')
