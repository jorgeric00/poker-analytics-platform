package com.pokeranalytics.importing.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.pokeranalytics.importing.model.HandActionType;
import com.pokeranalytics.importing.model.HandFormat;
import com.pokeranalytics.importing.model.ParsedHand;
import com.pokeranalytics.importing.model.Seat;
import com.pokeranalytics.importing.model.SummarySeat;
import com.pokeranalytics.importing.model.TournamentSummary;

/**
 * Persists {@link ParsedHand}s into the DuckDB schema (docs/09-data-model.md) and logs the
 * import into SQLite's {@code import_history} (docs/08-storage-strategy.md's Update Strategy).
 *
 * <p><b>Cash games, every room</b> — extended from the original PokerStars-only slice once
 * every room's parser started populating {@code HandAction.player}/{@code amount} (see
 * {@link com.pokeranalytics.importing.model.HandAction}), which the {@code actions} table's
 * {@code NOT NULL} columns require. {@link #ROOM_ENUM_BY_SITE_NAME} maps each {@code
 * ParsedHand.siteName} a parser already sets to the DuckDB {@code room_t} enum value — a hand from
 * a room this map doesn't recognize is rejected up front with a clear message, rather than
 * surfacing as an opaque constraint-violation exception.
 *
 * <p><b>Tournaments: Winamax MTT and Expresso, PokerStars MTT/SNG.</b> A {@code TOURNAMENT}/{@code
 * EXPRESSO} hand is imported when its parser filled {@code ParsedHand.tournamentId} — {@code
 * WinamaxTournamentParser} and (since 2026-11-24) {@code PokerStarsParser}'s tournament branch do. It lands in the same tables as cash, with {@code hands.format}
 * telling them apart, {@code hands.currency}/{@code seats.stack_currency} = {@code "CHIPS"}
 * (every amount is tournament chips), and {@code tournament_id}/{@code tournament_level}/{@code
 * ante}/{@code seats.bounty} filled in. Every cash query filters {@code format = 'CASH'}, so these
 * hands never reach cash stats or lists. A tournament hand without a {@code tournamentId} (no
 * other room has a tournament parser today) would be recognized but skipped and counted in {@link
 * ImportResult#handsSkipped()} — not silently dropped. PokerStars has no summary document, so its
 * tournaments get hands but no {@code tournament_results} row.
 *
 * <p><b>Tournament summaries</b> ({@link #importTournamentSummaries}) — Winamax's separate
 * end-of-tournament document — go to {@code tournament_results}, Hero only (ADR-008), one row per
 * entry (re-entries included, see {@code V6__tournament_results_entry_number.sql}).
 */
@Service
public class HandImportService {

    private static final Logger log = LoggerFactory.getLogger(HandImportService.class);

    /** {@code ParsedHand.siteName} (each parser's own display name) -> {@code room_t} enum value. */
    private static final Map<String, String> ROOM_ENUM_BY_SITE_NAME = Map.of(
            "PokerStars", "POKERSTARS",
            "Winamax", "WINAMAX",
            "PartyPoker", "PARTYPOKER",
            "888", "POKER888",
            "iPoker", "IPOKER",
            "WinningPoker", "WINNINGPOKER");

    private final JdbcTemplate duckDb;
    private final JdbcTemplate sqlite;
    private final TransactionTemplate transactionTemplate;
    private final HeroIdentity heroes;

    /** Tournament summaries are a Winamax-only document (ADR-008): Hero nicknames are looked up there. */
    private static final String SUMMARY_SITE = "Winamax";

    public HandImportService(@Qualifier("duckdb") JdbcTemplate duckDb, @Qualifier("sqlite") JdbcTemplate sqlite,
            @Qualifier("duckdb") PlatformTransactionManager duckDbTransactionManager, HeroIdentity heroes) {
        this.duckDb = duckDb;
        this.sqlite = sqlite;
        this.heroes = heroes;
        // Programmatic, not @Transactional: this class calls importOneHand on itself in a loop,
        // and @Transactional only takes effect through Spring's proxy — a same-class call bypasses
        // it silently. TransactionTemplate sidesteps that self-invocation pitfall entirely.
        this.transactionTemplate = new TransactionTemplate(duckDbTransactionManager);
    }

