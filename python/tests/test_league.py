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
    cells = [x["cell"] for x in p[1:]]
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


def _alarms(lg, triggered=(), name="gen4"):
    (lg.gen_dir(name) / "alarms.json").write_text(json.dumps({"triggered": list(triggered)}), encoding="utf-8")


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
    _alarms(lg, ["policy entropy, decision type 1: 0.1 vs reference 0.9 (change over 50%, 80 rows)"])
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "held" and lg.state["champion"] == "gen3"
    (lg.root / "alarm-waivers.json").write_text(json.dumps([{"alarm": "policy-entropy-change:1", "from": "gen4",
                                                              "to": "gen4", "reason": "entropy drop is the pass bias fix"}]))
    d = league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert d["outcome"] == "promoted" and d["alarms_waived"][0]["reason"] == "entropy drop is the pass bias fix"


def test_alarm_names():
    assert league.alarm_name("policy entropy, decision type 6: 1.091 > 0.95 x uniform 1.127 (flattened, 1268 rows)") \
        == "policy-flat:6"
    assert league.alarm_name("policy entropy, decision type 1: 0.1 < 0.5 x target 0.3 (sharper than its training "
                             "targets, 9 rows)") == "policy-sharp:1"
    assert league.alarm_name("policy entropy, decision type 2: 0.9 > 1.5 x target 0.3 (flatter than its training "
                             "targets, 9 rows)") == "policy-flat-vs-target:2"
    assert league.alarm_name("policy KL vs the champion: mean over 6 decision types 0.9 > 0.5") == "policy-kl"
    assert league.alarm_name("run health, benchmark forge-ai/search recheck: 1 problem") == "health:forge-ai/search"
    assert league.alarm_name("benchmark random/search: match score 60.0% vs champion 75.0% (down)") \
        == "bench-score:random/search"
    assert league.alarm_name("behaviour random/search ⑦ colour screw: 10.5 vs champion 9 (worse by 10%+)") \
        == "behaviour:random/search:⑦ colour screw"
    assert league.alarm_name("something new") == "other:something new"


def test_alarm_waivers_per_named_alarm_and_generation_range(lg, tmp_path):
    """P18 (user decision 12-03): waivers come only from the user's file, per named alarm (fnmatch patterns), with a
    reason and a generation range; the rest still hold; no waive-all."""
    two = ["policy entropy, decision type 1: 0.1 < 0.5 x target 0.3 (sharper than its training targets, 80 rows)",
           "policy KL vs the champion: mean over 6 decision types 0.9 > 0.5"]
    _alarms(lg, two)
    win = [(0, 2), (0, 2), (2, 1)] * 100
    f = lg.root / "alarm-waivers.json"
    f.write_text(json.dumps([{"alarm": "policy-sharp:*", "reason": "sharp prior expected", "from": "gen4", "to": "gen4"},
                             {"alarm": "policy-kl", "reason": "later range", "from": "gen5"}]))
    d = league.promote(lg, "gen4", win)
    assert d["outcome"] == "held" and "[policy-kl]" in d["reason"] and "policy-sharp" not in d["reason"]
    assert [w["alarm"] for w in d["alarms_waived"]] == ["policy-sharp:1"]
    f.write_text(json.dumps([{"alarm": "policy-sharp:*", "reason": "sharp prior expected", "from": "gen4", "to": "gen4"},
                             {"alarm": "policy-kl", "reason": "imitation champion", "from": "gen3"}]))
    d = league.promote(lg, "gen4", win)
    assert d["outcome"] == "promoted" and sorted(w["alarm"] for w in d["alarms_waived"]) == ["policy-kl", "policy-sharp:1"]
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
    assert json.loads((lg.gen_dir("gen8") / "meta.json").read_text())["alarm_reference"] == "gen3"  # C1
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


def test_entropy_alarms_flat_and_change_either_way():
    assert league.check_alarms(CFG, {"1": _policy(entropy=0.5, ref=0.6)}, None, None) == []
    al = league.check_alarms(CFG, {"1": _policy(entropy=0.86, uniform=0.9, ref=0.8)}, None, None)
    assert len(al) == 1 and "flattened" in al[0]  # 0.86 > 0.95 x 0.9
    assert "change over 50%" in league.check_alarms(CFG, {"1": _policy(entropy=0.2, ref=0.6)}, None, None)[0]
    assert "change over 50%" in league.check_alarms(CFG, {"1": _policy(entropy=0.8, ref=0.5)}, None, None)[0]
    assert league.check_alarms(CFG, {"1": _policy(rows=10, entropy=0.89, ref=0.1)}, None, None) == []  # few rows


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


