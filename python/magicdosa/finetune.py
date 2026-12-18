"""Generation-1 training on search shards: fine-tune a checkpoint on search visit ratios and game results (CPU).

    python -m magicdosa.finetune --runs <run dir>... --init <checkpoint.pt> --out <dir> [--threads 4] [--epochs 8]

Targets (design 학습·평가 "학습·보상", planning decision 2026-11-25 decision 3):
- policy (`--policy-target`, default completed-q, coordinator 2026-11-28): the completed-Q distribution
  (targets.completed_q, `--c-visit 50 --c-scale 0.1`) of rows whose search completed (search_status 1) and recorded
  N and Q per candidate (shard schema 2; unvisited candidates take v_mix, `--q-normalize on` stretches q_hat per
  row); with `visits`, the search visit ratios of searched model rows. Everything
  else is value-only: protocol 15/16 shards under completed-q, skipped or aborted searches, intended delegations
  (Forge AI chose), shadow-recovery failures and failed searches. A chosen action is never a policy target.
- value: the deciding seat's game result on every row (`shards.value_target_rows`: no sideboard rows, draws 0.5,
  no game with an unintended fallback).
Optionally imitation games (`--imitation`) add value rows only (their policy is Forge AI's, never a gen-1 target).

Games are split by match (crc32 of `<run>/<match>`: both seats' shards and every game of a match stay together) into
train, validation (picks the epoch) and test (reported). `repro` folders are skipped (exact re-runs of games that
are already there), and so are `*.crashed*` / `*.unfinished*` folders (units replayed after a crash). All shards must carry the current encoder and vocabulary versions; `--protocols` lists the
older protocol versions accepted (their tensors are the same when the encoder version is).

Value overfitting (directive 2026-11-29 "망 크기·과적합"): `--epochs` may be fractional (a generation passes over part
of its buffer); the run is evaluated at `--evals` evenly spaced points (default max(4, ceil(epochs))), and `best.pt`
is the checkpoint with the lowest validation VALUE loss (early stopping on the value head, which overfits first).
Within-game correlation: `--value-positions-per-game N` trains the value head on at most N rows of each game (drawn
anew every pass; the policy keeps every row), `--value-weight` scales the value loss.

Writes to --out: `log.jsonl`, `best.pt` (lowest validation value loss), `last.pt`, `split.json`, `metrics.json` (the
init checkpoint, any `--compare` checkpoints and the best one on validation and test, plus the policy capacity
check), `curves.csv` / `curves.json` (per evaluation point: train sample and validation, value and policy apart) and
`curves.png` when matplotlib is installed. `--eval-only` evaluates the init
and `--compare` checkpoints on the same split (it depends only on the runs and fractions) without training.
"""

from __future__ import annotations

import argparse
import json
import time
import zlib
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np


def match_key(path: Path, run: Path) -> str:
    """`<run>/<match>`: the file name without its `-g<n>` suffix (`n00-g1` → `n00`), so both seats of a head-to-head
    game (`shards-x1/n00-g1`, `shards-x4/n00-g1`) and both games of a match share a key."""
    return f"{run.name}/{path.stem.rsplit('-g', 1)[0]}"


def match_key_of(path: Path, runs: Sequence[Path | str]) -> str:
    """match_key with the run the shard lies under (the deepest of `runs` containing it; else its own folder)."""
    best = None
    for r in runs:
        r = Path(r)
        try:
            path.resolve().relative_to(r.resolve())
        except ValueError:
            continue
        if best is None or len(r.resolve().parts) > len(best.resolve().parts):
            best = r
    return match_key(path, best if best is not None else path.parent)


def aux_targets(table, keys: Sequence[str]) -> Dict[str, np.ndarray]:
    """Auxiliary labels of every row of `table` (magicdosa.aux_labels): life [rows, 4] and match result (encoder 12
    item 4), the opponent's next action [rows, 3] (user 12-14; the hand labels are per batch, aux_labels.opp_hand_labels)."""
    from . import aux_labels
    return {"life": aux_labels.life_targets(table), "match": aux_labels.match_results(table, keys),
            "opp_next": aux_labels.opp_next_targets(table)}


def not_training_data(parts: Sequence[str]) -> bool:
    """Path parts (below a run) of shards that never train: `repro` re-runs of games already there, and units moved
    aside after a crash or left unfinished (`*.crashed*`, `*.unfinished*`), whose complete games are replayed on the
    same seeds (pre-gen0 audit B2)."""
    return any(p == "repro" or ".crashed" in p or ".unfinished" in p for p in parts)


def split_runs(runs: Sequence[Path | str], val: float, test: float,
               exclude: Sequence[Path | str] = (), handicap_train: bool = False) -> Dict[str, List[Path]]:
    """Games of the runs by match hash into train / val / test; `exclude` (e.g. the league holdout) is left out.
    Handicap mulligan games (docs/handicap-mulligan.md) are left out too, unless `handicap_train` (2026-12-17, 특훈
    round): then every one of them goes to train and none to val or test."""
    from . import shards
    skip = {Path(x).resolve() for x in exclude}
    split = {"train": [], "val": [], "test": []}
    seen = set()
    for run in map(Path, runs):
        if run.resolve() in seen:  # a run listed twice is read once (S2)
            continue
        seen.add(run.resolve())
        for path in sorted(run.rglob("*.arrow")):
            parts = path.relative_to(run).parts
            if not_training_data(parts) or (skip and path.resolve() in skip):
                continue
            if shards.is_handicap_shard(path):   # never validates or tests; trains only when asked
                if handicap_train:
                    split["train"].append(path)
                continue
            h = zlib.crc32(match_key(path, run).encode()) % 10000
            part = "test" if h < test * 10000 else "val" if h < (test + val) * 10000 else "train"
            split[part].append(path)
    return split


def data_mix(tables) -> Dict[str, int]:
    """Games per `protocol <n> / leaf <values>`: the shard's protocol version and the search leaf evaluations its
    searched rows used (`search_leaf_evaluation`, protocol 15 on; 0 = no search on that row, left out)."""
    from . import shards
    mix: Dict[str, int] = {}
    for t in tables:
        leaf = "-"
        if "search_leaf_evaluation" in t.column_names:
            values = np.unique(t.column("search_leaf_evaluation").to_numpy())
            leaf = "+".join(str(v) for v in values if v != 0) or "-"
        key = f"protocol {shards.metadata(t).get('protocol_version')} / leaf {leaf}"
        mix[key] = mix.get(key, 0) + 1
    return dict(sorted(mix.items()))


def matchup(table) -> str:
    """The shard's matchup from the agent's side: "<our deck> vs <opponent deck>" (shard metadata)."""
    from . import shards
    m = shards.metadata(table)
    return f"{m.get('our_deck', '?')} vs {m.get('opponent_deck', '?')}"


def check_head_rows(heads: Dict[str, Tuple[float, int]]) -> None:
    """Refuses to train when a head with a weight has no labelled training row (it would not learn, without an error).
    `heads`: name -> (loss weight, labelled rows)."""
    empty = sorted(name for name, (weight, rows) in heads.items() if weight > 0 and rows == 0)
    if empty:
        raise SystemExit(f"no labelled training row for: {', '.join(empty)}; "
                         "set that head's weight to 0 or pass --allow-empty-heads")


