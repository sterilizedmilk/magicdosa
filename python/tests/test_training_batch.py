"""The training view of a shard: inputs, targets and privileged labels kept apart; row filters; vocabulary sizes."""

import numpy as np
import pyarrow as pa
import pytest

from magicdosa import shards, versions

from conftest import SAMPLE, VOCAB


def with_search(table: pa.Table) -> pa.Table:
    """SYNTHETIC: the sample shard with made-up visit ratios (uniform over each step's candidates), as if a search had
    run. Only to exercise the ExIt path until a shard with real search results exists."""
    visits = [[1.0 / len(c)] * len(c) for c in table.column("cand_kind").to_pylist()]
    i = table.schema.get_field_index("visit_ratio")
    return table.set_column(i, table.schema.field(i), pa.array(visits, type=table.schema.field(i).type))


def test_split_keeps_privileged_out_of_inputs(table):
    b = shards.training_batch(table)
    assert set(b["inputs"]) == set(shards.MODEL_INPUTS)
    assert not any(k.startswith("priv_") for k in b["inputs"])
    assert set(b["privileged"]) == set(shards.PRIVILEGED)
    for k, v in b["inputs"].items():
        assert v.dtype in (np.int64, np.float32, np.bool_), k
        assert v.shape[0] == table.num_rows


def test_random_rows_have_no_policy_target_but_a_value_target(table):
    b = shards.training_batch(table)
    assert not b["targets"]["policy_mask"].any()          # phase-1 random policy: no search, no ExIt target
    dtype = table.column("decision_type").to_numpy()
    assert (b["targets"]["value_mask"] == (dtype != shards.DECISION_SIDEBOARD)).all()


def test_policy_targets_follow_decider_and_decision_type(table):
    t = with_search(table)
    mask = shards.policy_target_rows(t)
    dtype = t.column("decision_type").to_numpy()
    assert (mask == ~np.isin(dtype, shards.NOT_PLAY_POLICY)).all()   # the mulligan row (9) is not a policy sample
    assert mask.any()
    i = t.schema.get_field_index("decider")
    delegated = t.set_column(i, t.schema.field(i), pa.array(np.full(t.num_rows, 2, dtype=np.int32)))
    assert not shards.policy_target_rows(delegated).any()


def test_read_shards_concatenates(table):
    both = shards.read_shards([SAMPLE, SAMPLE])
    assert both.num_rows == 2 * table.num_rows
    assert shards.metadata(both)["encoder_version"] == str(versions.ENCODER_VERSION)


def test_concat_uses_64_bit_list_offsets_and_batches_alike(table):
    from magicdosa import imitation
    both = imitation.concat([table, table])
    lists = [f for f in table.schema if pa.types.is_list(f.type)]
    assert lists and all(pa.types.is_large_list(both.schema.field(f.name).type) for f in lists)
    eaten = [table, table]
    eaten_table = imitation.concat(eaten, consume=True)   # float NaNs make Table.equals false, so compare batches
    assert not eaten and eaten_table.schema.equals(both.schema) and eaten_table.num_rows == both.num_rows
    for k, v in shards.make_batch(eaten_table).items():
        assert np.array_equal(v, shards.make_batch(both)[k], equal_nan=v.dtype.kind == 'f'), k
    one, two = shards.make_batch(table), shards.make_batch(both)
    for k, v in one.items():
        assert np.array_equal(two[k][:len(v)], v), k


def test_consume_copies_sliced_chunks_chunk_by_chunk(table):
    from magicdosa import imitation
    mk = lambda: [table.slice(2, 10), table.slice(0, 5), table.slice(4)]    # chunks that start inside their buffers
    want = imitation.concat(mk())
    got = imitation.concat(mk(), consume=True)
    assert got.num_rows == want.num_rows and got.schema.equals(want.schema)
    for k, v in shards.make_batch(got).items():
        assert np.array_equal(v, shards.make_batch(want)[k], equal_nan=v.dtype.kind == 'f'), k


def test_consume_can_copy_a_large_column_into_a_scratch_file(table, tmp_path, monkeypatch):
    from magicdosa import imitation
    want = imitation.concat([table, table])
    monkeypatch.setenv("MAGICDOSA_CONCAT_SCRATCH", str(tmp_path / "scratch"))
    monkeypatch.setenv("MAGICDOSA_CONCAT_MMAP_MIN", "0")
    got = imitation.concat([table, table], consume=True)
    assert list((tmp_path / "scratch").glob("concat-*.bin"))
    for k, v in shards.make_batch(got).items():
        assert np.array_equal(v, shards.make_batch(want)[k], equal_nan=v.dtype.kind == 'f'), k


def test_a_single_chunk_column_is_not_copied(table):
    from magicdosa import imitation
    both = imitation.concat([table, table])
    for f in both.schema:
        col = both.column(f.name)
        assert col.num_chunks == 1
        assert shards.one_chunk(col).buffers()[-1].address == col.chunk(0).buffers()[-1].address, f.name


def test_vocab_sizes(table, tmp_path):
    sizes = shards.vocab_sizes(VOCAB)
    b = shards.make_batch(table)
    assert b["token_card"].max() < sizes["card"] and b["cand_key"].max() < sizes["ability"]
    other = tmp_path / "vocab.tsv"
    other.write_text(VOCAB.read_text(encoding="utf-8").replace("#version", "#version 99 was", 1), encoding="utf-8")
    with pytest.raises(shards.VersionMismatch):
        shards.vocab_sizes(other)
