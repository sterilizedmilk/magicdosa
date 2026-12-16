"""Mulligan metrics per generation (pregame_metrics; user decision 2026-12-07, observation only)."""

import json

import numpy as np

from magicdosa import league, league_report, pregame_metrics as pm


class FakeGame:
    """The row accessors start_rows reads. rows: (seat, decision, type, hand, on_play, keep, won)."""

    def __init__(self, rows):
        self.n = len(rows)
        self.rows = rows
        self.dtype = [r[2] for r in rows]
        self.seat = [r[0] for r in rows]
        self.decision_id = [r[1] for r in rows]
        self.is_draw = [False] * self.n
        self.result = [1.0 if r[6] else 0.0 for r in rows]
        self.decider = [5] * self.n
        self.chosen = [0 if r[5] else 1 for r in rows]
        self.ckind = self
        self.tkind = self

    def get(self, r):  # ckind.get / tkind.get: two candidates; hand-size object tokens
        return [2] * self.rows[r][3]

    def tv(self, r, i, name):
        return 1.0

    def cv(self, r, c, name):
        return 1.0 if c == 0 else 0.0  # candidate 0 keeps

    def gv(self, r, name):
        return 1.0 if self.rows[r][4] else 0.0


def test_start_rows_and_play():
    g1 = FakeGame([(0, 1, 9, 7, True, False, False), (0, 2, 9, 6, True, True, False),   # seat 0 mulligans, keeps 6
                   (1, 1, 9, 7, False, True, True)])                                       # seat 1 keeps 7, wins
    g2 = FakeGame([(0, 1, 9, 7, False, True, True), (1, 1, 9, 7, True, True, False)])
    s = pm.start_rows(g1)
    assert [(x["hand"], x["keep"], x["on_play"]) for x in s] == [(7, False, True), (6, True, True), (7, True, False)]
    p = pm.play_games([g1, g2])
    assert p["games"] == 2
    assert p["by_hand"]["7"] == {"decisions": 4, "mulligan": 0.25}
    assert p["by_hand"]["6"] == {"decisions": 1, "mulligan": 0.0}
    assert p["kept"]["7"] == {"seat_games": 3, "win_rate": 2 / 3}
    assert p["kept"]["mulligan"] == {"seat_games": 1, "win_rate": 0.0}
    assert p["kept"]["mulligan play"]["seat_games"] == 1


def test_play_choice_and_on_play_share_are_reported():
    # PLAY_OR_DRAW (type 11): candidate 0 is "play"; FakeGame chooses 0 when keep is true
    g1 = FakeGame([(0, 1, 11, 7, True, True, True), (0, 2, 9, 7, True, True, True), (1, 1, 9, 7, False, True, False)])
    g2 = FakeGame([(1, 1, 11, 7, False, False, True), (1, 2, 9, 7, False, True, True), (0, 1, 9, 7, True, True, False)])
    p = pm.play_games([g1, g2])
    assert p["play_choice"] == {"decisions": 2, "play": 1, "share": 0.5}
    assert p["on_play_games"] == {"seat_games": 4, "on_play": 2, "share": 0.5}


def test_an_exploration_mulligan_is_not_the_modules_choice():
    # 2026-12-08: seat 0's 7-card mulligan was explored (shard mull_explored): counted apart, not in the mulligan share;
    # the hand it then kept still counts as kept after a mulligan
    g = FakeGame([(0, 1, 9, 7, True, False, False), (0, 2, 9, 6, True, True, False), (1, 1, 9, 7, False, True, True)])
    g.mull_explored = np.array([1, 0, 0])
    p = pm.play_games([g])
    assert p["explored_mulligans"] == 1
    assert p["by_hand"]["7"] == {"decisions": 1, "mulligan": 0.0}
    assert p["kept"]["mulligan"] == {"seat_games": 1, "win_rate": 0.0}


