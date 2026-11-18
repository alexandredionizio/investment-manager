package com.investmanager.api.quote.client.dto;

import java.math.BigDecimal;

public record BrapiQuoteData(

        String shortName,
        String currency,
        BigDecimal regularMarketPrice,
        BigDecimal regularMarketChangePercent,
        String regularMarketTime
) {
    public BrapiQuoteData(String shortName, String currency, BigDecimal price, BigDecimal change) {
        this(shortName, currency, price, change, null);
    }
}
