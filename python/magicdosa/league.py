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
import os
import re
import shutil
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np

from . import sprt

REPO = Path(__file__).resolve().parents[2]

DEFAULT_CONFIG: Dict = {
    # HeadToHead's shared match queue takes the matches of the longest expected matchups first (-Dmagicdosa.h2hCosts, lines
    # "<deck0> <deck1> <minutes per match>", python tools h2h_costs.py of the league's tools folder measures them from
    # finished runs). Set to the file's path to pass it to the mixed self-play units, promotion runs and benchmark cells
    # (builds without the queue ignore the property); None: the queue takes matches in match-number order.
    "h2h_costs": None,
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
        # (a flattened policy)
        "entropy_flat_ratio": 0.95,
        # fit to the generation's own training target (user decision 2026-12-08, metrics/diag-1208b section 1): on the
        # holdout rows the policy trains on, the completed-Q target per row; excess = CE(target, policy) - H(target),
        # excess share = excess / (log n - H(target)) (0: the policy is the target, 1: as far as the uniform policy).
        # Alarm if a decision type's excess share is above excess_share_max, or if its excess rose over the parent's
        # by more than excess_change_ratio x the parent's excess and excess_change_min nats; the parent comparison
        # only when both trained on the same kind of policy target (not imitation -> completed-Q)
        "excess_share_max": 0.9,
        "excess_change_ratio": 0.5,
        "excess_change_min": 0.05,
        # KL(reference || new) on the holdout, the unweighted mean over decision types (nats)
        "kl_max": 0.5,
        "min_rows": 50,  # decision types with fewer holdout rows are reported, not alarmed nor averaged
        # BehaviorMetrics columns, percentage points against the champion's same cell: these only when worse (up)...
        "behaviour_worse": {"① kill not closed": 10.0, "② free damage missed": 10.0, "③ land not played": 10.0},
        # ...or (user decision 2026-12-17, after e12-gen1's land not played rose 6.0% to 10.9%, +80%) a smaller rise that is
        # also large against the champion's rate: at least behaviour_worse_small points AND at least
        # behaviour_worse_ratio_small times the champion's rate (a champion rate of 0 needs the points only); same
        # interval and denominator conditions as the magnitude rule. Columns of behaviour_worse only.
        "behaviour_worse_small": 3.0,
        "behaviour_worse_ratio_small": 1.5,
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
                   "promote_every_generation": True,
                   # value target (F4, user decision 2026-12-05: lambda 0.6, the higher of the two close candidates
                   # while the value net is rough); V' is the champion (finetune --init)
                   "value_target": "boundary-lambda", "value_lambda": 0.6},
    # Self-play exploration (user directive 2026-11-29 item 6): Gumbel noise only, no opening randomisation, pure
    # self-play (the champion against itself). Recorded for the loop runner; `props` go on every self-play run.
    # Search settings of every search-mode side (gen0 acceptance, promotion, benchmark, gates, holdout and self-play;
    # 2026-12-05 coordinator / user decision: gen0 ships the policy prior with the 20% uniform mix, so its acceptance
    # and promotions measure that configuration). Each "-Dmagicdosa.<key>=v" becomes the side's own
    # "-Dmagicdosa.side<X>.magicdosa.<key>=v". The policy prior on self-play still needs a prior-health pass
    # (check_prior_props). Default none: the search as it was.
    "search": {"props": []},
    # Exploration mulligans (user decision 2026-12-08 "모험적으로 멀리건 시키긴 해야겠다잉 10%"): self-play runs get
    # -Dmagicdosa.pregame.exploreMulligan=<explore_mulligan> (each MULLIGAN of both seats takes the mulligan with that
    # probability, drawn from the decision seed; the row is not a value target). Never on the holdout, gates,
    # promotion, benchmark or acceptance; the property itself is refused in search.props / selfplay.props.
    # Random sideboarding (audit 1214 D1, design 학습·평가 Bo3·사이드보딩: the match module starts from random swaps; the
    # user 12-14: from generation 1, "1세대부터 무작위로 사이드보딩해"): self-play runs get -Dmagicdosa.sideboard=<sideboard>
    # (both seats, a random plan of up to 15 swaps from the 75 before games 2 and 3). "none" keeps the main 60. Never on
    # the holdout, gates, promotion, benchmark or acceptance (agent-core's default is none); the property itself is
    # refused in search.props / selfplay.props.
    "selfplay": {"exploration": "gumbel-noise", "opening_randomisation": False, "opponents": "self",
                 "props": ["-Dmagicdosa.search.gumbelNoise=true"], "explore_mulligan": 0.10, "sideboard": "random",
                 # share of a self-play or promotion schedule's matches that may carry a forced-mulligan handicap
                 # (docs/handicap-mulligan.md); 0: none (the measurement schedules are written by hand with their own cap)
                 "handicap_share_max": 0.0},
    # Budget randomization (playout cap randomization) per deck and seat (user decisions 2026-12-07; replaces the
    # 11-30 start rule). Every deck starts off and stays off until it is turned on by hand: `on` lists the decks that
    # are on (the automatic Forge AI-based rule was dropped the same day; when to turn a deck on is decided later by a
    # criterion that is not Forge AI). The per-deck "network alone vs Forge AI" benchmark cells stay, as a reference
    # only: no alarm, no judgement, no state change. In self-play only the seat whose deck is on mixes in reduced
    # budgets, and only once `settings` has that deck's p / f (no default: the ratio is chosen after the deck's ratio
    # measurement, `league ratio-plan`). Promotion, benchmark, gates, acceptance and the holdout always search on
    # the full budget.
    "budget_random": {
        "decks": ["IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck"],
        "on": [],  # decks turned on by hand, none by default
        "settings": {},  # deck -> {"full_budget_p": p, "reduced_budget_fraction": f}
        # ratio measurement (once per deck, before its p / f are chosen): search vs search, the deck's mirror, the same
        # model; side B randomized at each candidate (p, f), side A full; plus a full-vs-full run for games/h.
        # `matches` Bo3 matches per run (a starting value, not decided by the user).
        "ratio": {"candidates": [[0.25, 0.25], [0.5, 0.25]], "matches": 100, "kind": "bench"},
    },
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
        # a name added to league.json later (a block another run took from the same ledger) is reserved too
        for k, v in (self.config["seeds"].get("reserved") or {}).items():
            r.setdefault(k, int(v))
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


def holdout_add(lg: League, runs: List[str], seed_range: str, reason: str, label: Optional[str] = None) -> int:
    """Adds the shards of new holdout runs (new decks or matchups only); the existing holdout never changes. `label`
    names the part (holdout_parts: the alarms check each part on its own; "multideck" for the 2026-12-07 one)."""
    f = lg.root / "holdout.txt"
    old = set(f.read_text(encoding="utf-8").split()) if f.exists() else set()
    new = [p for p in holdout_paths({"kind": "runs", "runs": runs}) if p not in old]
    check_holdout(lg, new)
    _write_holdout(lg, new, "a")
    lg.state.setdefault("holdout", []).append({"time": _now(), "definition": {"kind": "runs", "runs": list(runs),
                                               "seed_range": seed_range}, "shards": len(new), "reason": reason,
                                               **({"label": label} if label else {})})
    lg.event("holdout-add", None, seed_range=seed_range, shards=len(new), reason=reason)
    lg.save()
    return len(new)


def holdout_parts(lg: League) -> List[tuple]:
    """(label, shards) of each part of the holdout: the first holdout ("holdout", the Izzet mirror) and every
    holdout-add after it (its label, else "add<n>"), in order. A shard of holdout.txt under an added part's run folders
    belongs to that part, every other shard to the first."""
    shards_all = holdout_shards(lg)
    adds = [e for e in lg.state.get("holdout", [])[1:] if (e.get("definition") or {}).get("runs")]
    parts: List[tuple] = []
    rest = list(shards_all)
    for i, e in enumerate(adds, 1):
        roots = [str(Path(r).resolve()).lower() for r in e["definition"]["runs"]]
        mine = [q for q in rest if any(str(Path(q).resolve()).lower().startswith(r + os.sep.lower()) or
                                       str(Path(q).resolve()).lower().startswith(r + "/") for r in roots)]
        if mine:
            parts.append((e.get("label") or f"add{i}", mine))
            rest = [q for q in rest if q not in set(mine)]
    return ([("holdout", rest)] if rest else []) + parts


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
    """Self-play runs of the last generation.buffer_generations self-play batches, in collection order (sliding replay
    buffer). One batch per add_selfplay entry (one per loop round), whoever played it and whatever became of its
    candidate: a rejected generation's data stays in, but the window always holds at most buffer_generations batches.
    Two rounds of one generation (e12-gen1a, e12-gen1b) are two batches. (Before 12-04 the window was keyed by the
    playing generation, so during a rejection streak, with the champion playing every batch, nothing ever left it:
    pre-gen0 audit S1 / audit-python-1203 P10.)"""
    sp = lg.state.get("selfplay", [])
    return [r for e in sp[-lg.config["generation"]["buffer_generations"]:] for r in e["runs"]]


def value_target_of(checkpoint: str | Path) -> str:
    """The value target a checkpoint's value head learned (magicdosa.value_target; 'mc' before F4)."""
    try:
        import torch
    except ImportError:   # the league runs without torch (system env); the trainer's env records the real target
        return "unknown (torch not installed)"
    from .value_target import from_checkpoint
    try:
        ck = torch.load(str(checkpoint), map_location="cpu")
    except Exception as e:   # noqa: BLE001 (a file torch cannot read names no value target)
        return f"unreadable ({type(e).__name__})"
    return from_checkpoint(ck) if isinstance(ck, dict) else "unreadable (not a checkpoint)"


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


def generation_value_target(lg: "League", name: str) -> str:
    """The registered generation's value target (meta.json; read from its checkpoint for older registrations)."""
    meta = json.loads((lg.gen_dir(name) / "meta.json").read_text(encoding="utf-8"))
    return meta.get("value_target") or value_target_of(lg.gen_dir(name) / "model.pt")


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