def test_calibration_tsv(tmp_path):
    f = tmp_path / "rows.tsv"
    head = "game\tseat\ttype\thand_size\tteacher\tmodule\n"
    body = ["g1\t0\tMULLIGAN\t7\tkeep\tkeep", "g1\t1\tMULLIGAN\t7\tmulligan\tkeep", "g2\t0\tMULLIGAN\t6\tkeep\tmulligan",
            "g2\t0\tBOTTOM_CARDS\t6\t\t", "g2\t0\tPLAY_OR_DRAW\t7\tplay\tplay"]
    f.write_text(head + "\n".join(body) + "\n", encoding="utf-8")
    c = pm.calibration(f)
    assert c["requests"] == 3 and c["agree"] == 1 / 3 and c["module_play"] == 1.0
    assert c["by_hand"]["7"] == {"requests": 2, "forge_ai_mulligan": 0.5, "module_mulligan": 0.0, "agree": 0.5}
    assert c["by_hand"]["6"]["module_mulligan"] == 1.0


def test_cells_buckets():
    v = np.array([0.6, 0.6, 0.4, 0.5])
    y = np.array([1.0, 0.0, 0.0, 1.0])
    cells = pm._cells(v, y, ["play 7", "play 7", "draw 6", "draw <=5"], min_rows=2)
    assert cells["play 7"]["rows"] == 2 and abs(cells["play 7"]["gap"] - 0.1) < 1e-9 and cells["play 7"]["counts"]
    assert not cells["draw 6"]["counts"]
    assert "play 6" not in cells


def test_league_command_and_report(tmp_path, monkeypatch):
    root = tmp_path / "lg"
    lg = league.League(root)
    for g in ("gen0", "gen1"):
        lg.state["generations"][g] = {"status": "registered"}
        lg.gen_dir(g).mkdir(parents=True, exist_ok=True)
    lg.save()
    tsv = tmp_path / "rows.tsv"
    tsv.write_text("game\tseat\ttype\thand_size\tteacher\tmodule\ng\t0\tMULLIGAN\t7\tmulligan\tkeep\n", encoding="utf-8")
    monkeypatch.setattr(league, "holdout_shards", lambda lg: ["x"])
    monkeypatch.setattr(league, "holdout_protocols", lambda lg: None)
    from magicdosa import shards
    monkeypatch.setattr(shards, "read_shard", lambda q, protocols=None: None)
    fake = lambda ckpt, tables: {"rows": 10, "ece": 0.055, "cells": {"play 6": {"rows": 120, "gap": 0.12}}}
    out = league.pregame_metrics(lg, "gen0", start_values=True, calibration=str(tsv), value_fn=fake)
    assert out["start_values"]["ece"] == 0.055 and out["calibration"]["agree"] == 0.0
    # a later part merges into the same file
    league.pregame_metrics(lg, "gen0", calibration=str(tsv))
    d = json.loads((lg.gen_dir("gen0") / "pregame.json").read_text(encoding="utf-8"))
    assert "start_values" in d and "calibration" in d
    trend = (root / "pregame-trend.md").read_text(encoding="utf-8")
    assert "| gen0 | 0.055 |" in trend and "+0.120" in trend and "gen1" not in trend
    sec = league_report.pregame_section(league.League(root))
    assert "## Mulligan" in sec and "| gen0 |" in sec


class LandGame(FakeGame):
    """FakeGame whose hand tokens 0..lands-1 carry the attribute string 99 (a stand-in for "type:Land")."""

    def __init__(self, rows, lands):
        super().__init__(rows)
        self.lands = lands
        self.attr_tok = self
        self.attr_str = self

    def get(self, r):
        return [2] * self.rows[r][3]

    def attrs(self, r):
        return list(range(self.lands[r])), [99] * self.lands[r]


def test_seven_card_hands_by_lands(monkeypatch):
    g = LandGame([(0, 1, 9, 7, True, False, False), (1, 1, 9, 7, False, True, True), (0, 2, 9, 6, True, True, False)],
                 lands=[1, 3, 2])
    monkeypatch.setattr(pm, "land_tokens", lambda game, r, land: set(game.attrs(r)[0]) if land == 99 else set())
    s = pm.start_rows(g, land=99)
    assert [x["lands"] for x in s] == [1, 3, 2]
    p = pm.play_games([g], land=99)
    assert p["seven_by_lands"] == {"0-1": {"decisions": 1, "mulligan": 1.0}, "2-5": {"decisions": 1, "mulligan": 0.0}}
    row = pm.trend_rows([("gen0", {"play": p})])[0]
    assert "| 100.0% / 0.0% / - |" in row