def load(paths: Sequence[Path], protocols: Sequence[int], mix: Dict[str, int] | None = None,
         matchups: List[str] | None = None, games: List[int] | None = None, keys: List[str] | None = None,
         runs: Sequence[Path | str] = (), handicap_ok: bool = False):
    """One table of the given games. Columns that only some shards carry (protocol 15 added the search's horizon and
    leaf evaluation, which training does not read) are dropped; the model's input and target columns are in all.
    `matchups`, if given, gets each row's matchup label; `games` each row's shard index (one shard = one game seen by
    one seat, the unit whose rows share a value label)."""
    from . import imitation, shards
    paths = list(paths)
    local_mix: Dict[str, int] = {}
    carried: List[set] = []

    def on_table(i, t):   # pass 1: the bookkeeping that needs each game's table once
        for k, v in data_mix([t]).items():
            local_mix[k] = local_mix.get(k, 0) + v
        if matchups is not None:
            matchups.extend([matchup(t)] * t.num_rows)
        if games is not None:
            games.extend([i] * t.num_rows)
        if keys is not None:   # each row's match key (encoder 12 item 4: the match result label groups by it)
            keys.extend([match_key_of(Path(paths[i]), runs)] * t.num_rows)
        carried.append(set(t.column_names))

    # one game in memory at a time (12-18: all of a 1.2 GB buffer's decoded shards at once took 23 GB of commit)
    table = imitation.concat_streamed(len(paths), lambda i: shards.read_shard(paths[i], protocols,
                                                                             handicap_ok=handicap_ok), on_table)
    if mix is not None:
        for k, v in sorted(local_mix.items()):
            mix[k] = mix.get(k, 0) + v
    lost = sorted({c for cols in carried for c in cols if c.startswith("lbl_")} - set(table.column_names))
    if lost:   # shards.read_shard must fill a new label column for older shards, or the buffer loses it unnoticed
        raise shards.VersionMismatch(f"label columns only some shards carry would be dropped: {lost}")
    return table


def process_memory_gb():
    """(private bytes now, peak) of this process in GB, the commit this job charges to the machine (Windows only; None
    elsewhere). Logged with every event since 12-18, when a training load took 23 GB of the commit limit unannounced."""
    import sys
    if sys.platform != "win32":
        return None
    import ctypes
    from ctypes import wintypes

    class Counters(ctypes.Structure):
        _fields_ = [("cb", wintypes.DWORD), ("PageFaultCount", wintypes.DWORD), ("PeakWorkingSetSize", ctypes.c_size_t),
                    ("WorkingSetSize", ctypes.c_size_t), ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaPagedPoolUsage", ctypes.c_size_t), ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaNonPagedPoolUsage", ctypes.c_size_t), ("PagefileUsage", ctypes.c_size_t),
                    ("PeakPagefileUsage", ctypes.c_size_t), ("PrivateUsage", ctypes.c_size_t)]
    c = Counters()
    c.cb = ctypes.sizeof(c)
    k32 = ctypes.windll.kernel32
    k32.GetCurrentProcess.restype = wintypes.HANDLE
    psapi = ctypes.WinDLL("psapi")
    psapi.GetProcessMemoryInfo.argtypes = [wintypes.HANDLE, ctypes.c_void_p, wintypes.DWORD]
    if not psapi.GetProcessMemoryInfo(k32.GetCurrentProcess(), ctypes.byref(c), c.cb):
        return None
    return round(c.PrivateUsage / 2 ** 30, 2), round(c.PeakPagefileUsage / 2 ** 30, 2)


VISITS = {"kind": "visits"}


def balanced_rows(rows: np.ndarray, labels: np.ndarray, rng) -> np.ndarray:
    """Per-matchup balanced sample of the same size as `rows`: every matchup gets len(rows) / matchups rows, drawn
    without replacement where it has enough and with replacement where it has fewer (drawn again every epoch)."""
    keys = np.unique(labels[rows])
    if len(keys) <= 1:
        return rows
    each = len(rows) // len(keys)
    out = []
    for k in keys:
        mine = rows[labels[rows] == k]
        out.append(rng.choice(mine, size=each, replace=len(mine) < each))
    return np.sort(np.concatenate(out))


def league_defaults(path: str | Path) -> Dict[str, object]:
    """finetune defaults from a league.json "generation" entry (docs/league.md, generation loop): lr, weight decay,
    loss weights, the per-game value subsample, per-matchup balancing and epochs = passes per sample / buffer
    generations (each sample stays in the sliding buffer for that many generations; a fraction of an epoch per
    generation when passes < buffer generations)."""
    from .league import DEFAULT_CONFIG
    # merged over the league defaults, as League itself reads league.json: a key left out of the file takes the
    # league's value, never finetune's own CLI default (8 epochs, lr 3e-4; pre-gen0 audit S3)
    g = {**DEFAULT_CONFIG["generation"], **json.loads(Path(path).read_text(encoding="utf-8")).get("generation", {})}
    if g.get("optimizer", "adamw") != "adamw":
        raise ValueError(f"optimizer {g['optimizer']}: finetune only has AdamW")
    out: Dict[str, object] = {}
    for k in ("lr", "weight_decay", "value_weight", "policy_weight", "balance_matchups", "value_positions_per_game",
              "q_floor", "value_target", "value_lambda"):
        if k in g:
            out[k] = g[k]
    if "passes_per_sample" in g:
        out["epochs"] = g["passes_per_sample"] / g.get("buffer_generations", 1)   # may be fractional
    return out


def completed_q_target(c_visit: float = 50.0, c_scale: float = 0.1, q_normalize: bool = True,
                       q_floor: float | None = None, unmix_prior: bool = True) -> Dict[str, object]:
    """q_floor: the normalizer floor (targets module notes); None takes targets.Q_FLOOR. unmix_prior (default since
    2026-12-17, user decision "1세대 후속 조치" after comparison arms D/E): the target's prior is the policy head's own
    distribution over the root arms, without the search's uniform mix (targets.unmix_logits); False (CLI
    --keep-prior-mix) is the earlier target, kept for comparison."""
    from . import targets
    out = {"kind": "completed-q", "c_visit": c_visit, "c_scale": c_scale, "q_normalize": q_normalize,
           "q_floor": targets.Q_FLOOR if q_floor is None else q_floor}
    out["unmix_prior"] = bool(unmix_prior)
    return out


def _list(table, name: str, rows: np.ndarray, width: int, fill, dtype) -> np.ndarray:
    from . import shards
    a, _ = shards._padded(table, name, rows, 1, fill, dtype)
    if a.shape[1] < width:
        a = np.pad(a, ((0, 0), (0, width - a.shape[1])), constant_values=fill)
    return a[:, :width]


def policy_mask(table, rows: np.ndarray, target: Dict[str, object] | None = None) -> np.ndarray:
    """Rows with a policy target. Visits: searched model rows with visit ratios (shards.policy_target_rows).
    Completed-Q: those of them whose search completed (search_status 1) and recorded N and Q for every candidate
    (shard schema 2); everything else (protocol 15/16 shards, skipped or aborted searches) is value-only."""
    from . import shards
    base = shards.policy_target_rows(table)[rows]
    if (target or VISITS)["kind"] == "visits":
        return base
    status = table.column("search_status").to_numpy()[rows]
    n_cand = shards.list_lengths(table, "cand_kind")[rows]
    full = (shards.list_lengths(table, "cand_visits")[rows] == n_cand) & \
        (shards.list_lengths(table, "cand_q")[rows] == n_cand)
    return base & (status == shards.STATUS_COMPLETED) & full


