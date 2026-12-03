"""League for the phase-4 ExIt loop: generations, champion, promotion, fixed benchmark, alarms, rollback
(coordinator directive 2026-11-28 item 4, anti-degeneration skeleton; docs/league.md).

    python -m magicdosa.league init <root> [--holdout-from <split.json> --holdout-shards 40]
    python -m magicdosa.league register <root> <name> --checkpoint <.pt> --onnx <.onnx> --build <commit>
        [--data <runs.txt or text>] [--seeds <text>] [--split <split.json>] [--bootstrap]
    python -m magicdosa.league plan <root> <name> [--runs <runs dir>]   # promotion + benchmark runs, one per line
    python -m magicdosa.league bench-summary <root> <name> [--runs <dir>] [--metrics <dir>]
    python -m magicdosa.league alarms <root> <name> [--no-policy] [--threads 4]
    python -m magicdosa.league promote <root> <name> [--runs <dir>]   (alarm waivers: <root>/alarm-waivers.json)
    python -m magicdosa.league rollback <root> [--to <name>] --reason <text>
    python -m magicdosa.league status <root>

<root> holds league.json (settings, defaults in DEFAULT_CONFIG), state.json (champion, generations, event log, seed
allocator), holdout.txt (fixed decision set for policy entropy/KL) and generations/<name>/ (model.pt, model.onnx,
meta.json, benchmark.json, alarms.json, promotion.json). Every generation's files are kept; nothing is deleted.
Game runs are not started here: `plan` prints them and scripts/chain/league-at.sh plays them with sprt_gate_run.
Behaviour metrics are only read for alarms; they never feed the training signal.
"""
from __future__ import annotations

import argparse
import copy
import datetime as _dt
import hashlib
import importlib.util
import json
import math
import re
import shutil
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from . import sprt

REPO = Path(__file__).resolve().parents[2]

DEFAULT_CONFIG: Dict = {
    # Promotion (user decision 2026-11-29): new generation (side B) vs champion (side A), both in search mode, Bo3 match
    # SPRT of B's match score, H0 p0 vs H1 p1: H1 promotes (alarms permitting), H0 rejects. At cap_games, promote if the
    # match score is >= cap_score (equal strength passes): a cap decision. The values over sprt.GATE_KINDS[base] go to
    # <root>/promotion-sprt.json, which the run itself stops by (sprt_status.py) and promote reads.
    "promotion": {"base": "promote", "p0": 0.45, "p1": 0.55, "alpha": 0.05, "beta": 0.05, "cap_games": 800,
                  "cap_score": 0.50, "mode": "search"},
    # Fixed benchmark: every generation against the same opponents in every measured mode. Never old generations.
    # Cell length (2026-11-30 directive "preliminary gen0" item 4, evaluation cost): light_matches Bo3 matches per cell
    # every generation (30, so the win-rate alarm's matchup_min_matches can be met), full_games games every
    # full_every-th generation (registration order, the first generation full; 100 games = 34-50 matches, about 40).
    # A light cell whose win-rate or behaviour alarm fires is re-checked alone with full_games on a fresh seed block
    # (league-<gen>-bench-<opponent>-<mode>-recheck) before the alarm holds the promotion; the recheck's numbers then
    # stand for the cell. Matches are the gate kind's cap_matches, games its cap_games.
    "benchmark": {"kind": "bench", "opponents": ["random", "forge-ai", "champion"],
                  "modes": ["search", "net-argmax", "net-sample", "value-greedy"],
                  "light_matches": 30, "full_games": 100, "full_every": 3},
    # Seed allocator: each run gets the next block of fresh seeds (match j of a run: block start + j). `reserved`: named
    # blocks the allocator never hands out (2026-11-30 directive "preliminary gen0" item 4): "holdout" is the dedicated
    # holdout run's block (9,000,000-9,000,999), given only to `loop holdout`. Recorded in state.json
    # (reserved_seed_blocks) when the league is created.
    "seeds": {"base": 9_000_000, "block": 1000, "reserved": {"holdout": 9_000_000}},
    # Alarms (user directive 2026-11-29 item 3). Any triggered alarm holds the promotion.
    "alarms": {
        # policy entropy per decision type on the holdout: alarm if the mean is above flat_ratio x the uniform entropy
        # (a flattened policy), or differs from the reference's by more than change_ratio (either way)
        "entropy_flat_ratio": 0.95,
        "entropy_change_ratio": 0.5,
        # KL(reference || new) on the holdout, the unweighted mean over decision types (nats)
        "kl_max": 0.5,
        # The reference of the entropy alarms (user decision 2026-12-03, D5 / audit-direction-1203 R17): "target", the
        # completed-Q training targets of the same holdout rows, as finetune builds them; "champion", the current
        # champion's policy (the old rule: a sharp imitation gen0 set it off on intended learning). The KL alarm is
        # always KL(current champion || new) (C1, 12-03: never the parent nor the candidate training started from,
        # so drift from the champion over carried-on generations is seen); KL(target || new) is reported.
        "policy_reference": "target",
        # flatter than its targets (user decision 2026-12-03 item 3, beside the target-entropy change alarm): the mean
        # policy entropy of a decision type above this x the mean entropy of its completed-Q targets (target
        # reference only: alarms.json policy rows with entropy_target)
        "entropy_over_target_ratio": 1.5,
        # sharper than its targets (C5, 12-03): with the target reference the D5 alarm is one-sided, mean policy entropy
        # below this x the target entropy (collapse); the flat side is entropy_over_target_ratio. The symmetric
        # entropy_change_ratio applies only to the "champion" reference, so no row triggers twice.
        "entropy_under_target_ratio": 0.5,
        "min_rows": 50,  # decision types with fewer holdout rows are reported, not alarmed nor averaged
        # BehaviorMetrics columns, percentage points against the champion's same cell: these only when worse (up)...
        "behaviour_worse": {"① kill not closed": 10.0, "② free damage missed": 10.0, "③ land not played": 10.0},
        # ...and these either way
        "behaviour_either": {"④ pass share": 10.0},
        # mana waste (user directive 2026-11-30), relative to the champion's same cell: alarm if worse (up) by this
        # fraction or more (a rise from 0 counts); observation only, never a training signal
        "behaviour_worse_ratio": {"⑥ mana burned / turn": 0.10, "⑦ colour screw": 0.10, "⑧ mana left (b)+(c)": 0.10},
        # P14 (user decision 12-03 "행동 비율 경보"): every behaviour alarm also needs the 95% interval of the difference
        # between the two rates (Wald; Poisson for ⑥'s per-turn rate) to lie wholly on the worse side, and is not
        # judged when either cell's denominator is under behaviour_min_denominator ("표본 부족", insufficient sample)
        "behaviour_min_denominator": 100,
        # benchmark cell match score: alarm if at least this many points below the champion's same cell AND the 95%
        # interval of the difference (Wald, two independent proportions) lies wholly below zero
        "matchup_drop_points": 10.0,
        "matchup_min_matches": 30,
        "require_alarms": True,  # promote refuses without a fresh alarms.json
    },
    # Search health of each generation's self-play (user decision 2026-12-03 item 5; magicdosa/search_health.py):
    # alarm when the depth-1 share is more than depth1_points above the baseline (the first measurement, on the fixed
    # build) or a failure / shadow error / recovery-failed rate is above rate_ratio x baseline (and above rate_floor).
    # The loop stops on an alarm until rerun with --accept-search-health <reason>.
    "search_health": {"depth1_points": 10.0, "rate_ratio": 2.0, "rate_floor": 0.001},
    # Fixed holdout decision set for policy entropy/KL, frozen in <root>/holdout.txt. kind "runs": every shard under
    # `runs`, played on `seed_range` (a league seed block of its own, never trained on); kind "split-test": the first
    # `shards` games of a training split's test part. The phase-4 holdout is a dedicated run of the bootstrap champion
    # on its own seed block, `python -m magicdosa.loop holdout <root>` (`games` games), played before the first
    # generation; the loop refuses to train without one. holdout-add only when decks or matchups are added. Training
    # leaves these shards out (finetune --exclude <root>/holdout.txt). The old default (gen3-d's test split) is
    # encoder 5 and is refused (pre-gen0 audit B4).
    "holdout": {"kind": "runs", "runs": [], "seed_range": None, "games": 100, "split": None, "shards": 40,
                "source": "dedicated holdout run of the bootstrap champion (loop holdout)"},
    # Generation loop starting values (user directive 2026-11-29 item 4, planning issue 2). finetune reads lr,
    # weight_decay, value_weight, value_positions_per_game, balance_matchups and epochs = passes_per_sample /
    # buffer_generations (fractional) through --league-config; `league buffer` lists the self-play runs of the last
    # buffer_generations generations. passes_per_sample 2 (directive 2026-11-29 "망 크기·과적합", was 4): the value
    # head overfits after about one pass.
    "generation": {"games": 500, "buffer_generations": 4, "balance_matchups": True, "passes_per_sample": 2,
                   "value_positions_per_game": 32,
                   "optimizer": "adamw", "lr": 1e-3, "weight_decay": 1e-4, "policy_weight": 1.0, "value_weight": 1.0,
                   "promote_every_generation": True},
    # Self-play exploration (user directive 2026-11-29 item 6): Gumbel noise only, no opening randomisation, pure
    # self-play (the champion against itself). Recorded for the loop runner; `props` go on every self-play run.
    "selfplay": {"exploration": "gumbel-noise", "opening_randomisation": False, "opponents": "self",
                 "props": ["-Dmagicdosa.search.gumbelNoise=true"]},
    # Cycle check (item 6): every `every` generations (registration order), a short match of the new net against the
    # nets `back` generations earlier, in `mode`; results go to <root>/cycle-trend.md. Recorded, not an alarm.
    "cycle": {"every": 3, "back": [2, 3], "kind": "bench", "mode": "search"},
    # Phase-4 gates (item 7). Attempted only after the generation's policy health check passed (alarms.json with no
    # policy alarm). (a) net alone (policy argmax) vs plain Forge AI, Wilson 95% lower end of the match score > 45%,
    # with sampling and value greedy reported only; (b) search 1x vs Forge AI with FlatMC at Forge defaults, SPRT
    # H0 .50 / H1 .60. Bo3, seats alternating, paired seeds. `runner_support` lists what HeadToHead lacks (nothing now).
    "phase4_gates": {
        "net": {"kind": "net45", "mode": "net-argmax", "opponent": "forge-ai-plain",
                "report_only": ["net-sample", "value-greedy"]},
        "search": {"kind": "win55", "mode": "search", "opponent": "forge-ai-flatmc"},
        "flatmc": {"settings": "Forge defaults (forge-ai AiProps FLAT_MC_*: max candidates 5, rollouts per candidate 4, "
                               "max playout plays 6, combo playout plays 14, decision budget 450 ms, turn budget 2000 ms, "
                               "attack refinement per profile FLAT_MC_ATTACK)",
                   "time_dependent": True},
        "paired_seeds": True,
        # runner support (2026-11-29): plain Forge AI side -Dmagicdosa.agentPolicyA=forge-ai, FlatMC
        # -Dmagicdosa.flatMonteCarloA=true, paired seeds -Dmagicdosa.pairedSeeds=true (HeadToHead / RandomGames)
        "runner_support": {},
    },
    # Holdout shards are read at the protocols versions.py accepts (holdout_protocols(): PROTOCOL_VERSION and
    # COMPATIBLE_PROTOCOLS), never at a list frozen in league.json. A league.json may still add older ones under
    # "holdout_extra_protocols" (default none).
    # Gen0 acceptance (user decision 2026-11-29, direction A3): `league gen0-acceptance <root> <gen0>` lists the runs
    # (fresh league seed blocks, Bo3 match unit, seats alternating as HeadToHead does, paired seeds) and, with
    # --summary, decides. Gen0 passes only if every run that is not report-only passes on an accepted run (run_health)
    # and the holdout value AUC and ECE are within the floors. The floors are PROPOSED: not below the old gen0
    # (gen0-run2) on the gen3 holdout, the only self-play holdout both old models were measured on.
    "gen0_acceptance": {
        "runs": [
            {"key": "sample-vs-random", "mode": "net-sample", "opponent": "random", "kind": "gen0-sample80"},
            {"key": "search-vs-random", "mode": "search", "opponent": "random", "kind": "gen0-above50"},
            {"key": "argmax-vs-random", "mode": "net-argmax", "opponent": "random", "kind": "bench",
             "report_only": True},
            {"key": "search-vs-forge-ai", "mode": "search", "opponent": "forge-ai-plain", "kind": "bench",
             "report_only": True},
            {"key": "argmax-vs-forge-ai", "mode": "net-argmax", "opponent": "forge-ai-plain", "kind": "bench",
             "report_only": True},
        ],
        "paired_seeds": True,
        # Prior health (2026-11-30 directive "preliminary gen0" item 4): the search's policy prior
        # (-Dmagicdosa.search.prior=policy, docs/search.md) may be turned on for a generation only after this verdict
        # passed: `sample_run` (network sampling T = 1 vs random, its kind's verdict) PASS on an accepted run AND the
        # policy entropy per decision type not flat (alarms.entropy_flat_ratio x the uniform entropy, types with
        # alarms.min_rows+ rows; gen0 has no reference generation, so only the flat check applies), measured on the
        # generation's own search decisions in the `entropy_runs` (search at 1x; rows with search_status COMPLETED,
        # policy_trained_rows), not on the holdout: an imitation holdout has no search rows (12-03 coordinator).
        # `report_run` (network argmax vs random) is reported only. Written to gen0-acceptance.json and
        # generations/<name>/prior-health.json; the loop refuses the policy prior for a champion without a pass.
        "prior_health": {"sample_run": "sample-vs-random", "report_run": "argmax-vs-random",
                         "entropy_runs": ["search-vs-random", "search-vs-forge-ai"]},
        "value": {"auc_min": 0.74, "ece_max": 0.10, "status": "proposed",
                  "basis": "old gen0 (gen0-run2): AUC 0.741 on the gen3 test split, ECE 0.106 on the gen3 holdout "
                           "(30,099 rows); gen3-d: AUC 0.842, ECE 0.042. The new gen0 must not be worse than the old "
                           "one. Measured on the new holdout (the gen0 holdout run), so not the same rows."},
        "reference": {
            "gen0-run2 (old gen0)": {"auc": 0.741, "ece": 0.106, "bce": 0.615, "brier": 0.211},
            "gen3-d": {"auc": 0.842, "ece": 0.042, "bce": 0.482, "brier": 0.157},
            "source": "AUC: docs/python-training.md gen-3 test split; BCE/Brier/ECE: "
                      "E:/magicdosa-runs/measure/gen3-holdout.json (all rows). Encoder 5: they cannot be re-run on "
                      "the new shards."},
    },
    "chain_dir": None,  # folder with sprt_status.py (default: <repo>/scripts/chain)
}