def check_value_target(lg: "League", name: str, other: Optional[str], accept: Optional[str]) -> Optional[str]:
    """None when generations `name` and `other` learned the same value target (or `other` is None), else the reason
    they may not be compared or promoted over each other without saying so (F4, coordinator 2026-12-04): a value
    net's numbers mean something else under another target. `accept` (a reason given) lets it through."""
    if other is None:
        return None
    a, b = generation_value_target(lg, name), generation_value_target(lg, other)
    if a == b or accept:
        return None
    return (f"value target differs: {name} learned {a}, {other} learned {b}; give a reason "
            f"(--accept-value-target) to compare or promote across value targets")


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
            "value_target": value_target_of(d / "model.pt"),
            "train_start": _train_start_record(lg, train_start_gen)}
    (d / "meta.json").write_text(json.dumps(meta, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.state["generations"][name] = {"status": "candidate", "parent": lg.state["champion"], "registered": meta["registered"]}
    if meta["train_start"]:
        lg.state["generations"][name]["train_start"] = meta["train_start"]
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


def search_props(lg: "League") -> List[str]:
    """league.json search.props: added to every search-mode side (side_props)."""
    props = list(lg.config.get("search", {}).get("props", []))
    bad = [p for p in props if not p.startswith("-Dmagicdosa.") or "=" not in p]
    if bad:
        raise SystemExit(f"league.json search.props must be -Dmagicdosa.<key>=<value>: {bad}")
    return props


def side_props(side: str, mode: str, model: Optional[str], search: Sequence[str] = ()) -> List[str]:
    """HeadToHead properties that make side A or B play in a mode (docs/league.md, table of modes). `search`
    (search_props) goes on a search-mode side as that side's own properties."""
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
        return [f"-Dmagicdosa.agentPolicy{side}=search", f"{s}search.algorithm=gumbel"] + leaf + [
            s + p[len("-Dmagicdosa."):] for p in search]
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
    sp = search_props(lg)
    mix = multi_deck(lg)
    mix_note = " (matchup mix)" if mix else ""
    if champ is not None and champ != name:
        r = run_name(name, "promote")
        mode = cfg_p["mode"]
        seed = lg.seeds_for(r)
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": seed,
                    "kind": str(lg.promotion_settings()[1]),
                    "prefix": f"lp{name}-", "label": name, **({"mix": True} if mix else {}),
                    "notes": f"league promotion{mix_note}: A champion {champ} ({mode}), B {name} ({mode})",
                    "props": COMMON + side_props("A", mode, str(lg.model(champ)), sp) + side_props("B", mode, new, sp)
                    + (mix_props(lg, r, seed) if mix else [])})
    length = bench_length(lg, name)
    kind, size = bench_kind(lg, length)
    full_kind, full_size = bench_kind(lg, "full")
    pending = set(pending_rechecks(lg, name))
    rechecks = []
    for opp in cfg_b["opponents"]:
        if opp == "champion" and (champ is None or champ == name):
            continue
        # mode "all" (user decision 2026-12-07): the champion cells play the promotion's matchup mix, under a cell
        # name of their own ("champion-mix/<mode>"), so they are compared only with mixed champion cells; the other
        # opponents stay the Izzet mirror (Izzet-forgetting alarms)
        mixed = mix and opp == "champion"
        oname = "champion-mix" if mixed else opp
        for mode in cfg_b["modes"]:
            r = run_name(name, f"bench-{oname}-{mode}")
            a = side_props("A", mode, str(lg.model(champ)), sp) if opp == "champion" else side_props("A", opp, None)
            cell = f"{oname}/{mode}"
            who = f"A {opp}{' ' + champ + ' (' + mode + ')' if opp == 'champion' else ''}, B {name} ({mode})" \
                + (", matchup mix" if mixed else "")
            seed = lg.seeds_for(r)
            out.append({"run": r, "dir": str(Path(runs) / r), "seed": seed, "kind": kind,
                        "prefix": f"lb{name}-", "label": name, "cell": cell, "length": length, **size,
                        **({"mix": True} if mixed else {}),
                        "notes": f"league benchmark ({length}, {_size_text(size)}): {who}",
                        "props": COMMON + a + side_props("B", mode, new, sp) + (mix_props(lg, r, seed) if mixed else [])})
            rr = r + "-recheck"
            if length == "light" and (cell in pending or rr in lg.state.get("seed_blocks", {})):
                rseed = lg.seeds_for(rr)
                rechecks.append({"run": rr, "dir": str(Path(runs) / rr), "seed": rseed, "kind": full_kind,
                                 "prefix": f"lr{name}-", "label": name, "recheck_of": cell, **full_size,
                                 **({"mix": True} if mixed else {}),
                                 "notes": f"league benchmark recheck ({_size_text(full_size)}) of the light cell "
                                          f"{cell}: {who}",
                                 "props": COMMON + a + side_props("B", mode, new, sp)
                                 + (mix_props(lg, rr, rseed) if mixed else [])})
    out += rechecks
    out += deck_cells(lg, name, runs)
    cyc = lg.config["cycle"]
    for old, back in cycle_opponents(lg, name):
        r = run_name(name, f"cycle-{old}")
        seed = lg.seeds_for(r)
        # mode "all": the checkpoint plays the full 4x4 (every deck of B against every deck of A, equal shares;
        # cycle.json reports each deck pair), the only place the benchmark side plays every deck pair
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": seed, "kind": cyc["kind"],
                    "prefix": f"lc{name}-", "label": name, "cycle": {"opponent": old, "back": back},
                    **({"mix": True} if mix else {}),
                    "notes": f"league cycle check{' (4x4 decks)' if mix else ''}: A {old} ({back} generations back), "
                             f"B {name} ({cyc['mode']})",
                    "props": COMMON + side_props("A", cyc["mode"], str(lg.model(old)), sp)
                    + side_props("B", cyc["mode"], new, sp) + (mix_props(lg, r, seed, grid=True) if mix else [])})
    lg.save()
    check_full_budget(out, "promotion and benchmark")
    return out


def is_promotion_run(p: Dict) -> bool:
    """The promotion run of a `plan` (every other entry is a benchmark cell, deck cell, recheck or cycle check)."""
    return not any(k in p for k in ("cell", "deck_cell", "cycle", "recheck_of"))


# ---------------------------------------------------------------- budget randomization per deck (2026-12-07)

def deck_stem(deck: str) -> str:
    return Path(deck).stem


def mirror_deck_prop(deck: str) -> str:
    """Both seats play `deck` (sprt-gate.sh reads it; HeadToHead's deck arguments default to the Izzet mirror)."""
    return f"-Dmagicdosa.mirrorDeck={deck}"


def deck_cells(lg: League, name: str, runs: str | Path) -> List[Dict]:
    """The per-deck reference cells of a generation: per deck, the network alone (argmax) as side B against plain
    Forge AI as side A, both playing that deck; light size every generation, full budget. Reference only (2026-12-07):
    no alarm, no judgement, nothing turns on from them."""
    kind, size = bench_kind(lg, "light")
    new = str(lg.model(name))
    out = []
    for deck in lg.config["budget_random"]["decks"]:
        r = run_name(name, f"bench-deck-{deck_stem(deck)}-net-argmax")
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r), "kind": kind,
                    "prefix": f"ld{name}-", "label": name, "deck_cell": deck, "length": "light", **size,
                    "notes": f"league deck reference cell ({_size_text(size)}): {deck} mirror, A plain Forge AI, B {name} "
                             f"(net-argmax)",
                    "props": COMMON + side_props("A", "forge-ai", None) + side_props("B", "net-argmax", new)
                    + [mirror_deck_prop(deck)]})
    return out


def budget_on(lg: League) -> List[str]:
    """Decks whose budget randomization is on: league.json budget_random.on, set by hand (2026-12-07; nothing turns a
    deck on by itself). A deck not in budget_random.decks is refused."""
    cfg = lg.config["budget_random"]
    on = list(cfg.get("on", []))
    bad = [d for d in on if d not in cfg["decks"]]
    if bad:
        raise ValueError(f"budget_random.on names decks that are not in budget_random.decks: {bad}")
    return on


def deck_settings(lg: League, deck: str) -> Optional[tuple]:
    """(p, f) of a deck from league.json budget_random.settings, None when not chosen yet."""
    s = lg.config["budget_random"].get("settings", {}).get(deck)
    if not s:
        return None
    return float(s["full_budget_p"]), float(s["reduced_budget_fraction"])


def randomization_props(side: str, p: float, f: float) -> List[str]:
    s = f"-Dmagicdosa.side{side}.magicdosa.search."
    return [f"{s}fullBudgetP={p:g}", f"{s}reducedBudgetFraction={f:g}"]


def seat_budget_props(lg: League, side: str, deck: str) -> List[str]:
    """Self-play properties of one side (its own agent-core): budget randomization when that side's deck is on and
    its p / f are set, else none (the full budget)."""
    if deck not in budget_on(lg):
        return []
    pf = deck_settings(lg, deck)
    return [] if pf is None else randomization_props(side, *pf)


# ---------------------------------------------------------------- multi-deck self-play (user decision 2026-12-07)

def matchup_key(x: str, y: str) -> str:
    """The unordered matchup of two decks: "<deck>|<deck>" in name order (mirrors "<deck>|<deck>" of one deck)."""
    a, b = sorted((x, y))
    return f"{a}|{b}"


def all_matchups(decks: Sequence[str]) -> List[tuple]:
    """Every matchup of the decks, mirrors first, then the cross pairs (4 decks: 4 + 6 = 10), each as (x, y) with
    x <= y by name."""
    ds = sorted(set(decks))
    return [(d, d) for d in ds] + [(x, y) for i, x in enumerate(ds) for y in ds[i + 1:]]


