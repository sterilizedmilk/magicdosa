"""Generation loop state machine with a fake executor: steps, resume after a failure or STOP, retries, dry run."""
import importlib.util
import io
import json
from pathlib import Path

import numpy as np
import pytest

from magicdosa import league, league_report, loop

# tests whose generation step trains (magicdosa.pretrain imports torch); skipped without torch like the other torch tests
needs_torch = pytest.mark.skipif(importlib.util.find_spec("torch") is None, reason="torch not installed")


class Fake(loop.Executor):
    """Plays every command by writing what the real one would leave behind. League commands run in process."""

    def __init__(self, fail=(), crash_units=0, games_per_unit=100, shard=b"", unit_tail=None):
        self.shard = shard
        self.unit_tail = unit_tail or "unintended fallbacks: 0 {}\nRESULT PASS\n"
        self.calls = []
        self.fail = set(fail)
        self.crash_units = crash_units
        self.games_per_unit = games_per_unit

    def kind(self, j):
        a = j["argv"]
        if "magicdosa.runner.forge.harness.HeadToHead" in a:
            return "selfplay"
        if "magicdosa.agent.encoder.InputCoverage" in a:
            return "input-coverage"
        if any(str(x).endswith("league-at.sh") for x in a):
            return "league-at-" + a[-1]
        return a[2] if len(a) > 2 and a[1] == "-m" else a[0]

    def run(self, jobs):
        codes = []
        for j in jobs:
            k = self.kind(j)
            self.calls.append((k, j))
            if k in self.fail:
                codes.append(1)
                continue
            codes.append(getattr(self, "do_" + k.replace("magicdosa.", "").replace("-", "_"))(j))
        return codes

    def do_input_coverage(self, j):
        Path(j["log"]).parent.mkdir(parents=True, exist_ok=True)
        Path(j["log"]).write_text("InputCoverage: 10 requests, 254 leaf fields: 196 read, 58 unread as expected, "
                                  "0 unread otherwise\n")
        return 0

    def do_selfplay(self, j):
        if self.crash_units:
            self.crash_units -= 1
            Path(j["out"]).mkdir(parents=True, exist_ok=True)
            return 1
        out = Path(j["out"])
        (out / "shards-x1-A").mkdir(parents=True, exist_ok=True)
        (out / "shards-x1-A" / "s-0-g1.arrow").write_bytes(self.shard)
        (out / "summary.txt").write_text(f"x vs y: matches=40 games={self.games_per_unit} errors=0\n"
                                         "throughput: 100.0 s, 1 s/game\n" + self.unit_tail)
        return 0

    def do_finetune(self, j):
        out = Path(j["argv"][j["argv"].index("--out") + 1])
        out.mkdir(parents=True, exist_ok=True)
        for f in ("best.pt", "metrics.json", "split.json"):
            (out / f).write_text("{}")
        (out / "log.jsonl").write_text(json.dumps({"event": "start", "args": {"threads": 4}}) + "\n")
        return 0

    def do_export(self, j):
        Path(j["argv"][j["argv"].index("--out") + 1]).write_bytes(b"onnx")
        return 0

    def do_league(self, j):
        league.main([str(x) for x in j["argv"][3:]])
        return 0

    def do_league_report(self, j):
        league_report.main([str(x) for x in j["argv"][3:]])
        return 0

    def _league_runs(self, j, keep):
        root, gen = j["argv"][2], j["argv"][3]
        lg = league.League(root)
        runs = lg.config["loop"]["runs"]
        for p in league.plan(lg, gen, runs):
            if keep(p):
                d = Path(p["dir"])
                (d / "c0").mkdir(parents=True, exist_ok=True)
                (d / "c0.range").write_text("0 30\n")
                lines = [f"match x-{m}: a; games won a 0, b 2" for m in range(30)]
                (d / "c0" / "summary.txt").write_text("\n".join(lines) + "\nunintended fallbacks: 0 {}\nRESULT PASS\n")
                (d / "GATE-DONE").write_text("")
        return 0

    def do_league_at_promote(self, j):
        return self._league_runs(j, lambda p: "cell" not in p and "cycle" not in p)

    def do_league_at_bench(self, j):
        return self._league_runs(j, lambda p: "cell" in p)

    def do_league_at_recheck(self, j):
        return self._league_runs(j, lambda p: "recheck_of" in p)

    def do_league_at_cycle(self, j):
        return self._league_runs(j, lambda p: "cycle" in p)


def versions_class(path, protocol, extra=None):
    """A minimal compiled class with `static final int PROTOCOL = protocol` (and the `extra` int fields), as the
    frozen build's protocol/target/classes/magicdosa/protocol/Versions.class."""
    import struct
    fields = {"PROTOCOL": protocol, **(extra or {})}
    pool = [bytes([1]) + struct.pack(">H", 8) + b"Versions", bytes([7]) + struct.pack(">H", 1),
            bytes([1]) + struct.pack(">H", 16) + b"java/lang/Object", bytes([7]) + struct.pack(">H", 3),
            bytes([1]) + struct.pack(">H", 1) + b"I", bytes([1]) + struct.pack(">H", 13) + b"ConstantValue",
            bytes([6]) + struct.pack(">d", 1.5)]          # a double takes two pool slots
    slots = 9                                          # entries 1-7 (the double at 7 and 8)
    out_fields = []
    for name, value in fields.items():
        pool.append(bytes([1]) + struct.pack(">H", len(name)) + name.encode())
        pool.append(bytes([3]) + struct.pack(">i", value))
        out_fields.append(struct.pack(">HHHHHIH", 0x19, slots, 5, 1, 6, 2, slots + 1))
        slots += 2
    body = (bytes.fromhex("cafebabe") + struct.pack(">HHH", 0, 61, slots) + b"".join(pool)
            + struct.pack(">HHHH", 0x21, 2, 4, 0) + struct.pack(">H", len(out_fields)) + b"".join(out_fields)
            + struct.pack(">HH", 0, 0))
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(body)


def frozen_build(chain, build, protocol):
    versions_class(chain / "builds" / build / "protocol" / "target" / "classes" / "magicdosa" / "protocol"
                   / "Versions.class", protocol)


@pytest.fixture
def root(tmp_path):
    from magicdosa import versions
    frozen_build(tmp_path / "chain", "abc123", versions.PROTOCOL_VERSION)
    r = tmp_path / "league"
    r.mkdir()
    cfg = {"holdout": {"kind": "runs", "runs": []},
           "generation": {"games": 500},
           "loop": {"build": "abc123", "chain_dir": str(tmp_path / "chain"), "selfplay_dir": str(tmp_path / "sp"),
                    "train_dir": str(tmp_path / "train"), "runs": str(tmp_path / "runs"),
                    "metrics": str(tmp_path / "metrics"), "parallel": {"mode": "processes", "workers": 5, "threads": 8},
                    "require_holdout": False}}
    (r / "league.json").write_text(json.dumps(cfg))
    lg = league.init(r)
    pt, onnx = tmp_path / "g.pt", tmp_path / "g.onnx"
    pt.write_bytes(b"pt")
    onnx.write_bytes(b"onnx")
    league.register(lg, "gen0", str(pt), str(onnx), "abc123", bootstrap=True)
    # the bootstrap champion has no benchmark to compare with (a promotion needs one since 2026-12-17: waived here)
    (r / "alarm-waivers.json").write_text(json.dumps([{"alarm": "benchmark-missing", "from": "gen1",
                                                       "reason": "test: the bootstrap champion has no benchmark"}]))
    return r


@needs_torch
def test_full_generation_and_rerun_is_a_no_op(root):
    f = Fake()
    lp = loop.Loop(root, executor=f)
    assert lp.gen == "gen1" and lp.champion == "gen0"
    assert lp.run() == "finished"
    kinds = [k for k, _ in f.calls]
    assert kinds.count("selfplay") == 5
    assert kinds[5:] == ["magicdosa.league",  # pregame metrics of the champion's self-play (collect)
                         "input-coverage", "magicdosa.finetune", "magicdosa.export", "magicdosa.league", "magicdosa.league",
                         "magicdosa.league", "magicdosa.league",  # register, alarms (policy), value-trend, pregame metrics
                         "league-at-promote", "league-at-bench", "magicdosa.league", "magicdosa.league",
                         "magicdosa.league", "magicdosa.league_report"]
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    assert list(st["steps"]) == loop.STEPS and st["finished"] and st["steps"]["selfplay"]["games"] == 500
    assert st["steps"]["input-coverage"]["unread_unexpected"] == 0
    assert st["steps"]["promote"]["outcome"] == "promoted"
    assert st["steps"]["train"]["train_start"] == "gen0"  # recorded at training, passed to register (12-03 item 4)
    reg = [j for k, j in f.calls if k == "magicdosa.league" and "register" in j["argv"]][0]["argv"]
    assert reg[reg.index("--train-start") + 1] == "gen0"
    lg = league.League(root)
    assert lg.state["generations"]["gen1"]["train_start"]["generation"] == "gen0"
    assert lg.state["champion"] == "gen1" and league.buffer_runs(lg) == [st["steps"]["selfplay"]["run"]]
    assert (root / "progress.md").exists()
    assert json.loads((lg.gen_dir("gen0") / "pregame.json").read_text())["play"]["games"] == 0  # empty fake shards
    assert "observation_failures" not in st
    assert "## Search health" in (root / "progress.md").read_text(encoding="utf-8")  # 12-03 item 5, in the report
    assert lg.state["search_health_baseline"]["generation"] == "gen1"
    # a new run starts the next generation; the finished one is not touched
    f2 = Fake()
    assert loop.Loop(root, executor=f2).gen == "gen2"
    assert loop.Loop(root, gen="gen1", executor=f2).run() == "finished" and f2.calls == []


