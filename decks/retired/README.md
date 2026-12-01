# Retired decks

These decks are out of the training set. They stay here, unchanged, so that regression baselines (the determinism
harness, the adapter determinism harness, benchmarks) and earlier results can still be run against the same lists.

| Deck | Why it left |
| --- | --- |
| `EsperBlink.dck` | Replaced in the four-deck lineup on 2026-12-01 (Izzet Prowess, Azorius Control, Yawgmoth, Rakdos Midrange). Still the second deck of the regression baselines (`retired/EsperBlink.dck`). |
| `Broodscale.dck` | 브루드스케일: 2026-11-30 모던 금지(Basking Broodscale, Malevolent Rumble). Work on it stopped; files made for it are kept. |

Tools that read a decks folder (AllPairings, CopyCheck, CardTextCheck, VocabBuilder, OracleTableBuilder,
DeckAbilityKeys, KeywordVocabTest) list only the files directly in `decks/`, so they no longer see these decks.