def matchup_layout(decks: Sequence[str], weights: Dict[str, float], matches: int, seed: int) -> List[tuple]:
    """The self-play matches of a seed block by matchup: (deck0, deck1, matches) groups in the order they take the
    block's match keys. Each matchup gets its weight's share of the matches (weights by matchup_key, default 1, 0
    leaves it out), rounded by largest remainder with ties drawn from the seed; a cross pair's matches are split
    between its two seatings (each deck in seat 0 for half, the odd one by a seeded coin); the groups' order is a
    seeded shuffle. Reproducible: the same decks, weights, match count and seed give the same layout."""
    import random
    rng = random.Random(f"selfplay-matchups:{seed}")
    pairs = [(m, float(weights.get(matchup_key(*m), 1.0))) for m in all_matchups(decks)]
    pairs = [(m, w) for m, w in pairs if w > 0]
    if not pairs:
        raise ValueError("no matchup has a positive weight")
    total = sum(w for _, w in pairs)
    exact = [matches * w / total for _, w in pairs]
    quota = [int(math.floor(e)) for e in exact]
    tie = [rng.random() for _ in pairs]
    order = sorted(range(len(pairs)), key=lambda i: (-(exact[i] - quota[i]), tie[i]))
    for i in order[:matches - sum(quota)]:
        quota[i] += 1
    groups = []
    for ((x, y), _w), q in zip(pairs, quota):
        if x == y:
            groups.append((x, y, q))
        else:
            first = q // 2 + (q % 2 if rng.random() < 0.5 else 0)
            groups += [(x, y, first), (y, x, q - first)]
    groups = [g for g in groups if g[2] > 0]
    rng.shuffle(groups)
    return groups


def draw_matchup(decks: Sequence[str], weights: Dict[str, float], seed: int, key: int) -> tuple:
    """One seated matchup (deck0, deck1) drawn by weight from the seed and a match key (the extra unit a short
    self-play run adds)."""
    import random
    rng = random.Random(f"selfplay-matchup:{seed}:{key}")
    pairs = [(m, float(weights.get(matchup_key(*m), 1.0))) for m in all_matchups(decks)]
    pairs = [(m, w) for m, w in pairs if w > 0]
    x, y = rng.choices([m for m, _ in pairs], [w for _, w in pairs])[0]
    return (x, y) if rng.random() < 0.5 else (y, x)


# The matchup settings the loop's self-play reads (league.json loop.selfplay_matchups, docs/league.md "Multi-deck
# self-play"); promotion, the champion cells and the cycle check read the same ones (user decision 2026-12-07).
# mode "single": the Izzet mirror everywhere, as before. mode "all": every matchup of `decks` with a weight above 0.
# `weights` by "<deck>|<deck>" in name order, default 1 (equal); changed by hand only, nothing adjusts them. `games`:
# self-play games per generation in mode "all" (1,000 to start; generation.games stays the single-mode size).
MATCHUPS_DEFAULT: Dict = {"mode": "single",
                          "decks": ["IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck"],
                          "weights": {}, "games": 1000, "holdout_games": 20}


def matchup_config(lg: League) -> Dict:
    """league.json loop.selfplay_matchups over MATCHUPS_DEFAULT, checked: mode, decks and weight keys."""
    mu = _merge(MATCHUPS_DEFAULT, (lg.config.get("loop") or {}).get("selfplay_matchups") or {})
    if mu["mode"] not in ("single", "all"):
        raise ValueError(f"loop.selfplay_matchups.mode {mu['mode']!r}: expected 'single' or 'all'")
    check_weights(list(mu["decks"]), dict(mu["weights"]))
    return mu


def check_weights(decks: Sequence[str], weights: Dict[str, float]) -> None:
    bad = [k for k in weights if "|" not in k or k != matchup_key(*k.split("|", 1))]
    if bad:
        raise ValueError(f"loop.selfplay_matchups.weights keys are '<deck>|<deck>' in name order: {bad}")
    unknown = [k for k in weights if any(d not in decks for d in k.split("|"))]
    if unknown:
        raise ValueError(f"loop.selfplay_matchups.weights name decks outside selfplay_matchups.decks: {unknown}")
    neg = [k for k, w in weights.items() if float(w) < 0]
    if neg:
        raise ValueError(f"loop.selfplay_matchups.weights below 0: {neg}")


def multi_deck(lg: League) -> bool:
    """Whether promotion, the champion cells and the cycle check play the matchup mix (mode "all")."""
    return matchup_config(lg)["mode"] == "all"


def mix_schedule(decks: Sequence[str], weights: Dict[str, float], matches: int, seed: int,
                 cross_weight: float = 1.0) -> List[tuple]:
    """(deck0, deck1) of matches 0..matches-1 of a run whose sides alternate seats by match (A in seat 0 when the
    match is even): the matchup mix of promotion, the champion cells and the cycle check (user decision 2026-12-07).
    Matches come in pairs on the same decks, so a pair plays each side once with each deck of a cross matchup (and,
    with paired seeds, one deal from both seats). Pair slots: a mirror with its weight, each seating of a cross
    matchup with half its weight times `cross_weight` (both seatings equally: half the cross matches with either deck
    in seat 0). A weight of 0 leaves a matchup out. Slots are picked by smooth weighted round robin, so every prefix
    of the run is close to the weights (an SPRT run stops early); ties go by a seeded order. Reproducible."""
    import random
    rng = random.Random(f"matchup-mix:{seed}")
    slots = []
    for x, y in all_matchups(decks):
        w = float(weights.get(matchup_key(x, y), 1.0))
        if w <= 0:
            continue
        slots += [((x, x), w)] if x == y else [((x, y), w * cross_weight / 2), ((y, x), w * cross_weight / 2)]
    if not slots:
        raise ValueError("no matchup has a positive weight")
    tie = [rng.random() for _ in slots]
    total = sum(w for _, w in slots)
    cur = [0.0] * len(slots)
    out: List[tuple] = []
    while len(out) < matches:
        for i, (_, w) in enumerate(slots):
            cur[i] += w
        i = max(range(len(slots)), key=lambda k: (round(cur[k], 9), tie[k]))
        cur[i] -= total
        out += [slots[i][0], slots[i][0]]
    return out[:matches]


def handicap_share(schedule: Sequence[tuple]) -> float:
    """Share of the schedule's matches with a forced-mulligan handicap (entries (deck0, deck1, n0, n1) with n0 or n1 > 0)."""
    if not schedule:
        return 0.0
    return sum(1 for e in schedule if len(e) > 2 and (e[2] or e[3])) / len(schedule)


def check_handicap_share(schedule: Sequence[tuple], share_max: float = 0.0) -> None:
    """Refuses a schedule whose handicap matches exceed `share_max` of its matches (league.json selfplay.handicap_share_max,
    default 0: no handicap in league schedules; user decision 2026-12-17 asks for a cap on a handicap's share of self-play)."""
    share = handicap_share(schedule)
    if share > share_max + 1e-12:
        raise SystemExit(f"schedule: {100 * share:.1f}% of the matches carry a forced-mulligan handicap, over the allowed "
                         f"{100 * share_max:.1f}% (selfplay.handicap_share_max)")


def write_schedule(path: str | Path, schedule: Sequence[tuple], first: int = 0, handicap_share_max: float = 0.0) -> str:
    """HeadToHead's -Dmagicdosa.h2hSchedule file: "<match> <deck0> <deck1>" per match, match = first + index; an entry
    (deck0, deck1, n0, n1) adds the forced mulligans of seat 0 and seat 1 (docs/handicap-mulligan.md), allowed only up to
    `handicap_share_max` of the matches (default 0: refused)."""
    check_handicap_share(schedule, handicap_share_max)
    f = Path(path)
    f.parent.mkdir(parents=True, exist_ok=True)
    f.write_text("".join(f"{first + i} " + " ".join(str(x) for x in e) + "\n" for i, e in enumerate(schedule)),
                 encoding="utf-8")
    return str(f)


def h2h_costs_props(lg: League) -> List[str]:
    """-Dmagicdosa.h2hCosts for the runs that play a schedule on HeadToHead lanes (league.json h2h_costs), or nothing."""
    f = lg.config.get("h2h_costs")
    return [f"-Dmagicdosa.h2hCosts={Path(f).as_posix()}"] if f else []


def mix_props(lg: League, run: str, seed: int, grid: bool = False) -> List[str]:
    """The schedule property of a mixed run (promotion, champion cell, cycle check): its schedule file under
    <root>/schedules/<run>.txt (written once), a seed block's worth of matches (no run reaches more). grid: the full 4x4 of the
    cycle check (every deck of B against every deck of A equally: cross seatings at full weight, so each of the
    16 deck pairs gets the same share)."""
    mu = matchup_config(lg)
    n = int(lg.config["seeds"]["block"])
    weights = {} if grid else dict(mu["weights"])
    f = lg.root / "schedules" / f"{run}.txt"
    if not f.exists():  # frozen once written: a run keeps its schedule while it resumes, whatever the config does
        write_schedule(f, mix_schedule(list(mu["decks"]), weights, n, seed, cross_weight=2.0 if grid else 1.0),
                       handicap_share_max=float(lg.config["selfplay"].get("handicap_share_max", 0.0)))
    # forward slashes: the props pass through bash (league-at.sh)
    return [f"-Dmagicdosa.h2hSchedule={f.as_posix()}"] + h2h_costs_props(lg)


_MATCH_LINE = re.compile(r"^match \S*?(\d+): (\S+) in seat 0 \((\S+) vs (\S+)\); games won (\S+) (\d+), (\S+) (\d+)\s*$",
                         re.M)


def match_lines(text: str) -> List[Dict]:
    """HeadToHead's per-match lines with decks (since 2026-12-07): match number, the label in seat 0, deck0, deck1,
    and games won by side A's and side B's labels (A's label first)."""
    return [{"match": int(m[0]), "seat0": m[1], "deck0": m[2], "deck1": m[3], "a": m[4], "won_a": int(m[5]),
             "b": m[6], "won_b": int(m[7])} for m in _MATCH_LINE.findall(text)]


