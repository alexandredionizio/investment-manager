package com.investmanager.api.quote.ticker;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record MarketTickerResponse(List<Item> items, Instant fetchedAt, boolean onDemand) {
    public MarketTickerResponse(List<Item> items, Instant fetchedAt) {
        this(items, fetchedAt, false);
    }
    public record Item(String symbol, String kind, String currency, BigDecimal price,
                       BigDecimal changePercent, Instant quotedAt, String source,
                       java.time.LocalDate sessionDate, Instant fetchedAt, BigDecimal sell) {
        public Item(String symbol, String kind, String currency, BigDecimal price, BigDecimal changePercent,
                    Instant quotedAt, String source) {
            this(symbol, kind, currency, price, changePercent, quotedAt, source, null, null, null);
        }
    }
}
