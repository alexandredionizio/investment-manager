package com.investmanager.api.benchmark.calculator;

import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Component
public class CdiReturnCalculator {

    private static final BigDecimal ONE_HUNDRED =
            new BigDecimal("100");

    private static final MathContext MATH_CONTEXT =
            new MathContext(16, RoundingMode.HALF_UP);

    public List<ReturnPoint> calculate(List<BenchmarkQuote> quotes) {
        if (quotes == null || quotes.isEmpty()) return List.of();
        var dates = quotes.stream().map(BenchmarkQuote::getDate).sorted().toList();
        return calculate(quotes, dates);
    }

    /**
     * DI over: a valuation on business day D uses the preceding banking day's
     * rate (B3, Metodologia de Cálculo do Índice DI). SGS 12 is already % per day.
     * Base inclusive, valuation date exclusive. Do not compound across a missing rate.
     */
    public List<ReturnPoint> calculate(List<BenchmarkQuote> quotes, List<LocalDate> bankingDates) {
        if (bankingDates.isEmpty()) return List.of();
        var rates = new java.util.HashMap<LocalDate, BigDecimal>();
        for (var quote : quotes) rates.put(quote.getDate(), quote.getValue());
        if (!rates.containsKey(bankingDates.getFirst())) return List.of();
        var result = new ArrayList<ReturnPoint>();
        result.add(new ReturnPoint(bankingDates.getFirst(), BigDecimal.ZERO));
        BigDecimal factor = BigDecimal.ONE;
        for (int i = 1; i < bankingDates.size(); i++) {
            var rate = rates.get(bankingDates.get(i - 1));
            if (rate == null) break;
            factor = factor.multiply(BigDecimal.ONE.add(rate.divide(ONE_HUNDRED, MATH_CONTEXT)), MATH_CONTEXT);
            result.add(new ReturnPoint(bankingDates.get(i),
                    factor.subtract(BigDecimal.ONE).setScale(10, RoundingMode.HALF_UP)));
        }
        return result;
    }

    public record ReturnPoint(
            LocalDate date,
            BigDecimal accumulatedReturn
    ) {
    }
}