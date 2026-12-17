"""League skeleton: registry, run plan, promotion, alarms and rollback on fake results."""
import json
import shutil
from pathlib import Path

import numpy as np
import pytest

from magicdosa import league


def _files(tmp_path, tag):
    pt, onnx = tmp_path / f"{tag}.pt", tmp_path / f"{tag}.onnx"
    pt.write_bytes(tag.encode() + b"-pt")
    onnx.write_bytes(tag.encode() + b"-onnx")
    return str(pt), str(onnx)


@pytest.fixture
def lg(tmp_path):
    root = tmp_path / "league"
    root.mkdir()
    (root / "league.json").write_text(json.dumps({"holdout": {"kind": "runs", "runs": [], "seed_range": "none",
                                                              "source": "test"}}))
    lg = league.init(root)
    pt, onnx = _files(tmp_path, "gen3")
    league.register(lg, "gen3", pt, onnx, "abc123", data="selfplay b0021-b0040", seeds="2,021,000+", bootstrap=True)
    pt, onnx = _files(tmp_path, "gen4")
    league.register(lg, "gen4", pt, onnx, "def456")
    return lg


def test_register_keeps_files_and_metadata(lg):
    d = lg.gen_dir("gen4")
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    assert (d / "model.pt").read_bytes() == b"gen4-pt" and meta["parent"] == "gen3" and meta["build"] == "def456"
    assert len(meta["onnx"]["sha256"]) == 64
    assert lg.state["champion"] == "gen3" and lg.state["generations"]["gen4"]["status"] == "candidate"
    again = league.League(lg.root)  # state survives a reload
    assert again.state["champion"] == "gen3" and [e["event"] for e in again.state["events"]] == \
        ["holdout", "seeds-reserved", "registered", "bootstrap", "registered"]
    with pytest.raises(SystemExit):
        league.register(again, "gen4", str(d / "model.pt"), str(d / "model.onnx"), "x")


def test_plan_has_promotion_and_twelve_cells_with_fixed_fresh_seeds(lg, tmp_path):
    p = league.plan(lg, "gen4", tmp_path / "runs")
    assert p[0]["kind"].endswith("promotion-sprt.json") and "cell" not in p[0]
    assert json.loads(Path(p[0]["kind"]).read_text())["p0"] == 0.45
    cells = [x["cell"] for x in p[1:] if "cell" in x]
    assert len(cells) == 12 and "champion/net-sample" in cells and "forge-ai/search" in cells
    assert not any("gen0" in " ".join(x["props"]) for x in p)
    seeds = [x["seed"] for x in p]
    # 9,000,000-9,000,999 is reserved for the holdout run: the first run gets the next block
    assert seeds == sorted(set(seeds)) and seeds[0] == 9_001_000 and seeds[1] - seeds[0] == 1000
    assert [x["seed"] for x in league.plan(league.League(lg.root), "gen4", tmp_path / "runs")] == seeds  # remembered
    champ = [x for x in p if x.get("cell") == "champion/value-greedy"][0]["props"]
    assert any(s.startswith("-Dmagicdosa.sideA.magicdosa.search.leafModel=") and "gen3" in s for s in champ)
    assert "-Dmagicdosa.sideB.magicdosa.search.algorithm=ucb1" in champ
    rnd = [x for x in p if x.get("cell") == "random/net-sample"][0]["props"]
    assert "-Dmagicdosa.agentPolicyA=random" in rnd and "-Dmagicdosa.sideB.magicdosa.network.temperature=1" in rnd


def _alarms(lg, triggered=(), name="gen4", benchmarks=True):
    (lg.gen_dir(name) / "alarms.json").write_text(json.dumps({"triggered": list(triggered)}), encoding="utf-8")
    if benchmarks:
        _benchmarks(lg, name)


def _benchmarks(lg, name):
    """The benchmark files `league alarms` compared (a promotion needs them since 2026-12-17)."""
    for g in (name, lg.state["champion"]):
        if g:
            lg.gen_dir(g).mkdir(parents=True, exist_ok=True)
            (lg.gen_dir(g) / "benchmark.json").write_text("{}", encoding="utf-8")


def test_promotion_is_held_without_the_benchmark_unless_the_user_waives_it(lg):
    _alarms(lg, benchmarks=False)
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "held" and "benchmark" in d["reason"] and "benchmark-missing" in d["reason"]
    assert lg.state["champion"] != "gen4"
    # the champion's missing benchmark counts alike
    lg.gen_dir("gen4").mkdir(parents=True, exist_ok=True)
    (lg.gen_dir("gen4") / "benchmark.json").write_text("{}", encoding="utf-8")
    (lg.gen_dir(lg.state["champion"]) / "benchmark.json").unlink(missing_ok=True)
    assert league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "held"
    # a waiver for another alarm does not cover it; the named one does and is recorded in promotion.json
    wf = lg.root / "alarm-waivers.json"
    wf.write_text(json.dumps([{"alarm": "policy-kl", "from": "gen4", "reason": "other"}]), encoding="utf-8")
    assert league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "held"
    wf.write_text(json.dumps([{"alarm": "benchmark-missing", "from": "gen4", "to": "gen4",
                               "reason": "benchmark not run (user, 12-17)"}]), encoding="utf-8")
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "promoted" and lg.state["champion"] == "gen4"
    assert [w["alarm"] for w in d["alarms_waived"]] == ["benchmark-missing"]
    saved = json.loads((lg.gen_dir("gen4") / "promotion.json").read_text(encoding="utf-8"))
    assert saved["alarms_waived"][0]["reason"] == "benchmark not run (user, 12-17)"


def test_the_holdout_seed_block_is_reserved(lg, tmp_path):
    assert lg.state["reserved_seed_blocks"] == {"holdout": 9_000_000}
    assert [e["blocks"] for e in lg.state["events"] if e["event"] == "seeds-reserved"] == \
        [{"holdout": "9000000-9000999"}]
    seeds = [lg.seeds_for(f"run{k}") for k in range(5)]
    assert 9_000_000 not in seeds and seeds[0] == 9_001_000
    assert lg.seeds_for("holdout-gen3", reserved="holdout") == 9_000_000
    assert lg.seeds_for("holdout-gen3", reserved="holdout") == 9_000_000  # remembered, the same run again
    with pytest.raises(SystemExit, match="already belongs to holdout-gen3"):
        lg.seeds_for("holdout-gen4", reserved="holdout")
    with pytest.raises(SystemExit, match="no reserved seed block"):
        lg.seeds_for("x", reserved="nothing")
    lg.save()
    again = league.League(lg.root)
    assert again.state["reserved_seed_blocks"] == {"holdout": 9_000_000}
    assert again.seeds_for("run9") not in (9_000_000, *seeds)
    # a block that would overlap a reserved one (another block size) is skipped too
    st = {"champion": None, "generations": {}, "events": [], "next_seed": 8_999_500}
    (tmp_path / "other").mkdir()
    (tmp_path / "other" / "state.json").write_text(json.dumps(st))
    other = league.League(tmp_path / "other")
    assert other.seeds_for("a") == 9_001_500  # 8,999,500 and 9,000,500 overlap the reserved block
    # an older state whose holdout already had a block keeps it as the reserved one
    old = {"champion": None, "generations": {}, "events": [], "next_seed": 9_003_000,
           "seed_blocks": {"selfplay-gen1": 9_000_000, "holdout-gen0": 9_002_000}}
    (tmp_path / "old").mkdir()
    (tmp_path / "old" / "state.json").write_text(json.dumps(old))
    assert league.League(tmp_path / "old").reserved_blocks() == {"holdout": 9_002_000}


def test_promote_replaces_champion_when_sprt_accepts_h1(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)  # 67%
    assert d["outcome"] == "promoted" and d["decided_by"] == "sprt" and lg.state["champion"] == "gen4"
    assert lg.state["generations"]["gen3"]["status"] == "retired"
    assert json.loads((lg.gen_dir("gen4") / "promotion.json").read_text(encoding="utf-8"))["outcome"] == "promoted"


def test_a_promoted_generation_inherits_prior_health_only_after_a_clean_policy_check(lg, tmp_path):
    # 2026-12-05 decision (a): the champion's passing prior-health verdict carries over when the new generation's
    # alarms-policy check ran and triggered no policy alarm; recorded in prior-health.json and the event log
    win = [(0, 2), (0, 2), (2, 1)] * 100
    (lg.gen_dir("gen3") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t0"}))
    (lg.gen_dir("gen4") / "alarms.json").write_text(json.dumps({"triggered": [], "policy": {"per_type": {}}}))
    _benchmarks(lg, "gen4")
    d = league.promote(lg, "gen4", win)
    assert d["outcome"] == "promoted" and d["prior_health"]["inherited"] is True
    assert d["prior_health"]["source"] == "gen3"
    ph = json.loads((lg.gen_dir("gen4") / "prior-health.json").read_text(encoding="utf-8"))
    assert ph["passed"] is True and ph["inherited_from"] == "gen3" and ph["alarms"]["policy_check"] is True
    assert league.prior_healthy(lg, "gen4")[0]
    assert [e for e in lg.state["events"] if e["event"] == "prior-health-inherited"][0]["source"] == "gen3"
    # no inheritance: the policy check did not run (no holdout), or a policy alarm was accepted to promote anyway
    for i, (alarms, accept) in enumerate([({"triggered": []}, None),
                                          ({"triggered": ["policy entropy, decision type 6: 1.09 > 0.95 x uniform 1.13 (flattened, 100 rows)"],
                                            "policy": {"x": 1}}, "ok")]):
        n = f"gen{5 + i}"
        pt, onnx = _files(tmp_path, n)
        league.register(lg, n, pt, onnx, "x")
        (lg.gen_dir(n) / "alarms.json").write_text(json.dumps(alarms))
        _benchmarks(lg, n)
        if accept:
            (lg.root / "alarm-waivers.json").write_text(json.dumps(
                [{"alarm": "policy-flat:6", "reason": accept, "from": n, "to": n}]))
        d = league.promote(lg, n, win)
        assert d["outcome"] == "promoted" and d["prior_health"]["inherited"] is False, d
        assert "alarms-policy" in d["prior_health"]["reason"]
        assert not (lg.gen_dir(n) / "prior-health.json").exists() and not league.prior_healthy(lg, n)[0]
    # and nothing to inherit once the chain is broken (gen6's champion gen5 has no verdict)
    assert "gen5: " in [e for e in lg.state["events"] if e["event"] == "prior-health-not-inherited"][-1]["reason"]


def test_promote_rejects_and_keeps_champion(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (2, 0), (2, 1)] * 170)  # 33%
    assert d["outcome"] == "rejected" and d["decided_by"] == "sprt" and lg.state["champion"] == "gen3"
    assert (lg.gen_dir("gen4") / "model.pt").exists()  # rejected generations stay registered


def test_promote_cap_decision_passes_equal_strength(lg):
    _alarms(lg)
    d = league.promote(lg, "gen4", [(0, 2), (2, 0)] * 400)  # 50% to the 800-game cap
    assert d["outcome"] == "promoted" and d["decided_by"] == "cap" and "cap decision at 800 games" in d["reason"]


def test_promote_settings_come_from_league_json(lg):
    _alarms(lg)
    lg.config["promotion"]["cap_score"] = 0.55
    d = league.promote(lg, "gen4", [(0, 2), (2, 0)] * 400)
    assert d["outcome"] == "rejected" and d["decided_by"] == "cap" and d["settings"]["cap_score"] == 0.55


def test_promote_waits_for_a_finished_run(lg):
    _alarms(lg)
    assert league.promote(lg, "gen4", [(0, 2), (2, 0)] * 5)["outcome"] == "not decided"
    assert lg.state["generations"]["gen4"]["status"] == "candidate"


def test_alarm_holds_promotion_until_accepted(lg):
    _alarms(lg, ["policy fit, decision type 1: excess over the training target 0.4 vs reference 0.1 (up over 50% and 0.05 nats, 80 rows)"])
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "held" and lg.state["champion"] == "gen3"
    (lg.root / "alarm-waivers.json").write_text(json.dumps([{"alarm": "policy-fit-change:1", "from": "gen4",
                                                              "to": "gen4", "reason": "entropy drop is the pass bias fix"}]))
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "promoted" and d["alarms_waived"][0]["reason"] == "entropy drop is the pass bias fix"


def test_alarm_names():
    assert league.alarm_name("policy entropy, decision type 6: 1.091 > 0.95 x uniform 1.127 (flattened, 1268 rows)") \
        == "policy-flat:6"
    assert league.alarm_name("policy fit, decision type 2: excess over the training target 0.9 is 0.95 of the uniform "
                             "policy's 0.95 (> 0.9, target entropy 0.3, 90 rows)") == "policy-fit-share:2"
    assert league.alarm_name("policy fit, decision type 1: excess over the training target 0.4 vs reference 0.1 "
                             "(up over 50% and 0.05 nats, 80 rows)") == "policy-fit-change:1"
    assert league.alarm_name("policy KL vs the champion: mean over 6 decision types 0.9 > 0.5") == "policy-kl"
    assert league.alarm_name("holdout izzet: policy KL vs the champion: mean over 6 decision types 0.9 > 0.5") \
        == "policy-kl@izzet"
    assert league.alarm_name("run health, benchmark forge-ai/search recheck: 1 problem") == "health:forge-ai/search"
    assert league.alarm_name("benchmark random/search: match score 60.0% vs champion 75.0% (down)") \
        == "bench-score:random/search"
    assert league.alarm_name("behaviour random/search ⑦ colour screw: 10.5 vs champion 9 (worse by 10%+)") \
        == "behaviour:random/search:⑦ colour screw"
    assert league.alarm_name("something new") == "other:something new"