def run_by_deck(run_dir: str | Path) -> Dict[str, Dict]:
    """Side B's results by its deck and A's deck ("<B deck> vs <A deck>") over a run's summaries (chunks, retries,
    units): matches, games, games won by B, match score of B (draws half). For the mixed promotion, champion cells
    and the 4x4 cycle check; reported, never judged."""
    out: Dict[str, Dict] = {}
    seen = set()
    d = Path(run_dir)
    for f in sorted(d.rglob("summary.txt")) if d.exists() else []:
        if ".crashed" in str(f) or ".unfinished" in str(f):
            continue
        for m in match_lines(f.read_text(encoding="utf-8", errors="replace")):
            if m["match"] in seen:
                continue
            seen.add(m["match"])
            b_seat0 = m["seat0"] == m["b"]
            kb, ka = (m["deck0"], m["deck1"]) if b_seat0 else (m["deck1"], m["deck0"])
            r = out.setdefault(f"{kb} vs {ka}", {"matches": 0, "games": 0, "won_b": 0, "points_b": 0.0})
            r["matches"] += 1
            r["games"] += m["won_a"] + m["won_b"]
            r["won_b"] += m["won_b"]
            r["points_b"] += 1.0 if m["won_b"] > m["won_a"] else 0.5 if m["won_b"] == m["won_a"] else 0.0
    for r in out.values():
        r["score"] = r["points_b"] / max(1, r["matches"])
    return out


_LANE_DECKS = re.compile(r"^(\S+) \(agent, random\) vs (\S+) \(Forge AI\): matches=(\d+) games=(\d+)", re.M)
_SEAT0 = re.compile(r"^seat 0 won (\d+) of (\d+) games with .+? in it, (\d+) of (\d+) with .+? in it", re.M)


def unit_matchup(summary: str | Path) -> Optional[Dict]:
    """deck0, deck1, matches, games and seat-0 games won of one HeadToHead unit (its summary.txt). Decks belong to
    seats (deck0 is seat 0's), so seat 0's wins are deck0's. None without a summary."""
    f = Path(summary)
    if not f.exists():
        return None
    t = f.read_text(encoding="utf-8", errors="replace")
    lanes = _LANE_DECKS.findall(t)
    if not lanes:
        return None
    s = _SEAT0.search(t)
    won = (int(s.group(1)) + int(s.group(3))) if s else None
    return {"deck0": lanes[0][0], "deck1": lanes[0][1], "matches": sum(int(l[2]) for l in lanes),
            "games": sum(int(l[3]) for l in lanes), "seat0_won": won}


def selfplay_matchups(run_dirs: Sequence[str | Path]) -> Dict[str, Dict]:
    """Per matchup (matchup_key) of self-play runs (their unit folders with a summary.txt): matches, games, the
    seat-0 game win rate, and in a cross pair the first deck's (by name) game win rate over both seatings."""
    out: Dict[str, Dict] = {}

    def add(deck0: str, deck1: str, matches: int, games: int, won: int) -> None:
        k = matchup_key(deck0, deck1)
        m = out.setdefault(k, {"matches": 0, "games": 0, "seat0_won": 0, "first_won": 0})
        m["matches"] += matches
        m["games"] += games
        m["seat0_won"] += won
        # games deck0 won are the first deck's when it sits in seat 0, else the second deck's
        m["first_won"] += won if deck0 == k.split("|")[0] else games - won

    for run in run_dirs:
        d = Path(run)
        for sub in sorted(d.iterdir()) if d.exists() else []:
            f = sub / "summary.txt"
            if not sub.is_dir() or not f.exists():
                continue
            per = match_lines(f.read_text(encoding="utf-8", errors="replace"))
            if per:  # per-match decks (2026-12-07 summaries; a one-JVM unit plays several matchups)
                for m in per:
                    w0 = m["won_a"] if m["seat0"] == m["a"] else m["won_b"]
                    add(m["deck0"], m["deck1"], 1, m["won_a"] + m["won_b"], w0)
                continue
            u = unit_matchup(f)
            if u is not None:
                add(u["deck0"], u["deck1"], u["matches"], u["games"], u["seat0_won"] or 0)
    for k, m in out.items():
        g = max(1, m["games"])
        m["seat0_rate"] = m["seat0_won"] / g
        x, y = k.split("|")
        m["first_rate"] = None if x == y else m["first_won"] / g  # draws count against the first deck
    return out


def ratio_plan(lg: League, deck: str, runs: str | Path, model: Optional[str] = None) -> List[Dict]:
    """The ratio measurement of a deck (its own run kind, never part of promotion or the benchmark): search vs search
    in the deck's mirror with one model (the champion by default), side A on the full budget, side B randomized at
    each candidate (p, f) of budget_random.ratio, plus a full-vs-full run that sets the games/h baseline. Fresh seed
    blocks, paired seeds, no shards."""
    cfg = lg.config["budget_random"]["ratio"]
    model = model or lg.state["champion"]
    if model is None:
        raise SystemExit("ratio-plan: no champion (or --model)")
    lg.gen(model)
    f = lg.root / "budget-ratio.json"
    lg.root.mkdir(parents=True, exist_ok=True)
    f.write_text(json.dumps({"base": cfg["kind"], "cap_matches": int(cfg["matches"])}, indent=1), encoding="utf-8")
    m = str(lg.model(model))
    sp = search_props(lg)
    selfplay = [p for p in lg.config["selfplay"].get("props", []) if not budget_random_props([p])]
    base = COMMON + side_props("A", "search", m, sp) + side_props("B", "search", m, sp) + selfplay + [
        mirror_deck_prop(deck), "-Dmagicdosa.pairedSeeds=true", "-Dmagicdosa.noShards=true"]
    out = []
    for cand in [None] + [tuple(c) for c in cfg["candidates"]]:
        tag = "full" if cand is None else f"p{cand[0]:g}-f{cand[1]:g}"
        r = f"league-ratio-{model}-{deck_stem(deck)}-{tag}"
        out.append({"run": r, "dir": str(Path(runs) / r), "seed": lg.seeds_for(r), "kind": str(f),
                    "prefix": f"lq{model}-", "label": model, "matches": int(cfg["matches"]),
                    "ratio": {"deck": deck, "p": None if cand is None else cand[0],
                              "f": None if cand is None else cand[1]},
                    "notes": f"budget ratio measurement: {deck} mirror, {model} search vs search, A full, B "
                             + ("full" if cand is None else f"randomized p {cand[0]:g} f {cand[1]:g}"),
                    "props": base + ([] if cand is None else randomization_props("B", *cand))})
    lg.save()
    return out


def run_core_hours(lg: League, run_dir: str | Path) -> float:
    """Core-hours of a run: the runner summaries' process CPU (runner JVM plus its agent-cores), else wall time times
    the games played at once (league_report.run_seconds, the compute measure of progress.md)."""
    from . import league_report
    return league_report.run_seconds(run_dir, league_report.loop_threads(lg)) / 3600


def ratio_summary(lg: League, deck: str, runs: str | Path, model: Optional[str] = None, hours_fn=None) -> Dict:
    """Per candidate: side B's (randomized) match score and its drop from 50% and from the full-vs-full run's side B;
    games per core-hour (process CPU, so other load on the machine does not move it) against the full-vs-full run,
    measured with one seat randomized, and an estimate for both seats randomized (self-play): per-game cost
    t_both ~ 2 t_one - t_full. Written to <root>/budget-ratio-<deck>.json."""
    hours_fn = hours_fn or (lambda d: run_core_hours(lg, d))
    rows = []
    for p in ratio_plan(lg, deck, runs, model):
        results, excluded = run_results(lg, p["dir"]) if Path(p["dir"]).exists() else ([], {})
        c = cell_score(results)
        h = hours_fn(p["dir"])
        rows.append({"run": p["run"], **p["ratio"], "matches": c["matches"], "games": c["games"], "score": c["score"],
                     "lo": c["lo"], "hi": c["hi"], "excluded": len(excluded), "health": run_health(p["dir"])["ok"],
                     "core_hours": h, "games_per_hour": c["games"] / h if h and c["games"] else None})
    base = rows[0]
    for r in rows[1:]:
        r["drop_vs_half"] = 0.5 - r["score"]
        r["drop_vs_full_run"] = base["score"] - r["score"]
        g0, g1 = base["games_per_hour"], r["games_per_hour"]
        r["gain_one_seat"] = g1 / g0 if g0 and g1 else None
        t0, t1 = (1 / g0 if g0 else None), (1 / g1 if g1 else None)
        r["gain_both_seats_est"] = t0 / (2 * t1 - t0) if t0 and t1 and 2 * t1 > t0 else None
    out = {"deck": deck, "model": model or lg.state["champion"], "time": _now(), "baseline": base,
           "candidates": rows[1:]}
    (lg.root / f"budget-ratio-{deck_stem(deck)}.json").write_text(json.dumps(out, indent=1), encoding="utf-8")
    return out


