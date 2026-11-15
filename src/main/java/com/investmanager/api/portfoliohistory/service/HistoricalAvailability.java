package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.portfoliohistory.returnrate.HistoricalQuoteUnavailableException;
import com.investmanager.api.quote.model.HistoricalQuote;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Last date supported by every fixed-income contractual history in the portfolio. */
public final class HistoricalAvailability {
    private HistoricalAvailability() {}

    public static LocalDate completeThrough(LocalDate requestedEnd,
            Map<Asset, List<HistoricalQuote>> quotesByAsset) {
        LocalDate end = requestedEnd;
        for (var entry : quotesByAsset.entrySet()) {
            Asset asset = entry.getKey();
            if (asset.getType() != AssetType.FIXED_INCOME) continue;
            List<HistoricalQuote> quotes = entry.getValue();
            if (quotes == null || quotes.isEmpty())
                throw new HistoricalQuoteUnavailableException(asset.getTicker(), requestedEnd);
            LocalDate last = quotes.stream().map(HistoricalQuote::date)
                    .max(LocalDate::compareTo).orElseThrow();
            if (last.isBefore(end)) end = last;
        }
        return end;
    }
}