def test_alarm_waivers_per_named_alarm_and_generation_range(lg, tmp_path):
    """P18 (user decision 12-03): waivers come only from the user's file, per named alarm (fnmatch patterns), with a
    reason and a generation range; the rest still hold; no waive-all."""
    two = ["policy fit, decision type 1: excess over the training target 0.9 is 0.95 of the uniform policy's 0.95 "
           "(> 0.9, target entropy 0.3, 80 rows)",
           "policy KL vs the champion: mean over 6 decision types 0.9 > 0.5"]
    _alarms(lg, two)
    win = [(0, 2), (0, 2), (2, 1)] * 100
    f = lg.root / "alarm-waivers.json"
    f.write_text(json.dumps([{"alarm": "policy-fit-share:*", "reason": "sharp prior expected", "from": "gen4", "to": "gen4"},
                             {"alarm": "policy-kl", "reason": "later range", "from": "gen5"}]))
    d = league.promote(lg, "gen4", win)
    assert d["outcome"] == "held" and "[policy-kl]" in d["reason"] and "policy-fit-share" not in d["reason"]
    assert [w["alarm"] for w in d["alarms_waived"]] == ["policy-fit-share:1"]
    f.write_text(json.dumps([{"alarm": "policy-fit-share:*", "reason": "sharp prior expected", "from": "gen4", "to": "gen4"},
                             {"alarm": "policy-kl", "reason": "imitation champion", "from": "gen3"}]))
    d = league.promote(lg, "gen4", win)
    assert d["outcome"] == "promoted" and sorted(w["alarm"] for w in d["alarms_waived"]) == ["policy-fit-share:1", "policy-kl"]
    saved = json.loads((lg.gen_dir("gen4") / "promotion.json").read_text(encoding="utf-8"))
    assert {w["reason"] for w in saved["alarms_waived"]} == {"sharp prior expected", "imitation champion"}
    f.write_text(json.dumps([{"alarm": "policy-kl", "from": "gen3"}]))            # no reason: refused
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "b")
    _alarms(lg, two, name="gen5")
    with pytest.raises(SystemExit, match="needs alarm, reason and from"):
        league.promote(lg, "gen5", win)
    with pytest.raises(SystemExit, match="--accept-alarms was removed"):
        league.main(["promote", str(lg.root), "gen5", "--accept-alarms", "all fine"])


def test_carry_on_training_from_rejected_candidates(lg, tmp_path):
    """User decision 12-03 item 4: the next generation trains from the latest candidate even if it was rejected;
    after 3 rejections in a row training starts from the champion again; promotion.json records the start."""
    assert league.train_start(lg) == "gen3"  # gen4 is a candidate, not decided: the champion
    _alarms(lg)
    lose = [(2, 0), (2, 0), (1, 2)] * 100
    assert league.promote(lg, "gen4", lose)["outcome"] == "rejected"
    assert league.train_start(lg) == "gen4"   # carry on from the rejected candidate
    starts = ["gen4"]
    for k in range(5, 10):
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "b", train_start_gen=league.train_start(lg))
        _alarms(lg, name=f"gen{k}")
        d = league.promote(lg, f"gen{k}", lose)
        assert d["outcome"] == "rejected"
        assert d["train_start"] == {"generation": starts[-1], "model": str(lg.model(starts[-1], "pt"))}
        starts.append(league.train_start(lg))
    # rejections in a row: gen4 1, gen5 2, gen6 3 (reset), gen7 4, gen8 5, gen9 6 (reset)
    assert starts == ["gen4", "gen5", "gen3", "gen7", "gen8", "gen3"]
    assert json.loads((lg.gen_dir("gen7") / "promotion.json").read_text())["train_start"]["generation"] == "gen3"
    assert json.loads((lg.gen_dir("gen7") / "meta.json").read_text())["train_start"]["generation"] == "gen3"
    pt, onnx = _files(tmp_path, "gen10")
    league.register(lg, "gen10", pt, onnx, "b", train_start_gen="gen3")
    _alarms(lg, name="gen10")
    assert league.promote(lg, "gen10", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "promoted"
    assert league.train_start(lg) == "gen10"   # the new champion
    assert league.rollback(lg, "gen3", "test") == "gen3"
    assert league.train_start(lg) == "gen3"    # a rollback resets the count and the start


def test_carry_on_counts_only_promotion_rejections(lg, tmp_path):
    """C2 (12-03): held results neither count nor become a start; a promotion or a rollback resets the count."""
    lose, win = [(2, 0), (2, 0), (1, 2)] * 100, [(0, 2), (0, 2), (2, 1)] * 100
    _alarms(lg)
    league.promote(lg, "gen4", lose)                         # rejected 1
    names = iter(f"gen{k}" for k in range(5, 20))

    def new(outcome):
        n = next(names)
        pt, onnx = _files(tmp_path, n)
        league.register(lg, n, pt, onnx, "b", train_start_gen=league.train_start(lg))
        held = outcome == "held"
        _alarms(lg, ["policy KL vs the champion: mean over 3 decision types 0.9 > 0.5"] if held else [], name=n)
        assert league.promote(lg, n, lose if outcome == "rejected" else win)["outcome"] == outcome
        return n

    g5 = new("rejected")                                     # 2 in a row
    assert league.train_start(lg) == g5
    new("held")                                              # SPRT passed, held by an alarm: not counted, not a start
    assert league.train_start(lg) == g5
    new("rejected")                                          # 3 in a row (the held one in between does not break it)
    assert league.train_start(lg) == "gen3"
    g8 = new("rejected")                                     # 4: a new chain from the champion's line
    assert league.train_start(lg) == g8
    g9 = new("promoted")                                     # a promotion resets the count
    assert lg.state["champion"] == g9 and league.train_start(lg) == g9
    g10 = new("rejected")
    assert league.train_start(lg) == g10
    league.rollback(lg, "gen3", "test")                      # a rollback resets it too
    assert league.train_start(lg) == "gen3"


def test_missing_alarms_holds(lg):
    assert league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "held"


def test_rollback_to_previous_champion(lg):
    _alarms(lg)
    league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert league.rollback(lg, None, "gen4 loses to Forge AI") == "gen3"
    assert lg.state["generations"]["gen4"]["status"] == "rolled back"
    with pytest.raises(SystemExit):
        league.rollback(lg, "gen3", "again")


CFG = league.DEFAULT_CONFIG


def _policy(rows=80, entropy=0.5, uniform=0.9, ref=None, kl=None):
    r = {"rows": rows, "entropy": entropy, "uniform": uniform}
    if ref is not None:
        r["entropy_ref"] = ref
    if kl is not None:
        r["kl_ref_new"] = kl
    return r


def test_policy_stats():
    mask = np.array([[1, 1, 0], [1, 1, 1], [1, 0, 0]] * 40, bool)
    dtype = np.array([1, 1, 2] * 40)
    ref = np.where(mask, 1.0, 0) / mask.sum(-1, keepdims=True)
    new = np.where(mask, [0.98, 0.01, 0.01], 0)
    new = new / new.sum(-1, keepdims=True)
    st = league.policy_stats(new, ref, mask, dtype)
    assert list(st) == ["1"]  # type 2 rows have one candidate
    assert st["1"]["rows"] == 80 and st["1"]["entropy_ref"] == pytest.approx(np.mean([np.log(2), np.log(3)]))
    assert st["1"]["uniform"] == pytest.approx(st["1"]["entropy_ref"]) and st["1"]["kl_ref_new"] > 1


def test_policy_stats_leave_out_types_and_rows_the_policy_does_not_learn():
    # mulligan (9), bottom cards (10), play/draw (11) and sideboard (12) get no policy loss: a flat output there is not
    # an alarm (pre-gen0 audit B1); rows outside the trained population (delegations, no search) are left out too
    n = 60
    mask = np.ones((4 * n, 2), bool)
    dtype = np.repeat([1, 9, 10, 12], n)
    flat = np.full((4 * n, 2), 0.5)
    sharp = np.tile([0.99, 0.01], (4 * n, 1))
    new = np.where((dtype == 1)[:, None], sharp, flat)
    st = league.policy_stats(new, sharp, mask, dtype)
    assert list(st) == ["1"] and league.check_alarms(CFG, st, None, None) == []
    trained = np.zeros(4 * n, bool)
    trained[:10] = True
    assert league.policy_stats(new, sharp, mask, dtype, trained)["1"]["rows"] == 10


def test_entropy_alarm_flat_only_and_parent_entropy_not_compared():
    assert league.check_alarms(CFG, {"1": _policy(entropy=0.5, ref=0.6)}, None, None) == []
    al = league.check_alarms(CFG, {"1": _policy(entropy=0.86, uniform=0.9, ref=0.8)}, None, None)
    assert len(al) == 1 and "flattened" in al[0]  # 0.86 > 0.95 x 0.9
    # an imitation parent's sharp policy is no reference for the entropy (user decision 2026-12-08)
    assert league.check_alarms(CFG, {"1": _policy(entropy=0.5, ref=0.07)}, None, None) == []
    assert league.check_alarms(CFG, {"1": _policy(rows=10, entropy=0.89)}, None, None) == []  # few rows


def _fit(excess, uniform_excess=0.76, target_entropy=0.23, rows=80, excess_ref=None):
    r = {**_policy(rows=rows), "target_rows": rows, "target_entropy": target_entropy, "excess": excess,
         "ce": excess + target_entropy, "uniform_excess": uniform_excess, "excess_share": excess / uniform_excess}
    if excess_ref is not None:
        r["excess_ref"] = excess_ref
    return r


def test_fit_alarm_on_the_excess_share_of_the_uniform_policy():
    # gen1-b on the league-e11 holdout (diag-1208b): largest share 0.71 (type 6), no alarm
    gen1b = {"1": _fit(0.257, 0.759), "2": _fit(0.218, 0.900), "3": _fit(0.155, 0.673), "4": _fit(0.426, 0.660),
             "5": _fit(0.277, 0.537), "6": _fit(0.393, 0.553)}
    assert league.check_alarms(CFG, gen1b, None, None) == []
    # a policy as flat as uniform has CE = log n, excess share 1
    uniform = {d: _fit(r["uniform_excess"], r["uniform_excess"]) for d, r in gen1b.items()}
    al = league.check_alarms(CFG, uniform, None, None)
    assert len(al) == 6 and all("policy fit" in a and "> 0.9" in a for a in al)
    assert league.check_alarms(CFG, {"1": _fit(0.75, 0.76, rows=10)}, None, None) == []  # few rows


def test_fit_alarm_against_the_parent_excess_rises_only():
    assert league.check_alarms(CFG, {"1": _fit(0.26, excess_ref=0.27)}, None, None) == []  # gen1-b vs gen1
    al = league.check_alarms(CFG, {"1": _fit(0.45, excess_ref=0.26)}, None, None)
    assert len(al) == 1 and "vs reference 0.260" in al[0]
    assert league.check_alarms(CFG, {"1": _fit(0.05, excess_ref=0.45)}, None, None) == []  # a fall is no alarm
    # a tiny excess doubling stays under the absolute floor (0.05 nats)
    assert league.check_alarms(CFG, {"1": _fit(0.06, excess_ref=0.02)}, None, None) == []


def test_policy_stats_fit_to_the_target():
    n = 60
    mask = np.ones((n, 2), bool)
    dtype = np.ones(n, int)
    target = np.tile([0.9, 0.1], (n, 1))
    has = np.ones(n, bool)
    has[:10] = False
    uniform = np.full((n, 2), 0.5)
    st = league.policy_stats(target.copy(), uniform, mask, dtype, None, target, has, ref_excess=True)["1"]
    h = -(0.9 * np.log(0.9) + 0.1 * np.log(0.1))
    assert st["target_rows"] == 50 and st["target_entropy"] == pytest.approx(h)
    assert st["excess"] == pytest.approx(0) and st["excess_share"] == pytest.approx(0, abs=1e-9)
    assert st["excess_ref"] == pytest.approx(np.log(2) - h) and st["uniform_excess"] == pytest.approx(np.log(2) - h)
    st = league.policy_stats(uniform, target, mask, dtype, None, target, has)["1"]
    assert st["excess_share"] == pytest.approx(1) and "excess_ref" not in st


def test_kl_alarm_is_the_mean_over_decision_types():
    two = {"1": _policy(ref=0.5, kl=0.9), "2": _policy(ref=0.5, kl=0.05)}
    assert league.check_alarms(CFG, two, None, None) == []  # mean 0.475
    two["2"] = _policy(ref=0.5, kl=0.2)
    assert "mean over 2 decision types 0.550" in league.check_alarms(CFG, two, None, None)[0]


def _bench(score, matches=200, n=2000, **behaviour):
    """A benchmark with one cell; each behaviour value gets counts over n (P14): shares k/n, ⑥ a per-turn rate."""
    counts = {col: [round(v * n) if col.startswith("⑥") else round(v / 100 * n), n,
                    "rate" if col.startswith("⑥") else "share"] for col, v in behaviour.items()}
    return {"cells": {"random/search": {"matches": matches, "score": score,
                                        "behaviour": {**behaviour, "_counts": counts}}}}


def test_win_rate_alarm_needs_drop_and_significance():
    assert league.check_alarms(CFG, None, _bench(0.60), _bench(0.75)) != []  # 15 points, 200 matches each
    assert league.check_alarms(CFG, None, _bench(0.60, 40), _bench(0.75, 40)) == []  # 15 points, not significant
    assert league.check_alarms(CFG, None, _bench(0.68, 2000), _bench(0.75, 2000)) == []  # significant, under 10
    assert league.score_drop_significant({"score": 0.5, "matches": 400}, {"score": 0.6, "matches": 400})
    assert not league.score_drop_significant({"score": 0.6, "matches": 400}, {"score": 0.5, "matches": 400})


def test_behaviour_alarms_worse_direction_and_pass_share_either_way():
    worse = {"③ land not played": 45.0, "① kill not closed": 20.0, "② free damage missed": 33.0, "④ pass share": 46.0}
    old = {"③ land not played": 33.0, "① kill not closed": 28.0, "② free damage missed": 23.0, "④ pass share": 46.0,
           "⑤ mean turns": 10.0}
    al = league.check_alarms(CFG, None, _bench(0.7, **worse), _bench(0.7, **old))
    assert len(al) == 2 and "② free damage missed" in al[0] and "③ land not played" in al[1]  # ① fell: no alarm
    assert len(league.check_alarms(CFG, None, _bench(0.7, **{**old, "④ pass share": 35.0}), _bench(0.7, **old))) == 1
    assert league.check_alarms(CFG, None, _bench(0.7, **{**old, "⑤ mean turns": 20.0}), _bench(0.7, **old)) == []



def test_mana_waste_alarms_relative_and_worse_direction_only():
    old = {"⑥ mana burned / turn": 0.100, "⑦ colour screw": 4.0, "⑧ mana left (b)+(c)": 20.0}
    same = league.check_alarms(CFG, None, _bench(0.7, n=50000, **old), _bench(0.7, n=50000, **old))
    assert same == []
    worse = {"⑥ mana burned / turn": 0.110, "⑦ colour screw": 4.3, "⑧ mana left (b)+(c)": 22.5}
    al = league.check_alarms(CFG, None, _bench(0.7, n=50000, **worse), _bench(0.7, n=50000, **old))
    assert len(al) == 2 and "⑥ mana burned / turn" in al[0] and "⑧ mana left (b)+(c)" in al[1]  # ⑦ +7.5%: no alarm
    better = {k: v / 2 for k, v in old.items()}
    assert league.check_alarms(CFG, None, _bench(0.7, n=50000, **better), _bench(0.7, n=50000, **old)) == []
    zero = {**old, "⑦ colour screw": 0.0}
    assert len(league.check_alarms(CFG, None, _bench(0.7, n=50000, **old), _bench(0.7, n=50000, **zero))) == 1  # a rise from 0
    assert league.check_alarms(CFG, None, _bench(0.7, n=50000, **zero), _bench(0.7, n=50000, **zero)) == []


def test_behaviour_rows_parse_mana_waste_cells():
    md = ("| matchup | mode | games | ⑥ mana burned / turn | ⑦ colour screw | ⑧ mana left (b)+(c) |\n"
          "| --- | --- | ---: | ---: | ---: | ---: |\n"
          "| all | value-greedy | 478 | 0.071 (1.23/game; R 1.10 U 0.13) | n/a (protocol < 25) "
          "| 55.6% (b 11.1%, c 44.4%, a 0.0% of 9 turns; 0.89 lands) |\n")
    row = league.behaviour_rows(md)["all|value-greedy"]
    counts = row.pop("_counts")
    assert row == {"games": 478, "⑥ mana burned / turn": 0.071, "⑧ mana left (b)+(c)": 55.6}
    assert counts == {"⑧ mana left (b)+(c)": [5, 9, "share"]}   # ⑥ needs the ⑤ mean turns column


def test_behaviour_counts_from_a_metrics_row():
    md = ("| matchup | mode | games | win % | ③ land not played | ④ pass share | ⑤ mean turns | ⑥ mana burned / turn "
          "| ⑦ colour screw | ⑧ mana left (b)+(c) |\n| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n"
          "| all | search | 109 | 86.2 | 6.6% (30/457) | 30.6% (816/2669) | 12.0 | 0.042 (0.50/game; U 0.30 R 0.20) "
          "| 9.1% (244/2688) | 14.2% (b 5.3%, c 8.9%, a 1.2% of 583 turns; 0.21 lands) |\n")
    c = league.behaviour_rows(md)["all|search"]["_counts"]
    assert c["③ land not played"] == [30, 457, "share"] and c["④ pass share"] == [816, 2669, "share"]
    assert c["⑦ colour screw"] == [244, 2688, "share"] and c["⑧ mana left (b)+(c)"] == [83, 583, "share"]
    assert c["⑥ mana burned / turn"] == [54, 1308, "rate"]   # 0.50/game x 109 games; 109 x 12.0 turns


def test_behaviour_alarms_need_significance_and_enough_sample():
    """P14 (user decision 12-03): the magnitude rule AND the 95% interval of the difference above 0; a denominator
    under 100 in either cell is not judged ("표본 부족")."""
    old = {"⑦ colour screw": 9.0}
    worse = {"⑦ colour screw": 10.5}                                   # +16.7% relative
    assert league.check_alarms(CFG, None, _bench(0.7, n=300, **worse), _bench(0.7, n=300, **old)) == []  # noise
    al = league.check_alarms(CFG, None, _bench(0.7, n=20000, **worse), _bench(0.7, n=20000, **old))
    assert len(al) == 1 and "95% interval of the difference above 0" in al[0]
    low, notes = [], []
    assert league.check_alarms(CFG, None, _bench(0.7, n=99, **{"⑦ colour screw": 30.0}), _bench(0.7, n=5000, **old),
                               insufficient=notes) == []
    assert len(notes) == 1 and "표본 부족" in notes[0] and "n 99 / 5000" in notes[0]
    assert league.behaviour_worse_significant([60, 1000, "rate"], [30, 1000, "rate"])        # Poisson, 2x
    assert not league.behaviour_worse_significant([33, 1000, "rate"], [30, 1000, "rate"])
    assert league.behaviour_worse_significant([300, 1000, "share"], [400, 1000, "share"], either=True)
    no_counts = {"cells": {"random/search": {"matches": 200, "score": 0.7, "behaviour": {"⑦ colour screw": 30.0}}}}
    notes = []
    assert league.check_alarms(CFG, None, no_counts, _bench(0.7, **old), insufficient=notes) == []
    assert "표본 부족" in notes[0]                                    # an old benchmark.json without counts

SAMPLE_SHARD = Path(__file__).parent / "data" / "sample-shard.arrow"


def test_holdout_from_split_and_added_runs(tmp_path):
    import shutil
    split = tmp_path / "split.json"
    names = [str(tmp_path / f"s{i}.arrow") for i in range(50, 0, -1)]
    shutil.copy(SAMPLE_SHARD, tmp_path / "s1.arrow")  # the first shard is read (check_holdout)
    split.write_text(json.dumps({"test": names}))
    lg = league.init(tmp_path / "l", holdout_from=str(split))
    paths = (lg.root / "holdout.txt").read_text().split()
    assert len(paths) == 40 and paths[0] == str(tmp_path / "s1.arrow")
    assert lg.state["holdout"][0]["definition"]["split"] == str(split)
    run = tmp_path / "gen0-holdout"
    (run / "w0").mkdir(parents=True)
    for k in range(3):
        shutil.copy(SAMPLE_SHARD, run / "w0" / f"m{k}.arrow")
    assert league.holdout_add(lg, [str(run)], "3,000,000-3,000,099", "new deck Esper") == 3
    assert league.holdout_add(lg, [str(run)], "3,000,000-3,000,099", "again") == 0
    assert len((lg.root / "holdout.txt").read_text().split()) == 43
    assert lg.state["holdout"][1]["definition"]["seed_range"] == "3,000,000-3,000,099"


def test_buffer_slides_over_the_last_four_batches(lg, tmp_path):
    for k in range(5, 10):
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "b")
    for k in (3, 4, 5, 6, 7):
        league.add_selfplay(lg, f"gen{k}", [f"b{k}a", f"b{k}b"])
    assert league.buffer_runs(lg) == ["b4a", "b4b", "b5a", "b5b", "b6a", "b6b", "b7a", "b7b"]
    league.add_selfplay(lg, "gen4", ["b4c"])  # gen4 plays again: a new batch at the newest end
    assert league.buffer_runs(lg) == ["b5a", "b5b", "b6a", "b6b", "b7a", "b7b", "b4c"]


