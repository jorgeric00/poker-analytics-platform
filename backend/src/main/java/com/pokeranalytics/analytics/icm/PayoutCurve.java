package com.pokeranalytics.analytics.icm;

import java.util.Arrays;

/**
 * The generic payout curve docs/decisions/ADR-009 calls for, with the parameters fixed by
 * docs/decisions/ADR-011 — a standard shape, not any tournament's real payout table (no data
 * source has one). Percentages of the prizepool; Bubble Factor is a ratio of equities, so the
 * prizepool's actual amount cancels out and only the shape matters.
 *
 * <ul>
 *   <li><b>MTT</b> (summary {@code mode = "tt"}): {@link #mttPaidPlaces} = 15% of entrants (rounded
 *       down, at least 1). Places 1-9: 20 / 13 / 9.5 / 7.5 / 6 / 4.8 / 3.8 / 3 / 2.4 % (70% in
 *       total); places 10..paid share the remaining 30% with weights 1/place, each capped at 9th
 *       place's 2.4% (then the whole curve is rescaled to 100%). With fewer than 9 paid places,
 *       the first {@code paid} percentages are rescaled to 100%. The proposal's min-cash floor is
 *       not modeled: table ICM only ever uses places 1..table size (≤ 9), never the tail.</li>
 *   <li><b>Sit &amp; Go</b> ({@code mode = "sng"}, Expresso excluded upstream): 65/35 for up to 6
 *       entrants, 50/30/20 above.</li>
 * </ul>
 */
public final class PayoutCurve {

    private static final double[] MTT_FINAL_TABLE = {20, 13, 9.5, 7.5, 6, 4.8, 3.8, 3, 2.4};
    private static final double MTT_TAIL_SHARE = 30;

    private PayoutCurve() {
    }

    public static int mttPaidPlaces(int entrants) {
        return Math.max(1, (int) Math.floor(entrants * 0.15));
    }

    /** @return number of paid places, or 0 for an unsupported mode */
    public static int paidPlaces(String mode, int entrants) {
        if ("tt".equals(mode)) {
            return mttPaidPlaces(entrants);
        }
        if ("sng".equals(mode)) {
            return entrants <= 6 ? 2 : 3;
        }
        return 0;
    }

    /**
     * @return % of prizepool for places 1..{@code places} (zero beyond the paid places), or
     *         {@code null} when the mode has no curve (then the tournament is skipped)
     */
    public static double[] topPlaces(String mode, int entrants, int places) {
        double[] full;
        if ("tt".equals(mode)) {
            full = mttCurve(mttPaidPlaces(entrants));
        } else if ("sng".equals(mode)) {
            full = entrants <= 6 ? new double[] {65, 35} : new double[] {50, 30, 20};
        } else {
            return null;
        }
        return Arrays.copyOf(full, places); // pads with 0 past the paid places
    }

    static double[] mttCurve(int paid) {
        if (paid <= MTT_FINAL_TABLE.length) {
            double[] top = Arrays.copyOf(MTT_FINAL_TABLE, paid);
            double sum = Arrays.stream(top).sum();
            return Arrays.stream(top).map(p -> p * 100 / sum).toArray();
        }
        double[] curve = Arrays.copyOf(MTT_FINAL_TABLE, paid);
        double weightSum = 0;
        for (int place = 10; place <= paid; place++) {
            weightSum += 1.0 / place;
        }
        for (int place = 10; place <= paid; place++) {
            // Capped at 9th place's share, so the curve never increases with a short tail (e.g.
            // exactly 10 paid would otherwise give 10th place the whole 30%); then rescaled to 100%.
            curve[place - 1] = Math.min(MTT_FINAL_TABLE[8], MTT_TAIL_SHARE * (1.0 / place) / weightSum);
        }
        double sum = Arrays.stream(curve).sum();
        return Arrays.stream(curve).map(p -> p * 100 / sum).toArray();
    }
}
