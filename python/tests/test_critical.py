import math

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc

from magicdosa import critical as C


def game(z, rows):
    """rows: (decision id, turn, root value[, kl[, gap, se]])"""
    ds = []
    for r in rows:
        d, t, v = r[:3]
        kl = r[3] if len(r) > 3 else 0.0
        gap, se = (r[4], r[5]) if len(r) > 5 else (math.inf, 0.0)
        ds.append(C.Decision(d=d, turn=t, v=v, kl=kl, gap=gap, se=se))
    return C.Game(name="g", seat=0, z=z, decisions=ds)


def test_closing_takes_the_last_high_value_decisions_of_a_lost_game_only():
    rows = [(i, i // 3, .5 + .05 * i) for i in range(8)] + [(8, 3, .2)]
    lost = C.select(game(0.0, rows), C.Params(closing_k=2))["closing"]
    assert lost == {6, 7}                      # v .8 and .85, the last two at >= .7
    assert C.select(game(1.0, rows))["closing"] == set()
    assert C.select(game(0.5, rows), C.Params(closing_k=2))["closing"] == {6, 7}   # a draw is not a win


def test_drop_counts_only_within_the_same_turn():
    g = game(1.0, [(1, 1, .6), (2, 1, .4), (3, 2, .1), (4, 2, .12)])
    assert C.select(g)["drop"] == {1}           # 2 -> 3 crosses a turn


def test_surprise_and_close_thresholds():
    g = game(1.0, [(1, 1, .5, .9, .01, .05), (2, 1, .5, .1, .2, .05), (3, 1, .5, .1, .001, .001)])
    s = C.select(g)
    assert s["surprise"] == {1}
    assert s["close"] == {1}                    # 2 is settled (4 SE), 3 is within noise but the noise is tiny


def test_error_keeps_the_last_confident_mistakes():
    g = game(0.0, [(i, i, .95) for i in range(8)])
    assert C.select(g, C.Params(error_k=3))["error"] == {5, 6, 7}


def test_delay_picks_one_decision_per_own_turn_after_the_value_is_won():
    rows = [(1, 1, .5), (2, 3, .92), (3, 3, .95), (4, 5, .97), (5, 7, .99), (6, 9, .99)]
    assert C.select(game(1.0, rows), C.Params(delay_k=3))["delay"] == {2, 4, 5}
    quick = [(1, 1, .5), (2, 3, .92), (3, 5, 1.0)]
    assert C.select(game(1.0, quick))["delay"] == set()     # won within 4 game turns


def test_kl_and_gap_helpers():
    assert C.kl_surprise([0.5, 0.5], [0.0, 0.0]) == 0.0
    assert abs(C.kl_surprise([1.0, 0.0], [0.0, math.log(9)]) - math.log(10)) < 1e-9
    assert C.kl_surprise([1.0], [0.0]) == 0.0
    gap, se = C.top_two_gap([.6, .5, .9], [4, 4, 0], [4, 4, 0], [.04, .0, .0])
    assert abs(gap - .1) < 1e-9 and abs(se - .1) < 1e-9     # the unvisited .9 is ignored
    assert C.top_two_gap([.6], [3], [3], [.1]) == (math.inf, 0.0)


def test_load_reads_one_seats_searched_decisions(tmp_path):
    lst = lambda kind: pa.list_(pa.field("item", kind, nullable=False))
    rows = {
        "decision_id": [0, 5, 6, 7], "row_kind": [1, 0, 0, 0], "search_ran": [False, True, True, False],
        "search_root_value": [float("nan"), .4, .7, float("nan")], "game_turn": [0, 2, 2, 3],
        "acting_seat": [1, 1, 1, 1], "chosen": [0, 0, 1, 0],
        "visit_ratio": [[], [.5, .5], [1.0, 0.0], []], "cand_prior": [[], [0.0, 0.0], [0.0, 0.0], []],
        "cand_q": [[], [.4, .4], [.7, .3], []], "cand_visits": [[], [6, 6], [12, 0], []],
        "cand_deals_n": [[], [6, 6], [12, 0], []], "cand_deals_var": [[], [.01, .01], [.01, 0], []],
        "result": [0.0] * 4, "is_draw": [True] * 4,
    }
    types = {"visit_ratio": lst(pa.float32()), "cand_prior": lst(pa.float32()), "cand_q": lst(pa.float32()),
             "cand_visits": lst(pa.int32()), "cand_deals_n": lst(pa.int32()), "cand_deals_var": lst(pa.float32())}
    table = pa.table({k: pa.array(v, type=types.get(k)) for k, v in rows.items()})
    table = table.replace_schema_metadata({b"agent_seat": b"1"})
    path = tmp_path / "x-3-g2.arrow"
    with ipc.new_file(str(path), table.schema) as w:
        w.write_table(table)
    g = C.load(path)
    assert (g.name, g.seat, g.z) == ("x-3-g2", 1, 0.5)
    assert [d.d for d in g.decisions] == [5, 6]
    assert np.isclose(g.decisions[1].kl, math.log(2))
    assert g.decisions[1].gap == math.inf                    # only one visited candidate
