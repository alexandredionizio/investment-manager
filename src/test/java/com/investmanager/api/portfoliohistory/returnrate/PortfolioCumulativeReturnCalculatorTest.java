package com.investmanager.api.portfoliohistory.returnrate;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PortfolioCumulativeReturnCalculatorTest {

    private final PortfolioCumulativeReturnCalculator calculator =
            new PortfolioCumulativeReturnCalculator();

    @Test
    void runningProductPreservesEveryPreviouslyCalculatedPrefixWithoutIntermediateRounding() {
        var accumulated = new PortfolioCumulativeReturnCalculator.Accumulator();
        var history = new java.util.ArrayList<BigDecimal>();
        for (int day = 0; day < 400; day++) {
            BigDecimal rate = new BigDecimal(day % 7 == 0 ? "0.0000000000"
                    : day % 3 == 0 ? "-0.0076543210" : "0.0123456789");
            history.add(rate);
            accumulated.add(rate);
            BigDecimal original = history.stream().map(BigDecimal.ONE::add)
                    .reduce(BigDecimal.ONE, BigDecimal::multiply)
                    .subtract(BigDecimal.ONE).setScale(10, java.math.RoundingMode.HALF_UP);
            assertEquals(original, accumulated.value(), "day " + day);
        }
        accumulated.add(new BigDecimal("-1"));
        assertEquals(new BigDecimal("-1.0000000000"), accumulated.value());
        accumulated.add(new BigDecimal("0.5000000000"));
        assertEquals(new BigDecimal("-1.0000000000"), accumulated.value());
    }

    @Test
    void exactProductDecidesMidpointsAndNegativeMultipliersReverseBounds() {
        var accumulator = new PortfolioCumulativeReturnCalculator.Accumulator();
        var exact = BigDecimal.ONE;
        for (String rate : List.of("0.000000000049999999999999999999", "-2.3", "0.02", "-1", "2")) {
            var daily = new BigDecimal(rate);
            accumulator.add(daily);
            exact = exact.multiply(BigDecimal.ONE.add(daily));
            assertEquals(exact.subtract(BigDecimal.ONE).setScale(10, java.math.RoundingMode.HALF_UP), accumulator.value());
        }
    }

    @Test
    void shouldReturnZeroWhenThereAreNoReturns() {
        BigDecimal result = calculator.calculate(List.of());

        assertEquals(0, result.compareTo(BigDecimal.ZERO));
    }

    @Test
    void shouldReturnSingleDailyReturn() {
        BigDecimal result = calculator.calculate(
                List.of(new BigDecimal("0.10"))
        );

        assertEquals(
                0,
                result.compareTo(new BigDecimal("0.1000000000"))
        );
    }

    @Test
    void shouldCompoundPositiveReturnsGeometrically() {
        BigDecimal result = calculator.calculate(
                List.of(
                        new BigDecimal("0.10"),
                        new BigDecimal("0.10")
                )
        );

        assertEquals(
                0,
                result.compareTo(new BigDecimal("0.2100000000"))
        );
    }

    @Test
    void shouldCompoundPositiveAndNegativeReturns() {
        BigDecimal result = calculator.calculate(
                List.of(
                        new BigDecimal("0.10"),
                        new BigDecimal("-0.10")
                )
        );

        assertEquals(
                0,
                result.compareTo(new BigDecimal("-0.0100000000"))
        );
    }

    @Test
    void shouldCompoundMultipleDailyReturns() {
        BigDecimal result = calculator.calculate(
                List.of(
                        new BigDecimal("0.05"),
                        new BigDecimal("0.02"),
                        new BigDecimal("-0.01")
                )
        );

        assertEquals(
                0,
                result.compareTo(new BigDecimal("0.0602900000"))
        );
    }
}
