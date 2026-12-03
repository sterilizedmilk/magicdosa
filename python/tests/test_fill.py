"""Fill check (audit 2026-12-03): training data must fill each input the way live agent-core does."""

from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.ipc as ipc

from magicdosa import fill, shards

from conftest import with_derived


def write(table: pa.Table, path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with pa.OSFile(str(path), "wb") as sink:
        with ipc.new_file(sink, table.schema) as w:
            w.write_table(table)
    return path


def games(table, d: Path, n: int = 4):
    return [write(table, d / f"g{i}.arrow") for i in range(n)]


def test_same_data_passes(table, tmp_path):
    live = with_derived(table)
    ok, text, js = fill.check(games(live, tmp_path / "data"), [str(tmp_path / "live")] if games(live, tmp_path / "live")
                              else [], games=10)
    assert ok, text
    assert js["mismatches"] == [] and "RESULT PASS" in text


def test_unfilled_derived_inputs_fail(table, tmp_path):
    """Imitation data made before 12-03 (derived inputs never attached) against live shards that have them."""
    games(with_derived(table), tmp_path / "live")
    ok, text, js = fill.check(games(with_derived(table, 0.0), tmp_path / "data"), [str(tmp_path / "live")], games=10)
    assert not ok
    assert any(m.startswith("global combat_known:") for m in js["mismatches"])
    assert any("mana_known at decision type" in m for m in js["mismatches"]) or len(js["mismatches"]) >= 2
    assert "RESULT FAIL" in text


def test_filled_where_live_is_not_fails(table, tmp_path):
    """The opposite direction: training fills a column live leaves at 0."""
    games(with_derived(table, 0.0), tmp_path / "live")
    _, _, js = fill.check(games(with_derived(table), tmp_path / "data"), [str(tmp_path / "live")], games=10)
    assert any(m.startswith("global mana_known:") for m in js["mismatches"])
    _, _, js = fill.check(games(with_derived(table), tmp_path / "data2"), [str(tmp_path / "live")], games=10,
                          allow=["combat_known", "mana_known"])
    assert js["mismatches"] == []


def test_known_rates_per_decision_type(table, tmp_path):
    """Same columns filled on both sides, but at different rates for one decision type."""
    live = with_derived(table)
    data = with_derived(table)
    names = shards.feature_names(data, "global")
    col = data.column("global").combine_chunks()
    flat = col.flatten().to_numpy(zero_copy_only=False).copy().reshape(data.num_rows, len(names))
    types = np.asarray(data.column("decision_type").to_pylist())
    t = int(types[0])
    flat[types == t, names.index("combat_known")] = 0.0                    # unfilled at one type only
    data = data.set_column(data.schema.get_field_index("global"), data.schema.field("global"),
                           pa.ListArray.from_arrays(col.offsets, pa.array(flat.reshape(-1), type=col.type.value_type)))
    games(live, tmp_path / "live", 40)
    paths = games(data, tmp_path / "data", 40)
    d, r = fill.fill_rates(paths), fill.fill_rates(fill.expand([str(tmp_path / "live")]))
    if d.known[("global", "combat_known", t)][1] >= fill.MIN_UNITS:
        assert any(f"combat_known at decision type {t}" in m for m in fill.compare(d, r))


def test_expand_and_sample(tmp_path, table):
    paths = games(table, tmp_path / "a" / "s", 5)
    assert fill.expand([str(tmp_path / "a" / "*")]) == sorted(paths)
    assert len(fill.sample(paths, 2)) == 2 and fill.sample(paths, 0) == sorted(paths)
