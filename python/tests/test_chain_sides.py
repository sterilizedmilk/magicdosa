"""scripts/chain gate_stats.py and samples.py find a side's shards and logs from the gate label (audit-1214 L4): the
label names a side, or side B when no side has that name; crashed chunk copies are left out; threads-mode logs sit in
<unit>/lane<k>/."""
import pathlib
import subprocess
import sys

import pyarrow as pa
import pyarrow.ipc as ipc

ROOT = pathlib.Path(__file__).resolve().parents[2]
CHAIN = ROOT / "scripts" / "chain"


def shard(path, seat, won, visits):
    path.parent.mkdir(parents=True, exist_ok=True)
    t = pa.table({"step": pa.array([0, 1], pa.int32()), "search_ran": [True, True],
                  "cand_visits": pa.array([visits, visits], pa.list_(pa.int32())),
                  "result": pa.array([1.0 if won else 0.0] * 2, pa.float32())})
    t = t.replace_schema_metadata({"agent_seat": str(seat)})
    with ipc.new_file(str(path), t.schema) as w:
        w.write_table(t)


def unit(root, name, a, b, sides, lane=True):
    u = root / name
    u.mkdir()
    (u / "summary.txt").write_text(f"HEAD TO HEAD {a} (A) vs {b} (B): games won 1 / 1, matches won 0 / 1\n")
    timing = []
    for k, side in enumerate(sides):
        game = f"gg-{k}-g1"
        shard(u / f"shards-{side}" / f"{game}.arrow", k, k == 0, [3, 1])
        log = (u / "lane0" / f"{game}.pb.gz") if lane else (u / f"{game}.pb.gz")
        log.parent.mkdir(exist_ok=True)
        log.write_bytes(b"")
        timing.append(f"[agent-core {side}] agent-core: timing search.decision=300ms/3")
    (root / (name + ".log")).write_text("\n".join(timing) + "\n")


def run(script, *args):
    return subprocess.run([sys.executable, str(CHAIN / script), *map(str, args)], capture_output=True, text=True,
                          check=True).stdout


def test_label_means_side_b_against_forge_ai(tmp_path):
    unit(tmp_path, "c0", "forge-ai", "x1", ["x1"])
    # the copy of a crashed chunk: run again as c0, so its games must not count twice
    unit(tmp_path, "c0.crashed.1", "forge-ai", "x1", ["x1"])
    out = run("gate_stats.py", tmp_path, "gen1")
    assert "gen1 (side x1): searched first steps 1, root top-visit share 0.750; ms per searched decision 100 (3 decisions)" in out
    assert "no side with shards" in run("gate_stats.py", tmp_path, "gen1", "--other")
    picks = run("samples.py", tmp_path, "gen1", 3).strip().splitlines()
    assert len(picks) == 1
    log, name = picks[0].split("\t")
    assert pathlib.Path(log) == tmp_path / "c0" / "lane0" / "gg-0-g1.pb.gz"
    assert name == "gg-0-g1_gen1-P0-wins.txt"


def test_side_names_and_the_other_side(tmp_path):
    unit(tmp_path, "c0", "x4-A", "x4-B", ["x4-A", "x4-B"], lane=False)
    assert run("gate_stats.py", tmp_path, "x4-B").startswith("x4-B: searched first steps 1")
    assert run("gate_stats.py", tmp_path, "x4-lazy").startswith("x4-lazy (side x4-B): searched first steps 1")
    assert run("gate_stats.py", tmp_path, "x4-lazy", "--other").startswith(
        "x4-A (other side of x4-lazy): searched first steps 1")
    picks = run("samples.py", tmp_path, "x4-lazy", 3).strip().splitlines()
    assert [p.split("\t")[1] for p in picks] == ["gg-1-g1_x4-lazy-P1-loses.txt"]
