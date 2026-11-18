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
        private BigDecimal roundedValue = BigDecimal.ZERO.setScale(SCALE);

        public void add(BigDecimal dailyReturn) {
            if (dailyReturn.signum() == 0 || factor.signum() == 0) return;
            // Removing decimal padding changes representation, never precision.
            factor = factor.multiply(BigDecimal.ONE.add(dailyReturn).stripTrailingZeros());
            roundedValue = null;
        }

        public BigDecimal value() {
            if (roundedValue == null)
                roundedValue = factor.subtract(BigDecimal.ONE).setScale(SCALE, RoundingMode.HALF_UP);
            return roundedValue;
        }
    }
}