def test_buffer_holds_four_batches_while_the_champion_keeps_playing(lg):
    """P10: with the champion playing every batch (candidates rejected), the window still slides."""
    for k in range(1, 10):
        league.add_selfplay(lg, "gen3", [f"sp{k}"])
    assert league.buffer_runs(lg) == ["sp6", "sp7", "sp8", "sp9"]


def test_two_rounds_of_one_generation_are_two_batches(lg):
    """e12: the old buffer (played under e12-gen0), round 1 and round 2 (both played by gen1a) are three batches, all
    in a window of four; a discarded run that was never collected is not in it."""
    league.add_selfplay(lg, "gen3", ["old-gen1-buffer"])
    league.add_selfplay(lg, "gen3", ["round1"])
    league.add_selfplay(lg, "gen4", ["round2"])
    assert league.buffer_runs(lg) == ["old-gen1-buffer", "round1", "round2"]
    league.add_selfplay(lg, "gen4", ["round3"])
    league.add_selfplay(lg, "gen4", ["round4"])
    assert league.buffer_runs(lg) == ["round1", "round2", "round3", "round4"]


def test_behaviour_rows_parse_mana_waste_cells():
    md = ("| matchup | mode | games | ⑥ mana burned / turn | ⑦ colour screw | ⑧ mana left (b)+(c) |\n"
          "| --- | --- | ---: | ---: | ---: | ---: |\n"
          "| all | value-greedy | 478 | 0.071 (1.23/game; R 1.10 U 0.13) | n/a (protocol < 25) "
          "| 55.6% (b 11.1%, c 44.4%, a 0.0% of 9 turns; 0.89 lands) |\n")
    row = league.behaviour_rows(md)["all|value-greedy"]
    counts = row.pop("_counts")
    assert row == {"games": 478, "⑥ mana burned / turn": 0.071, "⑧ mana left (b)+(c)": 55.6}
    assert counts == {"⑧ mana left (b)+(c)": [5, 9, "share"]}   # ⑥ needs the ⑤ mean turns column


def test_behaviour_counts_from_a_metrics_row():
    md = ("| matchup | mode | games | win % | ③ land not played | ④ pass share | ⑤ mean turns | ⑥ mana burned / turn "
          "| ⑦ colour screw | ⑧ mana left (b)+(c) |\n| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n"
          "| all | search | 109 | 86.2 | 6.6% (30/457) | 30.6% (816/2669) | 12.0 | 0.042 (0.50/game; U 0.30 R 0.20) "
          "| 9.1% (244/2688) | 14.2% (b 5.3%, c 8.9%, a 1.2% of 583 turns; 0.21 lands) |\n")
    c = league.behaviour_rows(md)["all|search"]["_counts"]
    assert c["③ land not played"] == [30, 457, "share"] and c["④ pass share"] == [816, 2669, "share"]
    assert c["⑦ colour screw"] == [244, 2688, "share"] and c["⑧ mana left (b)+(c)"] == [83, 583, "share"]
    assert c["⑥ mana burned / turn"] == [54, 1308, "rate"]   # 0.50/game x 109 games; 109 x 12.0 turns


def test_behaviour_alarms_need_significance_and_enough_sample():
    """P14 (user decision 12-03): the magnitude rule AND the 95% interval of the difference above 0; a denominator
    under 100 in either cell is not judged ("표본 부족")."""
    old = {"⑦ colour screw": 9.0}
    worse = {"⑦ colour screw": 10.5}                                   # +16.7% relative
    assert league.check_alarms(CFG, None, _bench(0.7, n=300, **worse), _bench(0.7, n=300, **old)) == []  # noise
    al = league.check_alarms(CFG, None, _bench(0.7, n=20000, **worse), _bench(0.7, n=20000, **old))
    assert len(al) == 1 and "95% interval of the difference above 0" in al[0]
    low, notes = [], []
    assert league.check_alarms(CFG, None, _bench(0.7, n=99, **{"⑦ colour screw": 30.0}), _bench(0.7, n=5000, **old),
                               insufficient=notes) == []
    assert len(notes) == 1 and "표본 부족" in notes[0] and "n 99 / 5000" in notes[0]
    assert league.behaviour_worse_significant([60, 1000, "rate"], [30, 1000, "rate"])        # Poisson, 2x
    assert not league.behaviour_worse_significant([33, 1000, "rate"], [30, 1000, "rate"])
    assert league.behaviour_worse_significant([300, 1000, "share"], [400, 1000, "share"], either=True)
    no_counts = {"cells": {"random/search": {"matches": 200, "score": 0.7, "behaviour": {"⑦ colour screw": 30.0}}}}
    notes = []
    assert league.check_alarms(CFG, None, no_counts, _bench(0.7, **old), insufficient=notes) == []
    assert "표본 부족" in notes[0]                                    # an old benchmark.json without counts

SAMPLE_SHARD = Path(__file__).parent / "data" / "sample-shard.arrow"


def test_holdout_from_split_and_added_runs(tmp_path):
    import shutil
    split = tmp_path / "split.json"
    names = [str(tmp_path / f"s{i}.arrow") for i in range(50, 0, -1)]
    shutil.copy(SAMPLE_SHARD, tmp_path / "s1.arrow")  # the first shard is read (check_holdout)
    split.write_text(json.dumps({"test": names}))
    lg = league.init(tmp_path / "l", holdout_from=str(split))
    paths = (lg.root / "holdout.txt").read_text().split()
    assert len(paths) == 40 and paths[0] == str(tmp_path / "s1.arrow")
    assert lg.state["holdout"][0]["definition"]["split"] == str(split)
    run = tmp_path / "gen0-holdout"
    (run / "w0").mkdir(parents=True)
    for k in range(3):
        shutil.copy(SAMPLE_SHARD, run / "w0" / f"m{k}.arrow")
    assert league.holdout_add(lg, [str(run)], "3,000,000-3,000,099", "new deck Esper") == 3
    assert league.holdout_add(lg, [str(run)], "3,000,000-3,000,099", "again") == 0
    assert len((lg.root / "holdout.txt").read_text().split()) == 43
    assert lg.state["holdout"][1]["definition"]["seed_range"] == "3,000,000-3,000,099"


