"""scripts/chain/eval_summary.py: A3 counts the network-alone decisions that were not search skipped (audit-1214 L3)."""
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "chain" / "eval_summary.py"

SKIPPED_ONLY = ("training shards x1: 2 written, 0 errors, oov 0 [] shadow-forge-ai games=2 decisions=90 delegated=3 "
                "withoutShadow=1 unmapped=0 shadowErrors=0 searchSkipped=1 skippedTurns=1 wholeTurnsSkipped=0 "
                "gamesWholeTurnsSkipped=0 longestSkippedRun=1 unmappedByType={} withoutShadowBy={search skipped: "
                "decision 22 DECISION_TYPE_DECLARE_BLOCKERS turn 7 STEP=1} searches=80 simulations=900")
FAILED = ("training shards x1: 2 written, 0 errors, oov 0 [] shadow-forge-ai games=2 decisions=90 delegated=3 "
          "withoutShadow=4 unmapped=0 shadowErrors=0 searchSkipped=1 skippedTurns=1 wholeTurnsSkipped=0 "
          "gamesWholeTurnsSkipped=0 longestSkippedRun=1 unmappedByType={} withoutShadowBy={search failed: root "
          "mismatch: root decision differs seat=1, search failed=2, search skipped: decision 212: the real answer "
          "cast_spell { card_id: 95=1, shadow restarted after a hang=0}")


def unit(root, name, line):
    d = root / name
    d.mkdir()
    (d / "summary.txt").write_text("HEAD TO HEAD forge-ai (A) vs x1 (B): games won 1 / 1, matches won 0 / 1\n"
                                   + line + "\n", encoding="utf-8")


def run(root):
    return subprocess.run([sys.executable, str(SCRIPT), str(root)], capture_output=True, text=True, check=True).stdout


def test_failed_searches_are_counted_with_their_causes(tmp_path):
    unit(tmp_path, "c0", SKIPPED_ONLY)
    unit(tmp_path, "c2", FAILED)
    out = run(tmp_path)
    assert "decisions network alone, search not skipped 3" in out
    assert "decisions without search 2" in out
    assert ("network alone, search not skipped: 3 decisions; by cause: search failed 2, "
            "search failed: root mismatch: root decision differs seat 1") in out


def test_no_line_without_failed_searches(tmp_path):
    unit(tmp_path, "c0", SKIPPED_ONLY)
    out = run(tmp_path)
    assert "search not skipped" not in out
