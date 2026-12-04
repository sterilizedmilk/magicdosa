"""Generation-0 pretraining on Forge AI imitation shards (CPU).

    python -m magicdosa.pretrain --runs <run dir>... --out <dir> [--threads 4] [--epochs 1] [--max-steps N]

Writes to --out: `log.jsonl` (training and evaluation lines), `best.pt` (lowest validation value loss),
`checkpoint.pt` (latest), `curves.csv` / `curves.json` (per evaluation point, a fixed training sample and validation,
value and policy apart; `curves.png` with matplotlib), `metrics.json` (best.pt on validation and the held-out sets),
`split.json` (which games went where).
Losses: cross-entropy of the policy against Forge AI's chosen candidate (policy rows) + binary cross-entropy of the
value against the game result (value rows), weights 1/1, + `--aux-outcome-weight` (0.25) x the cross-entropy of the
training-only "outcome within a horizon" head (magicdosa.outcome) on the same value rows (the same at most 32 per game).
Weight 0 builds no auxiliary head. Evaluation adds value AUC / ECE per own-turn bucket (1-3, 4-6, 7+: the deciding
seat's own turns, not game turns) and the auxiliary head's log loss and calibration per bucket and horizon.

The decided phase-4 value recipe applies to gen0 too (coordinator 2026-11-29, pre-gen0 audit B3): the value loss reads
at most `--value-positions-per-game` (32) rows of each game, drawn anew each pass; the run is evaluated at `--evals`
points; best.pt is the checkpoint with the lowest validation value loss (the value head overfits within the first
half epoch). Games are split by match (crc32 of the match key), so every game is in exactly one of train,
validation (`--val`, picks best.pt) and held out (`--holdout`, reported only).
"""

from __future__ import annotations

import argparse
import json
import os
import time
from pathlib import Path
from typing import Dict, Iterable, List

import numpy as np


def _setup_threads(n: int) -> None:
    for var in ("OMP_NUM_THREADS", "MKL_NUM_THREADS"):
        os.environ.setdefault(var, str(n))
    import torch
    torch.set_num_threads(n)
    try:
        torch.set_num_interop_threads(1)
    except RuntimeError:  # already set, or parallel work started (a second run in the same process, e.g. tests)
        pass


def losses(net, b) -> Dict[str, "object"]:
    import torch
    import torch.nn.functional as F
    from .model import to_tensors
    x = to_tensors(b["inputs"])
    y = b["targets"]
    logits, value, pooled = net(x)
    pm = torch.from_numpy(y["policy_mask"])
    vm = torch.from_numpy(y["value_mask"])
    chosen = torch.from_numpy(y["chosen"])
    ce = F.cross_entropy(logits, chosen, reduction="none")
    policy = (ce * pm).sum() / pm.sum().clamp(min=1)
    bce = F.binary_cross_entropy(value, torch.from_numpy(y["result"]), reduction="none")
    value_loss = (bce * vm).sum() / vm.sum().clamp(min=1)
    out = {"policy": policy, "value": value_loss, "logits": logits, "value_out": value}
    if getattr(net.config, "aux_outcome", False):
        o_logits = net.outcome_logits(pooled)
        cls = torch.from_numpy(y["outcome"])
        am = vm & (cls >= 0)
        o_ce = F.cross_entropy(o_logits, cls.clamp(min=0), reduction="none")
        out["aux"] = (o_ce * am).sum() / am.sum().clamp(min=1)
        out["aux_probs"] = torch.softmax(o_logits, -1)
    return out