def ratio_table(s: Dict) -> str:
    b = s["baseline"]
    lines = [f"budget ratio {s['deck']} ({s['model']}): full vs full B score {100 * b['score']:.1f}% "
             f"({b['matches']} matches), {b['games_per_hour'] or 0:.2f} games per core-hour",
             "| p | f | matches | B score | drop vs 50% | drop vs full run | games/core-h | gain (1 seat) | "
             "gain (2 seats, est.) |",
             "| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for r in s["candidates"]:
        def x(v, fmt):
            return "-" if v is None else fmt.format(v)
        lines.append(f"| {r['p']:g} | {r['f']:g} | {r['matches']} | {100 * r['score']:.1f}% "
                     f"({100 * r['lo']:.0f}-{100 * r['hi']:.0f}) | {100 * r['drop_vs_half']:+.1f} | "
                     f"{100 * r['drop_vs_full_run']:+.1f} | {x(r['games_per_hour'], '{:.1f}')} | "
                     f"{x(r['gain_one_seat'], '{:.2f}x')} | {x(r['gain_both_seats_est'], '{:.2f}x')} |")
    return "\n".join(lines)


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
    sp = search_props(lg)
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
                        + side_props("A", cfg["opponent"], None) + side_props("B", mode, new, sp)})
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
    sp = search_props(lg)
    out = []
    for r in cfg["runs"]:
        run = run_name(name, f"accept-{r['key']}")
        out.append({"run": run, "dir": str(Path(runs) / run), "seed": lg.seeds_for(run), "kind": r["kind"],
                    "prefix": f"la{name}-", "label": name, "accept": r["key"],
                    "report_only": bool(r.get("report_only")),
                    "notes": f"gen0 acceptance {r['key']}: A {r['opponent']}, B {name} ({r['mode']}); Bo3, seats "
                             f"alternating" + ("; paired seeds" if cfg["paired_seeds"] else ""),
                    "props": COMMON + (["-Dmagicdosa.pairedSeeds=true"] if cfg["paired_seeds"] else [])
                    + side_props("A", r["opponent"], None) + side_props("B", r["mode"], new, sp)})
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
    from . import value_target
    net, _ = finetune.load_net(checkpoint)
    net.eval()
    has_aux = getattr(net.config, "aux_outcome", False)
    v_all, y_all, own_all, cls_all, aux_all, mu_all = [], [], [], [], [], []
    gap = value_target.GapAccumulator()
    facts = {}
    with torch.no_grad():
        for t, rows, x in _batches(tables):
            _, v, pooled = net(to_tensors(x))
            keep = shards.value_target_rows(t)[rows]
            if id(t) not in facts:
                facts = {id(t): (outcome.own_turns(t), outcome.targets(t), value_target.boundary_keys(t),
                                 value_target.next_boundary_keys(t), value_target.my_turn(t))}
            own, cls, bk, nk, mine = facts[id(t)]
            gap.add(v.numpy(), bk[rows], nk[rows], mine[rows], keep)
            v_all.append(v.numpy()[keep])
            y_all.append(shards.value_targets(t)[rows][keep])
            mu_all += [finetune.matchup(t)] * int(keep.sum())
            own_all.append(own[rows][keep])
            cls_all.append(cls[rows][keep])
            if has_aux:
                aux_all.append(torch.softmax(net.outcome_logits(pooled), -1).numpy()[keep])
    v, y = np.concatenate(v_all), np.concatenate(y_all)
    own, cls = np.concatenate(own_all), np.concatenate(cls_all)
    out = {**value_errors(v, y), "auc": finetune.auc(v, y), "by_own_turn": outcome.value_by_bucket(v, y, own),
           "draw_rate": outcome.draw_rate(cls), "time_gap": gap.result(),
           "value_target": value_target.from_checkpoint(torch.load(str(checkpoint), map_location="cpu"))}
    # per matchup from the deciding seat's side ("<our deck> vs <opponent deck>", the label training balances on;
    # multi-deck self-play 2026-12-07): one entry while the holdout is a single mirror
    mu = np.array(mu_all)
    out["by_matchup"] = {k: {**value_errors(v[mu == k], y[mu == k]), "auc": finetune.auc(v[mu == k], y[mu == k])}
                         for k in sorted(set(mu_all))}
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
    parts = holdout_parts(lg)
    if len(parts) > 1:  # each holdout part on its own too (2026-12-07: the Izzet and the multi-deck holdout)
        index = {q: t for q, t in zip(holdout, tables)}
        value["by_holdout"] = {}
        for label, paths in parts:
            v = value_fn(lg.model(name, "pt"), [index[q] for q in paths])
            value["by_holdout"][label] = {k: v.get(k) for k in ("rows", "auc", "ece", "bce")}
    (lg.gen_dir(name) / "value.json").write_text(json.dumps(value, indent=1), encoding="utf-8")
    write_value_trend(lg)
    lg.event("value-trend", name, auc=value.get("auc"), ece=value.get("ece"))
    lg.save()
    return value


def pregame_metrics(lg: League, name: str, start_values: bool = False, calibration: Optional[str] = None,
                    play: Sequence[str] = (), value_fn=None) -> Dict:
    """Mulligan metrics of generation `name` (magicdosa.pregame_metrics; user decision 2026-12-07, observation only)
    merged into generations/<name>/pregame.json, and <root>/pregame-trend.md over every generation. start_values: the
    generation's value head on the holdout's start positions; calibration: a PregameCalibration TSV of its model;
    play: run folders of its own games."""
    from . import pregame_metrics as pm, shards
    parts: Dict = {}
    if start_values:
        holdout = holdout_shards(lg)
        if holdout:
            tables = [shards.read_shard(q, holdout_protocols(lg)) for q in holdout]
            parts["start_values"] = (value_fn or pm.start_values)(lg.model(name, "pt"), tables)
    if calibration:
        parts["calibration"] = {**pm.calibration(calibration), "tsv": str(calibration)}
    if play:
        parts["play"] = {**pm.play(pm.run_shards(play)), "runs": [str(r) for r in play]}
    out = pm.update(lg.gen_dir(name), name, time=_now(), **parts)
    pm.write_trend(lg.root, list(lg.state["generations"]), lg.gen_dir)
    lg.event("pregame-metrics", name, parts=sorted(parts))
    lg.save()
    return out


def write_value_trend(lg: League) -> None:
    buckets = ("1-3", "4-6", "7+")
    lines = ["# Holdout value trend", "",
             "Value head on the holdout's value rows, per generation. Buckets are the deciding seat's OWN turns "
             "(1-3, 4-6, 7+; rows before its first turn are in 1-3), not game turns. The auxiliary head's columns "
             "are its three-class log loss (win within k / opponent wins within k / not over) at k = 2, 4, 8 game "
             "turns, all rows. Time gap (F4): mean of V(decision row) - V(its seat's turn-boundary row next turn), "
             "rows in the seat's own turn / the opponent's turn (needs shard schema 12 holdout games; '-' without). "
             "Generations with another value target are not comparable (value target column). "
             "Observation only: no alarm reads this table.", "",
             "| generation | value target | rows | AUC | ECE | BCE | AUC 1-3 / 4-6 / 7+ | ECE 1-3 / 4-6 / 7+ "
             "| rows 1-3 / 4-6 / 7+ | aux log loss k=2 / 4 / 8 (base rate) | draw rate | time gap own / opp. turn |",
             "| --- | --- | ---: | ---: | ---: | ---: | --- | --- | --- | --- | ---: | --- |"]
    for g in lg.state["generations"]:
        f = lg.gen_dir(g) / "value.json"
        if not f.exists():
            continue
        v = json.loads(f.read_text(encoding="utf-8"))
        b = v.get("by_own_turn", {})
        aux = (v.get("aux") or {}).get("all") or {}
        aux_s = " / ".join(f"{_f(aux[k]['log_loss'])} ({_f(aux[k]['base_log_loss'])})" for k in ("2", "4", "8")
                           if k in aux) or "-"
        tg = v.get("time_gap") or {}
        gap_s = " / ".join(_f((tg.get(k) or {}).get("mean")) for k in ("own_turn", "opponent_turn")) if tg else "-"
        lines.append(f"| {g} | {v.get('value_target', 'mc')} | {v.get('rows', 0)} | {_f(v.get('auc'))} | "
                     f"{_f(v.get('ece'))} | {_f(v.get('bce'))} | "
                     + " / ".join(_f(b.get(k, {}).get("auc")) for k in buckets) + " | "
                     + " / ".join(_f(b.get(k, {}).get("ece")) for k in buckets) + " | "
                     + " / ".join(str(b.get(k, {}).get("rows", 0)) for k in buckets)
                     + f" | {aux_s} | {_f(v.get('draw_rate'))} | {gap_s} |")
    per, several = [], False
    for g in lg.state["generations"]:
        f = lg.gen_dir(g) / "value.json"
        if f.exists():
            bm = json.loads(f.read_text(encoding="utf-8")).get("by_matchup") or {}
            several |= len(bm) > 1
            for k, m in sorted(bm.items()):
                per.append(f"| {g} | {k} | {m.get('rows', 0)} | {_f(m.get('auc'))} | {_f(m.get('ece'))} | "
                           f"{_f(m.get('bce'))} |")
    hp = []
    for g in lg.state["generations"]:
        f = lg.gen_dir(g) / "value.json"
        if f.exists():
            for k, m in (json.loads(f.read_text(encoding="utf-8")).get("by_holdout") or {}).items():
                hp.append(f"| {g} | {k} | {m.get('rows', 0)} | {_f(m.get('auc'))} | {_f(m.get('ece'))} | "
                          f"{_f(m.get('bce'))} |")
    if hp:
        lines += ["", "## By holdout part", "", "The Izzet holdout (holdout) and each holdout-add part on its own.", "",
                  "| generation | part | rows | AUC | ECE | BCE |", "| --- | --- | ---: | ---: | ---: | ---: |", *hp]
    if several:  # a single-mirror holdout's one matchup would repeat the table above
        lines += ["", "## By matchup", "", "The same on each matchup's rows, from the deciding seat's side.", "",
                  "| generation | matchup | rows | AUC | ECE | BCE |", "| --- | --- | ---: | ---: | ---: | ---: |", *per]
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


# Budget randomization (2026-11-30 directive "처리량" item 3, playout cap randomization; per deck and seat since
# 2026-12-07, budget_random): self-play only. Promotion, benchmark, gate and acceptance runs always search on the full
# budget; the holdout run drops the properties. The ratio measurement (ratio_plan) is the one exception, a run kind of
# its own that never feeds promotion.
_BUDGET_RANDOM = re.compile(r"search\.(fullBudgetP|reducedBudgetFraction)=")