def test_buffer_holds_four_batches_through_a_rejection_streak(lg, tmp_path):
    """Item 4 with P10 (audit-python-1203): while the champion keeps playing (its candidates rejected, training
    carried on), the buffer still holds the last 4 batches and the steps per generation stay constant."""
    from magicdosa import finetune
    _alarms(lg)
    lose = [(2, 0), (2, 0), (1, 2)] * 100
    league.add_selfplay(lg, "gen3", ["sp1"])
    league.promote(lg, "gen4", lose)
    for k in range(5, 13):                       # 8 more generations, all rejected, all played by the champion gen3
        league.add_selfplay(lg, "gen3", [f"sp{k - 3}"])
        pt, onnx = _files(tmp_path, f"gen{k}")
        league.register(lg, f"gen{k}", pt, onnx, "b", train_start_gen=league.train_start(lg))
        _alarms(lg, name=f"gen{k}")
        league.promote(lg, f"gen{k}", lose)
    assert lg.state["champion"] == "gen3" and len(lg.state["selfplay"]) == 9
    assert league.buffer_runs(lg) == ["sp6", "sp7", "sp8", "sp9"] and league.buffer_batches(lg) == 4
    assert finetune.league_defaults(lg.root / "league.json", league.buffer_batches(lg))["epochs"] == 0.5



def test_buffer_batches_count_self_play_batches_in_the_window(lg):
    assert league.buffer_batches(lg) == 0
    league.add_selfplay(lg, "gen3", ["b1"])
    assert league.buffer_batches(lg) == 1
    league.add_selfplay(lg, "gen3", ["b2"])  # the champion plays again (its candidate was rejected): a second batch
    league.add_selfplay(lg, "gen4", ["b3a", "b3b"])
    assert league.buffer_batches(lg) == 3



def test_rejected_generations_count_in_the_buffer(lg):
    """C3 (12-03): a generation whose candidate was rejected keeps its batch in the buffer and in the count, so the
    epochs keep falling as the buffer fills: a lineage's first samples are trained on up to about 4 times."""
    import json as _json
    from magicdosa import finetune
    f = lg.root / "league.json"
    epochs = []
    for k in range(5):
        league.add_selfplay(lg, "gen3", [f"b{k}"])   # the champion gen3 keeps playing: each candidate was rejected
        epochs.append(finetune.league_defaults(f, league.buffer_batches(lg))["epochs"])
    assert league.buffer_batches(lg) == 4 and epochs == [2.0, 1.0, 2 / 3, 0.5, 0.5]   # the window holds 4
    assert sum(epochs[:4]) == pytest.approx(4.17, abs=0.01)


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


def test_alarms_with_policy_fn_on_holdout(lg, tmp_path, table):
    (lg.root / "holdout.txt").write_text(str(Path(__file__).parent / "data" / "sample-shard.arrow") + "\n")
    calls = []

    def fake(ck, tables):
        calls.append(Path(ck).parent.name)
        n = sum(t.num_rows for t in tables)
        mask = np.ones((n, 3), bool)
        p = np.tile([0.6, 0.3, 0.1], (n, 1)) if "gen3" in str(ck) else np.tile([0.98, 0.01, 0.01], (n, 1))
        return p, mask, np.ones(n, int)

    lg.config["alarms"]["min_rows"] = 1  # the sample shard has few rows
    lg.config["alarms"]["policy_reference"] = "champion"  # the pre-12-03 rule
    out = league.alarms(lg, "gen4", policy_fn=fake)
    # the entropy change triggers; the KL one is report-only against the imitation champion gen3 (N6)
    assert calls == ["gen4", "gen3"] and len(out["triggered"]) == 1 and len(out["report_only"]) == 1