def test_selfplay_props_and_seeds(root):
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert [u[1:] for u in plan["units"]] == [(0, 42), (42, 42), (84, 42), (126, 42), (168, 42)]  # 209 matches
    assert "-Dmagicdosa.search.gumbelNoise=true" in plan["props"]
    assert "-Dmagicdosa.agentPolicyA=search" in plan["props"] and "-Dmagicdosa.agentPolicyB=search" in plan["props"]
    assert sum("gen0" in p and "leafModel" in p for p in plan["props"]) == 2
    job = lp.unit_job("u1", 42, 42, plan)
    assert f"-Dmagicdosa.seedBase={plan['seed']}" in job["argv"] and "-Dmagicdosa.firstMatch=42" in job["argv"]
    assert any(a.startswith("-Dmagicdosa.seedLedger=") for a in job["argv"])  # leak audit L3
    assert job["cwd"].endswith("forge-gui") and job["argv"][-1] == "sgen1-"


def test_selfplay_refuses_the_policy_prior_without_prior_health(root):
    cfg = json.loads((root / "league.json").read_text())
    cfg["selfplay"] = {"props": ["-Dmagicdosa.search.gumbelNoise=true", "-Dmagicdosa.search.prior=policy"]}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="prior=policy refused: gen0 has no prior-health verdict"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    lg = league.League(root)
    (lg.gen_dir("gen0") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t"}))
    assert "-Dmagicdosa.search.prior=policy" in loop.Loop(root, executor=Fake()).selfplay_plan()["props"]


def test_search_props_reach_both_selfplay_sides_and_keep_the_prior_health_refusal(root):
    # league.json search.props (2026-12-05): every search-mode side, self-play too, as that side's own property
    cfg = json.loads((root / "league.json").read_text())
    cfg["search"] = {"props": ["-Dmagicdosa.search.prior=policy"]}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="prior=policy refused: gen0 has no prior-health verdict"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    lg = league.League(root)
    (lg.gen_dir("gen0") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t"}))
    props = loop.Loop(root, executor=Fake()).selfplay_plan()["props"]
    assert "-Dmagicdosa.sideA.magicdosa.search.prior=policy" in props
    assert "-Dmagicdosa.sideB.magicdosa.search.prior=policy" in props


def test_the_quiet_playout_cut_reaches_both_selfplay_sides(root):
    # 2026-12-15 (protocol 52): the cap and the quiet cut together in search.props, self-play and holdout alike
    cfg = json.loads((root / "league.json").read_text())
    keys = ["search.turnPlayoutMaxRequests=1", "search.turnPlayoutCutQuiet=true"]
    cfg["search"] = {"props": ["-Dmagicdosa." + k for k in keys]}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    holdout = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")
    for plan in (lp.selfplay_plan(), holdout):
        for side in ("A", "B"):
            assert all(f"-Dmagicdosa.side{side}.magicdosa.{k}" in plan["props"] for k in keys)


@needs_torch
def test_failure_then_resume_skips_finished_steps(root):
    f = Fake(fail={"magicdosa.finetune"})
    with pytest.raises(loop.StepFailed, match="training"):
        loop.Loop(root, executor=f).run()
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    assert list(st["steps"]) == ["selfplay", "search-health", "collect", "input-coverage"]
    f2 = Fake()
    with pytest.raises(loop.StepFailed, match="--gen gen1"):  # never resumed unnamed (audit 1214 P13)
        loop.Loop(root, executor=f2).run()
    assert loop.Loop(root, gen="gen1", executor=f2).run() == "finished"
    assert [k for k, _ in f2.calls][0] == "magicdosa.finetune"
    assert len(league.League(root).state["selfplay"]) == 1  # collect not repeated


@needs_torch
def test_stop_file_halts_at_the_next_step_boundary(root):
    f = Fake()
    lp = loop.Loop(root, gen="gen1", executor=f)
    assert lp.run(until="train") == "export"
    (root / "STOP").write_text("")
    assert loop.Loop(root, gen="gen1", executor=f).run() == "stopped"
    assert "export" not in json.loads((root / "loop" / "gen1" / "state.json").read_text())["steps"]
    (root / "STOP").unlink()
    assert loop.Loop(root, gen="gen1", executor=f).run() == "finished"


def test_crashed_unit_is_moved_aside_and_retried(root, tmp_path):
    f = Fake(crash_units=2)
    lp = loop.Loop(root, executor=f)
    lp.run(until="selfplay")
    assert [k for k, _ in f.calls].count("selfplay") == 7
    assert not any(".crashed" in p.name for p in (tmp_path / "sp" / "gen1").iterdir())  # moved out of the run
    assert sorted(p.name for p in (tmp_path / "sp" / "gen1.crashed").iterdir()) == ["u0.1", "u1.1"]


def test_crashed_units_never_reach_training(root, tmp_path):
    from magicdosa import finetune
    run = tmp_path / "sp" / "gen1"
    for rel in ("u0/shards-x1-A/s-0-g1.arrow", "u0.crashed.1/shards-x1-A/s-0-g1.arrow",
                "c4.unfinished/shards-x1-B/s-4-g1.arrow", "repro/s-0-g1.arrow"):
        (run / rel).parent.mkdir(parents=True, exist_ok=True)
        (run / rel).write_bytes(b"")
    split = finetune.split_runs([run], 0.1, 0.1)
    assert [p.relative_to(run).as_posix() for v in split.values() for p in v] == ["u0/shards-x1-A/s-0-g1.arrow"]
    # a restarted loop process numbers its attempts from 1 again: the move picks the next free name
    lp = loop.Loop(root, executor=Fake())
    for _ in range(2):
        (run / "u3").mkdir(parents=True, exist_ok=True)
        lp.move_crashed(run / "u3")
    assert sorted(p.name for p in lp.crashed_dir().iterdir()) == ["u3.1", "u3.2"]


def test_short_selfplay_adds_a_unit(root):
    f = Fake(games_per_unit=90)  # 5 x 90 = 450 < 500
    lp = loop.Loop(root, executor=f)
    lp.run(until="selfplay")
    jobs = [j for k, j in f.calls if k == "selfplay"]
    assert len(jobs) == 6 and "-Dmagicdosa.firstMatch=210" in jobs[-1]["argv"]
    assert json.loads((root / "loop" / "gen1" / "state.json").read_text())["steps"]["selfplay"]["games"] == 540


def test_threads_mode(root):
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"]["mode"] = "threads"
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert plan["units"] == [("u0", 0, 209)] and "-Dmagicdosa.h2hThreads=8" in plan["props"]
    assert lp.league_at("promote")["env"] == {"NO_DECIDE": "1", "LEAGUE_THREADS": "8", "LEAGUE_AGENT_XMX": "2g"}


def test_chain_scripts_override(root, tmp_path):
    lp = loop.Loop(root, executor=Fake())
    assert Path(lp.league_at("bench")["argv"][1]).parent == Path(lp.cfg["chain_dir"])
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["chain_scripts"] = str(tmp_path / "chain-frozen")
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    assert Path(lp.league_at("bench")["argv"][1]) == tmp_path / "chain-frozen" / "league-at.sh"
    assert "chain-frozen" not in lp.classpath()  # builds and cp-template.txt stay in chain_dir


def test_dry_run_prints_every_command_and_writes_nothing(root):
    out = io.StringIO()
    lp = loop.Loop(root, executor=loop.DryRun(out), dry_run=True)
    assert lp.run() == "finished"
    text = out.getvalue()
    assert text.count("magicdosa.runner.forge.harness.HeadToHead") == 5
    for piece in ("magicdosa.finetune", "--league-config", "magicdosa.export", "league register", "league-at.sh",
                  "NO_DECIDE=1", "bench-summary", "promote", "magicdosa.league_report", "add-selfplay"):
        assert piece in text.replace("magicdosa.league register", "league register"), piece
    assert not (root / "loop").exists()
    assert league.League(root).state["generations"].keys() == {"gen0"}


def test_holdout_run_on_its_own_seed_block_before_the_first_generation(root):
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["require_holdout"] = True
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="no holdout"):
        loop.Loop(root, executor=Fake()).run()
    sample = (Path(__file__).parent / "data" / "sample-shard.arrow").read_bytes()
    lp = loop.Loop(root, executor=Fake(shard=sample))
    assert lp.make_holdout() == 5  # one shard per unit
    lg = league.League(root)
    assert lg.state["holdout"][-1]["definition"]["runs"] == [str(lp.holdout_dir())]
    assert "holdout-gen0" in lg.state["seed_blocks"]
    with pytest.raises(loop.StepFailed, match="never changes"):
        loop.Loop(root, executor=Fake(shard=sample)).make_holdout()
    f = Fake()
    assert loop.Loop(root, executor=f).run(until="train") == "export"  # the fake checkpoints cannot run the alarms
    train = [j for k, j in f.calls if k == "magicdosa.finetune"][0]["argv"]
    assert "--exclude" in train and str(lp.holdout_dir()) not in train  # never in the buffer
    assert train[train.index("--league-config") + 1].endswith("league.json")  # each option keeps its value
    assert train[train.index("--exclude") + 1].endswith("holdout.txt")
    assert train[train.index("--init") + 1].endswith(str(Path("gen0") / "model.pt"))  # nothing rejected yet: the champion
    seeds = league.League(root).state["seed_blocks"]
    assert seeds["holdout-gen0"] == 9_000_000 != seeds["selfplay-gen1"]  # the reserved holdout block


def test_holdout_refuses_unreadable_shards(root):
    cfg = json.loads((root / "league.json").read_text())
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(SystemExit, match="holdout refused"):
        loop.Loop(root, executor=Fake(shard=b"not arrow")).make_holdout()


def test_selfplay_units_with_problems_hold_the_step(root):
    f = Fake(unit_tail="unintended fallbacks: 2 {x=2}\nRESULT FAIL\n")
    with pytest.raises(loop.StepFailed, match="not accepted .*unintended fallbacks 2, RESULT FAIL"):
        loop.Loop(root, gen="gen1", executor=f).run(until="selfplay")
    assert "selfplay" not in json.loads((root / "loop" / "gen1" / "state.json").read_text())["steps"]
    lp = loop.Loop(root, gen="gen1", executor=Fake(), accept_selfplay="looked at the two fallbacks")
    lp.run(until="selfplay")  # the finished units are kept; accepted with the reason recorded
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    assert "selfplay" in st["steps"] and st["accepted"][0]["reason"] == "looked at the two fallbacks"


@needs_torch
def test_promote_step_after_an_applied_promotion_is_not_repeated(root):
    f = Fake()
    lp = loop.Loop(root, gen="gen1", executor=f)
    lp.run(until="promote")
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    del st["steps"]["promote"]  # the loop died after league promote, before its mark
    (root / "loop" / "gen1" / "state.json").write_text(json.dumps(st))
    f2 = Fake()
    assert loop.Loop(root, gen="gen1", executor=f2).run() == "finished"
    assert not any("promote" in j["argv"] for _, j in f2.calls)  # no second league promote
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    assert st["steps"]["promote"]["outcome"] == "promoted" and st["steps"]["promote"]["recorded"]


def test_champion_change_mid_generation_is_refused(root, tmp_path):
    lp = loop.Loop(root, gen="gen1", executor=Fake())
    lp.run(until="train")
    lg = league.League(root)
    pt, onnx = tmp_path / "x.pt", tmp_path / "x.onnx"
    pt.write_bytes(b"pt")
    onnx.write_bytes(b"onnx")
    league.register(lg, "other", str(pt), str(onnx), "b")
    lg.state["generations"]["gen0"]["status"] = "rolled back"
    lg.state["generations"]["other"]["status"] = "champion"
    lg.state["champion"] = "other"
    lg.save()
    with pytest.raises(loop.StepFailed, match="started with champion gen0, the league's champion is now other"):
        loop.Loop(root, gen="gen1", executor=Fake()).run()


def test_selfplay_randomizes_only_the_seats_whose_deck_is_on(root):
    # 2026-12-07 (replaces 11-30): per deck and seat. Every deck starts off; a deck that is on with its p / f gives its
    # seat (its side's own agent-core) the properties; the holdout never; shared props for both seats are refused.
    lp = loop.Loop(root, executor=Fake())
    assert not league.budget_random_props(lp.selfplay_plan()["props"])  # all off: nothing changes
    cfg = json.loads((root / "league.json").read_text())
    cfg["budget_random"] = {"on": ["RakdosMidrange.dck"],  # turned on by hand (league.json), never automatically
                            "settings": {"RakdosMidrange.dck": {"full_budget_p": 0.5, "reduced_budget_fraction": 0.25}}}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    assert not league.budget_random_props(lp.selfplay_plan()["props"])  # Rakdos on, self-play is the Izzet mirror
    cfg["budget_random"]["on"].append("IzzetProwess.dck")
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    assert not league.budget_random_props(lp.selfplay_plan()["props"])  # Izzet on, but no p / f yet
    cfg["budget_random"]["settings"]["IzzetProwess.dck"] = {"full_budget_p": 0.25, "reduced_budget_fraction": 0.25}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    props = lp.selfplay_plan()["props"]
    assert league.budget_random_props(props) == [
        "-Dmagicdosa.sideA.magicdosa.search.fullBudgetP=0.25", "-Dmagicdosa.sideA.magicdosa.search.reducedBudgetFraction=0.25",
        "-Dmagicdosa.sideB.magicdosa.search.fullBudgetP=0.25", "-Dmagicdosa.sideB.magicdosa.search.reducedBudgetFraction=0.25"]
    holdout = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")
    assert not league.budget_random_props(holdout["props"])
    assert "-Dmagicdosa.search.gumbelNoise=true" in holdout["props"]
    cfg["selfplay"] = {"props": ["-Dmagicdosa.search.gumbelNoise=true", "-Dmagicdosa.search.fullBudgetP=0.25"]}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="turns on per deck"):
        loop.Loop(root, executor=Fake()).selfplay_plan()