    public ImportResult importHands(List<ParsedHand> hands, String room, String filePath) {
        PlayerResolver players = new PlayerResolver(duckDb);
        int imported = 0;
        int skipped = 0;
        int failed = 0;
        int unparsedLines = 0;
        Map<String, Integer> notHeroDealtTo = new java.util.TreeMap<>();

        for (ParsedHand hand : hands) {
            unparsedLines += hand.unparsedLines.size();
            if (!isImportable(hand)) {
                skipped++;
                continue;
            }
            try {
                importOneHand(hand, players);
                imported++;
                if (hand.heroName != null && !heroes.isHero(hand.siteName, hand.heroName)) {
                    notHeroDealtTo.merge(hand.heroName, 1, Integer::sum);
                }
            } catch (RuntimeException e) {
                log.warn("Failed to import hand #{}: {}", hand.handId, e.getMessage(), e);
                failed++;
            }
        }

        List<String> warnings = notHeroDealtTo.entrySet().stream()
                .map(e -> e.getValue() + " hand(s) dealt to '" + e.getKey() + "', which is not a configured Hero "
                        + "nickname (app.hero.nicknames): stored with that player as an opponent, not as Hero")
                .toList();
        ImportResult result = new ImportResult(imported, skipped, failed, unparsedLines, warnings);
        recordImportHistory(filePath, room, result);
        return result;
    }

    /** Cash always; a tournament hand only once its parser has tied it to a tournament id. */
    private static boolean isImportable(ParsedHand hand) {
        return hand.format == HandFormat.CASH || hand.tournamentId != null;
    }

    private void recordImportHistory(String filePath, String room, ImportResult result) {
        recordImportHistory(filePath, room, result.handsImported(), result.status(), result.unparsedLineCount());
    }

    private void recordImportHistory(String filePath, String room, int handCount, String status, int unparsedLineCount) {
        sqlite.update("""
                INSERT INTO import_history (file_path, room, hand_count, status, unparsed_line_count)
                VALUES (?, ?, ?, ?, ?)
                """,
                filePath, room, handCount, status, unparsedLineCount);
    }

    /**
     * Upserts Hero's {@code tournament_results} rows from one parsed Winamax summary file and logs
     * the file in {@code import_history} ({@code hand_count = 0}: a summary holds no hands; {@code
     * room} is the detected format id, e.g. {@code "WinamaxTournamentSummary"}).
     *
     * <p>Upsert = delete every existing row for {@code (tournament_id, Hero)}, then insert every
     * entry this file lists for that tournament, numbered 1..n in file order ({@code
     * entry_number}). Only summaries whose player is a Hero nickname ({@link HeroIdentity}) are
     * stored, as Hero ({@link PlayerResolver#resolveHero()}); any other player's (e.g. a friend's
     * file) are skipped, counted and reported in {@link SummaryImportResult#warnings()} —
     * {@code tournament_results} is Hero-only (ADR-008). {@code amount_won}/{@code bounty_won} stay {@code NULL} when the summary
     * has no such line (didn't cash / no bounty), mirroring {@link TournamentSummary}.
     */
    public SummaryImportResult importTournamentSummaries(List<TournamentSummary> summaries, String room, String filePath) {
        PlayerResolver players = new PlayerResolver(duckDb);
        int unparsedLines = summaries.stream().mapToInt(s -> s.unparsedLines.size()).sum();

        Map<String, List<TournamentSummary>> byTournament = new LinkedHashMap<>();
        int failed = 0;
        int skipped = 0;
        Map<String, Integer> notHero = new java.util.TreeMap<>();
        for (TournamentSummary summary : summaries) {
            if (!heroes.isHero(SUMMARY_SITE, summary.playerName)) {
                skipped++;
                notHero.merge(String.valueOf(summary.playerName), 1, Integer::sum);
                continue;
            }
            if (summary.tournamentId == null) {
                log.warn("Tournament summary without a tournament id in {}: {}", filePath, summary);
                failed++;
                continue;
            }
            byTournament.computeIfAbsent(summary.tournamentId, id -> new ArrayList<>()).add(summary);
        }

        int imported = 0;
        for (Map.Entry<String, List<TournamentSummary>> group : byTournament.entrySet()) {
            try {
                long heroId = players.resolveHero();
                // Two transactions, same reason as importOneHand: DuckDB rejects deleting and
                // re-inserting the same primary key inside one transaction.
                transactionTemplate.executeWithoutResult(status -> duckDb.update(
                        "DELETE FROM tournament_results WHERE tournament_id = ? AND player_id = ?",
                        group.getKey(), heroId));
                transactionTemplate.executeWithoutResult(status -> {
                    int entryNumber = 1;
                    for (TournamentSummary entry : group.getValue()) {
                        insertTournamentResult(entry, heroId, entryNumber++);
                    }
                });
                imported += group.getValue().size();
            } catch (RuntimeException e) {
                log.warn("Failed to import tournament summary {}: {}", group.getKey(), e.getMessage(), e);
                failed += group.getValue().size();
            }
        }

        List<String> warnings = notHero.entrySet().stream()
                .map(e -> e.getValue() + " summary entr" + (e.getValue() == 1 ? "y" : "ies") + " of '" + e.getKey()
                        + "' skipped: not a configured Hero nickname (app.hero.nicknames)")
                .toList();
        SummaryImportResult result = new SummaryImportResult(imported, skipped, failed, unparsedLines, warnings);
        recordImportHistory(filePath, room, 0, result.status(), unparsedLines);
        return result;
    }