def _shard(path, rows, explored, meta):
    """A shard with only the columns explore_problems reads: `rows` value-network MULLIGAN rows, `explored` of them
    exploration mulligans, plus one PRIORITY row."""
    import pyarrow as pa
    from pyarrow import ipc
    n = rows + 1
    table = pa.table({"decision_type": pa.array([pm.D_MULLIGAN] * rows + [1], pa.int32()),
                      "mull_keep": pa.array([0.5] * rows + [float("nan")], pa.float32()),
                      "mull_explored": pa.array([1] * explored + [0] * (n - explored), pa.int32())})
    table = table.replace_schema_metadata({k: str(v) for k, v in meta.items()})
    path.parent.mkdir(parents=True, exist_ok=True)
    with ipc.new_file(str(path), table.schema) as w:
        w.write_table(table)


def test_explore_problems_finds_self_play_without_exploration_mulligans(tmp_path):
    # 2026-12-13: gen1-2x / x4b3 / x4b4 were launched without -Dmagicdosa.pregame.exploreMulligan
    old = tmp_path / "old"          # schema 15, no setting recorded: told by its rows
    for i in range(4):
        _shard(old / "lane0" / f"g{i}.arrow", 20, 0, {"shard_schema_version": 15})
    assert len(pm.explore_problems([old], 0.10)) == 1
    assert pm.explore_problems([old], 0.0) == [], "nothing expected at 0"
    few = tmp_path / "few"          # too few rows to tell
    _shard(few / "g.arrow", 20, 0, {"shard_schema_version": 15})
    assert pm.explore_problems([few], 0.10) == []
    good = tmp_path / "good"        # rows with explored mulligans
    for i in range(4):
        _shard(good / f"g{i}.arrow", 20, 2, {"shard_schema_version": 15})
    assert pm.explore_problems([good], 0.10) == []
    before = tmp_path / "before"    # before shard schema 15: no exploration existed
    for i in range(4):
        _shard(before / f"g{i}.arrow", 20, 0, {"shard_schema_version": 14})
    assert pm.explore_problems([before], 0.10) == []
    # a shard recording its agent-core's setting is checked by it, whatever its rows
    rec = tmp_path / "recorded"
    _shard(rec / "a.arrow", 1, 0, {"shard_schema_version": 16, "pregame_value_network": "true",
                                    "pregame_explore_mulligan": "0"})
    _shard(rec / "b.arrow", 1, 0, {"shard_schema_version": 16, "pregame_value_network": "true",
                                    "pregame_explore_mulligan": "0.1"})
    _shard(rec / "c.arrow", 1, 0, {"shard_schema_version": 16, "pregame_value_network": "false",
                                    "pregame_explore_mulligan": "0"})
    out = pm.explore_problems([rec], 0.10)
    assert len(out) == 1 and "1 shards played with exploreMulligan=0" in out[0], out


def test_finetune_refuses_self_play_without_exploration_mulligans(tmp_path):
    import pytest
    from magicdosa import finetune
    run = tmp_path / "run"
    for i in range(4):
        _shard(run / f"g{i}.arrow", 20, 0, {"shard_schema_version": 15})
    cfg = tmp_path / "league.json"
    cfg.write_text(json.dumps({}), encoding="utf-8")          # the default selfplay.explore_mulligan, 0.10
    with pytest.raises(SystemExit, match="exploration mulligans"):
        finetune.check_explore_mulligan(str(cfg), [str(run)], False, False)
    finetune.check_explore_mulligan(str(cfg), [str(run)], True, False)       # allowed, with a warning
    finetune.check_explore_mulligan(None, [str(run)], False, False)          # not a league run
    cfg.write_text(json.dumps({"selfplay": {"explore_mulligan": 0}}), encoding="utf-8")
    finetune.check_explore_mulligan(str(cfg), [str(run)], False, False)
