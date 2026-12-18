# Scry: the next draw's distribution (prototype, 2026-12-18)

User request (12-18): "점술할지 판단할때 덱탑 확률 계산하게하자 / 어떤카드면 그대로 두고 어떤카드는 내릴지 물어보면
최종확률이 나올거아냐".

Background: `metrics/scry-1218/REPORT.md` (gen1 self-play). Seen lands are put away 77% of the time, also when short of
lands, and after a control the scry action shows no gain before the card is seen. Cause candidates:
- the horizon ends before the next draw;
- the network reads the top card weakly;
- self-play bins lands, so there is no data on keeping them.

Status: design, prototype and offline measurement. Off by default; nothing in a decision reads it. Branch
`claude/scry-top-1218`.

## Step 0: does the value network read a known top card? (`ScryTopProbe`)

Rows: single-card scries and surveils where the seat kept the card on top. For each, the seat's next request that
still shows the card on top is evaluated with e12-gen1 as recorded. Then the top card is swapped for same-deck cards
of the opposite land-ness (three per row, from the cards seen in scries) in three ways:
- identity plus the derived `land_next` (`e10_land_next`);
- identity alone;
- `land_next` alone.

Below, effect = V(land on top) − V(nonland on top). 3,461 rows. Short = S2 of the report: no land in hand and lands in
play < min(own turns, 4).

| short | n | identity + land_next | identity alone | land_next alone |
| --- | --- | --- | --- | --- |
| no | 2,958 | −0.0270 ± 0.0005 | −0.0022 ± 0.0002 | −0.0250 ± 0.0004 |
| yes | 503 | −0.0207 ± 0.0013 | +0.0030 ± 0.0009 | −0.0244 ± 0.0012 |

By deck, not short: Azorius −0.022, Izzet −0.030, Rakdos −0.040, Yawgmoth −0.037. Short (Izzet 359 of the 503):
−0.020 to −0.024.

What this means:
- The network reads the top card almost only through the derived `land_next`. The card's identity moves the value
  by ±0.003.
- It values a land on top about 0.02–0.03 below a nonland. Short of lands it is only +0.006 less negative, and the
  shift comes from the identity part (−0.002 → +0.003).
- This matches the report: a seen land is binned also when short. The value network itself, not only the search's
  horizon, scores a land on top as worse.

## Step 1: the distribution (`magicdosa.agent.search.ScryTop`)

It works from the request alone, so it is engine-neutral:
- **Unknown library by card:** the seat's current deck (match context), minus its own cards whose identity the
  request shows outside the library, minus its library cards whose place it knows. `p_c = n_c / N`. A known top card
  decides the next draw.
- **Keep chance per card:** the value network values the request twice for each card `c`. Once with `c` known on top
  (kept, `land_next` 0/1). Once with `c` put away: on the bottom for a scry, into the graveyard for a surveil, with
  `land_next` the rest's share. Then `k_c = (1 − mix) · sigmoid((V_keep − V_away) / T) + mix / 2`. Defaults: T = 0.02,
  mix = 0.1; properties `magicdosa.scryTop.temperature` and `.mix`.
