"""The curse curriculum (magicdosa.curse): which matches are cursed, the per-opponent N and its step rule."""
from pathlib import Path

import pyarrow as pa
import pyarrow.ipc as ipc
import pytest

from magicdosa import curse

AZ, IZ, YA, RA = "AzoriousControl.dck", "IzzetProwess.dck", "Yawgmoth.dck", "RakdosMidrange.dck"


class Lg:
    """The parts of league.League the module uses."""

    def __init__(self, root=Path("."), **cfg):
        self.root = Path(root)
        self.config = {"selfplay": {"curse": {"on": True, **cfg}}}
        self.state = {"events": []}

    def event(self, kind, name, **detail):
        self.state["events"].append({"event": kind, "name": name, **detail})


def games(opp, n, results, key0=1000):
    return [{"opponent": opp, "match_key": key0 + i, "game": 1, "n": n, "result": r} for i, r in enumerate(results)]


def test_half_of_the_azorius_cross_matches_curse_the_opponent_seat_only():
    lg = Lg()
    piece = [(AZ, IZ)] * 10 + [(YA, AZ)] * 6 + [(AZ, AZ)] * 4 + [(IZ, RA)] * 4
    out = curse.assign(lg, piece, 7, 0)
    cursed = [e for e in out if len(e) == 4]
    assert sum(e[:2] == (AZ, IZ) for e in cursed) == 5 and sum(e[:2] == (YA, AZ) for e in cursed) == 3
    for d0, d1, n0, n1 in cursed:   # the opponent takes N = start (6); Azorius never
        assert (n0, n1) == ((0, 6) if d0 == AZ else (6, 0))
    assert all(len(e) == 2 for e in out[16:])   # mirrors and the other cross matches are never cursed
    assert curse.assign(lg, piece, 7, 0) == out   # seeded
    assert [e["event"] for e in lg.state["events"]] == ["curse-start", "curse-start"]


def test_off_or_n_zero_means_no_curse():
    piece = [(AZ, IZ)] * 4 + [(RA, AZ)] * 4
    assert all(len(e) == 2 for e in curse.assign(Lg(on=False), piece, 1, 0))
    lg = Lg()
    curse.state(lg)["levels"] = {IZ: 0, RA: 3}
    out = curse.assign(lg, piece, 1, 0)
    assert all(len(e) == 2 for e in out[:4])                     # N = 0: that matchup's curse is over
    assert [e for e in out[4:] if len(e) == 4] and all(e[2:] in ((3, 0),) for e in out[4:] if len(e) == 4)


def test_n_steps_down_at_60_percent_of_the_last_30_games():
    lg = Lg()
    curse.state(lg)["levels"] = {IZ: 6, RA: 6}
    curse.record(lg, games(IZ, 6, ["win"] * 18 + ["loss"] * 12), "g2")
    curse.record(lg, games(RA, 6, ["win"] * 17 + ["loss"] * 13, key0=5000), "g2")
    ch = curse.decide(lg, "g2")
    assert [(c["opponent"], c["from"], c["to"], c["wins"]) for c in ch] == [(IZ, 6, 5, 18)]
    assert curse.state(lg)["levels"] == {IZ: 5, RA: 6}      # 17 of 30 stays
    ev = [e for e in lg.state["events"] if e["event"] == "curse-step"]
    assert len(ev) == 1 and ev[0]["opponent"] == IZ and ev[0]["name"] == "g2"
    assert curse.decide(lg, "g2") == []                     # the games at 6 no longer count at 5


def test_fewer_than_30_games_keep_n():
    lg = Lg()
    curse.state(lg)["levels"] = {YA: 4}
    curse.record(lg, games(YA, 4, ["win"] * 29), None)
    assert curse.decide(lg, None) == [] and curse.state(lg)["levels"][YA] == 4
    curse.record(lg, games(YA, 4, ["win"], key0=9000), None)
    assert curse.decide(lg, None)[0]["to"] == 3


def test_after_a_step_n_stays_even_when_azorius_loses():
    lg = Lg()
    curse.state(lg)["levels"] = {IZ: 6}
    curse.record(lg, games(IZ, 6, ["win"] * 30), None)
    curse.decide(lg, None)
    curse.record(lg, games(IZ, 5, ["loss"] * 60, key0=2000), None)
    assert curse.decide(lg, None) == [] and curse.state(lg)["levels"][IZ] == 5


