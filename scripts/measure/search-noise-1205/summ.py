"""Summarise variant replays (run.sh logs): per variant, roots, answers changed against the first variant, fetch
"done" picks, pass at land-vs-pass roots, land played at land roots, nodes, depth, depth-1 share.
usage: summ.py <F.json or -> <label.log>..."""
import json
import re
import statistics as st
import sys

sys.path.insert(0, '..')

DBG = re.compile(r'search debug: decision (\d+) (\S+) turn (\d+) (\S+) .*?nodes=(\d+) depth=([0-9.]+)/\d+ '
                 r'depthHist=\[([^\]]*)\].*?visits=\[([^\]]*)\] q=\[([^\]]*)\].*?answer=\[([^\]]*)\].*?\| (.*)$')


def read(path):
    out = {}
    game = None
    for line in open(path, encoding='utf-8', errors='replace'):
        m = re.match(r'^(\S+?)\.pb\.gz: seat', line)
        if m:
            game = m.group(1)
            continue
        m = DBG.search(line)
        if m:
            kinds = dict((int(i), k) for i, k in re.findall(r'\[(\d+)\] (\w+)', m.group(11)))
            h = [int(x) for x in m.group(7).split(',')]
            out[(game, int(m.group(1)))] = dict(type=m.group(2), step=m.group(4), nodes=int(m.group(5)),
                                                depth=float(m.group(6)), d1=(h[1] if len(h) > 1 else 0) / max(1, sum(h)),
                                                answer=[int(x) for x in m.group(10).split(',') if x.strip()],
                                                kinds=kinds)
    return out


def main():
    cats = {}
    if sys.argv[1] != '-':
        from sample import category
        for g in json.load(open(sys.argv[1])):
            for d in g['decisions']:
                cats[(g['game'][2:], d['id'])] = category(d)
    runs = [(p.split('/')[-1].replace('.log', ''), read(p)) for p in sys.argv[2:]]
    base = runs[0][1]
    print('| variant | roots | changed vs ' + runs[0][0] + ' | fetch: done | land-vs-pass: pass | land roots: land played | attack roots: attacked | nodes | depth | depth-1 share |')
    print('| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
    for name, r in runs:
        keys = [k for k in r if k in base]
        ch = sum(1 for k in keys if r[k]['answer'] != base[k]['answer'])
        fetch = [k for k in r if cats.get(k) == 'fetch']
        fd = sum(1 for k in fetch if r[k]['answer'] == [-1])
        lvp = [k for k in r if cats.get(k) == 'land-vs-pass']
        lp = sum(1 for k in lvp if any(r[k]['kinds'].get(a) == 'pass' for a in r[k]['answer']))
        lr = [k for k in r if 'play_land' in r[k]['kinds'].values()]
        ll = sum(1 for k in lr if any(r[k]['kinds'].get(a) == 'play_land' for a in r[k]['answer']))
        ar = [k for k in r if r[k]['type'].endswith('DECLARE_ATTACKERS')]
        aa = sum(1 for k in ar if any(a >= 0 for a in r[k]['answer']))
        print(f'| {name} | {len(r)} | {ch}/{len(keys)} | {fd}/{len(fetch)} | {lp}/{len(lvp)} | {ll}/{len(lr)} | {aa}/{len(ar)} | '
              f'{st.mean(x["nodes"] for x in r.values()):.1f} | {st.mean(x["depth"] for x in r.values()):.3f} | '
              f'{st.mean(x["d1"] for x in r.values()):.3f} |')


if __name__ == '__main__':
    main()
