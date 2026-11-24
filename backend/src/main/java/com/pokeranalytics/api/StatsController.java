package com.pokeranalytics.api;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pokeranalytics.analytics.BreakdownDimension;
import com.pokeranalytics.analytics.CashStats;
import com.pokeranalytics.analytics.CashStatsCalculator;
import com.pokeranalytics.analytics.CashStatsRow;
import com.pokeranalytics.analytics.StatId;
import com.pokeranalytics.analytics.TournamentStatsCalculator;
import com.pokeranalytics.api.dto.ScopeDto;
import com.pokeranalytics.api.dto.StatsQueryRequest;
import com.pokeranalytics.api.dto.StatsQueryResponse;
import com.pokeranalytics.api.dto.StatsQueryResponse.StatRowDto;
import com.pokeranalytics.api.dto.StatsQueryResponse.WarningDto;

/**
 * docs/06-query-catalog.md's QF-1 Aggregate Stat Query, docs/10-api-design.md's {@code POST
 * /api/v1/stats/query}. {@code scope.type = "HERO"} and {@code "OPPONENT"} (added for the Players
 * module's "Tendencies vs Hero" panel — {@link CashStatsCalculator#computeBreakdown} already took
 * any player id, only this controller had HERO hardcoded) plus a single (or no) breakdown
 * dimension are implemented so far — see {@link CashStatsCalculator}'s own class doc for what's
 * not. {@code ALL_OPPONENTS}/{@code CURRENT_SESSION}/{@code SESSION(sessionId)} remain unimplemented.
 *
 * <p><b>{@code ROI}</b> comes from {@link TournamentStatsCalculator}, not from the cash rows: it is
 * per tournament entry, not per hand, so it only fits the no-breakdown summary row. Documented
 * deviations from docs/10-api-design.md (recorded there): with a breakdown it is omitted with a
 * {@code NOT_APPLICABLE_TO_BREAKDOWN} warning; for an {@code OPPONENT} scope, {@code HERO_ONLY_STAT}
 * ({@code tournament_results} is Hero-only); when Hero's entries span several currencies,
 * {@code MULTIPLE_CURRENCIES} (no exchange-rate source yet — never a blended figure); with no
 * entries, {@code NO_SAMPLE}. When it is returned but there is no cash summary row (Hero has no cash
 * hands, or {@code minSampleSize} filtered the row out), a summary row is still emitted so ROI has
 * somewhere to live; its {@code sampleSize} keeps meaning "Hero's cash hands" (0 if none).
 *
 * <p><b>{@code BUBBLE_FACTOR}</b> ({@link TournamentStatsCalculator#bubbleFactor}) follows the same
 * pattern and warnings (except currencies — it's a ratio of ICM equities). Its value is an object,
 * not a bare number, because it has its own sample (all-in decisions, not hands) and must always be
 * shown as approximate (ADR-009/ADR-011): {@code {"value": 1.42, "sampleSize": 12,
 * "approximate": true}}. No qualifying decision → {@code NO_SAMPLE}.
 */
@RestController
@RequestMapping("/api/v1/stats")
public class StatsController {

    private final CashStatsCalculator calculator;
    private final TournamentStatsCalculator tournamentCalculator;
    private final JdbcTemplate duckDb;

    public StatsController(CashStatsCalculator calculator, TournamentStatsCalculator tournamentCalculator,
            @Qualifier("duckdb") JdbcTemplate duckDb) {
        this.calculator = calculator;
        this.tournamentCalculator = tournamentCalculator;
        this.duckDb = duckDb;
    }

    @PostMapping("/query")
    public StatsQueryResponse query(@RequestBody StatsQueryRequest request) {
        long playerId = resolveScope(request.scope());
        BreakdownDimension dimension = resolveDimension(request.breakdown());
        int minSampleSize = request.minSampleSize() == null ? 0 : request.minSampleSize();
        List<String> statSet = request.statSet() == null ? List.of() : request.statSet();

        List<CashStatsRow> rows = calculator.computeBreakdown(playerId, dimension, minSampleSize);

        List<StatRowDto> dtoRows = new ArrayList<>();
        List<WarningDto> warnings = new ArrayList<>();
        for (CashStatsRow row : rows) {
            Map<String, String> breakdownKey = dimension == BreakdownDimension.NONE
                    ? null
                    : Map.of(dimension.name(), row.breakdownKey());

            Map<String, Object> values = new LinkedHashMap<>();
            for (String statName : statSet) {
                StatId statId = parseStatId(statName);
                if (statId == StatId.ROI || statId == StatId.BUBBLE_FACTOR) {
                    continue; // tournament stats, not per hand row — handled once, below
                }
                Object value = valueOf(row.stats(), statId);
                if (value == null) {
                    warnings.add(new WarningDto(statName, breakdownKey, "NO_SAMPLE"));
                } else {
                    values.put(statName, value);
                }
            }
            dtoRows.add(new StatRowDto(breakdownKey, row.stats().hands(), values));
        }
        if (statSet.stream().anyMatch(name -> parseStatId(name) == StatId.ROI)) {
            addRoi(request.scope(), playerId, dimension, dtoRows, warnings);
        }
        if (statSet.stream().anyMatch(name -> parseStatId(name) == StatId.BUBBLE_FACTOR)) {
            addBubbleFactor(request.scope(), playerId, dimension, dtoRows, warnings);
        }
        return new StatsQueryResponse(dtoRows, warnings);
    }

