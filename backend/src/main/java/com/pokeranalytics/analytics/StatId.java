package com.pokeranalytics.analytics;

/**
 * MVP stat catalog identifiers (docs/13-statistics-module.md groups 1+2, docs/07-analytics-engine.md's
 * formal definitions) — matches the identifiers named in docs/10-api-design.md's
 * {@code POST /api/v1/stats/query} example.
 *
 * <p>{@link #ROI} and {@link #BUBBLE_FACTOR} are tournament-only and never computed by {@link
 * CashStatsCalculator}. {@link #ROI} is computed by {@link TournamentStatsCalculator} from {@code
 * tournament_results}; {@link #BUBBLE_FACTOR} is still not implemented — its payout curve and
 * aggregation aren't designed yet (docs/decisions/ADR-009-icm-bubble-factor-approximation.md).
 */
public enum StatId {
    VPIP,
    PFR,
    THREE_BET,
    FLOP_CBET,
    FOLD_VS_FLOP_CBET,
    HANDS,
    STACK_SIZE_BB,
    BB_100,
    ROI,
    BUBBLE_FACTOR
}