# BehaviorMetrics seat mode of each benchmark mode (value-greedy seats are told apart since 2026-11-30)
MODE_ROW = {"search": "search", "value-greedy": "value-greedy", "net-argmax": "network", "net-sample": "network"}


# ---------------------------------------------------------------- files

def _now() -> str:
    return _dt.datetime.now().isoformat(timespec="seconds")


def _sha(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def _merge(base: Dict, over: Dict) -> Dict:
    out = copy.deepcopy(base)
    for k, v in over.items():
        out[k] = _merge(out[k], v) if isinstance(v, dict) and isinstance(out.get(k), dict) else v
    return out


class League:
    def __init__(self, root: str | Path):
        self.root = Path(root)
        cfg = self.root / "league.json"
        self.config = _merge(DEFAULT_CONFIG, json.loads(cfg.read_text(encoding="utf-8")) if cfg.exists() else {})
        st = self.root / "state.json"
        self.state = json.loads(st.read_text(encoding="utf-8")) if st.exists() else {
            "champion": None, "generations": {}, "events": [], "next_seed": self.config["seeds"]["base"]}
        self.reserved_blocks()

    # state
    def save(self) -> None:
        self.root.mkdir(parents=True, exist_ok=True)
        tmp = self.root / "state.json.tmp"
        tmp.write_text(json.dumps(self.state, indent=1, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.root / "state.json")

    def event(self, kind: str, name: Optional[str], **detail) -> None:
        self.state["events"].append({"time": _now(), "event": kind, "name": name, **detail})

    def gen_dir(self, name: str) -> Path:
        return self.root / "generations" / name

    def gen(self, name: str) -> Dict:
        if name not in self.state["generations"]:
            raise SystemExit(f"unknown generation {name}")
        return self.state["generations"][name]

    def model(self, name: str, kind: str = "onnx") -> Path:
        return self.gen_dir(name) / ("model.onnx" if kind == "onnx" else "model.pt")

    def reserved_blocks(self) -> Dict[str, int]:
        """Named seed blocks the allocator never hands out (state.json reserved_seed_blocks, from league.json
        seeds.reserved the first time). A state whose holdout already has a block (allocated before reservations)
        keeps that one as the holdout's."""
        r = self.state.get("reserved_seed_blocks")
        if r is None:
            r = {k: int(v) for k, v in (self.config["seeds"].get("reserved") or {}).items()}
            had = sorted(v for k, v in self.state.get("seed_blocks", {}).items() if k.startswith("holdout-"))
            if had and "holdout" in r:
                r["holdout"] = had[0]
            self.state["reserved_seed_blocks"] = r
        return r

    def seeds_for(self, run: str, reserved: Optional[str] = None) -> int:
        """Seed base of a run: allocated once from the league block allocator and remembered. The allocator skips the
        reserved blocks; `reserved` names the reserved block this run is for (the holdout run), refused when another
        run already has it."""
        runs = self.state.setdefault("seed_blocks", {})
        blocks = self.reserved_blocks()
        if reserved is not None:
            if reserved not in blocks:
                raise SystemExit(f"no reserved seed block {reserved} (league.json seeds.reserved)")
            base = blocks[reserved]
            other = sorted(k for k, v in runs.items() if v == base and k != run)
            if other:
                raise SystemExit(f"reserved seed block {reserved} ({base}) already belongs to {', '.join(other)}")
            runs[run] = base
            return base
        if run not in runs:
            size = self.config["seeds"]["block"]
            nxt = self.state["next_seed"]
            while any(r < nxt + size and nxt < r + size for r in blocks.values()):
                nxt += size  # never a reserved block, nor one overlapping it
            runs[run] = nxt
            self.state["next_seed"] = nxt + size
        return runs[run]

    def promotion_settings(self) -> tuple[sprt.Settings, Path]:
        """SPRT settings of promotion runs (league.json over the base gate kind), written to promotion-sprt.json."""
        cp = {k: v for k, v in self.config["promotion"].items() if k != "mode"}
        f = self.root / "promotion-sprt.json"
        self.root.mkdir(parents=True, exist_ok=True)
        f.write_text(json.dumps(cp, indent=1), encoding="utf-8")
        return sprt.Settings.of(str(f)), f

    def champion_chain(self) -> List[str]:
        """Champions in the order they took the title (promotions, bootstrap and rollbacks)."""
        return [e["name"] for e in self.state["events"] if e["event"] in ("bootstrap", "promoted", "rollback")]


# ---------------------------------------------------------------- init / register

def holdout_paths(h: Dict) -> List[str]:
    """Shard paths of a holdout definition (league.json "holdout"). Crashed, unfinished and repro folders never
    count (finetune.not_training_data)."""
    from .finetune import not_training_data
    if h["kind"] == "split-test":
        split = json.loads(Path(h["split"]).read_text(encoding="utf-8"))
        return sorted(split.get("test", []))[:h["shards"]]
    if h["kind"] == "runs":
        return sorted(str(p) for r in h["runs"] for p in Path(r).rglob("*.arrow")
                      if not not_training_data(p.relative_to(r).parts[:-1]))
    raise ValueError(f"unknown holdout kind {h['kind']}")


def holdout_protocols(lg: League) -> tuple:
    """Protocols the holdout shards are read at: versions.py's current and compatible ones, plus any
    league.json "holdout_extra_protocols". A "holdout_protocols" list a league.json froze earlier is ignored."""
    from . import versions
    extra = lg.config.get("holdout_extra_protocols") or ()
    return tuple(sorted({versions.PROTOCOL_VERSION, *versions.COMPATIBLE_PROTOCOLS, *map(int, extra)}))


def check_holdout(lg: League, paths: Sequence[str]) -> None:
    """Refuses a holdout whose first shard cannot be read with this package's versions (encoder, vocabulary,
    protocol): every alarm and gate attempt would fail on it later (pre-gen0 audit B4)."""
    if not paths:
        return
    from . import shards
    try:
        shards.read_shard(paths[0], holdout_protocols(lg))
    except Exception as e:  # missing file, not Arrow, other versions
        raise SystemExit(f"holdout refused: first shard {paths[0]}: {e}")


def _write_holdout(lg: League, paths: List[str], mode: str = "w") -> None:
    with open(lg.root / "holdout.txt", mode, encoding="utf-8") as f:
        f.write("".join(p + "\n" for p in paths))


def init(root: str | Path, holdout_from: Optional[str] = None, holdout_shards: Optional[int] = None) -> League:
    lg = League(root)
    lg.root.mkdir(parents=True, exist_ok=True)
    if holdout_from:  # another split for a split-test holdout
        lg.config["holdout"] = {**lg.config["holdout"], "kind": "split-test", "split": str(holdout_from),
                                "source": f"test split of {holdout_from}"}
    if holdout_shards:
        lg.config["holdout"]["shards"] = holdout_shards
    if not (lg.root / "league.json").exists():
        (lg.root / "league.json").write_text(json.dumps(lg.config, indent=1, ensure_ascii=False), encoding="utf-8")
    h = lg.config["holdout"]
    if not (lg.root / "holdout.txt").exists() and (h["kind"] != "split-test" or Path(h["split"]).exists()):
        paths = holdout_paths(h)
        check_holdout(lg, paths)
        _write_holdout(lg, paths)
        lg.state["holdout"] = [{"time": _now(), "definition": h, "shards": len(paths)}]
        lg.event("holdout", None, source=h.get("source"), seed_range=h.get("seed_range"), shards=len(paths))
    if not any(e["event"] == "seeds-reserved" for e in lg.state["events"]):
        size = lg.config["seeds"]["block"]
        lg.event("seeds-reserved", None, blocks={k: f"{v}-{v + size - 1}" for k, v in lg.reserved_blocks().items()})
    lg.save()
    return lg


def holdout_add(lg: League, runs: List[str], seed_range: str, reason: str) -> int:
    """Adds the shards of new holdout runs (new decks or matchups only); the existing holdout never changes."""
    f = lg.root / "holdout.txt"
    old = set(f.read_text(encoding="utf-8").split()) if f.exists() else set()
    new = [p for p in holdout_paths({"kind": "runs", "runs": runs}) if p not in old]
    check_holdout(lg, new)
    _write_holdout(lg, new, "a")
    lg.state.setdefault("holdout", []).append({"time": _now(), "definition": {"kind": "runs", "runs": list(runs),
                                               "seed_range": seed_range}, "shards": len(new), "reason": reason})
    lg.event("holdout-add", None, seed_range=seed_range, shards=len(new), reason=reason)
    lg.save()
    return len(new)


def holdout_shards(lg: League) -> List[str]:
    f = lg.root / "holdout.txt"
    return f.read_text(encoding="utf-8").split() if f.exists() else []


def set_holdout(lg: League, runs: List[str], seed_range: str, source: str) -> int:
    """Freezes the phase-4 holdout from dedicated runs (loop holdout). Refuses when holdout.txt already has shards:
    the holdout never changes (holdout-add appends for new decks or matchups only)."""
    if holdout_shards(lg):
        raise SystemExit("holdout.txt already has shards; it never changes (holdout-add for new decks or matchups)")
    h = {**lg.config["holdout"], "kind": "runs", "runs": list(runs), "seed_range": seed_range, "source": source}
    paths = holdout_paths(h)
    if not paths:
        raise SystemExit(f"holdout runs {runs} have no shards")
    check_holdout(lg, paths)
    _write_holdout(lg, paths)
    lg.state.setdefault("holdout", []).append({"time": _now(), "definition": h, "shards": len(paths)})
    lg.event("holdout", None, source=source, seed_range=seed_range, shards=len(paths))
    lg.save()
    return len(paths)


def add_selfplay(lg: League, by: str, runs: List[str]) -> List[str]:
    """Records self-play runs and the generation that played them (the training buffer's unit). Idempotent: a run
    already recorded is not recorded again (a loop rerun after a crash between this save and the loop's own, S2).
    Returns the runs newly recorded."""
    lg.gen(by)
    known = {str(Path(r).resolve()) for e in lg.state.get("selfplay", []) for r in e["runs"]}
    new = [r for r in runs if str(Path(r).resolve()) not in known]
    if not new:
        return []
    lg.state.setdefault("selfplay", []).append({"time": _now(), "generation": by, "runs": list(new)})
    lg.event("selfplay", by, runs=len(new))
    lg.save()
    return new


def buffer_runs(lg: League) -> List[str]:
    """Self-play runs of the last generation.buffer_generations self-play batches, in collection order (sliding
    replay buffer). One batch per loop generation (an add_selfplay entry), whoever played it and whatever became of
    its candidate: a rejected generation's data stays in, but the window always holds at most buffer_generations
    batches. (Before 12-04 the window was keyed by the playing generation, so during a rejection streak, with the
    champion playing every batch, nothing ever left it: pre-gen0 audit S1 / audit-python-1203 P10.)"""
    sp = lg.state.get("selfplay", [])
    return [r for e in sp[-lg.config["generation"]["buffer_generations"]:] for r in e["runs"]]


def record_search_health(lg: League, name: str, m: Dict) -> List[str]:
    """Stores a generation's search-health measurement in league state (search_health[name]). The first one becomes
    the baseline (search_health_baseline; 12-03 item 5: the first fixed-build measurement), so only the shadow-stop
    rule (12-04, no baseline) applies to it; later ones also get the baseline rules."""
    from . import search_health
    lg.state.setdefault("search_health", {})[name] = m
    base = lg.state.get("search_health_baseline")
    if base is None:
        lg.state["search_health_baseline"] = {"generation": name, "time": _now(), "metrics": m}
        lg.event("search-health-baseline", name)
        alarms = search_health.check(m, None, lg.config.get("search_health"))
    else:
        alarms = search_health.check(m, base["metrics"], lg.config.get("search_health"))
    lg.event("search-health", name, alarms=len(alarms),
             open_shadow_stops=sum(1 for s in m.get("shadow_stops", []) if s.get("status") == "open"))
    lg.save()
    return alarms


def hold_selfplay(lg: League, name: str, run: str, alarms: List[str]) -> None:
    """C6 (12-03): a generation stopped by a search-health alarm keeps its self-play out of the buffer until the
    cause is known (state held_selfplay; the loop does not collect it). release_selfplay records the cause."""
    lg.state.setdefault("held_selfplay", {})[name] = {"time": _now(), "run": run, "alarms": alarms}
    lg.event("selfplay-held", name, alarms=len(alarms))
    lg.save()


def release_selfplay(lg: League, name: str, cause: str) -> None:
    h = lg.state.get("held_selfplay", {}).pop(name, None)
    if h is not None:
        lg.state.setdefault("released_selfplay", {})[name] = {**h, "released": _now(), "cause": cause}
        lg.event("selfplay-released", name, cause=cause)
        lg.save()


SHADOW_CAUSES = "shadow-stop-causes.tsv"


def shadow_causes(lg: League) -> List[Dict]:
    """The known shadow-stop causes: <root>/shadow-stop-causes.tsv, next to the league state, kept by the shadow
    fix session (design-wording-1203 section 3). One cause per line, `match<TAB>cause`, '#' comments; a stop whose
    shadow_error line contains `match` is known, any other is unknown (open). No file: every stop is unknown."""
    f = lg.root / SHADOW_CAUSES
    out = []
    for line in f.read_text(encoding="utf-8").splitlines() if f.exists() else []:
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        match, _, cause = line.partition("\t")
        if match.strip():
            out.append({"match": match.strip(), "cause": cause.strip() or "(no text)"})
    return out


def add_shadow_cause(lg: League, match: str, cause: str) -> Dict:
    """Appends a known cause to the list file (12-04: each stop is an open defect until its cause is known)."""
    if not match.strip() or "\t" in match or "\n" in match + cause:
        raise SystemExit("--match must be one non-empty line without tabs")
    f = lg.root / SHADOW_CAUSES
    head = "" if f.exists() else ("# Known shadow-stop causes (docs/league.md, search health): match<TAB>cause. A stop "
                                  "whose shadow_error line contains match is known; kept by the shadow fix session.\n")
    with open(f, "a", encoding="utf-8", newline="\n") as h:
        h.write(head + f"{match.strip()}\t{cause.strip()}\n")
    lg.event("shadow-cause", None, match=match, cause=cause)
    lg.save()
    return {"match": match.strip(), "cause": cause.strip()}


def rebaseline_search_health(lg: League, reason: str) -> Optional[Dict]:
    """C6 (12-03): after a user-approved merge that changes the search, entity IDs or the protocol, the search-health
    baseline is measured again: the current one goes to search_health_baselines (history) and the next measurement
    (the first self-play on the new build) becomes the baseline."""
    old = lg.state.pop("search_health_baseline", None)
    if old is not None:
        lg.state.setdefault("search_health_baselines", []).append({**old, "replaced": _now(), "reason": reason})
    lg.event("search-health-rebaseline", None, reason=reason)
    lg.save()
    return old


def buffer_batches(lg: League) -> int:
    """Self-play batches (one per loop generation: add_selfplay entries) in the buffer_runs window. The training
    budget divides passes_per_sample by this while the buffer fills (user decision 12-03 item 1), so each
    generation trains about passes_per_sample x one batch of steps."""
    runs = set(buffer_runs(lg))
    return sum(1 for e in lg.state.get("selfplay", []) if any(r in runs for r in e["runs"]))


CARRY_RESET = 3  # user decision 12-03 item 4: after this many rejections in a row, training starts from the champion again


def train_start(lg: League) -> str:
    """The generation the next generation trains from (user decision 2026-12-03 item 4, carry-on training; C2): the
    latest candidate rejected by its promotion SPRT (H0 accepted or the cap decision), so training carries on from it;
    the champion otherwise. Read from the league events: each "rejected" adds one to the count of rejections in a
    row; "promoted", "rollback" and "bootstrap" reset it to 0 (and the start to the new champion); "held" (an alarm or
    an unhealthy run, waiting for a person) neither counts nor becomes a start. At CARRY_RESET rejections in a row (3,
    6, ...) the start is the champion again, and the next rejected one starts a new carry chain. Self-play always
    uses the champion."""
    streak, last = 0, None
    for e in lg.state.get("events", []):
        if e["event"] == "rejected":
            streak, last = streak + 1, e["name"]
        elif e["event"] in ("promoted", "rollback", "bootstrap"):
            streak, last = 0, None
    if streak == 0 or streak % CARRY_RESET == 0 or last not in lg.state["generations"]:
        return lg.state["champion"]
    return last


def register(lg: League, name: str, checkpoint: str, onnx: str, build: str, data: str = "", seeds: str = "",
             split: Optional[str] = None, bootstrap: bool = False, train_log: Optional[str] = None,
             train_start_gen: Optional[str] = None) -> Dict:
    if name in lg.state["generations"]:
        raise SystemExit(f"generation {name} is already registered")
    d = lg.gen_dir(name)
    d.mkdir(parents=True)
    shutil.copy2(checkpoint, d / "model.pt")
    shutil.copy2(onnx, d / "model.onnx")
    if split:
        shutil.copy2(split, d / "split.json")
    if data and Path(data).is_file():
        data = Path(data).read_text(encoding="utf-8").strip()
    holdout = lg.root / "holdout.txt"
    overlap = []
    if split and holdout.exists():  # holdout shards the generation trained on: its entropy/KL would be in-sample
        train = set(json.loads(Path(split).read_text(encoding="utf-8")).get("train", []))
        overlap = [p for p in holdout.read_text(encoding="utf-8").split() if p in train]
    meta = {"name": name, "registered": _now(), "parent": lg.state["champion"], "build": build,
            "checkpoint": {"source": str(checkpoint), "sha256": _sha(d / "model.pt")},
            "onnx": {"source": str(onnx), "sha256": _sha(d / "model.onnx")},
            "training_data": data, "training_seeds": seeds, "holdout_overlap": len(overlap),
            "training_log": str(train_log) if train_log else None,
            "train_start": _train_start_record(lg, train_start_gen),
            # C1 (12-03): the KL alarm's reference, apart from the training start
            "alarm_reference": lg.state["champion"]}
    (d / "meta.json").write_text(json.dumps(meta, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.state["generations"][name] = {"status": "candidate", "parent": lg.state["champion"], "registered": meta["registered"]}
    if meta["train_start"]:
        lg.state["generations"][name]["train_start"] = meta["train_start"]
    # N6: whether its training data had self-play shards of this league (else an imitation model)
    played = {r for e in lg.state.get("selfplay", []) for r in e["runs"]}
    lg.state["generations"][name]["selfplay_trained"] = any(r in played for r in str(meta["training_data"]).split())
    lg.event("registered", name, parent=lg.state["champion"], build=build, holdout_overlap=len(overlap))
    if bootstrap:
        if lg.state["champion"] is not None:
            raise SystemExit("--bootstrap only for the first champion")
        lg.state["generations"][name]["status"] = "champion"
        lg.state["champion"] = name
        lg.event("bootstrap", name)
    lg.save()
    return meta


# ---------------------------------------------------------------- run plan

COMMON = ["-Dmagicdosa.agentBudgetPerCandidate=12", "-Dmagicdosa.agentBudgetMultiplierA=1",
          "-Dmagicdosa.agentBudgetMultiplierB=1"]


def side_props(side: str, mode: str, model: Optional[str]) -> List[str]:
    """HeadToHead properties that make side A or B play in a mode (docs/league.md, table of modes)."""
    s = f"-Dmagicdosa.side{side}.magicdosa."
    if mode == "random":
        return [f"-Dmagicdosa.agentPolicy{side}=random"]
    if mode in ("forge-ai", "forge-ai-plain"):  # plain Forge AI, no agent-core (HeadToHead, 2026-11-29)
        return [f"-Dmagicdosa.agentPolicy{side}=forge-ai"]
    if mode == "forge-ai-flatmc":  # plain Forge AI with Forge's Flat Monte Carlo at its defaults
        return [f"-Dmagicdosa.agentPolicy{side}=forge-ai", f"-Dmagicdosa.flatMonteCarlo{side}=true"]
    if mode == "shadow-forge-ai":  # Forge AI deciding through the shadow game (belief samples of hidden cards)
        return [f"-Dmagicdosa.agentPolicy{side}=shadow-forge-ai"]
    leaf = [f"{s}search.leafModel={model}"]
    if mode == "search":
        return [f"-Dmagicdosa.agentPolicy{side}=search", f"{s}search.algorithm=gumbel"] + leaf
    if mode == "value-greedy":
        return [f"-Dmagicdosa.agentPolicy{side}=search", f"{s}search.algorithm=ucb1", f"{s}agentBudgetPerCandidate=1",
                f"{s}search.wideningMin=0", f"{s}search.treeReuse=false"] + leaf
    if mode == "net-argmax":
        return [f"-Dmagicdosa.agentPolicy{side}=network"] + leaf
    if mode == "net-sample":
        return [f"-Dmagicdosa.agentPolicy{side}=network", f"{s}network.temperature=1"] + leaf
    raise ValueError(f"unknown mode {mode}")


def run_name(name: str, what: str) -> str:
    return f"league-{name}-{what}"


def cycle_opponents(lg: League, name: str) -> List[tuple]:
    """(generation, how far back) of the cycle check for this generation, if it is due (every N registrations)."""
    order = list(lg.state["generations"])
    i = order.index(name)
    c = lg.config["cycle"]
    if c["every"] <= 0 or i == 0 or i % c["every"]:
        return []
    return [(order[i - k], k) for k in c["back"] if i - k >= 0]


def bench_length(lg: League, name: str) -> str:
    """"full" for every benchmark.full_every-th generation in registration order (the first one included), else
    "light"."""
    every = int(lg.config["benchmark"].get("full_every") or 1)
    i = list(lg.state["generations"]).index(name)
    return "full" if every <= 1 or i % every == 0 else "light"


def bench_kind(lg: League, length: str) -> tuple[str, Dict[str, int]]:
    """The gate kind file of a benchmark cell length (<root>/bench-<length>.json: the base kind with cap_matches set
    for a light cell, cap_games for a full one) and its length ({"matches": n} or {"games": n})."""
    b = lg.config["benchmark"]
    size = {"games": int(b["full_games"])} if length == "full" else {"matches": int(b["light_matches"])}
    f = lg.root / f"bench-{length}.json"
    lg.root.mkdir(parents=True, exist_ok=True)
    f.write_text(json.dumps({"base": b["kind"], **{f"cap_{k}": v for k, v in size.items()}}, indent=1),
                 encoding="utf-8")
    return str(f), size


def _size_text(size: Dict[str, int]) -> str:
    return " ".join(f"{v} {k}" for k, v in size.items())


def pending_rechecks(lg: League, name: str) -> List[str]:
    """Benchmark cells whose light-cell alarms wait for a full-length recheck (alarms.json "rechecks")."""
    f = lg.gen_dir(name) / "alarms.json"
    if not f.exists():
        return []
    return [r["cell"] for r in json.loads(f.read_text(encoding="utf-8")).get("rechecks", [])]


def plan(lg: League, name: str, runs: str | Path) -> List[Dict]:
    """The promotion run and the benchmark cells of a generation, with fixed seeds, plus the full-length rechecks of
    light cells that raised an alarm (once planned, always listed). Saves the seed allocation."""
    lg.gen(name)
    champ = lg.state["champion"]
    out = []
    new = str(lg.model(name))
    cfg_p, cfg_b = lg.config["promotion"], lg.config["benchmark"]
    if champ is not None and champ != name:
        r = run_name(name, "promote")
        mode = cfg_p["mode"]
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r),
                    "kind": str(lg.promotion_settings()[1]),
                    "prefix": f"lp{name}-", "label": name,
                    "notes": f"league promotion: A champion {champ} ({mode}), B {name} ({mode})",
                    "props": COMMON + side_props("A", mode, str(lg.model(champ))) + side_props("B", mode, new)})
    length = bench_length(lg, name)
    kind, size = bench_kind(lg, length)
    full_kind, full_size = bench_kind(lg, "full")
    pending = set(pending_rechecks(lg, name))
    rechecks = []
    for opp in cfg_b["opponents"]:
        if opp == "champion" and (champ is None or champ == name):
            continue
        for mode in cfg_b["modes"]:
            r = run_name(name, f"bench-{opp}-{mode}")
            a = side_props("A", mode, str(lg.model(champ))) if opp == "champion" else side_props("A", opp, None)
            cell = f"{opp}/{mode}"
            who = f"A {opp}{' ' + champ + ' (' + mode + ')' if opp == 'champion' else ''}, B {name} ({mode})"
            out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r), "kind": kind,
                        "prefix": f"lb{name}-", "label": name, "cell": cell, "length": length, **size,
                        "notes": f"league benchmark ({length}, {_size_text(size)}): {who}",
                        "props": COMMON + a + side_props("B", mode, new)})
            rr = r + "-recheck"
            if length == "light" and (cell in pending or rr in lg.state.get("seed_blocks", {})):
                rechecks.append({"run": rr, "dir": str(Path(runs) / rr), "seed": lg.seeds_for(rr), "kind": full_kind,
                                 "prefix": f"lr{name}-", "label": name, "recheck_of": cell, **full_size,
                                 "notes": f"league benchmark recheck ({_size_text(full_size)}) of the light cell "
                                          f"{cell}: {who}",
                                 "props": COMMON + a + side_props("B", mode, new)})
    out += rechecks
    cyc = lg.config["cycle"]
    for old, back in cycle_opponents(lg, name):
        r = run_name(name, f"cycle-{old}")
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r), "kind": cyc["kind"],
                    "prefix": f"lc{name}-", "label": name, "cycle": {"opponent": old, "back": back},
                    "notes": f"league cycle check: A {old} ({back} generations back), B {name} ({cyc['mode']})",
                    "props": COMMON + side_props("A", cyc["mode"], str(lg.model(old)))
                    + side_props("B", cyc["mode"], new)})
    lg.save()
    check_full_budget(out, "promotion and benchmark")
    return out


