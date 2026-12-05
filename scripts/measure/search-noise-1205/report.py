"""Search-noise study 2026-12-05: the tables of search-noise-1205.md from parsed logs (parse.py) and replays."""
import glob
import json
import math
import statistics as st
import sys
from collections import Counter, defaultdict

from analyze import edges_of, pick, sigmas, survivors
from replay_parse import parse_by_game
from sample import category

SE_FLOOR = 0.01
CATS = ['fetch', 'land-vs-pass', 'priority-other', 'combat', 'other-choice']


def pct(a, b):
    return f'{100 * a / b:.1f}% ({a}/{b})' if b else '-'


def q(xs, p):
    xs = sorted(xs)
    if not xs:
        return float('nan')
    return xs[min(len(xs) - 1, int(p * len(xs)))]


def arms_of(d):
    """Representative arms: list of dict(arm, label, n, q, logit, chosen) (chosen: any member chosen)."""
    edges = edges_of(d)
    out = {}
    for e in edges:
        a = out.setdefault(e['arm'], dict(arm=e['arm'], label=e['label'], n=e['n_arm'], q=e['q'], logit=e['logit'],
                                          chosen=False))
        a['chosen'] |= e['chosen']
    return edges, list(out.values())


def seat_kind(g, seat):
    if any(d['seat'] == seat for d in g['decisions']):
        return 'search'
    h = g['seats'].get(str(seat), '')
    return 'forge-ai' if 'forge-ai' in h else 'net-argmax'


def analyse(games, replay):
    rows = []
    for g in games:
        for d in g['decisions']:
            edges, arms = arms_of(d)
            if len(arms) < 2:
                continue
            surv_idx = survivors(edges)
            surv = [a for a in arms if any(edges[i]['arm'] == a['arm'] for i in surv_idx)]
            chosen = next((a for a in arms if a['chosen']), None)
            if chosen is None or len(surv) < 2:
                continue
            others = [a for a in surv if a['arm'] != chosen['arm']]
            runner = max(others, key=lambda a: a['q'])
            best_q = max(surv, key=lambda a: a['q'])
            ptop = max(surv, key=lambda a: a['logit'])
            r = dict(game=g['game'], run=g['run'], id=d['id'], cat=category(d), d=d, arms=arms, surv=surv,
                     chosen=chosen, runner=runner, gap=chosen['q'] - runner['q'], best_q=best_q,
                     prior_top=ptop, prior_tie=sum(1 for a in surv if a['logit'] == ptop['logit']) > 1)
            rep = replay.get((g['game'][2:], d['id'])) if g['run'] == 'F' else None
            if rep is not None:
                reps = [a for a in arms]
                # replay arms are the representatives in candidate order; check by n and mean
                if len(rep['arms']) == len(reps) and all(abs(x[2] - a['q']) < 6e-4 and x[1] == a['n']
                                                         for x, a in zip(rep['arms'], reps)):
                    r['sd'] = {a['arm']: x[3] for x, a in zip(rep['arms'], reps)}
                    r['probes'] = rep['probes']
                    r['rep_keys'] = [a['arm'] for a in reps]
                else:
                    r['replay_mismatch'] = True
            rows.append(r)
    return rows


def se(r, a, b):
    sa, sb = r['sd'][a['arm']], r['sd'][b['arm']]
    va = (sa * sa / a['n']) if a['n'] > 1 and not math.isnan(sa) else float('nan')
    vb = (sb * sb / b['n']) if b['n'] > 1 and not math.isnan(sb) else float('nan')
    return math.sqrt(va + vb)


