"""Where the search budget goes, from existing Gumbel search shards (2026-11-30 directive "처리량", item 2).

Offline only: reads shards (shard schema 3, encoder 5, protocol 19 Gumbel v2 runs) and runs the leaf model's ONNX on the
recorded inputs to get the network-alone answer (policy-head argmax) per searched decision. No games are played.

Usage (torch venv not needed; numpy, pyarrow and onnxruntime are):
  python scripts/search_cost.py --model E:/magicdosa-runs/gen3/d/gen3-d.onnx --out <dir> \
      --run x1@E:/magicdosa-runs/gate1-gumbel-vs-greedy/*/shards-x1-B \
      --run x1@E:/magicdosa-runs/gate1-gumbel-4x-vs-1x/*/shards-x1 \
      --run x4@E:/magicdosa-runs/gate1-gumbel-4x-vs-1x/*/shards-x4

Writes <out>/rows-<label>.npz (one row per searched first step) and prints the tables (markdown) to stdout.

Measurements per decision type:
  1. simulations (search_budget) per type and their share;
  2. share of searched decisions whose answer differs from the network-alone argmax (raw, and with candidates of
     identical encoding counted as the same action, since these runs predate root arms);
  3. when different: Q(chosen) - Q(net argmax), the root seat's mean value in [0, 1] (NaN when the net's pick got no
     visit: outside the top k);
  4. 2 and 3 split by the network policy's normalized entropy and by the root estimate (leaf network's root value);
  5. sequential halving early stop: the per-round values are not recorded, only the final N and Q per arm. The
     schedule is rebuilt from k and the budget (IsMcts.Halving at build 9b2b3a1); each arm's running mean is assumed
     constant at its recorded Q (exact for an arm cut earlier: its Q froze when it was cut). Two estimators:
       E1 (worst case): inside the last round (always two arms), the first point where the trailing arm could not
           catch up even if every remaining simulation returned 1 for it and 0 for the leader (rewards in [0, 1]);
       E2 (statistical): at a round boundary or inside the last round, the first point where the final answer leads
           every remaining arm by z standard errors, SE(N) = sqrt(floor^2 + s1^2 / N) fitted to pairs of candidates
           of identical encoding with equal visits (independent searches of the same action).
     Both assume interleaved simulations inside a round (the build queues each arm's round in a block).
"""
from __future__ import annotations

import argparse
import glob
import math
import os
import sys
from collections import defaultdict

import numpy as np
import pyarrow.ipc as ipc

TYPES = {1: "PRIORITY", 2: "TARGET", 3: "DECLARE_ATTACKERS", 4: "DECLARE_BLOCKERS", 5: "CHOOSE_OPTION",
         6: "CHOOSE_CARDS", 7: "MANA_PAYMENT", 8: "TRIGGER_ORDER", 9: "MULLIGAN", 10: "BOTTOM_CARDS",
         11: "PLAY_OR_DRAW", 12: "SIDEBOARD", 13: "NAME", 14: "DAMAGE_ASSIGNMENT"}
GLOBAL, TOKEN_F, CAND_F = 46, 70, 15
MAX_K = 16
BY_DECIDER = []   # one (type, decider, skip reason) -> count map per collect() call, for the report
COLS = ("game_id", "decision_id", "decision_type", "step", "steps", "decider", "search_status", "search_algorithm",
        "search_budget", "chosen", "search_root_value", "cand_visits", "cand_q", "global", "token_kind", "token_card",
        "token_key", "token_feat", "rel_src", "rel_dst", "rel_kind", "deck_card", "deck_count", "deck_group",
        "cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string", "cand_feat", "search_skip_reason")


# ---------------------------------------------------------------- network


