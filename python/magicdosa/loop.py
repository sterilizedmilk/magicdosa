"""Phase-4 generation loop: one generation end to end, resumable at every step (coordinator task 2026-11-29).

    python -m magicdosa.loop run <league root> [--gen <name>] [--dry-run] [--until <step>]
    python -m magicdosa.loop status <league root>
    python -m magicdosa.loop holdout <league root> [--dry-run]     # once, before the first generation
    python -m magicdosa.loop holdout-decks <league root> [--dry-run]  # once, at the switch to mode all (or automatic)

Steps, in order (STEPS). Each writes its completion to <root>/loop/<gen>/state.json, so a rerun after a crash or a
stop skips the finished ones and redoes the interrupted one (game runs resume chunk by chunk / unit by unit, since
finished units keep their summary.txt). A file <root>/STOP halts the loop at the next step boundary (league-at.sh also
stops starting chunks). --dry-run prints every command the remaining steps would run and changes nothing.

  selfplay        the champion against itself, search 1x, Gumbel noise on (league.json selfplay.props; horizon and
                  combat leaf are agent-core defaults, direction A1), `generation.games` games on a fresh seed block
  collect         records the self-play run under the champion (league add-selfplay): the sliding buffer
  input-coverage  agent-core's InputCoverage on the self-play logs: request fields that reach no network input
                  (design 관측·행동 "망 입력 목록", checked every generation); <train dir>/input-coverage.txt, the
                  count of unexpected unread fields in the state (a review item, not a stop)
  train           finetune --league-config (generation.*) over `league buffer`, holdout excluded, from the champion
  export          ONNX of best.pt
  register        league register (model, ONNX, split, training log, buffer runs, seeds, build)
  alarms-policy   league alarms on the holdout (entropy, KL) before any game of the new generation, then league
                  value-trend (holdout value AUC / ECE per own-turn bucket, value-trend.md; observation only)
  promotion-run   league-at.sh promote: SPRT match against the champion (NO_DECIDE: runs only)
  benchmark-runs  league-at.sh bench: the fixed benchmark cells
  bench-summary   league bench-summary (match scores, BehaviorMetrics rows)
  alarms          league alarms again, now with the benchmark (behaviour, win rate) against the champion's
  bench-recheck   light benchmark cells whose alarms wait for a recheck (alarms.json "rechecks"): league-at.sh
                  recheck (full-length cells on fresh seeds), bench-summary and alarms again (skipped when none)
  promote         league promote: SPRT verdict + alarms -> promoted / rejected / held
  cycle           every cycle.every generations: league-at.sh cycle + league cycle-summary (skipped otherwise)
  report          league_report: progress.md / progress.html

Settings: league.json "loop" (defaults in DEFAULT_LOOP). Parallelism: loop.parallel.mode "processes" (one game per
JVM: `workers` runner JVMs for self-play, SPRT_WORKERS chunk JVMs for league runs) or "threads" (one runner JVM
playing `threads` matches at once, -Dmagicdosa.h2hThreads=N, for the Forge 2.0.17 branch).
"""
from __future__ import annotations

import argparse
import datetime as _dt
import json
import math
import os
import random
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence

from . import curse, league

STEPS = ["selfplay", "search-health", "collect", "input-coverage", "train", "export", "register", "alarms-policy", "promotion-run", "benchmark-runs",
         "bench-summary", "alarms", "bench-recheck", "promote", "cycle", "report"]

DEFAULT_LOOP: Dict = {
    "build": None,  # frozen build hash under <chain_dir>/builds (freeze-build.sh); required for game steps
    "chain_dir": "E:/magicdosa-runs/chain",
    # folder of the league-at.sh the league runs use, with its sprt-gate.sh and helper scripts beside it (a frozen copy of
    # scripts/chain, so a run keeps its scripts while the shared chain_dir moves on); None: chain_dir. Builds and
    # cp-template.txt stay in chain_dir.
    "chain_scripts": None,
    "forge_gui": "E:/workspace/magicdosa/forge/forge-gui",
    "java": "E:/jdk/jdk17/bin/java",
    # league-at.sh runs under this bash. None (default): Git Bash (on Windows a plain "bash" is WSL's System32 bash,
    # which cannot read Windows paths: gen1 12-03 exit 127; audit-python P17); a path or a name on PATH when set
    "bash": None,
    "python": sys.executable,
    "decks": "E:/workspace/magicdosa/decks",
    "deck": "IzzetProwess.dck",
    # Self-play matchups (user decision 2026-12-07: the four decks enter self-play together, one shared network;
    # design 학습·평가: matchups tracked apart and sampled in balance). Defaults and checks: league.MATCHUPS_DEFAULT /
    # league.matchup_config (promotion, champion cells and the cycle check read the same settings). mode "single": the
    # mirror of `deck` (the default until the coordinator turns "all" on). mode "all": every matchup of `decks` with a
    # weight above 0 (weights by "<deck>|<deck>" in name order, default 1 = equal, changed by hand only), each getting
    # its weight's share of `games` (1,000) self-play games, each cross pair half with either deck in seat 0;
    # league.matchup_layout lays them out on the seed block reproducibly. Switching to "all" first plays the
    # multi-deck holdout (make_multideck_holdout: every matchup, `holdout_games` games each, full budget) and adds it
    # with holdout-add; the Izzet holdout stays. `one_jvm` (threads mode): one HeadToHead JVM plays all matchups of a
    # budget setting through -Dmagicdosa.h2hSchedule, its lanes busy until the end, instead of one small unit per
    # seated matchup.
    "selfplay_matchups": {**league.MATCHUPS_DEFAULT, "one_jvm": True, "units": 1},
    "selfplay_dir": "E:/magicdosa-runs/league-selfplay",
    "train_dir": "E:/magicdosa-runs/league-train",
    "runs": "E:/magicdosa-runs/league-runs",
    # leak audit L3 (2026-11-30): every unit records its seed range here and fails if another run used one of them
    "seed_ledger": "E:/magicdosa-runs/seed-ledger.tsv",
    "metrics": "E:/magicdosa-runs/metrics",
    "name_format": "gen{n}",
    "games_per_match": 2.4,   # Bo3 average, sizes the self-play match count
    "parallel": {"mode": "processes", "workers": 5, "threads": 8},
    "runner_xmx": "1g",
    "agent_xmx": "2g",
    "train_threads": 4,
    "max_unit_tries": 3,
    "require_holdout": True,  # the loop refuses to start a generation without holdout.txt shards (loop holdout)
}


def _now() -> str:
    return _dt.datetime.now().isoformat(timespec="seconds")


def heap_mb(xmx: str) -> int:
    """A -Xmx size ("4g", "2048m") in MB."""
    unit = xmx[-1].lower()
    if unit == "g":
        return int(xmx[:-1]) * 1024
    if unit == "m":
        return int(xmx[:-1])
    raise ValueError(f"heap size {xmx!r}: expected <n>g or <n>m")


class StepFailed(RuntimeError):
    pass


class Stopped(RuntimeError):
    pass


