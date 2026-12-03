"""Shared fixtures: the sample shard, agent-core's vocabulary and the placeholder model's sizes."""

from pathlib import Path

import numpy as np
import pyarrow as pa
import pytest

from magicdosa import shards

DATA = Path(__file__).parent / "data"
SAMPLE = DATA / "sample-shard.arrow"
VOCAB = (Path(__file__).resolve().parents[2] / "agent-core" / "src" / "main" / "resources" / "magicdosa" / "agent"
         / "encoder" / "vocab.tsv")


def with_derived(table: pa.Table, value: float = 1.0) -> pa.Table:
    """The table with combat_known and mana_known set to `value` on every row, as a shard with agent-core's derived
    inputs attached has them (the sample shard has none: the imitation loader refuses such shards)."""
    names = shards.feature_names(table, "global")
    col = table.column("global").combine_chunks()
    flat = col.flatten().to_numpy(zero_copy_only=False).copy().reshape(table.num_rows, len(names))
    for n in ("combat_known", "mana_known"):
        flat[:, names.index(n)] = value
    rebuilt = pa.ListArray.from_arrays(col.offsets, pa.array(flat.reshape(-1), type=col.type.value_type))
    i = table.schema.get_field_index("global")
    return table.set_column(i, table.schema.field(i), rebuilt)


@pytest.fixture(scope="session")
def table():
    return shards.read_shard(SAMPLE)


@pytest.fixture(scope="session")
def config(table):
    torch = pytest.importorskip("torch")
    from magicdosa.model import ModelConfig
    torch.manual_seed(0)
    return ModelConfig(vocab=shards.vocab_sizes(VOCAB),
                       global_width=len(shards.feature_names(table, "global")),
                       token_width=len(shards.feature_names(table, "token")),
                       candidate_width=len(shards.feature_names(table, "candidate")),
                       d_model=64, n_layers=2, d_ff=128)  # small for test speed; the default is 128x3
