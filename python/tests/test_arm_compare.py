import numpy as np

from magicdosa import arm_compare as ac


def _agg(ce, bce, m=60, k=3, seed=0):
    """[matches, matchups, FIELDS] sums: every match has one row per matchup (policy and value)."""
    rng = np.random.default_rng(seed)
    out = np.zeros((m, k, ac.FIELDS))
    out[:, :, 0] = ce + rng.normal(0, 0.05, (m, k))
    out[:, :, 1] = 1
    out[:, :, 2] = bce + rng.normal(0, 0.05, (m, k))
    out[:, :, 3] = 1
    return out


DECKS = {"a": [0, 1], "b": [2]}


def test_scores_weight_matchups_equally_and_ignore_empty_ones():
    t = np.zeros((1, 3, ac.FIELDS))
    t[0, 0] = [10, 10, 5, 10]       # 1.0 + 0.5
    t[0, 1] = [200, 100, 100, 100]  # 2.0 + 1.0, ten times the rows: still one third of the score
    assert abs(ac.scores(t)[0] - (1.5 + 3.0) / 2) < 1e-12   # matchup 2 has no rows: left out
    assert ac.scores(t, [[0], [1]]).tolist() == [[1.5, 3.0]]


def test_a_clearly_better_arm_replaces_the_reference_and_the_lower_of_two_wins():
    agg = {"A": _agg(1.0, 0.5), "B": _agg(0.8, 0.5, seed=1), "C": _agg(0.7, 0.5, seed=2), "A5": _agg(0.1, 0.1, seed=3)}
    r = ac.decide(agg, "A", ["B", "C"], DECKS)
    assert r["choice"] == "C" and r["arms"]["B"]["beats_reference"] and r["arms"]["C"]["beats_reference"]
    assert not r["arms"]["A5"]["beats_reference"] and not r["arms"]["A5"]["chosen_set"]   # reported, never chosen
    assert not r["ask_user"] and r["arms"]["C"]["diff_interval"][1] < 0


def test_noise_is_not_enough_and_a_worse_deck_asks_the_user():
    agg = {"A": _agg(1.0, 0.5), "B": _agg(1.0, 0.5, seed=1)}
    assert ac.decide(agg, "A", ["B"], DECKS)["choice"] == "A"
    better = _agg(0.8, 0.5, seed=2)
    better[:, 2, 0] = 1.1        # deck b (matchup 2) clearly worse, the overall mean still lower
    r = ac.decide({"A": _agg(1.0, 0.5), "B": better}, "A", ["B"], DECKS)
    assert r["choice"] == "B" and r["ask_user"] and r["arms"]["B"]["worse_decks"] == ["b"]


def test_aggregate_sums_policy_and_value_rows_per_match_and_matchup():
    ce = np.array([1.0, 2.0, np.nan, 4.0])
    bce = np.array([0.5, np.nan, 0.25, 0.75])
    out = ac.aggregate(ce, bce, np.array([0, 0, 1, 1]), np.array([0, 0, 1, 1]), 2, 2)
    assert out[0, 0].tolist() == [3.0, 2.0, 0.5, 1.0]
    assert out[1, 1].tolist() == [4.0, 1.0, 1.0, 2.0] and out[0, 1].sum() == 0


def test_split_overlap_counts_shared_shards_and_match_keys(tmp_path):
    import json
    run = tmp_path / "run"
    for n in ("m1-g1", "m1-g2", "m2-g1", "m3-g1"):
        (run / "x").mkdir(parents=True, exist_ok=True)
        (run / "x" / f"{n}.arrow").write_text("")
    p = lambda n: str(run / "x" / f"{n}.arrow")
    new = tmp_path / "new.json"
    new.write_text(json.dumps({"train": [], "val": [], "test": [p("m1-g1"), p("m3-g1")]}))
    old = tmp_path / "old.json"
    old.write_text(json.dumps({"train": [p("m1-g2")], "val": [p("m2-g1")], "test": [p("m3-g1")]}))
    r = ac.split_overlap(str(new), [str(old)], [str(run)])[str(old)]
    assert r["shared_shards"] == 0 and r["shared_match_keys"] == 1 and r["test_shards"] == 2   # m1: the other game
    old.write_text(json.dumps({"train": [p("m2-g1")], "val": [], "test": []}))
    assert ac.split_overlap(str(new), [str(old)], [str(run)])[str(old)]["shared_match_keys"] == 0
