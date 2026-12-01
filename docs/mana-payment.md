# Mana payment A′ (protocol 30, encoder 9, shard schema 7)

Implementation notes for the user directive of 2026-12-01 "마나 지불 A′ 구현(0세대 전)". It rests on two decision records:
11-30 "마나 능력을 우선권 후보에서 빼고 지불로 옮김" and 12-01 "마나 지불 방식 A′ 단일". The survey it builds on is
`E:/magicdosa-runs/metrics/mana-payment-survey-1130.md` (tool `agent-core/src/test/java/magicdosa/agent/tools/ManaPaymentSurvey.java`;
upstream candidate 24). This file records how the adapter implements the decision and which open points of the survey
(its section 5) it settled, and why. Design changes beyond the directive are not made here.

## What changed

- **Priority.** Mana-only abilities (`AgentPlayerController.manaOnly`: only cost {T}, no other effect, no tap trigger;
  a sub-ability that only makes mana is allowed, so River of Tears and Gemstone Caverns count) are never priority
  candidates. Mana abilities that change something else (an exception: Fiery Islet's 1 life) or cost mana (a filter:
  Mystic Gate) stay priority candidates, as before.
- **Castability.** A spell or ability is a priority candidate when the pool **and the mana sources the payment may
  activate** pay it (601.2g), checked exactly (`ManaPayments.payableNow` -> `ManaSources` -> `ManaSolver`).