def test_agent_gc_args_by_parallel_mode():
    assert loop.heap_mb("4g") == 4096 and loop.heap_mb("2048m") == 2048
    run = loop.Loop.__new__(loop.Loop)
    run.cfg = {"parallel": {"mode": "threads"}, "agent_xmx": "4g"}
    assert run.agent_gc_args() == "-XX:+UseParallelGC -XX:ParallelGCThreads=4 -Xmn2560m"
    run.cfg["agent_young"] = "1g"
    assert run.agent_gc_args() == "-XX:+UseParallelGC -XX:ParallelGCThreads=4 -Xmn1024m"
    run.cfg = {"parallel": {"mode": "processes"}, "agent_xmx": "2g"}
    assert run.agent_gc_args() == "-XX:ParallelGCThreads=2 -XX:ConcGCThreads=1"


def test_unit_games_sums_the_lanes_of_a_threads_unit(tmp_path):
    # threads mode (h2hThreads): one "matches= games=" line per lane; the first lane alone undercounted the holdout
    # (12-03: 15 of 105 games), so the loop added units until it gave up
    lanes = [15, 16, 14, 14, 16, 14, 16]
    (tmp_path / "summary.txt").write_text("match hgen0-0: x1-A in seat 0; games won x1-A 2, x1-B 1\n" + "".join(
        f"IzzetProwess.dck (agent, random) vs IzzetProwess.dck (Forge AI): matches=6 games={g} errors=0\n"
        for g in lanes) + "RESULT PASS\n")
    assert loop.Loop.unit_games(tmp_path) == 105
    (tmp_path / "summary.txt").write_text("x vs y: matches=40 games=97 errors=0\nRESULT PASS\n")
    assert loop.Loop.unit_games(tmp_path) == 97
    assert loop.Loop.unit_games(tmp_path / "none") is None


# ---------------------------------------------------------------- multi-deck self-play (2026-12-07)

FOUR = ["IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck"]


def _all_decks(root, **mu):
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["selfplay_matchups"] = {"mode": "all", "decks": FOUR, **mu}
    (root / "league.json").write_text(json.dumps(cfg))


