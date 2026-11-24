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
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.pokeranalytics.analytics.BreakdownDimension;
import com.pokeranalytics.analytics.CashStatsCalculator;
import com.pokeranalytics.analytics.CashStatsRow;
import com.pokeranalytics.api.dto.FileImportResult;
import com.pokeranalytics.api.dto.ImportRequest;
import com.pokeranalytics.api.dto.ImportResponse;
import com.pokeranalytics.hands.HandListFilter;
import com.pokeranalytics.hands.HandsQueryService;
import com.pokeranalytics.importing.model.HandFormat;
import com.pokeranalytics.importing.model.ParsedHand;
import com.pokeranalytics.importing.parser.RoomDetector;
import com.pokeranalytics.importing.parser.pokerstars.PokerStarsParser;
import com.pokeranalytics.importing.parser.winamax.WinamaxTournamentParser;
import com.pokeranalytics.importing.parser.winamax.WinamaxTournamentSummaryParser;
import com.pokeranalytics.players.PlayersQueryService;

/**
 * Import Engine round trip for Winamax tournaments, against the real sample files in
 * {@code src/main/resources/hand-history/winamax/{mtt,expresso}} (the same ones
 * {@code WinamaxTournamentParserRealDataTest}/{@code WinamaxTournamentSummaryParserRealDataTest}
 * validate structurally): MTT and Expresso hands into {@code hands}/{@code seats}/... with
 * {@code format} TOURNAMENT/EXPRESSO, summaries into {@code tournament_results}, and — the point of
 * keeping both formats in the same tables — proof that none of it leaks into Hero's cash stats or
 * cash lists.
 *
 * <p>The Expresso summary in the folder (tournament 985283788) is a different Expresso from the
 * Expresso hand history (985289970) — real sample data, not a mismatch to fix; each is checked on
 * its own.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class WinamaxTournamentImportTest {

    private static final Path WINAMAX_DIR = Paths.get("src", "main", "resources", "hand-history", "winamax");
    private static final Path MTT_DIR = WINAMAX_DIR.resolve("mtt");
    private static final Path EXPRESSO_DIR = WINAMAX_DIR.resolve("expresso");
    private static final Path POKERSTARS_CASH_DIR =
            Paths.get("src", "main", "resources", "hand-history", "poker-stars", "cash");

    /** Hand counts per real hand-history file (also asserted by the parser's own test, indirectly). */
    private static final Map<String, Integer> HANDS_PER_FILE = Map.of(
            "20250911_TRIDENT SPACE KO(975836438)_real_holdem_no-limit.txt", 20,
            "20250912_ROTATION(976530875)_real_holdem_no-limit.txt", 15,
            "20250912_SPACE KO(976529424)_real_holdem_no-limit.txt", 20,
            "20260519_QUARK(1098224169)_real_holdem_no-limit.txt", 414,
            "20250904_Expresso(985289970)_real_holdem_no-limit.txt", 13);
    private static final int TOTAL_TOURNAMENT_HANDS = 482;
    /** TRIDENT and ROTATION each hold two entries (late-registration re-entries), QUARK and Expresso one. */
    private static final int TOTAL_SUMMARY_ENTRIES = 6;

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
    private CashStatsCalculator cashStats;

    @Autowired
    private HandsQueryService handsQuery;

    @Autowired
    private PlayersQueryService playersQuery;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    @Qualifier("duckdb")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("sqlite")
    private JdbcTemplate sqlite;

    private static List<Path> files(Path dir, boolean summaries) throws IOException {
        List<Path> result = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path file : stream) {
                if (file.getFileName().toString().endsWith("_summary.txt") == summaries) {
                    result.add(file);
                }
            }
        }
        return result;
    }

    private static List<Path> allTournamentHandFiles() throws IOException {
        List<Path> all = new ArrayList<>(files(MTT_DIR, false));
        all.addAll(files(EXPRESSO_DIR, false));
        return all;
    }

    private static List<Path> allSummaryFiles() throws IOException {
        List<Path> all = new ArrayList<>(files(MTT_DIR, true));
        all.addAll(files(EXPRESSO_DIR, true));
        return all;
    }

    private int importAllTournamentHands() throws IOException {
        int imported = 0;
        for (Path file : allTournamentHandFiles()) {
            List<ParsedHand> hands = WinamaxTournamentParser.parseFile(file);
            ImportResult result = importService.importHands(hands, RoomDetector.WINAMAX_TOURNAMENT, file.toString());
            assertThat(result.handsFailed()).as("failed hands in %s", file).isZero();
            assertThat(result.handsSkipped()).as("skipped hands in %s", file).isZero();
            assertThat(result.handsImported()).as("imported hands in %s", file)
                    .isEqualTo(HANDS_PER_FILE.get(file.getFileName().toString()));
            imported += result.handsImported();
        }
        return imported;
    }

    private int importAllSummaries() throws IOException {
        int imported = 0;
        for (Path file : allSummaryFiles()) {
            SummaryImportResult result = importService.importTournamentSummaries(
                    WinamaxTournamentSummaryParser.parseFile(file), RoomDetector.WINAMAX_TOURNAMENT_SUMMARY, file.toString());
            assertThat(result.summariesFailed()).isZero();
            assertThat(result.status()).isEqualTo("success");
            imported += result.summariesImported();
        }
        return imported;
    }

    private long heroId() {
        return duckDb.queryForObject("SELECT player_id FROM players WHERE is_hero = TRUE", Long.class);
    }

    @Test
    void importsEveryRealTournamentAndExpressoHand() throws IOException {
        assertThat(importAllTournamentHands()).isEqualTo(TOTAL_TOURNAMENT_HANDS);

        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM hands WHERE format = CAST('TOURNAMENT' AS hand_format_t)", Integer.class))
                .isEqualTo(TOTAL_TOURNAMENT_HANDS - 13);
        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM hands WHERE format = CAST('EXPRESSO' AS hand_format_t)", Integer.class))
                .isEqualTo(13);
        assertThat(duckDb.queryForList("SELECT DISTINCT tournament_id FROM hands ORDER BY 1", String.class))
                .containsExactly("1098224169", "975836438", "976529424", "976530875", "985289970");
        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM hands WHERE currency <> 'CHIPS' OR tournament_id IS NULL OR tournament_level IS NULL",
                Integer.class)).isZero();
        assertThat(duckDb.queryForObject("SELECT count(*) FROM seats WHERE stack_currency <> 'CHIPS'", Integer.class))
                .isZero();
        // Two different nicknames are Hero across these files (Zyglox; daniirey300 in QUARK) — both
        // resolve to the single reserved Hero row, never an opponent row.
        assertThat(duckDb.queryForObject("SELECT count(*) FROM players WHERE is_hero = TRUE", Integer.class)).isEqualTo(1);
        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM players WHERE nickname IN ('Zyglox', 'daniirey300')", Integer.class)).isZero();

        // Chips are conserved in every hand: no rake in a tournament, so net results sum to zero.
        List<String> violations = duckDb.queryForList("""
                SELECT h.external_hand_id || ': ' || CAST(sum(hnr.net_result) AS VARCHAR)
                FROM hand_net_results hnr JOIN hands h ON h.hand_id = hnr.hand_id
                GROUP BY h.external_hand_id
                HAVING sum(hnr.net_result) <> 0
                """, String.class);
        assertThat(violations).isEmpty();

        Integer historyRows = sqlite.queryForObject(
                "SELECT count(*) FROM import_history WHERE room = 'WinamaxTournament' AND status = 'success'", Integer.class);
        assertThat(historyRows).isEqualTo(HANDS_PER_FILE.size());
    }

    @Test
    void persistsTournamentIdLevelAnteBountyAndPositions() throws IOException {
        importAllTournamentHands();

        // First TRIDENT hand: 3-handed, ante 3, blinds 10/20, every seat with a real-money bounty.
        Map<String, Object> mtt = duckDb.queryForMap(
                "SELECT * FROM hands WHERE external_hand_id = ?", "4191185587455131822-22-1757625647");
        assertThat(mtt.get("format")).hasToString("TOURNAMENT");
        assertThat(mtt.get("tournament_id")).isEqualTo("975836438");
        assertThat(((Number) mtt.get("tournament_level")).intValue()).isEqualTo(1);
        assertThat((BigDecimal) mtt.get("ante")).isEqualByComparingTo("3");
        assertThat((BigDecimal) mtt.get("small_blind")).isEqualByComparingTo("10");
        assertThat((BigDecimal) mtt.get("big_blind")).isEqualByComparingTo("20");
        assertThat(mtt.get("currency")).isEqualTo("CHIPS");
        long mttHandId = ((Number) mtt.get("hand_id")).longValue();

        Map<String, Object> heroSeat = duckDb.queryForMap(
                "SELECT * FROM seats WHERE hand_id = ? AND player_id = ?", mttHandId, heroId());
        assertThat(((Number) heroSeat.get("seat_number")).intValue()).isEqualTo(3);
        assertThat((BigDecimal) heroSeat.get("bounty")).isEqualByComparingTo("1");
        assertThat((BigDecimal) heroSeat.get("starting_stack")).isEqualByComparingTo("500");
        assertThat(heroSeat.get("position")).hasToString("BB"); // button seat 1 -> SB 2 -> BB 3
        assertThat((BigDecimal) heroSeat.get("effective_bb")).isEqualByComparingTo("25");
        BigDecimal bigStackBounty = duckDb.queryForObject("""
                SELECT s.bounty FROM seats s JOIN players p ON p.player_id = s.player_id
                WHERE s.hand_id = ? AND p.nickname = 'Nobletmeg'
                """, BigDecimal.class, mttHandId);
        assertThat(bigStackBounty).isEqualByComparingTo("1.70");
        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM actions WHERE hand_id = ? AND action_type = CAST('POST_ANTE' AS action_type_t)",
                Integer.class, mttHandId)).isEqualTo(3);

        // A 6-max ROTATION hand: every 6-handed seat gets one of the six 6-max positions.
        long sixMaxHand = duckDb.queryForObject("""
                SELECT h.hand_id FROM hands h WHERE h.tournament_id = '976530875'
                  AND (SELECT count(*) FROM seats s WHERE s.hand_id = h.hand_id) = 6
                ORDER BY h.hand_id LIMIT 1
                """, Long.class);
        assertThat(duckDb.queryForList("SELECT CAST(position AS VARCHAR) FROM seats WHERE hand_id = ? ORDER BY 1",
                String.class, sixMaxHand)).containsExactly("BB", "BTN", "CO", "HJ", "SB", "UTG");

        // Dead button: seat 1 (the stated button) was just eliminated, so it isn't dealt in. Positions
        // anchor on the small blind (seat 2); the seat before it (6) acts as the button.
        long deadButtonHand = duckDb.queryForObject(
                "SELECT hand_id FROM hands WHERE external_hand_id = ?", Long.class, "4194168171659264024-19-1757680640");
        assertThat(duckDb.queryForList(
                "SELECT CAST(position AS VARCHAR) FROM seats WHERE hand_id = ? ORDER BY seat_number",
                String.class, deadButtonHand)).containsExactly("SB", "BB", "UTG", "CO", "BTN");

        // First Expresso hand: 3-max, no ante, no bounties.
        Map<String, Object> expresso = duckDb.queryForMap(
                "SELECT * FROM hands WHERE external_hand_id = ?", "4231788198226821121-1-1757014688");
        assertThat(expresso.get("format")).hasToString("EXPRESSO");
        assertThat(expresso.get("tournament_id")).isEqualTo("985289970");
        assertThat(expresso.get("ante")).isNull();
        long expressoHandId = ((Number) expresso.get("hand_id")).longValue();
        assertThat(duckDb.queryForObject("SELECT count(*) FROM seats WHERE hand_id = ? AND bounty IS NOT NULL",
                Integer.class, expressoHandId)).isZero();
        assertThat(duckDb.queryForList("SELECT CAST(position AS VARCHAR) FROM seats WHERE hand_id = ? ORDER BY seat_number",
                String.class, expressoHandId)).containsExactly("BTN", "SB", "BB");
    }

    @Test
    void tournamentHandWithoutTournamentIdIsStillSkipped() throws IOException {
        // Stand-in for every other room's tournament format (e.g. PokerStars), whose parser doesn't
        // extract a tournament id: recognized, counted as skipped, never persisted.
        List<ParsedHand> hands = WinamaxTournamentParser.parseFile(
                EXPRESSO_DIR.resolve("20250904_Expresso(985289970)_real_holdem_no-limit.txt"));
        hands.forEach(h -> h.tournamentId = null);

        ImportResult result = importService.importHands(hands, "Test", "in-memory");

        assertThat(result.handsSkipped()).isEqualTo(hands.size());
        assertThat(result.handsImported()).isZero();
        assertThat(result.status()).isEqualTo("partial");
        assertThat(duckDb.queryForObject("SELECT count(*) FROM hands", Integer.class)).isZero();
    }

    @Test
    void upsertsHeroTournamentResultsFromSummaries() throws IOException {
        importAllTournamentHands();
        assertThat(importAllSummaries()).isEqualTo(TOTAL_SUMMARY_ENTRIES);
        assertThat(importAllSummaries()).isEqualTo(TOTAL_SUMMARY_ENTRIES); // re-import: replaces, not duplicates

        assertThat(duckDb.queryForObject("SELECT count(*) FROM tournament_results", Integer.class))
                .isEqualTo(TOTAL_SUMMARY_ENTRIES);
        assertThat(duckDb.queryForObject("SELECT count(*) FROM tournament_results WHERE player_id <> ?",
                Integer.class, heroId())).isZero();

        // QUARK — 1st of 925, cashed plus bounties.
        Map<String, Object> quark = duckDb.queryForMap(
                "SELECT * FROM tournament_results WHERE tournament_id = '1098224169'");
        assertThat(quark.get("tournament_name")).isEqualTo("QUARK");
        assertThat(((Number) quark.get("entry_number")).intValue()).isEqualTo(1);
        assertThat(((Number) quark.get("finish_place")).intValue()).isEqualTo(1);
        assertThat((BigDecimal) quark.get("amount_won")).isEqualByComparingTo("124.39");
        assertThat((BigDecimal) quark.get("bounty_won")).isEqualByComparingTo("349.49");
        assertThat((BigDecimal) quark.get("buy_in_total")).isEqualByComparingTo("2.00");
        assertThat(quark.get("buy_in_raw")).isEqualTo("0.80€ + 1€ + 0.20€");
        assertThat((BigDecimal) quark.get("prizepool")).isEqualByComparingTo("933.60");
        assertThat(((Number) quark.get("registered_players")).intValue()).isEqualTo(925);
        assertThat(quark.get("type")).isEqualTo("knockout");

        // TRIDENT SPACE KO — two entries (re-entry), neither cashed: amount/bounty stay NULL.
        List<Map<String, Object>> trident = duckDb.queryForList(
                "SELECT * FROM tournament_results WHERE tournament_id = '975836438' ORDER BY entry_number");
        assertThat(trident).hasSize(2);
        assertThat(((Number) trident.get(0).get("finish_place")).intValue()).isEqualTo(1091);
        assertThat(((Number) trident.get(1).get("finish_place")).intValue()).isEqualTo(1081);
        assertThat(trident).allSatisfy(row -> {
            assertThat(row.get("amount_won")).isNull();
            assertThat(row.get("bounty_won")).isNull();
            assertThat((BigDecimal) row.get("buy_in_total")).isEqualByComparingTo("2.00");
            assertThat(row.get("title_suffix")).isEqualTo("Late Registration");
        });

        // The folder's Expresso summary (985283788) has no hand history of its own — imported anyway.
        Map<String, Object> expresso = duckDb.queryForMap(
                "SELECT * FROM tournament_results WHERE tournament_id = '985283788'");
        assertThat(((Number) expresso.get("finish_place")).intValue()).isEqualTo(3);
        assertThat((BigDecimal) expresso.get("buy_in_total")).isEqualByComparingTo("0.50");
        assertThat(expresso.get("mode")).isEqualTo("sng");

        // Summaries join to their hands by tournament id (Expresso 985283788 has no hands, see above).
        assertThat(duckDb.queryForList("""
                SELECT DISTINCT tr.tournament_id FROM tournament_results tr
                JOIN hands h ON h.tournament_id = tr.tournament_id ORDER BY 1
                """, String.class)).containsExactly("1098224169", "975836438", "976530875");

        Integer summaryHistory = sqlite.queryForObject("""
                SELECT count(*) FROM import_history
                WHERE room = 'WinamaxTournamentSummary' AND hand_count = 0 AND status = 'success'
                """, Integer.class);
        assertThat(summaryHistory).isEqualTo(2 * allSummaryFiles().size());
    }

    @Test
    void importingTournamentsLeavesHeroCashStatsAndListsUnchanged() throws IOException {
        List<ParsedHand> cashHands = new ArrayList<>();
        for (Path file : files(POKERSTARS_CASH_DIR, false)) {
            cashHands.addAll(PokerStarsParser.parseFile(file));
        }
        importService.importHands(cashHands, "PokerStars", POKERSTARS_CASH_DIR.toString());
        long hero = heroId();
        HandListFilter noFilter = new HandListFilter(null, null, null, null, null, null, null, null);

        List<CashStatsRow> statsBefore = cashStats.computeBreakdown(hero, BreakdownDimension.NONE, 0);
        List<CashStatsRow> byPositionBefore = cashStats.computeBreakdown(hero, BreakdownDimension.POSITION, 0);
        List<CashStatsRow> byRoomBefore = cashStats.computeBreakdown(hero, BreakdownDimension.ROOM, 0);
        long handListBefore = handsQuery.list(noFilter, 1, 50, "DESC").total();
        long playerListBefore = playersQuery.list(null, 0, 1, 200).total();
        assertThat(statsBefore.get(0).stats().hands()).isEqualTo(cashHands.size());

        importAllTournamentHands();
        importAllSummaries();
        assertThat(heroId()).isEqualTo(hero); // same reserved Hero row reused

        assertThat(cashStats.computeBreakdown(hero, BreakdownDimension.NONE, 0)).isEqualTo(statsBefore);
        assertThat(cashStats.computeBreakdown(hero, BreakdownDimension.POSITION, 0)).isEqualTo(byPositionBefore);
        assertThat(cashStats.computeBreakdown(hero, BreakdownDimension.ROOM, 0)).isEqualTo(byRoomBefore);
        assertThat(handsQuery.list(noFilter, 1, 50, "DESC").total()).isEqualTo(handListBefore);
        assertThat(playersQuery.list(null, 0, 1, 200).total()).isEqualTo(playerListBefore);
        // Sanity: the tournament hands really are in the same tables.
        assertThat(duckDb.queryForObject("SELECT count(*) FROM hands", Integer.class))
                .isEqualTo(cashHands.size() + TOTAL_TOURNAMENT_HANDS);
    }

    @Test
    void importEndpointRoutesTournamentHandsAndSummaries() throws IOException {
        List<String> paths = new ArrayList<>();
        allTournamentHandFiles().forEach(p -> paths.add(p.toAbsolutePath().toString()));
        allSummaryFiles().forEach(p -> paths.add(p.toAbsolutePath().toString()));

        ResponseEntity<ImportResponse> response = rest.postForEntity(
                "/api/v1/imports", new ImportRequest(paths), ImportResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ImportResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("success");
        assertThat(body.results().stream().mapToInt(FileImportResult::handsImported).sum())
                .isEqualTo(TOTAL_TOURNAMENT_HANDS);
        assertThat(body.results().stream().mapToInt(FileImportResult::summariesImported).sum())
                .isEqualTo(TOTAL_SUMMARY_ENTRIES);
        assertThat(body.results()).filteredOn(r -> r.filePath().endsWith("_summary.txt")).allSatisfy(r -> {
            assertThat(r.handsImported()).isZero();
            assertThat(r.summariesImported()).isPositive();
        });
        assertThat(duckDb.queryForObject(
                "SELECT count(*) FROM hands WHERE format <> CAST('CASH' AS hand_format_t)", Integer.class))
                .isEqualTo(TOTAL_TOURNAMENT_HANDS);
    }

    @Test
    void tournamentHandFormatsAreTheParsersOwn() throws IOException {
        // Guards the HANDS_PER_FILE table above against silently drifting from the real files.
        int total = 0;
        for (Path file : allTournamentHandFiles()) {
            List<ParsedHand> hands = WinamaxTournamentParser.parseFile(file);
            assertThat(hands).hasSize(HANDS_PER_FILE.get(file.getFileName().toString()));
            assertThat(hands).allSatisfy(h -> assertThat(h.format).isIn(HandFormat.TOURNAMENT, HandFormat.EXPRESSO));
            total += hands.size();
        }
        assertThat(total).isEqualTo(TOTAL_TOURNAMENT_HANDS);
    }
}
