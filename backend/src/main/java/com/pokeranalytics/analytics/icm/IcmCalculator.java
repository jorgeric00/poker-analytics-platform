package com.pokeranalytics.analytics.icm;

/**
 * Malmuth-Harville ICM (docs/07-analytics-engine.md, docs/decisions/ADR-009 and ADR-011): each
 * player's chance of finishing 1st is their share of the chips in play; given who finished ahead,
 * the same rule applies recursively to the remaining players for every lower place. A player's
 * equity is Σ (probability of finishing k-th) × payout of place k.
 *
 * <p>Busted players (stack 0) take the last places, in input order among themselves — only the
 * outcome of a lost all-in ever produces one, and then there is exactly one. Pure computation, no
 * I/O; exact enumeration of finishing orders (fine for a single table: at most 9! paths, pruned as
 * soon as no paid place is left).
 */
public final class IcmCalculator {

    private IcmCalculator() {
    }

    /**
     * @param stacks  chip stacks, one per player (≥ 0)
     * @param payouts payout of place 1, 2, ... (any unit, e.g. % of prizepool); places beyond the
     *                array pay 0
     * @return each player's ICM equity, in the payouts' unit
     */
    public static double[] equities(double[] stacks, double[] payouts) {
        int n = stacks.length;
        double[] equity = new double[n];
        int live = 0;
        for (double s : stacks) {
            if (s < 0) {
                throw new IllegalArgumentException("Negative stack: " + s);
            }
            if (s > 0) {
                live++;
            }
        }
        // Busted players fill the places right after the live ones.
        int nextBustedPlace = live;
        int liveMask = 0;
        for (int i = 0; i < n; i++) {
            if (stacks[i] > 0) {
                liveMask |= 1 << i;
            } else {
                equity[i] = payout(payouts, nextBustedPlace++);
            }
        }
        distribute(stacks, payouts, liveMask, 0, 1.0, equity);
        return equity;
    }

    private static void distribute(double[] stacks, double[] payouts, int mask, int place, double probability,
            double[] equity) {
        if (mask == 0 || place >= payouts.length) {
            return; // nobody left, or every remaining place pays 0
        }
        double total = 0;
        for (int i = 0; i < stacks.length; i++) {
            if ((mask & (1 << i)) != 0) {
                total += stacks[i];
            }
        }
        for (int i = 0; i < stacks.length; i++) {
            if ((mask & (1 << i)) != 0) {
                double p = probability * stacks[i] / total;
                equity[i] += p * payouts[place];
                distribute(stacks, payouts, mask & ~(1 << i), place + 1, p, equity);
            }
        }
    }

    private static double payout(double[] payouts, int place) {
        return place < payouts.length ? payouts[place] : 0;
    }

    /**
     * Bubble Factor of an all-in confrontation for one player (docs/07-analytics-engine.md):
     * (ICM equity lost if they lose) ÷ (ICM equity gained if they win), where {@code atRisk} chips
     * move between {@code hero} and {@code villain} and every other stack stays as it is.
     *
     * @return the factor, or {@code NaN} when winning gains no equity (undefined)
     */
    public static double bubbleFactor(double[] stacks, double[] payouts, int hero, int villain) {
        double atRisk = Math.min(stacks[hero], stacks[villain]);
        double now = equities(stacks, payouts)[hero];

        double[] win = stacks.clone();
        win[hero] += atRisk;
        win[villain] -= atRisk;
        double[] lose = stacks.clone();
        lose[hero] -= atRisk;
        lose[villain] += atRisk;

        double gain = equities(win, payouts)[hero] - now;
        double loss = now - equities(lose, payouts)[hero];
        return gain > 0 ? loss / gain : Double.NaN;
    }
}
