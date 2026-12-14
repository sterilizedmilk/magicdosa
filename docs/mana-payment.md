# Mana payment A′ (protocol 30, encoder 9, shard schema 7)

Implementation notes for the user directive of 2026-12-01 "마나 지불 A′ 구현(0세대 전)". It rests on two decision records:
11-30 "마나 능력을 우선권 후보에서 빼고 지불로 옮김" and 12-01 "마나 지불 방식 A′ 단일". The survey it builds on is
`E:/magicdosa-runs/metrics/mana-payment-survey-1130.md` (tool `agent-core/src/test/java/magicdosa/agent/tools/ManaPaymentSurvey.java`;
upstream candidate 24). This file records how the adapter implements the decision and which open points of the survey
(its section 5) it settled, and why. Design changes beyond the directive are not made here.

## What changed

- **Priority.** Mana-only abilities (`AgentPlayerController.manaOnly`: only cost {T}, no other effect, no tap trigger;
  a sub-ability that only makes mana is allowed, so River of Tears and Gemstone Caverns count) are never priority
  candidates, and neither are filters (Mystic Gate: decision 3). Mana abilities that change something else (an
  exception: Fiery Islet's 1 life) stay priority candidates, with the stop rule of decision 6.
- **Castability.** A spell or ability is a priority candidate when the pool **and the mana sources the payment may
  activate** pay it (601.2g), checked exactly (`ManaPayments.payableNow` -> `ManaSources` -> `ManaSolver`).
- **Payment.** `AgentPlayerController.applyManaToCost` asks one `MANA_PAYMENT` step at a time. A step's candidates are
  the pool mana (as before), the **kinds of mana source** (`ManaSourceCandidate`) and Phyrexian life, each only if the
  rest can still be paid afterwards. A source is activated inside the payment (express colour choice, play, pay with
  what it made: the sequence of Forge's own `InputPayMana`), and it is one of the payment's mana abilities, so a payment
  that is not made refunds it. A step with one candidate is not asked. A 605.3a cost is first asked "pay or not".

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

**Colour (planning decision 2, settled 12-01; see the decisions below).** Every colour rule is in one function,
`PaymentSteps.paymentColors`: given a source kind and the step, it returns the colour of each unit, one list
per candidate. A source that can make several colours is one candidate unless decision 2 splits it. The colour is chosen so that the rest stays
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

## Planning decisions (design doc, decision-records tab, 2026-12-01) and how they are implemented

Staging: stage 1 (this work, before gen0) is the A′ scope the Izzet mirror needs; stage 2 (before new decks enter
training: N1–N3, convoke, card choices for costs, E1–E10) only has seams here.

1. **A′ only** (user, 12-01).
2. **Spent colour** (settled 12-01, after the colour-check report): all of it in `PaymentSteps.paymentColors`.
   (1) "The rest can still be paid in full" is judged on the cost Forge leaves after placing the units: a copy of the
   `ManaCostBeingPaid` is paid with Forge's own placement (`ai_payMana`, the same shard priority as `payMana`), then the
   solver checks the rest. (2) A source's colour is assigned automatically among the colours that pass (one that pays a
   coloured symbol, then the one the fewest other sources make): {U}{R} with Steam Vents + Mountain gives Steam Vents
   {U}. (3) A filter's own cost is a nested payment judged together with the outer remaining cost: the solver pays the
   filter's input from the other resources first, then its spare units float for the outer rest (release markers,
   `ManaSources.payablePhased`); inside the nested payment the outer payments' needs are later phases and the filters
   being activated are no sources (no self-payment, no loop between two Gates). (4) A source that makes two or more
   units and leaves one over (Mystic Gate paying one symbol) is offered once per colour combination that passes
   (option (a): Preordain with Gate + Plains offers the Gate as UU and as WU); when every unit is spent one combination is
   chosen automatically (most coloured symbols paid). (5) For `tracksManaSpent()` spells (converge) every passing
   colour or combination is its own candidate.
