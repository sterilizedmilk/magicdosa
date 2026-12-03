"""Phase-4 generation loop: one generation end to end, resumable at every step (coordinator task 2026-11-29).

    python -m magicdosa.loop run <league root> [--gen <name>] [--dry-run] [--until <step>]
    python -m magicdosa.loop status <league root>
    python -m magicdosa.loop holdout <league root> [--dry-run]     # once, before the first generation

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
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence

from . import league

STEPS = ["selfplay", "search-health", "collect", "input-coverage", "train", "export", "register", "alarms-policy", "promotion-run", "benchmark-runs",
         "bench-summary", "alarms", "bench-recheck", "promote", "cycle", "report"]

DEFAULT_LOOP: Dict = {
    "build": None,  # frozen build hash under <chain_dir>/builds (freeze-build.sh); required for game steps
    "chain_dir": "E:/magicdosa-runs/chain",
    "forge_gui": "E:/workspace/magicdosa/forge/forge-gui",
    "java": "E:/jdk/jdk17/bin/java",
    # league-at.sh runs under this bash. None (default): Git Bash (on Windows a plain "bash" is WSL's System32 bash,
    # which cannot read Windows paths: gen1 12-03 exit 127; audit-python P17); a path or a name on PATH when set
    "bash": None,
    "python": sys.executable,
    "decks": "E:/workspace/magicdosa/decks",
    "deck": "IzzetProwess.dck",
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
    def selfplay_plan(self) -> Dict:
        return self.play_plan(self.lg.config["generation"]["games"], f"selfplay-{self.gen}", self.selfplay_dir(),
                              f"s{self.gen}-")

    def play_plan(self, games: int, seed_run: str, out: Path, prefix: str, reserved: Optional[str] = None) -> Dict:
        """Champion-vs-itself HeadToHead units for `games` games on the seed block of `seed_run` (the reserved block
        `reserved` names, for the holdout run)."""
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
        model = str(self.lg.model(self.champion))
        props = league.COMMON + league.side_props("A", "search", model) + league.side_props("B", "search", model) \
            + list(sp.get("props", []))
        if reserved is not None:
            # the holdout is an evaluation set (gen0 acceptance, value and policy metrics): full budget, as the gates
            props = [p for p in props if not league.budget_random_props([p])]
        if par["mode"] == "threads":
            props.append(f"-Dmagicdosa.h2hThreads={par['threads']}")
        # the search's policy prior only for a champion whose prior-health verdict passed (docs/league.md)
        try:
            league.check_prior_props(self.lg, self.champion, props)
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
        young = heap_mb(self.cfg["agent_xmx"]) * 5 // 8
        return f"-XX:+UseParallelGC -XX:ParallelGCThreads=4 -Xmn{young}m"

    def unit_job(self, name: str, first: int, matches: int, plan: Dict) -> Dict:
        out = Path(plan.get("out") or self.selfplay_dir()) / name
        java = [self.cfg["java"], f"-Xmx{self.cfg['runner_xmx']}", "-XX:ParallelGCThreads=2", "-Dfile.encoding=UTF-8",
                f"-Dmagicdosa.agentJvmArgs={self.agent_gc_args()}",
                f"-Dmagicdosa.agentXmx={self.cfg['agent_xmx']}", "-Dmagicdosa.timing=true",
                f"-Dmagicdosa.seedLedger={self.cfg['seed_ledger']}",
                f"-Dmagicdosa.seedBase={plan['seed']}", f"-Dmagicdosa.firstMatch={first}", *plan["props"],
                "-cp", self.classpath(), "magicdosa.runner.forge.harness.HeadToHead", self.cfg["decks"],
                self.cfg["deck"], self.cfg["deck"], str(matches), str(out), plan.get("prefix", f"s{self.gen}-")]
        return {"argv": java, "cwd": self.cfg["forge_gui"], "log": str(out) + ".log", "out": str(out)}

    @staticmethod
    def unit_games(out: str | Path) -> Optional[int]:
        f = Path(out) / "summary.txt"
        if not f.exists():
            return None
        # one "matches=N games=M" line per lane: one in processes mode, one per h2hThreads lane in threads mode
        return sum(int(g) for g in re.findall(r"matches=\d+ games=(\d+)", f.read_text(encoding="utf-8", errors="replace")))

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
        plan = self.selfplay_plan()
        units, games = self.play(plan, "self-play")
        self.mark("selfplay", run=str(self.selfplay_dir()), seed=plan["seed"],
                  matches=sum(u[2] for u in units), games=games)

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
        for attempt in range(1, self.cfg["max_unit_tries"] + 1):
            todo = [u for u in units if self.unit_games(out / u[0]) is None]
            if self.dry:
                todo = units
            if todo:
                if self.stopped():
                    raise Stopped(f"STOP during {what}")
                for name, _f, _m in todo:
                    d = out / name
                    if d.exists() and not self.dry:
                        self.move_crashed(d)
                self.ex.run([self.unit_job(n, f, m, plan) for n, f, m in todo])
            games = sum(self.unit_games(out / u[0]) or 0 for u in units)
            if self.dry:
                break
            if all(self.unit_games(out / u[0]) is not None for u in units):
                if games >= plan["games"]:
                    break
                # short of the target (shorter matches than assumed): one more unit after the last match
                last = units[-1]
                more = math.ceil((plan["games"] - games) / self.cfg["games_per_match"])
                units.append((f"u{len(units)}", last[1] + last[2], more))
        else:
            raise StepFailed(f"{what}: units without a summary after {self.cfg['max_unit_tries']} tries")
        if not self.dry:
            self.check_units(out, units, what)
        return units, None if self.dry else games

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

    # ---------------- training
    def step_collect(self) -> None:
        if not self.dry:
            league.add_selfplay(self.lg, self.champion, [str(self.selfplay_dir())])
        else:
            print(f"  league add-selfplay {self.root} {self.champion} {self.selfplay_dir()}",
                  file=getattr(self.ex, "out", sys.stdout))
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

    def buffered(self) -> int:
        """Self-play batches in the buffer (a dry run counts this generation's, not collected yet)."""
        extra = 1 if self.dry and str(self.selfplay_dir()) not in league.buffer_runs(self.lg) else 0
        return max(1, league.buffer_batches(self.lg) + extra)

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
                    "--threads", str(self.cfg["train_threads"]),
                    # while the buffer fills, a full passes_per_sample over what is there (12-03 item 1)
                    "--buffered", str(self.buffered())]
            if (self.root / "holdout.txt").exists() or self.dry:
                argv += ["--exclude", str(self.root / "holdout.txt")]
            self._run([self.py(*argv, log="train")], "training")
        self.mark("train", out=str(out), train_start=start)

    def step_export(self) -> None:
        out = self.train_dir()
        onnx = out / f"{self.gen}.onnx"
        if not onnx.exists():
            shard = next(iter(sorted(self.selfplay_dir().rglob("*.arrow"))), None)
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
        self.mark("alarms-policy")

    def league_at(self, only: str) -> Dict:
        env = {"NO_DECIDE": "1"}
        if self.cfg["parallel"]["mode"] == "threads":
            env["LEAGUE_THREADS"] = str(self.cfg["parallel"]["threads"])
        else:
            env["SPRT_WORKERS"] = str(self.cfg["parallel"]["workers"])
        script = str(Path(self.cfg["chain_dir"]) / "league-at.sh")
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
        self._league_runs("promote", lambda p: "cell" not in p and "cycle" not in p and "recheck_of" not in p)
        self.mark("promotion-run")

    def step_benchmark_runs(self) -> None:
        self._league_runs("bench", lambda p: "cell" in p)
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
    a = ap.parse_args(argv)
    if a.cmd == "holdout":
        lp = Loop(a.root, dry_run=a.dry_run)
        try:
            n = lp.make_holdout()
        except (StepFailed, Stopped) as e:
            print(f"holdout: {e}", file=sys.stderr)
            return 1
        print(f"holdout: {n} shards" if n is not None else "holdout: dry run")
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
