package com.pokeranalytics.importing.model;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Real import-layer code — see {@code docs/decisions/ADR-005-early-import-parser.md}.
 *
 * Provisional model: exists to hold what a hand-history parser can extract, not the frozen
 * domain model. {@code docs/09-data-model.md} (Phase 7) may still reshape how this data is
 * ultimately persisted and queried.
 */
public class ParsedHand {

    /** {@link #currency}/{@code Seat.currency} convention for chip-denominated (tournament) hands. */
    public static final String CHIPS_CURRENCY = "CHIPS";

    public String siteName;
    public String handId;
    public String gameType;
    /** Cash: the room's currency symbol/code (e.g. "€"). Tournament/Expresso: the literal
     *  {@link #CHIPS_CURRENCY} — every stack/blind/action amount is tournament chips, not money. */
    public String currency;
    public BigDecimal smallBlind;
    public BigDecimal bigBlind;
    public String timestampRaw;

    public HandFormat format = HandFormat.CASH;
    /** Tournament/Expresso only: the room's own tournament name, e.g. "Expresso", "ROTATION". */
    public String tournamentName;
    /**
     * Tournament/Expresso only: the room's own numeric tournament id, e.g. "976530875" for table
     * {@code 'ROTATION(976530875)#030'} — the same value {@code TournamentSummary.tournamentId} carries
     * for that tournament's summary document, so the two can be joined. Null for cash, and for any
     * tournament parser that doesn't extract it yet (the Import Engine skips those hands).
     */
    public String tournamentId;
    /** Tournament/Expresso only: raw buy-in text as the room wrote it, e.g. "1.80€ + 0.20€". */
    public String buyIn;
    public Integer tournamentLevel;
    /** Tournament/Expresso only: per-player ante at this level, in chips (not currency); null if none. */
    public BigDecimal ante;

    public String tableName;
    public int maxSeats;
    public int buttonSeat;

    public final List<Seat> seats = new ArrayList<>();

    public String heroName;
    public List<String> heroHoleCards;

    public boolean runItTwice;
    /** One board per run: index 0 is the only/first run, index 1 is the second run if {@link #runItTwice}. */
    public final List<List<String>> boards = new ArrayList<>();

    public final List<HandAction> actions = new ArrayList<>();

    public BigDecimal totalPot;
    public BigDecimal rake;
    public BigDecimal mainPot;
    /** Zero or more side pots, in the order the room listed them (e.g. "Side pot-1", "Side pot-2"). */
    public final List<BigDecimal> sidePots = new ArrayList<>();
    public final List<SummarySeat> summarySeats = new ArrayList<>();

    /** Any line that didn't match a known pattern — the real feasibility signal for this parser. */
    public final List<String> unparsedLines = new ArrayList<>();

    public List<String> board(int runIndex) {
        while (boards.size() <= runIndex) {
            boards.add(new ArrayList<>());
        }
        return boards.get(runIndex);
    }

    @Override
    public String toString() {
        return "ParsedHand{siteName=" + siteName + ", handId=" + handId + ", seats=" + seats.size()
                + ", actions=" + actions.size() + ", unparsedLines=" + unparsedLines.size() + "}";
    }
}
