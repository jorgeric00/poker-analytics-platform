package com.pokeranalytics.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import com.pokeranalytics.analytics.icm.IcmCalculator;
import com.pokeranalytics.analytics.icm.PayoutCurve;

/**
 * Tournament-only stats (docs/07-analytics-engine.md's Stat Definitions), kept apart from {@link
 * CashStatsCalculator}: they read {@code tournament_results} (one row per tournament entry), not
 * hands only. {@link StatId#ROI} ({@link #roiByCurrency}) and {@link StatId#BUBBLE_FACTOR} ({@link
 * #bubbleFactor}).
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

    /** One all-in confrontation that counted toward Bubble Factor. */
    public record BubbleFactorDecision(long handId, String tournamentId, int estimatedRemaining, int paidPlaces,
            double bubbleFactor) {
    }

    /** Mean Bubble Factor over {@code decisions} ({@code mean} null when there are none) — always an
     *  approximation (ADR-009/ADR-011), never presented as exact. */
    public record BubbleFactorStats(BigDecimal mean, List<BubbleFactorDecision> decisions) {
    }

    private static final DateTimeFormatter ROOM_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");
    /** Only spots with at most this many players left per paid place count (ADR-011). */
    private static final double BUBBLE_ZONE = 1.2;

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

    /**
     * <b>Bubble Factor</b> (docs/07-analytics-engine.md, ADR-009 + ADR-011), Hero-only, approximated:
     *
     * <ol>
     *   <li><b>Tournaments</b>: Hero's {@code tournament_results} (a summary gives the field size, the
     *       mode for {@link PayoutCurve} and the finish place) joined with that tournament's
     *       {@code TOURNAMENT} hands. Expresso is excluded (random prize, winner takes all — ICM
     *       doesn't apply), as is any tournament without a summary.</li>
     *   <li><b>Players left</b> isn't in any hand history, so it's estimated per hand: linear in time
     *       from {@code registered_players} at the summary's start time to Hero's finish place at
     *       Hero's last hand of that tournament (re-entries: the best finish), never below the finish
     *       place or the number of players at the table.</li>
     *   <li><b>Opportunity</b>: a {@code TOURNAMENT} hand where estimated players left ≤ 1.2 × paid
     *       places, Hero goes all-in preflop or calls/raises after an opponent's preflop all-in, and
     *       at least one opponent is still in at the end of preflop. Villain = the opponent still in
     *       with the biggest starting stack.</li>
     *   <li><b>Value</b>: {@link IcmCalculator#bubbleFactor} on the starting stacks of every player at
     *       the table, treated as the last players left (payouts of places 1..table size); the chips
     *       at risk are min(Hero, villain). Blinds/antes are ignored.</li>
     *   <li><b>Aggregate</b>: the mean over decisions, with the decision count as its sample size.</li>
     * </ol>
     */
    public BubbleFactorStats bubbleFactor(long playerId) {
        List<BubbleFactorDecision> decisions = new ArrayList<>();
        List<Map<String, Object>> tournaments = duckDb.queryForList("""
                SELECT tournament_id, min(finish_place) AS finish_place, max(registered_players) AS registered,
                       any_value(mode) AS mode, any_value(tournament_name) AS tournament_name,
                       min(started_at_raw) AS started_at_raw
                FROM tournament_results WHERE player_id = :playerId
                GROUP BY tournament_id ORDER BY tournament_id
                """, new MapSqlParameterSource("playerId", playerId));
        for (Map<String, Object> t : tournaments) {
            if ("Expresso".equals(t.get("tournament_name")) || t.get("finish_place") == null
                    || t.get("registered") == null || t.get("started_at_raw") == null) {
                continue;
            }
            String mode = (String) t.get("mode");
            int registered = ((Number) t.get("registered")).intValue();
            int paid = PayoutCurve.paidPlaces(mode, registered);
            if (paid == 0) {
                continue; // no curve for this mode
            }
            decisions.addAll(decisionsIn((String) t.get("tournament_id"), playerId, mode, registered,
                    ((Number) t.get("finish_place")).intValue(), paid, parseTime((String) t.get("started_at_raw"))));
        }
        BigDecimal mean = decisions.isEmpty() ? null
                : BigDecimal.valueOf(decisions.stream().mapToDouble(BubbleFactorDecision::bubbleFactor).average()
                        .orElseThrow()).setScale(2, RoundingMode.HALF_UP);
        return new BubbleFactorStats(mean, decisions);
    }

    private List<BubbleFactorDecision> decisionsIn(String tournamentId, long playerId, String mode, int registered,
            int finishPlace, int paid, LocalDateTime start) {
        MapSqlParameterSource params = new MapSqlParameterSource("t", tournamentId).addValue("p", playerId);
        List<Map<String, Object>> hands = duckDb.queryForList("""
                SELECT h.hand_id, h.hand_timestamp_raw FROM hands h
                JOIN seats s ON s.hand_id = h.hand_id AND s.player_id = :p
                WHERE h.tournament_id = :t AND h.format = CAST('TOURNAMENT' AS hand_format_t)
                ORDER BY h.hand_id
                """, params);
        if (hands.isEmpty()) {
            return List.of();
        }
        LocalDateTime end = hands.stream().map(h -> parseTime((String) h.get("hand_timestamp_raw")))
                .max(LocalDateTime::compareTo).orElseThrow();
        double totalSeconds = Math.max(1, Duration.between(start, end).getSeconds());

        List<BubbleFactorDecision> result = new ArrayList<>();
        for (Map<String, Object> hand : hands) {
            long handId = ((Number) hand.get("hand_id")).longValue();
            double elapsed = Duration.between(start, parseTime((String) hand.get("hand_timestamp_raw"))).getSeconds();
            double fraction = Math.min(1, Math.max(0, elapsed / totalSeconds));

            MapSqlParameterSource handParam = new MapSqlParameterSource("h", handId);
            List<Map<String, Object>> seats = duckDb.queryForList(
                    "SELECT player_id, starting_stack FROM seats WHERE hand_id = :h ORDER BY seat_number", handParam);
            int remaining = (int) Math.round(registered - (registered - finishPlace) * fraction);
            remaining = Math.max(remaining, Math.max(finishPlace, seats.size()));
            if (remaining > BUBBLE_ZONE * paid) {
                continue;
            }

            List<Map<String, Object>> preflop = duckDb.queryForList("""
                    SELECT player_id, CAST(action_type AS VARCHAR) AS action_type, raw_line FROM actions
                    WHERE hand_id = :h AND street = CAST('PREFLOP' AS street_t) ORDER BY sequence_no
                    """, handParam);
            Integer villainIndex = confrontationVillain(seats, preflop, playerId);
            if (villainIndex == null) {
                continue;
            }
            double[] stacks = seats.stream().mapToDouble(s -> ((Number) s.get("starting_stack")).doubleValue()).toArray();
            int heroIndex = indexOf(seats, playerId);
            double[] payouts = PayoutCurve.topPlaces(mode, registered, seats.size());
            double bf = IcmCalculator.bubbleFactor(stacks, payouts, heroIndex, villainIndex);
            if (!Double.isNaN(bf)) {
                result.add(new BubbleFactorDecision(handId, tournamentId, remaining, paid, bf));
            }
        }
        return result;
    }

    /** @return the villain's index in {@code seats} if this hand is a qualifying preflop all-in
     *          confrontation for {@code heroId} (see {@link #bubbleFactor}), else null */
    static Integer confrontationVillain(List<Map<String, Object>> seats, List<Map<String, Object>> preflop, long heroId) {
        Set<Long> folded = new HashSet<>();
        boolean opponentAllInBefore = false;
        boolean heroQualifies = false;
        for (Map<String, Object> action : preflop) {
            long player = ((Number) action.get("player_id")).longValue();
            String type = (String) action.get("action_type");
            boolean allIn = ((String) action.get("raw_line")).endsWith("is all-in");
            if ("FOLD".equals(type)) {
                folded.add(player);
            }
            if (player == heroId) {
                if (allIn || (opponentAllInBefore && ("CALL".equals(type) || "RAISE".equals(type)))) {
                    heroQualifies = true;
                }
            } else if (allIn) {
                opponentAllInBefore = true;
            }
        }
        if (!heroQualifies || folded.contains(heroId)) {
            return null;
        }
        Integer villain = null;
        double villainStack = -1;
        for (int i = 0; i < seats.size(); i++) {
            long player = ((Number) seats.get(i).get("player_id")).longValue();
            double stack = ((Number) seats.get(i).get("starting_stack")).doubleValue();
            if (player != heroId && !folded.contains(player) && stack > villainStack) {
                villain = i;
                villainStack = stack;
            }
        }
        return villain;
    }

    private static int indexOf(List<Map<String, Object>> seats, long playerId) {
        for (int i = 0; i < seats.size(); i++) {
            if (((Number) seats.get(i).get("player_id")).longValue() == playerId) {
                return i;
            }
        }
        throw new IllegalStateException("Player " + playerId + " not seated");
    }

    /** Room timestamps look like {@code "2026/05/19 14:15:18 UTC"} (both hands and summaries). */
    static LocalDateTime parseTime(String raw) {
        return LocalDateTime.parse(raw.replace(" UTC", "").trim(), ROOM_TIMESTAMP);
    }

    private static BigDecimal sum(List<Map<String, Object>> rows, String column) {
        return rows.stream()
                .map(r -> r.get(column))
                .map(v -> v instanceof BigDecimal bd ? bd : new BigDecimal(v.toString()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