def policy_healthy(lg: League, name: str) -> tuple[bool, str]:
    """Precondition of the phase-4 gates: alarms.json exists, was computed with the policy check, and no policy
    (entropy or KL) alarm is triggered."""
    f = lg.gen_dir(name) / "alarms.json"
    if not f.exists():
        return False, "no alarms.json"
    al = json.loads(f.read_text(encoding="utf-8"))
    if not al.get("policy"):
        return False, "alarms.json has no policy check (holdout missing or --no-policy)"
    bad = [t for t in al["triggered"] if t.startswith("policy")]
    return (not bad), ("; ".join(bad) if bad else "policy entropy and KL within limits")


def gate_plan(lg: League, name: str, runs: str | Path, check: bool = True) -> List[Dict]:
    """Phase-4 gate runs of a generation; refuses while the policy health check has not passed (`check`). Each entry
    lists the runner support it still needs (`requires`), so nothing is started with properties the runner ignores."""
    ok, why = policy_healthy(lg, name)
    if check and not ok:
        raise SystemExit(f"phase-4 gates of {name} not attempted: policy health check not passed ({why})")
    g = lg.config["phase4_gates"]
    new = str(lg.model(name))
    out = []
    for key in ("net", "search"):
        cfg = g[key]
        for mode, report in [(cfg["mode"], False)] + [(m, True) for m in cfg.get("report_only", [])]:
            r = run_name(name, f"gate-{key}-{mode}")
            out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r),
                        "kind": "bench" if report else cfg["kind"], "prefix": f"lg{name}-", "label": name,
                        "gate": key, "report_only": report,
                        "notes": f"phase-4 gate {key}: A {cfg['opponent']}, B {name} ({mode})"
                                 + (f"; FlatMC {g['flatmc']['settings']}" if "flatmc" in cfg["opponent"] else "")
                                 + ("; paired seeds" if g["paired_seeds"] else ""),
                        "requires": [k for k in (cfg["opponent"], "paired_seeds" if g["paired_seeds"] else None)
                                     if k in g["runner_support"]],
                        "props": COMMON + (["-Dmagicdosa.pairedSeeds=true"] if g["paired_seeds"] else [])
                        + side_props("A", cfg["opponent"], None) + side_props("B", mode, new)})
    lg.save()
    check_full_budget(out, "gate")
    return out


