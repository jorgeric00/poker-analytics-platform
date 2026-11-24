package com.pokeranalytics.analytics.icm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * Malmuth-Harville ICM, Bubble Factor and the generic payout curve (ADR-011), against cases worked
 * out by hand (fractions in the comments).
 */
class IcmCalculatorTest {

    private static final double EPS = 1e-9;

    @Test
    void headsUpEquityIsChipShareOfEachPayout() {
        // 60/40 chips, 65/35 payouts: 0.6*65 + 0.4*35 = 53, and 0.4*65 + 0.6*35 = 47.
        double[] eq = IcmCalculator.equities(new double[] {60, 40}, new double[] {65, 35});
        assertThat(eq[0]).isCloseTo(53, within(EPS));
        assertThat(eq[1]).isCloseTo(47, within(EPS));
    }

    @Test
    void threeHandedEquityMatchesHandCalculation() {
        // Stacks 50/30/20, payouts 50/30/20. Player A (50):
        // P(1st) = 1/2; P(2nd) = 0.3*(5/7) + 0.2*(5/8) = 19/56; P(3rd) = 9/56
        // equity = 25 + 30*19/56 + 20*9/56 = 25 + 750/56 = 38.392857...
        double[] eq = IcmCalculator.equities(new double[] {50, 30, 20}, new double[] {50, 30, 20});
        assertThat(eq[0]).isCloseTo(25 + 750.0 / 56, within(EPS));
        // Player C (20): P(1st) = 1/5, P(2nd) = 0.5*(2/5) + 0.3*(2/7) = 2/7, P(3rd) = 18/35
        // equity = 10 + 60/7 + 72/7 = 202/7
        assertThat(eq[2]).isCloseTo(202.0 / 7, within(EPS));
        // Equities always sum to the whole prize pool.
        assertThat(Arrays.stream(eq).sum()).isCloseTo(100, within(EPS));
    }

    @Test
    void bustedPlayerTakesTheLastPlace() {
        double[] eq = IcmCalculator.equities(new double[] {70, 30, 0}, new double[] {50, 30, 20});
        assertThat(eq[2]).isCloseTo(20, within(EPS));
        assertThat(eq[0]).isCloseTo(0.7 * 50 + 0.3 * 30, within(EPS)); // heads-up for 1st/2nd
    }

    @Test
    void bubbleFactorIsOneWhenWinnerTakesAll() {
        // Winner-take-all is pure chip EV: losing 50 costs exactly what winning 50 gains.
        double bf = IcmCalculator.bubbleFactor(new double[] {50, 50}, new double[] {100}, 0, 1);
        assertThat(bf).isCloseTo(1.0, within(EPS));
    }

    @Test
    void shortStackBubbleFactorMatchesHandCalculation() {
        // Stacks 50/30/20, payouts 50/30/20; Hero = C (20) all-in against A (50), 20 chips at risk.
        // now:  202/7 (above). lose: C busts → 3rd place → 20.
        // win:  C 40, A 30, B 30 → P(1st) = 2/5, P(2nd) = 2 * 0.3*(4/7) = 12/35, P(3rd) = 9/35
        //       equity = 20 + 360/35 + 180/35 = 248/7
        // BF = (202/7 - 20) / (248/7 - 202/7) = (62/7) / (46/7) = 62/46
        double bf = IcmCalculator.bubbleFactor(new double[] {50, 30, 20}, new double[] {50, 30, 20}, 2, 0);
        assertThat(bf).isCloseTo(62.0 / 46, within(EPS));
    }

    @Test
    void mttCurvePaysFifteenPercentAndSumsToTheWholePrizepool() {
        assertThat(PayoutCurve.mttPaidPlaces(925)).isEqualTo(138);
        assertThat(PayoutCurve.mttPaidPlaces(5)).isEqualTo(1);

        double[] curve = PayoutCurve.mttCurve(138);
        assertThat(curve).hasSize(138);
        assertThat(Arrays.stream(curve).sum()).isCloseTo(100, within(1e-6));
        for (int i = 1; i < curve.length; i++) {
            assertThat(curve[i]).as("place %d", i + 1).isLessThanOrEqualTo(curve[i - 1]);
        }
        // A short tail never out-pays the final table (10 paid: 10th capped at 9th's share).
        double[] ten = PayoutCurve.mttCurve(10);
        assertThat(ten[9]).isCloseTo(ten[8], within(1e-9));
        // Fewer than 9 paid: the first places rescaled to 100% — 20/13/9.5 → 47.06/30.59/22.35.
        assertThat(PayoutCurve.mttCurve(3)[0]).isCloseTo(2000.0 / 42.5, within(1e-9));
    }

    @Test
    void topPlacesPadsTheTableWithZeroBeyondThePaidPlaces() {
        assertThat(PayoutCurve.topPlaces("sng", 6, 3)).containsExactly(65, 35, 0);
        assertThat(PayoutCurve.topPlaces("sng", 9, 3)).containsExactly(50, 30, 20);
        assertThat(PayoutCurve.topPlaces("tt", 925, 2)).hasSize(2);
        assertThat(PayoutCurve.topPlaces("unknown", 100, 6)).isNull();
    }
}
