package com.pokeranalytics.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.pokeranalytics.analytics.TournamentStatsCalculator.TournamentRoi;
import com.pokeranalytics.api.dto.ScopeDto;
import com.pokeranalytics.api.dto.StatsQueryRequest;
import com.pokeranalytics.api.dto.StatsQueryResponse;
import com.pokeranalytics.importing.engine.HandImportService;
import com.pokeranalytics.importing.parser.RoomDetector;
import com.pokeranalytics.importing.parser.winamax.WinamaxTournamentSummaryParser;

/**
 * ROI% (docs/07-analytics-engine.md) against the six real Winamax summary entries in
 * {@code src/main/resources/hand-history/winamax/{mtt,expresso}}, with the expected figures worked
 * out by hand from the summary text:
 *
 * <pre>
 * entry                      buy-in   cash     bounty
 * TRIDENT SPACE KO #1, #2    2.00 ×2  —        —        (1091st, 1081st)
 * ROTATION #1, #2            2.00 ×2  —        —        (200th, 220th)
 * QUARK                      2.00     124.39   349.49   (1st of 925)
 * Expresso 985283788         0.50     —        —        (3rd of 3)
 * ------------------------------------------------------------
 * total (6 entries)          10.50    124.39   349.49   won 473.88, net +463.38
 * ROI% = 463.38 / 10.50 × 100 = 4413.142857… → 4413.14
 * </pre>
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TournamentStatsCalculatorTest {

    private static final Path WINAMAX_DIR = Paths.get("src", "main", "resources", "hand-history", "winamax");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void storagePaths(DynamicPropertyRegistry registry) {
        String suffix = UUID.randomUUID().toString();
        registry.add("app.storage.duckdb-path", () -> tempDir.resolve("test-" + suffix + ".duckdb").toString());
        registry.add("app.storage.sqlite-path", () -> tempDir.resolve("test-" + suffix + ".sqlite").toString());
    }

    @Autowired
    private HandImportService importService;

    @Autowired
    private TournamentStatsCalculator calculator;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    @Qualifier("duckdb")
    private JdbcTemplate duckDb;

    private void importAllRealSummaries() throws IOException {
        List<Path> files = new ArrayList<>();
        for (String dir : List.of("mtt", "expresso")) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(WINAMAX_DIR.resolve(dir), "*_summary.txt")) {
                stream.forEach(files::add);
            }
        }
        for (Path file : files) {
            importService.importTournamentSummaries(WinamaxTournamentSummaryParser.parseFile(file),
                    RoomDetector.WINAMAX_TOURNAMENT_SUMMARY, file.toString());
        }
    }

    private long heroId() {
        return duckDb.queryForObject("SELECT player_id FROM players WHERE is_hero = TRUE", Long.class);
    }

    @Test
    void computesExactRoiFromTheSixRealSummaryEntries() throws IOException {
        importAllRealSummaries();

        List<TournamentRoi> result = calculator.roiByCurrency(heroId());

        assertThat(result).hasSize(1);
        TournamentRoi roi = result.get(0);
        assertThat(roi.currency()).isEqualTo("€");
        assertThat(roi.entries()).isEqualTo(6);
        assertThat(roi.buyInTotal()).isEqualByComparingTo("10.50");
        assertThat(roi.cashWon()).isEqualByComparingTo("124.39");
        assertThat(roi.bountyWon()).isEqualByComparingTo("349.49");
        assertThat(roi.totalWon()).isEqualByComparingTo("473.88");
        assertThat(roi.netResult()).isEqualByComparingTo("463.38");
        assertThat(roi.roi()).isEqualByComparingTo("4413.14");
    }

    @Test
    void neverMixesCurrencies() throws IOException {
        importAllRealSummaries();
        // A hand-made $ entry (no real non-€ sample exists yet): it must form its own group.
        duckDb.update("""
                INSERT INTO tournament_results (tournament_id, player_id, entry_number, tournament_name,
                    buy_in_raw, buy_in_total, amount_won)
                VALUES ('1', ?, 1, 'Test', '$4.40 + $0.60', 5.00, 7.50)
                """, heroId());

        List<TournamentRoi> result = calculator.roiByCurrency(heroId());

        assertThat(result).extracting(TournamentRoi::currency).containsExactly("$", "€");
        TournamentRoi dollars = result.get(0);
        assertThat(dollars.entries()).isEqualTo(1);
        assertThat(dollars.roi()).isEqualByComparingTo("50.00"); // (7.50 - 5.00) / 5.00
        assertThat(result.get(1).roi()).isEqualByComparingTo("4413.14"); // € group untouched

        StatsQueryResponse body = rest.postForObject("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("ROI"), List.of(), 0),
                StatsQueryResponse.class);
        assertThat(body.warnings()).anySatisfy(w -> {
            assertThat(w.stat()).isEqualTo("ROI");
            assertThat(w.reason()).isEqualTo("MULTIPLE_CURRENCIES");
        });
        assertThat(body.rows()).allSatisfy(r -> assertThat(r.values()).doesNotContainKey("ROI"));
    }

    @Test
    void derivesCurrencyFromRawBuyIn() {
        assertThat(TournamentStatsCalculator.currencyOf("0.80€ + 1€ + 0.20€")).isEqualTo("€");
        assertThat(TournamentStatsCalculator.currencyOf("0.46€ + 0.04€")).isEqualTo("€");
        assertThat(TournamentStatsCalculator.currencyOf("$4.40 + $0.60")).isEqualTo("$");
        assertThat(TournamentStatsCalculator.currencyOf("0 + 0")).isEmpty();
    }

    @Test
    void statsEndpointReturnsRoiForHeroWithoutCashHands() throws IOException {
        importAllRealSummaries();

        ResponseEntity<StatsQueryResponse> response = rest.postForEntity("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("HANDS", "ROI"), List.of(), 0),
                StatsQueryResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        StatsQueryResponse body = response.getBody();
        assertThat(body.rows()).hasSize(1);
        StatsQueryResponse.StatRowDto row = body.rows().get(0);
        assertThat(row.breakdownKey()).isNull();
        assertThat(row.sampleSize()).isZero(); // still "cash hands" — Hero has none here
        assertThat(new BigDecimal(row.values().get("ROI").toString())).isEqualByComparingTo("4413.14");
        assertThat(body.warnings()).noneSatisfy(w -> assertThat(w.stat()).isEqualTo("ROI"));

        StatsQueryResponse byPosition = rest.postForObject("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("ROI"), List.of("POSITION"), 0),
                StatsQueryResponse.class);
        assertThat(byPosition.warnings()).anySatisfy(w -> {
            assertThat(w.stat()).isEqualTo("ROI");
            assertThat(w.reason()).isEqualTo("NOT_APPLICABLE_TO_BREAKDOWN");
        });
    }
}