def gate_summary(lg: League, name: str, runs: str | Path) -> List[Dict]:
    """Verdicts of the phase-4 gate runs into generations/<name>/gates.json. A gate passes only when its kind's verdict
    is PASS and the run is accepted (run_health: 0 unintended fallbacks, 0 refusals, RESULT PASS in every summary);
    an unhealthy run is "held", never passed or failed silently. Report-only runs get no verdict."""
    out = []
    for p in gate_plan(lg, name, runs, check=False):
        d = Path(p["dir"])
        results, excluded = run_results(lg, d) if d.exists() else ([], {})
        h = run_health(d)
        row = {"gate": p["gate"], "run": p["run"], "kind": p["kind"], "report_only": p["report_only"],
               **cell_score(results), "excluded_matches": {str(k): r for k, r in sorted(excluded.items())},
               "health": h}
        if not p["report_only"]:
            v = sprt.run(results, sprt.Settings.of(p["kind"]))
            row["verdict"] = v.line()
            row["outcome"] = ("held: " + health_line(h)) if not h["ok"] else \
                ("running" if v.result == "running" else v.result)
        out.append(row)
    (lg.gen_dir(name) / "gates.json").write_text(json.dumps(out, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.event("gates", name, outcomes={r["run"]: r.get("outcome") for r in out if not r["report_only"]})
    lg.save()
    return out


def gen0_runs(lg: League, name: str, runs: str | Path) -> List[Dict]:
    """The gen0 acceptance runs (direction A3), in the `plan` line format: B is the generation in the run's mode, A
    the opponent; Bo3 match unit, seats alternating (HeadToHead), paired seeds, a fresh league seed block per run."""
    lg.gen(name)
    cfg = lg.config["gen0_acceptance"]
    new = str(lg.model(name))
    out = []
    for r in cfg["runs"]:
        run = run_name(name, f"accept-{r['key']}")
        out.append({"run": run, "dir": str(Path(runs) / run), "seed": lg.seeds_for(run), "kind": r["kind"],
                    "prefix": f"la{name}-", "label": name, "accept": r["key"],
                    "report_only": bool(r.get("report_only")),
                    "notes": f"gen0 acceptance {r['key']}: A {r['opponent']}, B {name} ({r['mode']}); Bo3, seats "
                             f"alternating" + ("; paired seeds" if cfg["paired_seeds"] else ""),
                    "props": COMMON + (["-Dmagicdosa.pairedSeeds=true"] if cfg["paired_seeds"] else [])
                    + side_props("A", r["opponent"], None) + side_props("B", r["mode"], new)})
    lg.save()
    check_full_budget(out, "gen0 acceptance")
    return out


def holdout_value(checkpoint: str | Path, tables) -> Dict:
    """Value BCE, Brier, ECE and AUC of a checkpoint on the holdout's value rows (shards.value_target_rows); the same
    per own-turn bucket of the deciding seat (`by_own_turn`: 1-3, 4-6, 7+, its own turns, not game turns), the draw
    rate, and, for a checkpoint with the auxiliary outcome head, that head's log loss and calibration overall and per
    bucket and horizon (`aux`, magicdosa.outcome)."""
    import torch
    from . import finetune, outcome, shards
    from .diag import _batches
    from .measure import value_errors
    from .model import to_tensors
    net, _ = finetune.load_net(checkpoint)
    net.eval()
    has_aux = getattr(net.config, "aux_outcome", False)
    v_all, y_all, own_all, cls_all, aux_all = [], [], [], [], []
    facts = {}
    with torch.no_grad():
        for t, rows, x in _batches(tables):
            _, v, pooled = net(to_tensors(x))
            keep = shards.value_target_rows(t)[rows]
            if id(t) not in facts:
                facts = {id(t): (outcome.own_turns(t), outcome.targets(t))}
            own, cls = facts[id(t)]
            v_all.append(v.numpy()[keep])
            y_all.append(shards.value_targets(t)[rows][keep])
            own_all.append(own[rows][keep])
            cls_all.append(cls[rows][keep])
            if has_aux:
                aux_all.append(torch.softmax(net.outcome_logits(pooled), -1).numpy()[keep])
    v, y = np.concatenate(v_all), np.concatenate(y_all)
    own, cls = np.concatenate(own_all), np.concatenate(cls_all)
    out = {**value_errors(v, y), "auc": finetune.auc(v, y), "by_own_turn": outcome.value_by_bucket(v, y, own),
           "draw_rate": outcome.draw_rate(cls)}
    if has_aux:
        out["aux"] = outcome.aux_by_bucket(np.concatenate(aux_all), cls, own)
    return out


def _f(x, digits: int = 3) -> str:
    return "-" if x is None or (isinstance(x, float) and math.isnan(x)) else f"{x:.{digits}f}"


def value_trend(lg: League, name: str, value_fn=holdout_value) -> Optional[Dict]:
    """Holdout value accuracy of generation `name` into generations/<name>/value.json (holdout_value), and the
    per-generation trend table <root>/value-trend.md over every generation that has one. Observation only: no alarm
    rule reads it (directive 2026-11-30). None (nothing written) when there is no holdout."""
    holdout = holdout_shards(lg)
    if not holdout:
        return None
    from . import shards
    tables = [shards.read_shard(q, holdout_protocols(lg)) for q in holdout]
    value = {"generation": name, "time": _now(), "holdout_shards": len(holdout),
             **value_fn(lg.model(name, "pt"), tables)}
    (lg.gen_dir(name) / "value.json").write_text(json.dumps(value, indent=1), encoding="utf-8")
    write_value_trend(lg)
    lg.event("value-trend", name, auc=value.get("auc"), ece=value.get("ece"))
    lg.save()
    return value


def write_value_trend(lg: League) -> None:
    buckets = ("1-3", "4-6", "7+")
    lines = ["# Holdout value trend", "",
             "Value head on the holdout's value rows, per generation. Buckets are the deciding seat's OWN turns "
             "(1-3, 4-6, 7+; rows before its first turn are in 1-3), not game turns. The auxiliary head's columns "
             "are its three-class log loss (win within k / opponent wins within k / not over) at k = 2, 4, 8 game "
             "turns, all rows. Observation only: no alarm reads this table.", "",
             "| generation | rows | AUC | ECE | BCE | AUC 1-3 / 4-6 / 7+ | ECE 1-3 / 4-6 / 7+ | rows 1-3 / 4-6 / 7+ "
             "| aux log loss k=2 / 4 / 8 (base rate) | draw rate |",
             "| --- | ---: | ---: | ---: | ---: | --- | --- | --- | --- | ---: |"]
    for g in lg.state["generations"]:
        f = lg.gen_dir(g) / "value.json"
        if not f.exists():
            continue
        v = json.loads(f.read_text(encoding="utf-8"))
        b = v.get("by_own_turn", {})
        aux = (v.get("aux") or {}).get("all") or {}
        aux_s = " / ".join(f"{_f(aux[k]['log_loss'])} ({_f(aux[k]['base_log_loss'])})" for k in ("2", "4", "8")
                           if k in aux) or "-"
        lines.append(f"| {g} | {v.get('rows', 0)} | {_f(v.get('auc'))} | {_f(v.get('ece'))} | {_f(v.get('bce'))} | "
                     + " / ".join(_f(b.get(k, {}).get("auc")) for k in buckets) + " | "
                     + " / ".join(_f(b.get(k, {}).get("ece")) for k in buckets) + " | "
                     + " / ".join(str(b.get(k, {}).get("rows", 0)) for k in buckets)
                     + f" | {aux_s} | {_f(v.get('draw_rate'))} |")
    (lg.root / "value-trend.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def prior_health_verdict(cfg: Dict, rows: List[Dict], policy: Optional[Dict], notes: List[str]) -> Dict:
    """The prior-health verdict from the acceptance runs' rows and the holdout policy entropy per decision type
    (policy_stats without a reference). passed: True when the sampling run passed on an accepted run and at least one
    decision type was checked with none flat; False when the sampling run failed or a type is flat; else None."""
    ph = cfg["gen0_acceptance"]["prior_health"]
    by = {r["accept"]: r for r in rows}
    sample = by.get(ph["sample_run"], {})
    report = by.get(ph["report_run"], {})
    min_rows = cfg["alarms"]["min_rows"]
    checked = sorted(d for d, r in (policy or {}).items() if r["rows"] >= min_rows)
    # the flat check only: no reference generation, so check_alarms sees no entropy_ref / kl_ref_new
    flat = check_alarms(cfg, {d: {k: v for k, v in r.items() if k in ("rows", "entropy", "uniform")}
                              for d, r in (policy or {}).items()}, None, None)
    failed = []
    outcome = sample.get("outcome")
    if outcome == "FAIL":
        failed.append(f"{ph['sample_run']}: FAIL ({sample.get('verdict', '')})")
    failed += flat
    notes = list(notes)
    if failed:
        passed = False
    elif outcome == "PASS" and checked:
        passed = True
    else:
        passed = None
        if outcome != "PASS":
            notes.append(f"{ph['sample_run']}: {outcome or 'no run'}")
        if not checked:
            notes.append(f"policy entropy not checked: no decision type with {min_rows}+ search rows")
    return {"passed": passed, "failed": failed,
            "sample_run": {"run": ph["sample_run"], "outcome": outcome, "score": sample.get("score"),
                           "matches": sample.get("matches")},
            "entropy": {"flat_ratio": cfg["alarms"]["entropy_flat_ratio"], "min_rows": min_rows,
                        "checked_types": checked, "per_type": policy},
            "report_only": {"run": ph["report_run"], "score": report.get("score"), "matches": report.get("matches")},
            "notes": notes}


def prior_healthy(lg: League, name: str) -> tuple[bool, str]:
    """Whether generation `name` may search with the policy prior: its prior-health.json passed."""
    f = lg.gen_dir(name) / "prior-health.json"
    if not f.exists():
        return False, f"{name} has no prior-health verdict (league gen0-acceptance <root> {name} --summary)"
    ph = json.loads(f.read_text(encoding="utf-8"))
    if ph.get("passed") is not True:
        return False, (f"{name} prior health "
                       + ("failed: " + "; ".join(ph.get("failed") or []) if ph.get("passed") is False
                          else "not decided: " + "; ".join(ph.get("notes") or [])))
    return True, f"{name} prior health passed ({ph.get('time')})"


_PRIOR_POLICY = re.compile(r"search\.prior=policy\b")


# Budget randomization (2026-11-30 directive "처리량" item 3, playout cap randomization): self-play only. Promotion,
# benchmark, gate and acceptance runs always search on the full budget; the holdout run drops the properties.
_BUDGET_RANDOM = re.compile(r"search\.(fullBudgetP|reducedBudgetFraction)=")


def budget_random_props(props: Sequence[str]) -> List[str]:
    """The properties that turn the budget randomization on (directly, for a side, or inside agentJvmArgs)."""
    return [p for p in props if _BUDGET_RANDOM.search(p)]


def check_full_budget(runs: Sequence[Dict], what: str) -> None:
    """Refuses planned runs (promotion, benchmark, gates, acceptance) that carry budget-randomization properties."""
    for r in runs:
        bad = budget_random_props(r.get("props", []))
        if bad:
            raise SystemExit(f"{what} run {r.get('run')}: budget randomization is for self-play only, refused: "
                             + " ".join(bad))


def check_prior_props(lg: League, name: str, props: Sequence[str]) -> None:
    """Refuses run properties that turn the search's policy prior on (-Dmagicdosa.search.prior=policy, a side's
    -Dmagicdosa.side<X>.magicdosa.search.prior=policy, or inside agentJvmArgs) for generation `name` without a passing
    prior-health verdict."""
    if any(_PRIOR_POLICY.search(p) for p in props):
        ok, why = prior_healthy(lg, name)
        if not ok:
            raise SystemExit(f"-Dmagicdosa.search.prior=policy refused: {why}")


def entropy_shards(lg: League, name: str, plan: Sequence[Dict]) -> List[str]:
    """Shards of generation `name` (its shards-<name> folders) in the prior-health entropy runs of a gen0_runs plan.
    Crashed, unfinished and repro folders never count (finetune.not_training_data)."""
    want = set(lg.config["gen0_acceptance"]["prior_health"].get("entropy_runs", []))
    dirs = [p["dir"] for p in plan if p["accept"] in want and Path(p["dir"]).exists()]
    return [q for q in holdout_paths({"kind": "runs", "runs": dirs}) if f"shards-{name}" in Path(q).parts]


def gen0_acceptance(lg: League, name: str, runs: str | Path, value_fn=holdout_value,
                    policy_fn=None, accept_health: Optional[Dict[str, str]] = None) -> Dict:
    """Decides gen0 acceptance into generations/<name>/gen0-acceptance.json: each run's match score, Wilson interval,
    run health and (not report-only) verdict by its kind; the holdout value metrics against the floors, with the old
    gen0 and gen3-d shown beside them. passed = every decided run PASS on an accepted run, and the value within the
    floors; anything running or unhealthy leaves it undecided (passed None). Also writes the prior-health verdict
    (prior_health_verdict; generations/<name>/prior-health.json), which does not change `passed`. `policy_fn`
    (default policy_outputs) gives the policy for the entropy check, on the generation's shards of the prior-health
    entropy runs (entropy_shards). `accept_health` maps a run key to the reason a person gave for using that run
    although its summaries report problems (as promote --accept-health); the row keeps the reason."""
    cfg = lg.config["gen0_acceptance"]
    accept_health = accept_health or {}
    rows, decided, failed = [], True, []
    plan = gen0_runs(lg, name, runs)
    for p in plan:
        d = Path(p["dir"])
        results, excluded = run_results(lg, d) if d.exists() else ([], {})
        h = run_health(d)
        row = {"accept": p["accept"], "run": p["run"], "kind": p["kind"], "report_only": p["report_only"],
               **cell_score(results), "excluded_matches": {str(k): r for k, r in sorted(excluded.items())},
               "health": h}
        if not p["report_only"]:
            v = sprt.run(results, sprt.Settings.of(p["kind"]))
            row["verdict"] = v.line()
            healthy = h["ok"] or p["accept"] in accept_health
            if not h["ok"] and healthy:
                row["health_accepted"] = accept_health[p["accept"]]
            row["outcome"] = ("held: " + health_line(h)) if not healthy else \
                ("running" if v.result == "running" else v.result)
            if row["outcome"] == "FAIL":
                failed.append(p["accept"])
            elif row["outcome"] != "PASS":
                decided = False
        rows.append(row)
    value = None
    policy = None
    holdout = holdout_shards(lg)
    if holdout:
        from . import shards
        tables = [shards.read_shard(q, holdout_protocols(lg)) for q in holdout]
        value = value_fn(lg.model(name, "pt"), tables)
        (lg.gen_dir(name) / "value.json").write_text(json.dumps(
            {"generation": name, "time": _now(), "holdout_shards": len(holdout), **value}, indent=1), encoding="utf-8")
        write_value_trend(lg)
        floors = cfg["value"]
        value["auc_ok"] = value["auc"] >= floors["auc_min"]
        value["ece_ok"] = value["ece"] <= floors["ece_max"]
        if not value["auc_ok"]:
            failed.append(f"holdout AUC {value['auc']:.3f} < {floors['auc_min']}")
        if not value["ece_ok"]:
            failed.append(f"holdout ECE {value['ece']:.3f} > {floors['ece_max']}")
    else:
        decided = False
    passed = False if failed else (True if decided else None)
    notes = [] if holdout else ["no holdout shards: play `python -m magicdosa.loop holdout <root>` first"]
    ent_paths = entropy_shards(lg, name, plan)
    ph_notes = list(notes)
    if ent_paths:
        from . import shards
        ent_tables = [shards.read_shard(q, holdout_protocols(lg)) for q in ent_paths]
        p_new, mask, dtype, *rest = (policy_fn or policy_outputs)(lg.model(name, "pt"), ent_tables)
        policy = policy_stats(p_new, None, mask, dtype, rest[0] if rest else None)
        ph_notes.append(f"policy entropy on {len(ent_paths)} shards of "
                        + ", ".join(lg.config["gen0_acceptance"]["prior_health"]["entropy_runs"]))
    else:
        ph_notes.append("policy entropy not measured: no shards of "
                        + ", ".join(lg.config["gen0_acceptance"]["prior_health"]["entropy_runs"]) + " yet")
    ph = {"generation": name, "time": _now(), **prior_health_verdict(lg.config, rows, policy, ph_notes)}
    (lg.gen_dir(name) / "prior-health.json").write_text(json.dumps(ph, indent=1, ensure_ascii=False), encoding="utf-8")
    out = {"generation": name, "time": ph["time"], "passed": passed, "failed": failed, "runs": rows, "value": value,
           "value_floors": cfg["value"], "reference": cfg["reference"], "prior_health": ph, "notes": notes}
    (lg.gen_dir(name) / "gen0-acceptance.json").write_text(json.dumps(out, indent=1, ensure_ascii=False),
                                                         encoding="utf-8")
    lg.event("gen0-acceptance", name, passed=passed, failed=failed, prior_health=ph["passed"])
    lg.save()
    return out


def gen0_acceptance_table(a: Dict) -> str:
    """The acceptance result as a short markdown table: runs, then the holdout value next to the references."""
    lines = [f"gen0 acceptance of {a['generation']}: "
             + {True: "PASSED", False: "FAILED", None: "not decided"}[a["passed"]]
             + (f" ({'; '.join(a['failed'])})" if a["failed"] else ""), "",
             "| run | kind | matches | match score (95% Wilson) | outcome |", "| --- | --- | ---: | --- | --- |"]
    for r in a["runs"]:
        lines.append(f"| {r['accept']} | {r['kind']} | {r['matches']} | {100 * r['score']:.1f}% "
                     f"({100 * r['lo']:.1f}-{100 * r['hi']:.1f}%) | "
                     f"{r.get('outcome', 'report only' + ('' if r['health']['ok'] else ', ' + health_line(r['health'])))}"
                     + (f" (health accepted: {health_line(r['health'])}; {r['health_accepted']})"
                        if r.get("health_accepted") else "") + " |")
    f = a["value_floors"]
    lines += ["", f"Holdout value (floors {f['status']}: AUC >= {f['auc_min']}, ECE <= {f['ece_max']})", "",
              "| model | AUC | ECE | BCE | Brier |", "| --- | ---: | ---: | ---: | ---: |"]
    v = a.get("value")
    if v:
        lines.append(f"| {a['generation']} (new holdout) | {v['auc']:.3f} | {v['ece']:.3f} | {v['bce']:.3f} | "
                     f"{v['brier']:.3f} |")
    for k, r in a["reference"].items():
        if isinstance(r, dict):
            lines.append(f"| {k} (gen3 holdout) | {r['auc']:.3f} | {r['ece']:.3f} | {r['bce']:.3f} | {r['brier']:.3f} |")
    ph = a.get("prior_health")
    if ph:
        e = ph["entropy"]
        lines += ["", "Prior health (the search's policy prior may be turned on only after a pass): "
                  + {True: "PASSED", False: "FAILED", None: "not decided"}[ph["passed"]]
                  + (f" ({'; '.join(ph['failed'])})" if ph["failed"] else "")
                  + (f" [{'; '.join(ph['notes'])}]" if ph.get("notes") else ""), "",
                  f"Policy entropy on its search-run decisions (flat if above {e['flat_ratio']} x uniform; types with "
                  f"{e['min_rows']}+ rows checked)", "",
                  "| decision type | rows | entropy | uniform | ratio | checked |",
                  "| --- | ---: | ---: | ---: | ---: | --- |"]
        for d, r in sorted((e["per_type"] or {}).items(), key=lambda kv: int(kv[0])):
            ratio = r["entropy"] / r["uniform"] if r["uniform"] > 0 else float("nan")
            lines.append(f"| {d} | {r['rows']} | {r['entropy']:.3f} | {r['uniform']:.3f} | {ratio:.2f} | "
                         f"{'yes' if d in e['checked_types'] else 'no'} |")
        ro = ph["report_only"]
        if ro.get("matches"):
            lines += ["", f"{ro['run']} (reported only): match score {100 * ro['score']:.1f}% over "
                          f"{ro['matches']} matches"]
    return "\n".join(lines)


def cycle_summary(lg: League, name: str, runs: str | Path) -> List[Dict]:
    """Cycle-check results of a generation into generations/<name>/cycle.json and the trend table cycle-trend.md."""
    rows = []
    for p in plan(lg, name, runs):
        if "cycle" not in p:
            continue
        results, _ = run_results(lg, p["dir"]) if Path(p["dir"]).exists() else ([], {})
        rows.append({"generation": name, **p["cycle"], **cell_score(results), "health": run_health(p["dir"])})
    (lg.gen_dir(name) / "cycle.json").write_text(json.dumps(rows, indent=1), encoding="utf-8")
    lines = ["# Cycle check trend", "",
             "New net (B) against the net 2-3 generations back (A); a match score at or below 50% hints at a cycle.", "",
             "| generation | against | back | matches | match score | 95% Wilson |", "| --- | --- | ---: | ---: | ---: | --- |"]
    for g in lg.state["generations"]:
        f = lg.gen_dir(g) / "cycle.json"
        for r in json.loads(f.read_text(encoding="utf-8")) if f.exists() else []:
            flag = " (at or below 50%)" if r["matches"] and r["score"] <= 0.5 else ""
            lines.append(f"| {r['generation']} | {r['opponent']} | {r['back']} | {r['matches']} | "
                         f"{100 * r['score']:.1f}%{flag} | {100 * r['lo']:.1f}-{100 * r['hi']:.1f}% |")
    (lg.root / "cycle-trend.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    lg.event("cycle", name, runs=len(rows))
    lg.save()
    return rows


# ---------------------------------------------------------------- reading runs

def _status_module(lg: League):
    path = Path(lg.config.get("chain_dir") or REPO / "scripts" / "chain") / "sprt_status.py"
    spec = importlib.util.spec_from_file_location("sprt_status", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def run_results(lg: League, run_dir: str | Path) -> tuple[list, dict]:
    """Match results (A games, B games) of a chunked run in match order, skipping excluded matches, and the excluded."""
    mod = _status_module(lg)
    results, _finished, _missing, excluded = mod.chunk_state(str(run_dir))
    return results, excluded


# Run acceptance (direction A5, 2026-11-29): every summary.txt of a run (chunks c<first>/, retries r<match>.<try>/,
# self-play units) must report 0 unintended fallbacks, 0 refusals and RESULT PASS; otherwise the run's verdict is
# held for a person (promote --accept-health, loop --accept-selfplay), never used silently.
_COUNTS = (("unintended fallbacks", re.compile(r"^unintended fallbacks: (\d+)", re.M)),
           ("constraint refusals", re.compile(r"^refusals of answers that broke a stated constraint[^:]*: (\d+)", re.M)))
_ENGINE_REFUSALS = re.compile(r"^engine refusals asked again[^:]*: \{(.*)\}\s*$", re.M)
_RESULT = re.compile(r"^RESULT (PASS|FAIL)\s*$", re.M)
_SUMMARY_DIR = re.compile(r"(c\d+|r\d+\.\d+|u\d+|n\d+|w\d+)")


def summary_problems(path: str | Path) -> List[str]:
    """Problems of one runner summary.txt: unintended fallbacks, refusals (constraint refusals, and engine refusals
    asked again: the safety net, still an adapter defect), RESULT not PASS or missing."""
    f = Path(path)
    if not f.exists():
        return ["no summary.txt"]
    t = f.read_text(encoding="utf-8", errors="replace")
    out = []
    for label, rx in _COUNTS:
        n = sum(int(v) for v in rx.findall(t))
        if n:
            out.append(f"{label} {n}")
    refusals = 0
    for body in _ENGINE_REFUSALS.findall(t):
        refusals += sum(int(v) for v in re.findall(r"=(\d+)", body))
    if refusals:
        out.append(f"engine refusals {refusals}")
    results = _RESULT.findall(t)
    if not results:
        out.append("no RESULT line")
    elif results[-1] != "PASS":
        out.append("RESULT FAIL")
    return out


def run_health(run_dir: str | Path) -> Dict:
    """Acceptance of a run: the problems of every summary.txt in its chunk, retry and unit folders (crashed and
    unfinished ones moved aside are not part of the run). ok = at least one summary and no problem."""
    d = Path(run_dir)
    problems: Dict[str, List[str]] = {}
    n = 0
    for sub in sorted(d.iterdir()) if d.exists() else []:
        if not (sub.is_dir() and _SUMMARY_DIR.fullmatch(sub.name) and (sub / "summary.txt").exists()):
            continue
        n += 1
        pr = summary_problems(sub / "summary.txt")
        if pr:
            problems[sub.name] = pr
    return {"summaries": n, "problems": problems, "ok": n > 0 and not problems}


def health_line(h: Dict) -> str:
    if h["summaries"] == 0:
        return "no finished summary"
    return "; ".join(f"{k}: {', '.join(v)}" for k, v in sorted(h["problems"].items()))


def cell_score(results: list) -> Dict:
    w = sum(1 for a, b in results if b > a)
    d = sum(1 for a, b in results if a == b)
    n = len(results)
    lo, hi = sprt.wilson(w + 0.5 * d, n)
    return {"matches": n, "score": (w + 0.5 * d) / max(1, n), "lo": lo, "hi": hi,
            "games": sum(a + b for a, b in results), "games_b": sum(b for _, b in results)}


def _num(cell: str) -> Optional[float]:
    m = re.match(r"\s*(-?\d+(?:\.\d+)?)", cell)
    return float(m.group(1)) if m else None


def behaviour_counts(row: Dict[str, str]) -> Dict[str, List]:
    """Numerator, denominator and kind ("share" or "rate") of each behaviour column of a BehaviorMetrics row (P14):
    "x% (k/n)" cells; ⑧ "... of N turns" (k = its share x N); ⑥ per turn, a Poisson rate (k = burned per game x
    games, n = games x mean turns)."""
    out: Dict[str, List] = {}
    for col, cell in row.items():
        m = re.search(r"\((\d+)/(\d+)\)", cell)
        if m:
            out[col] = [int(m.group(1)), int(m.group(2)), "share"]
    left = next((c for c in row if c.startswith("⑧")), None)
    if left:
        m = re.search(r"of (\d+) turns", row[left])
        v = _num(row[left])
        if m and v is not None:
            n = int(m.group(1))
            out[left] = [round(v / 100 * n), n, "share"]
    burned = next((c for c in row if c.startswith("⑥")), None)
    turns = next((c for c in row if c.startswith("⑤ mean turns")), None)
    if burned and turns and "games" in row:
        m = re.search(r"\(([\d.]+)/game", row[burned])
        games, mean = _num(row["games"]), _num(row[turns])
        if m and games and mean:
            out[burned] = [round(float(m.group(1)) * games), round(games * mean), "rate"]
    return out


def behaviour_rows(md: str) -> Dict[str, Dict[str, float]]:
    """BehaviorMetrics table rows keyed "<matchup>|<mode>": column -> leading number of the cell, plus "_counts"
    (behaviour_counts: numerator and denominator per column, for P14's significance test)."""
    lines = [l for l in md.splitlines() if l.startswith("|")]
    if len(lines) < 3:
        return {}
    head = [c.strip() for c in lines[0].strip("|").split("|")]
    out = {}
    for l in lines[2:]:
        cells = [c.strip() for c in l.strip("|").split("|")]
        if len(cells) != len(head):
            continue
        row = dict(zip(head, cells))
        out[f"{row.get('matchup')}|{row.get('mode')}"] = {
            **{k: v for k, v in ((k, _num(c)) for k, c in row.items() if k not in ("matchup", "mode")) if v is not None},
            "_counts": behaviour_counts(row)}
    return out


def _cell_stats(lg: League, p: Dict, metrics: str | Path, mode: str) -> Dict:
    results, excluded = run_results(lg, p["dir"]) if Path(p["dir"]).exists() else ([], {})
    c = cell_score(results)
    c["excluded"] = len(excluded)
    c["excluded_matches"] = {str(k): v for k, v in sorted(excluded.items())}
    c["health"] = run_health(p["dir"])
    md = Path(metrics) / f"{p['run']}.md"
    rows = behaviour_rows(md.read_text(encoding="utf-8")) if md.exists() else {}
    c["behaviour"] = rows.get(f"all|{MODE_ROW[mode]}")
    c["games_planned"] = p.get("games")
    c["matches_planned"] = p.get("matches")
    c["finished"] = sprt.run(results, sprt.Settings.of(p["kind"])).result != "running"
    return c


def bench_summary(lg: League, name: str, runs: str | Path, metrics: str | Path) -> Dict:
    out = {"generation": name, "champion_at_summary": lg.state["champion"], "cells": {}}
    ps = plan(lg, name, runs)
    for p in ps:
        if "cell" not in p:
            continue
        c = _cell_stats(lg, p, metrics, p["cell"].split("/")[1])
        c["length"] = p.get("length", "full")
        out["cells"][p["cell"]] = c
    for p in ps:
        if "recheck_of" in p:
            out["cells"][p["recheck_of"]]["recheck"] = _cell_stats(lg, p, metrics, p["recheck_of"].split("/")[1])
    (lg.gen_dir(name) / "benchmark.json").write_text(json.dumps(out, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.event("benchmark", name, cells=len(out["cells"]))
    lg.save()
    return out


# ---------------------------------------------------------------- alarms

def entropy(p: np.ndarray, mask: np.ndarray) -> np.ndarray:
    q = np.where(mask & (p > 0), p, 1.0)
    return -(np.where(mask & (p > 0), p * np.log(q), 0.0)).sum(-1)


def kl(p: np.ndarray, q: np.ndarray, mask: np.ndarray, eps: float = 1e-9) -> np.ndarray:
    """KL(p || q) per row over the masked candidates."""
    pp = np.where(mask, p, 0.0)
    qq = np.where(mask, np.maximum(q, eps), 1.0)
    return np.where(mask & (pp > 0), pp * np.log(np.where(pp > 0, pp, 1.0) / qq), 0.0).sum(-1)


def policy_stats(new: np.ndarray, ref: Optional[np.ndarray], mask: np.ndarray, dtype: np.ndarray,
                 trained: Optional[np.ndarray] = None) -> Dict:
    """Per decision type over rows with 2+ candidates: mean policy entropy of new and reference, mean KL(ref || new).
    Only decision types the play policy learns count (not shards.NOT_PLAY_POLICY: mulligan, bottom cards, play/draw
    and sideboard get no policy loss, so their output is whatever the shared head gives), and, when `trained` is
    given, only the rows the policy trains on (policy_trained_rows)."""
    from . import shards
    multi = (mask.sum(-1) >= 2) & ~np.isin(dtype, shards.NOT_PLAY_POLICY)
    if trained is not None:
        multi &= np.asarray(trained, bool)
    out = {}
    for d in np.unique(dtype[multi]):
        s = multi & (dtype == d)
        r = {"rows": int(s.sum()), "entropy": float(entropy(new[s], mask[s]).mean()),
             "uniform": float(np.log(mask[s].sum(-1)).mean())}
        if ref is not None:
            r["entropy_ref"] = float(entropy(ref[s], mask[s]).mean())
            r["kl_ref_new"] = float(kl(ref[s], new[s], mask[s]).mean())
        out[str(int(d))] = r
    return out


def policy_trained_rows(table) -> np.ndarray:
    """Holdout rows of the population the policy trains on: decided by the model with a completed search, of a
    decision type the play policy learns (shards.policy_target_rows plus search_status completed)."""
    from . import shards
    return shards.policy_target_rows(table) & (table.column("search_status").to_numpy() == shards.STATUS_COMPLETED)


def policy_targets(lg: "League", tables) -> tuple:
    """The completed-Q training targets of the holdout rows (finetune.batch with the league's generation config, so
    the same q_floor and target settings as training), in policy_outputs' row order: target, has_target. Rows
    without a target (search not completed, no N/Q per candidate, not a play-policy row) have has_target False."""
    from . import finetune
    target = finetune.completed_q_target(q_floor=finetune.league_defaults(lg.root / "league.json").get("q_floor"))
    pts, has = [], []
    for t in tables:
        for j in range(0, t.num_rows, 512):
            b = finetune.batch(t, np.arange(j, min(j + 512, t.num_rows)), target=target)
            pts.append(b["targets"]["policy_target"])
            has.append(b["targets"]["policy_mask"])
    if not pts:
        return np.zeros((0, 1)), np.zeros(0, bool)
    width = max(p.shape[1] for p in pts)
    return np.concatenate([np.pad(p, ((0, 0), (0, width - p.shape[1]))) for p in pts]), np.concatenate(has)


def policy_outputs(checkpoint: str | Path, tables) -> tuple:
    """Softmax policy of a checkpoint over the holdout rows (the PyTorch twin of the ONNX model): prob, mask, dtype,
    and per row whether the policy trains on it (policy_trained_rows)."""
    import torch
    from . import finetune
    from .diag import _batches
    from .model import to_tensors
    net, _ = finetune.load_net(checkpoint)
    net.eval()
    probs, masks, dtypes, trained = [], [], [], []
    width = max((int(t.column("cand_kind").combine_chunks().value_lengths().to_numpy().max()) for t in tables
                 if t.num_rows), default=1)
    with torch.no_grad():
        for _t, _rows, x in _batches(tables):
            logits, _, _ = net(to_tensors(x))
            p = torch.softmax(logits, -1).numpy()
            pad = width - p.shape[1]
            m = x["cand_mask"]
            if pad > 0:
                p = np.pad(p, ((0, 0), (0, pad)))
                m = np.pad(m, ((0, 0), (0, pad)))
            probs.append(p[:, :width])
            masks.append(m[:, :width].astype(bool))
            dtypes.append(np.asarray(x["decision_type"]))
            trained.append(policy_trained_rows(_t)[_rows])
    return np.concatenate(probs), np.concatenate(masks), np.concatenate(dtypes), np.concatenate(trained)


def score_drop_significant(new: Dict, old: Dict, z: float = 1.96) -> bool:
    """True if the 95% interval of old - new match score (Wald, independent proportions) lies wholly above zero."""
    se = math.sqrt(new["score"] * (1 - new["score"]) / max(1, new["matches"])
                   + old["score"] * (1 - old["score"]) / max(1, old["matches"]))
    return old["score"] - new["score"] - z * se > 0


def effective_cell(c: Dict) -> Dict:
    """The numbers that stand for a benchmark cell: its finished full-length recheck, else the cell itself."""
    r = c.get("recheck")
    return r if r and r.get("finished") else c


def behaviour_worse_significant(new: List, old: List, either: bool = False, z: float = 1.96) -> bool:
    """P14: the 95% interval of new rate - old rate lies wholly above 0 (either: wholly on one side). Shares: Wald for
    two independent proportions; per-turn rates: Poisson."""
    (k1, n1, kind), (k2, n2, _) = new, old
    r1, r2 = k1 / n1, k2 / n2
    if kind == "rate":
        se = math.sqrt(k1 / n1 ** 2 + k2 / n2 ** 2)
    else:
        se = math.sqrt(r1 * (1 - r1) / n1 + r2 * (1 - r2) / n2)
    d = r1 - r2
    return (abs(d) if either else d) - z * se > 0


def cell_alarms(a: Dict, cell: str, c: Dict, o: Dict, insufficient: Optional[List[str]] = None) -> List[str]:
    """Win-rate and behaviour alarms of one benchmark cell against the champion's same cell. A behaviour alarm needs
    its magnitude rule AND a significant difference (P14); with a denominator under behaviour_min_denominator in
    either cell it is not judged and goes to `insufficient` ("표본 부족")."""
    out = []
    if (min(c["matches"], o["matches"]) >= a["matchup_min_matches"]
            and 100 * (o["score"] - c["score"]) >= a["matchup_drop_points"] and score_drop_significant(c, o)):
        out.append(f"benchmark {cell}: match score {100 * c['score']:.1f}% vs champion {100 * o['score']:.1f}% "
                   f"(down {a['matchup_drop_points']:g}+ points, 95% interval of the drop above zero)")
    nb, ob = c.get("behaviour") or {}, o.get("behaviour") or {}
    nc, oc = nb.get("_counts") or {}, ob.get("_counts") or {}
    floor = a.get("behaviour_min_denominator", 100)

    def judged(col: str, line: str, either: bool = False) -> None:
        if col not in nc or col not in oc or min(nc[col][1], oc[col][1]) < floor:
            if insufficient is not None:
                n = f"n {nc[col][1] if col in nc else '?'} / {oc[col][1] if col in oc else '?'}"
                insufficient.append(f"behaviour {cell} {col}: 표본 부족 (insufficient sample: {n}, under {floor}); "
                                    f"not judged ({line})")
            return
        if behaviour_worse_significant(nc[col], oc[col], either):
            out.append(f"{line}, 95% interval of the difference above 0")

    for col, lim in a["behaviour_worse"].items():
        if col in nb and col in ob and nb[col] - ob[col] >= lim:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (worse by {lim:g}+ points)")
    for col, lim in a["behaviour_either"].items():
        if col in nb and col in ob and abs(nb[col] - ob[col]) >= lim:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (changed by {lim:g}+ points)",
                   either=True)
    for col, r in a.get("behaviour_worse_ratio", {}).items():
        if col in nb and col in ob and nb[col] > ob[col] and nb[col] >= ob[col] * (1 + r) - 1e-9:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (worse by {100 * r:g}%+)")
    return out


def imitation_champion(lg: League) -> bool:
    """True while the champion is an imitation model (user decision N6): its training data had no self-play shards
    of this league. Read from league state: register records `selfplay_trained` (any of its training runs is a
    recorded self-play run); a generation without it (the bootstrap gen0, registered before) counts as imitation.
    Not from the name."""
    champ = lg.state["champion"]
    if champ is None:
        return False
    return not lg.state["generations"].get(champ, {}).get("selfplay_trained", False)


def check_alarms(cfg: Dict, policy: Optional[Dict], bench: Optional[Dict], champ_bench: Optional[Dict],
                 rechecks: Optional[List[Dict]] = None, kl_report_only: Optional[List[str]] = None,
                 insufficient: Optional[List[str]] = None) -> List[str]:
    """Triggered alarms. A light benchmark cell (length "light") without a finished recheck does not trigger its
    win-rate and behaviour alarms: they go to `rechecks` ({"cell", "alarms"}) and wait for the full-length recheck,
    whose numbers then stand for the cell (effective_cell). Run-health alarms never wait."""
    a = cfg["alarms"]
    out = []
    kls = []
    for d, r in (policy or {}).items():
        if r["rows"] < a["min_rows"]:
            continue
        if r["entropy"] > a["entropy_flat_ratio"] * r["uniform"]:
            out.append(f"policy entropy, decision type {d}: {r['entropy']:.3f} > {a['entropy_flat_ratio']} x uniform "
                       f"{r['uniform']:.3f} (flattened, {r['rows']} rows)")
        if "entropy_target" in r:   # target reference (D5, C5): one alarm per side, never both
            t = r["entropy_target"]
            under, over = a.get("entropy_under_target_ratio", 0.5), a.get("entropy_over_target_ratio", 1.5)
            if t > 0 and r["entropy"] < under * t:
                out.append(f"policy entropy, decision type {d}: {r['entropy']:.3f} < {under:g} x target {t:.3f} "
                           f"(sharper than its training targets, {r['rows']} rows)")
            elif t > 0 and r["entropy"] > over * t:
                out.append(f"policy entropy, decision type {d}: {r['entropy']:.3f} > {over:g} x target {t:.3f} "
                           f"(flatter than its training targets, {r['rows']} rows)")
        elif r.get("entropy_ref", 0) > 0 and abs(r["entropy"] / r["entropy_ref"] - 1) > a["entropy_change_ratio"]:
            out.append(f"policy entropy, decision type {d}: {r['entropy']:.3f} vs reference {r['entropy_ref']:.3f} "
                       f"(change over {100 * a['entropy_change_ratio']:.0f}%, {r['rows']} rows)")
        kl = r.get("kl_champion_new", r.get("kl_ref_new"))   # KL(current champion || new) (C1)
        if kl is not None:
            kls.append(kl)
    if kls and sum(kls) / len(kls) > a["kl_max"]:
        line = f"policy KL vs the champion: mean over {len(kls)} decision types {sum(kls) / len(kls):.3f} > {a['kl_max']}"
        if kl_report_only is not None:   # N6 (12-04): an imitation champion: moving away from it is the goal
            kl_report_only.append("KL vs imitation champion: report only (" + line + ")")
        else:
            out.append(line)
    for cell, c in (bench or {}).get("cells", {}).items():
        for what, h in (("", c.get("health")), (" recheck", (c.get("recheck") or {}).get("health"))):
            if h is not None and not h["ok"]:
                out.append(f"run health, benchmark {cell}{what}: {health_line(h)}")
    if bench and champ_bench:
        for cell, c in bench["cells"].items():
            o = champ_bench["cells"].get(cell)
            if not o:
                continue
            eff = effective_cell(c)
            found = cell_alarms(a, cell, eff, effective_cell(o), insufficient)
            if found and eff is c and c.get("length") == "light":
                if rechecks is not None:
                    rechecks.append({"cell": cell, "alarms": found})
                continue
            out += [f + (" (full-length recheck)" if eff is not c else "") for f in found]
    return out


def alarms(lg: League, name: str, use_policy: bool = True, policy_fn=policy_outputs,
           target_fn=policy_targets) -> Dict:
    # C1 (12-03): the reference model is the current champion, whatever the generation trained from
    champion = lg.state["champion"]
    by_target = lg.config["alarms"].get("policy_reference", "champion") == "target"
    ref = "completed-q targets" if by_target else champion
    notes = []
    policy = None
    holdout = lg.root / "holdout.txt"
    if not use_policy:
        notes.append("policy entropy/KL skipped (--no-policy)")
    elif not holdout.exists() or not holdout.read_text(encoding="utf-8").split():
        notes.append("policy entropy/KL skipped: no holdout shards (holdout.txt missing or empty)")
    else:
        from . import shards
        tables = [shards.read_shard(p, holdout_protocols(lg)) for p in holdout.read_text(encoding="utf-8").split()]
        p_new, mask, dtype, *rest = policy_fn(lg.model(name, "pt"), tables)
        trained = rest[0] if rest else None
        p_par = None
        if champion and champion != name:
            p_par, *_ = policy_fn(lg.model(champion, "pt"), tables)
        if by_target:
            p_tgt, has = target_fn(lg, tables)
            rows = has if trained is None else np.asarray(trained, bool) & has
            w = min([p_new.shape[1], p_tgt.shape[1]] + ([p_par.shape[1]] if p_par is not None else []))
            p_new, p_tgt, mask = p_new[:, :w], p_tgt[:, :w], mask[:, :w]
            policy = policy_stats(p_new, p_tgt, mask, dtype, rows)
            for r in policy.values():
                r["entropy_target"] = r["entropy_ref"]
                r["kl_target_new"] = r.pop("kl_ref_new")   # reported: the fit to the targets
            if p_par is not None:  # KL(champion || new): the KL alarm (C1); the champion's entropy is reported
                par = policy_stats(p_new, p_par[:, :w], mask, dtype, rows)
                for d, r in policy.items():
                    r["entropy_champion"] = par[d]["entropy_ref"]
                    r["kl_champion_new"] = par[d]["kl_ref_new"]
            if not policy:
                notes.append("no holdout rows with a completed-Q target: policy alarms not checked")
        else:
            if p_par is not None:
                w = min(p_new.shape[1], p_par.shape[1])
                p_new, p_par, mask = p_new[:, :w], p_par[:, :w], mask[:, :w]
            else:
                notes.append("no reference generation: entropy reported, KL and entropy ratio not checked")
            policy = policy_stats(p_new, p_par, mask, dtype, trained)
    bf = lg.gen_dir(name) / "benchmark.json"
    bench = json.loads(bf.read_text(encoding="utf-8")) if bf.exists() else None
    champ = lg.state["champion"]
    cf = lg.gen_dir(champ) / "benchmark.json" if champ and champ != name else None
    champ_bench = json.loads(cf.read_text(encoding="utf-8")) if cf and cf.exists() else None
    if bench is None:
        notes.append("no benchmark.json: win-rate and behaviour alarms not checked")
    elif champ_bench is None:
        notes.append("champion has no benchmark.json: win-rate and behaviour alarms not checked")
    rechecks: List[Dict] = []
    # N6 (user decision 12-04): while the champion is an imitation model the KL-to-champion alarm is report-only
    # ("긍정적인 경보": moving away from the Forge AI imitation is the goal); from the first self-play-trained
    # champion on it holds the promotion (C1)
    report_only: Optional[List[str]] = [] if imitation_champion(lg) else None
    insufficient: List[str] = []
    triggered = check_alarms(lg.config, policy, bench, champ_bench, rechecks, report_only, insufficient)
    if report_only is not None:
        notes.append("KL vs imitation champion: report only (N6, 12-04)")
    if rechecks:
        notes.append("light benchmark cells with alarms wait for a full-length recheck (league-at.sh recheck, then "
                     "bench-summary and alarms again): " + ", ".join(r["cell"] for r in rechecks))
    out = {"generation": name, "time": _now(), "reference": ref, "kl_reference": champion,
           "parent": lg.gen(name).get("parent"), "train_start": (lg.gen(name).get("train_start") or {}).get("generation"),
           "champion": champ,
           "triggered": triggered, "report_only": report_only or [], "insufficient_sample": insufficient,
           "rechecks": rechecks, "notes": notes,
           "policy": policy}
    (lg.gen_dir(name) / "alarms.json").write_text(json.dumps(out, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.event("alarms", name, triggered=len(out["triggered"]), rechecks=len(rechecks))
    lg.save()
    return out


# ---------------------------------------------------------------- promote / rollback

ALARM_WAIVERS = "alarm-waivers.json"


def alarm_name(text: str) -> str:
    """The name of a triggered alarm (P18: waivers are per named alarm), from its text:
    policy-flat:<type>, policy-sharp:<type>, policy-flat-vs-target:<type>, policy-entropy-change:<type>, policy-kl,
    health:<cell>, bench-score:<cell>, behaviour:<cell>:<column>; other:<text> for anything else."""
    m = re.match(r"policy entropy, decision type (\w+): .*\((flattened|sharper than|flatter than|change over)", text)
    if m:
        kind = {"flattened": "policy-flat", "sharper than": "policy-sharp", "flatter than": "policy-flat-vs-target",
                "change over": "policy-entropy-change"}[m.group(2)]
        return f"{kind}:{m.group(1)}"
    if text.startswith("policy KL vs the champion"):
        return "policy-kl"
    m = re.match(r"run health, benchmark (\S+)", text)
    if m:
        return f"health:{m.group(1)}"
    m = re.match(r"benchmark (\S+): match score", text)
    if m:
        return f"bench-score:{m.group(1)}"
    m = re.match(r"behaviour (\S+) (.+?): ", text)
    if m:
        return f"behaviour:{m.group(1)}:{m.group(2)}"
    return "other:" + text


def _gen_number(name: str) -> Optional[int]:
    m = re.fullmatch(r"gen(\d+)", name)
    return int(m.group(1)) if m else None


def alarm_waivers(lg: League) -> List[Dict]:
    """The user's alarm waivers (P18, user decision 12-03 "경보 면제"): <root>/alarm-waivers.json, written by the user
    ahead of time, a list of {"alarm": <name or fnmatch pattern of alarm_name>, "reason": ..., "from": "genA",
    "to": "genB"} (generation range, both ends included; "to" may be left out for no end). Entries without an alarm,
    a reason or a from-generation are refused: a waiver must say what it waives, why and from when."""
    f = lg.root / ALARM_WAIVERS
    if not f.exists():
        return []
    out = json.loads(f.read_text(encoding="utf-8"))
    for w in out:
        if not (w.get("alarm") and str(w.get("reason", "")).strip() and _gen_number(str(w.get("from", ""))) is not None):
            raise SystemExit(f"{f}: a waiver needs alarm, reason and from (genN): {w}")
        if w.get("to") is not None and _gen_number(str(w["to"])) is None:
            raise SystemExit(f"{f}: waiver 'to' must be genN: {w}")
    return out


def waiver_for(waivers: List[Dict], alarm: str, gen: str) -> Optional[Dict]:
    """The first waiver that covers this named alarm for this generation."""
    import fnmatch
    n = _gen_number(gen)
    for w in waivers:
        lo, hi = _gen_number(w["from"]), _gen_number(w["to"]) if w.get("to") else None
        if n is None or n < lo or (hi is not None and n > hi):
            continue
        if fnmatch.fnmatchcase(alarm, w["alarm"]):
            return w
    return None


def promote(lg: League, name: str, results: list, excluded: Optional[Dict] = None, health: Optional[Dict] = None,
            accept_health: Optional[str] = None) -> Dict:
    """SPRT verdict + alarms + run health (direction A5) -> promoted, rejected or held. `excluded` (matches given up
    on) and `health` (run_health of the promotion run) are recorded in promotion.json; an unhealthy run holds the
    verdict, whichever way it went, unless `accept_health` gives a reason. A triggered alarm holds unless the user's
    waiver file covers that named alarm for this generation (P18); the waivers applied go into promotion.json.
    There is no waive-all: a missing alarms.json and pending benchmark rechecks are never waived."""
    g = lg.gen(name)
    if g["status"] not in ("candidate", "held"):
        raise SystemExit(f"{name} is {g['status']}, not a candidate")
    champ = lg.state["champion"]
    s, _ = lg.promotion_settings()
    v = sprt.run(results, s)
    decision = {"generation": name, "champion": champ, "time": _now(), "verdict": v.line(), "matches": v.matches,
                "score": v.score(), "decided_by": v.reason, "settings": {"p0": s.p0, "p1": s.p1, "alpha": s.alpha,
                "beta": s.beta, "cap_games": s.cap_games, "cap_score": s.cap_score},
                "excluded_matches": {str(k): r for k, r in sorted((excluded or {}).items())}, "health": health}
    if v.result == "running":
        decision["outcome"] = "not decided"
        decision["reason"] = f"{v.matches} matches, run not finished (cap {s.cap_text()})"
        return _record(lg, name, decision)
    why = (f"SPRT accepted {'H1' if v.result == 'PASS' else 'H0'} (LLR {v.llr:.2f}) after {v.matches} matches"
           if v.reason == "sprt" else
           f"cap decision at {v.games} games: match score {100 * v.score():.1f}% "
           f"{'>=' if v.result == 'PASS' else '<'} {100 * s.cap_score:.0f}%")
    if health is not None and not health["ok"]:
        if not accept_health:
            g["status"] = "held"
            decision.update(outcome="held", reason=why + "; promotion run not accepted: " + health_line(health))
            return _record(lg, name, decision, event="held")
        decision["health_accepted"] = accept_health
    if v.result == "FAIL":
        g["status"] = "rejected"
        decision["outcome"] = "rejected"
        decision["reason"] = why + "; its data stays in the buffer"
        return _record(lg, name, decision, event="rejected")
    af = lg.gen_dir(name) / "alarms.json"
    al = json.loads(af.read_text(encoding="utf-8")) if af.exists() else None
    if al is None and lg.config["alarms"]["require_alarms"]:
        g["status"] = "held"
        decision.update(outcome="held", reason=why + "; no alarms.json: run `league alarms` first")
        return _record(lg, name, decision, event="held")
    if al and al.get("rechecks"):
        decision.update(outcome="not decided", reason=why + "; benchmark rechecks pending (light cells with alarms): "
                        + ", ".join(r["cell"] for r in al["rechecks"]))
        return _record(lg, name, decision)
    waivers = alarm_waivers(lg)
    left, waived = [], []
    for t in (al or {}).get("triggered", []):
        n = alarm_name(t)
        w = waiver_for(waivers, n, name)
        if w:
            waived.append({"alarm": n, "text": t, "reason": w["reason"], "waiver": w})
        else:
            left.append(t)
    if waived:
        decision["alarms_waived"] = waived
    if left:
        g["status"] = "held"
        decision.update(outcome="held", reason=why + "; alarms triggered: " + "; ".join(
            f"[{alarm_name(t)}] {t}" for t in left))
        return _record(lg, name, decision, event="held")
    if champ:
        lg.gen(champ)["status"] = "retired"
    g["status"] = "champion"
    lg.state["champion"] = name
    decision["outcome"] = "promoted"
    decision["reason"] = why
    return _record(lg, name, decision, event="promoted", previous=champ)


def _train_start_record(lg: League, gen: Optional[str]) -> Optional[Dict]:
    """{"generation", "model"} of a training start (the model file as it was when training began)."""
    if not gen:
        return None
    return {"generation": gen, "model": str(lg.model(gen, "pt"))}


def _record(lg: League, name: str, decision: Dict, event: Optional[str] = None, **detail) -> Dict:
    # the model the candidate trained from (12-03 item 4: carry-on training from a rejected candidate)
    decision.setdefault("train_start", lg.state["generations"].get(name, {}).get("train_start"))
    (lg.gen_dir(name) / "promotion.json").write_text(json.dumps(decision, indent=1, ensure_ascii=False), encoding="utf-8")
    if event:
        lg.event(event, name, reason=decision["reason"], **detail)
    lg.save()
    return decision


def rollback(lg: League, to: Optional[str], reason: str) -> str:
    cur = lg.state["champion"]
    if to is None:
        # walk back through the champions in the order they took the title, skipping the current one and any that
        # was rolled back (a second rollback in a row must not go forward to the one just rolled back, S5)
        earlier = [n for n in reversed(lg.champion_chain())
                   if n != cur and lg.state["generations"].get(n, {}).get("status") != "rolled back"]
        if not earlier:
            raise SystemExit("no earlier champion to roll back to")
        to = earlier[0]
    lg.gen(to)
    if to == cur:
        raise SystemExit(f"{to} is already the champion")
    if cur:
        lg.gen(cur)["status"] = "rolled back"
    lg.gen(to)["status"] = "champion"
    lg.state["champion"] = to
    lg.event("rollback", to, previous=cur, reason=reason)
    lg.save()
    return to


# ---------------------------------------------------------------- CLI

def main(argv: Optional[Sequence[str]] = None) -> None:
    ap = argparse.ArgumentParser(prog="magicdosa.league")
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("init"); s.add_argument("root"); s.add_argument("--holdout-from")
    s.add_argument("--holdout-shards", type=int)
    s = sub.add_parser("holdout-add"); s.add_argument("root"); s.add_argument("runs", nargs="+")
    s.add_argument("--seed-range", required=True); s.add_argument("--reason", required=True)
    s = sub.add_parser("add-selfplay"); s.add_argument("root"); s.add_argument("generation")
    s.add_argument("runs", nargs="+")
    s = sub.add_parser("buffer"); s.add_argument("root")
    s = sub.add_parser("register"); s.add_argument("root"); s.add_argument("name")
    for k in ("--checkpoint", "--onnx", "--build"):
        s.add_argument(k, required=True)
    s.add_argument("--data", default=""); s.add_argument("--seeds", default=""); s.add_argument("--split")
    s.add_argument("--bootstrap", action="store_true")
    s.add_argument("--train-log", help="finetune log.jsonl (training time for league_report)")
    s.add_argument("--train-start", help="the generation whose model the training started from (train_start)")
    s = sub.add_parser("search-health-rebaseline", help="C6: the next self-play measurement becomes the baseline")
    s.add_argument("root"); s.add_argument("--reason", required=True)
    s = sub.add_parser("shadow-cause", help="12-04: record the cause of shadow stops whose error line contains --match")
    s.add_argument("root"); s.add_argument("--match", required=True); s.add_argument("--cause", required=True)
    for c in ("plan", "bench-summary", "promote", "gate-plan", "gate-summary", "cycle-summary"):
        s = sub.add_parser(c); s.add_argument("root"); s.add_argument("name")
        s.add_argument("--runs", default="E:/magicdosa-runs/league-runs")
        if c == "bench-summary":
            s.add_argument("--metrics", default="E:/magicdosa-runs/metrics")
        if c == "promote":
            s.add_argument("--accept-alarms", help="removed (P18): waive alarms one by one in <root>/alarm-waivers.json")
            s.add_argument("--accept-health", help="reason to use a promotion run whose summaries report problems")
    s = sub.add_parser("gen0-acceptance"); s.add_argument("root"); s.add_argument("name")
    s.add_argument("--runs", default="E:/magicdosa-runs/league-runs")
    s.add_argument("--summary", action="store_true", help="decide from the finished runs and the holdout")
    s.add_argument("--accept-health", action="append", default=[], metavar="RUN=REASON",
                   help="use run RUN although its summaries report problems, for REASON (repeatable)")
    s.add_argument("--threads", type=int, default=4)
    s = sub.add_parser("alarms"); s.add_argument("root"); s.add_argument("name")
    s.add_argument("--no-policy", action="store_true"); s.add_argument("--threads", type=int, default=4)
    s = sub.add_parser("value-trend", help="holdout value accuracy per own-turn bucket -> value.json, value-trend.md")
    s.add_argument("root"); s.add_argument("name"); s.add_argument("--threads", type=int, default=4)
    s = sub.add_parser("rollback"); s.add_argument("root"); s.add_argument("--to"); s.add_argument("--reason", required=True)
    s = sub.add_parser("status"); s.add_argument("root")
    a = ap.parse_args(argv)
    if a.cmd == "init":
        init(a.root, a.holdout_from, a.holdout_shards)
        print(f"league at {a.root}")
        return
    lg = League(a.root)
    if a.cmd == "holdout-add":
        print(f"{holdout_add(lg, a.runs, a.seed_range, a.reason)} shards added to the holdout")
    elif a.cmd == "add-selfplay":
        add_selfplay(lg, a.generation, a.runs)
    elif a.cmd == "buffer":
        print(" ".join(buffer_runs(lg)))
    elif a.cmd == "register":
        meta = register(lg, a.name, a.checkpoint, a.onnx, a.build, a.data, a.seeds, a.split, a.bootstrap, a.train_log,
                        a.train_start)
        print(json.dumps(meta, ensure_ascii=False))
    elif a.cmd == "gate-plan":
        for p in gate_plan(lg, a.name, a.runs):
            need = f"\tREQUIRES {','.join(p['requires'])}" if p["requires"] else ""
            print("\t".join([p["dir"], str(p["seed"]), p["kind"], p["prefix"], p["label"], p["notes"],
                             " ".join(p["props"])]) + need)
    elif a.cmd == "gen0-acceptance":
        if a.summary:
            from .pretrain import _setup_threads
            _setup_threads(a.threads)
            accepted = dict(x.split("=", 1) for x in a.accept_health)
            print(gen0_acceptance_table(gen0_acceptance(lg, a.name, a.runs, accept_health=accepted)))
        else:  # one run per line, tab-separated as `plan`: dir, seed base, kind, prefix, label, notes, props
            for p in gen0_runs(lg, a.name, a.runs):
                print("\t".join([p["dir"], str(p["seed"]), p["kind"], p["prefix"], p["label"], p["notes"],
                                 " ".join(p["props"])]))
    elif a.cmd == "gate-summary":
        print(json.dumps(gate_summary(lg, a.name, a.runs), indent=1, ensure_ascii=False))
    elif a.cmd == "cycle-summary":
        print(json.dumps(cycle_summary(lg, a.name, a.runs), indent=1))
    elif a.cmd == "plan":
        # one run per line, tab-separated: dir, seed base, kind, prefix, label, notes, props (space-separated)
        for p in plan(lg, a.name, a.runs):
            print("\t".join([p["dir"], str(p["seed"]), p["kind"], p["prefix"], p["label"], p["notes"], " ".join(p["props"])]))
    elif a.cmd == "bench-summary":
        print(json.dumps(bench_summary(lg, a.name, a.runs, a.metrics), indent=1, ensure_ascii=False))
    elif a.cmd == "alarms":
        holdout = lg.root / "holdout.txt"
        if not a.no_policy and holdout.exists() and holdout.read_text(encoding="utf-8").split():
            from .pretrain import _setup_threads
            _setup_threads(a.threads)
        out = alarms(lg, a.name, not a.no_policy)
        print(json.dumps({k: out[k] for k in ("triggered", "notes")}, indent=1, ensure_ascii=False))
    elif a.cmd == "value-trend":
        from .pretrain import _setup_threads
        _setup_threads(a.threads)
        v = value_trend(lg, a.name)
        print("value-trend: no holdout" if v is None else json.dumps({k: v[k] for k in ("rows", "auc", "ece")}))
    elif a.cmd == "promote":
        p = [x for x in plan(lg, a.name, a.runs) if "cell" not in x and "cycle" not in x and "recheck_of" not in x]
        if not p:
            raise SystemExit("no champion to play against (register with --bootstrap)")
        if a.accept_alarms is not None:
            raise SystemExit("--accept-alarms was removed (P18, user decision 12-03): only the user waives, one named "
                             f"alarm at a time, in {lg.root / ALARM_WAIVERS} (alarm, reason, from/to generation)")
        results, excluded = run_results(lg, p[0]["dir"])
        d = promote(lg, a.name, results, excluded=excluded, health=run_health(p[0]["dir"]),
                    accept_health=a.accept_health)
        print(f"{d['outcome']}: {d['reason']}\n{d['verdict']}")
    elif a.cmd == "rollback":
        print(f"champion is now {rollback(lg, a.to, a.reason)}")
    elif a.cmd == "shadow-cause":
        e = add_shadow_cause(lg, a.match, a.cause)
        print(f"shadow stops matching {e['match']!r}: known ({e['cause']})")
    elif a.cmd == "search-health-rebaseline":
        old = rebaseline_search_health(lg, a.reason)
        print(f"search-health baseline {'of ' + old['generation'] + ' ' if old else ''}retired; the next self-play "
              "measurement becomes the baseline")
    else:
        st = lg.state
        print(f"champion {st['champion']}")
        for n, g in st["generations"].items():
            print(f"  {n}: {g['status']} (parent {g.get('parent')})")
        for e in st["events"][-10:]:
            print(f"  {e['time']} {e['event']} {e['name'] or ''} {e.get('reason', '')}")


if __name__ == "__main__":
    main()