def evaluate(net, paths: List[Path], batch_size: int = 512) -> Dict[str, object]:
    """Top-1 agreement with Forge AI's choice and policy cross-entropy (policy rows), overall, on steps with 2+
    candidates, and per decision type; value BCE, Brier score, accuracy (P(win) > 0.5 vs result), AUC and ECE over
    every value row (evaluation takes no per-game subsample); the same per own-turn bucket (`by_own_turn`), and the
    auxiliary outcome head's log loss and calibration overall and per bucket and horizon (`aux`), when the net has it."""
    import torch
    from . import imitation
    from .finetune import auc
    from .measure import value_errors
    from . import outcome
    net.eval()
    hit, n_type, hit_type, multi_hit, multi_n = 0, {}, {}, 0, 0
    ce, n = 0.0, 0
    from .value_target import GapAccumulator
    v_all, r_all, own_all, cls_all, aux_all = [], [], [], [], []
    gap = GapAccumulator()
    rng = np.random.default_rng(0)
    with torch.no_grad():
        for b in imitation.stream(paths, batch_size, rng, shuffle=False):
            out = losses(net, b)
            y = b["targets"]
            gap.add(out["value_out"].numpy(), y["gap_self"], y["gap_next"], y["my_turn"], y["value_mask"])
            pred = out["logits"].argmax(-1).numpy()
            ok = (pred == y["chosen"]) & y["policy_mask"]
            k = int(y["policy_mask"].sum())
            n += k
            ce += float(out["policy"]) * k
            hit += int(ok.sum())
            multi = y["policy_mask"] & (y["n_candidates"] >= 2)
            multi_n += int(multi.sum())
            multi_hit += int((ok & multi).sum())
            dtypes = b["inputs"]["decision_type"]
            for t in np.unique(dtypes[y["policy_mask"]]):
                sel = (dtypes == t) & y["policy_mask"]
                n_type[int(t)] = n_type.get(int(t), 0) + int(sel.sum())
                hit_type[int(t)] = hit_type.get(int(t), 0) + int((ok & sel).sum())
            vm = y["value_mask"]
            v_all.append(out["value_out"].numpy()[vm])
            r_all.append(y["result"][vm])
            own_all.append(y["own_turn"][vm])
            cls_all.append(y["outcome"][vm])
            if "aux_probs" in out:
                aux_all.append(out["aux_probs"].numpy()[vm])
    v = np.concatenate(v_all) if v_all else np.zeros(0)
    r = np.concatenate(r_all) if r_all else np.zeros(0)
    ve = value_errors(v, r)
    base = float(r.mean()) if len(r) else 0.0
    own = np.concatenate(own_all) if own_all else np.zeros(0, np.int64)
    cls = np.concatenate(cls_all) if cls_all else np.zeros(0, np.int64)
    extra = {"by_own_turn": outcome.value_by_bucket(v, r, own), "draw_rate": outcome.draw_rate(cls),
             "time_gap": gap.result()}
    if aux_all:
        extra["aux"] = outcome.aux_by_bucket(np.concatenate(aux_all), cls, own)
    return {**extra,
        "policy_rows": n, "policy_ce": ce / max(n, 1), "top1": hit / max(n, 1),
        "multi_rows": multi_n, "top1_multi": multi_hit / max(multi_n, 1),
        "per_type": {t: {"rows": n_type[t], "top1": hit_type[t] / n_type[t]} for t in sorted(n_type)},
        "value_rows": int(len(r)), "value_bce": ve.get("bce", float("nan")), "brier": ve.get("brier", float("nan")),
        "ece": ve.get("ece", float("nan")), "auc": auc(v, r) if len(r) else float("nan"),
        "value_accuracy": float(((v > 0.5) == (r > 0.5)).mean()) if len(r) else float("nan"),
        "brier_base_rate": base * (1 - base),
    }