def test_behaviour_rows_parse_metrics_table():
    md = ("| matchup | mode | games | win % | ④ pass share | ⑤ mean turns |\n| --- | --- | ---: | ---: | ---: | ---: |\n"
          "| all | search | 956 | 50.0 | 46.1% (15824/34340) | 17.5 |\n")
    assert {k: v for k, v in league.behaviour_rows(md)["all|search"].items() if k != "_counts"} == {"games": 956, "win %": 50.0, "④ pass share": 46.1,
                                                       "⑤ mean turns": 17.5}


def _chunk(root, first, matches, tail="unintended fallbacks: 0 {}\nengine refusals asked again (not fallbacks): {}\n"
           "refusals of answers that broke a stated constraint (agent-core bug): 0\nRESULT PASS\n"):
    d = root / f"c{first}"
    d.mkdir(parents=True)
    (root / f"c{first}.range").write_text(f"{first} {len(matches)}\n")
    lines = [f"match lb-{first + i}: a in seat 0; games won a {x}, b {y}" for i, (x, y) in enumerate(matches)]
    (d / "summary.txt").write_text("\n".join(lines) + "\n" + tail)


def test_bench_summary_and_alarms_end_to_end(lg, tmp_path):
    runs, metrics = tmp_path / "runs", tmp_path / "metrics"
    metrics.mkdir()
    for p in league.plan(lg, "gen4", runs):
        _chunk(Path(p["dir"]), 0, [(0, 2), (1, 2), (2, 0)])
    (metrics / "league-gen4-bench-random-search.md").write_text(
        "| matchup | mode | games | ④ pass share |\n| --- | --- | ---: | ---: |\n| all | search | 8 | 40.0% (4/10) |\n",
        encoding="utf-8")
    b = league.bench_summary(lg, "gen4", runs, metrics)
    c = b["cells"]["random/search"]
    assert c["matches"] == 3 and c["score"] == pytest.approx(2 / 3) and c["behaviour"]["④ pass share"] == 40.0
    out = league.alarms(lg, "gen4", use_policy=False)
    assert out["triggered"] == [] and any("champion has no benchmark" in n for n in out["notes"])
    results, _ = league.run_results(lg, runs / "league-gen4-promote")
    assert results == [(0, 2), (1, 2), (2, 0)]


def _holdout_fakes(lg, kinds):
    (lg.root / "holdout.txt").write_text(str(Path(__file__).parent / "data" / "sample-shard.arrow") + "\n")
    calls = []

    def fake(ck, tables):
        calls.append(Path(ck).parent.name)
        n = sum(t.num_rows for t in tables)
        mask = np.ones((n, 3), bool)
        p = np.tile([0.6, 0.3, 0.1], (n, 1)) if "gen3" in str(ck) else np.tile([0.98, 0.01, 0.01], (n, 1))
        return p, mask, np.ones(n, int)

    def target(tables, spec):
        assert spec["kind"] == "completed-q"
        n = sum(t.num_rows for t in tables)
        return np.tile([0.1, 0.2, 0.7], (n, 1)), np.ones(n, bool)

    lg.config["alarms"]["min_rows"] = 1  # the sample shard has few rows
    return calls, dict(policy_fn=fake, target_fn=target, kind_fn=lambda lg_, g: kinds[g])


def test_alarms_with_policy_fn_on_holdout(lg, tmp_path, table):
    calls, fns = _holdout_fakes(lg, {"gen4": "completed-q", "gen3": "completed-q"})
    out = league.alarms(lg, "gen4", **fns)
    assert calls == ["gen4", "gen3"]
    # gen4 puts 0.98 on the candidate the target gives 0.1: far from its target, worse than gen3, and KL
    assert [t.split(":")[0] for t in out["triggered"]] == ["policy fit, decision type 1"] * 2 + ["policy KL vs the champion"]
    assert out["policy"]["1"]["excess_share"] > 0.9 and out["policy_targets"]["gen3"] == "completed-q"


def test_alarms_do_not_compare_the_excess_with_an_imitation_parent(lg, tmp_path, table):
    _, fns = _holdout_fakes(lg, {"gen4": "completed-q", "gen3": "imitation"})
    out = league.alarms(lg, "gen4", **fns)
    assert len(out["triggered"]) == 2 and "excess_ref" not in out["policy"]["1"]  # the fit itself, and KL
    assert any("not compared: gen3 trained on imitation" in n for n in out["notes"])


def test_alarms_skip_the_fit_for_a_generation_not_trained_on_the_holdout_target(lg, tmp_path, table):
    _, fns = _holdout_fakes(lg, {"gen4": "imitation", "gen3": "imitation"})
    fns["target_fn"] = lambda *a: pytest.fail("no target for an imitation generation")
    out = league.alarms(lg, "gen4", **fns)
    assert [t.split(":")[0] for t in out["triggered"]] == ["policy KL vs the champion"]
    assert any("fit to the training target not checked" in n for n in out["notes"])


def test_policy_target_of_a_checkpoint(tmp_path):
    torch = pytest.importorskip("torch")
    cases = {"imitation": {"step": 3}, "completed-q": {"epoch": 1.0, "init": "x"},
             "visits": {"epoch": 1.0, "init": "x", "policy_target": {"kind": "visits"}}}
    for kind, ck in cases.items():
        torch.save(ck, tmp_path / f"{kind}.pt")
        assert league.policy_target_of(tmp_path / f"{kind}.pt") == kind


def test_policy_outputs_runs_a_checkpoint(tmp_path, table, config):
    torch = pytest.importorskip("torch")
    from dataclasses import asdict
    from magicdosa import versions
    from magicdosa.model import PlayNet
    ck = tmp_path / "m.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "encoder_version": versions.ENCODER_VERSION,
                "model_version": versions.MODEL_VERSION}, ck)
    p, mask, dtype, trained = league.policy_outputs(ck, [table])
    assert p.shape == mask.shape and len(dtype) == table.num_rows == len(trained)
    assert trained.dtype == bool
    assert np.allclose(np.where(mask, p, 0).sum(-1)[mask.sum(-1) > 0], 1, atol=1e-4)


def test_cycle_check_every_third_generation(lg, tmp_path):
    for k in range(5, 10):
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "b")
    # registration order gen3 gen4 gen5 gen6 gen7 gen8 gen9: index 3 (gen6) and 6 (gen9) are due
    assert league.cycle_opponents(lg, "gen5") == []
    assert league.cycle_opponents(lg, "gen6") == [("gen4", 2), ("gen3", 3)]
    assert league.cycle_opponents(lg, "gen9") == [("gen7", 2), ("gen6", 3)]
    runs = tmp_path / "runs"
    cyc = [p for p in league.plan(lg, "gen6", runs) if "cycle" in p]
    assert [c["cycle"]["opponent"] for c in cyc] == ["gen4", "gen3"] and cyc[0]["kind"] == "bench"
    assert any("gen4" in s and "sideA" in s for s in cyc[0]["props"])
    _chunk(Path(cyc[0]["dir"]), 0, [(2, 0), (2, 1), (0, 2)])
    rows = league.cycle_summary(lg, "gen6", runs)
    assert rows[0]["matches"] == 3 and rows[1]["matches"] == 0
    trend = (lg.root / "cycle-trend.md").read_text(encoding="utf-8")
    assert "| gen6 | gen4 | 2 | 3 | 33.3% (at or below 50%)" in trend


def test_phase4_gates_need_a_policy_health_check(lg, tmp_path):
    with pytest.raises(SystemExit, match="no alarms.json"):
        league.gate_plan(lg, "gen4", tmp_path)
    f = lg.gen_dir("gen4") / "alarms.json"
    f.write_text(json.dumps({"triggered": [], "policy": None}))
    with pytest.raises(SystemExit, match="no policy check"):
        league.gate_plan(lg, "gen4", tmp_path)
    f.write_text(json.dumps({"triggered": ["policy KL vs the champion: mean over 3 decision types 0.9 > 0.5"],
                             "policy": {"1": {}}}))
    with pytest.raises(SystemExit, match="policy KL"):
        league.gate_plan(lg, "gen4", tmp_path)
    f.write_text(json.dumps({"triggered": ["benchmark random/search: ..."], "policy": {"1": {}}}))
    p = league.gate_plan(lg, "gen4", tmp_path)  # other alarms do not block the gate attempt
    assert [(x["gate"], x["kind"], x["report_only"]) for x in p] == [
        ("net", "net45", False), ("net", "bench", True), ("net", "bench", True), ("search", "win55", False)]
    assert p[0]["requires"] == [] and "FlatMC" in p[3]["notes"]
    assert "-Dmagicdosa.agentPolicyA=forge-ai" in p[0]["props"] and "-Dmagicdosa.pairedSeeds=true" in p[0]["props"]
    assert "-Dmagicdosa.flatMonteCarloA=true" in p[3]["props"]


def test_init_refuses_a_holdout_of_other_versions(tmp_path):
    bad = tmp_path / "old.arrow"
    bad.write_bytes(b"x")
    split = tmp_path / "split.json"
    split.write_text(json.dumps({"test": [str(bad)]}))
    with pytest.raises(SystemExit, match="holdout refused"):
        league.init(tmp_path / "l", holdout_from=str(split))
    assert league.DEFAULT_CONFIG["holdout"]["kind"] == "runs"  # the encoder-5 gen3-d split is no longer the default


def test_summary_problems_and_run_health(tmp_path):
    run = tmp_path / "run"
    _chunk(run, 0, [(0, 2)])
    _chunk(run, 1, [(2, 0)], tail="unintended fallbacks: 1 {a=1}\nengine refusals asked again (not fallbacks): "
                                  "{chooseTargets=2, x=1}\nRESULT FAIL\n")
    _chunk(run, 2, [(2, 1)], tail="")
    h = league.run_health(run)
    assert h["summaries"] == 3 and not h["ok"]
    assert h["problems"] == {"c1": ["unintended fallbacks 1", "engine refusals 3", "RESULT FAIL"],
                             "c2": ["no RESULT line"]}
    assert not league.run_health(tmp_path / "missing")["ok"]


def test_promotion_held_on_unhealthy_run_and_records_excluded(lg, tmp_path):
    _alarms(lg)
    run = tmp_path / "promo"
    _chunk(run, 0, [(0, 2)], tail="unintended fallbacks: 1 {a=1}\nRESULT PASS\n")
    h = league.run_health(run)
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100, excluded={7: "agent-core crash"}, health=h)
    assert d["outcome"] == "held" and "unintended fallbacks 1" in d["reason"] and lg.state["champion"] == "gen3"
    assert d["excluded_matches"] == {"7": "agent-core crash"}
    rec = json.loads((lg.gen_dir("gen4") / "promotion.json").read_text(encoding="utf-8"))
    assert rec["health"]["problems"] == {"c0": ["unintended fallbacks 1"]}
    d = league.promote(lg, "gen4", [(0, 2), (2, 0), (2, 1)] * 170, health=h)  # a reject is held too
    assert d["outcome"] == "held"
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100, health=h, accept_health="fallback reviewed")
    assert d["outcome"] == "promoted" and d["health_accepted"] == "fallback reviewed"


def test_benchmark_cell_health_is_an_alarm(lg, tmp_path):
    runs, metrics = tmp_path / "runs", tmp_path / "metrics"
    metrics.mkdir()
    for p in league.plan(lg, "gen4", runs):
        _chunk(Path(p["dir"]), 0, [(0, 2)], tail="RESULT FAIL\n" if p.get("cell") == "random/search" else
               "unintended fallbacks: 0 {}\nRESULT PASS\n")
    b = league.bench_summary(lg, "gen4", runs, metrics)
    assert not b["cells"]["random/search"]["health"]["ok"] and b["cells"]["forge-ai/search"]["health"]["ok"]
    out = league.alarms(lg, "gen4", use_policy=False)
    assert out["triggered"] == ["run health, benchmark random/search: c0: RESULT FAIL"]


def test_benchmark_cells_are_light_with_a_full_length_every_third_generation(lg, tmp_path):
    runs = tmp_path / "runs"
    for k in range(5, 8):
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "x")
    lengths = {}
    for g in ("gen3", "gen4", "gen5", "gen6"):  # registration order 0..3
        cells = [p for p in league.plan(lg, g, runs) if "cell" in p]
        size = lambda p: (p.get("matches"), p.get("games"))  # noqa: E731
        assert len({(p["length"], p["kind"], size(p)) for p in cells}) == 1
        lengths[g] = (cells[0]["length"], size(cells[0]), json.loads(Path(cells[0]["kind"]).read_text()))
    # light cells are counted in Bo3 matches, full cells in games
    assert lengths["gen3"][:2] == ("full", (None, 100)) and lengths["gen6"][:2] == ("full", (None, 100))
    assert lengths["gen4"][:2] == lengths["gen5"][:2] == ("light", (30, None))
    assert lengths["gen4"][2] == {"base": "bench", "cap_matches": 30}
    assert lengths["gen3"][2] == {"base": "bench", "cap_games": 100}
    from magicdosa import sprt
    light = sprt.Settings.of(str(lg.root / "bench-light.json"))
    # 30 matches whatever their length (3-game matches would have reached 30 games at match 10)
    assert sprt.run([(1, 2)] * 29, light).result == "running"
    v = sprt.run([(1, 2)] * 29 + [(0, 2)], light)
    assert v.result != "running" and v.matches == 30 and v.reason == "cap"
    assert light.max_matches() == 33 and sprt.Settings.of(str(lg.root / "bench-full.json")).max_matches() == 50