class SeatedFake(Fake):
    """Writes HeadToHead's real summary lines for the unit's decks: deck0 (seat 0) wins `seat0` of every 3 games."""

    def __init__(self, seat0=2, **kw):
        super().__init__(**kw)
        self.seat0 = seat0
        self.batches = []

    def run(self, jobs):
        self.batches.append(len(jobs))
        return super().run(jobs)

    def do_selfplay(self, j):
        a = j["argv"]
        i = a.index("magicdosa.runner.forge.harness.HeadToHead")
        d0, d1, matches = a[i + 2], a[i + 3], int(a[i + 4])
        out = Path(j["out"])
        out.mkdir(parents=True, exist_ok=True)
        games = 3 * matches
        won = self.seat0 * matches
        sched = [x.split("=", 1)[1] for x in a if x.startswith("-Dmagicdosa.h2hSchedule=")]
        if sched:  # a one-JVM unit: per-match lines with their decks, one lane line per seated matchup
            first = int([x for x in a if x.startswith("-Dmagicdosa.firstMatch=")][0].split("=")[1])
            rows = [ln.split() for ln in Path(sched[0]).read_text().splitlines()]
            rows = [r for r in rows if first <= int(r[0]) < first + matches]
            assert len(rows) == matches
            per, lanes = [], {}
            for m, x, y, *_n in rows:
                per.append(f"match s{m}: x1-A in seat 0 ({x} vs {y}); games won x1-A {self.seat0}, x1-B "
                           f"{3 - self.seat0}\n")
                lanes[(x, y)] = lanes.get((x, y), 0) + 1
            (out / "summary.txt").write_text("".join(per)
                + f"seat 0 won {won} of {games} games with x1-A in it, 0 of 0 with x1-B in it\n"
                + "".join(f"{x} (agent, random) vs {y} (Forge AI): matches={n} games={3 * n} errors=0\n"
                          for (x, y), n in lanes.items()) + self.unit_tail)
            return 0
        (out / "summary.txt").write_text(
            f"seat 0 won {won} of {games} games with x1-A in it, 0 of 0 with x1-B in it\n"
            f"{d0} (agent, random) vs {d1} (Forge AI): matches={matches} games={games} errors=0\n" + self.unit_tail)
        return 0


def _has_multideck_holdout(root):
    lg = league.League(root)
    lg.state.setdefault("holdout", []).append({"label": "multideck", "definition": {"kind": "runs", "runs": []}})
    lg.save()


def test_single_mode_is_the_izzet_mirror_as_before(root):
    plan = loop.Loop(root, executor=Fake()).selfplay_plan()
    assert "matchups" not in plan and "-Dmagicdosa.h2hFixedSeats=true" not in plan["props"]
    job = loop.Loop(root, executor=Fake()).unit_job("u0", 0, 42, plan)
    i = job["argv"].index("magicdosa.runner.forge.harness.HeadToHead")
    assert job["argv"][i + 2:i + 4] == ["IzzetProwess.dck", "IzzetProwess.dck"]


def test_all_decks_lay_out_ten_matchups_with_both_seatings(root):
    _all_decks(root, games=500)
    plan = loop.Loop(root, executor=Fake()).selfplay_plan()
    units = plan["units"]
    assert len(units) == 16  # 4 mirrors + 6 cross pairs in both seatings
    assert sum(u[2] for u in units) == 209 and plan["jobs"] == 5
    assert sorted((u[1], u[1] + u[2]) for u in units)[0][0] == 0
    keys = sorted(k for u in units for k in range(u[1], u[1] + u[2]))
    assert keys == list(range(209))  # each match key of the seed block once
    per = {}
    for name, _f, n in units:
        d0, d1 = plan["decks"][name]
        per.setdefault(league.matchup_key(d0, d1), []).append(n)
        assert name.endswith(f"-{league.deck_stem(d0)}-{league.deck_stem(d1)}")
    assert len(per) == 10 and all(sum(v) in (20, 21) for v in per.values())  # balanced
    assert all(abs(v[0] - v[1]) <= 1 for k, v in per.items() if len(v) == 2)  # each deck in seat 0 for half
    assert "-Dmagicdosa.h2hFixedSeats=true" in plan["props"]
    again = loop.Loop(root, executor=Fake()).selfplay_plan()
    assert again["units"] == units and again["decks"] == plan["decks"]  # seeded: reproducible
    name, first, n = units[3]
    job = loop.Loop(root, executor=Fake()).unit_job(name, first, n, plan)
    i = job["argv"].index("magicdosa.runner.forge.harness.HeadToHead")
    assert tuple(job["argv"][i + 2:i + 4]) == plan["decks"][name]
    assert f"-Dmagicdosa.firstMatch={first}" in job["argv"] and job["argv"][i + 5].endswith(name)


