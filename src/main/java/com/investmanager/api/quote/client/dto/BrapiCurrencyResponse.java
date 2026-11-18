package com.investmanager.api.quote.client.dto;

import java.math.BigDecimal;
import java.util.List;

public record BrapiCurrencyResponse(List<Currency> currency) {
    public record Currency(String fromCurrency, String toCurrency, BigDecimal bidPrice,
                           BigDecimal percentageChange, String updatedAtTimestamp) {}
}