def option_pick(r, rule, k=None):
    """The arm a final-pick rule plays at this root (noise off)."""
    d = r['d']
    surv = r['surv']
    if rule == 'logged':
        return r['chosen']
    if rule.startswith('floor'):
        edges, idx, top, s = pick(d, q_floor=k)
        arms = {edges[i]['arm'] for i in top}
        return next(a for a in surv if a['arm'] in arms) if len(arms) == 1 else r['chosen']
    if rule == 'fixed':
        edges, idx, top, s = pick(d, fixed=k)
        arms = {edges[i]['arm'] for i in top}
        return next(a for a in surv if a['arm'] in arms) if len(arms) == 1 else r['chosen']
    if rule == 'raw':
        edges, idx, top, s = pick(d, normalize=False)
        arms = {edges[i]['arm'] for i in top}
        return next(a for a in surv if a['arm'] in arms) if len(arms) == 1 else r['chosen']
    if rule == 'delta-prior':
        # within k of the logged pick's Q (absolute), the prior's top among those arms
        c = r['chosen']
        near = [a for a in surv if abs(a['q'] - c['q']) < k]
        return max(near, key=lambda a: (a['logit'], a['q']))
    if rule == 'delta-visits':
        c = r['chosen']
        near = [a for a in surv if abs(a['q'] - c['q']) < k]
        return max(near, key=lambda a: (a['n'], a['logit']))
    if rule == 'se-prior':
        if 'sd' not in r:
            return None
        c = r['chosen']
        near = [a for a in surv if a['arm'] == c['arm'] or abs(a['q'] - c['q']) < k * max(se(r, a, c), SE_FLOOR)]
        return max(near, key=lambda a: (a['logit'], a['q']))
    raise ValueError(rule)


def is_done(a):
    return a['label'] == 'done'


def is_land_play(a):
    return a['label'].startswith('play ')


