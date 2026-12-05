"""Search-noise study 2026-12-05: classify why a root arm's simulations all back up one value, from SimTrace logs.

Per simulation: the deal (each seat's hand), the requests the copy asked (who answered, what), every network
evaluation (input digest), the leaf (kind, view) and the value backed up. Per root arm with n >= 2:
  zero spread   every backed-up value equal
  (a)           the opponent's hand was empty in every deal
  (c)           every deal identical (the same determinization reused)
  (b)           deals differ, every leaf input digest identical (hidden cards never reached the leaf's input)
  (d)           leaf input digests differ, values identical (a cache or transposition would show this)
  (e-terminal)  no leaf: the game ended in every simulation (value 0 or 1)
  (e-other)     anything else
"""
import collections
import re
import statistics as st
import sys

SIM = re.compile(r'^sim (\d+) arm (.*)$')
REQ = re.compile(r'^  req seat (\d) (\S+) turn (\d+) (\S+)(.*?) -> (.*)$')
EVAL = re.compile(r'^  eval seat (\d) (\S+), (\d+) candidates, value (\S+), state digest (\S+), input digest (\S+)')
LEAF = re.compile(r'^  leaf (.*?), valued in seat (\d)')
BACK = re.compile(r'^  backed up (\S+), tree steps (\d+)')
DEAL = re.compile(r'^  deal \(root seat (\d), turn (\d+) (\S+)\):(.*)$')


def parse(paths):
    roots = {}
    for path in paths:
        game = None
        sims = []
        cur = None
        for line in open(path, encoding='utf-8', errors='replace'):
            line = line.rstrip('\n')
            m = re.match(r'^(\S+?)\.pb\.gz: seat', line)
            if m:
                game = m.group(1)
                continue
            m = SIM.match(line)
            if m:
                cur = dict(it=int(m.group(1)), arm=m.group(2), reqs=[], evals=[], leaf=None, value=None, deal=None,
                           lines=[line])
                sims.append(cur)
                continue
            if cur is None:
                if line.startswith('search debug: decision '):
                    roots[(game, int(line.split()[3]))] = sims
                    sims = []
                continue
            if line.startswith('search arms:') or line.startswith('search debug: decision '):
                if line.startswith('search debug: decision '):
                    roots[(game, int(line.split()[3]))] = sims
                    sims = []
                cur = None
                continue
            cur['lines'].append(line)
            m = DEAL.match(line)
            if m:
                cur['root_seat'] = int(m.group(1))
                cur['deal'] = m.group(4)
                hands = re.findall(r'seat (\d) hand (\d+) (\[.*?\])', m.group(4))
                cur['hands'] = {int(s): (int(n), h) for s, n, h in hands}
                continue
            m = REQ.match(line)
            if m:
                cur['reqs'].append(dict(seat=int(m.group(1)), type=m.group(2), turn=int(m.group(3)), phase=m.group(4),
                                        tags=m.group(5), answer=m.group(6)))
                continue
            m = EVAL.match(line)
            if m:
                cur['evals'].append(dict(seat=int(m.group(1)), type=m.group(2), value=float(m.group(4)),
                                         state=m.group(5), digest=m.group(6)))
                continue
            m = LEAF.match(line)
            if m:
                cur['leaf'] = dict(kind=m.group(1), seat=int(m.group(2)),
                                   digest=cur['evals'][-1]['digest'] if cur['evals'] else None,
                                   state=cur['evals'][-1]['state'] if cur['evals'] else None)
                continue
            m = BACK.match(line)
            if m:
                cur['value'] = float(m.group(1))
                cur['steps'] = int(m.group(2))
                cur = None
    return roots


def opp_acted(sim):
    """Requests of the other seat below the root answered with something other than a pass / nothing."""
    rs = sim.get('root_seat', 0)
    n = 0
    for r in sim['reqs']:
        if r['seat'] != rs and '[root]' not in r['tags']:
            if not (r['answer'].startswith('pass') or r['answer'].startswith('done/none')):
                n += 1
    return n