def batch(table, rows: np.ndarray, value_only: bool = False,
          target: Dict[str, object] | None = None, vt=None,
          aux: Dict[str, np.ndarray] | None = None, both_priors: bool = False) -> Dict[str, Dict[str, np.ndarray]]:
    """Model inputs and targets, padded to the candidate width. Nothing privileged. `policy_target` is the visit
    ratios or the completed-Q distribution (targets.completed_q) per `target`; `visit_ratio` is kept for diagnostics.
    both_priors (completed-Q, evaluation logs): also `policy_target_mixed` and `policy_target_unmixed`, the target with
    the search's uniform prior mix kept and removed, whichever `target` trains on."""
    from . import shards, targets
    target = target or VISITS
    alt = {}
    b = shards.training_batch(table, rows)
    y = b["targets"]
    mask = b["inputs"]["cand_mask"]
    width = mask.shape[1]
    vr = y["visit_ratio"]
    if vr.shape[1] < width:
        vr = np.pad(vr, ((0, 0), (0, width - vr.shape[1])))
    vr = vr[:, :width]
    turn = np.rint(b["inputs"]["global"][:, 0] * TURN_SCALE).astype(np.int64)
    pm = np.zeros(len(rows), bool) if value_only else policy_mask(table, rows, target)
    n_all = _list(table, "cand_visits", rows, width, 0, np.float64)
    q_all = _list(table, "cand_q", rows, width, np.nan, np.float64)
    cls = targets.candidate_classes(b["inputs"], n_all, q_all, vr)
    if target["kind"] == "visits":
        pt = targets.split_classes(vr, cls, mask)
    else:
        pt = np.zeros(vr.shape, np.float32)
        if pm.any():
            prior = _list(table, "cand_prior", rows, width, np.nan, np.float64)[pm]
            root = table.column("search_root_value").to_numpy()[rows][pm].astype(np.float64)
            rep = targets.representatives(cls[pm], mask[pm])      # one candidate per root arm
            unmixed = prior
            if "search_prior_mix" in table.column_names:
                unmixed = targets.unmix_logits(prior, rep, table.column("search_prior_mix").to_numpy(
                    zero_copy_only=False)[rows][pm].astype(np.float64))
            # match value (shard schema 18, docs/match-value.md): Q in match units, the floor scaled by the root's
            # leverage as the search scaled it, so it keeps its meaning in game-value units
            lev = table.column("search_match_leverage").to_numpy()[rows][pm].astype(np.float64)
            floor = target.get("q_floor", 0.0) * np.where(lev > 0, lev, 1.0)

            def dist(logits):
                arm = targets.completed_q(n_all[pm], q_all[pm], root, rep, logits=logits, c_visit=target["c_visit"],
                                          c_scale=target["c_scale"], q_normalize=target.get("q_normalize", True),
                                          q_floor=floor)
                full = np.zeros(vr.shape, np.float32)
                full[pm] = targets.split_classes(arm, cls[pm], mask[pm])
                return full
            pt = dist(unmixed if target.get("unmix_prior", True) else prior)
            if both_priors:
                alt = {"policy_target_mixed": dist(prior), "policy_target_unmixed": dist(unmixed)}
    result, vmask = y["result"], y["value_mask"]
    if vt is not None:   # (result per row, value mask per row) of the table under a value_target.Spec (training)
        result, vmask = vt[0][rows], vt[1][rows]
    out = {"policy_target": pt, "visit_ratio": vr, "policy_mask": pm, "result": result, "value_mask": vmask,
           "turn": turn}
    if both_priors and target["kind"] != "visits":
        out.update(alt if pm.any() else {"policy_target_mixed": pt, "policy_target_unmixed": pt})
    if aux is not None:   # encoder 12 item 4 (aux_targets of the whole table)
        out["aux_life"] = aux["life"][rows]
        out["aux_match"] = aux["match"][rows]
        if "opp_next" in aux:
            from . import aux_labels
            x = b["inputs"]
            out["aux_opp_next"] = aux["opp_next"][rows]
            out["aux_opp_hand"], out["aux_opp_hand_mask"] = aux_labels.opp_hand_labels(
                table, rows, x["deck_card"], x["deck_group"], x["deck_mask"])
    return {"inputs": b["inputs"], "targets": out}


def batches(table, rows: np.ndarray, size: int, rng, shuffle: bool, value_only: bool = False,
            target: Dict[str, object] | None = None, vt=None, aux: Dict[str, np.ndarray] | None = None,
            both_priors: bool = False):
    from . import shards
    if not shuffle:
        for j in range(0, len(rows), size):
            b = batch(table, rows[j:j + size], value_only, target, vt, aux, both_priors)
            b["rows"] = rows[j:j + size]
            yield b
        return
    length = shards.list_lengths(table, "token_kind")[rows] + rng.uniform(0, 4, len(rows))
    order = rows[np.argsort(length, kind="stable")]
    starts = list(range(0, len(order), size))
    rng.shuffle(starts)
    for j in starts:
        r = np.sort(order[j:j + size])
        b = batch(table, r, value_only, target, vt, aux)
        b["rows"] = r
        yield b


def losses(net, b):
    import torch
    import torch.nn.functional as F
    from .model import to_tensors
    x = to_tensors(b["inputs"])
    logits, value, pooled = net(x)
    y = b["targets"]
    pm = torch.from_numpy(y["policy_mask"])
    vm = torch.from_numpy(y["value_mask"])
    target = torch.from_numpy(y["policy_target"])
    ce = -(target * F.log_softmax(logits, -1).clamp(min=-1e4)).sum(-1)
    policy = (ce * pm).sum() / pm.sum().clamp(min=1)
    bce = F.binary_cross_entropy(value, torch.from_numpy(y["result"]), reduction="none")
    value_loss = (bce * vm).sum() / vm.sum().clamp(min=1)
    out = {"policy": policy, "value": value_loss, "logits": logits, "value_out": value,
           "n_policy": int(pm.sum()), "n_value": int(vm.sum())}
    out.update(aux_losses(net, pooled, y, x))
    return out


def aux_losses(net, pooled, y, x=None) -> Dict[str, object]:
    """Encoder 12 item 4 (training only): smooth L1 of the life head on life /20 (masked where NaN) and BCE of the
    match head on the match result (draws 0.5, masked where NaN), for the heads the network has and the targets the
    batch carries."""
    import torch
    import torch.nn.functional as F
    out = {}
    if getattr(net.config, "aux_life", False) and "aux_life" in y:
        t = torch.from_numpy(y["aux_life"])
        m = ~torch.isnan(t)
        err = F.smooth_l1_loss(net.life_out(pooled), torch.nan_to_num(t), reduction="none")
        out["aux_life"] = (err * m).sum() / m.sum().clamp(min=1)
    if getattr(net.config, "aux_match", False) and "aux_match" in y:
        t = torch.from_numpy(y["aux_match"])
        m = ~torch.isnan(t)
        bce = F.binary_cross_entropy_with_logits(net.match_logit(pooled), torch.nan_to_num(t), reduction="none")
        out["aux_match"] = (bce * m).sum() / m.sum().clamp(min=1)
    if getattr(net.config, "aux_opp_next", False) and "aux_opp_next" in y:
        out.update(opp_next_losses(net, pooled, y["aux_opp_next"]))
    if getattr(net.config, "aux_opp_hand", False) and "aux_opp_hand" in y and x is not None:
        t = torch.from_numpy(y["aux_opp_hand"])
        m = torch.from_numpy(y["aux_opp_hand_mask"]).float()
        bce = F.binary_cross_entropy_with_logits(net.opp_hand_logits(x, pooled), t, reduction="none")
        out["aux_opp_hand"] = (bce * m).sum() / m.sum().clamp(min=1)
        out["n_opp_hand"] = int(m.sum())
    return out


def opp_next_losses(net, pooled, lab: np.ndarray) -> Dict[str, object]:
    """The opponent next-action head (user 12-14): cross-entropy of the kind on rows with a known kind, of the card on
    cast and land rows, of the ability key on activate rows; `aux_opp_next` is their sum (each a masked mean)."""
    import torch
    import torch.nn.functional as F
    from . import aux_labels
    lab = torch.from_numpy(np.asarray(lab, np.int64))
    kind, card, key = lab[:, 0], lab[:, 1], lab[:, 2]
    k_logits, c_logits, a_logits = net.opp_next_logits(pooled)

    def masked(logits, target, m):
        ce = F.cross_entropy(logits, torch.where(m, target, torch.zeros_like(target)), reduction="none")
        return (ce * m.float()).sum() / m.float().sum().clamp(min=1), int(m.sum())

    lk, nk = masked(k_logits, kind, kind > 0)
    lc, nc = masked(c_logits, card, ((kind == aux_labels.OPP_CAST) | (kind == aux_labels.OPP_LAND)) & (card > 0))
    la, na = masked(a_logits, key, (kind == aux_labels.OPP_ACTIVATE) & (key > 0))
    return {"aux_opp_next": lk + lc + la, "aux_opp_kind": lk, "aux_opp_card": lc, "aux_opp_key": la,
            "n_opp_kind": nk, "n_opp_card": nc, "n_opp_key": na}