3. **Filter lands (Mystic Gate)**: not priority candidates (`ManaSources.filterOnly`: costs {T} and mana only, mana
   effect only). In a payment the Gate is one source kind; its own {W/U} is the next question (a nested payment of the
   Gate's ability: the same steps, skipped when one kind can pay it). The checker models the filter's input
   (`ManaSolver.Option.input`: the input is paid from the other resources before the filter's units float). The colours
   of its two units follow decision 2 (combinations; `specifyManaCombo` answers with the chosen one).
   A filter with any other cost or effect stays a priority action only.
4. **Same-name sources**: merged only when the name (or, for plain lands, the colours) and everything the observation
   shows are equal: tapped, summoning sickness, face down, token, counters, attachments, damage marked, a creature's
   power and toughness (`ManaSources.observedState`, part of `kindKey`). Two Fiery Islets merge; a Goose with a counter
   and one without do not.
5. **Mana left after paying** (`ManaFeatures.after`, encoder 8's `after_*`): the widest mana left over all ways to pay:
   for each of the 31 colour sets (and the total) the most mana left among the ways to finish the payment, exact with
   the decision-2 checker (never Forge AI's payment). The same feature for every A′ payment candidate, "mana left if this
   step is taken" (`ManaFeatures.afterStep`, `candidate_outlooks` of MANA_PAYMENT requests; restrictions of the paid-for
   spell not applied, a source making two units approximate). Cost: timed as `features.manaAfter` and
   `features.manaAfterStep` (`-Dmagicdosa.timing=true`); see the report. Kept as a net input for now; gen0 imitation
   with/without decides.
6. **Priority stops**: mana-only abilities and filters are gone from the candidates. A stop whose only actions are pass
   and exception mana abilities is asked when the stack holds anything; with an empty stack only when a card in a
   public zone (both battlefields, both graveyards, the stack, the seat's own hand) reacts to one of those abilities'
   side effects (life, damage to the seat, sacrifice), read from the scripts (`SideEffectReactions`: life-loss, pay-life,
   damage, sacrifice and dies triggers that are not the card's own, and script values or static parameters naming the
   life total, life lost, damage dealt or sacrificed); otherwise it is skipped (note "stop with only exception mana
   abilities skipped"). Stops with other actions keep the exception abilities as candidates. The four-deck list is
   printed by `SideEffectReactionsDeckTest` (see the report).
7. **`potential_casts`**: new meaning: the cards in the viewer's hand it could pay for with the mana it has now (pool and
   sources, the checker), timing ignored, one entry per card; built with every observation, so it is there at blocks,
   targets and payment steps (`ForgeGameSession.potentialCasts`). Kept in logs; the gen0 with/without comparison decides
   whether it stays a net input.
8. **One payment decision**: casting, activation, 605.3a and Phyrexian mana use the same A′ steps. A 605.3a cost is
   first asked "pay or not" (CHOOSE_OPTION `payOrNot`, only when the cost can be paid; delegated answer: pay), then paid
   with the same steps (no stop candidate). While a Phyrexian symbol remains, "pay 2 life" is a candidate when the life
   is there and the rest stays payable (the checker counts life).

**Stage-2 context already added (N3, general)**: `DecisionContext.paid_mana_units`, `paid_life`, `paid_convoke` (the creatures
tapped for convoke before the payment, 12-07) and `Candidate.spends_mana` (pay_life: false); encoded as `paid_units`, `paid_life`,
`paid_convoke` (context token) and `spends_mana` (candidate). N1 (Halfling), N2 (convoke creatures) and card choices for
costs are not implemented.

## Search, shadow, encoder

- **Search**: unchanged rule. A MANA_PAYMENT root is searched; below the root a payment step is delegated to Forge AI's
  step (`forgeAiPaymentStep`, `ForgeSearchGame.DELEGATED`).
- **Shadow**: the agent seat's shadow controller asks the same steps and takes the recorded answers; the payment is
  recorded as before (`CastSpell.payment`: one `ManaAbilityUse` per unit, the source and ability included), so the
  other seat's replay (`ReplayAiController`) follows it like Forge AI's own payments. No `ActivateManaAbility` event is
  sent for a source activated inside a payment (as for Forge AI's payments). `ManaPaymentScenarioTest` checks that every
  decision of a random-policy seat that pays through A′ matches in the shadow.
- **Encoder 9**: token columns `paid_source` (objects in `paid_source_ids`), `paid_units`, `paid_life`, `paid_convoke`
  (context token), candidate columns `rest_known`, `rest_w` .. `rest_c`, `rest_generic`, `rest_other` (hybrid,
  Phyrexian, 2/colour), `rest_total` (from `cost_after`), `life_cost` (a source's life, or 2 for pay_life) and
  `spends_mana`. The context token already carried the spell or ability being paid for, the
  remaining cost and the colours spent. No vocabulary change (no new strings) and no model-structure change (column
  widths come from the encoder's lists, as for encoder 7 and 8).
- **Shard schema 7**: column `payment_format` (1 on MANA_PAYMENT rows of the A′ form).

## Extension points (not implemented; four-deck survey `mana-payment-survey-1201.md` §5 E1–E10)

Seams: `ManaSources.uses` / `ManaSources.sources` (what a source is and what it costs), `PaymentSteps.kindKey`
(which sources merge), `paymentColors` (colours), `ManaSolver.Option` (what one use of a source gives the checker).
Planning decides the §6 points (Halfling's any colour, convoke grouping, a mana-0 payment against Vexing Bauble);
nothing here decides them.

| # | extension | state in this implementation | where it attaches |
| ---: | --- | --- | --- |
| E1 | convoke (Chord of Calling) | 12-07 (was unclassified, Forge AI chose): `ConvokeSteps` asks CHOOSE_CARDS one creature per step (bundle, prompt `convoke`) while Forge's cost adjustment runs, before `applyManaToCost`; each creature is its own candidate, its shard is assigned (a coloured shard of its colour first, then generic); a cost check assumes the largest reduction from creatures that are not mana sources now (12-14: a mana ability that cannot be activated now, summoning sick or Gilded Goose without a Food, no longer keeps a creature from convoking); `paid_convoke` counts them in the payment steps. Not a payment kind yet: §6 point 2 (grouping, kind apart from lands) and point 3 (mana-0 payment) stay open | a creature-tap source kind in `ManaSources.uses`, an option per colour in `ManaSolver`; grouping is §6 point 2 |
| E2 | spend-restricted, uncounterable mana (Delighted Halfling's any colour) | restricted mana is offered only where `meetsManaRestrictions` holds and restrictions are in the kind key; the ability is still mana-only (not an exception) | §6 point 1 decides exception or not: `manaOnly` / `ManaSources.Use.exception` |
| E3 | sacrifice mana abilities (Gilded Goose's Food) | not mana-only, so a priority action and an exception kind of its own (same name merged); which Food is the cost decision's; two sources sharing one Food are not modelled | `ManaSolver.Option` would need a shared resource |
| E4 | damage mana abilities (City of Brass) | not mana-only (tap trigger): priority action and exception kind (same name merged) | — |
| E5 | life mana abilities (Fiery Islet) | done (exception kind, `ManaSourceCandidate.life`) | — |
| E6 | summoning-sick sources (Dryad Arbor, mana creatures) | left out by Forge's `canPlay` | — |
| E7 | Blood Moon | sources are read from the current abilities (a nonbasic land makes {R} only) | — |
| E8 | effects that depend on the mana spent (converge; Vexing Bauble's mana 0) | converge: per-colour candidates (`paymentColors`, decision 2); mana 0 not shown | §6 point 3 |
| E9 | filter (Mystic Gate) | done: payment source, its own cost asked next (decision 3) | `ManaSources.filterOnly`, `ManaSolver.Option.input` |
| E10 | alternative costs choosing cards (collect evidence, escape, evoke) | outside the payment (cost decisions); unchanged | `AgentCostDecision` |

## Limits

- Colours a pool conversion effect allows are read through `ManaPool.canPayForShardWithColor`; snow and leftover X are
  not modelled.
- A cost that taps an untapped creature (tapXType) can compete with a creature mana source; not modelled (none in the
  Izzet mirror).