def main():
    S = sys.argv[1]
    games = []
    for run in ('F', 'M'):
        try:
            games += json.load(open(f'{S}/{run}.json'))
        except FileNotFoundError:
            pass
    replay = {}
    for p in glob.glob(f'{S}/replay-F-*.log'):
        replay.update(parse_by_game(p))
    rows = analyse(games, replay)
    out = []
    P = out.append
    runs = sorted({r['run'] for r in rows})

    # ---- reconstruction
    P('## 0. Data\n')
    P('| run | games | searched roots (>= 2 arms in the final) | replayed (F) | replay matched the log |')
    P('| --- | ---: | ---: | ---: | ---: |')
    for run in runs:
        rr = [r for r in rows if r['run'] == run]
        rep = [r for r in rr if 'sd' in r or r.get('replay_mismatch')]
        P(f'| {run} | {len({r["game"] for r in rr})} | {len(rr)} | {len(rep)} | {sum(1 for r in rep if "sd" in r)} |')
    P('')

    # ---- 1. gap vs SE (replayed roots)
    P('## 1. Gap between the pick and the runner-up, against its standard error (replayed F roots)\n')
    P('Runner-up: the best other arm of the last halving round, by mean value. SE = sqrt(sd_a^2/n_a + sd_b^2/n_b) '
      'from the per-simulation rewards of the replayed search (same seed, same result as the log).\n')
    P('| category | roots | gap median | SE median | both arms sd = 0 | gap < 1 SE | gap < 2 SE | gap < 1 SE or both sd 0 and gap < 0.01 |')
    P('| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
    rep_rows = [r for r in rows if 'sd' in r]
    for cat in CATS + ['all']:
        rr = [r for r in rep_rows if cat == 'all' or r['cat'] == cat]
        if not rr:
            continue
        gaps = [abs(r['gap']) for r in rr]
        ses = [se(r, r['chosen'], r['runner']) for r in rr]
        zero = sum(1 for r in rr if r['sd'][r['chosen']['arm']] == 0 and r['sd'][r['runner']['arm']] == 0)
        lt1 = sum(1 for g_, s in zip(gaps, ses) if s > 0 and g_ < s)
        lt2 = sum(1 for g_, s in zip(gaps, ses) if s > 0 and g_ < 2 * s)
        P(f'| {cat} | {len(rr)} | {st.median(gaps):.4f} | {st.median([s for s in ses if not math.isnan(s)]):.4f} | '
          f'{pct(zero, len(rr))} | {pct(lt1, len(rr))} | {pct(lt2, len(rr))} | - |')
    P('')
    # per-arm sd by kind
    P('Per-arm standard deviation of the simulation rewards (replayed roots):\n')
    P('| arm kind | arms | sd = 0 | sd median | sd p75 | sd p90 |')
    P('| --- | ---: | ---: | ---: | ---: | ---: |')
    kinds = defaultdict(list)
    for r in rep_rows:
        for a in r['arms']:
            s = r['sd'][a['arm']]
            if a['n'] < 2 or math.isnan(s):
                continue
            k = 'done' if is_done(a) else 'pass' if a['label'] == 'pass' else 'play land' if is_land_play(a) else \
                'fetched land' if r['cat'] == 'fetch' else 'other'
            kinds[k].append(s)
            kinds['all'].append(s)
    for k, v in kinds.items():
        P(f'| {k} | {len(v)} | {pct(sum(1 for x in v if x == 0), len(v))} | {st.median(v):.4f} | {q(v, .75):.4f} | {q(v, .9):.4f} |')
    P('')
    # paired probes
    P('Paired probes (8 per arm, the k-th probe of every arm from the same random stream: same belief sample):\n')
    P('| category | roots | probe values identical across the 8 probes, pick arm | runner-up arm | paired diff sd median | unpaired sd median |')
    P('| --- | ---: | ---: | ---: | ---: | ---: |')
    for cat in CATS + ['all']:
        rr = [r for r in rep_rows if (cat == 'all' or r['cat'] == cat) and r.get('probes')]
        if not rr:
            continue
        same_c = same_r = 0
        pd, ud = [], []
        for r in rr:
            ic = r['rep_keys'].index(r['chosen']['arm'])
            ir = r['rep_keys'].index(r['runner']['arm'])
            vc = [p[ic] for p in r['probes'] if not math.isnan(p[ic]) and not math.isnan(p[ir])]
            vr = [p[ir] for p in r['probes'] if not math.isnan(p[ic]) and not math.isnan(p[ir])]
            if len(vc) < 3:
                continue
            same_c += len(set(vc)) == 1
            same_r += len(set(vr)) == 1
            pd.append(st.stdev([a - b for a, b in zip(vc, vr)]))
            ud.append(math.sqrt((st.variance(vc) + st.variance(vr))))
        P(f'| {cat} | {len(pd)} | {pct(same_c, len(pd))} | {pct(same_r, len(pd))} | {st.median(pd):.4f} | {st.median(ud):.4f} |')
    P('')

    # ---- 2. sigma flips
    P('## 2. Final picks the normalised sigma term took away from the prior\n')
    P('Flip: the pick is not the prior\'s top arm among the last round\'s survivors (prior ties excluded). '
      '"Within noise": the Q gap between the pick and the prior\'s top is under 1 / 2 SE (replayed roots).\n')
    P('| run | category | roots | flips | flip gap median | flip gap < 0.005 | flip gap < 0.01 | replayed flips | within 1 SE | within 2 SE |')
    P('| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
    for run in runs:
        for cat in CATS + ['all']:
            rr = [r for r in rows if r['run'] == run and (cat == 'all' or r['cat'] == cat) and not r['prior_tie']]
            fl = [r for r in rr if r['chosen']['arm'] != r['prior_top']['arm']]
            gaps = [r['chosen']['q'] - r['prior_top']['q'] for r in fl]
            rf = [r for r in fl if 'sd' in r]
            w1 = sum(1 for r in rf if abs(r['chosen']['q'] - r['prior_top']['q']) < se(r, r['chosen'], r['prior_top']))
            w2 = sum(1 for r in rf if abs(r['chosen']['q'] - r['prior_top']['q']) < 2 * se(r, r['chosen'], r['prior_top']))
            P(f'| {run} | {cat} | {len(rr)} | {pct(len(fl), len(rr))} | {st.median(gaps) if gaps else float("nan"):.4f} | '
              f'{pct(sum(1 for x in gaps if x < .005), len(fl))} | {pct(sum(1 for x in gaps if x < .01), len(fl))} | '
              f'{len(rf)} | {pct(w1, len(rf))} | {pct(w2, len(rf))} |')
    P('')
    # prior logit gap overridden
    fl = [r for r in rows if r['chosen']['arm'] != r['prior_top']['arm'] and not r['prior_tie']]
    lg = [r['prior_top']['logit'] - r['chosen']['logit'] for r in fl]
    P(f'Prior logit margin the flips overrode: median {st.median(lg):.2f}, p75 {q(lg, .75):.2f}, p90 {q(lg, .9):.2f} '
      f'(sigma range at max N 12 / 15 / 18: {6.2:.1f} / {6.5:.1f} / {6.8:.1f} logits).\n')

    # ---- 3. fetch and land-vs-pass
    P('## 3. Fetches and land-vs-pass roots\n')
    P('Fail to find, all fetch resolutions in the logs (Arid Mesa, Scalding Tarn, Bloodstained Mire), by who chose:\n')
    P('| run | chooser | fetches | found nothing |')
    P('| --- | --- | ---: | ---: |')
    for run in runs:
        by = defaultdict(lambda: [0, 0])
        for g in games:
            if g['run'] != run:
                continue
            for c in g['chooses']:
                k = seat_kind(g, c['seat'])
                by[k][0] += 1
                by[k][1] += not c['found']
        for k, (n, f) in sorted(by.items()):
            P(f'| {run} | {k} | {n} | {pct(f, n)} |')
    P('')
    P('Searched fetch roots: value gap between "done" and the best land arm (any round), the pick:\n')
    P('| run | roots | done picked | Q(done) - best land Q: median | p10 | p90 | done above every land | when done picked: gap median |')
    P('| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
    for run in runs:
        rr = [r for r in rows if r['run'] == run and r['cat'] == 'fetch']
        gs, gp, above, dp = [], [], 0, 0
        for r in rr:
            done = [a for a in r['arms'] if is_done(a) and a['n'] > 0]
            lands = [a for a in r['arms'] if not is_done(a) and a['n'] > 0]
            if not done or not lands:
                continue
            g_ = done[0]['q'] - max(a['q'] for a in lands)
            gs.append(g_)
            above += g_ > 0
            if r['chosen']['label'] == 'done':
                dp += 1
                gp.append(g_)
        P(f'| {run} | {len(gs)} | {pct(dp, len(gs))} | {st.median(gs):.4f} | {q(gs, .1):.4f} | {q(gs, .9):.4f} | '
          f'{pct(above, len(gs))} | {st.median(gp) if gp else float("nan"):.4f} |')
    P('')
    P('Land-vs-pass priority roots (a land play and pass both offered): Q(pass) - best land-play Q, and the pick:\n')
    P('| run | roots | pass picked | land picked | Q(pass) - best land Q median | p10 | p90 | pass above every land |')
    P('| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |')
    for run in runs:
        rr = [r for r in rows if r['run'] == run and r['cat'] == 'land-vs-pass']
        gs, above, pp, lp = [], 0, 0, 0
        for r in rr:
            ps = [a for a in r['arms'] if a['label'] == 'pass' and a['n'] > 0]
            lands = [a for a in r['arms'] if is_land_play(a) and a['n'] > 0]
            if not ps or not lands:
                continue
            g_ = ps[0]['q'] - max(a['q'] for a in lands)
            gs.append(g_)
            above += g_ > 0
            pp += r['chosen']['label'] == 'pass'
            lp += is_land_play(r['chosen'])
        P(f'| {run} | {len(gs)} | {pct(pp, len(gs))} | {pct(lp, len(gs))} | {st.median(gs):.4f} | {q(gs, .1):.4f} | '
          f'{q(gs, .9):.4f} | {pct(above, len(gs))} |')
    P('')

    # ---- 4. land effect (paired probes on fetch roots)
    P('## 4. The value net\'s land effect at fetch roots (replayed F fetch roots, paired probes)\n')
    P('Per root: mean over the 8 paired probes of value(done) - value(land arm), for the best land arm by search Q '
      'and for every land arm; "done" and a land share each probe\'s random stream.\n')
    diffs_best, diffs_all, det = [], [], 0
    for r in rep_rows:
        if r['cat'] != 'fetch' or not r.get('probes'):
            continue
        keys = r['rep_keys']
        armsd = {a['arm']: a for a in r['arms']}
        di = [i for i, k in enumerate(keys) if is_done(armsd[k])]
        if not di:
            continue
        di = di[0]
        lands = [i for i, k in enumerate(keys) if not is_done(armsd[k])]
        best = max(lands, key=lambda i: armsd[keys[i]]['q'] if armsd[keys[i]]['n'] else -1)
        for i in lands:
            v = [p[di] - p[i] for p in r['probes'] if not math.isnan(p[di]) and not math.isnan(p[i])]
            if len(v) < 3:
                continue
            m = st.mean(v)
            diffs_all.append(m)
            if i == best:
                diffs_best.append(m)
                det += len(set(round(p[di], 6) for p in r['probes'])) == 1
    if diffs_all:
        P('| comparison | roots / pairs | mean | median | p10 | p90 | done above the land |')
        P('| --- | ---: | ---: | ---: | ---: | ---: | ---: |')
        for name, v in (('done - best land', diffs_best), ('done - each land', diffs_all)):
            P(f'| {name} | {len(v)} | {st.mean(v):+.4f} | {st.median(v):+.4f} | {q(v, .1):+.4f} | {q(v, .9):+.4f} | '
              f'{pct(sum(1 for x in v if x > 0), len(v))} |')
        P(f'\n"done" probe value identical over all 8 probes: {pct(det, len(diffs_best))} of fetch roots.\n')

    # ---- 5. options
    P('## 5. Final-pick options recomputed from the logged arm statistics (noise off, same searches)\n')
    P('Changed: pick differs from the logged one. Fetch fail: "done" picked at searched fetch roots. Pass at '
      'land-vs-pass roots. Q regret: best survivor Q - picked Q (the search\'s own estimate), mean and share > 0.02. '
      'Off prior top: pick is not the prior\'s top survivor.\n')
    rules = [('logged (min-max, floor 0)', 'logged', None), ('q_floor 0.03', 'floor', 0.03),
             ('q_floor 0.05', 'floor', 0.05), ('q_floor 0.10', 'floor', 0.10), ('no normalisation (raw Q)', 'raw', None),
             ('q_floor 0.20', 'floor', 0.20), ('fixed scale 20 (sigma = 20 x dQ)', 'fixed', 20.0),
             ('fixed scale 40', 'fixed', 40.0), ('fixed scale 80', 'fixed', 80.0),
             ('prior top within |dQ| < 0.005', 'delta-prior', 0.005), ('prior top within |dQ| < 0.01', 'delta-prior', 0.01),
             ('prior top within |dQ| < 0.02', 'delta-prior', 0.02), ('most visits within |dQ| < 0.01', 'delta-visits', 0.01)]
    for run in runs:
        P(f'Run {run}:\n')
        P('| rule | changed | fetch fail | pass at land-vs-pass | Q regret mean | regret > 0.02 | off prior top |')
        P('| --- | ---: | ---: | ---: | ---: | ---: | ---: |')
        rr = [r for r in rows if r['run'] == run]
        for name, rule, k in rules:
            ch = ff = fn = lp = ln = big = off = 0
            reg = []
            for r in rr:
                a = option_pick(r, rule, k)
                ch += a['arm'] != r['chosen']['arm']
                rg = r['best_q']['q'] - a['q']
                reg.append(rg)
                big += rg > 0.02
                off += (a['arm'] != r['prior_top']['arm']) and not r['prior_tie']
                if r['cat'] == 'fetch':
                    fn += 1
                    ff += is_done(a)
                if r['cat'] == 'land-vs-pass':
                    ln += 1
                    lp += a['label'] == 'pass'
            P(f'| {name} | {pct(ch, len(rr))} | {pct(ff, fn)} | {pct(lp, ln)} | {st.mean(reg):.4f} | {pct(big, len(rr))} | {pct(off, len(rr))} |')
        P('')
    P('Prior fallback by k x SE (replayed F roots only, exact SE):\n')
    P('| rule | roots | changed | fetch fail | pass at land-vs-pass | Q regret mean | regret > 0.02 |')
    P('| --- | ---: | ---: | ---: | ---: | ---: | ---: |')
    for name, rule, k in ([('logged', 'logged', None), ('prior top within 1 SE', 'se-prior', 1),
                           ('prior top within 2 SE', 'se-prior', 2)] if rep_rows else []):
        ch = ff = fn = lp = ln = big = 0
        reg = []
        for r in rep_rows:
            a = option_pick(r, rule, k)
            ch += a['arm'] != r['chosen']['arm']
            rg = r['best_q']['q'] - a['q']
            reg.append(rg)
            big += rg > 0.02
            if r['cat'] == 'fetch':
                fn += 1
                ff += is_done(a)
            if r['cat'] == 'land-vs-pass':
                ln += 1
                lp += a['label'] == 'pass'
        P(f'| {name} | {len(rep_rows)} | {pct(ch, len(rep_rows))} | {pct(ff, fn)} | {pct(lp, ln)} | {st.mean(reg):.4f} | {pct(big, len(rep_rows))} |')
    P('')
    print('\n'.join(out))


if __name__ == '__main__':
    main()