def opp_report(net, table, rows: np.ndarray) -> Dict[str, object]:
    """The opponent heads on `rows` (user 12-14, watched, not gated): each loss with its row count, and the hand head's
    calibration (log-loss, ECE) against the uniform per-card prior's own P(at least one copy) (e12_prior_any) on the
    same tokens. Empty for a network without the heads."""
    import torch
    from . import aux_labels, shards
    from .model import to_tensors
    if not (getattr(net.config, "aux_opp_next", False) or getattr(net.config, "aux_opp_hand", False)):
        return {}
    aux = {"opp_next": aux_labels.opp_next_targets(table)}
    deck_names = shards.feature_names(table, "deck") if "deck_features" in shards.metadata(table) else []
    j_any = deck_names.index(aux_labels.PRIOR_ANY) if aux_labels.PRIOR_ANY in deck_names else None
    sums: Dict[str, float] = {}
    counts: Dict[str, int] = {}
    p_head, p_prior, y_all = [], [], []
    net.eval()
    with torch.no_grad():
        for b in batches(table, rows, 512, None, shuffle=False, value_only=True,
                         aux={"life": np.full((table.num_rows, 4), np.nan, np.float32),
                              "match": np.full(table.num_rows, np.nan), **aux}):
            x = to_tensors(b["inputs"])
            _, _, pooled = net(x)
            y = b["targets"]
            out = aux_losses(net, pooled, y, x)
            for name, n_key in (("aux_opp_kind", "n_opp_kind"), ("aux_opp_card", "n_opp_card"),
                                ("aux_opp_key", "n_opp_key"), ("aux_opp_hand", "n_opp_hand")):
                if name in out and out[n_key]:
                    sums[name] = sums.get(name, 0.0) + float(out[name]) * out[n_key]
                    counts[name] = counts.get(name, 0) + out[n_key]
            if "aux_opp_hand" in out:
                m = y["aux_opp_hand_mask"]
                p_head.append(torch.sigmoid(net.opp_hand_logits(x, pooled)).numpy()[m])
                y_all.append(y["aux_opp_hand"][m])
                if j_any is not None:
                    p_prior.append(b["inputs"]["deck_feat"][..., j_any][m])
    rep: Dict[str, object] = {name[4:]: sums[name] / counts[name] for name in sums}
    rep.update({"rows_" + name[4:]: counts[name] for name in counts})
    if y_all:
        y = np.concatenate(y_all)
        rep["opp_hand_head"] = aux_labels.calibration(np.concatenate(p_head), y)
        if p_prior:
            rep["opp_hand_prior"] = aux_labels.calibration(np.concatenate(p_prior), y)
    return rep


def auc(score: np.ndarray, label: np.ndarray) -> float:
    """Area under the ROC curve (Mann-Whitney, ties counted half); nan with one class only."""
    pos, neg = label > 0.5, label <= 0.5
    if not pos.any() or not neg.any():
        return float("nan")
    order = np.argsort(score, kind="stable")
    ranks = np.empty(len(score))
    s = score[order]
    i = 0
    while i < len(s):                         # average ranks over ties
        j = i
        while j + 1 < len(s) and s[j + 1] == s[i]:
            j += 1
        ranks[order[i:j + 1]] = (i + j) / 2 + 1
        i = j + 1
    return float((ranks[pos].sum() - pos.sum() * (pos.sum() + 1) / 2) / (pos.sum() * neg.sum()))


def value_subsample(rows: np.ndarray, games: np.ndarray, per_game: int, rng) -> np.ndarray:
    """Boolean mask over all rows: for each game, at most `per_game` of its rows among `rows` (uniformly, without
    replacement), the rows the value loss reads this pass. per_game <= 0: every row."""
    keep = np.zeros(len(games), bool)
    if per_game <= 0:
        keep[rows] = True
        return keep
    order = rows[rng.permutation(len(rows))]
    g = games[order]
    idx = np.argsort(g, kind="stable")
    g_sorted = g[idx]
    first = np.r_[0, np.flatnonzero(np.diff(g_sorted)) + 1]
    rank = np.arange(len(g_sorted)) - np.repeat(first, np.diff(np.r_[first, len(g_sorted)]))
    keep[order[idx[rank < per_game]]] = True
    return keep


