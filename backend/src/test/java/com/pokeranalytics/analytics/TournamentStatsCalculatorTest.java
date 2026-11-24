package com.pokeranalytics.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import com.pokeranalytics.importing.parser.winamax.WinamaxTournamentParser;
import com.pokeranalytics.importing.parser.winamax.WinamaxTournamentSummaryParser;

/**
 * ROI% and Bubble Factor (docs/07-analytics-engine.md). ROI against the six real Winamax summary entries in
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
        // QUARK is a friend's tournament (Hero daniirey300 there); the app's real config only has
        // Zyglox (see HeroNicknameFilterTest). Both are Hero here, to keep QUARK as a fixture.
        registry.add("app.hero.nicknames.winamax", () -> "Zyglox,daniirey300");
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

    private void importAllRealTournamentHands() throws IOException {
        for (String dir : List.of("mtt", "expresso")) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(WINAMAX_DIR.resolve(dir), "*.txt")) {
                for (Path file : stream) {
                    if (!file.getFileName().toString().endsWith("_summary.txt")) {
                        importService.importHands(WinamaxTournamentParser.parseFile(file),
                                RoomDetector.WINAMAX_TOURNAMENT, file.toString());
                    }
                }
            }
        }
    }

    @Test
    void computesBubbleFactorFromRealTournamentHands() throws IOException {
        importAllRealSummaries();
        importAllRealTournamentHands();

        TournamentStatsCalculator.BubbleFactorStats bf = calculator.bubbleFactor(heroId());

        // Only QUARK (138 paid of 925) ever gets near the money: TRIDENT/ROTATION busted far from it,
        // Expresso is excluded, SPACE KO has no summary. 9 preflop all-in confrontations there.
        assertThat(bf.decisions()).hasSize(9);
        assertThat(bf.decisions()).allSatisfy(d -> {
            assertThat(d.tournamentId()).isEqualTo("1098224169");
            assertThat(d.paidPlaces()).isEqualTo(138);
            assertThat(d.estimatedRemaining()).isLessThanOrEqualTo(165); // 1.2 × 138
            assertThat(d.bubbleFactor()).isGreaterThanOrEqualTo(1.0); // ICM never rewards risk here
        });
        assertThat(bf.mean()).isEqualByComparingTo("1.20");

        // Hand ...125-62 (final table, 4 left): Hero (10,857,378) calls lan1sta's and
        // tabou-Poker1's shoves; villain = the bigger one, tabou-Poker1 (3,537,966). Recomputed
        // independently from the hand text (stacks 6,925,752 / 10,857,378 / 3,537,966 / 2,018,904,
        // places 1-4 of the 138-paid curve, Malmuth-Harville): 1.096072.
        long finalTableHand = duckDb.queryForObject("SELECT hand_id FROM hands WHERE external_hand_id = ?",
                Long.class, "4716836889531777125-62-1779218109");
        assertThat(bf.decisions()).filteredOn(d -> d.handId() == finalTableHand).singleElement()
                .satisfies(d -> assertThat(d.bubbleFactor()).isCloseTo(1.096072, within(1e-6)));

        StatsQueryResponse body = rest.postForObject("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("BUBBLE_FACTOR"), List.of(), 0),
                StatsQueryResponse.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> value = (Map<String, Object>) body.rows().get(0).values().get("BUBBLE_FACTOR");
        assertThat(new BigDecimal(value.get("value").toString())).isEqualByComparingTo("1.20");
        assertThat(value.get("sampleSize")).isEqualTo(9);
        assertThat(value.get("approximate")).isEqualTo(true);
    }

    @Test
    void bubbleFactorHasNoSampleWithoutTournamentHands() throws IOException {
        importAllRealSummaries(); // summaries only: no hands to find all-in decisions in

        assertThat(calculator.bubbleFactor(heroId()).decisions()).isEmpty();
        StatsQueryResponse body = rest.postForObject("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("BUBBLE_FACTOR"), List.of(), 0),
                StatsQueryResponse.class);
        assertThat(body.warnings()).anySatisfy(w -> {
            assertThat(w.stat()).isEqualTo("BUBBLE_FACTOR");
            assertThat(w.reason()).isEqualTo("NO_SAMPLE");
        });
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