    /** See the class doc for every case. Mutates {@code dtoRows}/{@code warnings}. */
    private void addRoi(ScopeDto scope, long playerId, BreakdownDimension dimension,
            List<StatRowDto> dtoRows, List<WarningDto> warnings) {
        String stat = StatId.ROI.name();
        if (!"HERO".equals(scope.type())) {
            warnings.add(new WarningDto(stat, null, "HERO_ONLY_STAT"));
            return;
        }
        if (dimension != BreakdownDimension.NONE) {
            warnings.add(new WarningDto(stat, null, "NOT_APPLICABLE_TO_BREAKDOWN"));
            return;
        }
        List<TournamentStatsCalculator.TournamentRoi> byCurrency = tournamentCalculator.roiByCurrency(playerId);
        if (byCurrency.size() > 1) {
            warnings.add(new WarningDto(stat, null, "MULTIPLE_CURRENCIES"));
            return;
        }
        if (byCurrency.isEmpty() || byCurrency.get(0).roi() == null) {
            warnings.add(new WarningDto(stat, null, "NO_SAMPLE"));
            return;
        }
        putInSummaryRow(stat, byCurrency.get(0).roi(), playerId, dtoRows);
    }

    /** See the class doc. Mutates {@code dtoRows}/{@code warnings}. */
    private void addBubbleFactor(ScopeDto scope, long playerId, BreakdownDimension dimension,
            List<StatRowDto> dtoRows, List<WarningDto> warnings) {
        String stat = StatId.BUBBLE_FACTOR.name();
        if (!"HERO".equals(scope.type())) {
            warnings.add(new WarningDto(stat, null, "HERO_ONLY_STAT"));
            return;
        }
        if (dimension != BreakdownDimension.NONE) {
            warnings.add(new WarningDto(stat, null, "NOT_APPLICABLE_TO_BREAKDOWN"));
            return;
        }
        TournamentStatsCalculator.BubbleFactorStats bf = tournamentCalculator.bubbleFactor(playerId);
        if (bf.mean() == null) {
            warnings.add(new WarningDto(stat, null, "NO_SAMPLE"));
            return;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("value", bf.mean());
        value.put("sampleSize", bf.decisions().size());
        value.put("approximate", true);
        putInSummaryRow(stat, value, playerId, dtoRows);
    }

    private void putInSummaryRow(String stat, Object value, long playerId, List<StatRowDto> dtoRows) {
        if (dtoRows.isEmpty()) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(stat, value);
            // No summary row: Hero has no cash hands, or minSampleSize filtered it out — sampleSize
            // still reports the real cash-hand count, so it never misstates the cash sample.
            dtoRows.add(new StatRowDto(null, calculator.compute(playerId).hands(), values));
        } else {
            dtoRows.get(0).values().put(stat, value); // the single no-breakdown summary row
        }
    }

    private long resolveScope(ScopeDto scope) {
        if (scope == null || scope.type() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_SCOPE",
                    "Only scope.type = \"HERO\" or \"OPPONENT\" is implemented so far");
        }
        return switch (scope.type()) {
            case "HERO" -> {
                List<Long> heroIds = duckDb.queryForList(
                        "SELECT player_id FROM players WHERE is_hero = TRUE", Long.class);
                if (heroIds.isEmpty()) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "NO_HERO_DATA", "No hands have been imported yet");
                }
                yield heroIds.get(0);
            }
            case "OPPONENT" -> {
                if (scope.playerId() == null) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_PLAYER_ID",
                            "scope.playerId is required when scope.type = \"OPPONENT\"");
                }
                List<Long> opponentIds = duckDb.queryForList(
                        "SELECT player_id FROM players WHERE player_id = ? AND is_hero = FALSE",
                        Long.class, scope.playerId());
                if (opponentIds.isEmpty()) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "PLAYER_NOT_FOUND",
                            "No opponent with id " + scope.playerId());
                }
                yield opponentIds.get(0);
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_SCOPE",
                    "Only scope.type = \"HERO\" or \"OPPONENT\" is implemented so far");
        };
    }

    private BreakdownDimension resolveDimension(List<String> breakdown) {
        if (breakdown == null || breakdown.isEmpty()) {
            return BreakdownDimension.NONE;
        }
        if (breakdown.size() > 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MULTI_DIMENSION_BREAKDOWN_NOT_SUPPORTED",
                    "Only a single breakdown dimension is implemented so far");
        }
        try {
            return BreakdownDimension.valueOf(breakdown.get(0));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_BREAKDOWN_DIMENSION",
                    "Unknown breakdown dimension: " + breakdown.get(0));
        }
    }

    private static StatId parseStatId(String statName) {
        try {
            return StatId.valueOf(statName);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_STAT", "Unknown stat identifier: " + statName);
        }
    }

    private static Object valueOf(CashStats stats, StatId statId) {
        return switch (statId) {
            case HANDS -> stats.hands();
            case VPIP -> stats.vpip();
            case PFR -> stats.pfr();
            case THREE_BET -> stats.threeBet();
            case FLOP_CBET -> stats.flopCbet();
            case FOLD_VS_FLOP_CBET -> stats.foldVsFlopCbet();
            case STACK_SIZE_BB -> stats.stackSizeBb();
            case BB_100 -> stats.bb100();
            case ROI, BUBBLE_FACTOR -> null; // never reached: handled by addRoi/addBubbleFactor
        };
    }

    // BigDecimal values (rates, BB/100, stack size) serialize as plain JSON numbers via Jackson's
    // default BigDecimal handling — no custom serializer needed for this endpoint yet; money
    // fields (docs/10-api-design.md's string-not-number rule) will need one once a money-valued
    // stat/endpoint is added.
}