def budget_random_props(props: Sequence[str]) -> List[str]:
    """The properties that turn the budget randomization on (directly, for a side, or inside agentJvmArgs)."""
    return [p for p in props if _BUDGET_RANDOM.search(p)]


def check_full_budget(runs: Sequence[Dict], what: str) -> None:
    """Refuses planned runs (promotion, benchmark, gates, acceptance) that carry budget-randomization properties,
    exploration mulligans or sideboarding properties (all self-play only)."""
    for r in runs:
        bad = budget_random_props(r.get("props", []))
        if bad:
            raise SystemExit(f"{what} run {r.get('run')}: budget randomization is for self-play only, refused: "
                             + " ".join(bad))
        bad = explore_mulligan_props(r.get("props", []))
        if bad:
            raise SystemExit(f"{what} run {r.get('run')}: exploration mulligans are for self-play only, refused: "
                             + " ".join(bad))
        bad = [p for p in r.get("props", []) if "handicapMulligan" in p or "forcedMulligans" in p]
        if bad:
            raise SystemExit(f"{what} run {r.get('run')}: handicap mulligans are a measurement, refused: " + " ".join(bad))
        bad = sideboard_props(r.get("props", []))
        if bad:
            raise SystemExit(f"{what} run {r.get('run')}: random sideboarding is for self-play only, refused: "
                             + " ".join(bad))


_EXPLORE_MULLIGAN = re.compile(r"pregame\.exploreMulligan=")


def explore_mulligan_props(props: Sequence[str]) -> List[str]:
    """The properties that turn exploration mulligans on (directly, for a side, or inside agentJvmArgs)."""
    return [p for p in props if _EXPLORE_MULLIGAN.search(p)]


def explore_mulligan_prop(lg: "League") -> List[str]:
    """The self-play exploration-mulligan property (league.json selfplay.explore_mulligan; none at 0)."""
    p = float(lg.config["selfplay"].get("explore_mulligan", 0) or 0)
    if not 0 <= p < 1:
        raise SystemExit(f"selfplay.explore_mulligan {p}: a probability in [0, 1)")
    return [f"-Dmagicdosa.pregame.exploreMulligan={p:g}"] if p > 0 else []


_SIDEBOARD = re.compile(r"magicdosa\.sideboard(\.[A-Za-z]+)?=")


def sideboard_props(props: Sequence[str]) -> List[str]:
    """The properties that set agent seats' sideboarding (directly, for a side, or inside agentJvmArgs)."""
    return [p for p in props if _SIDEBOARD.search(p)]


def sideboard_prop(lg: "League") -> List[str]:
    """The self-play sideboarding property (league.json selfplay.sideboard: random or none; none adds nothing)."""
    mode = str(lg.config["selfplay"].get("sideboard", "none") or "none")
    if mode not in ("random", "none"):
        raise SystemExit(f"selfplay.sideboard {mode!r}: random or none")
    return [f"-Dmagicdosa.sideboard={mode}"] if mode != "none" else []


def check_prior_props(lg: League, name: str, props: Sequence[str]) -> None:
    """Refuses run properties that turn the search's policy prior on (-Dmagicdosa.search.prior=policy, a side's
    -Dmagicdosa.side<X>.magicdosa.search.prior=policy, or inside agentJvmArgs) for generation `name` without a passing
    prior-health verdict."""
    if any(_PRIOR_POLICY.search(p) for p in props):
        ok, why = prior_healthy(lg, name)
        if not ok:
            raise SystemExit(f"-Dmagicdosa.search.prior=policy refused: {why}")


def h2h_label(props: Sequence[str], side: str) -> str:
    """The name HeadToHead gives side A or B of a run with these properties (HeadToHead.label): its shards folder is
    shards-<name>. forge-ai / forge-ai-flatmc, random, network, or x<budget multiplier> for a searching side; when both
    sides get the same name, -A / -B follow it."""
    def one(s: str, multiplier: str) -> str:
        val = {}
        for p in props:
            if p.startswith("-D") and "=" in p:
                k, v = p[2:].split("=", 1)
                val[k] = v
        policy = val.get(f"magicdosa.agentPolicy{s}", val.get("magicdosa.agentPolicy", "random"))
        if policy == "forge-ai":
            return "forge-ai-flatmc" if val.get(f"magicdosa.flatMonteCarlo{s}") == "true" else "forge-ai"
        if policy in ("random", "network"):
            return policy
        return "x" + val.get(f"magicdosa.agentBudgetMultiplier{s}", multiplier)
    a, b = one("A", "1"), one("B", "4")
    return (a if side == "A" else b) + (f"-{side}" if a == b else "")


def entropy_shards(lg: League, name: str, plan: Sequence[Dict]) -> List[str]:
    """Shards of generation `name` (side B, HeadToHead's shards-<h2h_label> folder of that side) in the prior-health
    entropy runs of a gen0_runs plan. Crashed, unfinished and repro folders never count (finetune.not_training_data).
    (Until 12-07 this looked for shards-<name>, a folder HeadToHead never writes: the search side's is shards-x1.)"""
    want = set(lg.config["gen0_acceptance"]["prior_health"].get("entropy_runs", []))
    out = []
    for p in plan:
        if p["accept"] in want and Path(p["dir"]).exists():
            own = "shards-" + h2h_label(p["props"], "B")
            out += [q for q in holdout_paths({"kind": "runs", "runs": [p["dir"]]}) if own in Path(q).parts]
    return out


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
        row = {"generation": name, **p["cycle"], **cell_score(results), "health": run_health(p["dir"])}
        if p.get("mix"):
            row["by_deck"] = run_by_deck(p["dir"])
        rows.append(row)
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
        if p.get("mix"):
            c["by_deck"] = run_by_deck(p["dir"])  # reported, never judged
        out["cells"][p["cell"]] = c
    for p in ps:
        if "recheck_of" in p:
            r = _cell_stats(lg, p, metrics, p["recheck_of"].split("/")[1])
            if p.get("mix"):
                r["by_deck"] = run_by_deck(p["dir"])
            out["cells"][p["recheck_of"]]["recheck"] = r
    # per-deck reference cells: kept apart from "cells" (no alarms, no rechecks, no judgement)
    out["deck_cells"] = {p["deck_cell"]: _cell_stats(lg, p, metrics, "net-argmax") for p in ps if "deck_cell" in p}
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


def cross_entropy(t: np.ndarray, p: np.ndarray, mask: np.ndarray, eps: float = 1e-12) -> np.ndarray:
    """CE(t, p) per row over the masked candidates."""
    return -np.where(mask & (t > 0), t * np.log(np.maximum(np.where(mask, p, 1.0), eps)), 0.0).sum(-1)


def policy_stats(new: np.ndarray, ref: Optional[np.ndarray], mask: np.ndarray, dtype: np.ndarray,
                 trained: Optional[np.ndarray] = None, target: Optional[np.ndarray] = None,
                 has_target: Optional[np.ndarray] = None, ref_excess: bool = False) -> Dict:
    """Per decision type over rows with 2+ candidates: mean policy entropy of new and reference, mean KL(ref || new).
    Only decision types the play policy learns count (not shards.NOT_PLAY_POLICY: mulligan, bottom cards, play/draw
    and sideboard get no policy loss, so their output is whatever the shared head gives), and, when `trained` is
    given, only the rows the policy trains on (policy_trained_rows).

    With `target` (the training-target distribution per row, holdout_targets) and `has_target`: on those of the rows
    with a target, the target entropy, CE(target, new), excess = CE - H(target), the uniform policy's excess
    (log n - H(target)) and excess_share = excess / uniform excess; with `ref_excess` also the reference's CE and
    excess on the same rows (only when both generations trained on the same kind of target)."""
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
        if target is not None:
            st = s & np.asarray(has_target, bool)
            r["target_rows"] = int(st.sum())
            if st.any():
                t, m = target[st], mask[st]
                h_t = float(entropy(t, m).mean())
                ce = float(cross_entropy(t, new[st], m).mean())
                uni = float(np.log(m.sum(-1)).mean()) - h_t
                r.update(target_entropy=h_t, ce=ce, excess=ce - h_t, uniform_excess=uni,
                         excess_share=(ce - h_t) / uni if uni > 0 else float("nan"))
                if ref is not None and ref_excess:
                    ce_ref = float(cross_entropy(t, ref[st], m).mean())
                    r.update(ce_ref=ce_ref, excess_ref=ce_ref - h_t)
        out[str(int(d))] = r
    return out


def policy_trained_rows(table) -> np.ndarray:
    """Holdout rows of the population the policy trains on: decided by the model with a completed search, of a
    decision type the play policy learns (shards.policy_target_rows plus search_status completed)."""
    from . import shards
    return shards.policy_target_rows(table) & (table.column("search_status").to_numpy() == shards.STATUS_COMPLETED)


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


def holdout_targets(tables, target: Dict) -> tuple:
    """The training target per holdout row, in policy_outputs' row order and width: the target distribution and
    whether the row has one (finetune.batch under `target`, e.g. finetune.completed_q_target)."""
    from . import finetune
    from .diag import _batches
    width = max((int(t.column("cand_kind").combine_chunks().value_lengths().to_numpy().max()) for t in tables
                 if t.num_rows), default=1)
    dists, has = [], []
    for t, rows, _x in _batches(tables):
        y = finetune.batch(t, rows, target=target)["targets"]
        pt = y["policy_target"]
        pad = width - pt.shape[1]
        if pad > 0:
            pt = np.pad(pt, ((0, 0), (0, pad)))
        dists.append(pt[:, :width].astype(np.float64))
        has.append(np.asarray(y["policy_mask"], bool))
    return np.concatenate(dists), np.concatenate(has)