def test_policy_alarms_against_the_training_targets(lg, table, tmp_path):
    """D5 (12-03): the entropy alarms compare the new policy with the completed-Q targets of the same holdout rows,
    not with a sharp champion; C1: the KL alarm is KL(current champion || new); KL(target || new) is reported."""
    (lg.root / "holdout.txt").write_text(str(SAMPLE_SHARD) + "\n")
    lg.config["alarms"]["min_rows"] = 1
    assert lg.config["alarms"]["policy_reference"] == "target"  # the default
    sharp, soft = [0.98, 0.01, 0.01], [0.6, 0.3, 0.1]

    def policy(new):  # the champion gen3 is sharp, like the imitation gen0
        def fn(ck, tables):
            n = sum(t.num_rows for t in tables)
            p = np.tile(sharp if "gen3" in str(ck) else new, (n, 1))
            return p, np.ones((n, 3), bool), np.ones(n, int), np.ones(n, bool)
        return fn

    def target(lg_, tables):
        n = sum(t.num_rows for t in tables)
        has = np.ones(n, bool)
        has[0] = False  # a row without a target is left out
        return np.tile(soft, (n, 1)), has

    # new = its targets: nothing triggers, though it moved from the sharp champion (the old rule's false alarm)
    out = league.alarms(lg, "gen4", policy_fn=policy(soft), target_fn=target)
    assert out["triggered"] == [] and out["reference"] == "completed-q targets" and out["kl_reference"] == "gen3"
    r = out["policy"]["1"]
    assert r["rows"] == table.num_rows - 1 and r["kl_target_new"] < 1e-6 and "kl_ref_new" not in r
    assert r["entropy_champion"] < 0.5 * r["entropy"] and 0.4 < r["kl_champion_new"] < 0.5
    # a policy as sharp as the champion, far from its targets: the sharp-side alarm, no KL alarm (it is the champion's)
    out = league.alarms(lg, "gen4", policy_fn=policy(sharp), target_fn=target)
    assert any("sharper than its training targets" in a for a in out["triggered"])
    assert not any("policy KL" in a for a in out["triggered"])
    # a policy far from the champion: the KL alarm, report-only while the champion (bootstrap gen3) imitates (N6)
    out = league.alarms(lg, "gen4", policy_fn=policy([0.01, 0.01, 0.98]), target_fn=target)
    assert not any("policy KL" in a for a in out["triggered"])
    assert out["report_only"][0].startswith("KL vs imitation champion: report only (policy KL vs the champion")
    assert "KL vs imitation champion: report only (N6, 12-04)" in out["notes"]
    _alarms(lg)
    lg.gen("gen4")["selfplay_trained"] = True   # as register records for a generation trained on self-play
    league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert lg.state["champion"] == "gen4" and not league.imitation_champion(lg)
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "b")

    def far_from_gen4(ck, tables):
        n = sum(t.num_rows for t in tables)
        p = [0.01, 0.01, 0.98] if "gen5" in str(ck) else sharp
        return np.tile(p, (n, 1)), np.ones((n, 3), bool), np.ones(n, int), np.ones(n, bool)

    out = league.alarms(lg, "gen5", policy_fn=far_from_gen4, target_fn=target)
    assert any("policy KL vs the champion" in a for a in out["triggered"]) and out["report_only"] == []  # gates (C1)
    # a policy flatter than uniform-ish targets is still caught by the flatten alarm
    out = league.alarms(lg, "gen4", policy_fn=policy([0.34, 0.33, 0.33]), target_fn=target)
    assert any("flattened" in a for a in out["triggered"])


def test_kl_alarm_is_against_the_current_champion_not_the_training_start(lg, tmp_path, table):
    """C1 (12-03): a generation carried on from a rejected candidate is compared with the current champion."""
    (lg.root / "holdout.txt").write_text(str(SAMPLE_SHARD) + "\n")
    lg.config["alarms"]["min_rows"] = 1
    _alarms(lg)
    league.promote(lg, "gen4", [(2, 0), (2, 0), (1, 2)] * 100)   # gen4 rejected
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "b", train_start_gen="gen4")
    calls = []

    def fn(ck, tables):
        calls.append(Path(ck).parent.name)
        n = sum(t.num_rows for t in tables)
        p = {"gen3": [0.98, 0.01, 0.01], "gen4": [0.01, 0.01, 0.98]}.get(Path(ck).parent.name, [0.97, 0.02, 0.01])
        return np.tile(p, (n, 1)), np.ones((n, 3), bool), np.ones(n, int), np.ones(n, bool)

    def target(lg_, tables):
        n = sum(t.num_rows for t in tables)
        return np.tile([0.9, 0.05, 0.05], (n, 1)), np.ones(n, bool)

    out = league.alarms(lg, "gen5", policy_fn=fn, target_fn=target)
    assert calls == ["gen5", "gen3"] and out["kl_reference"] == "gen3" and out["train_start"] == "gen4"
    assert out["policy"]["1"]["kl_champion_new"] < 0.05   # near gen3, far from gen4
    assert not any("policy KL" in a for a in out["triggered"])


