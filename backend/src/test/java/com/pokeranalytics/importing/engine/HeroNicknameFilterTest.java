package com.pokeranalytics.importing.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.pokeranalytics.analytics.TournamentStatsCalculator;
import com.pokeranalytics.analytics.TournamentStatsCalculator.TournamentRoi;
import com.pokeranalytics.api.dto.FileImportResult;
import com.pokeranalytics.api.dto.ImportRequest;
import com.pokeranalytics.api.dto.ImportResponse;
import com.pokeranalytics.api.dto.ScopeDto;
import com.pokeranalytics.api.dto.StatsQueryRequest;
import com.pokeranalytics.api.dto.StatsQueryResponse;

/**
 * Hero is only the user's own configured nickname (application.yml: {@code app.hero.nicknames.winamax
 * = Zyglox}, the real config — no override here). QUARK's files belong to a friend (daniirey300):
 * their summary must be skipped, and their hands stored with daniirey300 as an ordinary opponent.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class HeroNicknameFilterTest {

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
    private TestRestTemplate rest;

    @Autowired
    private TournamentStatsCalculator tournamentStats;

    @Autowired
    @Qualifier("duckdb")
    private JdbcTemplate duckDb;

    private ImportResponse importEveryWinamaxTournamentFile() throws IOException {
        List<String> paths = new ArrayList<>();
        for (String dir : List.of("mtt", "expresso")) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(WINAMAX_DIR.resolve(dir), "*.txt")) {
                stream.forEach(p -> paths.add(p.toAbsolutePath().toString()));
            }
        }
        return rest.postForObject("/api/v1/imports", new ImportRequest(paths), ImportResponse.class);
    }

    private static FileImportResult resultFor(ImportResponse response, String fileNameSuffix) {
        return response.results().stream().filter(r -> r.filePath().endsWith(fileNameSuffix)).findFirst().orElseThrow();
    }

    @Test
    void friendsSummaryIsSkippedAndHisHandsAreOpponentHands() throws IOException {
        ImportResponse response = importEveryWinamaxTournamentFile();

        assertThat(response.status()).isEqualTo("partial");
        FileImportResult quarkSummary = resultFor(response, "QUARK(1098224169)_real_holdem_no-limit_summary.txt");
        assertThat(quarkSummary.summariesImported()).isZero();
        assertThat(quarkSummary.summariesSkipped()).isEqualTo(1);
        assertThat(quarkSummary.status()).isEqualTo("partial");
        assertThat(quarkSummary.warnings()).singleElement().asString()
                .contains("daniirey300").contains("not a configured Hero nickname");

        // QUARK's hands are still imported, all 414, but nobody in them is Hero.
        FileImportResult quarkHands = resultFor(response, "QUARK(1098224169)_real_holdem_no-limit.txt");
        assertThat(quarkHands.handsImported()).isEqualTo(414);
        assertThat(quarkHands.warnings()).singleElement().asString().startsWith("414 hand(s) dealt to 'daniirey300'");
        long heroId = duckDb.queryForObject("SELECT player_id FROM players WHERE is_hero = TRUE", Long.class);
        assertThat(duckDb.queryForObject("""
                SELECT count(*) FROM seats s JOIN hands h ON h.hand_id = s.hand_id
                WHERE h.tournament_id = '1098224169' AND s.player_id = ?
                """, Integer.class, heroId)).isZero();
        assertThat(duckDb.queryForObject(
                "SELECT is_hero FROM players WHERE nickname = 'daniirey300'", Boolean.class)).isFalse();
        // Zyglox's own files are unaffected: Hero sits in all 68 of his tournament hands.
        assertThat(duckDb.queryForObject("SELECT count(*) FROM seats WHERE player_id = ?", Integer.class, heroId))
                .isEqualTo(20 + 15 + 20 + 13);
        assertThat(duckDb.queryForObject("SELECT count(*) FROM players WHERE nickname = 'Zyglox'", Integer.class))
                .isZero();

        // ROI with the real config: Zyglox's 5 entries (TRIDENT ×2, ROTATION ×2, Expresso), none cashed.
        List<TournamentRoi> roi = tournamentStats.roiByCurrency(heroId);
        assertThat(roi).singleElement().satisfies(r -> {
            assertThat(r.entries()).isEqualTo(5);
            assertThat(r.buyInTotal()).isEqualByComparingTo("8.50");
            assertThat(r.totalWon()).isEqualByComparingTo("0");
            assertThat(r.netResult()).isEqualByComparingTo("-8.50");
            assertThat(r.roi()).isEqualByComparingTo("-100.00");
        });

        // Bubble Factor: Zyglox never got near the money (TRIDENT/ROTATION busted early, Expresso is
        // excluded, SPACE KO has no summary) — no decision, so NO_SAMPLE rather than a number.
        assertThat(tournamentStats.bubbleFactor(heroId).decisions()).isEmpty();
        StatsQueryResponse stats = rest.postForObject("/api/v1/stats/query",
                new StatsQueryRequest(new ScopeDto("HERO", null), List.of("ROI", "BUBBLE_FACTOR"), List.of(), 0),
                StatsQueryResponse.class);
        assertThat(new java.math.BigDecimal(stats.rows().get(0).values().get("ROI").toString()))
                .isEqualByComparingTo("-100");
        assertThat(stats.warnings()).anySatisfy(w -> {
            assertThat(w.stat()).isEqualTo("BUBBLE_FACTOR");
            assertThat(w.reason()).isEqualTo("NO_SAMPLE");
        });
    }
}