def class_int_constant(class_file: str | Path, field: str) -> Optional[int]:
    """The value of a `static final int` field of a compiled Java class (its ConstantValue attribute), read from the
    class file without a JVM. None when the field or its constant is not there."""
    import struct
    b = Path(class_file).read_bytes()
    if b[:4] != bytes.fromhex("cafebabe"):
        raise ValueError(f"{class_file}: not a class file")
    pos = 8
    (count,) = struct.unpack_from(">H", b, pos)
    pos += 2
    pool: Dict[int, object] = {}
    i = 1
    sizes = {7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while i < count:
        tag = b[pos]
        pos += 1
        if tag == 1:
            (n,) = struct.unpack_from(">H", b, pos)
            pool[i] = b[pos + 2:pos + 2 + n].decode("utf-8", "replace")
            pos += 2 + n
        elif tag == 3:
            pool[i] = struct.unpack_from(">i", b, pos)[0]
            pos += 4
        elif tag == 4:
            pos += 4
        elif tag in (5, 6):
            pos += 8
            i += 1                      # longs and doubles take two pool slots
        else:
            pos += sizes[tag]
        i += 1
    pos += 6                            # access flags, this class, super class
    (n_if,) = struct.unpack_from(">H", b, pos)
    pos += 2 + 2 * n_if
    (n_fields,) = struct.unpack_from(">H", b, pos)
    pos += 2
    for _ in range(n_fields):
        _flags, name, _desc, n_attr = struct.unpack_from(">HHHH", b, pos)
        pos += 8
        for _ in range(n_attr):
            aname, alen = struct.unpack_from(">HI", b, pos)
            if pool.get(name) == field and pool.get(aname) == "ConstantValue":
                value = pool.get(struct.unpack_from(">H", b, pos + 6)[0])
                return value if isinstance(value, int) else None
            pos += 6 + alen
    return None


GIT_BASH = ("C:/Program Files/Git/bin/bash.exe", "C:/Program Files/Git/usr/bin/bash.exe",
            "C:/Program Files (x86)/Git/bin/bash.exe")


def _wsl_bash(path: str) -> bool:
    p = path.replace("\\", "/").lower()
    return os.name == "nt" and ("/system32/" in p or "/windowsapps/" in p)


def resolve_bash(configured: Optional[str]) -> str:
    """The bash that runs league-at.sh (audit-python P17): loop.bash when set (a path, or a name on PATH), else Git
    Bash (Windows: the usual install paths, then next to git on PATH; elsewhere bash on PATH). WSL's bash
    (System32, WindowsApps) is refused: it cannot read the Windows paths league-at.sh is given. StepFailed when
    nothing usable is found, naming what was tried."""
    tried = []
    if configured:
        found = configured if Path(configured).is_file() else shutil.which(configured)
        if found and not _wsl_bash(found):
            return found
        raise StepFailed(f"league.json loop.bash {configured!r}: " + (f"{found} is WSL's bash" if found else
                         "not found") + "; set it to Git Bash's bash.exe (C:/Program Files/Git/bin/bash.exe)")
    if os.name == "nt":
        cands = list(GIT_BASH)
        git = shutil.which("git")
        if git:
            root = Path(git).resolve().parent.parent
            cands += [str(root / "bin" / "bash.exe"), str(root / "usr" / "bin" / "bash.exe")]
        for c in cands:
            tried.append(c)
            if Path(c).is_file():
                return c
    else:
        found = shutil.which("bash")
        if found:
            return found
        tried.append("bash on PATH")
    raise StepFailed("no Git Bash found for league-at.sh (tried " + ", ".join(tried) + "); install Git for Windows or "
                     "set league.json loop.bash to its bash.exe")


# ---------------------------------------------------------------- command execution

class Executor:
    """Runs commands (argv lists). Jobs started together run in parallel; each writes to its own log file."""

    def run(self, jobs: List[Dict]) -> List[int]:
        procs = []
        for j in jobs:
            Path(j["log"]).parent.mkdir(parents=True, exist_ok=True)
            f = open(j["log"], "a", encoding="utf-8")
            f.write(f"# {_now()} {' '.join(map(shlex.quote, j['argv']))}\n")
            f.flush()
            env = {**os.environ, **j.get("env", {})}
            procs.append((subprocess.Popen(j["argv"], cwd=j.get("cwd"), stdout=f, stderr=subprocess.STDOUT, env=env), f))
        codes = []
        for p, f in procs:
            codes.append(p.wait())
            f.close()
        return codes


class DryRun(Executor):
    def __init__(self, out=None):
        self.out = out or sys.stdout
        self.jobs: List[Dict] = []

    def run(self, jobs: List[Dict]) -> List[int]:
        for j in jobs:
            env = " ".join(f"{k}={v}" for k, v in j.get("env", {}).items())
            cwd = f"(cd {j['cwd']}) " if j.get("cwd") else ""
            print(f"  {cwd}{env + ' ' if env else ''}{' '.join(map(shlex.quote, j['argv']))}", file=self.out)
            self.jobs.append(j)
        return [0] * len(jobs)


# ---------------------------------------------------------------- the loop

class Loop:
    def __init__(self, root: str | Path, gen: Optional[str] = None, executor: Optional[Executor] = None,
                 dry_run: bool = False, accept_selfplay: Optional[str] = None,
                 accept_search_health: Optional[str] = None):
        self.accept_selfplay = accept_selfplay
        self.accept_search_health = accept_search_health
        self.lg = league.League(root)
        self.root = self.lg.root
        self.cfg = league._merge(DEFAULT_LOOP, self.lg.config.get("loop", {}))
        self.ex = executor or (DryRun() if dry_run else Executor())
        self.dry = dry_run
        self.gen = gen or self._current_or_next()
        # without --gen an unfinished generation is never resumed (it may have been stopped with --until on purpose)
        sf = self.root / "loop" / self.gen / "state.json"
        self.unnamed_resume = gen is None and sf.exists()
        self.dir = self.root / "loop" / self.gen
        sf = self.dir / "state.json"
        self.state = json.loads(sf.read_text(encoding="utf-8")) if sf.exists() else {
            "generation": self.gen, "champion": self.lg.state["champion"], "steps": {}, "started": _now()}

    # state
    def _current_or_next(self) -> str:
        base = self.root / "loop"
        if base.exists():
            for d in sorted(base.iterdir()):
                f = d / "state.json"
                if f.exists() and not json.loads(f.read_text(encoding="utf-8")).get("finished"):
                    return d.name
        n = len(self.lg.state["generations"])
        while True:
            name = self.cfg["name_format"].format(n=n)
            if name not in self.lg.state["generations"]:
                return name
            n += 1

    def save(self) -> None:
        if self.dry:
            return
        self.dir.mkdir(parents=True, exist_ok=True)
        tmp = self.dir / "state.json.tmp"
        tmp.write_text(json.dumps(self.state, indent=1, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.dir / "state.json")

    def done(self, step: str) -> bool:
        return step in self.state["steps"]

    def mark(self, step: str, **detail) -> None:
        self.state["steps"][step] = {"done": _now(), **detail}
        self.save()

    def stopped(self) -> bool:
        return (self.root / "STOP").exists()

    @property
    def champion(self) -> str:
        return self.state["champion"]

    def selfplay_player(self) -> str:
        """The generation whose model plays the self-play games: league.json selfplay.model_gen when set (a registered
        generation, user 12-15: round 2 plays the interim model without promoting it), else the champion. Training
        init, the holdouts, the promotion opponent and the champion stay as they are."""
        name = self.lg.config["selfplay"].get("model_gen")
        if not name:
            return self.champion
        if name not in self.lg.state["generations"]:
            raise StepFailed(f"league.json selfplay.model_gen {name!r} is not a registered generation "
                             f"(registered: {', '.join(sorted(self.lg.state['generations']))})")
        return name

    # paths
    def selfplay_dir(self) -> Path:
        return Path(self.cfg["selfplay_dir"]) / self.gen

    def train_dir(self) -> Path:
        return Path(self.cfg["train_dir"]) / self.gen

    def log(self, name: str) -> str:
        return str(self.dir / "logs" / f"{name}.log")

    def py(self, *args: str, log: str) -> Dict:
        return {"argv": [self.cfg["python"], *args], "log": self.log(log)}

    def classpath(self) -> str:
        b = self.cfg["build"]
        if not b:
            raise StepFailed("league.json loop.build (a frozen build hash) is not set")
        tpl = (Path(self.cfg["chain_dir"]) / "cp-template.txt")
        text = tpl.read_text(encoding="utf-8").strip() if tpl.exists() else "__CLASSES__"
        return text.replace("__CLASSES__", str(Path(self.cfg["chain_dir"]) / "builds" / b).replace("/", "\\"))

    def check_protocol(self) -> None:
        """N1 (audit-python): this Python package and the frozen build must speak the same protocol. Compares
        versions.PROTOCOL_VERSION with the build's Versions.PROTOCOL (read from its Versions.class) and refuses on a
        mismatch, or when the build is not there."""
        from . import versions
        b = self.cfg["build"]
        if not b:
            raise StepFailed("league.json loop.build (a frozen build hash) is not set")
        f = Path(self.cfg["chain_dir"]) / "builds" / str(b) / "protocol" / "target" / "classes" / "magicdosa" /             "protocol" / "Versions.class"
        if not f.is_file():
            raise StepFailed(f"frozen build {b}: no {f} (freeze-build.sh, or set league.json loop.build)")
        java = class_int_constant(f, "PROTOCOL")
        if java != versions.PROTOCOL_VERSION:
            raise StepFailed(f"protocol mismatch: build {b} has Versions.PROTOCOL {java}, this Python package "
                             f"versions.PROTOCOL_VERSION {versions.PROTOCOL_VERSION}; freeze the code of the build's "
                             f"commit (freeze-code.sh) or point loop.build at a build of this code")

    # run
    def run(self, until: Optional[str] = None) -> str:
        """Runs the remaining steps; returns "finished", "stopped" or the step it stopped before (--until)."""
        if self.unnamed_resume:
            raise StepFailed(f"generation {self.gen} is unfinished: pass --gen {self.gen} to resume it, "
                             "or --gen <name> to start another")
        self.check_protocol()
        if self.lg.state["champion"] is None:
            raise StepFailed("the league has no champion: register the first generation with --bootstrap")
        now = self.lg.state["champion"]
        if not self.done("promote") and now not in (self.champion, self.gen):  # self.gen: promoted, not yet marked
            # one champion per generation (S7): self-play, the training init and the buffer entry use the one this
            # generation started with, while the promotion run and the champion cells would play the current one
            raise StepFailed(f"{self.gen} started with champion {self.champion}, the league's champion is now {now} "
                             f"(rollback?); finish nothing of it: start a new generation (--gen <new name>) and "
                             f"leave {self.dir} as it is")
        if self.cfg.get("require_holdout", True) and not league.holdout_shards(self.lg) and not self.dry:
            raise StepFailed("no holdout: play the dedicated holdout run first (python -m magicdosa.loop holdout "
                             f"{self.root})")
        self.save()
        for step in STEPS:
            if self.done(step):
                continue
            if until and STEPS.index(step) > STEPS.index(until):
                return step
            if self.stopped():
                print(f"{self.gen}: STOP file, halted before {step}")
                return "stopped"
            print(f"{self.gen}: {step}")
            getattr(self, "step_" + step.replace("-", "_"))()
        if not self.dry:
            self.state["finished"] = _now()
            self.save()
        return "finished"

    def _run(self, jobs: List[Dict], what: str) -> None:
        codes = self.ex.run(jobs)
        bad = [j["log"] for j, c in zip(jobs, codes) if c != 0]
        if bad:
            raise StepFailed(f"{what}: exit codes {codes}; logs {bad}")

    # ---------------- self-play
    def matchups(self) -> Dict:
        try:
            return {**league.matchup_config(self.lg), "one_jvm": self.cfg["selfplay_matchups"].get("one_jvm", True)}
        except ValueError as e:
            raise StepFailed(str(e))

    def selfplay_plan(self) -> Dict:
        mu = self.matchups()
        games = self.lg.config["generation"]["games"] if mu["mode"] == "single" else int(mu["games"])
        plan = self.play_plan(games, f"selfplay-{self.gen}", self.selfplay_dir(), f"s{self.gen}-",
                              player=self.selfplay_player())
        if mu["mode"] == "single":
            if curse.on(self.lg):
                raise StepFailed("league.json selfplay.curse is on, but the self-play plays one deck (mode single)")
            return plan
        return self.multi_deck(plan, list(mu["decks"]), dict(mu["weights"]), one_jvm=bool(mu["one_jvm"]),
                               curse_on=curse.on(self.lg))

    def multi_deck(self, plan: Dict, decks: List[str], weights: Dict[str, float], one_jvm: bool = True,
                   holdout: bool = False, matches: Optional[int] = None, curse_on: bool = False) -> Dict:
        """The self-play plan over every matchup of `decks` (2026-12-07), laid out on contiguous match keys of the
        seed block (league.matchup_layout). Side A sits in seat 0 for good (-Dmagicdosa.h2hFixedSeats=true), so side
        A always plays deck0 and side B deck1, and each side's own budget randomization follows its deck
        (league.seat_budget_props; none for the holdout). Processes mode: one unit per seated matchup, `workers` at a
        time. Threads mode with one_jvm: one unit per budget setting (both decks' sides alike: one unit while every
        deck is off) playing its matchups through a schedule file (-Dmagicdosa.h2hSchedule) on `threads` lanes;
        without one_jvm, the seated-matchup units one at a time, each with min(threads, its matches) lanes.
        curse_on (self-play only, never the holdout): the curse curriculum (magicdosa.curse); each unit's schedule is
        then written just before the unit plays, with the curse levels of that moment."""
        if curse_on and (holdout or not (self.cfg["parallel"]["mode"] == "threads" and one_jvm)):
            raise StepFailed("the curse curriculum needs a self-play run in threads mode with one_jvm (schedule files)")
        if len(decks) < 2:
            raise StepFailed("loop.selfplay_matchups.decks: mode 'all' needs two decks or more")
        try:
            league.check_weights(decks, weights)
        except ValueError as e:
            raise StepFailed(str(e))
        if matches is None:
            matches = math.ceil(plan["games"] / self.cfg["games_per_match"])  # play_plan's units round up per unit
        try:
            groups = league.matchup_layout(decks, weights, matches, plan["seed"])
        except ValueError as e:
            raise StepFailed(f"loop.selfplay_matchups: {e}")
        par = self.cfg["parallel"]
        shared = [p for p in plan["props"] if not league.budget_random_props([p])
                  and not p.startswith("-Dmagicdosa.h2hThreads=")]
        out = Path(plan["out"])
        units, decks_of, unit_props, first = [], {}, {}, 0
        pieces = {} if curse_on else None
        if par["mode"] == "threads" and one_jvm:
            sig = {}
            for d0, d1, _n in groups:
                sig.setdefault(self.side_budget(d0, d1, holdout), len(sig))
            groups = sorted(groups, key=lambda g: sig[self.side_budget(g[0], g[1], holdout)])  # stable: seeded order kept
            for k, budget in enumerate(sig):
                part = [g for g in groups if self.side_budget(g[0], g[1], holdout) == budget]
                first = self.mixed_units(part, budget, k, first, self.cfg["selfplay_matchups"].get("units", 1),
                                         plan["seed"], out, units, decks_of, unit_props, pieces)
            jobs = 1
        else:
            for i, (d0, d1, n) in enumerate(groups):
                name = f"u{i}-{league.deck_stem(d0)}-{league.deck_stem(d1)}"
                units.append((name, first, n))
                decks_of[name] = (d0, d1)
                unit_props[name] = self.matchup_props(d0, d1, n, holdout)
                first += n
            jobs = 1 if par["mode"] == "threads" else max(1, par["workers"])
        return {**plan, "units": units, "props": shared + ["-Dmagicdosa.h2hFixedSeats=true"], "decks": decks_of,
                "unit_props": unit_props, "matchups": {"decks": decks, "weights": weights, "holdout": holdout,
                                                       "mixed": par["mode"] == "threads" and one_jvm},
                "jobs": jobs, **({"curse": True, "pieces": pieces} if curse_on else {})}

    def mixed_units(self, groups: List, budget: tuple, part: int, first: int, chunks: int, seed: int, out: Path,
                    units: List, decks_of: Dict, unit_props: Dict, pieces: Optional[Dict] = None) -> int:
        """Appends the one-JVM units of one budget setting from match key `first`: the groups' matches shuffled (the
        lanes take contiguous match ranges, so grouped by matchup one lane would get all of the slow ones) and cut
        into `chunks` units played one after another (a unit that dies loses and replays only its share; audit 1214
        L1). Returns the next free match key. With `pieces` (the curse curriculum) a unit's schedule is not written
        here: its matches go into pieces[name] and prepare_unit writes the file just before the unit plays."""
        sched = [(d0, d1) for d0, d1, c in groups for _ in range(c)]
        random.Random(f"selfplay-schedule:{seed}:{part}").shuffle(sched)
        chunks = max(1, min(int(chunks), len(sched)))
        done = 0
        for i in range(chunks):
            piece = sched[done:len(sched) * (i + 1) // chunks]
            done += len(piece)
            name = f"u{len(units)}-mix"
            if pieces is not None:
                pieces[name] = piece
                f = str(out / f"{name}.schedule.txt")
            else:
                f = league.write_schedule(
                    out / f"{name}.schedule.txt", piece, first,
                    float(self.lg.config["selfplay"].get("handicap_share_max", 0.0))) if not self.dry \
                    else str(out / f"{name}.schedule.txt")
            units.append((name, first, len(piece)))
            decks_of[name] = groups[0][:2]
            unit_props[name] = list(budget) + [
                f"-Dmagicdosa.h2hThreads={max(1, min(self.cfg['parallel']['threads'], len(piece)))}",
                f"-Dmagicdosa.h2hSchedule={f}"] + league.h2h_costs_props(self.lg)
            first += len(piece)
        return first

    def top_up(self, plan: Dict, units: List, first: int, matches: int) -> None:
        """Extra matches of a short run, from match key `first`: in a mixed one-JVM run a shuffled schedule over all
        the matchups (not one matchup drawn for the whole unit; audit 1214 P4), else one more unit."""
        mu = plan.get("matchups")
        if not (mu and mu.get("mixed")):
            units.append((f"u{len(units)}", first, matches))
            return
        groups = league.matchup_layout(mu["decks"], mu["weights"], matches, plan["seed"] + first)
        sig = {}
        for d0, d1, n in groups:
            sig.setdefault(self.side_budget(d0, d1, mu.get("holdout", False)), []).append((d0, d1, n))
        for k, (budget, part) in enumerate(sig.items()):
            first = self.mixed_units(part, budget, first + k, first, 1, plan["seed"], Path(plan["out"]), units,
                                     plan["decks"], plan["unit_props"], plan.get("pieces"))

    def side_budget(self, d0: str, d1: str, holdout: bool = False) -> tuple:
        """Both sides' budget-randomization properties of a seated matchup (none for the holdout)."""
        if holdout:
            return ()
        return tuple(league.seat_budget_props(self.lg, "A", d0) + league.seat_budget_props(self.lg, "B", d1))

    def matchup_props(self, d0: str, d1: str, matches: int, holdout: bool = False) -> List[str]:
        """A seated matchup unit's own properties: each side's budget randomization by its deck (none for the
        holdout), and its lanes in threads mode."""
        props = list(self.side_budget(d0, d1, holdout))
        par = self.cfg["parallel"]
        if par["mode"] == "threads":
            props.append(f"-Dmagicdosa.h2hThreads={max(1, min(par['threads'], matches))}")
        return props

    def unit_decks(self, name: str, first: int, plan: Dict) -> tuple:
        """deck0 and deck1 of a unit: the plan's (multi-deck), a seeded draw for an extra unit a multi-deck run adds
        (league.draw_matchup on its first match key), else the mirror of loop.deck."""
        if name in plan.get("decks", {}):
            return plan["decks"][name]
        if "matchups" in plan:
            d = league.draw_matchup(plan["matchups"]["decks"], plan["matchups"]["weights"], plan["seed"], first)
            plan["decks"][name] = d
            return d
        return self.cfg["deck"], self.cfg["deck"]

    def play_plan(self, games: int, seed_run: str, out: Path, prefix: str, reserved: Optional[str] = None,
                  evaluation: bool = False, player: Optional[str] = None) -> Dict:
        """Champion-vs-itself (`player` instead of the champion when given: self-play with selfplay.model_gen) HeadToHead units for `games` games on the seed block of `seed_run` (the reserved block
        `reserved` names, for the holdout run). The holdouts (reserved, or `evaluation`) search on the full budget."""
        sp = self.lg.config["selfplay"]
        par = self.cfg["parallel"]
        matches = math.ceil(games / self.cfg["games_per_match"])
        units = 1 if par["mode"] == "threads" else max(1, par["workers"])
        per = math.ceil(matches / units)
        block = self.lg.config["seeds"]["block"]
        if matches > block:  # match m has seed key base + m: more matches than the block would reach the next run's seeds
            raise StepFailed(f"{games} games are {matches} matches, more than a seed block ({block}); raise seeds.block")
        try:
            seed = self.lg.seeds_for(seed_run, reserved)
        except SystemExit as e:
            raise StepFailed(str(e))
        player = player or self.champion
        model = str(self.lg.model(player))
        search = league.search_props(self.lg)
        shared = league.budget_random_props(search + list(sp.get("props", [])))
        if shared:
            # 2026-12-07: per deck and seat only (league.json budget_random), never for both seats at once
            raise StepFailed("budget randomization in search.props / selfplay.props is refused (it would apply to "
                             "both seats whatever their deck); it turns on per deck (league.json budget_random): "
                             + " ".join(shared))
        explore = league.explore_mulligan_props(search + list(sp.get("props", [])))
        if explore:
            # 2026-12-08: self-play only, from selfplay.explore_mulligan, so the holdout never gets it
            raise StepFailed("exploration mulligans in search.props / selfplay.props are refused; they are set by "
                             "league.json selfplay.explore_mulligan for self-play only: " + " ".join(explore))
        sideboard = league.sideboard_props(search + list(sp.get("props", [])))
        if sideboard:
            # audit 1214 D1: self-play only, from selfplay.sideboard, so the holdout never gets it
            raise StepFailed("sideboarding in search.props / selfplay.props is refused; it is set by league.json "
                             "selfplay.sideboard for self-play only: " + " ".join(sideboard))
        props = league.COMMON + league.side_props("A", "search", model, search) \
            + league.side_props("B", "search", model, search) + list(sp.get("props", []))
        if reserved is None and not evaluation:
            try:
                props += league.explore_mulligan_prop(self.lg)   # self-play: both seats (user decision 2026-12-08)
                props += league.sideboard_prop(self.lg)   # self-play: both seats (audit 1214 D1, user 12-14: from generation 1)
            except SystemExit as e:
                raise StepFailed(str(e))
            # each side is its own agent-core: a side randomizes when its deck is on and has its p / f (self-play is
            # the mirror of loop.deck, so both sides play that deck)
            for side in ("A", "B"):
                props += league.seat_budget_props(self.lg, side, self.cfg["deck"])
        else:
            # the holdout is an evaluation set (gen0 acceptance, value and policy metrics): full budget, as the gates
            props = [p for p in props if not league.budget_random_props([p])]
        if par["mode"] == "threads":
            props.append(f"-Dmagicdosa.h2hThreads={par['threads']}")
        # the search's policy prior only for a champion whose prior-health verdict passed (docs/league.md)
        try:
            league.check_prior_props(self.lg, player, props)
        except SystemExit as e:
            raise StepFailed(str(e))
        return {"games": games, "seed": seed, "units": [(f"u{i}", i * per, per) for i in range(units)],
                "props": props, "out": str(out), "prefix": prefix}

    def agent_gc_args(self) -> str:
        """agent-core's GC. Processes mode runs many small agent-cores at once: G1 with two threads each. Threads mode
        runs two agent-cores with a dozen games each on a machine near full CPU: Parallel GC with four threads and a
        young generation of 5/8 of the heap did the same games 17% faster than G1 with two (less GC CPU, no G1 barriers;
        metrics/search-copy-perf-1201.md)."""
        if self.cfg["parallel"]["mode"] != "threads":
            return "-XX:ParallelGCThreads=2 -XX:ConcGCThreads=1"
        # agent_young caps it where the live set needs the old generation (Yawgmoth searches: metrics/e12-heap-1214)
        young = (heap_mb(self.cfg["agent_young"]) if self.cfg.get("agent_young")
                 else heap_mb(self.cfg["agent_xmx"]) * 5 // 8)
        return f"-XX:+UseParallelGC -XX:ParallelGCThreads=4 -Xmn{young}m"

    def unit_job(self, name: str, first: int, matches: int, plan: Dict) -> Dict:
        out = Path(plan.get("out") or self.selfplay_dir()) / name
        d0, d1 = self.unit_decks(name, first, plan)
        own = plan.get("unit_props", {}).get(name)
        if own is None and "matchups" in plan:
            own = plan.setdefault("unit_props", {})[name] = self.matchup_props(
                d0, d1, matches, plan["matchups"].get("holdout", False))
        java = [self.cfg["java"], f"-Xmx{self.cfg['runner_xmx']}", "-XX:ParallelGCThreads=2", "-Dfile.encoding=UTF-8",
                f"-Dmagicdosa.agentJvmArgs={self.agent_gc_args()}"
                + (" -Dmagicdosa.handicapMulligan=true" if plan.get("curse") else ""),
                f"-Dmagicdosa.agentXmx={self.cfg['agent_xmx']}", "-Dmagicdosa.timing=true",
                f"-Dmagicdosa.seedLedger={self.cfg['seed_ledger']}",
                f"-Dmagicdosa.seedBase={plan['seed']}", f"-Dmagicdosa.firstMatch={first}", *plan["props"], *(own or []),
                "-cp", self.classpath(), "magicdosa.runner.forge.harness.HeadToHead", self.cfg["decks"],
                d0, d1, str(matches), str(out), plan.get("prefix", f"s{self.gen}-")]
        return {"argv": java, "cwd": self.cfg["forge_gui"], "log": str(out) + ".log", "out": str(out)}

    @staticmethod
    def unit_games(out: str | Path) -> Optional[int]:
        f = Path(out) / "summary.txt"
        if not f.exists():
            return None
        # one "matches=N games=M" line per lane: one in processes mode, one per h2hThreads lane in threads mode
        return sum(int(g) for g in re.findall(r"matches=\d+ games=(\d+)", f.read_text(encoding="utf-8", errors="replace")))

    @staticmethod
    def agent_died(out: str | Path) -> bool:
        """A unit whose agent-core ended or must be restarted: with several lanes the runner does not restart it, so
        every later match of the unit failed. It counts as crashed and is replayed on the same seeds (audit 1214 L1)."""
        f = Path(out) / "summary.txt"
        return f.exists() and re.search(r"agent-core[^\n]{0,40}?(exited with code|must be restarted)",
                                        f.read_text(encoding="utf-8", errors="replace")) is not None

    def crashed_dir(self) -> Path:
        """Where units without a summary go: next to the run, never inside it, so their shards (complete games of a
        unit that is replayed on the same seeds) are not trained on twice (pre-gen0 audit B2)."""
        return self.selfplay_dir().with_name(self.gen + ".crashed")

    def move_crashed(self, d: Path) -> Path:
        """Moves a unit without a summary to <gen>.crashed/<unit>.<n>, n the first free number (a restarted loop
        process counts its attempts from 1 again)."""
        base = d.parent.with_name(d.parent.name + ".crashed")
        base.mkdir(parents=True, exist_ok=True)
        n = 1
        while (base / f"{d.name}.{n}").exists():
            n += 1
        dest = base / f"{d.name}.{n}"
        d.rename(dest)
        log = d.with_name(d.name + ".log")
        if log.exists():
            log.rename(dest.with_name(dest.name + ".log"))
        return dest

    def step_selfplay(self) -> None:
        if self.matchups()["mode"] == "all" and self.multideck_holdout() is None:
            self.make_multideck_holdout()  # the switch to mode "all": the multi-deck holdout first (2026-12-07)
        plan = self.selfplay_plan()
        units, games = self.play(plan, "self-play")
        detail = {}
        if "matchups" in plan and not self.dry:
            detail["matchups"] = league.selfplay_matchups([self.selfplay_dir()])
        if plan.get("curse") and not self.dry:
            detail["curse"] = dict(curse.state(self.lg)["levels"])
        self.mark("selfplay", run=str(self.selfplay_dir()), seed=plan["seed"], player=self.selfplay_player(),
                  matches=sum(u[2] for u in units), games=games, **detail)

    def step_search_health(self) -> None:
        """Search health of this generation's self-play (12-03 item 5): stored in league state, the first one is the
        baseline; an alarm against it stops the loop until a person reruns with --accept-search-health <reason>."""
        from . import search_health
        if self.dry:
            print(f"  search health of {self.selfplay_dir()} (league state search_health; alarms stop the loop)",
                  file=getattr(self.ex, "out", sys.stdout))
            self.mark("search-health")
            return
        m = search_health.measure_run(self.selfplay_dir(), league.shadow_causes(self.lg))
        self.dir.mkdir(parents=True, exist_ok=True)
        (self.dir / "search-health.json").write_text(json.dumps(m, indent=1), encoding="utf-8")
        alarms = league.record_search_health(self.lg, self.gen, m)
        self.lg = league.League(self.root)
        base = self.lg.state["search_health_baseline"]
        unchecked = search_health.notes(m, base["metrics"] if base["generation"] != self.gen else None)
        for n in unchecked:   # printed into the loop log and kept in the state: never a silent pass
            print(f"{self.gen}: search health {n}")
        if alarms and not self.accept_search_health:
            # C6: its self-play stays out of the buffer (not collected) until the cause is known
            league.hold_selfplay(self.lg, self.gen, str(self.selfplay_dir()), alarms)
            raise StepFailed("search health: " + "; ".join(alarms) + f" ({self.dir / 'search-health.json'}); its "
                             "self-play is held out of the buffer; find the cause, then rerun with "
                             "--accept-search-health <cause>")
        if alarms:
            league.release_selfplay(self.lg, self.gen, self.accept_search_health)
            self.lg = league.League(self.root)
            self.state.setdefault("accepted", []).append({"time": _now(), "what": "search-health", "problems": alarms,
                                                          "reason": self.accept_search_health})
        self.mark("search-health", alarms=alarms, not_measured=unchecked,
                  baseline=self.lg.state["search_health_baseline"]["generation"])

    def play(self, plan: Dict, what: str) -> tuple:
        """Plays the plan's units, resuming finished ones (summary.txt) and replaying crashed ones; adds a unit when
        the games fall short. Returns (units, games); games None in a dry run."""
        out = Path(plan["out"])
        units = list(plan["units"])
        if not self.dry:
            self.lg.save()  # the seed block
            self.curse_after(plan, units)   # a resumed loop: units that finished before it stopped (recorded once)
        for attempt in range(1, self.cfg["max_unit_tries"] + 1):
            todo = [u for u in units if self.unit_games(out / u[0]) is None or self.agent_died(out / u[0])]
            if self.dry:
                todo = units
            if todo:
                if self.stopped():
                    raise Stopped(f"STOP during {what}")
                for name, _f, _m in todo:
                    d = out / name
                    if d.exists() and not self.dry:
                        self.move_crashed(d)
                at_once = plan.get("jobs") or len(todo)  # multi-deck: more units than workers, in batches
                for k in range(0, len(todo), at_once):
                    if k and self.stopped():
                        raise Stopped(f"STOP during {what}")
                    batch = todo[k:k + at_once]
                    for name, f, _m in batch:
                        self.prepare_unit(plan, name, f)
                    self.ex.run([self.unit_job(n, f, m, plan) for n, f, m in batch])
                    self.curse_after(plan, batch)
            games = sum(self.unit_games(out / u[0]) or 0 for u in units)
            if self.dry:
                break
            if all(self.unit_games(out / u[0]) is not None and not self.agent_died(out / u[0]) for u in units):
                if games >= plan["games"]:
                    break
                # short of the target (shorter matches than assumed): one more unit after the last match
                last = max(units, key=lambda u: u[1] + u[2])
                more = math.ceil((plan["games"] - games) / self.cfg["games_per_match"])
                self.top_up(plan, units, last[1] + last[2], more)
        else:
            raise StepFailed(f"{what}: units without a summary after {self.cfg['max_unit_tries']} tries")
        if not self.dry:
            self.check_units(out, units, what)
        return units, None if self.dry else games

    def prepare_unit(self, plan: Dict, name: str, first: int) -> None:
        """The curse curriculum: writes a unit's schedule with the curse levels of now (once: a replayed unit keeps
        its file, so the same seeds get the same curses)."""
        piece = (plan.get("pieces") or {}).get(name)
        f = Path(plan["out"]) / f"{name}.schedule.txt"
        if piece is None or self.dry or f.exists():
            return
        entries = curse.assign(self.lg, piece, plan["seed"], first)
        try:
            league.write_schedule(f, entries, first, float(self.lg.config["selfplay"].get("handicap_share_max", 0.0)))
        except SystemExit as e:   # over selfplay.handicap_share_max: the share cap stays the guard
            raise StepFailed(f"curse curriculum, unit {name}: {e}")
        self.lg.save()

    def curse_after(self, plan: Dict, batch: List) -> None:
        """The curse curriculum after a batch of units: records the cursed games of the finished ones and steps N
        down where the window says so (league events, state.json curse)."""
        if not plan.get("curse") or self.dry:
            return
        out = Path(plan["out"])
        for name, _f, _m in batch:
            d, f = out / name, out / f"{name}.schedule.txt"
            if f.exists() and self.unit_games(d) is not None and not self.agent_died(d):
                curse.record(self.lg, curse.unit_games(self.lg, d, f, plan["seed"]), self.gen)
        changes = curse.decide(self.lg, self.gen)
        curse.write_markdown(self.lg)   # <root>/curse.md now; progress.md carries the same table from the next report
        for ch in changes:
            print(f"{self.gen}: curse {league.deck_stem(ch['opponent'])} N {ch['from']} -> {ch['to']} "
                  f"({ch['wins']}/{ch['games']} won)")
        self.lg.save()

    def check_units(self, out: Path, units: List, what: str) -> None:
        """Acceptance of self-play and holdout units (direction A5): every unit's summary reports 0 unintended
        fallbacks, 0 refusals and RESULT PASS, else the step stops (held) until a person reruns it with
        --accept-selfplay "<reason>" (recorded in the loop state)."""
        bad = {u[0]: league.summary_problems(out / u[0] / "summary.txt") for u in units}
        bad = {k: v for k, v in bad.items() if v}
        if not bad:
            return
        line = "; ".join(f"{k}: {', '.join(v)}" for k, v in sorted(bad.items()))
        if self.accept_selfplay:
            self.state.setdefault("accepted", []).append({"time": _now(), "what": what, "problems": bad,
                                                          "reason": self.accept_selfplay})
            self.save()
            return
        raise StepFailed(f"{what} not accepted ({line}); check the units, then rerun with --accept-selfplay <reason>")

    # ---------------- holdout
    def holdout_dir(self) -> Path:
        return Path(self.cfg["selfplay_dir"]) / f"holdout-{self.champion}"

    def make_holdout(self) -> Optional[int]:
        """The phase-4 holdout (pre-gen0 audit B4): a dedicated self-play run of the champion (the bootstrap gen0) on
        a seed block of its own, `holdout.games` games, never in the training buffer; its shards freeze holdout.txt.
        Played once, before the first generation; refused when holdout.txt already has shards."""
        self.check_protocol()
        if self.lg.state["champion"] is None:
            raise StepFailed("the league has no champion: register the first generation with --bootstrap")
        if league.holdout_shards(self.lg):
            raise StepFailed("holdout.txt already has shards; the holdout never changes (league holdout-add for new "
                             "decks or matchups)")
        games = int(self.lg.config["holdout"].get("games") or 100)
        champ = self.champion
        plan = self.play_plan(games, f"holdout-{champ}", self.holdout_dir(), f"h{champ}-", reserved="holdout")
        units, played = self.play(plan, "holdout")
        matches = sum(u[2] for u in units)
        seed_range = f"{plan['seed']}-{plan['seed'] + matches - 1} (match m: base + m)"
        if self.dry:
            print(f"  league holdout from {self.holdout_dir()} (seeds {seed_range})",
                  file=getattr(self.ex, "out", sys.stdout))
            return None
        return league.set_holdout(self.lg, [str(self.holdout_dir())], seed_range,
                                  f"dedicated holdout run of {champ}, {played} games")

    def multideck_holdout(self) -> Optional[Dict]:
        """The league's multi-deck holdout entry (holdout-add with label "multideck"), None before it is added."""
        for e in self.lg.state.get("holdout", []):
            if e.get("label") == "multideck":
                return e
        return None

    def make_multideck_holdout(self) -> Optional[int]:
        """The multi-deck holdout (user decision 2026-12-07): when self-play switches to mode "all", the champion of
        that moment plays every matchup of selfplay_matchups.decks (4 mirrors + 6 cross pairs, whatever their
        weights) for `holdout_games` (20) games each, cross pairs half with either deck in seat 0, full budget, on a
        seed block of its own, into <selfplay_dir>/holdout-multideck-<champion>; holdout-add appends its shards with
        the label "multideck". The Izzet holdout stays; the alarms read both. Played once; never in the buffer."""
        if self.lg.state["champion"] is None:
            raise StepFailed("the league has no champion: register the first generation with --bootstrap")
        if self.multideck_holdout() is not None:
            raise StepFailed("the multi-deck holdout is already in holdout.txt; it never changes")
        mu = self.matchups()
        decks = list(mu["decks"])
        champ = self.champion
        per = math.ceil(int(mu["holdout_games"]) / self.cfg["games_per_match"])
        n = len(league.all_matchups(decks))
        out = Path(self.cfg["selfplay_dir"]) / f"holdout-multideck-{champ}"
        base = self.play_plan(per * n, f"holdout-multideck-{champ}", out, f"hm{champ}-", evaluation=True)
        # exactly `per` matches per matchup, no top-up unit (a match has at least one game: `games` is the match count)
        plan = self.multi_deck(base, decks, {}, one_jvm=bool(mu["one_jvm"]), holdout=True, matches=per * n)
        units, played = self.play(plan, "multi-deck holdout")
        matches = sum(u[2] for u in units)
        seed_range = f"{plan['seed']}-{plan['seed'] + matches - 1} (match m: base + m)"
        if self.dry:
            print(f"  league holdout-add {out} (seeds {seed_range}, multideck)", file=getattr(self.ex, "out", sys.stdout))
            return None
        return league.holdout_add(self.lg, [str(out)], seed_range,
                                  f"multi-deck holdout of {champ} at the switch to mode all: {len(league.all_matchups(decks))}"
                                  f" matchups x {per} matches, {played} games, full budget", label="multideck")

    # ---------------- training
    def step_collect(self) -> None:
        if not self.dry:
            # 2026-12-13: the self-play played the exploration mulligans selfplay.explore_mulligan asks for
            from . import pregame_metrics
            problems = pregame_metrics.explore_problems([str(self.selfplay_dir())],
                                                        float(self.lg.config["selfplay"].get("explore_mulligan", 0) or 0))
            if problems:
                raise StepFailed("self-play without the league's exploration mulligans: " + "; ".join(problems))
            league.add_selfplay(self.lg, self.selfplay_player(), [str(self.selfplay_dir())])
        else:
            print(f"  league add-selfplay {self.root} {self.selfplay_player()} {self.selfplay_dir()}",
                  file=getattr(self.ex, "out", sys.stdout))
        # the champion's own mulligans in this self-play (pregame.json "play"; observation only, 2026-12-07)
        self._observe([self.league_cmd("pregame-metrics", str(self.root), self.selfplay_player(), "--play",
                                       str(self.selfplay_dir()), log="pregame-play")], "pregame metrics (play)")
        self.mark("collect")

    def step_input_coverage(self) -> None:
        out = self.train_dir() / "input-coverage.txt"
        java = [self.cfg["java"], "-Xmx1g", "-XX:ParallelGCThreads=2", "-Dfile.encoding=UTF-8", "-cp", self.classpath(),
                "magicdosa.agent.encoder.InputCoverage", str(self.selfplay_dir())]
        if out.exists() and not self.dry:
            out.unlink()  # the log appends; a rerun starts clean
        self._run([{"argv": java, "cwd": self.cfg["forge_gui"], "log": str(out)}], "input coverage")
        unexpected = None
        if not self.dry:
            m = re.search(r"(\d+) unread otherwise", out.read_text(encoding="utf-8", errors="replace"))
            unexpected = int(m.group(1)) if m else None
        self.mark("input-coverage", out=str(out), unread_unexpected=unexpected)

    def buffer(self) -> List[str]:
        runs = league.buffer_runs(self.lg)
        if self.dry and str(self.selfplay_dir()) not in runs:
            runs = runs + [str(self.selfplay_dir())]
        return runs

    def train_start(self) -> str:
        """The generation this one trains from (league.train_start: carry-on from a rejected candidate), fixed when
        training starts so a resumed loop and the register step use the same one."""
        return self.state["steps"].get("train", {}).get("train_start") or self.state.get("train_start")             or league.train_start(self.lg)

    def step_train(self) -> None:
        out = self.train_dir()
        start = self.train_start()
        if not self.dry:
            self.state["train_start"] = start
            self.save()
        if not (out / "best.pt").exists() or not (out / "metrics.json").exists():
            argv = ["-m", "magicdosa.finetune", "--league-config", str(self.root / "league.json"),
                    "--runs", *self.buffer(), "--init", str(self.lg.model(start, "pt")), "--out", str(out),
                    "--threads", str(self.cfg["train_threads"])]
            if (self.root / "holdout.txt").exists() or self.dry:
                argv += ["--exclude", str(self.root / "holdout.txt")]
            if curse.on(self.lg):
                argv += ["--handicap-train"]   # the cursed games train (train split only), docs/handicap-mulligan.md
            self._run([self.py(*argv, log="train")], "training")
        self.mark("train", out=str(out), train_start=start)

    def step_export(self) -> None:
        out = self.train_dir()
        onnx = out / f"{self.gen}.onnx"
        if not onnx.exists():
            from . import shards as _sh
            shard = next((q for q in sorted(self.selfplay_dir().rglob("*.arrow")) if not _sh.is_handicap_shard(q)), None)
            if shard is None and not self.dry:
                raise StepFailed(f"export: no self-play shard under {self.selfplay_dir()}")
            self._run([self.py("-m", "magicdosa.export", "--checkpoint", str(out / "best.pt"), "--shard",
                               str(shard or self.selfplay_dir() / "<first shard>"), "--out", str(onnx), "--name",
                               self.gen, log="export")], "export")
        self.mark("export", onnx=str(onnx))

    def step_register(self) -> None:
        if self.gen not in self.lg.state["generations"]:
            out = self.train_dir()
            sp = self.state["steps"].get("selfplay", {})
            argv = ["-m", "magicdosa.league", "register", str(self.root), self.gen, "--checkpoint", str(out / "best.pt"),
                    "--onnx", str(out / f"{self.gen}.onnx"), "--build", str(self.cfg["build"]),
                    "--data", " ".join(self.buffer()), "--seeds",
                    f"self-play {sp.get('seed')}+{sp.get('matches')} matches (block of {self.gen})",
                    "--split", str(out / "split.json"), "--train-log", str(out / "log.jsonl"),
                    "--train-start", self.train_start()]
            self._run([self.py(*argv, log="register")], "register")
            self.lg = league.League(self.root)
        self.mark("register")

    # ---------------- league steps
    def league_cmd(self, *args: str, log: str) -> Dict:
        return self.py("-m", "magicdosa.league", *args, log=log)

    def step_alarms_policy(self) -> None:
        self._run([self.league_cmd("alarms", str(self.root), self.gen, log="alarms-policy")], "alarms (policy)")
        # holdout value accuracy per own-turn bucket into value.json / value-trend.md (observation only)
        self._run([self.league_cmd("value-trend", str(self.root), self.gen, log="value-trend")], "value trend")
        self.pregame_metrics(self.gen)
        self.mark("alarms-policy")

    def _observe(self, jobs: List[Dict], what: str) -> None:
        """An observation-only step part: a failure is recorded in the generation's state and printed, never a stop."""
        try:
            self._run(jobs, what)
        except StepFailed as e:
            self.state.setdefault("observation_failures", []).append({"time": _now(), "what": what, "error": str(e)})
            self.save()
            print(f"{self.gen}: {what} failed (observation only, the loop goes on): {e}",
                  file=getattr(self.ex, "out", sys.stdout))

    def pregame_metrics(self, name: str) -> None:
        """Mulligan metrics of a generation's model (user decision 2026-12-07, observation only): the value head on the
        holdout's start positions, and, when league.json pregame.calibration names held-out Forge AI games
        ({"games": list file, "logs": [log roots], "threads": N}), agent-core PregameCalibration with its ONNX (the
        module's answers next to Forge AI's on the same hands) into <gen dir>/pregame-rows.tsv."""
        args = ["pregame-metrics", str(self.root), name, "--start-values"]
        cal = (self.lg.config.get("pregame") or {}).get("calibration")
        if cal:
            tsv = self.lg.gen_dir(name) / "pregame-rows.tsv"
            if not tsv.exists() or self.dry:
                onnx = self.lg.model(name)  # registered (register runs before alarms-policy)
                java = [self.cfg["java"], "-Xmx4g", "-XX:ParallelGCThreads=2", "-Dfile.encoding=UTF-8",
                        "--add-opens=java.base/java.nio=ALL-UNNAMED", f"-Dmagicdosa.search.leafModel={onnx}",
                        "-cp", self.classpath(), "magicdosa.agent.shadow.PregameCalibration", str(tsv),
                        "--threads", str(cal.get("threads", 4)), "--games", str(cal["games"]), *map(str, cal["logs"])]
                self._observe([{"argv": java, "cwd": self.cfg["forge_gui"], "log": self.log("pregame-calibration")}],
                              "pregame calibration")
            if tsv.exists() or self.dry:
                args += ["--calibration", str(tsv)]
        self._observe([self.league_cmd(*args, log="pregame-metrics")], "pregame metrics")

    def league_at(self, only: str) -> Dict:
        env = {"NO_DECIDE": "1"}
        if self.cfg["parallel"]["mode"] == "threads":
            env["LEAGUE_THREADS"] = str(self.cfg["parallel"]["threads"])
            env["LEAGUE_AGENT_XMX"] = self.cfg["agent_xmx"]  # one agent-core per side plays all the lanes' games
        else:
            env["SPRT_WORKERS"] = str(self.cfg["parallel"]["workers"])
        script = str(Path(self.cfg.get("chain_scripts") or self.cfg["chain_dir"]) / "league-at.sh")
        return {"argv": [resolve_bash(self.cfg.get("bash")), script, str(self.root), self.gen, str(self.cfg["build"]), only],
                "env": env, "log": self.log(f"league-at-{only}")}

    def runs_done(self, what: Callable[[Dict], bool]) -> List[str]:
        """Planned runs of a kind that have no GATE-DONE yet."""
        return [p["dir"] for p in league.plan(self.lg, self.gen, self.cfg["runs"]) if what(p)
                and not (Path(p["dir"]) / "GATE-DONE").exists()]

    def _league_runs(self, only: str, what: Callable[[Dict], bool]) -> None:
        self._run([self.league_at(only)], f"league-at {only}")
        left = [] if self.dry else self.runs_done(what)
        if left:
            if self.stopped():
                raise Stopped(f"STOP during league-at {only}")
            raise StepFailed(f"league-at {only}: runs without GATE-DONE: {left}")

    def step_promotion_run(self) -> None:
        self._league_runs("promote", league.is_promotion_run)
        self.mark("promotion-run")

    def step_benchmark_runs(self) -> None:
        self._league_runs("bench", lambda p: "cell" in p or "deck_cell" in p)
        self.mark("benchmark-runs")

    def step_bench_summary(self) -> None:
        self._run([self.league_cmd("bench-summary", str(self.root), self.gen, "--runs", self.cfg["runs"],
                                   "--metrics", self.cfg["metrics"], log="bench-summary")], "bench-summary")
        self.mark("bench-summary")

    def step_alarms(self) -> None:
        self._run([self.league_cmd("alarms", str(self.root), self.gen, log="alarms")], "alarms")
        self.mark("alarms")

    def step_bench_recheck(self) -> None:
        cells = [] if self.dry else league.pending_rechecks(self.lg, self.gen)
        if self.dry:
            print("  (benchmark rechecks if alarms.json lists any: league-at.sh recheck, bench-summary, alarms)",
                  file=getattr(self.ex, "out", sys.stdout))
        if cells:
            self._league_runs("recheck", lambda p: "recheck_of" in p)
            self.step_bench_summary()
            self.step_alarms()
            left = league.pending_rechecks(league.League(self.root), self.gen)
            if left:
                raise StepFailed(f"bench-recheck: rechecks still pending after the runs: {left}")
        self.lg = league.League(self.root)
        self.mark("bench-recheck", cells=cells)

    def recorded_promotion(self) -> Optional[str]:
        """The final outcome a previous `league promote` already applied (promoted or rejected), if any: a rerun
        after a crash between that command and the loop's mark must not promote again (S6)."""
        f = self.lg.gen_dir(self.gen) / "promotion.json"
        g = self.lg.state["generations"].get(self.gen, {})
        if not f.exists():
            return None
        outcome = json.loads(f.read_text(encoding="utf-8")).get("outcome")
        final = {"promoted": ("champion", "retired", "rolled back"), "rejected": ("rejected",)}
        return outcome if g.get("status") in final.get(outcome, ()) else None

    def step_promote(self) -> None:
        done = None if self.dry else self.recorded_promotion()
        if done:
            self.mark("promote", outcome=done, recorded=True)
            return
        self._run([self.league_cmd("promote", str(self.root), self.gen, "--runs", self.cfg["runs"], log="promote")],
                  "promote")
        outcome = None
        f = self.lg.gen_dir(self.gen) / "promotion.json"
        if f.exists():
            outcome = json.loads(f.read_text(encoding="utf-8")).get("outcome")
        if not self.dry and outcome in (None, "not decided"):
            raise StepFailed(f"promote: {outcome or 'no promotion.json'} (promotion run unfinished?)")
        self.lg = league.League(self.root)
        self.mark("promote", outcome=outcome)

    def step_cycle(self) -> None:
        due = league.cycle_opponents(self.lg, self.gen) if self.gen in self.lg.state["generations"] else []
        if self.dry and self.gen not in self.lg.state["generations"]:
            print("  (cycle check if due: every league.json cycle.every generations)", file=getattr(self.ex, "out", sys.stdout))
        if due:
            self._league_runs("cycle", lambda p: "cycle" in p)
            self._run([self.league_cmd("cycle-summary", str(self.root), self.gen, "--runs", self.cfg["runs"],
                                       log="cycle-summary")], "cycle-summary")
        self.mark("cycle", due=[o for o, _ in due])

    def step_report(self) -> None:
        self._run([self.py("-m", "magicdosa.league_report", str(self.root), "--runs", self.cfg["runs"], log="report")],
                  "report")
        self.mark("report")


# ---------------------------------------------------------------- CLI

def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(prog="magicdosa.loop")
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("root")
    r.add_argument("--gen")
    r.add_argument("--dry-run", action="store_true")
    r.add_argument("--until", choices=STEPS)
    r.add_argument("--accept-selfplay", help="reason to use self-play units whose summaries report problems")
    r.add_argument("--accept-search-health", help="reason to go on past search-health alarms (12-03 item 5)")
    s = sub.add_parser("status")
    s.add_argument("root")
    h = sub.add_parser("holdout", help="dedicated holdout run of the champion on its own seed block (once)")
    h.add_argument("root")
    h.add_argument("--dry-run", action="store_true")
    hm = sub.add_parser("holdout-decks", help="the multi-deck holdout (every matchup, full budget; once). The first "
                                              "self-play step in mode all plays it by itself when it is missing")
    hm.add_argument("root")
    hm.add_argument("--dry-run", action="store_true")
    a = ap.parse_args(argv)
    if a.cmd in ("holdout", "holdout-decks"):
        lp = Loop(a.root, dry_run=a.dry_run)
        try:
            n = lp.make_holdout() if a.cmd == "holdout" else lp.make_multideck_holdout()
        except (StepFailed, Stopped) as e:
            print(f"{a.cmd}: {e}", file=sys.stderr)
            return 1
        print(f"{a.cmd}: {n} shards" if n is not None else f"{a.cmd}: dry run")
        return 0
    if a.cmd == "status":
        base = Path(a.root) / "loop"
        for d in sorted(base.iterdir()) if base.exists() else []:
            st = json.loads((d / "state.json").read_text(encoding="utf-8"))
            left = [x for x in STEPS if x not in st["steps"]]
            print(f"{d.name}: champion {st['champion']}, {'finished ' + st['finished'] if st.get('finished') else 'next ' + (left[0] if left else '-')}")
        return 0
    loop = Loop(a.root, a.gen, dry_run=a.dry_run, accept_selfplay=a.accept_selfplay,
                accept_search_health=getattr(a, "accept_search_health", None))
    try:
        res = loop.run(a.until)
    except Stopped as e:
        print(f"{loop.gen}: stopped ({e}); rerun to resume")
        return 0
    except StepFailed as e:
        print(f"{loop.gen}: FAILED: {e}; fix and rerun to resume", file=sys.stderr)
        return 1
    print(f"{loop.gen}: {res}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