def batch_inputs(rows):
    B = len(rows)
    T = max(len(r["token_kind"]) for r in rows)
    R = max(1, max(len(r["rel_src"]) for r in rows))
    D = max(1, max(len(r["deck_card"]) for r in rows))
    C = max(len(r["cand_kind"]) for r in rows)
    x = {"global": np.zeros((B, GLOBAL), np.float32), "decision_type": np.zeros(B, np.int64),
         "token_feat": np.zeros((B, T, TOKEN_F), np.float32), "token_mask": np.zeros((B, T), bool),
         "rel_mask": np.zeros((B, R), bool), "deck_mask": np.zeros((B, D), bool),
         "cand_feat": np.zeros((B, C, CAND_F), np.float32), "cand_mask": np.zeros((B, C), bool)}
    for k in ("token_kind", "token_card", "token_key"):
        x[k] = np.zeros((B, T), np.int64)
    for k in ("rel_src", "rel_dst", "rel_kind"):
        x[k] = np.zeros((B, R), np.int64)
    for k in ("deck_card", "deck_count", "deck_group"):
        x[k] = np.zeros((B, D), np.int64)
    for k in ("cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string"):
        x[k] = np.zeros((B, C), np.int64)
    for b, r in enumerate(rows):
        x["global"][b] = r["global"]
        x["decision_type"][b] = r["decision_type"]
        t = len(r["token_kind"])
        for k in ("token_kind", "token_card", "token_key"):
            x[k][b, :t] = r[k]
        x["token_feat"][b, :t] = np.asarray(r["token_feat"], np.float32).reshape(t, TOKEN_F)
        x["token_mask"][b, :t] = True
        n = len(r["rel_src"])
        for k in ("rel_src", "rel_dst", "rel_kind"):
            x[k][b, :n] = r[k]
        x["rel_mask"][b, :n] = True
        d = len(r["deck_card"])
        for k in ("deck_card", "deck_count", "deck_group"):
            x[k][b, :d] = r[k]
        x["deck_mask"][b, :d] = True
        c = len(r["cand_kind"])
        for k in ("cand_kind", "cand_ref0", "cand_ref1", "cand_card", "cand_key", "cand_string"):
            x[k][b, :c] = r[k]
        x["cand_feat"][b, :c] = np.asarray(r["cand_feat"], np.float32).reshape(c, CAND_F)
        x["cand_mask"][b, :c] = True
    return x


def same_action_classes(r):
    """Class id per candidate: candidates whose encoding is identical (kind, card, key, string, features and the
    encodings of the tokens they refer to) are one class, as root arms would make them."""
    tf = np.asarray(r["token_feat"], np.float32).reshape(len(r["token_kind"]), TOKEN_F)
    cf = np.asarray(r["cand_feat"], np.float32).reshape(len(r["cand_kind"]), CAND_F)
    tk, tc, tkey = r["token_kind"], r["token_card"], r["token_key"]

    def tok(i):
        if i < 0 or i >= len(tk):
            return (i,)
        return (tk[i], tc[i], tkey[i], tf[i].tobytes())

    seen, out = {}, []
    for c in range(len(r["cand_kind"])):
        key = (r["cand_kind"][c], r["cand_card"][c], r["cand_key"][c], r["cand_string"][c], cf[c].tobytes(),
               tok(r["cand_ref0"][c]), tok(r["cand_ref1"][c]))
        out.append(seen.setdefault(key, len(seen)))
    return out


# ---------------------------------------------------------------- sequential halving