- **Payment.** `AgentPlayerController.applyManaToCost` asks one `MANA_PAYMENT` step at a time. A step's candidates are
  the pool mana (as before), the **kinds of mana source** (`ManaSourceCandidate`) and Phyrexian life, each only if the
  rest can still be paid afterwards. A source is activated inside the payment (express colour choice, play, pay with
  what it made: the sequence of Forge's own `InputPayMana`), and it is one of the payment's mana abilities, so a payment
  that is not made refunds it. A step with one candidate is not asked (casting only; see 605.3a below).

## Decision type: MANA_PAYMENT reused

The directive left "reuse MANA_PAYMENT or add a new one" open. MANA_PAYMENT is reused:

- It already is "one payment step per request, min = max = 1, grouped by bundle" (Q6, Q18), with `DecisionContext.mana_cost`
  (what is left) and `paid` (colours spent so far). A′ is the same shape: one step, which source next.
- `ManaSourceCandidate{source_ids, ability, produced}` already expresses a merged kind (several identical sources in one
  candidate), and the encoder already has its columns (source token, ability key, colours, source count).
- Pool mana and Phyrexian life must stay candidates of the same step (mana floating from an exception or a filter, a
  {G/P} symbol). A new type would duplicate all of that or split one payment over two types.
- The search already treats MANA_PAYMENT as "delegated below the root" (`ForgeSearchGame.DELEGATED`); a new type would
  need the same rule.

What protocol 30 adds: `DecisionContext.paid_source_ids` (the sources this payment has spent, pool sources included),
`Candidate.cost_after` (the cost a step leaves) and `ManaSourceCandidate.life` (life the source's ability costs).

## The A′ step

**Sources** (`ManaSources.uses`): mana abilities on the battlefield that can be activated now, make mana the paid-for
spell may spend (`meetsManaRestrictions`, `allowsPayingWithShard`), and have no mana cost of their own. A source the
paid-for action itself taps or sacrifices (Monumental Henge's {T}) is left out. A card's mana-only abilities form one
source (a dual land has one ability per colour); each exception ability is a source of its own (`ManaSources.sources`).

**Kinds** (equivalence: "sources that leave the same state once used", the survey's A′ rule):

| source | merged with | key |
| --- | --- | --- |
| a land without other abilities (basic, shock, surveil land, ...) | any such land with the same colours, amount and restrictions (Steam Vents + Thundering Falls; Mountain + Mountain) | colours, amount, life, restrictions |
| a creature, or a land with another activated ability (Otawara, Geier Reach Sanitarium, Monumental Henge) | only the same name (tapping it changes what it can still do) | name + the above |
| an exception ability (Fiery Islet) | only the same name and ability; never an ordinary source of the same colour | name, ability key + the above |

`source_ids` lists every source of the kind in entity ID order; the first is activated.

**Colour (provisional: decision 2 is open in planning, 2026-12-01; a separate colour-check session reports on it).**
Every colour rule is in one function, `AgentPlayerController.paymentColors` (the seam): given a source kind and the
step, it returns the colours the kind is offered with. Today: a source that can make several colours is one candidate. The colour is chosen so that the rest stays
payable: one that pays a coloured symbol first, then the one the fewest other sources make (the rest stays most open);
other payments stay reachable in another order (pay with the Island first, then the dual for the other colour). For a
spell whose effect counts the colours spent (`SpellAbility.tracksManaSpent()`: converge — Prismatic Ending — and "was
spent to cast"), every usable colour is its own candidate (survey point 2).

**Checker** (`ManaSolver`, exact): the cost is a list of symbols (coloured, hybrid, generic, {C}, Phyrexian = colour or 2
life, 2/colour = colour or two generic; snow counts as generic, unannounced X as 0); the sources are kinds with a count
and options (colours, amount, life). The search pays the most restrictive symbol first and tries each kind of unit that
pays it (identical sources are one branch, failures are memoised), so it is complete for these symbol types. A card
with two mana abilities is used once. Pool units, floating extra units (a source that makes two) and the life budget
(`ManaSources.lifeBudget`, at most 40) are counted. Every candidate leaves a cost the checker can still pay; a refusal
by Forge of an activation the checker allowed is counted as an engine refusal (target 0).

**Imitation label / delegated answer** (`forgeAiPaymentStep`): Forge AI's own payment as an A′ sequence. Its plan is
`ComputerUtilMana.getManaSourcesToPayCost` (the sources it would tap, in its order) taken once per payment; each step
answers pool mana first (Forge AI spends the pool before it taps; the most demanding symbol first, `forgePoolPick`), then
the kind holding the first planned source not used yet, then Phyrexian life, else the first kind (counted as a note
"no planned source offered").

## The 8 open points of survey section 5

1. **B vs A′ (vs mixed)**: decided by the user, 12-01: A′ only.
2. **Spells whose effect counts the colours spent** (Prismatic Ending): a multi-colour kind is split into one candidate
   per usable colour for such spells only (`tracksManaSpent()`). Other spells get the automatic colour. Reason: for
   them the colours spent are part of the state after paying; for other spells they are not, and splitting would double
   every dual-land candidate for nothing.
3. **Mystic Gate** (a filter: mana cost, no other change): stays a priority action and is no payment source. Reason: its
   own {W/U} would be a payment inside the payment (a nested MANA_PAYMENT bundle, which the search and the shadow would
   also have to replay); it is one card of one deck (Azorius) and gen0 is the Izzet mirror. A spell that needs the
   filter is offered once the Gate's mana floats. Cost: a Forge AI payment plan that uses the Gate cannot be followed
   step by step (the note above counts it). Revisit with the four-deck survey.
4. **Same-name exception sources** (Fiery Islet ×2): merged (the survey's recommendation). They leave the same state.
5. **protocol 28 "mana left after paying, per candidate"** (`ManaFeatures.after`): redefined as **each entry at its best
   over the ways to pay**: the total is the most mana the seat can still make after some payment of the cost, and each
   colour set's amount the most mana of a colour in the set it can still make after some payment (computed exactly with
   the checker: the cost plus k more symbols of that set must still be payable). Reason: the cast candidate no longer
   fixes the payment (the payment steps after it do), so one fixed payment would be a guess; Forge AI's plan would make
   the input depend on the teacher; the per-entry best is exact, deterministic and keeps protocol 28's meaning ("what
   can I still do after this") as an upper bound. Entries may come from different payments; `approximate` is set only
   for X and for non-mana costs the checker does not model.
6. **Priority stop rule** (Q14, phase-3 issue 3): mana-only abilities are never candidates, so a stop with nothing but
   pass and mana-only abilities is an auto-pass (counted as before by `manaOnlyFiltered`). A stop with pass and an
   exception ability (Fiery Islet) is still asked, as before. Not changed further: whether to skip such stops is a design
   question (it would hide a legal action).
7. **`potential_casts`**: kept. It now lists only what Forge AI's estimate would pay for and the exact check does not
   (almost always empty; e.g. a spell that needs the Gate's filtered mana). The field stays so the observation keeps its
   shape; whether to drop it is left to planning.
8. **605.3a payments and Phyrexian life**: one framework. While something resolves ("unless its controller pays", ward)
   the same step is asked with the same candidates plus pass (stop: not paid, everything spent is refunded). Source kinds
   pay directly (no more "activate a source, then pick the pool mana" two steps). Phyrexian life is a candidate of every
   step where the rest stays payable. The one-candidate skip applies while casting only (a 605.3a step always has pass).

## Search, shadow, encoder

- **Search**: unchanged rule. A MANA_PAYMENT root is searched; below the root a payment step is delegated to Forge AI's
  step (`forgeAiPaymentStep`, `ForgeSearchGame.DELEGATED`).
- **Shadow**: the agent seat's shadow controller asks the same steps and takes the recorded answers; the payment is
  recorded as before (`CastSpell.payment`: one `ManaAbilityUse` per unit, the source and ability included), so the
  other seat's replay (`ReplayAiController`) follows it like Forge AI's own payments. No `ActivateManaAbility` event is
  sent for a source activated inside a payment (as for Forge AI's payments). `ManaPaymentScenarioTest` checks that every
  decision of a random-policy seat that pays through A′ matches in the shadow.
- **Encoder 9**: token column `paid_source` (objects in `paid_source_ids`), candidate columns `rest_known`, `rest_w` ..
  `rest_c`, `rest_generic`, `rest_other` (hybrid, Phyrexian, 2/colour), `rest_total` (from `cost_after`) and `life_cost`
  (a source's life, or 2 for pay_life). The context token already carried the spell or ability being paid for, the
  remaining cost and the colours spent. No vocabulary change (no new strings) and no model-structure change (column
  widths come from the encoder's lists, as for encoder 7 and 8).
- **Shard schema 7**: column `payment_format` (1 on MANA_PAYMENT rows of the A′ form).

## Extension points (not implemented; four-deck survey `mana-payment-survey-1201.md` §5 E1–E10)

Seams: `ManaSources.uses` / `ManaSources.sources` (what a source is and what it costs), `AgentPlayerController.kindKey`
(which sources merge), `paymentColors` (colours), `ManaSolver.Option` (what one use of a source gives the checker).
Planning decides the §6 points (Halfling's any colour, convoke grouping, a mana-0 payment against Vexing Bauble);
nothing here decides them.

| # | extension | state in this implementation | where it attaches |
| ---: | --- | --- | --- |
| E1 | convoke (Chord of Calling) | out of scope; Forge's cost adjustment taps the creatures before `applyManaToCost` (delegated as today) | a creature-tap source kind in `ManaSources.uses`, an option per colour in `ManaSolver`; grouping is §6 point 2 |
| E2 | spend-restricted, uncounterable mana (Delighted Halfling's any colour) | restricted mana is offered only where `meetsManaRestrictions` holds and restrictions are in the kind key; the ability is still mana-only (not an exception) | §6 point 1 decides exception or not: `manaOnly` / `ManaSources.Use.exception` |
| E3 | sacrifice mana abilities (Gilded Goose's Food) | not mana-only, so a priority action and an exception kind of its own (same name merged); which Food is the cost decision's; two sources sharing one Food are not modelled | `ManaSolver.Option` would need a shared resource |
| E4 | damage mana abilities (City of Brass) | not mana-only (tap trigger): priority action and exception kind (same name merged) | — |
| E5 | life mana abilities (Fiery Islet) | done (exception kind, `ManaSourceCandidate.life`) | — |
| E6 | summoning-sick sources (Dryad Arbor, mana creatures) | left out by Forge's `canPlay` | — |
| E7 | Blood Moon | sources are read from the current abilities (a nonbasic land makes {R} only) | — |
| E8 | effects that depend on the mana spent (converge; Vexing Bauble's mana 0) | converge: per-colour candidates (`paymentColors`, provisional); mana 0 not shown | §6 point 3 |
| E9 | filter (Mystic Gate) | priority action, not a payment source (point 3 below) | `ManaSources.filter` |
| E10 | alternative costs choosing cards (collect evidence, escape, evoke) | outside the payment (cost decisions); unchanged | `AgentCostDecision` |

## Limits

- Colours a pool conversion effect allows are read through `ManaPool.canPayForShardWithColor`; snow and leftover X are
  not modelled.
- A cost that taps an untapped creature (tapXType) can compete with a creature mana source; not modelled (none in the
  Izzet mirror).