def test_matchup_weights_and_refusals(root):
    _all_decks(root, games=500, weights={"Yawgmoth.dck|Yawgmoth.dck": 0, "IzzetProwess.dck|IzzetProwess.dck": 3})
    plan = loop.Loop(root, executor=Fake()).selfplay_plan()
    per = {}
    for name, _f, n in plan["units"]:
        k = league.matchup_key(*plan["decks"][name])
        per[k] = per.get(k, 0) + n
    assert "Yawgmoth.dck|Yawgmoth.dck" not in per and len(per) == 9
    assert per["IzzetProwess.dck|IzzetProwess.dck"] in (57, 58)  # 3 / 11 of 209
    _all_decks(root, weights={"Yawgmoth.dck|AzoriousControl.dck": 1})
    with pytest.raises(loop.StepFailed, match="name order"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    _all_decks(root, weights={"AzoriousControl.dck|Brood.dck": 1})
    with pytest.raises(loop.StepFailed, match="outside"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["selfplay_matchups"] = {"mode": "both"}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="'single' or 'all'"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    _all_decks(root, weights={"IzzetProwess.dck|Yawgmoth.dck": -1})
    with pytest.raises(loop.StepFailed, match="below 0"):
        loop.Loop(root, executor=Fake()).selfplay_plan()


def test_cross_deck_units_randomize_only_the_side_whose_deck_is_on(root):
    # side A always plays deck0 and side B deck1 (h2hFixedSeats), so a side's own properties follow its deck
    _all_decks(root)
    cfg = json.loads((root / "league.json").read_text())
    cfg["budget_random"] = {"on": ["RakdosMidrange.dck"],
                            "settings": {"RakdosMidrange.dck": {"full_budget_p": 0.5, "reduced_budget_fraction": 0.25}}}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert not league.budget_random_props(plan["props"])  # nothing shared by both seats
    seen = set()
    for name, first, n in plan["units"]:
        d0, d1 = plan["decks"][name]
        job = lp.unit_job(name, first, n, plan)
        r = league.budget_random_props(job["argv"])
        sides = {p.split(".")[1] for p in r}
        assert sides == ({"sideA"} if d0 == "RakdosMidrange.dck" else set()) | (
            {"sideB"} if d1 == "RakdosMidrange.dck" else set()), (d0, d1, r)
        assert all(p.endswith(("fullBudgetP=0.5", "reducedBudgetFraction=0.25")) for p in r)
        seen.add(frozenset(sides))
    assert seen == {frozenset(), frozenset({"sideA"}), frozenset({"sideB"}), frozenset({"sideA", "sideB"})}
    holdout = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")
    assert not league.budget_random_props(holdout["props"])  # the holdout stays full budget


def test_all_mode_plays_1000_games_and_single_mode_keeps_the_generation_size(root):
    plan = loop.Loop(root, executor=Fake()).selfplay_plan()
    assert plan["games"] == 500  # generation.games
    _all_decks(root)
    plan = loop.Loop(root, executor=Fake()).selfplay_plan()
    assert plan["games"] == 1000 and sum(u[2] for u in plan["units"]) == 417  # ceil(1000 / 2.4)


def test_threads_mode_one_jvm_plays_every_matchup_of_a_budget_setting_on_its_lanes(root):
    # 2026-12-07 item 6: one HeadToHead JVM per budget setting, its decks per match from a schedule file
    _all_decks(root)
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"] = {"mode": "threads", "workers": 5, "threads": 8}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert [u[0] for u in plan["units"]] == ["u0-mix"] and plan["units"][0][1:] == (0, 417)  # every deck off: one unit
    job = lp.unit_job(*plan["units"][0], plan)
    assert "-Dmagicdosa.h2hThreads=8" in job["argv"] and "-Dmagicdosa.h2hFixedSeats=true" in job["argv"]
    f = Path([x for x in job["argv"] if x.startswith("-Dmagicdosa.h2hSchedule=")][0].split("=", 1)[1])
    rows = [ln.split() for ln in f.read_text().splitlines()]
    assert [int(r[0]) for r in rows] == list(range(417))
    same = league.matchup_layout(FOUR, {}, 417, plan["seed"])  # the processes-mode layout, in one file
    laid = [(d0, d1) for d0, d1, n in same for _ in range(n)]
    got = [tuple(r[1:]) for r in rows]
    assert sorted(got) == sorted(laid) and got != laid  # the same matches, shuffled (audit 1214 P1)
    # a deck on with its ratio: its matchups split by both sides' budget settings, one unit each, keys contiguous
    cfg["budget_random"] = {"on": ["RakdosMidrange.dck"],
                            "settings": {"RakdosMidrange.dck": {"full_budget_p": 0.5, "reduced_budget_fraction": 0.25}}}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert len(plan["units"]) == 4 and sum(u[2] for u in plan["units"]) == 417
    assert [u[1] for u in plan["units"]] == [0] + [sum(u[2] for u in plan["units"][:k]) for k in range(1, 4)]
    for name, first, n in plan["units"]:
        job = lp.unit_job(name, first, n, plan)
        f = Path([x for x in job["argv"] if x.startswith("-Dmagicdosa.h2hSchedule=")][0].split("=", 1)[1])
        sides = {p.split(".")[1] for p in league.budget_random_props(job["argv"])}
        for _m, d0, d1 in (ln.split() for ln in f.read_text().splitlines()):
            assert sides == ({"sideA"} if d0 == "RakdosMidrange.dck" else set()) | (
                {"sideB"} if d1 == "RakdosMidrange.dck" else set())


def test_threads_mode_without_one_jvm_runs_one_matchup_unit_at_a_time_with_its_lanes(root):
    _all_decks(root, one_jvm=False)
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"] = {"mode": "threads", "workers": 5, "threads": 8}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert plan["jobs"] == 1 and not any(p.startswith("-Dmagicdosa.h2hThreads=") for p in plan["props"])
    name, first, n = plan["units"][0]
    assert f"-Dmagicdosa.h2hThreads={min(8, n)}" in lp.unit_job(name, first, n, plan)["argv"]


def test_multi_deck_selfplay_records_matchups_in_state_and_progress(root):
    _all_decks(root, games=500)
    _has_multideck_holdout(root)
    f = SeatedFake(seat0=2, games_per_unit=0)
    lp = loop.Loop(root, executor=f)
    lp.step_selfplay()
    assert f.batches and max(f.batches) <= 5 and sum(f.batches) == 16  # in batches of the workers
    st = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    mu = st["steps"]["selfplay"]["matchups"]
    assert len(mu) == 10 and sum(m["matches"] for m in mu.values()) == 209
    assert all(abs(m["seat0_rate"] - 2 / 3) < 1e-9 for m in mu.values())
    cross = mu["AzoriousControl.dck|IzzetProwess.dck"]
    assert cross["first_rate"] is not None and mu["Yawgmoth.dck|Yawgmoth.dck"]["first_rate"] is None
    lg = league.League(root)
    league.add_selfplay(lg, "gen0", [str(lp.selfplay_dir())])
    md = league_report.matchup_markdown(lg)
    assert md.count("| gen0 |") == 10 and "AzoriousControl.dck vs IzzetProwess.dck" in md and "66.7%" in md


def test_one_jvm_selfplay_records_each_matchup_from_the_match_lines(root):
    _all_decks(root)
    _has_multideck_holdout(root)
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"] = {"mode": "threads", "workers": 5, "threads": 8}
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=SeatedFake(seat0=2))
    lp.step_selfplay()
    mu = json.loads((root / "loop" / "gen1" / "state.json").read_text())["steps"]["selfplay"]["matchups"]
    assert len(mu) == 10 and sum(m["matches"] for m in mu.values()) == 417
    assert all(abs(m["seat0_rate"] - 2 / 3) < 1e-9 for m in mu.values())


def test_one_jvm_round_splits_into_shuffled_sequential_units_and_mixes_top_ups(root):
    # audit 1214 L1/P1/P4
    _all_decks(root)
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"] = {"mode": "threads", "workers": 1, "threads": 8}
    cfg["loop"]["selfplay_matchups"]["units"] = 4
    (root / "league.json").write_text(json.dumps(cfg))
    lp = loop.Loop(root, executor=Fake())
    plan = lp.selfplay_plan()
    assert [u[0] for u in plan["units"]] == ["u0-mix", "u1-mix", "u2-mix", "u3-mix"] and plan["jobs"] == 1
    assert [u[1] for u in plan["units"]][1:] == [u[1] + u[2] for u in plan["units"]][:-1]
    sched = lambda name: [tuple(l.split()[1:]) for l in (Path(plan["out"]) / f"{name}.schedule.txt").read_text().splitlines()]
    assert all(len(set(sched(u[0]))) >= 10 for u in plan["units"])  # every unit mixes the matchups
    units = list(plan["units"])
    last = units[-1]
    lp.top_up(plan, units, last[1] + last[2], 40)
    assert units[4][:2] == ("u4-mix", last[1] + last[2]) and len(set(sched("u4-mix"))) >= 10


def test_a_unit_whose_agent_core_died_is_not_finished(tmp_path):
    (tmp_path / "summary.txt").write_text("matches=2 games=4\nfailed matches: 1 [s-1: agent-core x1-A exited with code 3]\n")
    assert loop.Loop.agent_died(tmp_path)
    (tmp_path / "summary.txt").write_text("agent-core restarts (a stuck Forge thread it could not end): 1\nRESULT PASS\n")
    assert not loop.Loop.agent_died(tmp_path)


def test_blocks_reserved_later_are_skipped_by_the_allocator(root):
    lg = league.League(root)
    nxt = lg.state["next_seed"]
    lg.reserved_blocks()
    lg.config["seeds"].setdefault("reserved", {})["priorcheck"] = nxt
    assert lg.seeds_for("a-new-run") == nxt + lg.config["seeds"]["block"]


def test_switch_to_all_plays_the_multideck_holdout_once_with_the_full_budget(root, monkeypatch):
    # 2026-12-07 item 1: the champion of the switch plays every matchup (weights ignored, 20 games each), full budget,
    # added with holdout-add as "multideck"; the Izzet holdout stays
    monkeypatch.setattr(league, "check_holdout", lambda lg, paths: None)
    _all_decks(root, weights={"Yawgmoth.dck|Yawgmoth.dck": 0})
    cfg = json.loads((root / "league.json").read_text())
    cfg["budget_random"] = {"on": ["IzzetProwess.dck"],
                            "settings": {"IzzetProwess.dck": {"full_budget_p": 0.25, "reduced_budget_fraction": 0.25}}}
    (root / "league.json").write_text(json.dumps(cfg))
    f = SeatedFake(seat0=2)
    lp = loop.Loop(root, executor=f)
    n = lp.make_multideck_holdout()
    hold = [j for k, j in f.calls if k == "selfplay"]
    assert all(not league.budget_random_props(j["argv"]) for j in hold)  # full budget
    out = Path(lp.cfg["selfplay_dir"]) / "holdout-multideck-gen0"
    per = league.selfplay_matchups([out])
    assert len(per) == 10 and all(m["matches"] == 9 for m in per.values())  # ceil(20 / 2.4), Yawgmoth mirror too
    lg = league.League(root)
    e = lg.state["holdout"][-1]
    assert e["label"] == "multideck" and e["definition"]["runs"] == [str(out)] and n == e["shards"]
    with pytest.raises(loop.StepFailed, match="already"):
        loop.Loop(root, executor=f).make_multideck_holdout()
    seed = lg.state["seed_blocks"]["holdout-multideck-gen0"]
    assert seed != lg.state["seed_blocks"].get("holdout-gen0")


def test_exploration_mulligans_are_on_self_play_only(root):
    # user decision 2026-12-08: 10% exploration mulligans in self-play (both seats), never on the holdout or any
    # evaluation run; the property is set from selfplay.explore_mulligan and refused in the props lists
    lp = loop.Loop(root, executor=Fake())
    assert league.explore_mulligan_props(lp.selfplay_plan()["props"]) == ["-Dmagicdosa.pregame.exploreMulligan=0.1"]
    holdout = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")
    assert not league.explore_mulligan_props(holdout["props"])
    with pytest.raises(SystemExit, match="exploration mulligans are for self-play only"):
        league.check_full_budget([{"run": "x", "props": ["-Dmagicdosa.sideA.magicdosa.pregame.exploreMulligan=0.1"]}],
                                 "gate")
    cfg = json.loads((root / "league.json").read_text())
    cfg["selfplay"] = {"explore_mulligan": 0}
    (root / "league.json").write_text(json.dumps(cfg))
    assert not league.explore_mulligan_props(loop.Loop(root, executor=Fake()).selfplay_plan()["props"])
    cfg["selfplay"] = {"props": ["-Dmagicdosa.pregame.exploreMulligan=0.2"]}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="exploration mulligans in search.props / selfplay.props are refused"):
        loop.Loop(root, executor=Fake()).selfplay_plan()


def test_random_sideboarding_is_on_self_play_only(root, monkeypatch):
    # audit 1214 D1 (user 12-14: from generation 1): self-play runs sideboard at random, both seats; the holdout and evaluation runs
    # never do, and the property is refused in the props lists
    lp = loop.Loop(root, executor=Fake())
    assert league.sideboard_props(lp.selfplay_plan()["props"]) == ["-Dmagicdosa.sideboard=random"]
    holdout = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")
    assert not league.sideboard_props(holdout["props"])
    with pytest.raises(SystemExit, match="random sideboarding is for self-play only"):
        league.check_full_budget([{"run": "x", "props": ["-Dmagicdosa.sideB.magicdosa.sideboard=random"]}], "gate")
    cfg = json.loads((root / "league.json").read_text())
    cfg["selfplay"] = {"sideboard": "none"}
    (root / "league.json").write_text(json.dumps(cfg))
    assert not league.sideboard_props(loop.Loop(root, executor=Fake()).selfplay_plan()["props"])
    cfg["selfplay"] = {"props": ["-Dmagicdosa.sideboard=random"]}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="sideboarding in search.props / selfplay.props is refused"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    cfg["selfplay"] = {"sideboard": "forge"}
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="random or none"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    _all_decks(root)
    f = SeatedFake(seat0=2)
    monkeypatch.setattr(league, "check_holdout", lambda lg, paths: None)
    cfg["selfplay"] = {}
    (root / "league.json").write_text(json.dumps(cfg))
    loop.Loop(root, executor=f).make_multideck_holdout()
    hold = [j for k, j in f.calls if k == "selfplay"]
    assert hold and all(not league.sideboard_props(j["argv"]) for j in hold)