def test_the_window_is_the_last_30_and_draws_are_games_not_wins():
    lg = Lg()
    curse.state(lg)["levels"] = {RA: 2}
    # 20 old wins drop out of the window; the last 30 hold 17 wins and 13 draws: 17 < 18, stays
    curse.record(lg, games(RA, 2, ["win"] * 20 + ["draw"] * 13 + ["win"] * 17), None)
    w = curse.window(lg, RA)
    assert len(w) == 30 and sum(g["result"] == "win" for g in w) == 17
    assert curse.decide(lg, None) == []
    curse.record(lg, games(RA, 2, ["win"], key0=4000), None)   # one more win pushes a draw out: 18 of 30
    assert curse.decide(lg, None)[0]["draws"] == 12


def test_n_zero_ends_the_curse_and_never_goes_below():
    lg = Lg()
    curse.state(lg)["levels"] = {YA: 1}
    curse.record(lg, games(YA, 1, ["win"] * 30), None)
    assert curse.decide(lg, None)[0]["to"] == 0
    curse.record(lg, games(YA, 0, ["win"] * 30, key0=7000), None)
    assert curse.decide(lg, None) == [] and curse.state(lg)["levels"][YA] == 0
    assert all(len(e) == 2 for e in curse.assign(lg, [(AZ, YA)] * 6, 3, 0))
    assert "(over)" in curse.markdown(lg)


def test_a_replayed_unit_is_not_counted_twice():
    lg = Lg()
    g = games(IZ, 6, ["win"] * 5)
    assert curse.record(lg, g, "a") == 5 and curse.record(lg, g, "a") == 0
    assert len(curse.state(lg)["games"]) == 5 and curse.state(lg)["games"][0]["generation"] == "a"


def shard(path, match_id, game, seat, result, draw=False):
    t = pa.table({"result": pa.array([result], pa.float32()), "is_draw": pa.array([draw])})
    t = t.replace_schema_metadata({"match_id": match_id, "game_number": str(game), "agent_seat": str(seat)})
    path.parent.mkdir(parents=True, exist_ok=True)
    with ipc.new_file(str(path), t.schema) as w:
        w.write_table(t)


def test_unit_games_reads_the_azorius_seat_of_cursed_matches(tmp_path):
    lg = Lg()
    sched = tmp_path / "u0.schedule.txt"
    sched.write_text(f"10 {AZ} {IZ} 0 6\n11 {RA} {AZ} 6 0\n12 {AZ} {YA}\n")
    u = tmp_path / "u0"
    shard(u / "shards-x1-A" / "s-10-g1.arrow", "s-10", 1, 0, 1.0)
    shard(u / "shards-x1-A" / "s-10-g2.arrow", "s-10", 2, 0, 0.0, draw=True)
    shard(u / "shards-x1-B" / "s-10-g1.arrow", "s-10", 1, 1, 0.0)    # the opponent's seat: not read
    shard(u / "shards-x1-B" / "s-11-g1.arrow", "s-11", 1, 1, 0.0)
    shard(u / "shards-x1-A" / "s-12-g1.arrow", "s-12", 1, 0, 1.0)    # not cursed
    got = curse.unit_games(lg, u, sched, 500)
    assert [(g["opponent"], g["match_key"], g["game"], g["n"], g["result"]) for g in got] == [
        (IZ, 510, 1, 6, "win"), (IZ, 510, 2, 6, "draw"), (RA, 511, 1, 6, "loss")]


def test_markdown_lists_levels_and_steps(tmp_path):
    lg = Lg(root=tmp_path)
    curse.state(lg)["levels"] = {IZ: 6}
    curse.record(lg, games(IZ, 6, ["win"] * 30), "g2")
    curse.decide(lg, "g2")
    md = curse.write_markdown(lg).read_text(encoding="utf-8")
    assert "| IzzetProwess | 5 | 0 | 0/0 | 30 |" in md and "| 1 | IzzetProwess | 6 → 5 | 30/30 | 1000–1029 | g2 |" in md