- **One card:** `q_c = p_c k_c + Σ_d p_d (1 − k_d) (n_c − [c = d]) / (N − 1)`.
- **n cards** (Preordain's 2): each seen card is kept or put away on its own, and the first kept one is drawn:
  `q_c = p_c k_c (1 + a + … + a^(n−1)) + a^n p_c`, where `a = Σ p_d (1 − k_d)`. This draws with replacement, ignores the
  order the seat would choose for several kept cards, and is renormalized. It is an approximation.
- **Land-ness:** from the card's printed types (`Characteristics.types`). No card lists, no per-card rules.
- **Cost:** two network evaluations per distinct unknown card, run as one padded batch. Bounded by the evaluation
  count, never by time.

`ScryTopTest` covers the composition, the sum to 1, the direction for a network that likes or dislikes a land on top,
indifference (k = ½ leaves the odds), n = 2 and a known top.

## Step 2: where it would be used (proposals; nothing wired)

(a) **Per-candidate input.** Add to `CandidateOutlook` "the next draw is a land after this action": `landAfter` for a
candidate that scries or surveils, the plain `land_next` otherwise. Which candidates scry, and how many cards, comes
from Forge's rules: the spell's or ability's `Scry` / `Surveil` effect and its amount, including subabilities and the
land's enter-the-battlefield trigger (surveil lands). No card list. This is an encoder version bump (new input), so it
needs the user's approval before a merge. One computation per decision is shared by the candidates with the same n and
kind, cached by request.

The catch, from step 0 and step 4: the keep chances come from the same value network that undervalues a land on top.
The feature would then tell the network what it already believes (land after < land before), not correct it. As a
corrector it is only as good as the network's keep answers. The levers on the cause itself:
- the horizon (the next draw inside the search);
- data where a kept land is drawn.

(b) **The opponent's scry (belief gap ★5).** The same computation from the opponent's seat (its unknown library as the
viewer sees it, our network asked as that seat) gives a tilt of its top card after its scry or surveil. The search's
deal could weight the opponent's top card by `q_c / p_c` instead of dealing it uniformly. This is a review only; not
built. Caveats:
- it assumes the opponent keeps what our network would keep;
- it costs two evaluations per distinct card of the opponent's unknown library at each opponent scry;
- the deal (`ForgeSearchGame.deal`) needs a weighted draw for the top slot only, the rest uniform.

The ★5 report's cheaper route, a name-probability head trained on privileged labels, does not depend on our keep
answers. It is likely the better first step.

## Step 4: measurement (`ScryTopMeasure`)

Roots: for each scry or surveil of the report, the seat's last priority request before it (where it chose the scry);
all short rows, and every fourth not-short row. Card templates come from the logs' known objects.

3,246 decisions (1,644 short), e12-gen1, T = 0.02, mix = 0.1. "keep" is the p-weighted keep chance over land and
nonland cards. "after − before" is the change in the next draw's land chance.

| deck | short | n | land before | land after | after − before | keep (land) | keep (nonland) |
|---|---|---|---|---|---|---|---|
| Azorius | no | 832 | 0.294 | 0.250 | −0.044 ± 0.001 | 0.289 | 0.508 |
| Azorius | yes | 72 | 0.369 | 0.331 | −0.038 ± 0.004 | 0.361 | 0.521 |
| Izzet | no | 421 | 0.227 | 0.188 | −0.038 ± 0.002 | 0.262 | 0.487 |
| Izzet | yes | 1315 | 0.241 | 0.210 | −0.030 ± 0.001 | 0.298 | 0.470 |
| Rakdos | no | 152 | 0.231 | 0.175 | −0.056 ± 0.002 | 0.209 | 0.518 |
| Rakdos | yes | 61 | 0.273 | 0.232 | −0.041 ± 0.005 | 0.296 | 0.504 |
| Yawgmoth | no | 197 | 0.291 | 0.236 | −0.055 ± 0.003 | 0.246 | 0.517 |
| Yawgmoth | yes | 196 | 0.310 | 0.267 | −0.043 ± 0.003 | 0.291 | 0.495 |
| all | no | 1602 | 0.270 | 0.225 | −0.045 ± 0.001 | 0.269 | 0.505 |
| all | yes | 1644 | 0.256 | 0.223 | −0.032 ± 0.001 | 0.300 | 0.477 |

Scry alone: −0.025 (not short, 96) and −0.028 (short, 288). Surveil: −0.047 and −0.033.

- **Direction:** short of lands, the keep chance for lands rises (0.27 → 0.30) and for nonlands falls (0.505 → 0.477).
  So the feature moves the expected way (after − before −0.045 → −0.032), but only slightly. In every cell the
  computed next draw is less likely a land after the scry than before. That is the network's own preference (step 0)
  carried through. As an input it would restate the bias, not fix it (see step 2).
- **Cost:** 39.4 network evaluations per decision (two per distinct unknown card, about 20 cards); 92.9 ms per
  decision (p50 90, max 454). That is one thread, batched, in the offline tool, including building the requests. A
  live use would run it only where a candidate scries, cached per request.
- **Coverage:** no card was missing a template (111 cards).

Files: `E:/magicdosa-runs/metrics/scry-top-1218/`:
- `rows.tsv` (the report's scries);
- `probe.tsv` and `probe_summary.py`;
- `measure.tsv` and `measure_summary.py`;
- `build/` (frozen classes);
- `probe.sh` and `measure.sh`.
