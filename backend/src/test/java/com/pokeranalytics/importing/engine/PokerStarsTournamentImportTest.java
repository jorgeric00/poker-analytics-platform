package com.pokeranalytics.importing.engine;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.pokeranalytics.analytics.BreakdownDimension;
import com.pokeranalytics.analytics.CashStatsCalculator;
import com.pokeranalytics.analytics.CashStatsRow;
import com.pokeranalytics.importing.model.ParsedHand;
import com.pokeranalytics.importing.parser.pokerstars.PokerStarsParser;

/**
 * PokerStars tournament hands into the DB (2026-11-24). Validation is still only against the two
 * public sample hands {@code PokerStarsTournamentPublicSampleTest} uses (Wikipedia's "Hand history"
 * article) — no real PokerStars tournament hand of the user's exists yet (ADR-007's tier). PokerStars
 * exports no tournament-summary document, so these tournaments get no {@code tournament_results} row
 * (and no ROI) — see docs/11-development-tracking.md.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class PokerStarsTournamentImportTest {

    private static final Path TOURNAMENT_DIR =
            Paths.get("src", "test", "resources", "hand-history", "pokerstars", "Tournament");
    private static final Path CASH_DIR = Paths.get("src", "main", "resources", "hand-history", "poker-stars", "cash");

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
    private CashStatsCalculator cashStats;

    @Autowired
    @Qualifier("duckdb")
    private JdbcTemplate duckDb;

    private ImportResult importTournamentSamples() throws IOException {
        List<ParsedHand> hands = new ArrayList<>();
        hands.addAll(PokerStarsParser.parseFile(TOURNAMENT_DIR.resolve("KnockoutWithBountyAndFinish.txt")));
        hands.addAll(PokerStarsParser.parseFile(TOURNAMENT_DIR.resolve("MultiWayAllInWithSidePots.txt")));
        return importService.importHands(hands, "PokerStars", TOURNAMENT_DIR.toString());
    }

    @Test
    void importsBothPublicTournamentSamplesWithTournamentIdLevelAndAnte() throws IOException {
        ImportResult result = importTournamentSamples();

        assertThat(result.handsImported()).isEqualTo(2);
        assertThat(result.handsSkipped()).isZero();
        assertThat(result.handsFailed()).isZero();

        Map<String, Object> knockout = duckDb.queryForMap(
                "SELECT * FROM hands WHERE room = CAST('POKERSTARS' AS room_t) AND external_hand_id = '156605842579'");
        assertThat(knockout.get("format")).hasToString("TOURNAMENT");
        assertThat(knockout.get("tournament_id")).isEqualTo("1618015625");
        assertThat(((Number) knockout.get("tournament_level")).intValue()).isEqualTo(18); // Level XVIII
        assertThat((BigDecimal) knockout.get("ante")).isEqualByComparingTo("90");
        assertThat((BigDecimal) knockout.get("big_blind")).isEqualByComparingTo("600");
        assertThat(knockout.get("currency")).isEqualTo("CHIPS");

        Map<String, Object> older = duckDb.queryForMap(
                "SELECT * FROM hands WHERE room = CAST('POKERSTARS' AS room_t) AND external_hand_id = '27738502010'");
        assertThat(older.get("tournament_id")).isEqualTo("160417133");
        assertThat(((Number) older.get("tournament_level")).intValue()).isEqualTo(15); // Level XV
        assertThat((BigDecimal) older.get("ante")).isEqualByComparingTo("60");

        assertThat(duckDb.queryForObject("SELECT count(*) FROM seats WHERE stack_currency <> 'CHIPS'", Integer.class))
                .isZero();
        // Chips are conserved: "Rake 0" in both, so net results sum to zero in each hand.
        assertThat(duckDb.queryForList("""
                SELECT hand_id FROM hand_net_results GROUP BY hand_id HAVING sum(net_result) <> 0
                """, Long.class)).isEmpty();
        // No summary document on PokerStars: no tournament_results row, hence no ROI for these.
        assertThat(duckDb.queryForObject("SELECT count(*) FROM tournament_results", Integer.class)).isZero();
    }

    @Test
    void importingTournamentsLeavesHeroCashStatsUnchanged() throws IOException {
        List<ParsedHand> cash = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(CASH_DIR, "*.txt")) {
            for (Path file : files) {
                cash.addAll(PokerStarsParser.parseFile(file));
            }
        }
        ImportResult cashResult = importService.importHands(cash, "PokerStars", CASH_DIR.toString());
        assertThat(cashResult.handsSkipped()).isZero(); // PokerStars cash unaffected by the change
        long hero = duckDb.queryForObject("SELECT player_id FROM players WHERE is_hero = TRUE", Long.class);
        List<CashStatsRow> before = cashStats.computeBreakdown(hero, BreakdownDimension.NONE, 0);
        List<CashStatsRow> byPositionBefore = cashStats.computeBreakdown(hero, BreakdownDimension.POSITION, 0);

        importTournamentSamples();

        // The knockout sample's dealt-to player ("Hero") is Hero too (no PokerStars nickname list).
        assertThat(duckDb.queryForObject("""
                SELECT count(*) FROM seats s JOIN hands h ON h.hand_id = s.hand_id
                WHERE h.external_hand_id = '156605842579' AND s.player_id = ?
                """, Integer.class, hero)).isEqualTo(1);
        assertThat(cashStats.computeBreakdown(hero, BreakdownDimension.NONE, 0)).isEqualTo(before);
        assertThat(cashStats.computeBreakdown(hero, BreakdownDimension.POSITION, 0)).isEqualTo(byPositionBefore);
    }
}
