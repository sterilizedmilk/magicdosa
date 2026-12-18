"""Generation-0 imitation data: agent-core shards of Forge AI decisions (planning decision 2026-11-25, decision 3).

Generation 0's encoder, policy and value nets are pretrained on Forge AI's choices. The policy target is the chosen
candidate of each decision step (one-hot), not visit ratios; the value target is the game result of the deciding
seat. From generation 1 on, imitation rows never enter the replay buffer: this module is the only reader of shards
tagged `source=imitation:*`, and `shards.policy_target_rows` keeps giving 0 for them (their decider is a delegation).

Games are streamed from disk (about 11 KB per decision step decompressed, far more than fits in memory) and split by
match, never by decision step.
"""

from __future__ import annotations

import itertools
import os
import zlib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterator, List, Optional, Sequence, Tuple

import numpy as np
import pyarrow as pa

from . import shards

IMITATION_PREFIX = "imitation:"


class NotImitation(ValueError):
    """A shard without the imitation source tag was given to the imitation loader."""


def read_imitation_shard(path: Path | str, protocols: Optional[Sequence[int]] = None) -> pa.Table:
    table = shards.read_shard(path, protocols)
    source = shards.metadata(table).get("source", "")
    if not source.startswith(IMITATION_PREFIX):
        raise NotImitation(f"{path}: source {source!r}")
    return table


def match_key(path: Path) -> str:
    """`<run>/<match>`: the file name without its `-g<n>` game suffix, prefixed by the run directory."""
    stem = path.stem
    match = stem.rsplit("-g", 1)[0]
    return f"{path.parent.name}/{match}"


def pairing(path: Path) -> str:
    """`<our deck>-vs-<opponent deck>` from the file name."""
    return path.stem.rsplit("-m", 1)[0]


@dataclass
class Split:
    train: List[Path]
    held_out: List[Path]                       # about `fraction` of the matches of every run (reported, never chosen on)
    held_out_pairing: List[Path] = field(default_factory=list)   # every game of one run's pairing
    val: List[Path] = field(default_factory=list)   # about `val` of the matches: picks best.pt (lowest value loss)

    def summary(self) -> Dict[str, int]:
        return {"train": len(self.train), "val": len(self.val), "held_out": len(self.held_out),
                "held_out_pairing": len(self.held_out_pairing)}


def split_key(path: Path, run: Path) -> str:
    """The match key of a game below `run`: `<run>/<match>` for a game directly in the run (match_key), else
    `<run>/<subfolders>/<match>`, so games of different units never share a key by file name alone."""
    if path.parent == run:
        return match_key(path)
    rel = path.parent.relative_to(run).as_posix()
    return f"{run.name}/{rel}/{path.stem.rsplit('-g', 1)[0]}"


def split_games(runs: Sequence[Path | str], fraction: float = 0.05,
                pairing_run: Optional[str] = None, pairing_name: Optional[str] = None, val: float = 0.0) -> Split:
    """Deterministic split by match (crc32 of the match key), so the games of a match stay together and no game is in
    two parts. Shards in subfolders count (units of a regenerated run); `repro`, `*.crashed*` and `*.unfinished*`
    folders never do. `fraction` of the matches is the held-out set, the next `val` the validation set that picks the
    checkpoint. With `pairing_run` and `pairing_name`, all games of that pairing in that run are held out on their
    own."""
    from .finetune import not_training_data
    split = Split([], [], [], [])
    for run in map(Path, runs):
        for path in sorted(run.rglob("*.arrow")):
            if not_training_data(path.relative_to(run).parts[:-1]) or shards.is_handicap_shard(path):
                continue
            h = zlib.crc32(split_key(path, run).encode()) % 10000
            if pairing_run and run.name == pairing_run and pairing(path) == pairing_name:
                split.held_out_pairing.append(path)
            elif h < fraction * 10000:
                split.held_out.append(path)
            elif h < (fraction + val) * 10000:
                split.val.append(path)
            else:
                split.train.append(path)
    return split


