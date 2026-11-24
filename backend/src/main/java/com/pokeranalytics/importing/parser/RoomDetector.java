package com.pokeranalytics.importing.parser;

import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Auto-detects which room's parser a hand-history file belongs to, from its own content —
 * {@code POST /api/v1/imports} has no room field by design (see {@code ImportRequest}'s own doc,
 * docs/10-api-design.md), so this is the only signal available. Each room's hand-history text has
 * its own distinctive opening shape; this only needs to tell them apart, not parse anything, so it
 * scans line by line (some rooms prefix a hand with bookkeeping lines before their real header)
 * rather than reusing any one parser's own {@code isHandHeader}.
 *
 * <p>PartyPoker and 888 share the exact same {@code "***** ... Hand History for Game N *****"}
 * shape — the only difference is 888's header always names its (white-label) brand between the
 * stars and "Hand History" ("888poker", "Cassava", ...), while PartyPoker's has nothing there at
 * all — see {@link #HAND_HISTORY_FOR_GAME}.
 *
 * <p>Return values are <b>format ids</b>, not just room names: one per parser the Import Engine
 * routes to. Cash: {@code "PokerStars"}, {@code "Winamax"}, {@code "PartyPoker"}, {@code "888"},
 * {@code "iPoker"}, {@code "WinningPoker"}. Winamax tournaments have two more, because Winamax
 * exports two different documents per tournament: {@link #WINAMAX_TOURNAMENT} (MTT/Expresso hand
 * histories, {@code Winamax Poker - Tournament "..."}) and {@link #WINAMAX_TOURNAMENT_SUMMARY}
 * (the end-of-tournament results document, {@code Winamax Poker - Tournament summary : ...}).
 * PokerStars tournaments ({@code PokerStars Hand #N: Tournament #T, ...}) share the cash header's
 * prefix and are detected as {@code "PokerStars"} — {@code PokerStarsParser} handles both, and its
 * tournament hands are imported (since 2026-11-24). Anything unrecognized falls through to {@link #detect}'s exception
 * rather than being silently misrouted.
 */
public final class RoomDetector {

    /** Winamax MTT/Expresso hand-history file — routed to {@code WinamaxTournamentParser}. */
    public static final String WINAMAX_TOURNAMENT = "WinamaxTournament";
    /** Winamax tournament summary document — routed to {@code WinamaxTournamentSummaryParser}. */
    public static final String WINAMAX_TOURNAMENT_SUMMARY = "WinamaxTournamentSummary";

    private static final Pattern HAND_HISTORY_FOR_GAME =
            Pattern.compile("^\\*{5}(.*)Hand History for Game \\d+ \\*{5}$");

    private RoomDetector() {
    }

    public static String detect(Path path) throws IOException {
        return detect(HandHistoryFiles.readNormalized(path));
    }

    public static String detect(String content) {
        if (!content.isEmpty() && content.charAt(0) == 0xFEFF) {
            content = content.substring(1);
        }
        for (String rawLine : content.split("\\r\\n|\\r|\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("PokerStars Zoom Hand #") || line.startsWith("PokerStars Hand #")
                    || line.startsWith("PokerStars Game #")) {
                return "PokerStars";
            }
            if (line.startsWith("Winamax Poker - CashGame - HandId:")) {
                return "Winamax";
            }
            if (line.startsWith("Winamax Poker - Tournament summary : ")) {
                return WINAMAX_TOURNAMENT_SUMMARY;
            }
            if (line.startsWith("Winamax Poker - Tournament \"")) {
                return WINAMAX_TOURNAMENT;
            }
            if (line.startsWith("Game started at: ")) {
                return "WinningPoker";
            }
            if (line.startsWith("<?xml") || line.startsWith("<session")) {
                return "iPoker";
            }
            Matcher m = HAND_HISTORY_FOR_GAME.matcher(line);
            if (m.matches()) {
                return m.group(1).isBlank() ? "PartyPoker" : "888";
            }
        }
        throw new IllegalArgumentException(
                "Could not detect the poker room for this hand-history file — no recognized header found");
    }
}
