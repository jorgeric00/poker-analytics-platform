# ADR-011: Bubble Factor Parameters — Payout Curve, Opportunity, Aggregation

## Status

Accepted (2026-11-24)

## Context

`ADR-009` decided *how* Bubble Factor is approximated — Hero-only ICM over the stacks visible at Hero's table, with a generic payout curve scaled to the tournament's real prizepool and field size — but left its parameters open: which payout curve exactly, what counts as a Bubble Factor opportunity, and how per-decision values aggregate into one stat. `07-analytics-engine.md` only described the opportunity as "Player faces an all-in decision late in a tournament." This ADR does not change ADR-009; it makes it concrete enough to implement.

A concrete proposal was written after Winamax tournament hands and summaries were imported (Phase 9, 2026-11-24) and approved by the user as proposed.

## Decision

1. **Payout curve** (`analytics.icm.PayoutCurve`, percentages of the prizepool):
   - **MTT** (summary `mode = "tt"`): 15% of entrants paid (rounded down, at least 1). Places 1-9: 20 / 13 / 9.5 / 7.5 / 6 / 4.8 / 3.8 / 3 / 2.4 % (70%). Places 10..paid share the remaining 30% with weights 1/place, each capped at 9th place's 2.4% so a short tail never out-pays the final table, and the whole curve is rescaled to 100%. Fewer than 9 paid places: the first `paid` final-table percentages, rescaled to 100%.
   - **Classic Sit & Go** (`mode = "sng"`): 65/35 for up to 6 entrants, 50/30/20 above.
   - **Expresso is excluded**: its prize is random and winner-takes-all, so ICM pressure doesn't apply.
   - The proposal's "min-cash floor (~1.5-2× buy-in)" for the tail is **not modeled**: the table ICM below only ever uses places 1..table size (at most 9), so the tail never affects a computed value.
2. **ICM**: Malmuth-Harville (`analytics.icm.IcmCalculator`), exact enumeration of finishing orders. The players at Hero's table are treated as the last players left; their payouts are places 1..N of the curve. A busted player takes the last place.
3. **Opportunity**: a `TOURNAMENT` hand (Expresso excluded, a summary for the tournament required) where
   - **estimated players left ≤ 1.2 × paid places** — players left isn't in any hand history, so it's estimated linearly in time from `registered_players` at the summary's start time down to Hero's finish place at Hero's last hand of that tournament (re-entries: the best finish), and never below the finish place or the number of players at the table;
   - Hero goes **all-in preflop**, or **calls/raises after an opponent's preflop all-in**;
   - at least one opponent is still in at the end of preflop. Villain = the opponent still in with the biggest starting stack. Uncalled shoves and folds to a shove are not decisions (no confrontation happened).
4. **Value**: BF = (Hero's ICM equity lost if Hero loses) ÷ (equity gained if Hero wins), with min(Hero, villain) chips moving between the two and every other stack unchanged; starting stacks, blinds/antes ignored.
5. **Aggregation and presentation**: the mean over all decisions, rounded to 2 decimals, with the number of decisions as its sample size. Always presented as approximate: `POST /api/v1/stats/query` returns `{"value": 1.20, "sampleSize": 9, "approximate": true}` (see `10-api-design.md`).

## Consequences

- Bubble Factor ships as the 10th MVP stat. With the real samples (only QUARK reaches the money zone), 9 decisions, mean 1.20.
- The players-left estimate is the weakest link: linear-in-time decay is crude (in QUARK it still estimated 32 players left at hands actually played at the 7-handed final table). It only decides *which* hands qualify, not their value, and errs toward including late hands. A better signal (e.g. detecting the final table, or a room export of field size over time) should replace it when available — revisit this ADR then, don't silently change it.
- If a room ever exports real payout structures, ADR-009's own revisit clause applies and this curve becomes a fallback.