def test_multideck_holdout_gets_no_exploration_mulligans(root, monkeypatch):
    # the multi-deck holdout is an evaluation run: no exploration mulligans (2026-12-08), like the Izzet holdout
    monkeypatch.setattr(league, "check_holdout", lambda lg, paths: None)
    _all_decks(root)
    f = SeatedFake(seat0=2)
    loop.Loop(root, executor=f).make_multideck_holdout()
    hold = [j for k, j in f.calls if k == "selfplay"]
    assert hold and all(not league.explore_mulligan_props(j["argv"]) for j in hold)


def _register_cand(root, tmp_path, name="gen1a"):
    lg = league.League(root)
    pt, onnx = tmp_path / f"{name}.pt", tmp_path / f"{name}.onnx"
    pt.write_bytes(b"pt")
    onnx.write_bytes(b"onnx")
    league.register(lg, name, str(pt), str(onnx), "abc123")  # a candidate, not the champion
    return lg


def _set_selfplay(root, **kv):
    cfg = json.loads((root / "league.json").read_text())
    cfg.setdefault("selfplay", {}).update(kv)
    (root / "league.json").write_text(json.dumps(cfg))


def test_selfplay_model_gen_default_is_the_champion(root):
    lp = loop.Loop(root, executor=Fake())
    assert lp.selfplay_player() == "gen0"
    assert sum("gen0" in p and "leafModel" in p for p in lp.selfplay_plan()["props"]) == 2


def test_selfplay_model_gen_plays_the_self_play_games_only(root, tmp_path):
    lg = _register_cand(root, tmp_path)
    _set_selfplay(root, model_gen="gen1a", props=["-Dmagicdosa.search.gumbelNoise=true"])
    lp = loop.Loop(root, executor=Fake())
    assert lp.selfplay_player() == "gen1a" and lp.champion == "gen0"
    props = lp.selfplay_plan()["props"]
    assert sum("gen1a" in p and "leafModel" in p for p in props) == 2 and not any("gen0" in p and "leafModel" in p for p in props)
    hold = lp.play_plan(10, "holdout-gen0", lp.holdout_dir(), "hgen0-", reserved="holdout")  # holdouts stay champion
    assert sum("gen0" in p and "leafModel" in p for p in hold["props"]) == 2
    assert lp.run(until="collect") == "input-coverage"
    st = json.loads((root / "loop" / lp.gen / "state.json").read_text())
    assert st["steps"]["selfplay"]["player"] == "gen1a"
    lg = league.League(root)
    assert [e["generation"] for e in lg.state["selfplay"]] == ["gen1a"]  # the buffer records who played
    assert lg.state["champion"] == "gen0"


