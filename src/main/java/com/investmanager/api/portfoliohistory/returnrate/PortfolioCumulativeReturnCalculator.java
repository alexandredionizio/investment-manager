package com.investmanager.api.portfoliohistory.returnrate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

public class PortfolioCumulativeReturnCalculator {

    private static final int SCALE = 10;

    public BigDecimal calculate(List<BigDecimal> dailyReturns) {

        if (dailyReturns.isEmpty()) {
            return BigDecimal.ZERO;
        }

        var accumulator = new Accumulator();
        for (BigDecimal dailyReturn : dailyReturns) {
            accumulator.add(dailyReturn);
        }
        return accumulator.value();
    }

    /** Request-local running product; never round the factor between days. */
    public static final class Accumulator {
        private BigDecimal factor = BigDecimal.ONE;
        private BigDecimal lower = BigDecimal.ONE;
        private BigDecimal upper = BigDecimal.ONE;
        private static final int BOUND_SCALE = 24;
        private BigDecimal roundedValue = BigDecimal.ZERO.setScale(SCALE);

        public void add(BigDecimal dailyReturn) {
            if (dailyReturn.signum() == 0 || factor.signum() == 0) return;
            // Removing decimal padding changes representation, never precision.
            BigDecimal multiplier = BigDecimal.ONE.add(dailyReturn).stripTrailingZeros();
            factor = factor.multiply(multiplier);
            // Bound the exact product from both sides. Negative multipliers reverse the order.
            BigDecimal low = multiplier.signum() < 0 ? upper : lower;
            BigDecimal high = multiplier.signum() < 0 ? lower : upper;
            lower = low.multiply(multiplier).setScale(BOUND_SCALE, RoundingMode.FLOOR);
            upper = high.multiply(multiplier).setScale(BOUND_SCALE, RoundingMode.CEILING);
            roundedValue = null;
        }

        public BigDecimal value() {
            if (roundedValue == null) {
                // Avoid dividing a many-thousand-digit product at every date. At rounding
                // boundaries fall back to the full exact product, never an approximation.
                var min = roundedReturn(lower);
                roundedValue = min.equals(roundedReturn(upper)) ? min : roundedReturn(factor);
            }
            return roundedValue;
        }

        private static BigDecimal roundedReturn(BigDecimal value) {
            return value.subtract(BigDecimal.ONE).setScale(SCALE, RoundingMode.HALF_UP);
        }
    }
}
