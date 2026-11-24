package com.pokeranalytics.importing.parser;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Real import-layer code — see {@code docs/decisions/ADR-005-early-import-parser.md}.
 *
 * Confirms {@link RoomDetector} correctly tells apart every cash room's hand-history shape using
 * real fixture files already relied on by each room's own parser tests, including the one genuine
 * ambiguity (PartyPoker/888 share the same "***** ... Hand History for Game N *****" wrapper), plus
 * Winamax's two tournament documents (hand history vs. summary) from the real sample files.
 */
class RoomDetectorTest {

    @Test
    void detectsPokerStars() throws IOException {
        assertEquals("PokerStars", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "pokerstars", "ExtraHands", "MucksHand.txt")));
    }

    @Test
    void detectsPokerStarsTournamentHeadersAsPokerStars() throws IOException {
        Path dir = Paths.get("src", "test", "resources", "hand-history", "pokerstars", "Tournament");
        assertEquals("PokerStars", RoomDetector.detect(dir.resolve("KnockoutWithBountyAndFinish.txt")));
        assertEquals("PokerStars", RoomDetector.detect(dir.resolve("MultiWayAllInWithSidePots.txt")));
    }

    @Test
    void detectsWinamax() throws IOException {
        assertEquals("Winamax", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "winamax", "Tables", "Table1.txt")));
    }

    @Test
    void detectsWinamaxTournamentHandHistoriesMttAndExpresso() throws IOException {
        Path winamax = Paths.get("src", "main", "resources", "hand-history", "winamax");
        assertEquals(RoomDetector.WINAMAX_TOURNAMENT, RoomDetector.detect(
                winamax.resolve("mtt").resolve("20250912_ROTATION(976530875)_real_holdem_no-limit.txt")));
        assertEquals(RoomDetector.WINAMAX_TOURNAMENT, RoomDetector.detect(
                winamax.resolve("expresso").resolve("20250904_Expresso(985289970)_real_holdem_no-limit.txt")));
    }

    @Test
    void detectsWinamaxTournamentSummaryNotConfusedWithHandHistory() throws IOException {
        Path winamax = Paths.get("src", "main", "resources", "hand-history", "winamax");
        assertEquals(RoomDetector.WINAMAX_TOURNAMENT_SUMMARY, RoomDetector.detect(
                winamax.resolve("mtt").resolve("20250912_ROTATION(976530875)_real_holdem_no-limit_summary.txt")));
        assertEquals(RoomDetector.WINAMAX_TOURNAMENT_SUMMARY, RoomDetector.detect(
                winamax.resolve("expresso").resolve("20250904_Expresso(985283788)_real_holdem_no-limit_summary.txt")));
    }

    @Test
    void detectsPartyPokerNotConfusedWith888() throws IOException {
        assertEquals("PartyPoker", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "partypoker", "GameTypeTests", "PotLimitOmaha.txt")));
    }

    @Test
    void detects888NotConfusedWithPartyPoker() throws IOException {
        assertEquals("888", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "poker888", "GameTypeTests", "NoLimitHoldem.txt")));
    }

    @Test
    void detectsIPokerXml() throws IOException {
        assertEquals("iPoker", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "ipoker", "GameTypeTests", "PotLimitOmaha.txt")));
    }

    @Test
    void detectsWinningPokerNetwork() throws IOException {
        assertEquals("WinningPoker", RoomDetector.detect(
                Paths.get("src", "test", "resources", "hand-history", "winningpoker", "HandActionTests",
                        "AllInHandWithShowdown.txt")));
    }

    @Test
    void throwsOnUnrecognizableContent() {
        assertThrows(IllegalArgumentException.class, () -> RoomDetector.detect("not a hand history at all"));
    }
}