def _light_cell(score, matches, behaviour=None, recheck=None):
    b = _bench(score, matches, **(behaviour or {}))["cells"]["random/search"]["behaviour"]   # with counts (P14)
    c = {"matches": matches, "score": score, "behaviour": b, "length": "light"}
    if recheck:
        c["recheck"] = recheck
    return {"cells": {"random/search": c}}


def test_a_light_cell_alarm_waits_for_its_recheck():
    champ = _bench(0.80, 40, **{"③ land not played": 20.0})
    rechecks = []
    worse = {"③ land not played": 35.0}
    assert league.check_alarms(CFG, None, _light_cell(0.8, 12, worse), champ, rechecks) == []
    assert rechecks == [{"cell": "random/search", "alarms": [rechecks[0]["alarms"][0]]}]
    assert "③ land not played" in rechecks[0]["alarms"][0]
    # an unfinished recheck changes nothing; a finished one stands for the cell, either way
    running = {"matches": 20, "score": 0.8, "behaviour": worse, "finished": False}
    rechecks = []
    assert league.check_alarms(CFG, None, _light_cell(0.8, 12, worse, running), champ, rechecks) == [] and rechecks
    fine = {"matches": 40, "score": 0.8, "behaviour": {"③ land not played": 22.0}, "finished": True}
    rechecks = []
    assert league.check_alarms(CFG, None, _light_cell(0.8, 12, worse, fine), champ, rechecks) == [] and not rechecks
    bad = {"matches": 40, "score": 0.8, "behaviour": _light_cell(0.8, 40, worse)["cells"]["random/search"]["behaviour"],
           "finished": True}   # the recheck's behaviour with counts (P14)
    al = league.check_alarms(CFG, None, _light_cell(0.8, 12, worse, bad), champ, [])
    assert len(al) == 1 and al[0].endswith("(full-length recheck)")
    # a light cell has 30 matches: its win-rate alarm can fire, and also waits for the recheck
    rechecks = []
    assert league.check_alarms(CFG, None, _light_cell(0.30, 30), _bench(0.80, 40), rechecks) == []
    assert [r["cell"] for r in rechecks] == ["random/search"]
    # a full-length cell's alarms hold at once
    assert league.check_alarms(CFG, None, _bench(0.8, 40, **worse), champ, rechecks := []) != [] and not rechecks


def test_bench_recheck_end_to_end(lg, tmp_path):
    runs, metrics = tmp_path / "runs", tmp_path / "metrics"
    metrics.mkdir()
    # the champion's full benchmark: wins everything
    for p in league.plan(lg, "gen3", runs):
        if "cell" in p:
            _chunk(Path(p["dir"]), 0, [(0, 2)] * 50)
    league.bench_summary(lg, "gen3", runs, metrics)
    plan = league.plan(lg, "gen4", runs)  # gen4 is light
    for p in plan:
        bad = p.get("cell") == "random/search"
        _chunk(Path(p["dir"]), 0, [(2, 0)] * 30 if bad else [(0, 2)] * 30)  # a light cell: 30 matches
    (metrics / "league-gen4-bench-random-search.md").write_text(
        "| matchup | mode | ③ land not played |\n| --- | --- | ---: |\n| all | search | 40.0% (400/1000) |\n", encoding="utf-8")
    (metrics / "league-gen3-bench-random-search.md").write_text(
        "| matchup | mode | ③ land not played |\n| --- | --- | ---: |\n| all | search | 20.0% (200/1000) |\n", encoding="utf-8")
    league.bench_summary(lg, "gen3", runs, metrics)
    b = league.bench_summary(lg, "gen4", runs, metrics)
    assert b["cells"]["random/search"]["length"] == "light" and b["cells"]["random/search"]["finished"]
    out = league.alarms(lg, "gen4", use_policy=False)
    assert out["triggered"] == [] and [r["cell"] for r in out["rechecks"]] == ["random/search"]
    assert len(out["rechecks"][0]["alarms"]) == 2  # the win-rate drop and the behaviour alarm
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "not decided" and "rechecks pending" in d["reason"]
    assert lg.state["generations"]["gen4"]["status"] == "candidate"
    # the recheck is planned: full length, a fresh seed block, listed after the cells, not a cell itself
    plan2 = league.plan(lg, "gen4", runs)
    rc = [p for p in plan2 if "recheck_of" in p]
    assert len(rc) == 1 and rc[0]["recheck_of"] == "random/search" and rc[0]["games"] == 100
    assert rc[0]["run"] == "league-gen4-bench-random-search-recheck" and rc[0]["seed"] not in [p["seed"] for p in plan]
    assert rc[0]["kind"].endswith("bench-full.json")
    # the recheck finds the cell fine: the alarm is gone, promotion goes ahead
    _chunk(Path(rc[0]["dir"]), 0, [(0, 2)] * 50)
    (metrics / "league-gen4-bench-random-search-recheck.md").write_text(
        "| matchup | mode | ③ land not played |\n| --- | --- | ---: |\n| all | search | 21.0% |\n", encoding="utf-8")
    b = league.bench_summary(lg, "gen4", runs, metrics)
    assert b["cells"]["random/search"]["recheck"]["finished"]
    out = league.alarms(lg, "gen4", use_policy=False)
    assert out["triggered"] == [] and out["rechecks"] == []
    assert [p["run"] for p in league.plan(lg, "gen4", runs) if "recheck_of" in p] == [rc[0]["run"]]  # still listed
    assert league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)["outcome"] == "promoted"


def test_gate_summary_passes_only_healthy_runs(lg, tmp_path):
    (lg.gen_dir("gen4") / "alarms.json").write_text(json.dumps({"triggered": [], "policy": {"1": {}}}))
    runs = tmp_path / "runs"
    plan = league.gate_plan(lg, "gen4", runs)
    for p in plan:
        bad = p["gate"] == "search"
        _chunk(Path(p["dir"]), 0, [(0, 2)] * 300, tail="unintended fallbacks: 3 {}\nRESULT PASS\n" if bad else
               "unintended fallbacks: 0 {}\nRESULT PASS\n")
    rows = {r["run"]: r for r in league.gate_summary(lg, "gen4", runs)}
    net = rows["league-gen4-gate-net-net-argmax"]
    assert net["outcome"] == "PASS" and net["health"]["ok"]
    assert rows["league-gen4-gate-search-search"]["outcome"].startswith("held: c0: unintended fallbacks 3")
    assert "outcome" not in rows["league-gen4-gate-net-net-sample"]  # report only
    assert json.loads((lg.gen_dir("gen4") / "gates.json").read_text(encoding="utf-8"))


def test_add_selfplay_is_idempotent_and_split_reads_a_run_once(lg, tmp_path):
    from magicdosa import finetune
    run = tmp_path / "sp" / "gen4"
    (run / "u0").mkdir(parents=True)
    (run / "u0" / "s-0-g1.arrow").write_bytes(b"")
    assert league.add_selfplay(lg, "gen3", [str(run)]) == [str(run)]
    assert league.add_selfplay(lg, "gen3", [str(run)]) == []  # a rerun records nothing
    assert league.buffer_runs(lg) == [str(run)]
    split = finetune.split_runs([run, str(run)], 0.0, 0.0)
    assert len(split["train"]) == 1


def test_rollback_twice_goes_further_back(lg, tmp_path):
    _alarms(lg)
    league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "b")
    _alarms(lg, name="gen5")
    league.promote(lg, "gen5", [(0, 2), (0, 2), (2, 1)] * 100)
    assert lg.state["champion"] == "gen5"
    assert league.rollback(lg, None, "gen5 bad") == "gen4"
    assert league.rollback(lg, None, "gen4 bad too") == "gen3"  # not forward to gen5
    assert lg.state["generations"]["gen5"]["status"] == lg.state["generations"]["gen4"]["status"] == "rolled back"
    with pytest.raises(SystemExit, match="no earlier champion"):
        league.rollback(lg, None, "again")


def test_gen0_acceptance_runs_and_decision(lg, tmp_path):
    runs = tmp_path / "runs"
    plan = league.gen0_runs(lg, "gen3", runs)
    assert [p["accept"] for p in plan] == ["sample-vs-random", "search-vs-random", "argmax-vs-random",
                                           "search-vs-forge-ai", "argmax-vs-forge-ai"]
    seeds = [p["seed"] for p in plan]
    assert len(set(seeds)) == 5 and min(seeds) >= 9_000_000
    assert [p["seed"] for p in league.gen0_runs(league.League(lg.root), "gen3", runs)] == seeds  # remembered
    assert all("-Dmagicdosa.pairedSeeds=true" in p["props"] for p in plan)
    assert "-Dmagicdosa.agentPolicyA=random" in plan[0]["props"]
    assert "-Dmagicdosa.sideB.magicdosa.network.temperature=1" in plan[0]["props"]
    assert "-Dmagicdosa.agentPolicyA=forge-ai" in plan[3]["props"] and plan[3]["report_only"]
    # no holdout yet: not decided
    assert league.gen0_acceptance(lg, "gen3", runs)["passed"] is None
    (lg.root / "holdout.txt").write_text(str(SAMPLE_SHARD) + "\n")
    good = {"sample-vs-random": [(0, 2)] * 85 + [(2, 0)] * 15, "search-vs-random": [(0, 2)] * 50}
    for p in plan:
        _chunk(Path(p["dir"]), 0, good.get(p["accept"], [(1, 2), (2, 1)] * 40))
    fake = lambda ck, tables: {"auc": 0.80, "ece": 0.05, "bce": 0.5, "brier": 0.17}  # noqa: E731
    lg.config["alarms"]["min_rows"] = 1  # the sample shard has few rows
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)
    assert a["passed"] is True and a["failed"] == []
    table = league.gen0_acceptance_table(a)
    assert "PASSED" in table and "gen0-run2 (old gen0)" in table and "proposed" in table
    bad = lambda ck, tables: {"auc": 0.70, "ece": 0.05, "bce": 0.5, "brier": 0.17}  # noqa: E731
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=bad, policy_fn=_peaked)
    assert a["passed"] is False and a["failed"] == ["holdout AUC 0.700 < 0.74"]


def test_search_props_go_on_every_search_mode_side(lg, tmp_path):
    # league.json search.props (2026-12-05: gen0 ships the policy prior with the uniform mix, so acceptance, promotion,
    # benchmarks and gates measure it): each search-mode side gets them as its own property, no other mode does
    assert league.search_props(lg) == []
    plain = league.gen0_runs(lg, "gen3", tmp_path / "runs")
    assert not any("prior" in " ".join(p["props"]) for p in plain)
    lg.config["search"] = {"props": ["-Dmagicdosa.search.prior=policy", "-Dmagicdosa.search.priorMix=0.2"]}
    acc = {p["accept"]: p["props"] for p in league.gen0_runs(lg, "gen3", tmp_path / "runs")}
    for key in ("search-vs-random", "search-vs-forge-ai"):
        assert "-Dmagicdosa.sideB.magicdosa.search.prior=policy" in acc[key]
        assert "-Dmagicdosa.sideB.magicdosa.search.priorMix=0.2" in acc[key]
        assert not any(p.startswith("-Dmagicdosa.search.prior") for p in acc[key])  # never global: A is not searching
    for key in ("sample-vs-random", "argmax-vs-random", "argmax-vs-forge-ai"):
        assert not any("prior" in p for p in acc[key])
    p = league.plan(lg, "gen4", tmp_path / "runs")
    promo = p[0]["props"]
    assert "-Dmagicdosa.sideA.magicdosa.search.prior=policy" in promo  # the champion searches the same way
    assert "-Dmagicdosa.sideB.magicdosa.search.prior=policy" in promo
    greedy = [x for x in p if x.get("cell") == "champion/value-greedy"][0]["props"]
    assert not any("prior" in s for s in greedy)
    gates = {x["run"]: x["props"] for x in league.gate_plan(lg, "gen4", tmp_path / "runs", check=False)}
    assert any("-Dmagicdosa.sideB.magicdosa.search.prior=policy" in v for k, v in gates.items() if "search" in k)
    lg.config["search"] = {"props": ["magicdosa.search.prior=policy"]}
    with pytest.raises(SystemExit, match="search.props"):
        league.gen0_runs(lg, "gen3", tmp_path / "runs")


def test_the_quiet_playout_cut_goes_where_the_cap_goes(lg, tmp_path):
    # 2026-12-15 (protocol 52): the cap and the quiet cut together in search.props: both sides of the promotion, every
    # search side of the benchmark, gates and acceptance; the full-budget check lets them through as it does the cap
    cap, quiet = "search.turnPlayoutMaxRequests=1", "search.turnPlayoutCutQuiet=true"
    lg.config["search"] = {"props": ["-Dmagicdosa." + cap, "-Dmagicdosa." + quiet]}
    p = league.plan(lg, "gen4", tmp_path / "runs")
    runs = p + league.gen0_runs(lg, "gen3", tmp_path / "runs") \
        + league.gate_plan(lg, "gen4", tmp_path / "runs", check=False)
    league.check_full_budget(runs, "test")
    for side in ("A", "B"):
        s = f"-Dmagicdosa.side{side}.magicdosa."
        assert s + cap in p[0]["props"] and s + quiet in p[0]["props"]
        assert all((s + cap in r["props"]) == (s + quiet in r["props"]) for r in runs)


