"""Offline comparison of trained arms on one test split (docs/league.md "Comparing training arms").

The number is fixed before any result (gen1 comparison plan, 2026-12-16): per matchup (our deck vs opponent deck) the
mean policy cross-entropy against the completed-Q search target plus the mean value BCE against the real results,
then the equal-weight mean over matchups. Lower is better. Noise: a bootstrap over matches (paired between arms:
every draw resamples the matches once and scores every arm on it). An arm replaces the reference only if the 95%
interval of its difference from the reference lies wholly below zero; if several do, the lowest. Guard: no deck's own
average (the mean over the matchups our deck plays) may be worse than the reference's with the interval wholly above
zero; if one is, the verdict is "ask the user".

    python -m magicdosa.arm_compare --split <train dir>/split.json --runs <run> ... --league-config league.json \\
        --arm A=<A>/best.pt --arm B=<B>/best.pt --arm C=<C>/best.pt --reference A [--boot 2000] [--out DIR]

Choice arms are those named by --choose (default: every arm except the reference). Other arms (--arm A5=...) are
scored and reported, but never chosen."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

FIELDS = 4   # policy CE sum, policy rows, value BCE sum, value rows


def per_row(net, table, target) -> Dict[str, np.ndarray]:
    """Per row: policy CE against the target (nan where the row has no policy target) and value BCE against the real
    result (nan where it has no value label). Real results: the batch is built without a value target."""
    import torch
    import torch.nn.functional as F
    from .finetune import batches
    from .model import to_tensors
    net.eval()
    n = table.num_rows
    ce, bce = np.full(n, np.nan), np.full(n, np.nan)
    with torch.no_grad():
        for b in batches(table, np.arange(n), 512, None, shuffle=False, target=target):
            x = to_tensors(b["inputs"])
            logits, value, _ = net(x)
            y = b["targets"]
            rows = b["rows"]
            c = -(torch.from_numpy(y["policy_target"]) * F.log_softmax(logits, -1).clamp(min=-1e4)).sum(-1).numpy()
            v = F.binary_cross_entropy(value, torch.from_numpy(y["result"]), reduction="none").numpy()
            ce[rows] = np.where(y["policy_mask"], c, np.nan)
            bce[rows] = np.where(y["value_mask"], v, np.nan)
    return {"ce": ce, "bce": bce}


def aggregate(ce: np.ndarray, bce: np.ndarray, match: np.ndarray, matchup: np.ndarray, m: int, k: int) -> np.ndarray:
    """[matches, matchups, FIELDS] sums: the unit of the bootstrap is the match."""
    out = np.zeros((m, k, FIELDS))
    p, v = ~np.isnan(ce), ~np.isnan(bce)
    np.add.at(out, (match[p], matchup[p], 0), ce[p])
    np.add.at(out, (match[p], matchup[p], 1), 1.0)
    np.add.at(out, (match[v], matchup[v], 2), bce[v])
    np.add.at(out, (match[v], matchup[v], 3), 1.0)
    return out


def scores(totals: np.ndarray, groups: Sequence[Sequence[int]] | None = None) -> np.ndarray:
    """totals [draws, matchups, FIELDS] -> [draws] equal-weight mean over matchups of (mean CE + mean BCE); with
    `groups` (matchup indices per deck) -> [draws, decks] (the same per deck)."""
    with np.errstate(invalid="ignore", divide="ignore"):
        per = totals[..., 0] / totals[..., 1] + totals[..., 2] / totals[..., 3]      # [draws, matchups], nan if empty
    if groups is None:
        return np.nanmean(per, axis=1)
    return np.stack([np.nanmean(per[:, g], axis=1) for g in groups], axis=1)


def bootstrap_weights(m: int, draws: int, seed: int) -> np.ndarray:
    return np.random.default_rng(seed).multinomial(m, np.full(m, 1.0 / m), size=draws).astype(np.float64)


def interval(x: np.ndarray) -> List[float]:
    return [float(np.percentile(x, 2.5)), float(np.percentile(x, 97.5))]


def decide(agg: Dict[str, np.ndarray], reference: str, choose: Sequence[str], decks: Dict[str, List[int]],
           draws: int = 2000, seed: int = 1) -> Dict:
    """The fixed rule on per-arm [matches, matchups, FIELDS] sums."""
    ref = agg[reference]
    m = ref.shape[0]
    w = bootstrap_weights(m, draws, seed)
    groups = list(decks.values())
    boot = {a: np.einsum("dm,mkf->dkf", w, x) for a, x in agg.items()}
    point = {a: float(scores(x.sum(0, keepdims=True))[0]) for a, x in agg.items()}
    deck_point = {a: dict(zip(decks, scores(x.sum(0, keepdims=True), groups)[0].tolist())) for a, x in agg.items()}
    ref_s, ref_d = scores(boot[reference]), scores(boot[reference], groups)
    out: Dict = {"reference": reference, "matches": m, "draws": draws, "seed": seed, "arms": {}}
    winners = []
    for a in agg:
        s, d = scores(boot[a]), scores(boot[a], groups)
        diff = s - ref_s
        row = {"score": point[a], "by_deck": deck_point[a], "diff_vs_reference": point[a] - point[reference],
               "diff_interval": interval(diff) if a != reference else None, "chosen_set": a in choose}
        if a != reference:
            dd = d - ref_d
            row["deck_diff"] = {deck: {"diff": deck_point[a][deck] - deck_point[reference][deck],
                                       "interval": interval(dd[:, i])} for i, deck in enumerate(decks)}
            row["beats_reference"] = bool(a in choose and row["diff_interval"][1] < 0)
            row["worse_decks"] = [deck for deck, v in row["deck_diff"].items() if v["interval"][0] > 0]
            if row["beats_reference"]:
                winners.append(a)
        out["arms"][a] = row
    pick = min(winners, key=lambda a: point[a]) if winners else reference
    out["choice"] = pick
    out["ask_user"] = bool(pick != reference and out["arms"][pick]["worse_decks"])
    out["verdict"] = (f"{pick} (replaces {reference})" if pick != reference else f"{reference} (no arm beats it)") + \
        ("; ASK THE USER: worse decks " + ", ".join(out["arms"][pick]["worse_decks"]) if out["ask_user"] else "")
    return out


def split_overlap(test_split: str, prior_splits: Sequence[str], runs: Sequence[str], parts=("train", "val")) -> Dict:
    """Shards and match keys of the test part that an arm trained or validated on: the `parts` of each earlier
    split.json (the training run of a start model such as gen1a). Zero on both means the test is clean for that arm."""
    from .finetune import match_key_of
    test = [Path(p).resolve() for p in json.loads(Path(test_split).read_text(encoding="utf-8"))["test"]]
    test_keys = {match_key_of(p, runs) for p in test}
    out = {}
    for sp in prior_splits:
        d = json.loads(Path(sp).read_text(encoding="utf-8"))
        seen = [Path(p).resolve() for part in parts for p in d.get(part, [])]
        keys = {match_key_of(p, runs) for p in seen}
        out[str(sp)] = {"test_shards": len(test), "prior_shards": len(seen),
                        "shared_shards": len(set(test) & set(seen)), "shared_match_keys": len(test_keys & keys)}
    return out


def load_test(split_file: str, runs: Sequence[str], protocols: Sequence[int], part: str = "test"):
    from . import shards
    from .finetune import load, match_key_of
    paths = [Path(p) for p in json.loads(Path(split_file).read_text(encoding="utf-8"))[part]]
    matchups: List[str] = []
    games: List[int] = []
    keys: List[str] = []
    table = load(paths, protocols, None, matchups, games, keys, runs)
    names = [shards.feature_names(table, g) for g in ("global", "token", "candidate")]
    return table, np.array(matchups), np.array(keys), dict(zip(("global", "token", "candidate"), names))


def run(split_file: str, runs: Sequence[str], league_config: Optional[str], arms: Dict[str, str], reference: str,
        choose: Optional[Sequence[str]] = None, draws: int = 2000, seed: int = 1, protocols: Sequence[int] = (),
        part: str = "test", threads: int = 2, prior_splits: Sequence[str] = ()) -> Dict:
    from .finetune import completed_q_target, league_defaults, load_net
    from .pretrain import _setup_threads
    _setup_threads(threads)
    q_floor = None
    if league_config:
        q_floor = league_defaults(league_config).get("q_floor")
    target = completed_q_target(q_floor=q_floor)
    table, labels, keys, features = load_test(split_file, runs, protocols, part)
    uk, match = np.unique(keys, return_inverse=True)
    um, matchup = np.unique(labels, return_inverse=True)
    decks: Dict[str, List[int]] = {}
    for i, name in enumerate(um):
        decks.setdefault(name.split(" vs ")[0], []).append(i)
    agg, rows = {}, {}
    for name, path in arms.items():
        net, _ = load_net(path, features)
        r = per_row(net, table, target)
        agg[name] = aggregate(r["ce"], r["bce"], match, matchup, len(uk), len(um))
        rows[name] = {"policy_rows": int((~np.isnan(r["ce"])).sum()), "value_rows": int((~np.isnan(r["bce"])).sum())}
    ch = list(choose) if choose is not None else [a for a in arms if a != reference]
    out = decide(agg, reference, ch, decks, draws, seed)
    out["matchups"] = {str(n): int(np.isin(matchup, [i]).sum()) for i, n in enumerate(um)}
    out["rows"] = rows
    out["part"] = part
    if prior_splits:
        out["overlap"] = split_overlap(split_file, prior_splits, runs)
        if any(v["shared_shards"] or v["shared_match_keys"] for v in out["overlap"].values()):
            out["verdict"] += "; TEST OVERLAPS A PRIOR TRAINING SPLIT, the comparison is not clean"
    return out


def markdown(res: Dict) -> str:
    ref = res["reference"]
    lines = [f"Arms on the {res['part']} split, {res['matches']} matches, {res['draws']} paired bootstrap draws "
             f"(reference {ref}). Score = per matchup (policy CE + value BCE), equal-weight mean; lower is better.", "",
             "| arm | score | diff vs ref | 95% interval | in the choice | beats ref | worse decks |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for a, r in res["arms"].items():
        iv = r["diff_interval"]
        lines.append(f"| {a} | {r['score']:.4f} | {r['diff_vs_reference']:+.4f} | "
                     f"{'-' if iv is None else f'[{iv[0]:+.4f}, {iv[1]:+.4f}]'} | {'yes' if r['chosen_set'] else 'no'} | "
                     f"{'-' if iv is None else ('yes' if r['beats_reference'] else 'no')} | "
                     f"{', '.join(r.get('worse_decks', [])) or '-'} |")
    decks = list(next(iter(res["arms"].values()))["by_deck"])
    lines += ["", "Per deck (our deck's own average over its matchups), difference vs the reference with 95% interval:", "",
              "| arm | " + " | ".join(decks) + " |", "| --- |" + " --- |" * len(decks)]
    for a, r in res["arms"].items():
        if a == ref:
            lines.append(f"| {a} | " + " | ".join(f"{r['by_deck'][d]:.4f}" for d in decks) + " |")
        else:
            lines.append(f"| {a} | " + " | ".join(
                f"{r['deck_diff'][d]['diff']:+.4f} [{r['deck_diff'][d]['interval'][0]:+.4f}, "
                f"{r['deck_diff'][d]['interval'][1]:+.4f}]" for d in decks) + " |")
    if res.get("overlap"):
        lines += ["", "Overlap of the test part with the train and val parts of earlier splits (must be 0):", "",
                  "| earlier split.json | test shards | its train+val shards | shared shards | shared match keys |",
                  "| --- | --- | --- | --- | --- |"]
        lines += [f"| {k} | {v['test_shards']} | {v['prior_shards']} | {v['shared_shards']} | {v['shared_match_keys']} |"
                  for k, v in res["overlap"].items()]
    lines += ["", f"**Verdict: {res['verdict']}**"]
    return "\n".join(lines) + "\n"


def main(argv: Optional[Sequence[str]] = None) -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--split", required=True, help="split.json of the training run (its test part is scored)")
    p.add_argument("--runs", nargs="+", required=True, help="the run folders the shards lie under (match keys)")
    p.add_argument("--league-config")
    p.add_argument("--arm", action="append", required=True, help="NAME=checkpoint.pt (repeat)")
    p.add_argument("--reference", required=True)
    p.add_argument("--choose", nargs="*", help="arms in the choice (default: all but the reference)")
    p.add_argument("--boot", type=int, default=2000)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--protocols", type=int, nargs="*", default=[])
    p.add_argument("--part", default="test", choices=("test", "val"))
    p.add_argument("--threads", type=int, default=2)
    p.add_argument("--prior-split", action="append", default=[],
                   help="split.json of an earlier training run (e.g. gen1a's): its train and val shards must not be in "
                        "the test part; the overlap is counted and printed (repeat)")
    p.add_argument("--out", help="folder for arm-compare.json and arm-compare.md")
    a = p.parse_args(argv)
    arms = dict(x.split("=", 1) for x in a.arm)
    if a.reference not in arms:
        raise SystemExit(f"--reference {a.reference} is not one of the arms")
    res = run(a.split, a.runs, a.league_config, arms, a.reference, a.choose, a.boot, a.seed, a.protocols, a.part,
              a.threads, a.prior_split)
    md = markdown(res)
    print(md)
    if a.out:
        out = Path(a.out)
        out.mkdir(parents=True, exist_ok=True)
        (out / "arm-compare.json").write_text(json.dumps(res, indent=1, ensure_ascii=False), encoding="utf-8")
        (out / "arm-compare.md").write_text(md, encoding="utf-8")


if __name__ == "__main__":
    main()