def policy_target_of(checkpoint: str | Path) -> str:
    """The kind of policy target a checkpoint learned: its recorded `policy_target` (finetune, 2026-12-08); else a
    finetune checkpoint (it has `epoch` and `init`) took finetune's default, completed-q, as every league generation
    does; else "imitation" (pretrain on imitation shards: one Forge AI move per decision)."""
    import torch
    ck = torch.load(str(checkpoint), map_location="cpu", weights_only=False)
    pt = ck.get("policy_target")
    if pt:
        return pt["kind"] if isinstance(pt, dict) else str(pt)
    return "completed-q" if "epoch" in ck and "init" in ck else "imitation"


def generation_policy_target(lg: "League", name: str) -> str:
    """meta.json `policy_target` if a person or register recorded one, else the checkpoint's (policy_target_of)."""
    f = lg.gen_dir(name) / "meta.json"
    meta = json.loads(f.read_text(encoding="utf-8")) if f.exists() else {}
    return meta.get("policy_target") or policy_target_of(lg.model(name, "pt"))


def holdout_target_spec(lg: "League") -> Dict:
    """The completed-Q target the league's generations train on (finetune defaults and league generation q_floor)."""
    from . import finetune
    return finetune.completed_q_target(q_floor=lg.config.get("generation", {}).get("q_floor"))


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

    small, small_ratio = a.get("behaviour_worse_small"), a.get("behaviour_worse_ratio_small", 1.5)
    for col, lim in a["behaviour_worse"].items():
        if col not in nb or col not in ob:
            continue
        rise = nb[col] - ob[col]
        if rise >= lim:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (worse by {lim:g}+ points)")
        elif small is not None and rise >= small and (ob[col] <= 0 or nb[col] >= small_ratio * ob[col] - 1e-9):
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (worse by {small:g}+ points and "
                        f"{small_ratio:g}x or more of the champion's rate)")
    for col, lim in a["behaviour_either"].items():
        if col in nb and col in ob and abs(nb[col] - ob[col]) >= lim:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (changed by {lim:g}+ points)",
                   either=True)
    for col, r in a.get("behaviour_worse_ratio", {}).items():
        if col in nb and col in ob and nb[col] > ob[col] and nb[col] >= ob[col] * (1 + r) - 1e-9:
            judged(col, f"behaviour {cell} {col}: {nb[col]:g} vs champion {ob[col]:g} (worse by {100 * r:g}%+)")
    return out


def check_alarms(cfg: Dict, policy: Optional[Dict], bench: Optional[Dict], champ_bench: Optional[Dict],
                 rechecks: Optional[List[Dict]] = None, insufficient: Optional[List[str]] = None) -> List[str]:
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
        if r.get("target_rows", 0) >= a["min_rows"] and "excess_share" in r:
            if r["excess_share"] > a["excess_share_max"]:
                out.append(f"policy fit, decision type {d}: excess over the training target {r['excess']:.3f} is "
                           f"{r['excess_share']:.2f} of the uniform policy's {r['uniform_excess']:.3f} "
                           f"(> {a['excess_share_max']}, target entropy {r['target_entropy']:.3f}, "
                           f"{r['target_rows']} rows)")
            if "excess_ref" in r:
                rise = r["excess"] - r["excess_ref"]
                if rise > a["excess_change_min"] and rise > a["excess_change_ratio"] * max(r["excess_ref"], 0.0):
                    out.append(f"policy fit, decision type {d}: excess over the training target {r['excess']:.3f} vs "
                               f"reference {r['excess_ref']:.3f} (up over {100 * a['excess_change_ratio']:.0f}% and "
                               f"{a['excess_change_min']} nats, {r['target_rows']} rows)")
        if "kl_ref_new" in r:
            kls.append(r["kl_ref_new"])
    if kls and sum(kls) / len(kls) > a["kl_max"]:
        out.append(f"policy KL vs the champion: mean over {len(kls)} decision types {sum(kls) / len(kls):.3f} > {a['kl_max']}")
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


def alarms(lg: League, name: str, use_policy: bool = True, policy_fn=policy_outputs, target_fn=holdout_targets,
           kind_fn=generation_policy_target) -> Dict:
    # C1 (12-03): the reference model of the KL and fit-change alarms is the current champion, not the parent recorded at
    # registration nor the generation training started from (carry-on), so drift from the champion shows up
    ref = lg.state["champion"] or lg.gen(name).get("parent")
    notes = []
    policy = None
    by_part: Dict[str, Dict] = {}
    parts = holdout_parts(lg)
    has_ref = bool(ref and ref != name)
    kinds = {}
    if not use_policy:
        notes.append("policy entropy/KL skipped (--no-policy)")
    elif not parts:
        notes.append("policy entropy/KL skipped: no holdout shards (holdout.txt missing or empty)")
    else:
        # each holdout part on its own (2026-12-07: the Izzet holdout and the multi-deck one both raise alarms)
        from . import shards
        if not has_ref:
            notes.append("no reference generation: entropy reported, KL and excess against a reference not checked")
        # fit to the training target (2026-12-08): only for a generation trained on the completed-Q target the
        # holdout rows give; against the reference only if it trained on the same kind of target
        kinds = {g: kind_fn(lg, g) for g in ([name, ref] if has_ref else [name])}
        spec = holdout_target_spec(lg)
        fit = kinds[name] == spec["kind"]
        ref_fit = fit and has_ref and kinds[ref] == kinds[name]
        if not fit:
            notes.append(f"policy fit to the training target not checked: {name} trained on {kinds[name]}, the "
                         f"holdout target is {spec['kind']}")
        elif has_ref and not ref_fit:
            notes.append(f"excess against {ref} not compared: {ref} trained on {kinds[ref]}, {name} on {kinds[name]}")
        for label, paths in parts:
            tables = [shards.read_shard(p, holdout_protocols(lg)) for p in paths]
            p_new, mask, dtype, *rest = policy_fn(lg.model(name, "pt"), tables)
            trained = rest[0] if rest else None
            p_ref = None
            w = p_new.shape[1]
            if has_ref:
                p_ref, mask_ref, *_ = policy_fn(lg.model(ref, "pt"), tables)
                w = min(w, p_ref.shape[1])
                p_ref = p_ref[:, :w]
            tgt, has_t = target_fn(tables, spec) if fit else (None, None)
            if tgt is not None:
                w = min(w, tgt.shape[1])
                tgt = tgt[:, :w]
                p_ref = p_ref[:, :w] if p_ref is not None else None
            p_new, mask = p_new[:, :w], mask[:, :w]
            by_part[label] = policy_stats(p_new, p_ref, mask, dtype, trained, tgt, has_t, ref_fit)
        policy = by_part[parts[0][0]]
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
    insufficient: List[str] = []
    if len(by_part) > 1:
        triggered = [f"holdout {label}: {t}" for label, pol in by_part.items()
                     for t in check_alarms(lg.config, pol, None, None)]
        triggered += check_alarms(lg.config, None, bench, champ_bench, rechecks, insufficient)
    else:
        triggered = check_alarms(lg.config, policy, bench, champ_bench, rechecks, insufficient)
    if rechecks:
        notes.append("light benchmark cells with alarms wait for a full-length recheck (league-at.sh recheck, then "
                     "bench-summary and alarms again): " + ", ".join(r["cell"] for r in rechecks))
    out = {"generation": name, "time": _now(), "reference": ref, "kl_reference": ref,
           "parent": lg.gen(name).get("parent"),
           "train_start": (lg.gen(name).get("train_start") or {}).get("generation"), "champion": champ,
           "policy_targets": kinds,
           "triggered": triggered, "insufficient_sample": insufficient, "rechecks": rechecks, "notes": notes,
           "policy": policy, **({"policy_by_holdout": by_part} if len(by_part) > 1 else {})}
    (lg.gen_dir(name) / "alarms.json").write_text(json.dumps(out, indent=1, ensure_ascii=False), encoding="utf-8")
    lg.event("alarms", name, triggered=len(out["triggered"]), rechecks=len(rechecks))
    lg.save()
    return out


# ---------------------------------------------------------------- promote / rollback

ALARM_WAIVERS = "alarm-waivers.json"


def alarm_name(text: str) -> str:
    """The name of a triggered alarm (P18: waivers are per named alarm), from its text:
    policy-flat:<type>, policy-fit-share:<type>, policy-fit-change:<type>, policy-kl, health:<cell>,
    bench-score:<cell>, behaviour:<cell>:<column>; other:<text> for anything else. An alarm raised on one holdout part
    ("holdout <label>: ...") gets "@<label>" appended."""
    part = ""
    m = re.match(r"holdout (\S+): (.*)", text, flags=re.S)
    if m:
        part, text = "@" + m.group(1), m.group(2)
    m = re.match(r"policy entropy, decision type (\w+): .*\(flattened", text)
    if m:
        return f"policy-flat:{m.group(1)}{part}"
    m = re.match(r"policy fit, decision type (\w+): .*of the uniform policy's", text)
    if m:
        return f"policy-fit-share:{m.group(1)}{part}"
    m = re.match(r"policy fit, decision type (\w+): .* vs reference", text)
    if m:
        return f"policy-fit-change:{m.group(1)}{part}"
    if text.startswith("policy KL vs the champion"):
        return "policy-kl" + part
    m = re.match(r"run health, benchmark (\S+?)( recheck)?:", text)
    if m:
        return f"health:{m.group(1)}"
    m = re.match(r"benchmark (\S+): match score", text)
    if m:
        return f"bench-score:{m.group(1)}"
    m = re.match(r"behaviour (\S+) (.+?): ", text)
    if m:
        return f"behaviour:{m.group(1)}:{m.group(2)}"
    return "other:" + text


def _gen_index(lg: League, name: str) -> Optional[int]:
    """Position of a generation in the league state (generations are listed in the order they were registered)."""
    names = list(lg.state["generations"])
    return names.index(name) if name in names else None


