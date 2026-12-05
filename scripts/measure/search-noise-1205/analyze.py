"""Search-noise study 2026-12-05 (measurement only): recompute the Gumbel root pick of every searched decision of runs M
and F from the logged per-arm statistics, and the picks under alternative final-pick rules.

Reproduces IsMcts.Halving.best with noise off: among the last round's survivors, argmax of logit + sigma(q_tilde),
sigma over every root edge (arm members are unvisited edges completed with v_mix; IsMcts keeps them as edges),
q_tilde min-max over the edges (floored by q_floor), sigma = (c_visit + max N) * c_scale * q_tilde.
"""
import json
import math
import re
import sys
from collections import defaultdict

C_VISIT, C_SCALE, EPS = 50.0, 0.1, 1e-8


def base(label):
    return re.sub(r'#\d+', '', label)


def edges_of(d):
    """Edges in candidate order: dict(label, arm, n_edge (0 for members), n_arm, q, logit, chosen)."""
    out, seen = [], {}
    for c in d['cands']:
        key = (base(c['label']), c['n'], c['q'], c['prior']) if c['idx'] is not None else ('done',)
        member = key in seen and c['idx'] is not None
        arm = seen.setdefault(key, len(out))
        out.append(dict(label=c['label'], arm=arm, n_edge=0 if member else c['n'], n_arm=c['n'], q=c['q'],
                        logit=c['prior'], chosen=c['chosen'], member=member))
    return out


def sigmas(edges, v, q_floor=0.0, normalize=True, c_visit=C_VISIT, c_scale=C_SCALE, fixed=None):
    lg = [e['logit'] for e in edges]
    top = max(lg)
    p = [math.exp(x - top) for x in lg]
    s = sum(p)
    p = [x / s for x in p]
    pw = pq = nq = 0.0
    total = 0
    vis = [e['n_edge'] > 0 and not math.isnan(e['q']) for e in edges]
    for i, e in enumerate(edges):
        if vis[i]:
            pw += p[i]
            pq += p[i] * e['q']
            nq += e['n_edge'] * e['q']
            total += e['n_edge']
    qbar = pq / pw if pw > 0 else float('nan')
    value = v if not math.isnan(v) else (nq / total if total else float('nan'))
    vmix = (value + total * (0 if math.isnan(qbar) else qbar)) / (1 + total) if total else value
    if math.isnan(vmix):
        vmix = 0.5
    qh = [e['q'] if vis[i] else vmix for i, e in enumerate(edges)]
    if normalize:
        lo, hi = min(qh), max(qh)
        den = (max(hi - lo, q_floor) if q_floor > 0 else hi - lo) + EPS
        qh = [(x - lo) / den for x in qh]
    maxn = max(e['n_edge'] for e in edges)
    if fixed is not None:
        lo = min(qh)
        return [fixed * (x - lo) for x in qh]
    return [(c_visit + maxn) * c_scale * x for x in qh]


def survivors(edges):
    reps = [e for e in edges if not e['member']]
    maxn = max(e['n_arm'] for e in reps)
    # the last round's survivors share the visits (an odd remainder gives some one more)
    return [i for i, e in enumerate(edges) if not e['member'] and e['n_arm'] >= maxn - 1 and e['n_arm'] > 0]


def pick(d, q_floor=0.0, normalize=True, c_scale=C_SCALE, fixed=None):
    edges = edges_of(d)
    v = float(d['search'].get('root_estimate', 'nan'))
    s = sigmas(edges, v, q_floor, normalize and fixed is None, c_scale=c_scale, fixed=fixed)
    surv = survivors(edges)
    score = {i: edges[i]['logit'] + s[i] for i in surv}
    best = max(score.values())
    top = [i for i in surv if score[i] == best]
    return edges, surv, top, s


def chosen_arm(edges):
    for e in edges:
        if e['chosen']:
            return e['arm']
    return None


if __name__ == '__main__':
    games = json.load(open(sys.argv[1]))
    ok = tie = bad = 0
    for g in games:
        for d in g['decisions']:
            if not d['cands']:
                continue
            edges, surv, top, s = pick(d)
            arms = {edges[i]['arm'] for i in top}
            ca = chosen_arm(edges)
            if len(arms) > 1:
                tie += 1
            elif ca in arms:
                ok += 1
            else:
                bad += 1
                if bad <= 5:
                    print('mismatch', g['game'], d['id'], [(e['label'], e['n_arm'], e['q'], e['logit'], e['chosen']) for e in edges])
    print('reconstruction: match', ok, 'tie', tie, 'mismatch', bad)
