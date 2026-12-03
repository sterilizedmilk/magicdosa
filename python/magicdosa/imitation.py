"""Generation-0 imitation data: agent-core shards of Forge AI decisions (planning decision 2026-11-25, decision 3).

Generation 0's encoder, policy and value nets are pretrained on Forge AI's choices. The policy target is the chosen
candidate of each decision step (one-hot), not visit ratios; the value target is the game result of the deciding
seat. From generation 1 on, imitation rows never enter the replay buffer: this module is the only reader of shards
tagged `source=imitation:*`, and `shards.policy_target_rows` keeps giving 0 for them (their decider is a delegation).

Games are streamed from disk (about 11 KB per decision step decompressed, far more than fits in memory) and split by
match, never by decision step.
"""

from __future__ import annotations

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


class MissingDerivedInputs(ValueError):
    """An imitation shard whose agent-core derived inputs are absent: written before the runner attached them."""


# Set on nearly every row agent-core encodes (live shards: about 99%), absent (0) when no derived inputs were attached.
DERIVED_KNOWN = ("combat_known", "mana_known")


def derived_inputs_missing(table: pa.Table) -> bool:
    """Whether every row has combat_known and mana_known at 0: agent-core's derived observation inputs (combat summary,
    available mana, candidate outlooks, encoder 10's values) were never attached. Imitation sets made before 2026-12-03
    are like that (the real game's Forge AI decided without agent-core, so its logs had none and the converter wrote
    0), while live play fills them: a net trained on them meets inputs at play time it only saw at 0."""
    names = shards.feature_names(table, "global")
    idx = [names.index(n) for n in DERIVED_KNOWN if n in names]
    if not idx or table.num_rows == 0:
        return False
    flat = table.column("global").combine_chunks().flatten().to_numpy(zero_copy_only=False)
    return not np.any(flat.reshape(table.num_rows, len(names))[:, idx])


def read_imitation_shard(path: Path | str, protocols: Optional[Sequence[int]] = None) -> pa.Table:
    table = shards.read_shard(path, protocols)
    source = shards.metadata(table).get("source", "")
    if not source.startswith(IMITATION_PREFIX):
        raise NotImitation(f"{path}: source {source!r}")
    if derived_inputs_missing(table):
        raise MissingDerivedInputs(f"{path}: {' and '.join(DERIVED_KNOWN)} are 0 on every row (an imitation set made "
                                   "before the runner attached agent-core's derived inputs, 2026-12-03); regenerate it")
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
            if not_training_data(path.relative_to(run).parts[:-1]):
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


def concat(tables: Sequence[pa.Table]) -> pa.Table:
    """Games with the same feature names as one single-chunk table carrying the first game's metadata."""
    meta = tables[0].schema.metadata
    names = [shards.feature_names(tables[0], g) for g in ("global", "token", "candidate")]
    for t in tables[1:]:
        if [shards.feature_names(t, g) for g in ("global", "token", "candidate")] != names:
            raise shards.VersionMismatch("feature names differ between imitation shards")
    plain = [t.replace_schema_metadata(None) for t in tables]
    return pa.concat_tables(plain).combine_chunks().replace_schema_metadata(meta)


# Column marking rows whose recorded answer is not the teacher's own choice (audit S4: the shadow Forge AI's chosen
# action was not among the candidates, so the layer answered pass). The converter sets it once the log carries the
# marker; shards without the column have no marked rows.
NOT_TEACHER_CHOICE = "not_teacher_choice"


def not_teacher_choice(table: pa.Table) -> np.ndarray:
    """Rows left out of the imitation policy target (see NOT_TEACHER_CHOICE); their value target stays."""
    if NOT_TEACHER_CHOICE not in table.column_names:
        return np.zeros(table.num_rows, dtype=bool)
    return table.column(NOT_TEACHER_CHOICE).to_numpy(zero_copy_only=False).astype(bool)


def imitation_targets(table: pa.Table, rows: np.ndarray) -> Dict[str, np.ndarray]:
    """Policy target = chosen candidate of the step, for the decision types the play module's policy learns
    (not mulligan, bottom cards, play/draw, sideboard: those come from the value net or the match module), and not for
    rows marked as not the teacher's choice. Value target = game result of the deciding seat
    (shards.value_target_rows), per row: a shard of a game may hold both seats' rows. `outcome` is the auxiliary
    outcome-within-a-horizon class and `own_turn` the deciding seat's own turn count (magicdosa.outcome)."""
    from . import outcome
    dtype = table.column("decision_type").to_numpy()[rows]
    return {
        # auxiliary "outcome within a horizon" class (magicdosa.outcome); read on the value rows only
        "outcome": outcome.targets(table)[rows],
        "own_turn": outcome.own_turns(table)[rows],
        "chosen": table.column("chosen").to_numpy()[rows].astype(np.int64),
        "policy_mask": ~np.isin(dtype, shards.NOT_PLAY_POLICY) & ~not_teacher_choice(table)[rows],
        "result": shards.value_targets(table)[rows],
        "value_mask": shards.value_target_rows(table)[rows],
        "n_candidates": shards.list_lengths(table, "cand_kind")[rows],
    }


def batch(table: pa.Table, rows: np.ndarray) -> Dict[str, Dict[str, np.ndarray]]:
    """{'inputs', 'targets'} for the given rows. Privileged columns are not read: generation 0 trains no critic."""
    b = shards.make_batch(table, rows)
    inputs = {k: b[k].astype(np.int64) if b[k].dtype.kind == "i" else b[k] for k in shards.MODEL_INPUTS}
    return {"inputs": inputs, "targets": imitation_targets(table, rows)}


def stream(paths: Sequence[Path], batch_size: int, rng: np.random.Generator, games_per_chunk: int = 48,
           shuffle: bool = True, value_per_game: int = 0) -> Iterator[Dict[str, Dict[str, np.ndarray]]]:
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
            b = batch(table, rows)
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