def classify(sims):
    vals = [s['value'] for s in sims]
    rs = sims[0].get('root_seat', 0)
    opp = 1 - rs
    if len(set(vals)) > 1:
        return 'non-zero'
    if all(s['leaf'] is None for s in sims):
        return '(e-terminal)'
    if all(s.get('hands', {}).get(opp, (1,))[0] == 0 for s in sims):
        return '(a)'
    if len({s['deal'] for s in sims}) == 1:
        return '(c)'
    digests = {s['leaf']['digest'] if s['leaf'] else 'terminal' for s in sims}
    if len(digests) == 1:
        return '(b)'
    return '(d)'


def main():
    roots = parse(sys.argv[1:-1])
    out = open(sys.argv[-1], 'w', encoding='utf-8')
    count = collections.Counter()
    detail = collections.defaultdict(collections.Counter)
    leaf_kinds = collections.defaultdict(collections.Counter)
    opp_act = collections.defaultdict(list)
    distinct_deals = collections.defaultdict(list)
    examples = collections.defaultdict(list)
    nonzero_why = collections.Counter()
    for (game, did), sims in sorted(roots.items()):
        by_arm = collections.defaultdict(list)
        for s in sims:
            if s['value'] is not None:
                by_arm[s['arm']].append(s)
        for arm, ss in by_arm.items():
            if len(ss) < 2:
                continue
            c = classify(ss)
            label = 'done' if arm == 'done' else 'pass' if arm.startswith('{pass') else 'other'
            count[c] += 1
            detail[c][label] += 1
            for s in ss:
                leaf_kinds[c][s['leaf']['kind'] if s['leaf'] else 'terminal'] += 1
            opp_act[c].append(sum(1 for s in ss if opp_acted(s)) / len(ss))
            distinct_deals[c].append(len({s['deal'] for s in ss}))
            if len(examples[c]) < 3:
                examples[c].append((game, did, arm, ss))
            if c == 'non-zero':
                digests = {s['leaf']['digest'] if s['leaf'] else 'terminal' for s in ss}
                acted = any(opp_acted(s) for s in ss)
                paths = len({tuple((r['seat'], r['type'], r['answer']) for r in s['reqs'] if r['seat'] == s.get('root_seat', 0)
                                   and '[root]' not in r['tags']) for s in ss})
                nonzero_why[('opponent acted in some' if acted else 'opponent never acted') + ', '
                            + ('root-seat paths differ' if paths > 1 else 'one root-seat path') + ', '
                            + f'{"several" if len(digests) > 1 else "one"} leaf input'] += 1
    w = out.write
    w('# Zero-spread arm classification (SimTrace)\n\n')
    w(f'roots traced: {len(roots)}\n\n')
    w('| class | arms | done / pass / other | leaf kinds (simulations) | share of sims with an opponent action | distinct deals per arm (median) |\n')
    w('| --- | ---: | --- | --- | ---: | ---: |\n')
    for c in sorted(count):
        w(f'| {c} | {count[c]} | {detail[c]["done"]} / {detail[c]["pass"]} / {detail[c]["other"]} | '
          f'{dict(leaf_kinds[c])} | {st.mean(opp_act[c]):.3f} | {st.median(distinct_deals[c])} |\n')
    w('\nNon-zero arms, why they vary:\n\n')
    for k, v in nonzero_why.most_common():
        w(f'- {k}: {v}\n')
    w('\n')
    for c, exs in examples.items():
        w(f'\n## Examples: {c}\n')
        for game, did, arm, ss in exs:
            w(f'\n### {game} D{did}, arm {arm[:80]} ({len(ss)} simulations)\n\n```\n')
            for s in ss[:3]:
                w('\n'.join(l[:400] for l in s['lines']) + '\n')
            w('```\n')
    out.close()
    print(dict(count))


if __name__ == '__main__':
    main()