def concat(tables: Sequence[pa.Table], consume: bool = False) -> pa.Table:
    """Games with the same feature names as one single-chunk table carrying the first game's metadata. Column by column,
    so the peak is the inputs plus the largest column, not twice the inputs; with `consume` (a list the caller no longer
    needs) each input's column is dropped once it is combined, which frees the inputs as the output grows."""
    meta = tables[0].schema.metadata
    names = [shards.feature_names(tables[0], g) for g in ("global", "token", "candidate")]
    for t in tables[1:]:
        if [shards.feature_names(t, g) for g in ("global", "token", "candidate")] != names:
            raise shards.VersionMismatch("feature names differ between imitation shards")
    work = [t.replace_schema_metadata(None) for t in tables]
    if consume:
        tables.clear()
    fields, columns = [], []
    for f in work[0].schema:
        parts = [t.column(f.name) for t in work]
        if any(p.type != parts[0].type for p in parts):
            raise pa.ArrowInvalid(f"column {f.name} has different types between shards")
        if consume:
            work = [t.drop_columns([f.name]) for t in work]   # `parts` is now the only reference to the input column
        col = _combine(parts, free=consume)
        del parts
        fields.append(pa.field(f.name, col.type, f.nullable))
        columns.append(pa.chunked_array([col]))
        del col
    return pa.Table.from_arrays(columns, schema=pa.schema(fields, metadata=meta))


def concat_streamed(count: int, read, on_table=None) -> pa.Table:
    """The tables read(0) .. read(count - 1) as one single-chunk table, equal to concat() of the same tables restricted to
    the columns every one of them carries, without ever holding more than one of them: pass 1 reads each table for its
    column set, list lengths and `on_table(i, table)`, pass 2 reads it again and copies its values into buffers sized by
    pass 1 (file-backed through MAGICDOSA_CONCAT_SCRATCH when the column is large, see _values_buffer). Decoded shards
    are about 20 times their file size, so holding all of them cost 23 GB of commit for a 1.2 GB buffer (12-18)."""
    if count == 0:
        raise ValueError("no tables to concatenate")
    import pyarrow.compute as pc
    names, types, bad = None, {}, set()
    totals: Dict[str, int] = {}
    rows = 0
    meta = None
    feature = None
    for i in range(count):
        t = read(i)
        if names is None:
            names, meta = list(t.column_names), t.schema.metadata
        else:
            names = [n for n in names if n in t.column_names]
        fn = [shards.feature_names(t, g) for g in ("global", "token", "candidate")]
        if feature is None:
            feature = fn
        elif fn != feature:
            raise shards.VersionMismatch("feature names differ between imitation shards")
        for f in t.schema:
            if types.setdefault(f.name, f.type) != f.type:
                bad.add(f.name)
        for n in t.column_names:
            col = t.column(n)
            if pa.types.is_list(col.type) or pa.types.is_large_list(col.type):
                if col.null_count:
                    raise pa.ArrowInvalid("a list column of a shard has null rows")
                totals[n] = totals.get(n, 0) + sum(int(c.offsets[-1].as_py() - c.offsets[0].as_py()) for c in col.chunks)
        rows += t.num_rows
        if on_table is not None:
            on_table(i, t)
        del t
    for n in names:
        if n in bad:
            raise pa.ArrowInvalid(f"column {n} has different types between shards")
    first = read(0)
    fields = {f.name: f for f in first.schema}
    del first
    flats, offsets, pieces = {}, {}, {n: [] for n in names}
    for n in names:
        ty = types[n]
        if pa.types.is_list(ty) or pa.types.is_large_list(ty):
            vt = ty.value_type
            if not (pa.types.is_integer(vt) or pa.types.is_floating(vt)):
                raise pa.ArrowInvalid(f"list column {n} holds {vt}: only numeric lists are streamed")
            flats[n] = _values_buffer(totals[n], vt.to_pandas_dtype())
            offsets[n] = np.zeros(rows + 1, dtype=np.int64)
    row_pos, val_pos = 0, {n: 0 for n in flats}
    for i in range(count):
        t = read(i)
        for n in names:
            col = t.column(n)
            if n not in flats:
                pieces[n].extend(col.chunks)
                continue
            rpos = row_pos
            for c in col.chunks:
                lens = np.diff(c.offsets.to_numpy())
                offsets[n][rpos + 1:rpos + 1 + len(lens)] = val_pos[n] + np.cumsum(lens, dtype=np.int64)
                v = c.flatten().to_numpy(zero_copy_only=False)
                flats[n][val_pos[n]:val_pos[n] + len(v)] = v
                val_pos[n] += len(v)
                rpos += len(lens)
        row_pos += t.num_rows
        del t
    out_fields, columns = [], []
    for n in names:
        ty = types[n]
        if n in flats:
            col = pa.LargeListArray.from_arrays(pa.array(offsets[n]), pa.array(flats[n], type=ty.value_type),
                                                type=pa.large_list(fields[n].type.value_field))
            offsets[n] = flats[n] = None
        elif pieces[n]:
            col = pa.concat_arrays(pieces[n])
        else:
            col = pa.array([], type=ty)
        pieces[n] = None
        out_fields.append(pa.field(n, col.type, fields[n].nullable))
        columns.append(pa.chunked_array([col]))
    return pa.Table.from_arrays(columns, schema=pa.schema(out_fields, metadata=meta))