def capacity_check(curves: List[Dict[str, float]], tolerance: float = 0.01, gap: float = 0.03,
                   floor: float = 0.05) -> Dict[str, object]:
    """Policy capacity-limit signal (directive 2026-11-29): over the second half of the evaluation points, the train
    sample's and the validation policy losses both improve by less than `tolerance` (relative) and stay within `gap`
    of each other: the policy stops fitting even the data it trains on, and not because it overfits; and the
    validation loss is still more than `floor` above the target's entropy. A flat loss within `floor` of that entropy
    is `at_target_floor` instead: the targets have nothing more to teach (the visit-ratio targets of protocol 15/16
    sit there: excess about 0.02), which no network size changes."""
    pts = [c for c in curves if c.get("train_policy_ce") is not None and c.get("val_policy_ce") is not None]
    if len(pts) < 2:
        return {"signal": None, "why": "fewer than two evaluation points with policy rows"}
    half = pts[len(pts) // 2:] if len(pts) >= 4 else pts
    tr = [c["train_policy_ce"] for c in half]
    va = [c["val_policy_ce"] for c in half]
    tr_gain = (tr[0] - min(tr)) / max(abs(tr[0]), 1e-9)
    va_gain = (va[0] - min(va)) / max(abs(va[0]), 1e-9)
    last = pts[-1]
    out = {"train_gain": tr_gain, "val_gain": va_gain, "train_val_gap": last["val_policy_ce"] - last["train_policy_ce"],
           "val_excess_over_target_entropy": last.get("val_policy_excess"),
           "train_excess_over_target_entropy": last.get("train_policy_excess"), "points": len(half)}
    flat = tr_gain < tolerance and va_gain < tolerance and abs(out["train_val_gap"]) < gap
    excess = last.get("val_policy_excess")
    out["at_target_floor"] = bool(flat and excess is not None and excess < floor)
    out["signal"] = bool(flat and not out["at_target_floor"])
    return out


TURN_SCALE = 40    # Encoder.java: global "turn" = min(40, game turn) / 40
DECISION_PRIORITY = 1
CAND_PASS = 4      # cand_kind of a pass candidate (Candidate.ActionCase PASS; Encoder.java)
TURN_BUCKETS =((1, 2), (3, 4), (5, 6), (7, 8), (9, 10), (11, 14), (15, 999))


def _entropies(acc: Dict[int, Dict[str, float]], b, out, pm: np.ndarray) -> None:
    """Per decision type, over the batch's policy rows with two or more candidates: the mean entropy of the net's
    policy and of the completed-Q target with the search's uniform prior mix kept (mixed) and removed (unmixed), and the
    uniform entropy (2026-12-17: always logged, so a target that flattens or sharpens shows in every training log)."""
    if "policy_target_mixed" not in b["targets"]:      # a visit-ratio target has no prior to mix
        return
    m = b["inputs"]["cand_mask"][pm]
    n = m.sum(-1)
    dtype = b["inputs"]["decision_type"][pm]
    logits = np.where(m, out["logits"].numpy()[pm], -np.inf)
    z = np.exp(logits - logits.max(-1, keepdims=True))
    pol = z / z.sum(-1, keepdims=True)

    def ent(p):
        return -(np.where(m & (p > 0), p * np.log(np.where(p > 0, p, 1)), 0)).sum(-1)
    cols = {"policy_entropy": ent(pol), "target_entropy_unmixed": ent(b["targets"]["policy_target_unmixed"][pm]),
            "target_entropy_mixed": ent(b["targets"]["policy_target_mixed"][pm]), "uniform_entropy": np.log(np.maximum(n, 1))}
    for d in np.unique(dtype[n >= 2]):
        s = (n >= 2) & (dtype == d)
        a = acc.setdefault(int(d), {"rows": 0})
        a["rows"] += int(s.sum())
        for k, v in cols.items():
            a[k] = a.get(k, 0.0) + float(v[s].sum())


def evaluate(net, table, rows: np.ndarray, target: Dict[str, object] | None = None) -> Dict[str, object]:
    """Policy: soft cross-entropy against the policy target (visit ratios or completed-Q) and top-1 agreement with it
    (the net's argmax is one of the target's most likely candidates), overall and per decision type; PRIORITY
    statistics against the visit ratios. Value: loss, Brier score, accuracy and AUC against the deciding seat's
    result, overall and by turn."""
    import torch
    net.eval()
    ce, ent, hit, n, per_type, per_ent = 0.0, 0.0, 0, 0, {}, {}
    pri = {k: [] for k in ("top", "pass_prior", "pass_argmax", "pass_vr", "pass_vr_argmax", "pass_vr_unique", "tied",
                           "uniform", "n")}
    v_all, r_all, t_all, bce, nv = [], [], [], 0.0, 0
    with torch.no_grad():
        for b in batches(table, rows, 512, None, shuffle=False, target=target, both_priors=True):
            out = losses(net, b)
            y = b["targets"]
            pm = y["policy_mask"]
            if pm.any():
                _entropies(per_ent, b, out, pm)
                vr = y["policy_target"][pm]
                pred = out["logits"].numpy()[pm].argmax(-1)
                ok = vr[np.arange(len(pred)), pred] >= vr.max(-1) - 1e-6
                ce += float(out["policy"]) * int(pm.sum())
                ent += float(-(np.where(vr > 0, vr * np.log(np.where(vr > 0, vr, 1)), 0)).sum())
                hit += int(ok.sum())
                n += int(pm.sum())
                for t, k in zip(b["inputs"]["decision_type"][pm], ok):
                    d = per_type.setdefault(int(t), [0, 0])
                    d[0] += 1
                    d[1] += int(k)
                sel = pm & (b["inputs"]["decision_type"] == DECISION_PRIORITY)
                if sel.any():
                    prob = torch.softmax(out["logits"], -1).numpy()[sel]
                    is_pass = (b["inputs"]["cand_kind"][sel] == CAND_PASS) & b["inputs"]["cand_mask"][sel]
                    vr = y["visit_ratio"][sel]
                    count = b["inputs"]["cand_mask"][sel].sum(-1)
                    pri["top"].append(prob.max(-1))
                    pri["pass_prior"].append((prob * is_pass).sum(-1))
                    pri["pass_argmax"].append(is_pass[np.arange(len(prob)), prob.argmax(-1)])
                    pri["pass_vr"].append((vr * is_pass).sum(-1))
                    top = (vr >= vr.max(-1, keepdims=True) - 1e-6) & b["inputs"]["cand_mask"][sel]
                    pri["pass_vr_argmax"].append((top & is_pass).any(-1))         # pass among the most visited
                    pri["pass_vr_unique"].append((top & is_pass).any(-1) & (top.sum(-1) == 1))
                    pri["tied"].append(top.sum(-1) > 1)
                    pri["uniform"].append(1.0 / count)
                    pri["n"].append(count)
            vm = y["value_mask"]
            bce += float(out["value"]) * int(vm.sum())
            nv += int(vm.sum())
            v_all.append(out["value_out"].numpy()[vm])
            r_all.append(y["result"][vm])
            t_all.append(y["turn"][vm])
    v, r, t = np.concatenate(v_all), np.concatenate(r_all), np.concatenate(t_all)
    base = float(r.mean())
    by_turn = {}
    for lo, hi in TURN_BUCKETS:
        sel = (t >= lo) & (t <= hi)
        by_turn[f"{lo}-{hi}" if hi < 999 else f"{lo}+"] = {"rows": int(sel.sum()), "auc": auc(v[sel], r[sel]),
                                                          "brier": float(((v[sel] - r[sel]) ** 2).mean())
                                                          if sel.any() else float("nan")}
    priority = {}
    if pri["top"]:
        p = {k: np.concatenate(v) for k, v in pri.items()}
        priority = {"rows": int(len(p["top"])), "candidates_mean": float(p["n"].mean()),
                    "top_prior_mean": float(p["top"].mean()),
                    "top_prior_quantiles": {q: float(np.quantile(p["top"], q)) for q in (0.1, 0.25, 0.5, 0.75, 0.9)},
                    "pass_argmax_share": float(p["pass_argmax"].mean()),
                    "pass_prior_mean": float(p["pass_prior"].mean()),
                    "search_pass_among_most_visited": float(p["pass_vr_argmax"].mean()),
                    "search_pass_unique_most_visited": float(p["pass_vr_unique"].mean()),
                    "search_tied_most_visited": float(p["tied"].mean()),
                    "search_pass_visit_mean": float(p["pass_vr"].mean()),
                    "uniform_share_mean": float(p["uniform"].mean())}
    from .measure import value_errors
    return {"policy_rows": n, "policy_ce": ce / max(n, 1), "policy_target_entropy": ent / max(n, 1),
            "policy_excess": (ce - ent) / max(n, 1), "top1_vs_search": hit / max(n, 1), "priority": priority,
            "ece": value_errors(v, r)["ece"] if len(v) else float("nan"),
            "per_type": {k: {"rows": a, "top1": h / a} for k, (a, h) in sorted(per_type.items())},
            "entropy_per_type": {k: {f: (v if f == "rows" else v / a["rows"]) for f, v in a.items()}
                                 for k, a in sorted(per_ent.items())},
            "value_rows": nv, "value_bce": bce / max(nv, 1), "brier": float(((v - r) ** 2).mean()),
            "brier_base_rate": base * (1 - base), "value_accuracy": float(((v > 0.5) == (r > 0.5)).mean()),
            "auc": auc(v, r), "by_turn": by_turn}


WIDTH_KEYS = {"global": "global_width", "token": "token_width", "candidate": "candidate_width"}


def check_checkpoint(ck: Dict, path, features: Dict[str, Sequence[str]] | None = None) -> None:
    """Refuses a checkpoint of another network structure (model_version), encoder or vocabulary version, or, given
    the feature names of the shards it is about to read or be exported for, other feature names (the checkpoint's
    own `features`, saved since 2026-11-29) or other input widths (older checkpoints without names). A checkpoint
    whose widths match but whose columns mean something else would otherwise run silently misaligned (pre-gen0
    audit S4)."""
    from . import versions
    if ck.get("model_version") not in versions.SAME_WEIGHTS_MODELS:
        raise ValueError(f"{path}: model_version {ck.get('model_version')}, expected {versions.MODEL_VERSION}")
    if ck.get("encoder_version") != versions.ENCODER_VERSION:
        raise ValueError(f"{path}: encoder_version {ck.get('encoder_version')}, expected {versions.ENCODER_VERSION}")
    if "vocab_version" in ck and ck["vocab_version"] != versions.VOCAB_VERSION:
        raise ValueError(f"{path}: vocab_version {ck['vocab_version']}, expected {versions.VOCAB_VERSION}")
    if features is None:
        return
    mine = ck.get("features")
    for group, names in features.items():
        if mine is not None and list(mine.get(group, [])) != list(names):
            raise ValueError(f"{path}: {group} feature names differ from the shards'")
        width = ck["config"].get(WIDTH_KEYS[group])
        if width is not None and width != len(names):
            raise ValueError(f"{path}: {group} width {width}, the shards have {len(names)} features")


def load_net(path: str | Path, features: Dict[str, Sequence[str]] | None = None):
    import torch
    from .model import ModelConfig, PlayNet, upgrade_state
    ck = torch.load(str(path), map_location="cpu")
    check_checkpoint(ck, path, features)
    net = PlayNet(ModelConfig(**ck["config"]))
    net.load_state_dict(upgrade_state(ck["state"], net, ck["model_version"]))
    return net, ck


def check_explore_mulligan(league_config: Optional[str], runs: Sequence[str], allow: bool, eval_only: bool) -> None:
    """Refuses self-play runs that did not play the league's exploration mulligans (selfplay.explore_mulligan; the
    2026-12-13 mulligan calibration review found every self-play run of 12-09/10 without them). Only with
    --league-config (the league's runs); --allow-no-explore-mulligan trains on them anyway, saying so."""
    if not league_config or eval_only:
        return
    from . import league, pregame_metrics
    cfg = league._merge(league.DEFAULT_CONFIG, json.loads(Path(league_config).read_text(encoding="utf-8")))
    p = float(cfg["selfplay"].get("explore_mulligan", 0) or 0)
    problems = pregame_metrics.explore_problems(runs, p)
    if problems and not allow:
        raise SystemExit("self-play without the league's exploration mulligans (--allow-no-explore-mulligan to train "
                         "on it anyway):\n  " + "\n  ".join(problems))
    for x in problems:
        print(f"warning: {x}", flush=True)


def main(argv: Iterable[str] | None = None) -> None:
    pre = argparse.ArgumentParser(add_help=False)
    pre.add_argument("--league-config")
    known, _ = pre.parse_known_args(argv)
    p = argparse.ArgumentParser()
    p.add_argument("--league-config", help="league.json: its \"generation\" entry sets the defaults below")
    p.add_argument("--exclude", help="file of shard paths left out of every split (the league holdout.txt)")
    p.add_argument("--policy-weight", type=float, default=1.0)
    p.add_argument("--balance-matchups", action=argparse.BooleanOptionalAction, default=False,
                   help="draw training rows balanced per matchup (our deck vs opponent deck), anew each epoch")
    p.add_argument("--runs", nargs="+", required=True)
    p.add_argument("--init", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--protocols", type=int, nargs="*", default=[], help="older protocol versions accepted")
    p.add_argument("--threads", type=int, default=4)
    p.add_argument("--epochs", type=float, default=8,
                   help="passes over the training rows; may be fractional (league: passes_per_sample / buffer)")
    p.add_argument("--evals", type=int, default=0,
                   help="evaluation points over the run (0: max(4, ceil(epochs))); best.pt = lowest val value loss")
    p.add_argument("--train-eval-games", type=int, default=-1,
                   help="training games evaluated at each point for the train curves (-1: as many as validation)")
    p.add_argument("--value-positions-per-game", type=int, default=32,
                   help="value loss on at most N rows per game, drawn anew each pass (0: every row); default 32 "
                        "(2026-11-29 comparison in docs/python-training.md)")
    p.add_argument("--batch", type=int, default=128)
    p.add_argument("--lr", type=float, default=3e-4)
    p.add_argument("--weight-decay", type=float, default=1e-2)
    p.add_argument("--value-weight", type=float, default=1.0)
    p.add_argument("--value-target", default="boundary-lambda", choices=("mc", "boundary-lambda"),
                   help="value target (magicdosa.value_target, F4); boundary-lambda needs shard schema 12 rows")
    p.add_argument("--value-lambda", type=float, default=0.6,
                   help="lambda of boundary-lambda (default 0.6, user decision 2026-12-05)")
    p.add_argument("--value-target-net", default="", help="fixed target network V' (default: --init, the champion)")
    p.add_argument("--no-boundary-value-rows", action="store_true",
                   help="leave the turn-boundary rows out of the value loss")
    p.add_argument("--val", type=float, default=0.1)
    p.add_argument("--test", type=float, default=0.1)
    p.add_argument("--imitation", nargs="*", default=[], help="imitation run dirs: value rows only")
    p.add_argument("--imitation-games", type=int, default=0, help="imitation games loaded (a fixed random subset)")
    p.add_argument("--imitation-batch", type=int, default=64, help="imitation rows added to every training batch")
    p.add_argument("--compare", nargs="*", default=[], help="further checkpoints evaluated on validation and test")
    p.add_argument("--eval-only", action="store_true", help="evaluate --init and --compare, no training")
    p.add_argument("--policy-target", choices=("completed-q", "visits"), default="completed-q",
                   help="completed-Q from N, Q, prior and root value (shard schema 2) or the visit ratios")
    p.add_argument("--c-visit", type=float, default=50.0)
    p.add_argument("--c-scale", type=float, default=0.1)
    p.add_argument("--q-normalize", choices=("on", "off"), default="on",
                   help="min-max stretch of q_hat over the row's candidates before sigma")
    p.add_argument("--q-floor", type=float, default=None,
                   help="floor on the min-max normalizer (targets.Q_FLOOR when not given; 0 = plain min-max)")
    p.add_argument("--keep-prior-mix", dest="unmix_prior", action="store_false",
                   help="policy target: keep the search's uniform prior mix in the completed-Q prior (the target before "
                        "2026-12-17, for comparison); by default the policy head's own prior is used (targets.unmix_logits)")
    p.add_argument("--unmix-prior", dest="unmix_prior", action="store_true", help=argparse.SUPPRESS)  # the default now
    p.add_argument("--handicap-weight", type=int, default=1,
                   help="with --handicap-train: every pass over the train rows repeats each row of a handicap game this "
                        "many times in total (2026-12-18 drill2: 2 = double weight); the value subsample is drawn once per "
                        "pass, so the copies share it and a handicap row counts exactly W times. Epochs count the weighted "
                        "passes")
    p.add_argument("--handicap-train", action="store_true",
                   help="handicap mulligan games (forced_mulligans in the shard metadata) join the TRAIN split only, never "
                        "val/test/holdout; their forced mulligan rows stay out of the targets (mull_explored); the start "
                        "event logs their games, rows and share (default: handicap games are left out of every split)")
    p.add_argument("--reset-policy-head", action="store_true",
                   help="keep the init checkpoint's encoder and value head, re-initialize the policy head")
    p.add_argument("--aux-life-weight", type=float, default=0.0,
                   help="encoder 12 item 4: weight of the training-only life head (proposal 0.1; 0: no head); kept only "
                        "after a with/without comparison (plan Q9)")
    p.add_argument("--aux-match-weight", type=float, default=0.0,
                   help="encoder 12 item 4: weight of the training-only match-result head (proposal 0.25; 0: no head)")
    p.add_argument("--aux-opp-next-weight", type=float, default=0.1,
                   help="user 12-14 (상대헤드는 넣고 지켜보자): weight of the training-only opponent next-action head "
                        "(0: no head); watched, not gated")
    p.add_argument("--aux-opp-hand-weight", type=float, default=0.1,
                   help="user 12-14: weight of the training-only opponent hidden-hand head (0: no head)")
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--allow-empty-heads", action="store_true",
                   help="train although a head with a weight has no labelled row (buffers older than its labels)")
    p.add_argument("--allow-no-explore-mulligan", action="store_true",
                   help="train on self-play runs that did not play the league's exploration mulligans (2026-12-13 check)")
    if known.league_config:
        p.set_defaults(**league_defaults(known.league_config))
    a = p.parse_args(argv)
    check_explore_mulligan(a.league_config, a.runs, a.allow_no_explore_mulligan, a.eval_only)
    from .pretrain import _setup_threads
    _setup_threads(a.threads)
    target = completed_q_target(a.c_visit, a.c_scale, a.q_normalize == "on", a.q_floor, a.unmix_prior) if a.policy_target == "completed-q" else VISITS

    import torch
    from . import imitation, versions

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    log = open(out / "log.jsonl", "a", encoding="utf-8")

    def write(entry):
        mem = process_memory_gb()
        if mem is not None:
            entry = {**entry, "private_gb": mem[0], "peak_private_gb": mem[1]}
        log.write(json.dumps(entry) + "\n")
        log.flush()
        print(json.dumps(entry), flush=True)

    exclude = Path(a.exclude).read_text(encoding="utf-8").split() if a.exclude else []
    split = split_runs(a.runs, a.val, a.test, exclude, a.handicap_train)
    rng = np.random.default_rng(a.seed)
    imit_paths: List[Path] = []
    if a.imitation and a.imitation_games:
        pool = [q for d in a.imitation for q in sorted(Path(d).glob("*.arrow"))]
        imit_paths = sorted(rng.choice(pool, size=min(a.imitation_games, len(pool)), replace=False).tolist())
    (out / "split.json").write_text(json.dumps({**{k: [str(x) for x in v] for k, v in split.items()},
                                                "imitation": [str(x) for x in imit_paths]}, indent=0))
    t0 = time.time()
    mix: Dict[str, int] = {}
    labels: List[str] = []
    game_of: List[int] = []
    keys: List[str] = []
    tables = {k: load(v, a.protocols, mix, labels if k == "train" else None, game_of if k == "train" else None,
                      keys if k == "train" else None, a.runs, handicap_ok=a.handicap_train and k == "train")
              for k, v in split.items()}
    use_aux = a.aux_life_weight > 0 or a.aux_match_weight > 0 or a.aux_opp_next_weight > 0 or a.aux_opp_hand_weight > 0
    aux = aux_targets(tables["train"], keys) if use_aux else None
    labels_arr = np.array(labels)
    games_arr = np.array(game_of)
    imit = imitation.concat([imitation.read_imitation_shard(q, a.protocols) for q in imit_paths]) if imit_paths \
        else None
    from . import shards
    names = [shards.feature_names(tables["train"], g) for g in ("global", "token", "candidate")]
    for t in list(tables.values()) + ([imit] if imit is not None else []):
        if [shards.feature_names(t, g) for g in ("global", "token", "candidate")] != names:
            raise shards.VersionMismatch("feature names differ between the training sets")
    all_rows = {k: np.arange(t.num_rows) for k, t in tables.items()}
    train_rows = all_rows["train"]
    from . import shards as _sh
    hand_games = [i for i, q in enumerate(split["train"]) if a.handicap_train and _sh.is_handicap_shard(q)]
    hand_rows = int(np.isin(games_arr, hand_games).sum()) if hand_games else 0
    if a.handicap_weight < 1:
        raise SystemExit("--handicap-weight must be at least 1")
    if a.handicap_weight > 1 and not hand_games:
        raise SystemExit("--handicap-weight needs --handicap-train and at least one handicap game in the train split")
    hand_idx = np.flatnonzero(np.isin(games_arr, hand_games)) if hand_games else np.zeros(0, dtype=np.int64)
    extra_hand = np.tile(hand_idx, a.handicap_weight - 1)
    handicap = {"train_games": len(hand_games), "train_rows": hand_rows,
                "train_row_share": hand_rows / max(1, int(tables["train"].num_rows)),
                "weight": a.handicap_weight,
                "weighted_row_share": a.handicap_weight * hand_rows
                / max(1, int(tables["train"].num_rows) + (a.handicap_weight - 1) * hand_rows),
                "mulligan_rows_left_out": int(_sh.explored_rows(tables["train"])[np.isin(games_arr, hand_games)].sum())
                if hand_games else 0}
    write({"event": "start", "games": {k: len(v) for k, v in split.items()}, "imitation_games": len(imit_paths),
           "handicap": handicap,
           "rows": {k: int(t.num_rows) for k, t in tables.items()},
           "policy_rows": {k: int(policy_mask(t, np.arange(t.num_rows), target).sum()) for k, t in tables.items()},
           "imitation_rows": int(imit.num_rows) if imit is not None else 0,
           "shards_by_protocol_and_leaf": mix,
           "train_rows_by_matchup": {k: int(v) for k, v in zip(*np.unique(labels_arr, return_counts=True))},
           "excluded_holdout_shards": len(exclude),
           "load_s": round(time.time() - t0, 1), "args": vars(a)})

    features = dict(zip(("global", "token", "candidate"), names))
    init, ck = load_net(a.init, features)
    metrics = {"init": a.init, "init_eval": {k: evaluate(init, tables[k], all_rows[k], target) for k in ("val", "test")}}
    write({"event": "init", **metrics["init_eval"]["val"], "split": "val"})
    for c in a.compare:
        other, _ = load_net(c, features)
        metrics.setdefault("compare", {})[c] = {k: evaluate(other, tables[k], all_rows[k], target) for k in ("val", "test")}
        write({"event": "compare", "checkpoint": c, **metrics["compare"][c]["val"], "split": "val"})
    if a.eval_only:
        (out / "metrics.json").write_text(json.dumps(metrics, indent=1))
        return

    from . import value_target
    vt_net = a.value_target_net or a.init
    has_boundary = bool(shards.boundary_rows(tables["train"]).any())
    if a.value_target != "mc" and not has_boundary:
        raise SystemExit("--value-target boundary-lambda needs turn-boundary rows (shard schema 12)")
    spec = value_target.Spec(kind=a.value_target, lam=a.value_lambda if a.value_target != "mc" else 1.0,
                             boundary_rows=has_boundary and not a.no_boundary_value_rows,
                             target_sha=value_target.sha256(vt_net) if a.value_target != "mc" else "")
    vprime = value_target.precompute_tables(vt_net, [tables["train"]]) if a.value_target != "mc" else None
    vt = (value_target.targets(tables["train"], spec, vprime), value_target.value_rows(tables["train"], spec))
    write({"event": "value_target", **spec.to_json(), "target_net": vt_net if vprime is not None else None,
           "boundary_rows": int(shards.boundary_rows(tables["train"]).sum())})
    net, _ = load_net(a.init, features)
    heads = {"policy": (a.policy_weight, int(policy_mask(tables["train"], train_rows, target).sum())),
             "value": (a.value_weight, int(vt[1].sum()))}
    if use_aux:
        from .model import add_aux_heads
        from . import aux_labels
        heads.update(
            aux_life=(a.aux_life_weight, int((~np.isnan(aux["life"][:, 0])).sum())),
            aux_match=(a.aux_match_weight, int((~np.isnan(aux["match"])).sum())),
            aux_opp_next=(a.aux_opp_next_weight, int((aux["opp_next"][:, 0] > 0).sum())),
            aux_opp_hand=(a.aux_opp_hand_weight, int(aux_labels.opp_hand_valid(tables["train"]).sum())))
    if not a.allow_empty_heads:
        check_head_rows(heads)
    if use_aux:
        add_aux_heads(net, a.aux_life_weight > 0, a.aux_match_weight > 0, a.aux_opp_next_weight > 0,
                      a.aux_opp_hand_weight > 0)
        write({"event": "aux", "life_rows": int((~np.isnan(aux["life"][:, 0])).sum()),
               "match_rows": int((~np.isnan(aux["match"])).sum()),
               "opp_next_rows": int((aux["opp_next"][:, 0] > 0).sum()),
               "opp_hand_rows": int(aux_labels.opp_hand_valid(tables["train"]).sum()),
               "rows": int(tables["train"].num_rows)})
    if a.reset_policy_head:
        from .model import reset_policy_head
        reset_policy_head(net, a.seed)
    torch.manual_seed(a.seed)
    opt = torch.optim.AdamW(net.parameters(), lr=a.lr, weight_decay=a.weight_decay)
    steps_per_epoch = (len(train_rows) + len(extra_hand) + a.batch - 1) // a.batch
    total_steps = max(1, int(np.ceil(steps_per_epoch * a.epochs)))
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=a.lr, total_steps=total_steps, pct_start=0.1)

    def save(name, epoch):
        torch.save({"config": {**ck["config"], "aux_life": net.config.aux_life, "aux_match": net.config.aux_match,
                               "aux_opp_next": net.config.aux_opp_next, "aux_opp_hand": net.config.aux_opp_hand},
                    "state": net.state_dict(), "epoch": epoch, "init": a.init,
                    "model_version": versions.MODEL_VERSION, "encoder_version": versions.ENCODER_VERSION,
                    "vocab_version": versions.VOCAB_VERSION, "features": features,
                    "value_target": spec.to_json(), "policy_target": target}, out / name)

    # a fixed sample of training games, evaluated like validation (train curves without running averages)
    n_tr = len(split["val"]) if a.train_eval_games < 0 else a.train_eval_games
    tr_games = np.unique(games_arr)
    tr_pick = np.sort(np.random.default_rng(a.seed + 7).choice(tr_games, size=min(n_tr, len(tr_games)), replace=False))
    train_eval_rows = train_rows[np.isin(games_arr[train_rows], tr_pick)]
    n_evals = a.evals or max(4, int(np.ceil(a.epochs)))
    eval_at = sorted({max(1, int(round(total_steps * (i + 1) / n_evals))) for i in range(n_evals)})
    curves: List[Dict[str, object]] = []
    best, best_epoch, best_step = float("inf"), -1.0, 0
    step = 0
    sums = {"policy": 0.0, "value": 0.0, "imit_value": 0.0, "n": 0}

    def batch_stream():
        while True:
            rows = balanced_rows(train_rows, labels_arr, rng) if a.balance_matchups else train_rows
            keep = value_subsample(train_rows, games_arr, a.value_positions_per_game, rng) \
                if a.value_positions_per_game > 0 else None
            if len(extra_hand):
                rows = np.concatenate([rows, extra_hand])
            for b in batches(tables["train"], rows, a.batch, rng, shuffle=True, target=target, vt=vt, aux=aux):
                if keep is not None:
                    b["targets"]["value_mask"] = b["targets"]["value_mask"] & keep[b["rows"]]
                yield b

    for b in batch_stream():
        if step >= total_steps:
            break
        net.train()
        terms = losses(net, b)
        loss = a.policy_weight * terms["policy"] + a.value_weight * terms["value"]
        if "aux_life" in terms:
            loss = loss + a.aux_life_weight * terms["aux_life"]
            sums["aux_life"] = sums.get("aux_life", 0.0) + float(terms["aux_life"].detach())
        if "aux_match" in terms:
            loss = loss + a.aux_match_weight * terms["aux_match"]
            sums["aux_match"] = sums.get("aux_match", 0.0) + float(terms["aux_match"].detach())
        for t, w in (("aux_opp_next", a.aux_opp_next_weight), ("aux_opp_hand", a.aux_opp_hand_weight)):
            if t in terms:
                loss = loss + w * terms[t]
                sums[t] = sums.get(t, 0.0) + float(terms[t].detach())
        if imit is not None:
            rows = np.sort(rng.choice(imit.num_rows, size=a.imitation_batch, replace=False))
            it = losses(net, batch(imit, rows, value_only=True))
            loss = loss + a.value_weight * it["value"]
            sums["imit_value"] += float(it["value"].detach())
        opt.zero_grad()
        loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
        opt.step()
        sched.step()
        step += 1
        sums["policy"] += float(terms["policy"].detach())
        sums["value"] += float(terms["value"].detach())
        sums["n"] += 1
        if step not in eval_at:
            continue
        k = max(sums["n"], 1)
        epoch = round(step / steps_per_epoch, 3)
        ev = evaluate(net, tables["val"], all_rows["val"], target)
        tr = evaluate(net, tables["train"], train_eval_rows, target)
        point = {"step": step, "epoch": epoch, "train_running_policy": sums["policy"] / k,
                 "train_running_value": sums["value"] / k,
                 "train_policy_ce": tr["policy_ce"] if tr["policy_rows"] else None,
                 "train_policy_excess": tr["policy_excess"] if tr["policy_rows"] else None,
                 "train_value_bce": tr["value_bce"], "train_auc": tr["auc"], "train_ece": tr["ece"],
                 "val_policy_ce": ev["policy_ce"] if ev["policy_rows"] else None,
                 "val_policy_excess": ev["policy_excess"] if ev["policy_rows"] else None,
                 "val_top1": ev["top1_vs_search"], "val_value_bce": ev["value_bce"], "val_brier": ev["brier"],
                 "val_auc": ev["auc"], "val_ece": ev["ece"], "elapsed_s": round(time.time() - t0, 1)}
        curves.append(point)
        write({"event": "epoch", **point, "train_policy": point["train_running_policy"],
               "train_value": point["train_running_value"], "train_imit_value": sums["imit_value"] / k,
               **{f"train_{t}": sums[t] / k for t in ("aux_life", "aux_match", "aux_opp_next", "aux_opp_hand")
                  if t in sums},
               **({"val_opp": opp_report(net, tables["val"], all_rows["val"])}
                  if a.aux_opp_next_weight > 0 or a.aux_opp_hand_weight > 0 else {})})
        sums = {"policy": 0.0, "value": 0.0, "imit_value": 0.0, "n": 0}
        if ev["value_bce"] < best:
            best, best_epoch, best_step = ev["value_bce"], epoch, step
            save("best.pt", epoch)
        write_curves(out, curves)
    save("last.pt", a.epochs)
    best_net, _ = load_net(out / "best.pt", features)
    metrics.update({"best_epoch": best_epoch, "best_step": best_step, "best_by": "validation value loss",
                    "overfit_onset_epoch": best_epoch, "capacity_check": capacity_check(curves),
                    "train_seconds": round(time.time() - t0, 1), "threads": a.threads,
                    "best_eval": {k: evaluate(best_net, tables[k], all_rows[k], target) for k in ("val", "test")},
                    "best_opp_heads": {k: opp_report(best_net, tables[k], all_rows[k]) for k in ("val", "test")}})
    (out / "metrics.json").write_text(json.dumps(metrics, indent=1))
    write({"event": "done", "best_epoch": best_epoch, "capacity_check": metrics["capacity_check"],
           "test": metrics["best_eval"]["test"],
           "test_init": metrics["init_eval"]["test"]})


