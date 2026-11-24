package com.pokeranalytics.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Tournament-only stats (docs/07-analytics-engine.md's Stat Definitions), kept apart from {@link
 * CashStatsCalculator}: they read {@code tournament_results} (one row per tournament entry), not
 * hands. Only {@link StatId#ROI} so far — {@link StatId#BUBBLE_FACTOR} still needs its payout curve
 * and aggregation designed (docs/decisions/ADR-009-icm-bubble-factor-approximation.md leaves both
 * open; tracked in docs/11-development-tracking.md).
 *
 * <p><b>ROI%</b> = (Σ amount_won + Σ bounty_won − Σ buy_in_total) ÷ Σ buy_in_total × 100, over
 * every {@code tournament_results} row of the player (always Hero — the table is Hero-only, ADR-008),
 * re-entries included (each entry is its own buy-in). {@code NULL} winnings ("didn't cash" / "no
 * bounty") count as 0. A direct cash-flow metric, no ICM.
 *
 * <p><b>Currencies are never mixed.</b> docs/07-analytics-engine.md's exchange-rate source is still
 * an open question, so the result is grouped by currency — one {@link TournamentRoi} per currency —
 * and the caller decides what to do with more than one (the stats API reports a {@code
 * MULTIPLE_CURRENCIES} warning instead of a blended number). {@code tournament_results} has no
 * currency column; an entry's currency is the currency symbol its own {@code buy_in_raw} states
 * (e.g. {@code "0.80€ + 1€ + 0.20€"} → {@code "€"}), derived at query time — see {@link
 * #currencyOf(String)}.
 */
@Service
public class TournamentStatsCalculator {

    /** ROI% for one currency's entries. {@code roi} is null when the buy-ins sum to 0 (freerolls). */
    public record TournamentRoi(String currency, int entries, BigDecimal buyInTotal, BigDecimal cashWon,
            BigDecimal bountyWon, BigDecimal totalWon, BigDecimal netResult, BigDecimal roi) {
    }

    private final NamedParameterJdbcTemplate duckDb;

    public TournamentStatsCalculator(@Qualifier("duckdb") NamedParameterJdbcTemplate duckDb) {
        this.duckDb = duckDb;
    }

    /** @return one entry per currency the player's tournament entries were bought in, sorted by
     *          currency; empty when the player has no {@code tournament_results} rows */
    public List<TournamentRoi> roiByCurrency(long playerId) {
        List<Map<String, Object>> rows = duckDb.queryForList("""
                SELECT buy_in_raw, buy_in_total, COALESCE(amount_won, 0) AS amount_won,
                       COALESCE(bounty_won, 0) AS bounty_won
                FROM tournament_results WHERE player_id = :playerId
                """, new MapSqlParameterSource("playerId", playerId));

        Map<String, List<Map<String, Object>>> byCurrency = rows.stream()
                .collect(Collectors.groupingBy(r -> currencyOf((String) r.get("buy_in_raw")), TreeMap::new,
                        Collectors.toList()));

        List<TournamentRoi> result = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> group : byCurrency.entrySet()) {
            BigDecimal buyIn = sum(group.getValue(), "buy_in_total");
            BigDecimal cash = sum(group.getValue(), "amount_won");
            BigDecimal bounty = sum(group.getValue(), "bounty_won");
            BigDecimal won = cash.add(bounty);
            BigDecimal net = won.subtract(buyIn);
            BigDecimal roi = buyIn.signum() == 0 ? null
                    : net.multiply(BigDecimal.valueOf(100)).divide(buyIn, 2, RoundingMode.HALF_UP);
            result.add(new TournamentRoi(group.getKey(), group.getValue().size(), buyIn, cash, bounty, won, net, roi));
        }
        return result;
    }

    /**
     * The currency symbol/code a raw buy-in states: everything that isn't a digit, separator,
     * {@code +} or whitespace, which must be the same for every component (e.g. {@code "0.46€ +
     * 0.04€"} → {@code "€"}). Returns {@code ""} when there's none, and the whole stripped text when
     * the components disagree — either way a group of its own, never merged into another currency.
     */
    static String currencyOf(String buyInRaw) {
        if (buyInRaw == null) {
            return "";
        }
        List<String> symbols = new ArrayList<>();
        for (String component : buyInRaw.split("\\+")) {
            String symbol = component.replaceAll("[\\d.,\\s]", "");
            if (!symbol.isEmpty() && !symbols.contains(symbol)) {
                symbols.add(symbol);
            }
        }
        return String.join("", symbols);
    }

    private static BigDecimal sum(List<Map<String, Object>> rows, String column) {
        return rows.stream()
                .map(r -> r.get(column))
                .map(v -> v instanceof BigDecimal bd ? bd : new BigDecimal(v.toString()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
