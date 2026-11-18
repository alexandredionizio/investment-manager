package com.investmanager.api.quote.ticker;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record MarketTickerResponse(List<Item> items, Instant fetchedAt) {
    public record Item(String symbol, String kind, String currency, BigDecimal price,
                       BigDecimal changePercent, Instant quotedAt, String source) {}
}