    private void insertTournamentResult(TournamentSummary s, long heroId, int entryNumber) {
        duckDb.update("""
                INSERT INTO tournament_results (tournament_id, player_id, entry_number, tournament_name,
                    title_suffix, buy_in_raw, buy_in_total, registered_players, mode, type, speed,
                    flight_id, levels_raw, prizepool, started_at_raw, played_duration_raw, finish_place,
                    amount_won, bounty_won)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                s.tournamentId, heroId, entryNumber, s.tournamentName, s.titleSuffix, s.buyInRaw,
                s.buyInTotal, s.registeredPlayers, s.mode, s.type, s.speed, s.flightId, s.levelsRaw,
                s.prizepool, s.startedAtRaw, s.playedDurationRaw, s.finishPlace, s.amountWon, s.bountyWon);
    }

    private void importOneHand(ParsedHand hand, PlayerResolver players) {
        String roomEnum = ROOM_ENUM_BY_SITE_NAME.get(hand.siteName);
        if (roomEnum == null) {
            throw new IllegalArgumentException(
                    "Import Engine does not recognize room '" + hand.siteName + "' — see class doc");
        }
        // Delete and insert are deliberately two separate transactions, not one: DuckDB has a known
        // bug/limitation deleting a parent row in the same transaction as the child-row deletes that
        // clear its foreign-key references (github.com/duckdb/duckdb issues #4309/#25388 — "Violates
        // foreign key constraint because key is still referenced" even though the children were just
        // deleted). Splitting them means the delete is durably committed before the insert starts.
        transactionTemplate.executeWithoutResult(status -> deleteExistingHand(roomEnum, hand.handId));
        transactionTemplate.executeWithoutResult(status -> insertHand(hand, roomEnum, players));
    }

    private void insertHand(ParsedHand hand, String roomEnum, PlayerResolver players) {
        long handId = nextHandId();
        String gameFamily = GameClassifier.classifyFamily(hand.gameType);
        String betLimit = GameClassifier.classifyLimit(hand.gameType);
        Integer smallBlindSeat = hand.actions.stream()
                .filter(a -> a.type() == HandActionType.POST_SMALL_BLIND && a.player() != null)
                .flatMap(a -> hand.seats.stream().filter(seat -> seat.playerName().equals(a.player())))
                .map(Seat::seatNumber)
                .findFirst().orElse(null);
        Map<Integer, String> positions = PositionAssigner.assign(hand.seats, hand.buttonSeat, smallBlindSeat);

        duckDb.update("""
                INSERT INTO hands (hand_id, room, external_hand_id, format, game_family, bet_limit,
                    game_type_raw, currency, small_blind, big_blind, ante, table_name, max_seats,
                    button_seat, tournament_id, tournament_level, hand_timestamp_raw, hand_timestamp,
                    run_it_twice, total_pot, rake, main_pot)
                VALUES (?, CAST(? AS room_t), ?, CAST(? AS hand_format_t), CAST(? AS game_family_t),
                    CAST(? AS bet_limit_t), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)
                """,
                handId, roomEnum, hand.handId, hand.format.name(), gameFamily, betLimit,
                hand.gameType, hand.currency, hand.smallBlind, hand.bigBlind, hand.ante,
                hand.tableName, hand.maxSeats, hand.buttonSeat, hand.tournamentId,
                hand.tournamentLevel, hand.timestampRaw,
                hand.runItTwice, hand.totalPot, hand.rake, hand.mainPot);

        // player name -> id, for this hand only — actions/results below look players up by name.
        Map<String, Long> playerIdByName = new java.util.HashMap<>();
        // The dealt-to player is Hero only if it's one of the user's configured nicknames (HeroIdentity);
        // otherwise (e.g. a friend's hand history) every seat, theirs included, is an opponent.
        boolean dealtToHero = heroes.isHero(hand.siteName, hand.heroName);
        for (Seat seat : hand.seats) {
            long playerId = dealtToHero && seat.playerName().equals(hand.heroName)
                    ? players.resolveHero()
                    : players.resolveOpponent(seat.playerName());
            playerIdByName.put(seat.playerName(), playerId);

            BigDecimal effectiveBb = seat.stack().divide(hand.bigBlind, 2, RoundingMode.HALF_UP);
            // hole_cards: only the dealt-to player's hand is known here — Hero's, or a non-Hero
            // exporter's (still stored: it's a fact of the hand). Other players' cards are only
            // knowable at showdown — results.cards_shown, not yet extracted, see docs/09-data-model.md.
            String holeCards = seat.playerName().equals(hand.heroName) && hand.heroHoleCards != null
                    ? String.join(" ", hand.heroHoleCards)
                    : null;
            duckDb.update("""
                    INSERT INTO seats (hand_id, seat_number, player_id, starting_stack, stack_currency,
                        bounty, position, effective_bb, hole_cards)
                    VALUES (?, ?, ?, ?, ?, ?, CAST(? AS position_t), ?, ?)
                    """,
                    handId, seat.seatNumber(), playerId, seat.stack(), seat.currency(),
                    seat.bounty(), positions.get(seat.seatNumber()), effectiveBb, holeCards);
        }

        for (int i = 0; i < hand.actions.size(); i++) {
            var action = hand.actions.get(i);
            Long playerId = playerIdByName.get(action.player());
            if (playerId == null) {
                throw new IllegalStateException("Hand #" + hand.handId + ": action player '"
                        + action.player() + "' is not among this hand's seats " + playerIdByName.keySet());
            }
            duckDb.update("""
                    INSERT INTO actions (action_id, hand_id, player_id, street, action_type, amount,
                        sequence_no, raw_line)
                    VALUES (?, ?, ?, CAST(? AS street_t), CAST(? AS action_type_t), ?, ?, ?)
                    """,
                    nextActionId(), handId, playerId, action.street().name(), action.type().name(),
                    action.amount(), i, action.rawLine());
        }

        for (int runIndex = 0; runIndex < hand.boards.size(); runIndex++) {
            List<String> board = hand.boards.get(runIndex);
            insertBoardStreet(handId, runIndex, "FLOP", board, 0, 3);
            insertBoardStreet(handId, runIndex, "TURN", board, 3, 4);
            insertBoardStreet(handId, runIndex, "RIVER", board, 4, 5);
        }

        for (Seat seat : hand.seats) {
            long playerId = playerIdByName.get(seat.playerName());
            String outcomeRaw = hand.summarySeats.stream()
                    .filter(s -> s.playerName().equals(seat.playerName()))
                    .map(SummarySeat::outcome)
                    .findFirst().orElse(null);
            boolean wentToShowdown = outcomeRaw != null
                    && (outcomeRaw.contains("showed") || outcomeRaw.contains("mucked"));
            BigDecimal amountWon = hand.actions.stream()
                    .filter(a -> seat.playerName().equals(a.player()) && isCollectAction(a.type()))
                    .map(a -> a.amount() == null ? BigDecimal.ZERO : a.amount())
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            duckDb.update("""
                    INSERT INTO results (hand_id, player_id, went_to_showdown, cards_shown, amount_won,
                        outcome_raw, hero_rake_share)
                    VALUES (?, ?, ?, NULL, ?, ?, NULL)
                    """,
                    handId, playerId, wentToShowdown, amountWon, outcomeRaw);
        }

        for (int i = 0; i < hand.sidePots.size(); i++) {
            duckDb.update("INSERT INTO hand_side_pots (hand_id, side_pot_index, amount) VALUES (?, ?, ?)",
                    handId, i + 1, hand.sidePots.get(i));
        }
    }

    private void insertBoardStreet(long handId, int runIndex, String street, List<String> board,
            int fromIndex, int toIndex) {
        if (board.size() < toIndex) {
            return; // hand didn't reach this street
        }
        String cards = String.join(" ", board.subList(fromIndex, toIndex));
        duckDb.update("INSERT INTO boards (hand_id, run_index, street, cards) VALUES (?, ?, CAST(? AS street_t), ?)",
                handId, runIndex, street, cards);
    }

    private static boolean isCollectAction(HandActionType type) {
        return type == HandActionType.COLLECTED
                || type == HandActionType.COLLECTED_MAIN_POT
                || type == HandActionType.COLLECTED_SIDE_POT;
    }

    /** Reprocessing (docs/08-storage-strategy.md's Update Strategy): delete-then-reinsert by natural key. */
    private void deleteExistingHand(String roomEnum, String externalHandId) {
        List<Long> existing = duckDb.queryForList(
                "SELECT hand_id FROM hands WHERE room = CAST(? AS room_t) AND external_hand_id = ?",
                Long.class, roomEnum, externalHandId);
        if (existing.isEmpty()) {
            return;
        }
        long handId = existing.get(0);
        // No ON DELETE CASCADE in DuckDB (docs/09-data-model.md) — children first, in dependency order.
        duckDb.update("DELETE FROM hand_side_pots WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM results WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM boards WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM actions WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM seats WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM session_hands WHERE hand_id = ?", handId);
        duckDb.update("DELETE FROM hands WHERE hand_id = ?", handId);
    }

    private long nextHandId() {
        return duckDb.queryForObject("SELECT nextval('seq_hand_id')", Long.class);
    }

    private long nextActionId() {
        return duckDb.queryForObject("SELECT nextval('seq_action_id')", Long.class);
    }
}
