"""Sequential probability ratio test for gate runs (user decision 2026-11-29, Fishtest-style).

The counting unit is the Bo3 match: each finished match scores 1 (side B won), 0 (side A won) or 1/2 (drawn match,
equal game wins). Draws count as half by default (``draw="half"``) or are dropped (``draw="exclude"``).

The log-likelihood ratio is the generalized SPRT of Fishtest (M. Van den Bergh): for each hypothesis mean ``p`` the
score distribution over {0, 1/2, 1} is the maximum-likelihood distribution with mean ``p`` given the observed
frequencies, and LLR = N * sum_i f_i * ln(P1_i / P0_i). Without draws this is exactly the Bernoulli LLR
``W ln(p1/p0) + L ln((1-p1)/(1-p0))``.

Bounds (Wald): lower = ln(beta / (1 - alpha)), upper = ln((1 - beta) / alpha). LLR >= upper accepts H1 (PASS), LLR <=
lower accepts H0 (FAIL). If neither bound is reached when the game cap is hit, the gate is decided by the Wilson 95%
interval of the match score at the cap: PASS if its lower end is above p0, else FAIL (a "cap decision").

A kind with ``sequential=False`` never stops on the LLR: it plays to the cap and is decided there (league benchmark
cells). ``cap_score`` replaces the cap rule "Wilson lower end above p0" with "match score at or above cap_score"
(league promotion: at the cap, equal strength, 50%, passes).

All gate settings live in ``GATE_KINDS``; a gate run names its kind, or the path of a JSON file (ending in .json)
holding the settings, optionally with "base": <kind> for the fields it leaves out (league promotion: league.json values).
"""
from __future__ import annotations

import math
from dataclasses import dataclass

# One place for the per-gate settings. unit: what one observation is ("match" = Bo3 match).
GATE_KINDS: dict[str, dict] = {
    # Gate 1 (2026-11-27): search wins 55%+ against the compared side.
    "win55": dict(p0=0.50, p1=0.60, alpha=0.05, beta=0.05, cap_games=800, unit="match", draw="half"),
    # League promotion (user decision 2026-11-29): new generation (B) vs champion (A), SPRT 45% vs 55%; at the cap,
    # promote if the match score is at least 50%. League runs take their values from league.json (docs/league.md).
    "promote": dict(p0=0.45, p1=0.55, alpha=0.05, beta=0.05, cap_games=800, unit="match", draw="half",
                    cap_score=0.50),
    # Phase-4 gate (a) (user directive 2026-11-29 item 7): network alone (policy argmax) vs plain Forge AI, fixed
    # length, pass if the match score's Wilson 95% lower end is above 45% (the cap rule with p0).
    "net45": dict(p0=0.45, p1=0.55, alpha=0.05, beta=0.05, cap_games=600, unit="match", draw="half",
                  sequential=False),
    # Gen0 acceptance (user decision 2026-11-29, direction A3). Network sampling (T = 1) vs random: about 80% or
    # more, fixed length, PASS if the match score is at least 0.80 (PROPOSED reading of "about 80%"). Search 1x with
    # the gen0 leaf vs random: significantly above 50%, fixed length, PASS if the Wilson 95% lower end is above 0.50.
    "gen0-sample80": dict(p0=0.80, p1=0.90, alpha=0.05, beta=0.05, cap_games=200, unit="match", draw="half",
                          sequential=False, cap_score=0.80),
    "gen0-above50": dict(p0=0.50, p1=0.60, alpha=0.05, beta=0.05, cap_games=100, unit="match", draw="half",
                         sequential=False),
    # League benchmark cell: fixed length (about 40 matches), a measurement; the verdict is not used.
    "bench": dict(p0=0.50, p1=0.60, alpha=0.05, beta=0.05, cap_games=100, unit="match", draw="half",
                  sequential=False),
}