CURVE_COLUMNS = ("step", "epoch", "train_policy_ce", "val_policy_ce", "train_policy_excess", "val_policy_excess",
                 "train_value_bce", "val_value_bce", "train_auc", "val_auc", "train_ece", "val_ece",
                 "train_running_policy", "train_running_value", "val_top1", "val_brier", "elapsed_s")


def write_curves(out: Path, curves: List[Dict[str, object]]) -> None:
    """Learning curves next to the checkpoint: curves.json, curves.csv and, with matplotlib, curves.png (value and
    policy apart, train sample and validation)."""
    (out / "curves.json").write_text(json.dumps(curves, indent=1))
    lines = [",".join(CURVE_COLUMNS)]
    for c in curves:
        lines.append(",".join("" if c.get(k) is None else str(c.get(k)) for k in CURVE_COLUMNS))
    (out / "curves.csv").write_text("\n".join(lines) + "\n")
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        return
    x = [c["epoch"] for c in curves]
    fig, ax = plt.subplots(1, 2, figsize=(10, 4))
    for side, axis, keys in (("value", ax[0], ("train_value_bce", "val_value_bce")),
                             ("policy", ax[1], ("train_policy_ce", "val_policy_ce"))):
        for k in keys:
            y = [c.get(k) for c in curves]
            if any(v is not None for v in y):
                axis.plot(x, [float("nan") if v is None else v for v in y], marker="o", label=k.split("_")[0])
        axis.set_title(side + " loss")
        axis.set_xlabel("epoch")
        axis.legend()
    fig.tight_layout()
    fig.savefig(out / "curves.png", dpi=80)
    plt.close(fig)


if __name__ == "__main__":
    main()