def test_gen0_acceptance_health_held_until_a_person_accepts_it(lg, tmp_path):
    runs = tmp_path / "runs"
    plan = league.gen0_runs(lg, "gen3", runs)
    (lg.root / "holdout.txt").write_text(str(SAMPLE_SHARD) + "\n")
    good = {"sample-vs-random": [(0, 2)] * 85 + [(2, 0)] * 15, "search-vs-random": [(0, 2)] * 50}
    for p in plan:
        _chunk(Path(p["dir"]), 0, good.get(p["accept"], [(1, 2), (2, 1)] * 40))
    _chunk(Path(plan[0]["dir"]), 200, [(0, 2)] * 2, tail="unintended fallbacks: 0 {}\nRESULT FAIL\n")
    fake = lambda ck, tables: {"auc": 0.80, "ece": 0.05, "bce": 0.5, "brier": 0.17}  # noqa: E731
    lg.config["alarms"]["min_rows"] = 1
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)
    assert a["passed"] is None and a["runs"][0]["outcome"].startswith("held: ")
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked,
                               accept_health={"sample-vs-random": "shadow-only error, record untouched"})
    assert a["passed"] is True and a["runs"][0]["outcome"] == "PASS"
    assert a["runs"][0]["health_accepted"] == "shadow-only error, record untouched"
    assert "health accepted: " in league.gen0_acceptance_table(a)


def _policy_fn(probs):
    def fn(ck, tables):
        n = sum(t.num_rows for t in tables)
        return np.tile(probs, (n, 1)), np.ones((n, 3), bool), np.ones(n, int)
    return fn


_peaked = _policy_fn([0.8, 0.15, 0.05])


def test_prior_health_combines_the_sampling_run_and_the_entropy_check(lg, tmp_path):
    runs = tmp_path / "runs"
    plan = league.gen0_runs(lg, "gen3", runs)
    (lg.root / "holdout.txt").write_text(str(SAMPLE_SHARD) + "\n")
    lg.config["alarms"]["min_rows"] = 1
    fake = lambda ck, tables: {"auc": 0.80, "ece": 0.05, "bce": 0.5, "brier": 0.17}  # noqa: E731
    by = {p["accept"]: Path(p["dir"]) for p in plan}
    # no search-run shards yet: entropy not measured, whatever the sampling run says
    _chunk(by["sample-vs-random"], 0, [(0, 2)] * 85 + [(2, 0)] * 15)
    other = by["search-vs-random"] / "c0" / "shards-random"  # the opponent's shards never count
    other.mkdir(parents=True)
    shutil.copy(SAMPLE_SHARD, other / "x.arrow")
    ph = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)["prior_health"]
    assert ph["passed"] is None and any("policy entropy not measured" in n for n in ph["notes"])
    shutil.rmtree(by["sample-vs-random"])
    for key in ("search-vs-random", "search-vs-forge-ai"):
        own = by[key] / "c0" / "shards-x1"  # HeadToHead names the searching side by its multiplier
        own.mkdir(parents=True, exist_ok=True)
        shutil.copy(SAMPLE_SHARD, own / "x.arrow")
    crashed = by["search-vs-random"] / "c2.crashed.1" / "shards-x1"
    crashed.mkdir(parents=True)
    shutil.copy(SAMPLE_SHARD, crashed / "x.arrow")
    plan_ = league.gen0_runs(lg, "gen3", runs)
    assert len(league.entropy_shards(lg, "gen3", plan_)) == 2
    assert {league.h2h_label(p["props"], "B") for p in plan_ if p["accept"].startswith("search")} == {"x1"}
    # sampling run still short of its 200 games: not decided, whatever the entropy says
    _chunk(by["sample-vs-random"], 0, [(0, 2)] * 40)
    _chunk(by["argmax-vs-random"], 0, [(0, 2)] * 30)
    ph = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)["prior_health"]
    assert ph["passed"] is None and any("sample-vs-random: running" in n for n in ph["notes"])
    assert ph["report_only"]["matches"] == 30
    assert league.prior_healthy(lg, "gen3")[0] is False
    # sampling at 85%: passes with a peaked policy...
    shutil.rmtree(by["sample-vs-random"])
    _chunk(by["sample-vs-random"], 0, [(0, 2)] * 85 + [(2, 0)] * 15)
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)
    assert a["prior_health"]["passed"] is True and a["prior_health"]["entropy"]["checked_types"] == ["1"]
    assert any("policy entropy on 2 shards" in n for n in a["prior_health"]["notes"])
    assert json.loads((lg.gen_dir("gen3") / "prior-health.json").read_text())["passed"] is True
    assert "Prior health" in league.gen0_acceptance_table(a) and league.prior_healthy(lg, "gen3")[0]
    # ...and fails with a flat one (entropy above 0.95 x uniform), without changing gen0's own verdict
    a = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_policy_fn([0.34, 0.33, 0.33]))
    assert a["prior_health"]["passed"] is False and "flattened" in a["prior_health"]["failed"][0]
    assert not league.prior_healthy(lg, "gen3")[0]
    # a failed sampling run fails it too
    shutil.rmtree(by["sample-vs-random"])
    _chunk(by["sample-vs-random"], 0, [(0, 2)] * 70 + [(2, 0)] * 30)
    ph = league.gen0_acceptance(lg, "gen3", runs, value_fn=fake, policy_fn=_peaked)["prior_health"]
    assert ph["passed"] is False and ph["failed"][0].startswith("sample-vs-random: FAIL")


def test_policy_prior_props_need_a_passing_prior_health(lg):
    on = ["-Dmagicdosa.agentPolicyA=search", "-Dmagicdosa.sideA.magicdosa.search.prior=policy"]
    league.check_prior_props(lg, "gen3", ["-Dmagicdosa.search.prior=uniform"])  # uniform needs nothing
    with pytest.raises(SystemExit, match="no prior-health verdict"):
        league.check_prior_props(lg, "gen3", on)
    with pytest.raises(SystemExit, match="refused"):
        league.check_prior_props(lg, "gen3", ["-Dmagicdosa.agentJvmArgs=-Xss4m -Dmagicdosa.search.prior=policy"])
    (lg.gen_dir("gen3") / "prior-health.json").write_text(json.dumps({"passed": False, "failed": ["flat"]}))
    with pytest.raises(SystemExit, match="failed: flat"):
        league.check_prior_props(lg, "gen3", on)
    (lg.gen_dir("gen3") / "prior-health.json").write_text(json.dumps({"passed": True, "time": "t"}))
    league.check_prior_props(lg, "gen3", on)


def test_gen0_sample_run_needs_80_percent_and_search_run_significance():
    from magicdosa import sprt
    s80, s50 = sprt.Settings.of("gen0-sample80"), sprt.Settings.of("gen0-above50")
    assert sprt.run([(0, 2)] * 64 + [(2, 0)] * 16, s80).result == "running"  # 160 games, cap 200
    assert sprt.run([(0, 2)] * 80 + [(2, 0)] * 20, s80).result == "PASS"     # 80% at the cap
    assert sprt.run([(0, 2)] * 79 + [(2, 0)] * 21, s80).result == "FAIL"
    assert sprt.run([(0, 2)] * 40 + [(2, 0)] * 10, s50).result == "PASS"     # Wilson lower end above 50%
    assert sprt.run([(0, 2)] * 27 + [(2, 0)] * 23, s50).result == "FAIL"


def test_holdout_value_runs_a_checkpoint(tmp_path, table, config):
    torch = pytest.importorskip("torch")
    from dataclasses import asdict
    from magicdosa import versions
    from magicdosa.model import PlayNet
    ck = tmp_path / "m.pt"
    torch.save({"config": asdict(config), "state": PlayNet(config).state_dict(),
                "encoder_version": versions.ENCODER_VERSION, "model_version": versions.MODEL_VERSION}, ck)
    v = league.holdout_value(ck, [table])
    assert v["rows"] > 0 and {"auc", "ece", "bce", "brier"} <= set(v)


def test_holdout_protocols_follow_versions(lg):
    from magicdosa import versions
    assert league.holdout_protocols(lg)[-1] == versions.PROTOCOL_VERSION
    assert set(versions.COMPATIBLE_PROTOCOLS) <= set(league.holdout_protocols(lg))
    lg.config["holdout_protocols"] = [14]  # a list frozen by an older league.json is ignored
    assert 14 not in league.holdout_protocols(lg)
    lg.config["holdout_extra_protocols"] = [14]
    assert 14 in league.holdout_protocols(lg)
    assert "holdout_protocols" not in league.DEFAULT_CONFIG


def test_budget_randomization_is_refused_outside_self_play(lg, tmp_path, monkeypatch):
    # 2026-11-30 directive "처리량" item 3: promotion, benchmark, gates and acceptance always search on the full budget
    on = ["-Dmagicdosa.search.fullBudgetP=0.25", "-Dmagicdosa.sideB.magicdosa.search.reducedBudgetFraction=0.25",
          "-Dmagicdosa.agentJvmArgs=-Xss4m -Dmagicdosa.search.fullBudgetP=0.5"]
    assert league.budget_random_props(on + ["-Dmagicdosa.search.gumbelNoise=true"]) == on
    for p in on:
        with pytest.raises(SystemExit, match="self-play only"):
            league.check_full_budget([{"run": "x", "props": [p]}], "gate")
    league.check_full_budget([{"run": "x", "props": ["-Dmagicdosa.search.gumbelNoise=true"]}], "gate")
    with pytest.raises(SystemExit, match="handicap"):
        league.check_full_budget([{"run": "x", "props": ["-Dmagicdosa.agentJvmArgs=-Dmagicdosa.handicapMulligan=true"]}], "promotion")
    assert all(not league.budget_random_props(p["props"]) for p in league.plan(lg, "gen4", tmp_path / "runs"))
    monkeypatch.setattr(league, "COMMON", league.COMMON + [on[0]])
    with pytest.raises(SystemExit, match="promotion and benchmark run .*self-play only"):
        league.plan(lg, "gen4", tmp_path / "runs")
    with pytest.raises(SystemExit, match="gen0 acceptance run .*self-play only"):
        league.gen0_runs(lg, "gen4", tmp_path / "runs")


def test_promotion_is_held_across_value_targets_unless_accepted(lg):
    """F4 (2026-12-04): generations whose value heads learned different targets are not promoted over each other
    without a reason."""
    _alarms(lg)
    for name, vt in (("gen3", "mc"), ("gen4", "boundary-lambda+boundary(lambda=0.3)")):
        f = lg.gen_dir(name) / "meta.json"
        meta = json.loads(f.read_text(encoding="utf-8"))
        meta["value_target"] = vt
        f.write_text(json.dumps(meta), encoding="utf-8")
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "held" and "value target differs" in d["reason"] and lg.state["champion"] == "gen3"
    lg.state["generations"]["gen4"]["status"] = "candidate"
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100, accept_value_target="F4 switch, user decision")
    assert d["outcome"] == "promoted" and d["value_target_accepted"].startswith("F4")


# ---------------------------------------------------------------- budget randomization per deck (2026-12-07)

DECKS = ["IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck"]


def test_deck_cells_are_four_mirrors_of_net_argmax_vs_forge_ai_every_generation(lg, tmp_path):
    p = league.plan(lg, "gen4", tmp_path / "runs")
    cells = [x for x in p if "deck_cell" in x]
    assert [x["deck_cell"] for x in cells] == DECKS
    for x in cells:
        assert x["matches"] == 30 and json.loads(Path(x["kind"]).read_text())["cap_matches"] == 30
        assert f"-Dmagicdosa.mirrorDeck={x['deck_cell']}" in x["props"]
        assert "-Dmagicdosa.agentPolicyA=forge-ai" in x["props"] and "-Dmagicdosa.agentPolicyB=network" in x["props"]
        assert not league.budget_random_props(x["props"])  # full budget, as every benchmark
        assert not league.is_promotion_run(x)
    seeds = [x["seed"] for x in p]
    assert len(set(seeds)) == len(seeds)  # each its own fresh block
    assert [league.is_promotion_run(x) for x in p].count(True) == 1
    # every generation, also a light-benchmark one, and also without a champion to play
    assert len([x for x in league.plan(lg, "gen3", tmp_path / "runs") if "deck_cell" in x]) == 4


def _deck_bench(lg, gen, scores, ok=True):
    d = lg.gen_dir(gen)
    cells = {deck: {"matches": 30, "score": s, "finished": True, "health": {"ok": ok}}
             for deck, s in scores.items() if s is not None}
    (d / "benchmark.json").write_text(json.dumps({"generation": gen, "cells": {}, "deck_cells": cells}))


def test_budget_randomization_turns_on_only_by_hand(lg):
    """2026-12-07: the automatic Forge AI-based turn-on rule is dropped. A deck is on only when league.json
    budget_random.on names it; the deck cells, an old state.json entry or a good score turn nothing on."""
    izz, azo, yaw, rak = DECKS
    assert league.DEFAULT_CONFIG["budget_random"]["on"] == [] and league.budget_on(lg) == []
    assert not hasattr(league, "budget_judge") and "on_score" not in league.DEFAULT_CONFIG["budget_random"]
    _deck_bench(lg, "gen3", {d: 0.9 for d in DECKS})
    _deck_bench(lg, "gen4", {d: 0.9 for d in DECKS})
    lg.state["budget_random"] = {izz: {"generation": "gen4", "scores": []}}  # the old automatic state: ignored
    lg.config["budget_random"]["settings"] = {izz: {"full_budget_p": 0.25, "reduced_budget_fraction": 0.25}}
    assert league.budget_on(lg) == [] and league.seat_budget_props(lg, "A", izz) == []
    lg.config["budget_random"]["on"] = [izz, yaw]
    assert league.budget_on(lg) == [izz, yaw]
    assert league.seat_budget_props(lg, "A", izz) == ["-Dmagicdosa.sideA.magicdosa.search.fullBudgetP=0.25",
                                                      "-Dmagicdosa.sideA.magicdosa.search.reducedBudgetFraction=0.25"]
    assert league.seat_budget_props(lg, "B", yaw) == []  # on, but no p / f yet: full budget
    lg.config["budget_random"]["on"] = [izz, "Unknown.dck"]
    with pytest.raises(ValueError):
        league.budget_on(lg)


