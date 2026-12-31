package com.investmanager.api.valuation;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Presentation fields only, scoped to the authorized portfolio. */
public record FixedIncomeInfo(ValuationTerms.Instrument instrument, String issuer,
                              ValuationTerms.RateType rateType, BigDecimal annualRate, BigDecimal cdiPercent,
                              String liquidity, LocalDate maturityDate, String identifier) {
    public static FixedIncomeInfo from(ValuationTerms terms) {
        if (terms == null || terms.instrument() == null || terms.treasury()) return null;
        return new FixedIncomeInfo(terms.instrument(), terms.issuer(), terms.rateType(), terms.annualRate(),
                terms.cdiPercent(), terms.liquidity(), terms.maturityDate(), terms.identifier());
    }
}