def alarm_waivers(lg: League) -> List[Dict]:
    """The user's alarm waivers (P18, user decision 12-03 "경보 면제"): <root>/alarm-waivers.json, written by the user
    ahead of time, a list of {"alarm": <name or fnmatch pattern of alarm_name>, "reason": ..., "from": "<generation>",
    "to": "<generation>"} (generation names; the range follows registration order, both ends included; "to" may be
    left out for no end). A name not registered yet is fine (waivers are written ahead): a "from" not registered
    covers nothing yet, a "to" not registered leaves the end open. Entries without an alarm, a reason or a
    from-generation are refused: a waiver must say what it waives, why and from when."""
    f = lg.root / ALARM_WAIVERS
    if not f.exists():
        return []
    out = json.loads(f.read_text(encoding="utf-8"))
    for w in out:
        if not (w.get("alarm") and str(w.get("reason", "")).strip() and str(w.get("from", "")).strip()):
            raise SystemExit(f"{f}: a waiver needs alarm, reason and from (a generation name): {w}")
    return out


def waiver_for(lg: League, waivers: List[Dict], alarm: str, gen: str) -> Optional[Dict]:
    """The first waiver that covers this named alarm for this generation."""
    import fnmatch
    n = _gen_index(lg, gen)
    for w in waivers:
        lo = _gen_index(lg, w["from"])
        hi = _gen_index(lg, w["to"]) if w.get("to") else None
        if n is None or lo is None or n < lo or (hi is not None and n > hi):
            continue
        if fnmatch.fnmatchcase(alarm, w["alarm"]):
            return w
    return None


def benchmark_missing(lg: League, name: str, champ: Optional[str], al: Optional[Dict]) -> List[str]:
    """Why the win-rate and behaviour alarms could not be judged for `name` (empty when they were): no benchmark.json of
    the generation, none of the champion to compare with (no champion at all is the first generation: nothing to
    compare), or the alarms.json notes say they were not checked."""
    out = []
    if not (lg.gen_dir(name) / "benchmark.json").exists():
        out.append(f"{name} has no benchmark.json")
    if champ and champ != name and not (lg.gen_dir(champ) / "benchmark.json").exists():
        out.append(f"champion {champ} has no benchmark.json")
    for n in (al or {}).get("notes", []):
        if "win-rate and behaviour alarms not checked" in n and not out:
            out.append(n)
    return out


def promote(lg: League, name: str, results: list, excluded: Optional[Dict] = None, health: Optional[Dict] = None,
            accept_health: Optional[str] = None, accept_value_target: Optional[str] = None,
            by_deck: Optional[Dict] = None) -> Dict:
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
    if by_deck is not None:  # mixed promotion (mode "all"): reported per deck pair, judged on the one mixed score
        decision["by_deck"] = by_deck
    vt_problem = check_value_target(lg, name, champ, accept_value_target)
    if vt_problem:
        g["status"] = "held"
        decision.update(outcome="held", reason=vt_problem)
        return _record(lg, name, decision, event="held")
    if accept_value_target:
        decision["value_target_accepted"] = accept_value_target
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
    # 2026-12-17 (user decision "1세대 후속 조치"): a promotion needs the win-rate and behaviour checks. Without the
    # generation's benchmark.json, or the champion's to compare with, `league alarms` could not run them (its notes say
    # so): the verdict is held unless the user's waiver file has a `benchmark-missing` entry for this generation.
    missing = benchmark_missing(lg, name, champ, al)
    if missing:
        w = waiver_for(lg, waivers, "benchmark-missing", name)
        if w:
            waived.append({"alarm": "benchmark-missing", "text": "; ".join(missing), "reason": w["reason"], "waiver": w})
        else:
            g["status"] = "held"
            decision.update(outcome="held", reason=why + "; win-rate and behaviour alarms not checked ("
                            + "; ".join(missing) + "): run the benchmark and `league alarms`, or the user waives "
                            "`benchmark-missing` in " + ALARM_WAIVERS)
            return _record(lg, name, decision, event="held")
    for t in (al or {}).get("triggered", []):
        n = alarm_name(t)
        w = waiver_for(lg, waivers, n, name)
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
    decision["prior_health"] = inherit_prior_health(lg, name, champ)
    return _record(lg, name, decision, event="promoted", previous=champ)


def inherit_prior_health(lg: League, name: str, previous: Optional[str]) -> Dict:
    """Prior health of a promoted generation (coordinator / user decision 2026-12-05, option a): it inherits the
    previous champion's passing prior-health verdict only if its own alarms-policy check passed (policy_healthy: a
    policy check ran and no policy alarm triggered, accepted alarms included). Written to
    generations/<name>/prior-health.json with the source generation and the alarms result, and logged as an event
    (prior-health-inherited / prior-health-not-inherited). A generation with its own verdict keeps it."""
    f = lg.gen_dir(name) / "prior-health.json"
    if f.exists():
        own = json.loads(f.read_text(encoding="utf-8"))
        return {"inherited": False, "reason": "own verdict", "passed": own.get("passed")}
    prev_ok, prev_why = prior_healthy(lg, previous) if previous else (False, "no previous champion")
    pol_ok, pol_why = policy_healthy(lg, name)
    af = lg.gen_dir(name) / "alarms.json"
    al = json.loads(af.read_text(encoding="utf-8")) if af.exists() else {}
    alarms = {"policy_check": bool(al.get("policy")), "result": pol_why,
              "policy_triggered": [t for t in al.get("triggered", []) if t.startswith("policy")]}
    if prev_ok and pol_ok:
        ph = {"generation": name, "time": _now(), "passed": True, "inherited_from": previous,
              "source_verdict": prev_why, "alarms": alarms}
        f.write_text(json.dumps(ph, indent=1, ensure_ascii=False), encoding="utf-8")
        lg.event("prior-health-inherited", name, source=previous, alarms=pol_why)
        return {"inherited": True, "source": previous, "alarms": alarms}
    reason = "; ".join(w for ok, w in ((prev_ok, f"{previous}: {prev_why}"), (pol_ok, f"alarms-policy: {pol_why}"))
                       if not ok)
    lg.event("prior-health-not-inherited", name, source=previous, reason=reason)
    return {"inherited": False, "source": previous, "reason": reason, "alarms": alarms}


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
    s.add_argument("--label", help="name of this holdout part (the alarms check each part on its own)")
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
            s.add_argument("--accept-value-target",
                           help="reason to promote over a champion whose value head learned another value target")
    for c in ("ratio-plan", "ratio-summary"):
        s = sub.add_parser(c, help="budget-randomization ratio measurement of a deck (docs/league.md)")
        s.add_argument("root"); s.add_argument("deck"); s.add_argument("--model")
        s.add_argument("--runs", default="E:/magicdosa-runs/league-runs")
    s = sub.add_parser("budget-status", help="decks whose budget randomization is on, and their p / f")
    s.add_argument("root")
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
    s = sub.add_parser("pregame-metrics", help="mulligan metrics of a generation -> pregame.json, pregame-trend.md "
                                               "(observation only, magicdosa.pregame_metrics)")
    s.add_argument("root"); s.add_argument("name")
    s.add_argument("--start-values", action="store_true", help="the value head on the holdout's start positions")
    s.add_argument("--calibration", help="agent-core PregameCalibration TSV of this generation's model")
    s.add_argument("--play", nargs="*", default=[], help="run folders of this generation's own games (shards)")
    s.add_argument("--threads", type=int, default=4)
    s = sub.add_parser("rollback"); s.add_argument("root"); s.add_argument("--to"); s.add_argument("--reason", required=True)
    s = sub.add_parser("status"); s.add_argument("root")
    a = ap.parse_args(argv)
    if a.cmd == "init":
        init(a.root, a.holdout_from, a.holdout_shards)
        print(f"league at {a.root}")
        return
    lg = League(a.root)
    if a.cmd == "holdout-add":
        print(f"{holdout_add(lg, a.runs, a.seed_range, a.reason, a.label)} shards added to the holdout")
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
    elif a.cmd == "ratio-plan":  # tab-separated as `plan`
        for p in ratio_plan(lg, a.deck, a.runs, a.model):
            print("	".join([p["dir"], str(p["seed"]), p["kind"], p["prefix"], p["label"], p["notes"],
                             " ".join(p["props"])]))
    elif a.cmd == "ratio-summary":
        print(ratio_table(ratio_summary(lg, a.deck, a.runs, a.model)))
    elif a.cmd == "budget-status":
        on = budget_on(lg)
        for deck in lg.config["budget_random"]["decks"]:
            pf = deck_settings(lg, deck)
            print(f"{deck}: {'on' if deck in on else 'off'}"
                  f"{'' if pf is None else f', p {pf[0]:g} f {pf[1]:g}'}")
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
    elif a.cmd == "pregame-metrics":
        if a.start_values and holdout_shards(lg):  # torch only for the value head (--play and --calibration need none)
            from .pretrain import _setup_threads
            _setup_threads(a.threads)
        d = pregame_metrics(lg, a.name, start_values=a.start_values, calibration=a.calibration, play=a.play)
        print(json.dumps({k: (v.get("ece") if k == "start_values" else v.get("agree") if k == "calibration"
                              else v.get("games")) for k, v in d.items() if isinstance(v, dict)}))
    elif a.cmd == "promote":
        p = [x for x in plan(lg, a.name, a.runs) if is_promotion_run(x)]
        if not p:
            raise SystemExit("no champion to play against (register with --bootstrap)")
        if a.accept_alarms is not None:
            raise SystemExit("--accept-alarms was removed (P18, user decision 12-03): only the user waives, one named "
                             f"alarm at a time, in {lg.root / ALARM_WAIVERS} (alarm, reason, from/to generation)")
        results, excluded = run_results(lg, p[0]["dir"])
        d = promote(lg, a.name, results, excluded=excluded, health=run_health(p[0]["dir"]),
                    accept_health=a.accept_health, accept_value_target=a.accept_value_target,
                    by_deck=run_by_deck(p[0]["dir"]) if p[0].get("mix") else None)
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