def test_bench_summary_keeps_deck_cells_as_reference_and_turns_nothing_on(lg, tmp_path):
    runs, metrics = tmp_path / "runs", tmp_path / "metrics"
    metrics.mkdir()
    for gen in ("gen3", "gen4"):
        for p in league.plan(lg, gen, runs):
            if "deck_cell" in p and not Path(p["dir"]).exists():
                win = p["deck_cell"] == "IzzetProwess.dck"
                _chunk(Path(p["dir"]), 0, [(0, 2)] * 15 + ([(0, 2)] if win else [(2, 0)]) * 15)
        b = league.bench_summary(lg, gen, runs, metrics)
        assert b["deck_cells"]["IzzetProwess.dck"]["score"] == 1.0
        assert b["deck_cells"]["Yawgmoth.dck"]["score"] == 0.5 and b["deck_cells"]["Yawgmoth.dck"]["finished"]
        assert "IzzetProwess.dck" not in b["cells"]
    # gen3 and gen4 all at >= 50%: reference only, nothing turns on (2026-12-07)
    assert "budget_random_on" not in b
    assert league.budget_on(lg) == [] and "budget_random" not in lg.state
    assert not [e for e in lg.state["events"] if e["event"] == "budget-random-on"]


def test_seat_props_only_for_a_deck_that_is_on_with_its_ratio(lg):
    izz = "IzzetProwess.dck"
    assert league.seat_budget_props(lg, "A", izz) == []  # every deck starts off
    lg.config["budget_random"]["on"] = [izz]
    assert league.seat_budget_props(lg, "A", izz) == []  # on, but p / f not chosen yet: full budget
    lg.config["budget_random"]["settings"] = {izz: {"full_budget_p": 0.25, "reduced_budget_fraction": 0.25}}
    assert league.seat_budget_props(lg, "B", izz) == ["-Dmagicdosa.sideB.magicdosa.search.fullBudgetP=0.25",
                                                      "-Dmagicdosa.sideB.magicdosa.search.reducedBudgetFraction=0.25"]
    assert league.seat_budget_props(lg, "A", "RakdosMidrange.dck") == []
    assert league.DEFAULT_CONFIG["budget_random"]["settings"] == {}  # no default that turns anything on


def test_ratio_plan_randomizes_one_side_and_stays_out_of_promotion(lg, tmp_path):
    runs = tmp_path / "runs"
    p = league.ratio_plan(lg, "AzoriousControl.dck", runs)
    assert [x["run"] for x in p] == ["league-ratio-gen3-AzoriousControl-full",
                                     "league-ratio-gen3-AzoriousControl-p0.25-f0.25",
                                     "league-ratio-gen3-AzoriousControl-p0.5-f0.25"]
    assert json.loads(Path(p[0]["kind"]).read_text()) == {"base": "bench", "cap_matches": 100}
    for x in p:
        assert "-Dmagicdosa.mirrorDeck=AzoriousControl.dck" in x["props"]
        assert "-Dmagicdosa.agentPolicyA=search" in x["props"] and "-Dmagicdosa.agentPolicyB=search" in x["props"]
        assert not [q for q in x["props"] if "sideA" in q and league.budget_random_props([q])]  # A always full
    assert not league.budget_random_props(p[0]["props"])
    assert league.budget_random_props(p[1]["props"]) == ["-Dmagicdosa.sideB.magicdosa.search.fullBudgetP=0.25",
                                                         "-Dmagicdosa.sideB.magicdosa.search.reducedBudgetFraction=0.25"]
    assert "-Dmagicdosa.sideB.magicdosa.search.fullBudgetP=0.5" in p[2]["props"]
    assert len({x["seed"] for x in p}) == 3
    # never part of a generation's plan (promotion, benchmark), which still refuses the properties
    assert not {x["run"] for x in p} & {x["run"] for x in league.plan(lg, "gen4", runs)}
    with pytest.raises(SystemExit, match="self-play only"):
        league.check_full_budget(p[1:2], "promotion and benchmark")
    # summary: B's score drop and the throughput gain against the full-vs-full run
    _chunk(Path(p[0]["dir"]), 0, [(0, 2), (2, 0)] * 5)          # 10 matches, B 50%, 20 games
    _chunk(Path(p[1]["dir"]), 0, [(0, 2)] * 4 + [(2, 0)] * 6)   # B 40%
    _chunk(Path(p[2]["dir"]), 0, [(0, 2)] * 5 + [(2, 0)] * 5)   # B 50%
    hours = {p[0]["dir"]: 4.0, p[1]["dir"]: 3.0, p[2]["dir"]: 3.5}
    s = league.ratio_summary(lg, "AzoriousControl.dck", runs, hours_fn=lambda d: hours[d])
    a, b = s["candidates"]
    assert (a["p"], a["f"]) == (0.25, 0.25) and a["drop_vs_half"] == pytest.approx(0.1)
    assert a["drop_vs_full_run"] == pytest.approx(0.1) and b["drop_vs_half"] == pytest.approx(0.0)
    assert s["baseline"]["games_per_hour"] == pytest.approx(5.0)           # 20 games in 4 core-hours
    assert a["gain_one_seat"] == pytest.approx((20 / 3) / 5)               # 1.33x
    assert a["gain_both_seats_est"] == pytest.approx(2.0)  # per game 0.2 -> 0.15 h with one seat: 0.2 / (0.3 - 0.2)
    assert (lg.root / "budget-ratio-AzoriousControl.json").exists()
    assert "| 0.25 | 0.25 | 10 | 40.0%" in league.ratio_table(s)


# ---------------------------------------------------------------- multi-deck self-play (2026-12-07)

DECKS4 = ["IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck"]


def test_all_matchups_are_four_mirrors_and_six_cross_pairs():
    ms = league.all_matchups(DECKS4)
    assert len(ms) == 10 and sum(x == y for x, y in ms) == 4
    assert all(x <= y for x, y in ms) and len({league.matchup_key(*m) for m in ms}) == 10
    assert league.matchup_key("Yawgmoth.dck", "AzoriousControl.dck") == "AzoriousControl.dck|Yawgmoth.dck"


def test_matchup_layout_is_balanced_and_seeded():
    a = league.matchup_layout(DECKS4, {}, 100, 9_001_000)
    assert a == league.matchup_layout(DECKS4, {}, 100, 9_001_000)
    assert a != league.matchup_layout(DECKS4, {}, 100, 9_002_000)  # another seed block, another order
    assert sum(n for _, _, n in a) == 100 and len(a) == 16
    per = {}
    for x, y, n in a:
        per[league.matchup_key(x, y)] = per.get(league.matchup_key(x, y), 0) + n
    assert sorted(per.values()) == [10] * 10
    seated = {(x, y): n for x, y, n in a}
    assert all(seated[(x, y)] == 5 and seated[(y, x)] == 5 for x, y in league.all_matchups(DECKS4) if x != y)
    small = league.matchup_layout(DECKS4, {}, 7, 1)  # fewer matches than matchups: seven get one each
    assert sum(n for *_, n in small) == 7 and all(n == 1 for *_, n in small)
    with pytest.raises(ValueError):
        league.matchup_layout(["A.dck"], {"A.dck|A.dck": 0}, 10, 1)


def test_draw_matchup_is_seeded_and_honours_weights():
    w = {league.matchup_key(*m): 0 for m in league.all_matchups(DECKS4)}
    w["AzoriousControl.dck|Yawgmoth.dck"] = 1
    seen = {league.draw_matchup(DECKS4, w, 5, k) for k in range(20)}
    assert seen == {("AzoriousControl.dck", "Yawgmoth.dck"), ("Yawgmoth.dck", "AzoriousControl.dck")}
    assert league.draw_matchup(DECKS4, {}, 5, 3) == league.draw_matchup(DECKS4, {}, 5, 3)


def test_selfplay_matchups_from_unit_summaries(tmp_path):
    run = tmp_path / "sp"
    for name, d0, d1, matches, games, won0, won1 in [
            ("u0-a", "Yawgmoth.dck", "AzoriousControl.dck", 4, 10, 6, 0),
            ("u1-b", "AzoriousControl.dck", "Yawgmoth.dck", 4, 10, 3, 0),
            ("u2-c", "Yawgmoth.dck", "Yawgmoth.dck", 2, 5, 2, 1)]:
        (run / name).mkdir(parents=True)
        (run / name / "summary.txt").write_text(
            f"match s-0: x1-A in seat 0; games won x1-A 2, x1-B 1\n"
            f"seat 0 won {won0} of {games} games with x1-A in it, {won1} of 0 with x1-B in it\n"
            f"== lane 0: matches 0-1 (2 lanes on threads of one JVM)\n"
            f"{d0} (agent, random) vs {d1} (Forge AI): matches={matches // 2} games={games // 2} errors=0\n"
            f"{d0} (agent, random) vs {d1} (Forge AI): matches={matches - matches // 2} games={games - games // 2} "
            f"errors=0\nRESULT PASS\n")
    (run / "u3-crashed").mkdir()  # no summary: not counted
    mu = league.selfplay_matchups([run])
    cross = mu["AzoriousControl.dck|Yawgmoth.dck"]
    assert cross["matches"] == 8 and cross["games"] == 20 and cross["seat0_won"] == 9
    # Azorius (first by name) won 10 - 6 = 4 games as deck1 and 3 as deck0
    assert cross["first_won"] == 7 and abs(cross["first_rate"] - 0.35) < 1e-9
    mirror = mu["Yawgmoth.dck|Yawgmoth.dck"]
    assert mirror["games"] == 5 and mirror["seat0_won"] == 3 and mirror["first_rate"] is None
    assert league.unit_matchup(run / "u3-crashed" / "summary.txt") is None


def test_h2h_label_follows_headtohead():
    assert league.h2h_label(["-Dmagicdosa.agentPolicyA=random", "-Dmagicdosa.agentPolicyB=search",
                             "-Dmagicdosa.agentBudgetMultiplierB=1"], "B") == "x1"
    assert league.h2h_label(["-Dmagicdosa.agentPolicyA=forge-ai", "-Dmagicdosa.agentPolicyB=network"], "A") == "forge-ai"
    assert league.h2h_label(["-Dmagicdosa.agentPolicyA=search", "-Dmagicdosa.agentPolicyB=search",
                             "-Dmagicdosa.agentBudgetMultiplierA=1", "-Dmagicdosa.agentBudgetMultiplierB=1"], "B") == "x1-B"
    assert league.h2h_label(["-Dmagicdosa.agentPolicyB=search"], "B") == "x4"


# ---------------------------------------------------------------- four-deck operation (user decisions 2026-12-07)

def _mode_all(lg, **mu):
    lg.config.setdefault("loop", {})["selfplay_matchups"] = {"mode": "all", "decks": DECKS, **mu}


def _schedule(p):
    f = [x for x in p["props"] if x.startswith("-Dmagicdosa.h2hSchedule=")]
    return [tuple(ln.split()[1:]) for ln in Path(f[0].split("=", 1)[1]).read_text().splitlines()] if f else None


def test_mix_schedule_pairs_matches_and_follows_the_weights_in_every_prefix():
    s = league.mix_schedule(DECKS, {}, 1000, 7)
    assert all(s[2 * k] == s[2 * k + 1] for k in range(500))  # pairs: each side once with each deck of the pair
    first = s[:40]  # one round: 4 mirrors x 2 pairs + 12 seatings x 1 pair
    count = {}
    for d in first[::2]:
        count[d] = count.get(d, 0) + 1
    assert len(count) == 16 and all(count[(d, d)] == 2 for d in DECKS)
    assert all(n == 1 for (x, y), n in count.items() if x != y)  # each cross matchup half with either deck in seat 0
    for n in (40, 200, 800):  # every prefix close to equal by unordered matchup
        per = {}
        for x, y in s[:n:2]:
            per[league.matchup_key(x, y)] = per.get(league.matchup_key(x, y), 0) + 1
        assert len(per) == 10 and max(per.values()) - min(per.values()) <= 1
    assert league.mix_schedule(DECKS, {}, 1000, 7) == s  # reproducible
    w0 = league.mix_schedule(DECKS, {"Yawgmoth.dck|Yawgmoth.dck": 0, "IzzetProwess.dck|Yawgmoth.dck": 0}, 400, 7)
    assert ("Yawgmoth.dck", "Yawgmoth.dck") not in w0 and ("Yawgmoth.dck", "IzzetProwess.dck") not in w0
    assert ("IzzetProwess.dck", "Yawgmoth.dck") not in w0 and ("Yawgmoth.dck", "RakdosMidrange.dck") in w0
    grid = league.mix_schedule(DECKS, {}, 64, 1, cross_weight=2.0)  # 4x4: every seated pair once per 16 pairs
    assert len(set(grid[:32])) == 16
    with pytest.raises(ValueError):
        league.mix_schedule(DECKS, {league.matchup_key(x, y): 0 for x, y in league.all_matchups(DECKS)}, 10, 1)


def test_h2h_costs_file_goes_to_mixed_runs_only_when_set(lg, tmp_path):
    _mode_all(lg)
    promo = [x for x in league.plan(lg, "gen4", tmp_path / "runs") if league.is_promotion_run(x)][0]
    assert not [x for x in promo["props"] if x.startswith("-Dmagicdosa.h2hCosts=")]   # unset: queue in number order
    costs = tmp_path / "costs.txt"
    lg.config["h2h_costs"] = str(costs)
    promo = [x for x in league.plan(lg, "gen4", tmp_path / "runs") if league.is_promotion_run(x)][0]
    assert f"-Dmagicdosa.h2hCosts={costs.as_posix()}" in promo["props"]


def test_single_mode_plans_stay_the_izzet_mirror(lg, tmp_path):
    p = league.plan(lg, "gen4", tmp_path / "runs")
    assert all(_schedule(x) is None and not x.get("mix") for x in p)
    assert any(x.get("cell") == "champion/search" for x in p)


