package com.pokeranalytics.importing.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pokeranalytics.importing.model.Seat;

/**
 * Assigns each seat's button-relative position (docs/09-data-model.md's denormalized
 * {@code seats.position}, per docs/08-storage-strategy.md's Denormalization Rules).
 *
 * <p>Provisional 9-max-derived convention — {@code docs/09-data-model.md}'s own Open Questions
 * already flag {@code position_t}'s exact value set as not yet reconciled against PT4's sourced
 * Position list (still a gap in {@code docs/13-statistics-module.md}). Table sizes above 9 aren't
 * covered ({@link IllegalStateException}); the Import Engine catches that per-hand rather than
 * aborting a whole file.
 *
 * <p><b>Dead button</b> (tournaments: the button lands on a seat whose player was just eliminated,
 * so the hand's stated button seat isn't among the dealt seats): positions are anchored on the
 * small blind instead — the seat that posted it when known, else the first dealt seat after the
 * empty button seat — and the dealt seat right before it is labeled {@code BTN} (a virtual button:
 * last to act post-flop). Heads-up, the small blind is the button. Only used when the stated button
 * seat is empty; every hand with an occupied button seat is assigned exactly as before.
 *
 * <p>Known gap: a player who is seated but not dealt in (e.g. waiting for the big blind) still gets
 * a position, which can shift the labels of the seats after them — see
 * docs/11-development-tracking.md.
 */
public final class PositionAssigner {

    private static final Map<Integer, List<String>> BY_TABLE_SIZE = Map.of(
            2, List.of("BTN", "BB"), // heads-up: the button also posts the small blind, but is
                                      // tracked as BTN here, not SB, per common HUD convention
            3, List.of("BTN", "SB", "BB"),
            4, List.of("BTN", "SB", "BB", "UTG"),
            5, List.of("BTN", "SB", "BB", "UTG", "CO"),
            6, List.of("BTN", "SB", "BB", "UTG", "HJ", "CO"),
            7, List.of("BTN", "SB", "BB", "UTG", "UTG1", "HJ", "CO"),
            8, List.of("BTN", "SB", "BB", "UTG", "UTG1", "LJ", "HJ", "CO"),
            9, List.of("BTN", "SB", "BB", "UTG", "UTG1", "UTG2", "LJ", "HJ", "CO"));

    private PositionAssigner() {
    }

    /** @return seat number -> position enum literal, for every seat actually dealt into the hand */
    public static Map<Integer, String> assign(List<Seat> seats, int buttonSeat) {
        return assign(seats, buttonSeat, null);
    }

    /**
     * @param smallBlindSeat the seat that posted the small blind, or null if none/unknown — only
     *                       consulted for a dead button (see class doc)
     * @return seat number -> position enum literal, for every seat actually dealt into the hand
     */
    public static Map<Integer, String> assign(List<Seat> seats, int buttonSeat, Integer smallBlindSeat) {
        List<Integer> seatNumbers = seats.stream().map(Seat::seatNumber).sorted().toList();
        int n = seatNumbers.size();
        List<String> labels = BY_TABLE_SIZE.get(n);
        if (labels == null) {
            throw new IllegalStateException("No position convention for a " + n + "-handed table");
        }
        int buttonIndex = seatNumbers.indexOf(buttonSeat);
        if (buttonIndex < 0) {
            buttonIndex = virtualButtonIndex(seatNumbers, buttonSeat, smallBlindSeat);
        }

        Map<Integer, String> result = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int seatNumber = seatNumbers.get((buttonIndex + i) % n);
            result.put(seatNumber, labels.get(i));
        }
        return result;
    }

    /** Dead button: anchor on the small blind, the seat before it acts as the button. */
    private static int virtualButtonIndex(List<Integer> seatNumbers, int buttonSeat, Integer smallBlindSeat) {
        int n = seatNumbers.size();
        int sbIndex = smallBlindSeat != null ? seatNumbers.indexOf(smallBlindSeat) : -1;
        if (sbIndex < 0) {
            sbIndex = 0; // wraps around to the lowest seat if no dealt seat follows the button seat
            for (int i = 0; i < n; i++) {
                if (seatNumbers.get(i) > buttonSeat) {
                    sbIndex = i;
                    break;
                }
            }
        }
        return n == 2 ? sbIndex : (sbIndex - 1 + n) % n;
    }
}