def main(argv: Iterable[str] | None = None) -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--runs", nargs="+", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--vocab", default=str(Path(__file__).resolve().parents[2] / "agent-core" / "src" / "main"
                                          / "resources" / "magicdosa" / "agent" / "encoder" / "vocab.tsv"))
    p.add_argument("--threads", type=int, default=4)
    p.add_argument("--epochs", type=float, default=1.0)
    p.add_argument("--max-steps", type=int, default=0)
    p.add_argument("--batch", type=int, default=256)
    p.add_argument("--lr", type=float, default=1e-3)
    p.add_argument("--weight-decay", type=float, default=1e-4)
    p.add_argument("--d-model", type=int, default=128, help="default 128x3, ModelConfig's size; FF is 2 x d_model")
    p.add_argument("--layers", type=int, default=3)
    p.add_argument("--heads", type=int, default=4)
    p.add_argument("--holdout", type=float, default=0.05, help="fraction of matches held out (reported only)")
    p.add_argument("--val", type=float, default=0.05, help="fraction of matches for validation (picks best.pt)")
    p.add_argument("--holdout-pairing", default="",
                   help="<run>:<our deck>-vs-<opponent deck>: every game of that pairing in that run is a second "
                        "held-out set (default none)")
    p.add_argument("--value-positions-per-game", type=int, default=32,
                   help="value loss on at most N rows per game, drawn anew each pass (0: every row)")
    p.add_argument("--aux-outcome-weight", type=float, default=0.25,
                   help="weight of the auxiliary outcome-within-a-horizon loss relative to the value loss "
                        "(magicdosa.outcome; 0: no auxiliary head)")
    p.add_argument("--value-target", default="boundary-lambda", choices=("mc", "boundary-lambda"),
                   help="value target (magicdosa.value_target, F4): mc = the game result; boundary-lambda = "
                        "lambda * result + (1 - lambda) * V'(the seat's turn-boundary row next turn)")
    p.add_argument("--value-lambda", type=float, default=0.6,
                   help="lambda of boundary-lambda (default 0.6, user decision 2026-12-05)")
    p.add_argument("--value-target-net", default="",
                   help="checkpoint of the fixed target network V' (boundary-lambda); generation 0: the network "
                        "trained on the result")
    p.add_argument("--no-boundary-value-rows", action="store_true",
                   help="leave the turn-boundary rows (shard schema 12) out of the value loss")
    p.add_argument("--ablate", default="",
                   help="comma-separated input ablations (model.ABLATIONS: rest, potential_cast, enc10); "
                        "the network ignores those inputs, also in the exported ONNX")
    p.add_argument("--evals", type=int, default=0,
                   help="evaluation points over the run (0: max(4, ceil(epochs))); best.pt = lowest val value loss")
    p.add_argument("--train-eval-games", type=int, default=-1,
                   help="training games evaluated at each point for the train curves (-1: as many as validation)")
    p.add_argument("--eval-limit", type=int, default=0, help="games per held-out set in the final evaluation (0 = all)")
    p.add_argument("--log-every", type=int, default=100)
    p.add_argument("--checkpoint-every", type=int, default=1000)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--fill-reference", nargs="+", default=[],
                   help="live agent-core shard dirs or globs: the training games' per-column fill must match them "
                        "(magicdosa.fill; audit 2026-12-03); required unless --no-fill-check")
    p.add_argument("--fill-games", type=int, default=200, help="games read from each side for the fill check")
    p.add_argument("--fill-allow", default="", help="comma-separated columns left out of the fill check")
    p.add_argument("--no-fill-check", action="store_true", help="skip the fill check (tests only)")
    a = p.parse_args(argv)
    _setup_threads(a.threads)

    import torch
    from . import imitation, shards, versions
    from .finetune import write_curves
    from .model import ModelConfig, PlayNet, ablation_config

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    run, name = a.holdout_pairing.split(":") if a.holdout_pairing else (None, None)
    split = imitation.split_games(a.runs, a.holdout, run, name, val=a.val)
    if not split.train or not split.val:
        raise SystemExit(f"pretrain needs training and validation games: {split.summary()}")
    (out / "split.json").write_text(json.dumps({k: [str(x) for x in v] for k, v in vars(split).items()}, indent=0))
    if not a.no_fill_check:
        if not a.fill_reference:
            raise SystemExit("pretrain needs --fill-reference <live shard dirs> (or --no-fill-check): training data "
                             "must fill each input the way live agent-core does (magicdosa.fill)")
        from . import fill
        ok, text, js = fill.check(split.train, a.fill_reference, a.fill_games,
                                  [x for x in a.fill_allow.split(",") if x])
        (out / "fill-check.txt").write_text(text + "\n", encoding="utf-8")
        (out / "fill-check.json").write_text(json.dumps(js, indent=1), encoding="utf-8")
        if not ok:
            raise SystemExit("fill check failed (training data and live agent-core fill inputs differently):\n" + text)
    from . import value_target
    has_boundary = any(shards.boundary_rows(imitation.read_imitation_shard(p)).any() for p in split.train[:20])
    if a.value_target != "mc" and not has_boundary:
        raise SystemExit("--value-target boundary-lambda needs turn-boundary rows (shard schema 12; ImitationShards "
                         "--boundary)")
    spec = value_target.Spec(kind=a.value_target, lam=a.value_lambda if a.value_target != "mc" else 1.0,
                             boundary_rows=has_boundary and not a.no_boundary_value_rows,
                             target_sha=value_target.sha256(a.value_target_net) if a.value_target_net else "")
    vprime = None
    if spec.kind != value_target.MC:
        if not a.value_target_net:
            raise SystemExit("--value-target boundary-lambda (the default) needs --value-target-net: generation 0 first "
                         "trains V' with --value-target mc, then the real run passes it")
        cache = out / "value-target-cache.json"
        vprime = value_target.load_cache(cache, spec.target_sha)
        if vprime is None:
            t1 = time.time()
            vprime = value_target.precompute(a.value_target_net, split.train, read=imitation.read_imitation_shard)
            value_target.save_cache(cache, vprime, spec.target_sha)
            print(json.dumps({"event": "value_target_cache", "boundary_rows": len(vprime),
                              "seconds": round(time.time() - t1, 1)}), flush=True)
    vt = (spec, vprime)
    first = imitation.read_imitation_shard(split.train[0])
    features = {g: shards.feature_names(first, g) for g in ("global", "token", "candidate")}
    config = ModelConfig(vocab=shards.vocab_sizes(a.vocab),
                         global_width=len(features["global"]), token_width=len(features["token"]),
                         candidate_width=len(features["candidate"]),
                         d_model=a.d_model, n_layers=a.layers, n_heads=a.heads, d_ff=2 * a.d_model,
                         aux_outcome=a.aux_outcome_weight > 0,
                         **ablation_config([n for n in a.ablate.split(",") if n], features))
    torch.manual_seed(a.seed)
    net = PlayNet(config)
    opt = torch.optim.AdamW(net.parameters(), lr=a.lr, weight_decay=a.weight_decay)
    rows = imitation.count_rows(split.train)
    steps_per_epoch = max(1, rows // a.batch)
    total = max(a.max_steps or int(a.epochs * rows / a.batch), 1)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=a.lr, total_steps=total, pct_start=0.05)
    n_evals = a.evals or max(4, int(np.ceil(a.epochs)))
    eval_at = sorted({max(1, int(round(total * (i + 1) / n_evals))) for i in range(n_evals)})
    n_tr = len(split.val) if a.train_eval_games < 0 else a.train_eval_games
    pick = np.random.default_rng(a.seed + 7).choice(len(split.train), size=min(n_tr, len(split.train)), replace=False)
    train_eval = [split.train[i] for i in sorted(pick.tolist())]
    log = open(out / "log.jsonl", "a", encoding="utf-8")

    def write(entry):
        log.write(json.dumps(entry) + "\n")
        log.flush()
        print(json.dumps(entry), flush=True)

    write({"event": "start", "value_target": spec.to_json(), "split": split.summary(), "train_rows": rows, "steps": total, "eval_at": eval_at,
           "threads": a.threads, "params": sum(p.numel() for p in net.parameters()), "args": vars(a)})
    rng = np.random.default_rng(a.seed)
    fresh = lambda: {"policy": 0.0, "value": 0.0, "aux": 0.0, "top1": 0.0, "n": 0}
    step, t0, acc = 0, time.time(), fresh()
    curves: List[Dict[str, object]] = []
    best, best_step = float("inf"), 0

    def save(file):
        torch.save({"config": config.__dict__, "state": net.state_dict(), "step": step,
                    "model_version": versions.MODEL_VERSION, "encoder_version": versions.ENCODER_VERSION,
                    "vocab_version": versions.VOCAB_VERSION, "features": features,
                    "value_target": spec.to_json()}, out / file)

    while step < total:
        for b in imitation.stream(split.train, a.batch, rng, value_per_game=a.value_positions_per_game, vt=vt):
            net.train()
            terms = losses(net, b)
            loss = terms["policy"] + terms["value"]
            if "aux" in terms:
                loss = loss + a.aux_outcome_weight * terms["aux"]
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
            opt.step()
            sched.step()
            step += 1
            y = b["targets"]
            pred = terms["logits"].detach().argmax(-1).numpy()
            pm = y["policy_mask"]
            acc["policy"] += float(terms["policy"].detach())
            acc["value"] += float(terms["value"].detach())
            acc["aux"] += float(terms["aux"].detach()) if "aux" in terms else 0.0
            acc["top1"] += float(((pred == y["chosen"]) & pm).sum() / max(pm.sum(), 1))
            acc["n"] += 1
            if step % a.log_every == 0:
                k = acc["n"]
                write({"event": "train", "step": step, "of": total, "policy": acc["policy"] / k,
                       "value": acc["value"] / k, "aux": acc["aux"] / k, "top1": acc["top1"] / k,
                       "lr": sched.get_last_lr()[0],
                       "elapsed_s": round(time.time() - t0, 1)})
                acc = fresh()
            if step % a.checkpoint_every == 0:
                save("checkpoint.pt")
            if step in eval_at:
                ev, tr = evaluate(net, split.val), evaluate(net, train_eval)
                point = {"step": step, "epoch": round(step / steps_per_epoch, 3),
                         "train_policy_ce": tr["policy_ce"], "val_policy_ce": ev["policy_ce"],
                         "train_value_bce": tr["value_bce"], "val_value_bce": ev["value_bce"],
                         "train_auc": tr["auc"], "val_auc": ev["auc"], "train_ece": tr["ece"], "val_ece": ev["ece"],
                         "val_top1": ev["top1"], "val_brier": ev["brier"], "elapsed_s": round(time.time() - t0, 1)}
                for bucket, m in ev["by_own_turn"].items():
                    point[f"val_auc_own{bucket}"] = m.get("auc")
                    point[f"val_ece_own{bucket}"] = m.get("ece")
                for part in ("own_turn", "opponent_turn"):
                    point[f"val_time_gap_{part}"] = ev["time_gap"][part]["mean"]
                if "aux" in ev:
                    for k, m in ev["aux"]["all"].items():
                        point[f"val_aux{k}_log_loss"] = m["log_loss"]
                curves.append(point)
                write({"event": "eval", **point})
                if ev["value_bce"] < best:
                    best, best_step = ev["value_bce"], step
                    save("best.pt")
                write_curves(out, curves)
            if step >= total:
                break
    save("checkpoint.pt")
    train_s = time.time() - t0
    net.load_state_dict(torch.load(str(out / "best.pt"), map_location="cpu")["state"])
    metrics = {"train_seconds": round(train_s, 1), "steps": step, "threads": a.threads, "best_step": best_step,
               "best_epoch": round(best_step / steps_per_epoch, 3), "best_by": "validation value loss",
               "best_val_value_bce": best}
    for key, games in (("val", split.val), ("held_out", split.held_out), ("held_out_pairing", split.held_out_pairing)):
        if games:
            games = games[:a.eval_limit] if a.eval_limit else games
            t1 = time.time()
            metrics[key] = evaluate(net, games)
            metrics[key]["games"] = len(games)
            metrics[key]["eval_seconds"] = round(time.time() - t1, 1)
    (out / "metrics.json").write_text(json.dumps(metrics, indent=1))
    write({"event": "done", **metrics})


if __name__ == "__main__":
    main()
