"""Item E: join the reuseMeasure replay (r0/r1.log) with between.json (what happened since the previous root) and the
logged priors (logread text). Prints tables in markdown."""
import re, json, os
from collections import defaultdict, Counter
L = 'E:/magicdosa-runs/metrics/logread-1205'
DBG = re.compile(r'search debug: decision (\d+) (\S+) turn (\d+) (\S+) search budget=(\d+).*?visits=\[([^\]]*)\].*?'
                 r'(?:reuseMeasure=\[([^\]]*)\] )?answer=\[([^\]]*)\]')
rows = {}
for f in ('r0.log', 'r1.log'):
    game = None
    for line in open(f, encoding='utf-8', errors='replace'):
        m = re.match(r'^(\S+?)\.pb\.gz: seat', line)
        if m: game = os.path.basename(m.group(1).replace('\\', '/')); continue
        m = DBG.search(line)
        if not m: continue
        rm = m.group(7) or ''
        kv = dict(re.findall(r'(\w+):(\S+)', rm))
        rows[(game, int(m.group(1)))] = dict(type=m.group(2), budget=int(m.group(5)), why=rm.split(' ')[0],
            answer=[int(x) for x in m.group(8).split(',') if x.strip()], **kv)
# logged priors and answers
DEC = re.compile(r'^\s+> D(\d+) P(\d) (.*?)\s+\[(.*)\]\s*$')
CAND = re.compile(r'^\s+(\*)?\s*(\d+|done) .*?visits (\d+)\s+mean_value \S+\s+prior (\S+)')
logged = {}
for path in open(f'{L}/picked.txt'):
    g = os.path.basename(path.strip()).replace('.pb.gz', '')
    cur = None
    for line in open(f'{L}/{g}.txt', encoding='utf-8'):
        m = DEC.match(line)
        if m:
            cur = (g, int(m.group(1))) if m.group(4) == 'model' else None
            if cur: logged[cur] = dict(prior={}, chosen=[])
            continue
        if cur:
            m = CAND.match(line)
            if m:
                i = -1 if m.group(2) == 'done' else int(m.group(2))
                logged[cur]['prior'][i] = float(m.group(4))
                if m.group(1): logged[cur]['chosen'].append(i)
            elif not line.startswith('      '):
                cur = None
between = {(d['game'], d['id']): d for d in json.load(open('between.json'))}
def cat(b):
    if b is None or b['prev'] is None: return 'first root of the game'
    if not b['same_turn']: return 'first root of the turn'
    e = set(b['events'])
    if e & {'opp_action', 'opp_decision'}: return 'opponent acted'
    new = e & {'own_draw', 'reveal', 'library_move', 'shuffle', 'opp_draw'}
    if new: return 'new hidden info (' + '/'.join(sorted(new)) + ')'
    if 'own_stack' in e: return 'nothing new: our spell/ability resolved (opponent passed)'
    return 'nothing new: same step' if b['same_step'] else 'nothing new: step changed (opponent passed)'
tot = sum(r['budget'] for r in rows.values())
print(f'searches {len(rows)}, simulations {tot}\n')
# table 1: categories
agg = defaultdict(lambda: Counter())
for k, r in rows.items():
    c = cat(between.get(k))
    c = re.sub(r' \(.*\)', ' (any)', c) if c.startswith('new hidden') else c
    a = agg[c]; a['roots'] += 1; a['sims'] += r['budget']
    if r['why'].startswith('found'):
        a['found'] += 1; a['found_sims'] += r['budget']
        nv = int(r['nodeVisits']); a['nodeVisits'] += nv; a['reusable'] += min(nv, r['budget'])
        one = len(r['answer']) == 1
        if one:
            a['cmp'] += 1
            a['agree_top'] += r['piTop'] == str(r['answer'][0])
            a['agree_mv'] += r['mostVisited'] == str(r['answer'][0])
            lg = logged.get(k)
            if lg and lg['prior']:
                pa = max(lg['prior'], key=lg['prior'].get)
                a['prior_cmp'] += 1; a['agree_prior'] += pa == r['answer'][0]
print('| since the previous agent root | roots | sims | share | prev tree has the node | node visits (median-free mean) | reusable sims (min(node, budget)) | subtree pi-top = answer | most visited = answer | net prior top = answer |')
print('| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
T = Counter()
for c, a in sorted(agg.items(), key=lambda x: -x[1]['sims']):
    T.update(a)
    f = lambda x, y: f'{x}/{y} ({100*x/y:.0f}%)' if y else '-'
    print(f"| {c} | {a['roots']} | {a['sims']} | {100*a['sims']/tot:.1f}% | {a['found']} | {a['nodeVisits']/a['found']:.1f} | {a['reusable']} ({100*a['reusable']/tot:.1f}% of all) | {f(a['agree_top'],a['cmp'])} | {f(a['agree_mv'],a['cmp'])} | {f(a['agree_prior'],a['prior_cmp'])} |" if a['found'] else
          f"| {c} | {a['roots']} | {a['sims']} | {100*a['sims']/tot:.1f}% | 0 | - | - | - | - | - |")
a = T
print(f"| all | {a['roots']} | {a['sims']} | 100% | {a['found']} | {a['nodeVisits']/a['found']:.1f} | {a['reusable']} ({100*a['reusable']/tot:.1f}%) | {a['agree_top']}/{a['cmp']} | {a['agree_mv']}/{a['cmp']} | {a['agree_prior']}/{a['prior_cmp']} |")
# node visits relative to budget, for found
import statistics as st
fr = [(int(r['nodeVisits']), r['budget'], int(r['mostVisitedN'])) for r in rows.values() if r['why'].startswith('found')]
print('\nfound roots: node visits / this budget: median %.2f, quartiles %s; node visits median %d; budget median %d' % (
    st.median(n / b for n, b, _ in fr), [round(x, 2) for x in st.quantiles([n / b for n, b, _ in fr], n=4)],
    st.median(n for n, _, _ in fr), st.median(b for _, b, _ in fr)))
bins = Counter(('<0.25' if n/b < .25 else '0.25-0.5' if n/b < .5 else '0.5-1' if n/b < 1 else '>=1') for n, b, _ in fr)
print('ratio bins', dict(bins))
# agreement by node visits
for lo, hi in ((0, 10), (10, 25), (25, 50), (50, 10**9)):
    s = [r for r in rows.values() if r['why'].startswith('found') and lo <= int(r['nodeVisits']) < hi and len(r['answer']) == 1]
    if s: print(f'node visits {lo}-{hi}: {len(s)} roots, pi-top = answer {sum(r["piTop"]==str(r["answer"][0]) for r in s)}, most visited = answer {sum(r["mostVisited"]==str(r["answer"][0]) for r in s)}')
# replay fidelity
same = sum(1 for k, r in rows.items() if k in logged and sorted(logged[k]['chosen']) == sorted(r['answer']))
print(f'\nreplay answer = logged answer: {same}/{sum(1 for k in rows if k in logged)}')
print('not in previous tree, by prev type:', Counter((between.get(k) or {}).get('prev_type') for k, r in rows.items() if r['why'].startswith('not')).most_common(6))
print('not in previous tree, by category:', Counter(cat(between.get(k)) for k, r in rows.items() if r['why'].startswith('not')).most_common(8))