def test_target_entropy_alarms_one_per_side():
    """Item 3 and C5 (12-03): with the target reference, sharper than 0.5 x or flatter than 1.5 x the target
    entropy, one alarm per side; the symmetric change alarm is the champion reference's only (no double firing)."""
    def row(h, ht):
        return {"rows": 100, "entropy": h, "uniform": 1.0, "entropy_ref": ht, "entropy_target": ht, "kl_target_new": 0.1}
    cfg = CFG
    assert league.check_alarms(cfg, {"1": row(0.52, 0.35)}, None, None) == []          # 1.49x
    al = league.check_alarms(cfg, {"1": row(0.54, 0.35)}, None, None)                  # 1.54x: flat side only
    assert len(al) == 1 and "flatter than its training targets" in al[0] and "1.5 x target 0.350" in al[0]
    assert league.check_alarms(cfg, {"1": row(0.18, 0.35)}, None, None) == []          # 0.51x
    al = league.check_alarms(cfg, {"1": row(0.17, 0.35)}, None, None)                  # 0.49x: sharp side only
    assert len(al) == 1 and "sharper than its training targets" in al[0] and "0.5 x target" in al[0]
    al = league.check_alarms(cfg, {"1": row(0.90, 0.35)}, None, None)                  # far flatter: still one
    assert len(al) == 1 and "change over" not in al[0]
    champion_ref = {"1": {k: v for k, v in row(0.54, 0.35).items() if k not in ("entropy_target", "kl_target_new")}}
    assert "change over 50%" in league.check_alarms(cfg, champion_ref, None, None)[0]  # the old rule, champion ref
    assert league.check_alarms(cfg, {"1": dict(row(0.9, 0.35), rows=10)}, None, None) == []  # few rows


def test_policy_targets_follow_finetune_rows(lg, table):
    """The target rows are finetune's completed-Q rows (the sample shard is a random-policy run: none of its rows
    has a completed search, so this checks the row selection and shapes, not the target values)."""
    p, has = league.policy_targets(lg, [table])
    assert len(p) == len(has) == table.num_rows and has.dtype == bool
    from magicdosa import finetune
    pm = finetune.policy_mask(table, np.arange(table.num_rows), finetune.completed_q_target())
    assert (has == pm).all()
    assert np.allclose(p[has].sum(-1), 1, atol=1e-4)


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
    f.write_text(json.dumps({"triggered": ["policy KL vs reference: mean over 3 decision types 0.9 > 0.5"],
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
    (lg.gen_dir("gen5") / "alarms.json").write_text(json.dumps({"triggered": []}), encoding="utf-8")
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
        own = by[key] / "c0" / "shards-gen3"
        own.mkdir(parents=True, exist_ok=True)
        shutil.copy(SAMPLE_SHARD, own / "x.arrow")
    crashed = by["search-vs-random"] / "c2.crashed.1" / "shards-gen3"
    crashed.mkdir(parents=True)
    shutil.copy(SAMPLE_SHARD, crashed / "x.arrow")
    plan_ = league.gen0_runs(lg, "gen3", runs)
    assert len(league.entropy_shards(lg, "gen3", plan_)) == 2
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
    assert all(not league.budget_random_props(p["props"]) for p in league.plan(lg, "gen4", tmp_path / "runs"))
    monkeypatch.setattr(league, "COMMON", league.COMMON + [on[0]])
    with pytest.raises(SystemExit, match="promotion and benchmark run .*self-play only"):
        league.plan(lg, "gen4", tmp_path / "runs")
    with pytest.raises(SystemExit, match="gen0 acceptance run .*self-play only"):
        league.gen0_runs(lg, "gen4", tmp_path / "runs")


def test_imitation_champion_is_one_trained_without_self_play(lg, tmp_path):
    """N6: an imitation champion is one whose training data had no self-play shards (from league state, not the
    name): the bootstrap gen3 here; gen4 was registered with no self-play data either."""
    assert league.imitation_champion(lg) and not lg.gen("gen3")["selfplay_trained"]
    _alarms(lg)
    league.promote(lg, "gen4", [(0, 2), (0, 2), (2, 1)] * 100)
    assert lg.state["champion"] == "gen4" and league.imitation_champion(lg)   # gen4's data had no self-play runs
    league.add_selfplay(lg, "gen4", ["E:/sp/gen5"])
    pt, onnx = _files(tmp_path, "gen5")
    league.register(lg, "gen5", pt, onnx, "b", data="E:/imitation/x E:/sp/gen5")
    assert lg.gen("gen5")["selfplay_trained"]
    _alarms(lg, name="gen5")
    league.promote(lg, "gen5", [(0, 2), (0, 2), (2, 1)] * 100)
    assert not league.imitation_champion(lg)          # the first self-play-trained champion: KL gates again
    league.rollback(lg, "gen3", "test")
    assert league.imitation_champion(lg)               # rolled back to the imitation gen3: report-only again