def _values_buffer(n: int, dtype) -> np.ndarray:
    """The array a combined column's values are copied into. A column of more than MAGICDOSA_CONCAT_MMAP_MIN bytes
    (default 1 GiB) goes to a file under MAGICDOSA_CONCAT_SCRATCH when that is set: a mapped file is not charged to the
    system commit limit the way an allocation is, which a three-batch buffer's 10 GB column needs beside its inputs (12-17,
    ArrowMemoryError with other jobs running). The files stay for the caller to delete; without the variable it is np.empty."""
    scratch = os.environ.get("MAGICDOSA_CONCAT_SCRATCH")
    if scratch and n * np.dtype(dtype).itemsize > int(os.environ.get("MAGICDOSA_CONCAT_MMAP_MIN", 1 << 30)):
        Path(scratch).mkdir(parents=True, exist_ok=True)
        f = Path(scratch) / f"concat-{os.getpid()}-{next(_SCRATCH_COUNT)}.bin"
        return np.memmap(f, dtype=dtype, mode="w+", shape=(n,))
    return np.empty(n, dtype=dtype)


_SCRATCH_COUNT = itertools.count()


def _combine(parts: Sequence[pa.ChunkedArray], free: bool = False) -> pa.Array:
    """The parts as one array; a list column becomes a large_list (64-bit offsets). A buffer of three self-play
    batches holds more than 2^31 feature values in one column, which a plain list's 32-bit offsets cannot combine into
    one chunk (ArrowInvalid: offset overflow while concatenating arrays, 12-16 gen1 arm training). The list is built
    from its values and offsets: pyarrow 26's combine_chunks took 1,700 times as long on large_list columns as on list
    columns (12 ms per row, hours for a three-batch buffer)."""
    chunks = [c for p in parts for c in p.chunks]
    t = parts[0].type
    if free:
        parts.clear()     # a list the caller gave up: the chunks are now referenced only from `chunks`
    if not chunks:
        return pa.array([], type=pa.large_list(t.value_field) if pa.types.is_list(t) else t)
    if not (pa.types.is_list(t) or pa.types.is_large_list(t)):
        return pa.concat_arrays(chunks)
    if any(c.null_count for c in chunks):
        raise pa.ArrowInvalid("a list column of a shard has null rows")
    lengths = np.concatenate([np.diff(c.offsets.to_numpy()) for c in chunks])
    offsets = np.concatenate([np.zeros(1, dtype=np.int64), np.cumsum(lengths, dtype=np.int64)])
    vt = t.value_type
    if free and (pa.types.is_integer(vt) or pa.types.is_floating(vt)):
        # copy chunk by chunk into one buffer and release each chunk once copied: the peak is the inputs plus one chunk,
        # not the inputs plus the whole output (a three-batch buffer's largest column is over 10 GB)
        flat = _values_buffer(int(offsets[-1]), vt.to_pandas_dtype())
        pos = 0
        chunks.reverse()
        while chunks:
            v = chunks.pop().flatten().to_numpy(zero_copy_only=False)
            flat[pos:pos + len(v)] = v
            pos += len(v)
            del v
        values = pa.array(flat, type=vt)
    else:
        values = pa.concat_arrays([c.flatten() for c in chunks])
    return pa.LargeListArray.from_arrays(pa.array(offsets), values, type=pa.large_list(t.value_field))


# Column marking rows whose recorded answer is not the teacher's own choice (audit S4: the shadow Forge AI's chosen
# action was not among the candidates, so the layer answered pass). The converter sets it once the log carries the
# marker; shards without the column have no marked rows.
NOT_TEACHER_CHOICE = "not_teacher_choice"


def not_teacher_choice(table: pa.Table) -> np.ndarray:
    """Rows left out of the imitation policy target (see NOT_TEACHER_CHOICE); their value target stays."""
    if NOT_TEACHER_CHOICE not in table.column_names:
        return np.zeros(table.num_rows, dtype=bool)
    return table.column(NOT_TEACHER_CHOICE).to_numpy(zero_copy_only=False).astype(bool)


