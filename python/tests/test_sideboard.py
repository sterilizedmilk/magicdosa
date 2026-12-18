"""Match module path (docs/sideboard-learning.md): the sideboarding table helpers, the land analysis and the matchup
model's training and ONNX export (round trip through ONNX Runtime, metadata agent-core checks)."""

import random
from collections import Counter

import numpy as np
import pytest

from magicdosa import sideboard_analysis, versions
from magicdosa.sideboard_data import CardTable, diff, mana_value


@pytest.fixture(scope="module")
def cards():
    return CardTable.load()


def test_mana_value_of_printed_costs():
    assert mana_value("{1}{W}{W}{U}") == 4
    assert mana_value("{X}{R}") == 1
    assert mana_value("{G/W}{G/W}") == 2
    assert mana_value("") == 0


def test_diff_lists_swaps_against_the_registered_main():
    reg = Counter({"a": 4, "b": 2})
    played = Counter({"a": 3, "b": 2, "c": 1})
    assert diff(reg, played) == (["c"], ["a"])


def test_lands_come_from_forges_card_rules(cards):
    names = {n: o for o, n in cards.name.items()}
    assert cards.is_land(names["Scalding Tarn"])
    assert not cards.is_land(names["Lightning Bolt"])
    with pytest.raises(KeyError):
        cards.is_land("not-an-oracle-id")


def _synthetic(cards, n_matches=300, seed=1):
    """Two decks of 15 x 4 from the card table; game 2 swaps take out lands at random; each land out costs the seat."""
    lands = [o for o in sorted(cards.land) if cards.land[o]]
    spells = [o for o in sorted(cards.land) if not cards.land[o]]
    mains = {"A": {o: 4 for o in lands[:5] + spells[:10]}, "B": {o: 4 for o in lands[5:10] + spells[10:20]}}
    side = spells[30:45]
    rnd = random.Random(seed)
    rows = []
    for m in range(n_matches):
        for g in (1, 2):
            per = {}
            for s, deck in ((0, "A"), (1, "B")):
                k = 0 if g == 1 else rnd.randint(0, 6)   # each seat draws its own k, as random sideboarding does
                pool = [o for o, c in mains[deck].items() for _ in range(c)]
                outs = rnd.sample(pool, k)
                ins = rnd.sample(side, k)
                per[s] = (deck, ins, outs, sum(cards.is_land(o) for o in outs), k)
            p0 = 1 / (1 + np.exp(-(-0.6 * per[0][3] + 0.6 * per[1][3])))
            r0 = 1.0 if rnd.random() < p0 else 0.0
            for s in (0, 1):
                deck, ins, outs, lo, k = per[s]
                rows.append(dict(match_id=f"m{m}", game_id=f"m{m}-g{g}", game_number=g, seat=s, deck=deck,
                                 opp_deck=per[1 - s][0], on_the_play=None, swaps=k, lands_out=lo, lands_in=0,
                                 lands_played=0, lands_registered=20, opp_swaps=per[1 - s][4], opp_lands_out=per[1 - s][3],
                                 cards_in=ins, cards_out=outs, opp_cards_in=[], opp_cards_out=[],
                                 result=r0 if s == 0 else 1 - r0, match_wins=0, match_losses=0,
                                 match_result=r0 if s == 0 else 1 - r0))
    return rows, mains


def test_the_analysis_finds_a_planted_land_effect(cards):
    rows, _ = _synthetic(cards, n_matches=1500)
    res = sideboard_analysis.analyse(rows)
    reg = res["regression_pooled"]
    assert reg["lands_out"]["coef"] < -0.3 and reg["lands_out"]["z"] < -3
    assert reg["opp_lands_out"]["coef"] > 0.3


def test_card_effects_find_the_planted_land_contrast(cards):
    rows, mains = _synthetic(cards, n_matches=1500)
    land = cards.land
    eff = sideboard_analysis.card_effects(rows, cards.name, land, mains, lands_total=True)
    lo = eff["effects"]["out|A|B|LANDS"]
    assert lo["effect"] < -0.3 and lo["hi"] < 0, lo
    anyd = sideboard_analysis.card_effects(rows, cards.name, land, mains, lands_total=True, matchup=False)
    assert anyd["effects"]["out|A|any|LANDS"]["hi"] < 0
    per_card = sideboard_analysis.card_effects(rows, cards.name, land, mains)
    md = sideboard_analysis.card_tables(per_card, eff)
    assert "### A v B" in md and "lands out (per land)" in md


torch = pytest.importorskip("torch")
onnx = pytest.importorskip("onnx")
ort = pytest.importorskip("onnxruntime")


def test_train_and_export_round_trip(cards, tmp_path):
    from magicdosa import sideboard_model as sm

    rows, mains = _synthetic(cards)
    net, out = sm.train([dict(r) for r in rows], mains, cards, epochs=60, seed=0)
    assert out["val_rows"] > 0 and np.isfinite(out["best_val_loss"])
    path = sm.export(net, cards, tmp_path / "sb.onnx", "test")
    model = onnx.load(str(path))
    meta = {p.key: p.value for p in model.metadata_props}
    assert meta["model_kind"] == sm.MODEL_KIND
    assert meta["sideboard_model_version"] == str(versions.SIDEBOARD_MODEL_VERSION)
    assert meta["vocab_version"] == str(versions.VOCAB_VERSION)
    assert meta["card_count"] == str(sm.card_count(cards))
    sess = ort.InferenceSession(str(path))
    assert [i.name for i in sess.get_inputs()] == list(sm.INPUTS)
    sm.wins_before(rows)
    feats = sm.features(rows[:5], cards, mains)
    g, m = sess.run(list(sm.OUTPUTS), feats)
    with torch.no_grad():
        tg, tm, _ = net(**{k: torch.from_numpy(v) for k, v in feats.items()})
    np.testing.assert_allclose(g, tg.numpy(), rtol=1e-4, atol=1e-5)
    np.testing.assert_allclose(m, tm.numpy(), rtol=1e-4, atol=1e-5)
    assert ((g > 0) & (g < 1)).all()


def test_the_model_learns_lands_out_as_a_loss(cards):
    from magicdosa import sideboard_model as sm

    rows, mains = _synthetic(cards, n_matches=1500)
    net, _ = sm.train([dict(r) for r in rows], mains, cards, epochs=300, seed=0, holdout=0)
    eff = sm.effect_tables(net, mains, cards, sm.sideboards_from(rows, mains))
    assert eff["A|B"]["lands_out"] < -0.2 and eff["B|A"]["lands_out"] < -0.2
    # planted: a land out costs 0.6 more than a nonland out (the contrasts are against the average main card)
    nonland = [v for o, v in eff["A|B"]["out"].items() if not cards.is_land(o)]
    assert -0.9 < eff["A|B"]["lands_out"] - float(np.mean(nonland)) < -0.35
    md = sm.effect_report([eff, eff], rows, cards)
    assert "Do not take out" in md and "lands out (per land)" in md