def test_selfplay_model_gen_gets_the_champions_prior_health_refusal(root, tmp_path):
    lg = _register_cand(root, tmp_path)
    (lg.gen_dir("gen0") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t"}))  # champion passed
    _set_selfplay(root, model_gen="gen1a", props=["-Dmagicdosa.search.prior=policy"])
    with pytest.raises(loop.StepFailed, match="prior=policy refused: gen1a has no prior-health verdict"):
        loop.Loop(root, executor=Fake()).selfplay_plan()
    (lg.gen_dir("gen1a") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t"}))
    assert "-Dmagicdosa.search.prior=policy" in loop.Loop(root, executor=Fake()).selfplay_plan()["props"]


def test_selfplay_model_gen_unregistered_fails_loudly(root):
    _set_selfplay(root, model_gen="nope")
    with pytest.raises(loop.StepFailed, match="selfplay.model_gen 'nope' is not a registered generation"):
        loop.Loop(root, executor=Fake()).selfplay_plan()


def _health_shard(path, n=40, depth_max=None, skip=(), seed=0, game=None, seat=0, error=None):
    """A shard with the search-health columns: n model rows searched (depth_max per row when given), plus rows
    lost to the skip reasons listed (after the searched ones, in decision order); `error` is the shard metadata
    shadow_error line."""
    import pyarrow as pa
    rows = n + len(skip)
    cols = {"game_id": [game or path.stem] * rows, "seat": np.full(rows, seat, np.int32),
            "decision_id": np.arange(rows, dtype=np.int64),
            "decider": np.ones(rows, np.int32),
            "search_status": np.array([1] * n + [2 if r in (5, 1) else 3 for r in skip], np.int32),
            "search_skip_reason": np.array([0] * n + list(skip), np.int32),
            "search_nodes": np.full(rows, 24, np.int64)}
    if depth_max is not None:
        cols["search_depth_max"] = np.array(list(depth_max) + [0] * len(skip), np.int32)
        cols["search_depth_mean"] = np.array([max(1.0, d - 0.5) for d in depth_max] + [0.0] * len(skip), np.float32)
    t = pa.table(cols)
    if error is not None:
        t = t.replace_schema_metadata({"shadow_error": error})
    path.parent.mkdir(parents=True, exist_ok=True)
    with pa.ipc.new_file(str(path), t.schema) as w:
        w.write_table(t)


def test_search_health_metrics_and_alarms(tmp_path):
    """User decision 12-03 item 5: depth-1 share, depth, nodes, failure and shadow rates, skips by reason; alarms
    against the baseline (depth-1 share +10 points, rates 2x)."""
    from magicdosa import search_health
    _health_shard(tmp_path / "base" / "a.arrow", 40, depth_max=[3] * 36 + [1] * 4, skip=(5, 6, 4))
    (tmp_path / "base" / "cut.arrow").write_bytes(b"")        # a cut-off shard is counted, not read
    base = search_health.measure_run(tmp_path / "base")
    assert base["unreadable_shards"] == 1 and base["attempts"] == 42 and base["searched"] == 40
    assert base["depth1_share"] == pytest.approx(0.1) and base["failure_rate"] == pytest.approx(1 / 42)
    assert base["shadow_error_rate"] == pytest.approx(1 / 42) and base["shadow_recovery_failed_rate"] == 0
    assert base["skipped_by_reason"] == {"search failed": pytest.approx(1 / 43), "shadow stopped": pytest.approx(1 / 43),
                                         "single candidate": pytest.approx(1 / 43)}
    assert base["nodes_mean"] == 24 and base["depth_mean"] == pytest.approx(2.35) and base["nodes_per_depth"] > 0
    same = search_health.measure_run(tmp_path / "base")
    assert search_health.check(same, None, {"shadow_unknown_share": 1.0}) == []
    assert search_health.check(same, base, {"shadow_unknown_share": 1.0}) == []
    _health_shard(tmp_path / "deep1" / "a.arrow", 40, depth_max=[3] * 30 + [1] * 10, skip=(5, 5, 5, 6))
    worse = search_health.measure_run(tmp_path / "deep1")
    al = search_health.check(worse, base, {"shadow_unknown_share": 1.0})
    assert any("depth-1 share 25.0%" in a for a in al) and any("failure rate" in a for a in al)
    assert not any("shadow error rate" in a for a in al)       # shadow stops have their own rule (12-04)
    _health_shard(tmp_path / "old" / "a.arrow", 40, skip=(6,))  # shard schema 8: no depth columns
    old = search_health.measure_run(tmp_path / "old")
    assert old["depth1_share"] is None and search_health.check(old, old, {"shadow_unknown_share": 1.0}) == []
    assert search_health.notes(old) == ["not measured: depth (no search_depth_max / search_depth_mean columns: "
                                        "shard schema before 9)"]          # said, not a silent pass
    assert any("baseline has no depth columns" in x for x in search_health.notes(base, old))
    assert "| not measured | not measured |" in search_health.markdown({"old": old}, None)
    zero = dict(base, failure_rate=0.0)
    assert search_health.check(dict(base, failure_rate=0.0005), zero, {"shadow_unknown_share": 1.0}) == []  # under the floor: no alarm from a 0 baseline
    md = search_health.markdown({"gen1": base, "gen2": worse}, {"generation": "gen1"})
    assert "| gen2 | 44 | 25.0% |" in md and "Baseline: gen1" in md


def test_search_health_step_sets_the_baseline_then_stops_on_alarms(root, tmp_path):
    lp = loop.Loop(root, executor=Fake())
    _health_shard(lp.selfplay_dir() / "u0" / "shards-x1-A" / "s.arrow", 40, depth_max=[3] * 40)
    lp.state["steps"]["selfplay"] = {"done": "x"}
    lp.step_search_health()
    lg = league.League(root)
    assert lg.state["search_health_baseline"]["generation"] == "gen1"
    assert lp.state["steps"]["search-health"]["alarms"] == [] and (lp.dir / "search-health.json").exists()
    assert lp.state["steps"]["search-health"]["not_measured"] == []
    lpo = loop.Loop(root, gen="gen9", executor=Fake())   # a schema 8 run: the depth alarm is reported as not measured
    _health_shard(lpo.selfplay_dir() / "u0" / "shards-x1-A" / "s.arrow", 40)
    lpo.step_search_health()
    assert lpo.state["steps"]["search-health"]["not_measured"][0].startswith("not measured: depth")
    # a later generation whose tree is depth 1 again
    lp2 = loop.Loop(root, gen="gen2", executor=Fake())
    _health_shard(lp2.selfplay_dir() / "u0" / "shards-x1-A" / "s.arrow", 40, depth_max=[1] * 40)
    with pytest.raises(loop.StepFailed, match="depth-1 share 100.0%"):
        lp2.step_search_health()
    assert "search-health" not in lp2.state["steps"] and "gen2" in league.League(root).state["search_health"]
    lg = league.League(root)   # C6: held out of the buffer until the cause is known
    assert lg.state["held_selfplay"]["gen2"]["run"] == str(lp2.selfplay_dir())
    assert str(lp2.selfplay_dir()) not in league.buffer_runs(lg)
    lp3 = loop.Loop(root, gen="gen2", executor=Fake(), accept_search_health="checked: test")
    lp3.step_search_health()
    assert lp3.state["accepted"][-1]["reason"] == "checked: test"
    lg = league.League(root)
    assert "gen2" not in lg.state["held_selfplay"] and lg.state["released_selfplay"]["gen2"]["cause"] == "checked: test"
    assert lg.state["search_health_baseline"]["generation"] == "gen1"  # the baseline stays


def test_search_health_rebaseline_after_a_merge(root, tmp_path):
    """C6 (12-03): after a user-approved merge touching the search, IDs or protocol, the next self-play measurement
    becomes the baseline; the old one is kept in the history."""
    lp = loop.Loop(root, executor=Fake())
    _health_shard(lp.selfplay_dir() / "u0" / "shards-x1-A" / "s.arrow", 40, depth_max=[3] * 40)
    lp.step_search_health()
    assert league.main(["search-health-rebaseline", str(root), "--reason", "merge abc: node keys"]) in (None, 0)
    lg = league.League(root)
    assert "search_health_baseline" not in lg.state
    assert lg.state["search_health_baselines"][-1]["generation"] == "gen1"
    assert lg.state["search_health_baselines"][-1]["reason"] == "merge abc: node keys"
    lp2 = loop.Loop(root, gen="gen2", executor=Fake())
    _health_shard(lp2.selfplay_dir() / "u0" / "shards-x1-A" / "s.arrow", 40, depth_max=[1] * 40)
    lp2.step_search_health()   # depth 1 everywhere, but it is the new baseline: no alarm
    assert league.League(root).state["search_health_baseline"]["generation"] == "gen2"



def test_shadow_stops_listed_one_by_one_and_their_alarms(tmp_path):
    """User decision 12-04: every shadow stop is listed (game, decision, cause line), open until its cause is
    recorded; the loop stops only on unknown-cause stops above 1% of the games or one cause in 3+ games."""
    from magicdosa import search_health
    line = "realDecision=41 PRIORITY turn 7 | java.lang.IllegalStateException: card {} not in zone 5 | at X.y(Z.java:88)"

    def run(name, stops):   # 300 games; stops: {game index: error line or "" (no line: an older build)}
        d = tmp_path / name
        for g in range(300):
            _health_shard(d / f"g{g}.arrow", 5, depth_max=[3] * 5, skip=(6, 6) if g in stops else (),
                          game=f"s-{g}", seat=1, error=stops.get(g, ""))
        return d

    two = search_health.measure_run(run("two", {0: line.format(1000), 1: line.format(1001)}))
    assert two["games"] == 300 and len(two["shadow_stops"]) == 2
    s0 = two["shadow_stops"][0]
    assert (s0["game"], s0["seat"], s0["first_decision"], s0["decisions_skipped"], s0["status"]) == ("s-0", 1, 5, 2, "open")
    assert s0["line"].startswith("realDecision=41") and "#" in s0["cause_key"] and "realDecision" not in s0["cause_key"]
    assert search_health.check(two, None) == []             # 2 unknown of 300 games (<= 1%), one cause in 2 games
    md = search_health.markdown({"gen1": two}, None)
    assert "### Shadow stops" in md and "| gen1 | s-0 | 1 | 5 | 2 | open |" in md
    assert "| 2 | 2 | open |" in md   # per cause: 2 games, 2 stops

    three = search_health.measure_run(run("three", {k: line.format(1000 + k) for k in range(3)}))
    al = search_health.check(three, None)
    assert len(al) == 1 and al[0].startswith("shadow stops with the same cause in 3 games")
    known = [{"match": "not in zone", "cause": "upstream 31"}]
    three_known = search_health.measure_run(run("three", {k: line.format(1000 + k) for k in range(3)}), known)
    assert {s["status"] for s in three_known["shadow_stops"]} == {"known: upstream 31"}
    assert len(search_health.check(three_known, None)) == 1   # a known cause repeating in 3+ games still stops

    four = search_health.measure_run(run("four", {k: f"realDecision=1 | Error{'ABCD'[k]}: x" for k in range(4)}))
    al = search_health.check(four, None)
    assert al == ["shadow stops of unknown cause: 4 in 300 games (more than 1%)"]
    four_known = search_health.measure_run(run("four", {k: f"realDecision=1 | Error{'ABCD'[k]}: x" for k in range(4)}),
                                           [{"match": "ErrorA", "cause": "c"}])
    assert search_health.check(four_known, None) == []        # 3 unknown of 300: not above 1%

    old = search_health.measure_run(run("old", {k: "" for k in range(3)}))   # no cause lines: not one cause
    assert old["shadow_stops"][0]["line"] == search_health.NO_CAUSE_LINE and search_health.check(old, None) == []


def test_shadow_cause_cli_and_stops_on_the_baseline_generation(root):
    """12-04: `league shadow-cause` records a cause; the stop rule applies to the baseline generation too."""
    lp = loop.Loop(root, executor=Fake())
    for k in range(3):
        _health_shard(lp.selfplay_dir() / "u0" / "shards-x1-A" / f"g{k}.arrow", 5, depth_max=[3] * 5, skip=(6,),
                      game=f"s-{k}", error=f"realDecision={k} | java.lang.NullPointerException at Foo.bar(Foo.java:{k})")
    with pytest.raises(loop.StepFailed, match="same cause in 3 games"):
        lp.step_search_health()
    lg = league.League(root)
    assert lg.state["search_health_baseline"]["generation"] == "gen1"    # still the baseline
    assert len(lg.state["search_health"]["gen1"]["shadow_stops"]) == 3
    league.main(["shadow-cause", str(root), "--match", "NullPointerException at Foo.bar", "--cause", "bug 12, fixed"])
    lp2 = loop.Loop(root, executor=Fake(), accept_search_health="NPE in Foo.bar, bug 12")
    lp2.step_search_health()
    stops = league.League(root).state["search_health"]["gen1"]["shadow_stops"]
    assert {s["status"] for s in stops} == {"known: bug 12, fixed"}
    f = root / "shadow-stop-causes.tsv"     # the list file next to the league state
    assert f.read_text(encoding="utf-8").splitlines()[-1] == "NullPointerException at Foo.bar\tbug 12, fixed"
    assert league.shadow_causes(league.League(root)) == [{"match": "NullPointerException at Foo.bar",
                                                          "cause": "bug 12, fixed"}]
    with open(f, "a", encoding="utf-8") as h:   # the shadow fix session edits the file directly
        h.write("# a comment\nIllegalState in Replay.peek\tupstream 24\n")
    assert [c["cause"] for c in league.shadow_causes(league.League(root))] == ["bug 12, fixed", "upstream 24"]



def test_league_at_runs_under_git_bash_not_wsl(monkeypatch, tmp_path):
    """audit-python P17: the default is Git Bash, never WSL's System32 bash; a configured bash is checked."""
    fake_git_bash = tmp_path / "Git" / "bin" / "bash.exe"
    fake_git_bash.parent.mkdir(parents=True)
    fake_git_bash.write_text("")
    monkeypatch.setattr(loop.os, "name", "nt")
    monkeypatch.setattr(loop, "GIT_BASH", (str(tmp_path / "missing.exe"), str(fake_git_bash)))
    monkeypatch.setattr(loop.shutil, "which", lambda name: "C:/Windows/System32/bash.exe" if name == "bash" else None)
    assert loop.resolve_bash(None) == str(fake_git_bash)
    with pytest.raises(loop.StepFailed, match="WSL"):
        loop.resolve_bash("bash")                       # a plain "bash" on PATH is WSL's here
    assert loop.resolve_bash(str(fake_git_bash)) == str(fake_git_bash)
    with pytest.raises(loop.StepFailed, match="not found"):
        loop.resolve_bash(str(tmp_path / "nope.exe"))
    monkeypatch.setattr(loop, "GIT_BASH", (str(tmp_path / "missing.exe"),))
    with pytest.raises(loop.StepFailed, match="no Git Bash found"):
        loop.resolve_bash(None)



def test_protocol_of_python_and_the_frozen_build_must_match(root, tmp_path):
    """audit-python N1: before loop run (and the holdout), versions.PROTOCOL_VERSION against the build's
    Versions.PROTOCOL; refused on a mismatch or a missing build."""
    from magicdosa import versions
    f = tmp_path / "V.class"
    versions_class(f, 41, {"ENCODER": 12})
    assert loop.class_int_constant(f, "PROTOCOL") == 41 and loop.class_int_constant(f, "ENCODER") == 12
    assert loop.class_int_constant(f, "VOCAB") is None
    loop.Loop(root, executor=Fake()).check_protocol()     # the fixture's build: same protocol
    frozen_build(tmp_path / "chain", "abc123", versions.PROTOCOL_VERSION - 1)
    with pytest.raises(loop.StepFailed, match="protocol mismatch: build abc123 has Versions.PROTOCOL"):
        loop.Loop(root, executor=Fake()).run()
    with pytest.raises(loop.StepFailed, match="protocol mismatch"):
        loop.Loop(root, executor=Fake()).make_holdout()
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["build"] = "pending-GO"
    (root / "league.json").write_text(json.dumps(cfg))
    with pytest.raises(loop.StepFailed, match="frozen build pending-GO: no "):
        loop.Loop(root, executor=Fake(), dry_run=True).run()


class CurseFake(SeatedFake):
    """SeatedFake that also writes, for every cursed match of its schedule, two game shards of each seat in which the
    Azorius seat wins (magicdosa.curse reads them), and records the schedule it played."""

    def __init__(self, **kw):
        super().__init__(**kw)
        self.played = []

    def do_selfplay(self, j):
        from test_curse import shard
        code = super().do_selfplay(j)
        a = j["argv"]
        sched = [x.split("=", 1)[1] for x in a if x.startswith("-Dmagicdosa.h2hSchedule=")]
        if not sched:
            return code
        out = Path(j["out"])
        rows = [ln.split() for ln in Path(sched[0]).read_text().splitlines()]
        self.played.append((out.name, rows))
        for r in rows:
            if len(r) == 5 and (r[3] != "0" or r[4] != "0"):
                az = 0 if r[1] == "AzoriousControl.dck" else 1
                for seat, side in ((0, "A"), (1, "B")):
                    for g in (1, 2):
                        shard(out / f"shards-x1-{side}" / f"s-{r[0]}-g{g}.arrow", f"s-{r[0]}", g, seat,
                              1.0 if seat == az else 0.0)
        return code


def _curse_league(root, units=4, share_max=0.2):
    _all_decks(root, units=units)
    _has_multideck_holdout(root)
    cfg = json.loads((root / "league.json").read_text())
    cfg["loop"]["parallel"] = {"mode": "threads", "workers": 1, "threads": 8}
    cfg["selfplay"] = {"handicap_share_max": share_max, "curse": {"on": True}}
    (root / "league.json").write_text(json.dumps(cfg))


def test_curse_curriculum_steps_n_down_between_units_of_a_self_play_round(root):
    # user 12-17/12-18: half of Azorius's cross matches curse the opponent's seat with N (start 6); 60% of the last
    # 30 cursed games at N lowers N by one, decided between the units of the round
    _curse_league(root)
    f = CurseFake(seat0=2)
    lp = loop.Loop(root, executor=f)
    lp.step_selfplay()
    sp = [j for k, j in f.calls if k == "selfplay"]
    assert len(sp) == 4 and all(any("-Dmagicdosa.handicapMulligan=true" in x for x in j["argv"]) for j in sp)
    first = f.played[0][1]
    az = [r for r in first if (r[1] == "AzoriousControl.dck") != (r[2] == "AzoriousControl.dck")]
    cursed = [r for r in az if len(r) == 5]
    assert cursed and all(len(r) == 3 for r in first if r not in az)          # only Azorius cross matches
    for r in cursed:   # the opponent's seat takes 6, Azorius's none
        assert (r[3], r[4]) == (("0", "6") if r[1] == "AzoriousControl.dck" else ("6", "0"))
    assert abs(len(cursed) - len(az) / 2) <= 3                               # half of them, per opponent rounded
    lg = league.League(root)
    st = lg.state["curse"]
    assert set(st["levels"]) == {"IzzetProwess.dck", "Yawgmoth.dck", "RakdosMidrange.dck"}
    assert all(n < 6 for n in st["levels"].values())                         # Azorius won every cursed game
    steps = [e for e in lg.state["events"] if e["event"] == "curse-step"]
    assert steps and all(e["name"] == "gen1" and e["wins"] == 30 for e in steps)
    later = {int(r[3]) + int(r[4]) for _u, rows in f.played[1:] for r in rows if len(r) == 5}
    assert later & {5, 4}                                                    # later units play the lower N
    state = json.loads((root / "loop" / "gen1" / "state.json").read_text())
    assert state["steps"]["selfplay"]["curse"] == st["levels"]
    assert "## Curse curriculum" in (root / "curse.md").read_text(encoding="utf-8")
    # a rerun of the finished step records nothing twice
    n = len(st["games"])
    loop.Loop(root, executor=CurseFake(seat0=2)).curse_after(lp.selfplay_plan(), lp.selfplay_plan()["units"])
    assert len(league.League(root).state["curse"]["games"]) == n
    league_report.write(root, root / "no-runs")
    assert "## Curse curriculum" in (root / "progress.md").read_text(encoding="utf-8")


def test_curse_curriculum_trains_on_the_cursed_games(root):
    _curse_league(root)
    f = Fake()
    lp = loop.Loop(root, executor=f, dry_run=True)
    lp.run(until="train")
    train = [j for k, j in f.calls if k == "magicdosa.finetune"]
    assert train and "--handicap-train" in train[0]["argv"]


def test_curse_never_reaches_the_holdout_or_promotion_schedules(root, monkeypatch):
    monkeypatch.setattr(league, "check_holdout", lambda lg, paths: None)
    _curse_league(root)
    lg = league.League(root)
    lg.state["holdout"] = []
    lg.save()
    f = CurseFake(seat0=2)
    lp = loop.Loop(root, executor=f)
    lp.make_multideck_holdout()
    hold = [j for k, j in f.calls if k == "selfplay"]
    assert hold and not any("handicapMulligan" in x for j in hold for x in j["argv"])
    assert not any(len(r) == 5 for _u, rows in f.played for r in rows)
    assert "curse" not in league.League(root).state                      # no level touched
    with pytest.raises(loop.StepFailed, match="threads mode with one_jvm"):
        lp.multi_deck(lp.play_plan(10, "x", Path(lp.cfg["selfplay_dir"]) / "x", "x-"), FOUR, {}, holdout=True,
                      curse_on=True)
    props = league.mix_props(league.League(root), "promo-x", 123)
    sched = Path(props[0].split("=", 1)[1])
    assert all(len(ln.split()) == 3 for ln in sched.read_text().splitlines())
    with pytest.raises(SystemExit, match="measurement"):
        league.check_full_budget([{"run": "p", "props": ["-Dmagicdosa.agentJvmArgs=-Dmagicdosa.handicapMulligan=true"]}],
                                 "promotion")


def test_curse_over_the_share_cap_stops_the_round(root):
    _curse_league(root, share_max=0.05)
    with pytest.raises(loop.StepFailed, match="handicap_share_max"):
        loop.Loop(root, executor=CurseFake(seat0=2)).step_selfplay()


def test_export_takes_a_shard_without_a_handicap(root):
    import pyarrow as pa
    import pyarrow.ipc as ipc
    f = Fake()
    lp = loop.Loop(root, executor=f)
    for name, forced in (("a-0-g1.arrow", "0,6"), ("b-0-g1.arrow", "")):
        t = pa.table({"x": [1]}).replace_schema_metadata({"forced_mulligans": forced})
        p = lp.selfplay_dir() / "u0" / name
        p.parent.mkdir(parents=True, exist_ok=True)
        with ipc.new_file(str(p), t.schema) as w:
            w.write_table(t)
    lp.train_dir().mkdir(parents=True)
    lp.step_export()
    job = [j for k, j in f.calls if k == "magicdosa.export"][0]
    assert job["argv"][job["argv"].index("--shard") + 1].endswith("b-0-g1.arrow")
