import math

import pytest

from magicdosa import sprt

S = sprt.Settings.of("win55")


def test_bounds_wald():
    lower, upper = S.bounds()
    assert lower == pytest.approx(-2.944439, abs=1e-6)
    assert upper == pytest.approx(2.944439, abs=1e-6)


def test_bernoulli_llr_exact():
    # Each win adds ln(0.6/0.5), each loss ln(0.4/0.5).
    assert sprt.llr(1, 0, 0, 0.5, 0.6) == pytest.approx(math.log(1.2))
    assert sprt.llr(0, 0, 1, 0.5, 0.6) == pytest.approx(math.log(0.8))
    assert sprt.llr(30, 0, 20, 0.5, 0.6) == pytest.approx(30 * math.log(1.2) + 20 * math.log(0.8))


def test_mle_two_outcomes_is_the_hypothesis():
    q = sprt._mle([0.0, 1.0], [0.3, 0.7], 0.6)
    assert q == pytest.approx([0.4, 0.6], abs=1e-9)


def test_trinomial_mle_has_the_mean():
    q = sprt._mle([0.0, 0.5, 1.0], [0.3, 0.2, 0.5], 0.55)
    assert sum(q) == pytest.approx(1, abs=1e-9)
    assert sum(a * p for a, p in zip([0.0, 0.5, 1.0], q)) == pytest.approx(0.55, abs=1e-9)


def test_trinomial_close_to_normal_approximation():
    # Fishtest's GSPRT is approximately N (p1 - p0)(2 mean - p0 - p1) / (2 var) for small p1 - p0.
    w, d, l = 520, 80, 400
    n = w + d + l
    mean = (w + 0.5 * d) / n
    var = (w * (1 - mean) ** 2 + d * (0.5 - mean) ** 2 + l * mean ** 2) / n
    approx = n * (0.53 - 0.50) * (2 * mean - 0.50 - 0.53) / (2 * var)
    assert sprt.llr(w, d, l, 0.50, 0.53) == pytest.approx(approx, rel=0.02)


def test_draw_counts_less_than_a_win():
    assert sprt.llr(10, 0, 5, 0.5, 0.6) > sprt.llr(9, 1, 5, 0.5, 0.6) > sprt.llr(9, 0, 6, 0.5, 0.6)


def test_clear_pass_stops_early():
    # B wins 3 of every 4 matches: the upper bound is crossed well before the cap.
    results = [(0, 2), (0, 2), (2, 1), (1, 2)] * 20
    v = sprt.run(results, S)
    assert (v.result, v.reason) == ("PASS", "sprt")
    assert v.llr >= v.upper
    # Wins needed: k wins and k/3 losses; LLR per 4 matches = 3 ln 1.2 + ln 0.8 = 0.324 -> about 37 matches.
    assert 30 <= v.stopped_at <= 45


def test_clear_fail_stops_early():
    results = [(2, 0), (2, 1), (0, 2), (2, 0)] * 20
    v = sprt.run(results, S)
    assert (v.result, v.reason) == ("FAIL", "sprt")
    assert v.llr <= v.lower


def test_undecided_is_running():
    results = [(0, 2), (2, 0)] * 10
    v = sprt.run(results, S)
    assert v.result == "running"
    assert v.lower < v.llr < v.upper
    assert v.matches == 20 and v.stopped_at == 20


def test_cap_decision_by_wilson():
    # 55% match score near the null-alternative midpoint: no bound crossed before 800 games (here 3 games per match).
    small = sprt.Settings(p0=0.5, p1=0.6, alpha=0.05, beta=0.05, cap_games=300)
    results = ([(1, 2)] * 11 + [(2, 1)] * 9) * 20
    v = sprt.run(results, small)
    assert v.reason == "cap"
    assert v.games >= 300 and v.stopped_at == 100
    lo, _ = sprt.wilson(v.wins, v.matches)
    assert v.result == ("PASS" if lo > 0.5 else "FAIL")


def test_draws_excluded_or_half():
    results = [(1, 1)] * 5 + [(0, 2)] * 5
    half = sprt.run(results, S)
    excl = sprt.run(results, sprt.Settings(**{**sprt.GATE_KINDS["win55"], "draw": "exclude"}))
    assert half.draws == 5 and half.matches == 10
    assert excl.draws == 0 and excl.matches == 5
    assert excl.llr == pytest.approx(5 * math.log(1.2))


def test_all_draws_is_finite():
    # Ten drawn matches: score exactly p0 with no spread, evidence for H0 but finite.
    v = sprt.llr(0, 10, 0, 0.5, 0.6)
    assert math.isfinite(v) and v < 0


def test_verdict_line():
    v = sprt.run([(0, 2)] * 20, S)
    line = v.line()
    assert line.startswith("SPRT PASS (sprt decision): LLR")
    assert "matches 17" in line


def test_fixed_length_kind_ignores_the_bounds_and_decides_at_the_cap():
    s = sprt.Settings.of("bench")
    # 30 straight B wins would cross the upper bound of a sequential kind; this one keeps going to the cap.
    assert sprt.run([(0, 2)] * 30, s).result == "running"
    v = sprt.run([(0, 2)] * 60, s)
    assert v.reason == "cap" and v.stopped_at == 50


def test_promote_kind_stops_by_sprt():
    s = sprt.Settings.of("promote")
    assert (s.p0, s.p1, s.cap_games, s.cap_score) == (0.45, 0.55, 800, 0.50)
    v = sprt.run([(0, 2), (0, 2), (2, 1)] * 100, s)  # 67%: H1
    assert v.result == "PASS" and v.reason == "sprt" and v.stopped_at < 100
    v = sprt.run([(0, 2), (2, 0), (2, 1)] * 100, s)  # 33%: H0
    assert v.result == "FAIL" and v.reason == "sprt"


def test_promote_cap_passes_equal_strength():
    s = sprt.Settings.of("promote")
    v = sprt.run([(0, 2), (2, 0)] * 400, s)  # exactly 50%: LLR stays near 0 until the 800-game cap
    assert v.reason == "cap" and v.result == "PASS" and v.games == 800
    v = sprt.run([(2, 0), (0, 2), (2, 0), (0, 2), (2, 1), (1, 2)] * 66 + [(2, 0), (2, 0), (0, 2)], s)
    assert v.reason == "cap" and v.score() < 0.5 and v.result == "FAIL"


def test_match_cap_counts_matches_not_games():
    s = sprt.Settings(p0=0.5, p1=0.6, alpha=0.05, beta=0.05, cap_games=4, sequential=False, cap_matches=5)
    assert sprt.run([(2, 1)] * 4, s).result == "running"  # 12 games: the game cap is not used
    v = sprt.run([(2, 1)] * 5 + [(0, 2)], s)
    assert v.reason == "cap" and v.matches == 5 and v.stopped_at == 5
    assert s.max_matches() == 6 and s.cap_text() == "5 matches"
    assert sprt.Settings.of("bench").max_matches() == 50 and sprt.Settings.of("bench").cap_text() == "100 games"


def test_settings_from_json_file(tmp_path):
    f = tmp_path / "promote.json"
    f.write_text('{"base": "promote", "p1": 0.6, "cap_games": 100}')
    s = sprt.Settings.of(str(f))
    assert (s.p0, s.p1, s.cap_games, s.cap_score) == (0.45, 0.6, 100, 0.5)
