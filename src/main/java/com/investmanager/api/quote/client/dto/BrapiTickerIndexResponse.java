package com.investmanager.api.quote.client.dto;

import java.math.BigDecimal;
import java.util.List;

public record BrapiTickerIndexResponse(List<Index> results) {
    public record Index(String symbol, BigDecimal regularMarketPrice,
                        BigDecimal regularMarketChangePercent, String regularMarketTime) {}
}