def schedule(k: int, n: int):
    """Per round: (arms remaining, simulations per arm) of IsMcts.Halving (build 9b2b3a1), no failures assumed. The
    last round splits what is left evenly (the extra simulation of an odd remainder ignored)."""
    rounds = 1 if k <= 1 else math.ceil(math.log2(k))
    out, m, spent = [], k, 0
    for r in range(rounds):
        left = n - spent
        if r == rounds - 1 or m <= 1:
            each = left // m
        else:
            each = min(max(1, n // (rounds * m)), left // m)
        out.append((m, each))
        spent += each * m
        m = (m + 1) // 2
    return out


def early_stop(visits, q, chosen, n, noise, z=2.0):
    """(E1 saved, E2 saved, last-round share) as simulations of n, under the constant-mean assumption."""
    v = np.asarray(visits, float)
    q = np.asarray(q, float)
    arms = [i for i in range(len(v)) if v[i] > 0]
    k = len(arms)
    if k < 2 or chosen not in arms:
        return 0.0, 0.0, 0.0
    sched = schedule(k, n)
    order = sorted(arms, key=lambda i: -v[i])          # survivors first (more visits = cut later)
    # E2 at round boundaries: before round j (j >= 1) the remaining arms are the top m_j, each with cum visits
    cum, spent, e2 = 0, 0, None
    for j, (m, each) in enumerate(sched):
        if j > 0 and e2 is None:
            rem = order[:m]
            if chosen in rem and all(_lead(q[chosen], q[b], cum, cum, z, noise) for b in rem if b != chosen):
                e2 = n - spent
        if j < len(sched) - 1:
            cum += each
            spent += each * m
    # inside the last round: two arms (the answer and the other), each from cum to cum + L
    m_last, L = sched[-1]
    last_share = m_last * L / n
    rem = [a for a in order[:m_last]]
    other = [b for b in rem if b != chosen]
    e1 = 0.0
    if chosen in rem and len(other) == 1:
        b = other[0]
        d = q[chosen] - q[b]
        if d > 0:
            # worst case: (q_a (c+t)) / (c+L) >= (q_b (c+t) + (L - t)) / (c+L)  <=>  t >= (L - d c) / (1 + d)
            t1 = max(0.0, math.ceil((L - d * cum) / (1.0 + d)))
            e1 = max(0.0, (L - t1)) * 2
        if e2 is None:
            for t in range(0, L + 1):
                if t + cum > 0 and _lead(q[chosen], q[b], cum + t, cum + t, z, noise):
                    e2 = (L - t) * 2
                    break
    return e1, (e2 or 0.0), last_share


def _lead(qa, qb, na, nb, z, noise):
    if na <= 0 or nb <= 0:
        return False
    return qa - qb >= z * math.sqrt(se_arm(na, noise) ** 2 + se_arm(nb, noise) ** 2)


def se_arm(n, noise):
    """Standard error of one root arm's Q after n visits: a floor that more visits do not remove (simulations of an
    arm share its subtree, so they are correlated) plus an independent part."""
    floor, s1 = noise
    return math.sqrt(floor * floor + s1 * s1 / n)


def noise_from_duplicates(recs):
    """(floor, s1, pairs): fit se_arm(N)^2 = floor^2 + s1^2 / N by least squares to (Qa - Qb)^2 / 2 over pairs of
    candidates of identical encoding with equal visits (independent searches of the same action)."""
    xs, ys = [], []
    for r in recs:
        groups = defaultdict(list)
        for i, c in enumerate(r["cls"]):
            if r["visits"][i] > 0:
                groups[c].append(i)
        for members in groups.values():
            for a, b in zip(members, members[1:]):
                if r["visits"][a] == r["visits"][b]:
                    xs.append(1.0 / r["visits"][a])
                    ys.append((r["q"][a] - r["q"][b]) ** 2 / 2)
    if len(xs) < 50:
        return 0.03, 0.06, len(xs)
    A = np.stack([np.ones(len(xs)), np.array(xs)], 1)
    c0, c1 = np.linalg.lstsq(A, np.array(ys), rcond=None)[0]
    return math.sqrt(max(c0, 0.0)), math.sqrt(max(c1, 0.0)), len(xs)


# ---------------------------------------------------------------- collect


def collect(paths, sess, batch=64):
    recs = []
    pending = []
    counts = defaultdict(lambda: [0, 0])              # type -> [first-step rows with >= 2 candidates, searched]
    by_decider = defaultdict(int)                     # (type, decider, skip reason) -> first-step rows, >= 2 cand.
    BY_DECIDER.append(by_decider)

    def flush():
        if not pending:
            return
        x = batch_inputs([p for p, _ in pending])
        logits, value = sess.run(["policy_logits", "value"], x)
        for b, (r, meta) in enumerate(pending):
            c = len(r["cand_kind"])
            lg = logits[b, :c].astype(np.float64)
            p = np.exp(lg - lg.max())
            p /= p.sum()
            ent = float(-(p * np.log(np.maximum(p, 1e-30))).sum() / math.log(c)) if c > 1 else 0.0
            meta.update(net_arg=int(np.argmax(lg)), net_ent=ent, net_value=float(value[b]), net_p=p.tolist())
            recs.append(meta)
        pending.clear()

    for path in paths:
        t = ipc.open_file(path).read_all()
        cols = {k: t.column(k).to_pylist() for k in COLS if k in t.column_names}
        for i in range(t.num_rows):
            if cols["step"][i] != 0:
                continue
            dt = cols["decision_type"][i]
            if len(cols["cand_kind"][i]) >= 2:
                counts[dt][0] += 1
                by_decider[(dt, cols["decider"][i], cols["search_skip_reason"][i])] += 1
            if cols["search_status"][i] != 1 or cols["search_algorithm"][i] != 2:
                continue
            counts[dt][1] += 1
            r = {k: cols[k][i] for k in COLS if k in cols}
            meta = dict(file=os.path.basename(path), decision_id=r["decision_id"], type=dt, steps=r["steps"],
                        budget=int(r["search_budget"]), chosen=int(r["chosen"]), root=float(r["search_root_value"]),
                        visits=list(r["cand_visits"]), q=list(r["cand_q"]), cls=same_action_classes(r),
                        ncand=len(r["cand_kind"]))
            pending.append((r, meta))
            if len(pending) >= batch:
                flush()
    flush()
    return recs, counts


# ---------------------------------------------------------------- report


def pct(a, b):
    return f"{100.0 * a / b:.1f}%" if b else "-"


def fmt(x, nd=3):
    return "-" if x is None or (isinstance(x, float) and math.isnan(x)) else f"{x:.{nd}f}"


def analyse(label, recs, counts, out=sys.stdout):
    p = lambda *a: print(*a, file=out)
    tot = sum(r["budget"] for r in recs)
    noise = noise_from_duplicates(recs)
    for r in recs:
        c, a = r["chosen"], r["net_arg"]
        r["diff_raw"] = c != a
        r["diff"] = r["cls"][c] != r["cls"][a]
        qc, qa = r["q"][c], r["q"][a]
        r["dq"] = (qc - qa) if (r["diff"] and r["visits"][a] > 0 and r["visits"][c] > 0) else float("nan")
        r["net_unvisited"] = r["diff"] and r["visits"][a] == 0
        r["e1"], r["e2"], r["last"] = early_stop(r["visits"], r["q"], c, r["budget"], noise[:2])
        r["e2_3"] = early_stop(r["visits"], r["q"], c, r["budget"], noise[:2], z=3.0)[1]
        vis = [i for i, v in enumerate(r["visits"]) if v > 0]
        # policy-free view: the chosen arm's Q over a uniform pick among the visited arms, and over the runner-up
        r["dq_rand"] = qc - float(np.mean([r["q"][i] for i in vis])) if r["visits"][c] > 0 else float("nan")
        others = sorted((r["q"][i] for i in vis if i != c and r["cls"][i] != r["cls"][c]), reverse=True)
        top = max(r["visits"])
        fin = [i for i in vis if r["visits"][i] == top and r["cls"][i] != r["cls"][c]]
        r["dq_final"] = qc - max(r["q"][i] for i in fin) if fin else float("nan")
        r["single_class"] = len({r["cls"][i] for i in range(r["ncand"])}) == 1
        # finalists have equal visits (+-1); a margin from noise alone between two equal arms: E|X|, X ~ N(0, 2 s^2/N)
        se = math.sqrt(2.0) * se_arm(top, noise[:2]) if top > 0 else float("nan")
        r["null_margin"] = se * math.sqrt(2.0 / math.pi)
        r["margin_se"] = r["dq_final"] / se if not math.isnan(r["dq_final"]) else float("nan")
    by = defaultdict(list)
    for r in recs:
        by[TYPES.get(r["type"], str(r["type"]))].append(r)
    names = sorted(by, key=lambda k: -sum(r["budget"] for r in by[k]))
    unsearched = sorted(TYPES.get(k, str(k)) for k, v in counts.items() if v[0] and TYPES.get(k, str(k)) not in by)

    p(f"\n### {label}: {len(recs)} searched decisions, {tot} simulations\n")
    p(f"Root-arm Q noise from identical candidates with equal visits ({noise[2]} pairs): SE(N) = sqrt({noise[0]:.4f}^2"
      f" + {noise[1]:.4f}^2 / N); SE(4) {se_arm(4, noise[:2]):.3f}, SE(12) {se_arm(12, noise[:2]):.3f},"
      f" SE(48) {se_arm(48, noise[:2]):.3f}\n")
    if BY_DECIDER:
        bd = BY_DECIDER[-1]
        p("First-step decisions with >= 2 candidates by decider (1 search policy, 2 intended delegation) and skip"
          " reason: " + ", ".join(f"{TYPES.get(t, t)} d{d} s{s}: {n}" for (t, d, s), n in sorted(bd.items())) + "\n")
    p("| type | decisions (>=2 cand.) | searched | simulations | share | sims/decision | mean cand. |"
      " differ (raw) | differ (same-encoding merged) | dQ mean | dQ median | net pick unvisited |")
    p("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for n in names + ["all"]:
        rs = recs if n == "all" else by[n]
        sims = sum(r["budget"] for r in rs)
        if n == "all":
            dec = sum(v[0] for v in counts.values())
        else:
            dec = sum(v[0] for k, v in counts.items() if TYPES.get(k, str(k)) == n)
        d = [r for r in rs if r["diff"]]
        dq = np.array([r["dq"] for r in d if not math.isnan(r["dq"])])
        p(f"| {n} | {dec} | {len(rs)} | {sims} | {pct(sims, tot)} | {sims / max(1, len(rs)):.1f} |"
          f" {np.mean([r['ncand'] for r in rs]):.2f} | {pct(sum(r['diff_raw'] for r in rs), len(rs))} |"
          f" {pct(len(d), len(rs))} | {fmt(dq.mean() if len(dq) else None)} |"
          f" {fmt(float(np.median(dq)) if len(dq) else None)} | {sum(r['net_unvisited'] for r in rs)} |")

    # dQ distribution (all types)
    d = [r for r in recs if r["diff"] and not math.isnan(r["dq"])]
    dq = np.array([r["dq"] for r in d])
    if len(dq):
        edges = [-1, 0, 0.01, 0.02, 0.05, 0.1, 0.2, 1.01]
        hist = np.histogram(dq, bins=edges)[0]
        p("\nQ(chosen) - Q(net argmax), differing decisions with both visited, all types: "
          f"n {len(dq)}, mean {dq.mean():.4f}, median {np.median(dq):.4f}, p75 {np.quantile(dq, .75):.4f}, "
          f"p90 {np.quantile(dq, .9):.4f}\n")
        p("| dQ | <0 | 0-0.01 | 0.01-0.02 | 0.02-0.05 | 0.05-0.1 | 0.1-0.2 | >=0.2 |")
        p("| --- |" + " ---: |" * 7)
        p("| decisions | " + " | ".join(f"{h} ({pct(h, len(dq))})" for h in hist) + " |")
        # sims-weighted: how much of the search's simulations went to decisions it changed by more than x
        p("\nSimulations by outcome (all types): share of all simulations spent on decisions where the answer")
        p("| outcome | decisions | simulations | share of sims |\n| --- | ---: | ---: | ---: |")
        groups = [("same as net argmax", lambda r: not r["diff"]),
                  ("differs, dQ < 0.02", lambda r: r["diff"] and not math.isnan(r["dq"]) and r["dq"] < 0.02),
                  ("differs, 0.02 <= dQ < 0.05", lambda r: r["diff"] and not math.isnan(r["dq"]) and 0.02 <= r["dq"] < 0.05),
                  ("differs, dQ >= 0.05", lambda r: r["diff"] and not math.isnan(r["dq"]) and r["dq"] >= 0.05),
                  ("differs, net pick unvisited", lambda r: r["net_unvisited"])]
        for g, f in groups:
            rs = [r for r in recs if f(r)]
            s = sum(r["budget"] for r in rs)
            p(f"| {g} | {len(rs)} | {s} | {pct(s, tot)} |")

    p("\nPolicy-free view per type: Q(chosen) - mean Q of the visited arms (what a uniform pick would lose), and"
      " Q(chosen) - Q(other finalist) (the last round's margin); share of decisions where every candidate has the"
      " same encoding:\n")
    p("| type | dQ vs uniform mean | median | dQ vs other finalist mean | median | finalist margin < 0.02 |"
      " noise-only margin (mean) | margin < 1 SE | margin < 2 SE | all-identical candidates |")
    p("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for n in names + ["all"]:
        rs = recs if n == "all" else by[n]
        a = np.array([r["dq_rand"] for r in rs if not math.isnan(r["dq_rand"])])
        b = np.array([r["dq_final"] for r in rs if not math.isnan(r["dq_final"])])
        p(f"| {n} | {fmt(a.mean() if len(a) else None)} | {fmt(float(np.median(a)) if len(a) else None)} |"
          f" {fmt(b.mean() if len(b) else None)} | {fmt(float(np.median(b)) if len(b) else None)} |"
          f" {pct(int((b < 0.02).sum()), len(b))} |"
          f" {fmt(float(np.nanmean([r['null_margin'] for r in rs])))} |"
          f" {pct(sum(1 for r in rs if r['margin_se'] < 1), len(b))} |"
          f" {pct(sum(1 for r in rs if r['margin_se'] < 2), len(b))} |"
          f" {pct(sum(r['single_class'] for r in rs), len(rs))} |")

    ent_q = np.quantile([r["net_ent"] for r in recs], [0, .2, .4, .6, .8, 1.0])
    ent_q[-1] += 1e-9
    for title, key, bins in (
            ("network policy entropy / log(#candidates), quintiles", "net_ent", list(ent_q)),
            ("root estimate (leaf network value of the root, root seat)", "root", [0, .1, .3, .7, .9, 1.0001])):
        p(f"\nSplit by {title} (all types):\n")
        p("| bin | searched | share of sims | differ | dQ mean | dQ median | dQ >= 0.05 among searched |")
        p("| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
        for lo, hi in zip(bins[:-1], bins[1:]):
            rs = [r for r in recs if lo <= r[key] < hi]
            if not rs:
                continue
            dd = [r for r in rs if r["diff"]]
            dq = np.array([r["dq"] for r in dd if not math.isnan(r["dq"])])
            big = sum(1 for r in dd if not math.isnan(r["dq"]) and r["dq"] >= .05)
            p(f"| {lo:.4f}-{min(hi, 1):.4f} | {len(rs)} | {pct(sum(r['budget'] for r in rs), tot)} |"
              f" {pct(len(dd), len(rs))} | {fmt(dq.mean() if len(dq) else None)} |"
              f" {fmt(float(np.median(dq)) if len(dq) else None)} | {pct(big, len(rs))} |")

    p("\nSequential halving early stop (constant-mean assumption; share of each type's simulations):\n")
    p("| type | k=2 share | last round share of sims | E1 worst-case saved | E2 (z=2) saved | E2 (z=3) saved |")
    p("| --- | ---: | ---: | ---: | ---: | ---: |")
    for n in names + ["all"]:
        rs = recs if n == "all" else by[n]
        sims = sum(r["budget"] for r in rs)
        k2 = sum(1 for r in rs if sum(1 for v in r["visits"] if v > 0) == 2)
        p(f"| {n} | {pct(k2, len(rs))} | {pct(sum(r['last'] * r['budget'] for r in rs), sims)} |"
          f" {pct(sum(r['e1'] for r in rs), sims)} | {pct(sum(r['e2'] for r in rs), sims)} |"
          f" {pct(sum(r['e2_3'] for r in rs), sims)} |")

    # candidate count profile
    p("\nCandidates per searched decision (all types):\n")
    p("| candidates | searched | share of sims | differ |\n| --- | ---: | ---: | ---: |")
    for lo, hi, name in ((2, 3, "2"), (3, 5, "3-4"), (5, 9, "5-8"), (9, 17, "9-16"), (17, 10 ** 6, "17+")):
        rs = [r for r in recs if lo <= r["ncand"] < hi]
        if rs:
            p(f"| {name} | {len(rs)} | {pct(sum(r['budget'] for r in rs), tot)} |"
              f" {pct(sum(r['diff'] for r in rs), len(rs))} |")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--run", action="append", required=True, help="label@glob of shard folders")
    ap.add_argument("--out", required=True)
    ap.add_argument("--threads", type=int, default=2)
    a = ap.parse_args()
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = a.threads
    so.inter_op_num_threads = 1
    sess = ort.InferenceSession(a.model, so, providers=["CPUExecutionProvider"])
    os.makedirs(a.out, exist_ok=True)
    runs = defaultdict(list)
    for spec in a.run:
        label, pat = spec.split("@", 1)
        for d in sorted(glob.glob(pat)):
            runs[label] += sorted(glob.glob(os.path.join(d, "*.arrow")))
    all_recs, all_counts = [], defaultdict(lambda: [0, 0])
    for label, paths in runs.items():
        print(f"{label}: {len(paths)} shards", file=sys.stderr)
        recs, counts = collect(paths, sess)
        np.save(os.path.join(a.out, f"rows-{label}.npy"), np.array(recs, dtype=object), allow_pickle=True)
        analyse(label, recs, counts)
    print("", file=sys.stderr)


if __name__ == "__main__":
    main()