def imitation_targets(table: pa.Table, rows: np.ndarray, vt=None) -> Dict[str, np.ndarray]:
    """Policy target = chosen candidate of the step, for the decision types the play module's policy learns
    (not mulligan, bottom cards, play/draw, sideboard: those come from the value net or the match module), and not for
    rows marked as not the teacher's choice. Value target = game result of the deciding seat
    (shards.value_target_rows), per row: a shard of a game may hold both seats' rows. `outcome` is the auxiliary
    outcome-within-a-horizon class and `own_turn` the deciding seat's own turn count (magicdosa.outcome).
    `vt` (training): (value_target.Spec, target-network boundary values): the value rows and targets of that spec
    (turn-boundary rows, the lambda mix; magicdosa.value_target). None: the result on the decision rows, the rows every
    evaluation reads. `gap_self` / `gap_next` / `my_turn` feed value_target.GapAccumulator."""
    whole = _per_table(table, vt)
    return {k: v[rows] for k, v in whole.items()}


_CACHE: Dict[str, object] = {"table": None, "vt": None, "targets": None}


def _per_table(table: pa.Table, vt) -> Dict[str, np.ndarray]:
    """imitation_targets over every row of `table`, computed once per table (a stream cuts one table into many
    batches)."""
    if _CACHE["table"] is table and _CACHE["vt"] is vt:
        return _CACHE["targets"]
    from . import outcome, value_target
    dtype = table.column("decision_type").to_numpy()
    spec, vprime = vt if vt is not None else (None, None)
    out = {
        # auxiliary "outcome within a horizon" class (magicdosa.outcome); read on the value rows only
        "outcome": outcome.targets(table),
        "own_turn": outcome.own_turns(table),
        "chosen": table.column("chosen").to_numpy().astype(np.int64),
        "policy_mask": (~np.isin(dtype, shards.NOT_PLAY_POLICY) & ~not_teacher_choice(table)
                        & ~shards.boundary_rows(table)),
        "result": value_target.targets(table, spec, vprime),
        "value_mask": value_target.value_rows(table, spec),
        "n_candidates": shards.list_lengths(table, "cand_kind"),
        "gap_self": value_target.boundary_keys(table),
        "gap_next": value_target.next_boundary_keys(table),
        "my_turn": value_target.my_turn(table),
    }
    _CACHE.update(table=table, vt=vt, targets=out)
    return out


def batch(table: pa.Table, rows: np.ndarray, vt=None) -> Dict[str, Dict[str, np.ndarray]]:
    """{'inputs', 'targets'} for the given rows. Privileged columns are not read: generation 0 trains no critic."""
    b = shards.make_batch(table, rows)
    inputs = {k: b[k].astype(np.int64) if b[k].dtype.kind == "i" else b[k] for k in shards.MODEL_INPUTS}
    return {"inputs": inputs, "targets": imitation_targets(table, rows, vt)}


def stream(paths: Sequence[Path], batch_size: int, rng: np.random.Generator, games_per_chunk: int = 48,
           shuffle: bool = True, value_per_game: int = 0, vt=None) -> Iterator[Dict[str, Dict[str, np.ndarray]]]:
    """Batches over the given games: chunks of games read together. When shuffling, rows of a chunk are bucketed by
    token count (sorted with a little noise, cut into batches, batch order shuffled) so that a batch pads little.
    `value_per_game` > 0: the value loss reads at most that many rows of each game, drawn anew on every pass
    (finetune.value_subsample; the decided phase-4 setting, 32); the policy keeps every row."""
    from .finetune import value_subsample
    order = list(paths)
    if shuffle:
        rng.shuffle(order)
    for i in range(0, len(order), games_per_chunk):
        tables = [read_imitation_shard(p) for p in order[i:i + games_per_chunk]]
        table = concat(tables)
        keep = None
        if value_per_game > 0:
            games = np.repeat(np.arange(len(tables)), [t.num_rows for t in tables])
            keep = value_subsample(np.arange(table.num_rows), games, value_per_game, rng)

        def out(rows):
            b = batch(table, rows, vt)
            if keep is not None:
                b["targets"]["value_mask"] = b["targets"]["value_mask"] & keep[rows]
            return b
        if not shuffle:
            for j in range(0, table.num_rows, batch_size):
                yield out(np.arange(j, min(j + batch_size, table.num_rows)))
            continue
        length = shards.list_lengths(table, "token_kind") + rng.uniform(0, 4, table.num_rows)
        rows = np.argsort(length, kind="stable")
        starts = list(range(0, len(rows), batch_size))
        rng.shuffle(starts)
        for j in starts:
            yield out(np.sort(rows[j:j + batch_size]))


def count_rows(paths: Sequence[Path]) -> int:
    import pyarrow.ipc as ipc
    total = 0
    for p in paths:
        with pa.memory_map(str(p)) as src:
            reader = ipc.open_file(src)
            total += sum(reader.get_batch(i).num_rows for i in range(reader.num_record_batches))
    return total