def test_all_mode_promotion_and_champion_cells_play_the_mix_other_cells_stay_izzet(lg, tmp_path):
    _mode_all(lg, weights={"Yawgmoth.dck|Yawgmoth.dck": 0})
    p = league.plan(lg, "gen4", tmp_path / "runs")
    promo = [x for x in p if league.is_promotion_run(x)][0]
    s = _schedule(promo)
    assert promo["mix"] and len(s) == lg.config["seeds"]["block"] and ("Yawgmoth.dck", "Yawgmoth.dck") not in s
    assert s == league.mix_schedule(DECKS, {"Yawgmoth.dck|Yawgmoth.dck": 0}, len(s), promo["seed"])
    assert promo["kind"].endswith("promotion-sprt.json")  # SPRT 45/55, cap 800: the same kind
    cells = {x["cell"]: x for x in p if "cell" in x}
    assert "champion/search" not in cells and cells["champion-mix/search"]["mix"]
    assert _schedule(cells["champion-mix/search"])[:40] == league.mix_schedule(
        DECKS, {"Yawgmoth.dck|Yawgmoth.dck": 0}, 40, cells["champion-mix/search"]["seed"])
    for c, x in cells.items():  # Forge AI etc. stay the Izzet mirror (Izzet-forgetting alarms)
        if not c.startswith("champion"):
            assert _schedule(x) is None and not any("mirrorDeck" in q for q in x["props"])
    assert len([x for x in p if "deck_cell" in x]) == 4  # per-deck vs Forge AI cells stay (reference)
    # a schedule is written once: a weight changed by hand later does not move a run already planned
    lg.config["loop"]["selfplay_matchups"]["weights"] = {}
    again = [x for x in league.plan(lg, "gen4", tmp_path / "runs") if league.is_promotion_run(x)][0]
    assert _schedule(again) == s


def test_all_mode_cycle_check_plays_the_4x4_and_reports_each_deck_pair(lg, tmp_path):
    for k in range(5, 7):
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "b")
    _mode_all(lg)
    runs = tmp_path / "runs"
    cyc = [p for p in league.plan(lg, "gen6", runs) if "cycle" in p][0]
    s = _schedule(cyc)
    assert len(set(s[:32])) == 16
    d = Path(cyc["dir"]) / "c0"
    d.mkdir(parents=True)
    (Path(cyc["dir"]) / "c0.range").write_text("0 4\n")
    lines = []
    for m in range(4):
        x, y = s[m]
        seat0 = "a" if m % 2 == 0 else "b"
        lines.append(f"match lc-{m}: {seat0} in seat 0 ({x} vs {y}); games won a 0, b 2")
    d.joinpath("summary.txt").write_text("\n".join(lines) + "\nunintended fallbacks: 0 {}\nRESULT PASS\n")
    rows = league.cycle_summary(lg, "gen6", runs)
    bd = rows[0]["by_deck"]
    assert sum(r["matches"] for r in bd.values()) == 4 and all(r["score"] == 1.0 for r in bd.values())
    x, y = s[0]
    assert f"{y} vs {x}" in bd and f"{x} vs {y}" in bd  # match 0: A in seat 0 (x), B y; match 1: B in seat 0 (x)


def test_run_by_deck_reads_side_b_by_its_deck(tmp_path):
    d = tmp_path / "run" / "c0"
    d.mkdir(parents=True)
    d.joinpath("summary.txt").write_text(
        "match lp-0: x1 in seat 0 (Yawgmoth.dck vs AzoriousControl.dck); games won x1 0, x1-new 2\n"
        "match lp-1: x1-new in seat 0 (Yawgmoth.dck vs AzoriousControl.dck); games won x1 1, x1-new 1\n"
        "match lp-2: x1 in seat 0; games won x1 2, x1-new 0\n")  # an old line without decks: not counted
    r = league.run_by_deck(tmp_path / "run")
    assert r["AzoriousControl.dck vs Yawgmoth.dck"] == {"matches": 1, "games": 2, "won_b": 2, "points_b": 1.0,
                                                         "score": 1.0}
    assert r["Yawgmoth.dck vs AzoriousControl.dck"]["score"] == 0.5


def test_holdout_parts_and_alarms_read_both_holdouts(lg, tmp_path):
    sample = Path(__file__).parent / "data" / "sample-shard.arrow"
    izz, md = tmp_path / "hold-izz", tmp_path / "hold-md" / "u0-mix" / "shards-x1-A"
    izz.mkdir()
    md.mkdir(parents=True)
    a, b = izz / "a.arrow", md / "b.arrow"
    shutil.copy(sample, a)
    shutil.copy(sample, b)
    (lg.root / "holdout.txt").write_text(f"{a}\n")
    assert [(k, len(v)) for k, v in league.holdout_parts(lg)] == [("holdout", 1)]
    league.holdout_add(lg, [str(tmp_path / "hold-md")], "1-2", "test", label="multideck")
    assert [(k, v) for k, v in league.holdout_parts(lg)] == [("holdout", [str(a)]), ("multideck", [str(b)])]
    calls = []

    def fake(ck, tables):
        calls.append(Path(ck).parent.name)
        n = sum(t.num_rows for t in tables)
        p = np.tile([0.6, 0.3, 0.1], (n, 1)) if "gen3" in str(ck) else np.tile([0.98, 0.01, 0.01], (n, 1))
        return p, np.ones((n, 3), bool), np.ones(n, int)

    def target(tables, spec):
        n = sum(t.num_rows for t in tables)
        return np.tile([0.1, 0.2, 0.7], (n, 1)), np.ones(n, bool)

    lg.config["alarms"]["min_rows"] = 1
    out = league.alarms(lg, "gen4", policy_fn=fake, target_fn=target, kind_fn=lambda lg_, g: "completed-q")
    assert calls == ["gen4", "gen3", "gen4", "gen3"]  # each part on its own
    assert set(out["policy_by_holdout"]) == {"holdout", "multideck"}
    assert sum(t.startswith("holdout holdout:") for t in out["triggered"]) == 3  # fit, fit vs gen3, KL
    assert sum(t.startswith("holdout multideck:") for t in out["triggered"]) == 3


def test_value_trend_reports_each_holdout_part(lg, tmp_path):
    sample = Path(__file__).parent / "data" / "sample-shard.arrow"
    a = tmp_path / "h1" / "a.arrow"
    b = tmp_path / "h2" / "b.arrow"
    a.parent.mkdir()
    b.parent.mkdir()
    shutil.copy(sample, a)
    shutil.copy(sample, b)
    (lg.root / "holdout.txt").write_text(f"{a}\n")
    league.holdout_add(lg, [str(b.parent)], "1-2", "test", label="multideck")
    seen = []

    def fake(ck, tables):
        seen.append(len(tables))
        return {"rows": 10 * len(tables), "auc": 0.7, "ece": 0.05, "bce": 0.6}

    v = league.value_trend(lg, "gen4", value_fn=fake)
    assert seen == [2, 1, 1] and v["by_holdout"]["multideck"]["rows"] == 10
    assert "## By holdout part" in (lg.root / "value-trend.md").read_text(encoding="utf-8")


def test_behaviour_rows_carry_the_last_win_condition_metric():
    # ⑩ (2026-12-08): the leading number of a deck with a win-condition list; n/a (no list) is left out
    head = ("| matchup | mode | games | ⑨ library search found nothing | ⑩ last win condition pitched |\n"
            "| --- | --- | ---: | ---: | ---: |\n")
    md = head + ("| Azorius Control (Kaheera) vs Izzet | search | 30 | - | 25.0% (1/4); after: won 0, lost decked 1, "
                 "lost otherwise 0, draw 0 |\n"
                 "| Izzet vs Izzet | search | 30 | 10.0% (1/10) | n/a (no win-condition list) |\n")
    rows = league.behaviour_rows(md)
    assert rows["Azorius Control (Kaheera) vs Izzet|search"]["⑩ last win condition pitched"] == 25.0
    assert "⑩ last win condition pitched" not in rows["Izzet vs Izzet|search"]


def test_behaviour_rows_carry_the_deck_metrics():
    # ⑪–⑬ (2026-12-08): the leading number where the deck applies, n/a left out elsewhere
    md = ("| matchup | mode | games | ⑪ combo assembled, not finished | ⑫ Blood Moon self-harm | ⑬ life paid when low |\n"
          "| --- | --- | ---: | ---: | ---: | ---: |\n"
          "| Yawgmoth vs Yawgmoth | network | 67 | 100.0% (31/31) (with Bombardment 13); started 10 turns (2.2 "
          "returns/turn, 0 with >= 5), stopped 10; most returns in a turn 4; tutor chances 69, piece fetched 6 "
          "| n/a (not Rakdos) | n/a (not Rakdos) |\n"
          "| Rakdos Midrange vs Izzet | search | 250 | n/a (not Yawgmoth) | 30.8% (4/13); after: won 1, lost 3, draw 0 "
          "| 91 payments (141 life) at life <= 8 in 70 of 250 games; those lost by damage 47.1% (33/70) |\n")
    rows = league.behaviour_rows(md)
    y, r = rows["Yawgmoth vs Yawgmoth|network"], rows["Rakdos Midrange vs Izzet|search"]
    assert y["⑪ combo assembled, not finished"] == 100.0 and "⑫ Blood Moon self-harm" not in y
    assert r["⑫ Blood Moon self-harm"] == 30.8 and r["⑬ life paid when low"] == 91
    assert "⑪ combo assembled, not finished" not in r


def test_kl_reference_is_the_current_champion_not_the_parent(lg, tmp_path, table):
    """C1 (12-03): gen4 was registered with parent gen3; once gen5 is champion the KL and excess reference is gen5."""
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "g5")
    lg.state["generations"]["gen3"]["status"] = "retired"
    lg.state["champion"] = "gen5"
    calls, fns = _holdout_fakes(lg, {"gen4": "completed-q", "gen5": "completed-q", "gen3": "completed-q"})
    out = league.alarms(lg, "gen4", **fns)
    assert calls == ["gen4", "gen5"] and out["reference"] == "gen5" and out["kl_reference"] == "gen5"
    assert out["parent"] == "gen3"


def test_small_but_large_relative_behaviour_rises_alarm_too():
    """2026-12-17 user decision: ①②③ also alarm for a rise of at least behaviour_worse_small points that is at least
    behaviour_worse_ratio_small times the champion's rate (same interval and sample conditions); a champion rate of 0
    needs the points only."""
    a = CFG["alarms"]
    assert a["behaviour_worse_small"] == 3.0 and a["behaviour_worse_ratio_small"] == 1.5
    old = {"③ land not played": 6.0, "① kill not closed": 10.0, "② free damage missed": 2.0}
    # land 6.0 -> 10.9 (+4.9 points, x1.8): the old 10-point rule is silent, the new one speaks
    new = {**old, "③ land not played": 10.9}
    al = league.check_alarms(CFG, None, _bench(0.7, n=1300, **new), _bench(0.7, n=1300, **old))
    assert len(al) == 1 and "③ land not played" in al[0] and "1.5x or more" in al[0], al
    # +3 points but only x1.3 of a 10% rate: no alarm; +2.9 points at x1.9: no alarm (below 3 points)
    assert league.check_alarms(CFG, None, _bench(0.7, n=1300, **{**old, "① kill not closed": 13.0}), _bench(0.7, n=1300, **old)) == []
    assert league.check_alarms(CFG, None, _bench(0.7, n=1300, **{**old, "② free damage missed": 4.9}), _bench(0.7, n=1300, **old)) == []
    # a champion rate of 0: three points are enough
    zero = {**old, "③ land not played": 0.0}
    assert len(league.check_alarms(CFG, None, _bench(0.7, n=1300, **{**zero, "③ land not played": 3.0}), _bench(0.7, n=1300, **zero))) == 1
    # an interval that reaches 0 (few games) is no alarm, and neither is a sample under the floor
    assert league.check_alarms(CFG, None, _bench(0.7, n=150, **new), _bench(0.7, n=150, **old)) == []
    # the pass share (④) and the mana-waste rules are unchanged: +4 points on ④ does not alarm
    assert league.check_alarms(CFG, None, _bench(0.7, n=1300, **{**old, "④ pass share": 54.0}), _bench(0.7, n=1300, **{**old, "④ pass share": 50.0})) == []


def test_handicap_schedule_share_is_capped_by_the_setting(tmp_path):
    """2026-12-17: forced-mulligan handicaps may be at most selfplay.handicap_share_max of a schedule's matches (default 0)."""
    plain = [("A.dck", "B.dck")] * 8
    mixed = plain[:6] + [("A.dck", "B.dck", 0, 4), ("B.dck", "A.dck", 3, 0)]           # 2 of 8 = 25%
    assert league.handicap_share(plain) == 0 and league.handicap_share(mixed) == 0.25
    assert league.handicap_share([("A.dck", "B.dck", 0, 0)]) == 0                       # an all-zero pair is none
    assert league.DEFAULT_CONFIG["selfplay"]["handicap_share_max"] == 0.0
    league.write_schedule(tmp_path / "p.txt", plain)
    with pytest.raises(SystemExit, match="25.0%.*0.0%"):
        league.write_schedule(tmp_path / "m.txt", mixed)                                  # the default cap is 0
    with pytest.raises(SystemExit, match="25.0%.*15.0%"):
        league.write_schedule(tmp_path / "m.txt", mixed, handicap_share_max=0.15)
    f = league.write_schedule(tmp_path / "m.txt", mixed, handicap_share_max=0.25)
    assert (tmp_path / "m.txt").read_text().splitlines()[6:] == ["6 A.dck B.dck 0 4", "7 B.dck A.dck 3 0"]
    assert f == str(tmp_path / "m.txt")