@dataclass(frozen=True)
class Settings:
    p0: float
    p1: float
    alpha: float
    beta: float
    cap_games: int
    unit: str = "match"
    draw: str = "half"
    sequential: bool = True
    cap_score: float | None = None
    # Cap in matches instead of games (league light benchmark cells, 2026-11-30): when set, the run stops after this
    # many matches and cap_games is not used.
    cap_matches: int | None = None

    def cap_text(self) -> str:
        return f"{self.cap_matches} matches" if self.cap_matches is not None else f"{self.cap_games} games"

    def max_matches(self) -> int:
        """Most matches a run of this kind can need: every match >= 2 games under a game cap; under a match cap, the
        cap plus a tenth (at least 1) of spare matches that stand in for excluded ones."""
        if self.cap_matches is not None:
            return self.cap_matches + max(1, -(-self.cap_matches // 10))
        return self.cap_games // 2

    @staticmethod
    def of(kind: str) -> "Settings":
        if kind.endswith(".json"):
            import json
            with open(kind, encoding="utf-8") as f:
                d = json.load(f)
            base = GATE_KINDS[d.pop("base")] if "base" in d else {}
            return Settings(**{**base, **d})
        return Settings(**GATE_KINDS[kind])

    def bounds(self) -> tuple[float, float]:
        return math.log(self.beta / (1 - self.alpha)), math.log((1 - self.beta) / self.alpha)


def wilson(k: float, n: int, z: float = 1.96) -> tuple[float, float]:
    if n == 0:
        return 0.0, 1.0
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return c - h, c + h


def _mle(scores: list[float], freqs: list[float], mean: float) -> list[float]:
    """Distribution over ``scores`` closest (max likelihood) to ``freqs`` with the given mean: p_i = f_i / (1 + l (a_i -
    mean)), with l found by bisection so that sum p_i = 1 (equivalently sum p_i (a_i - mean) = 0)."""
    lo_a, hi_a = min(scores), max(scores)
    if not lo_a < mean < hi_a:
        raise ValueError("mean outside the observed score range")
    # 1 + l (a - mean) > 0 for all a with f > 0: l in (-1/(hi - mean), 1/(mean - lo)).
    lo = -1 / (hi_a - mean)
    hi = 1 / (mean - lo_a)
    eps = 1e-12
    lo, hi = lo + eps * abs(lo), hi - eps * abs(hi)

    def g(l):
        return sum(f * (a - mean) / (1 + l * (a - mean)) for a, f in zip(scores, freqs))

    # g is decreasing in l.
    for _ in range(200):
        mid = (lo + hi) / 2
        if g(mid) > 0:
            lo = mid
        else:
            hi = mid
    l = (lo + hi) / 2
    return [f / (1 + l * (a - mean)) for a, f in zip(scores, freqs)]


def llr(wins: int, draws: int, losses: int, p0: float, p1: float) -> float:
    """Generalized log-likelihood ratio of H1 (mean p1) against H0 (mean p0) for match scores 1 / 1/2 / 0."""
    n = wins + draws + losses
    if n == 0:
        return 0.0
    if draws == 0:
        # Bernoulli: the constrained MLE is (p, 1 - p) itself; no regularization needed.
        return wins * math.log(p1 / p0) + losses * math.log((1 - p1) / (1 - p0))
    pairs = [(a, c) for a, c in ((0.0, losses), (0.5, draws), (1.0, wins)) if c > 0]
    scores = [a for a, _ in pairs]
    freqs = [c / n for _, c in pairs]
    if len(scores) == 1 or not min(scores) < p0 < max(scores) or not min(scores) < p1 < max(scores):
        # Degenerate sample (all draws, or a hypothesis mean outside the observed range): add a tiny pseudo-count to
        # each outcome so the MLE exists, as Fishtest regularizes empty cells.
        eps = 1e-3
        scores = [0.0, 0.5, 1.0]
        counts = [losses + eps, draws + eps, wins + eps]
        total = sum(counts)
        freqs = [c / total for c in counts]
    q0 = _mle(scores, freqs, p0)
    q1 = _mle(scores, freqs, p1)
    return n * sum(f * math.log(b / a) for f, a, b in zip(freqs, q0, q1) if f > 0)


@dataclass
class Verdict:
    result: str  # "PASS", "FAIL" or "running"
    reason: str  # "sprt", "cap" or ""
    llr: float
    lower: float
    upper: float
    matches: int  # counted matches (wins + draws + losses, draws dropped under draw="exclude")
    wins: int
    draws: int
    losses: int
    games: int
    games_b: int
    stopped_at: int  # number of matches read when the decision fell (all of them if running)

    def score(self) -> float:
        return (self.wins + 0.5 * self.draws) / max(1, self.matches)

    def line(self) -> str:
        lo, hi = wilson(self.wins + 0.5 * self.draws, self.matches)
        glo, ghi = wilson(self.games_b, self.games)
        head = self.result if self.result == "running" else f"{self.result} ({self.reason} decision)"
        return (f"SPRT {head}: LLR {self.llr:.3f} (bounds {self.lower:.3f}, {self.upper:.3f}); "
                f"matches {self.matches} (B won {self.wins}, drawn {self.draws}, lost {self.losses}), "
                f"match score {100 * self.score():.1f}% (95% Wilson {100 * lo:.1f}-{100 * hi:.1f}%); "
                f"games {self.games}, B won {self.games_b} = {100 * self.games_b / max(1, self.games):.1f}% "
                f"(95% Wilson {100 * glo:.1f}-{100 * ghi:.1f}%)")


def run(results: list[tuple[int, int]], s: Settings) -> Verdict:
    """Feeds match results (games won by A, games won by B) in order and stops at the first bound crossing or at the
    game cap (the match cap when cap_matches is set). Returns the verdict at the stopping point, or "running" if the results end before either."""
    lower, upper = s.bounds()
    w = d = l = games = games_b = 0
    value = 0.0
    for i, (ga, gb) in enumerate(results, 1):
        games += ga + gb
        games_b += gb
        if gb > ga:
            w += 1
        elif ga > gb:
            l += 1
        elif s.draw == "half":
            d += 1
        value = llr(w, d, l, s.p0, s.p1)
        if s.sequential and (value >= upper or value <= lower):
            return Verdict("PASS" if value >= upper else "FAIL", "sprt", value, lower, upper, w + d + l, w, d, l,
                           games, games_b, i)
        if (i >= s.cap_matches) if s.cap_matches is not None else (games >= s.cap_games):
            lo, _ = wilson(w + 0.5 * d, w + d + l)
            ok = lo > s.p0 if s.cap_score is None else (w + 0.5 * d) / max(1, w + d + l) >= s.cap_score - 1e-12
            return Verdict("PASS" if ok else "FAIL", "cap", value, lower, upper, w + d + l, w, d, l,
                           games, games_b, i)
    return Verdict("running", "", value, lower, upper, w + d + l, w, d, l, games, games_b, len(results))
