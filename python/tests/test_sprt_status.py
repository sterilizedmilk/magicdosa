"""scripts/chain/sprt_status.py: chunked SPRT runs with failed, retried and excluded matches."""
import importlib.util
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "chain" / "sprt_status.py"
spec = importlib.util.spec_from_file_location("sprt_status", SCRIPT)
sprt_status = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sprt_status)


def chunk(root, name, first, count, matches, finished=True):
    d = root / name
    d.mkdir()
    (root / (name + ".range")).write_text(f"{first} {count}\n")
    if finished:
        lines = [f"match gg-{j}: x1 in seat 0; games won x1 {a}, x4 {b}" for j, (a, b) in matches.items()]
        (d / "summary.txt").write_text("\n".join(lines + ["HEAD TO HEAD x1 (A) vs x4 (B): ..."]) + "\n")


def run_dir(tmp_path):
    chunk(tmp_path, "c0", 0, 2, {0: (0, 2), 1: (2, 1)})
    chunk(tmp_path, "c2", 2, 2, {2: (1, 2)})  # match 3 failed inside the runner
    chunk(tmp_path, "c4", 4, 2, {4: (0, 2), 5: (0, 2)})
    return tmp_path


def test_failed_match_is_missing_and_stops_the_prefix(tmp_path):
    results, finished, missing, excluded = sprt_status.chunk_state(str(run_dir(tmp_path)))
    assert results == [(0, 2), (2, 1), (1, 2)]
    assert finished == 5 and missing == [3] and excluded == {}


def test_retry_fills_the_gap(tmp_path):
    root = run_dir(tmp_path)
    (root / "r3.1").mkdir()
    (root / "r3.1" / "summary.txt").write_text("match gg-3: x4 in seat 0; games won x1 2, x4 0\n")
    results, finished, missing, _ = sprt_status.chunk_state(str(root))
    assert len(results) == 6 and results[3] == (2, 0)
    assert missing == []


def test_excluded_match_is_skipped(tmp_path):
    root = run_dir(tmp_path)
    (root / "excluded.txt").write_text("3 failed twice (OOM; c2, retries 1)\n")
    results, _, missing, excluded = sprt_status.chunk_state(str(root))
    assert results == [(0, 2), (2, 1), (1, 2), (0, 2), (0, 2)]
    assert missing == [] and excluded == {3: "failed twice (OOM; c2, retries 1)"}


def test_running_chunk_is_not_missing(tmp_path):
    root = run_dir(tmp_path)
    chunk(root, "c6", 6, 2, {}, finished=False)
    assert sprt_status.chunk_state(str(root))[2] == [3]


def test_cli_missing_and_excluded_line(tmp_path):
    root = run_dir(tmp_path)
    out = subprocess.run([sys.executable, str(SCRIPT), "--missing", str(root)], capture_output=True, text=True)
    assert out.stdout.split() == ["3"]
    (root / "excluded.txt").write_text("3 failed twice (cause unknown; c2, retries 1)\n")
    out = subprocess.run([sys.executable, str(SCRIPT), str(root), "win55", "--write"], capture_output=True, text=True)
    assert out.returncode == 3  # 5 matches: still running
    text = (root / "sprt.txt").read_text(encoding="utf-8")
    assert "excluded matches: 1; 3 failed twice (cause unknown; c2, retries 1); missing (failed, awaiting retry): none" in text
    assert "read 5 of 5 matches" in text
