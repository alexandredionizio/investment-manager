package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.quote.service.B3TradingCalendar;
import com.investmanager.api.asset.Asset;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.portfoliohistory.returnrate.HistoricalQuoteUnavailableException;
import com.investmanager.api.quote.model.HistoricalQuote;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Last date supported by the required quotations in this portfolio. */
public final class HistoricalAvailability {
    private HistoricalAvailability() {}

    public record Interruption(LocalDate date, B3TradingCalendar.Gap reason) {}
    public record Coverage(LocalDate end, Interruption interruption) {}

    public static LocalDate confirmedEnd(LocalDate start, LocalDate requestedEnd,
            Map<Asset, List<HistoricalQuote>> quotes, Map<Asset, List<Transaction>> movements,
            HistoricalPositionCalculator positions) {
        return coverage(start, requestedEnd, quotes, movements, positions, new B3TradingCalendar()).end();
    }

    public static Coverage coverage(LocalDate start, LocalDate requestedEnd,
            Map<Asset, List<HistoricalQuote>> quotes, Map<Asset, List<Transaction>> movements,
            HistoricalPositionCalculator positions, B3TradingCalendar calendar) {
        if (calendar == null) calendar = new B3TradingCalendar();
        LocalDate end = completeThrough(requestedEnd, quotes);
        Interruption interruption = null;
        // Check the opening basis as well. A missing price on the previous
        // trading day must not turn into a multi-session return on day one.
        LocalDate opening = calendar.previousOrSame(start.minusDays(1));
        var sessions = opening.datesUntil(end.plusDays(1)).filter(calendar::session).toList();
        for (var entry : quotes.entrySet()) {
            var asset = entry.getKey();
            if (asset.getType() != AssetType.STOCK && asset.getType() != AssetType.FII
                    && asset.getType() != AssetType.ETF) continue;
            var trades = movements.get(asset);
            var required = positions.lastRequiredQuoteDate(trades, requestedEnd);
            var dates = new java.util.HashSet<LocalDate>();
            for (var quote : entry.getValue()) dates.add(quote.date());
            LocalDate previous = null;
            for (var day : sessions) {
                if (day.isAfter(end) || day.isAfter(required)) break;
                if (dates.contains(day)) {
                    previous = day;
                    continue;
                }
                if (day.isBefore(start)) {
                    if (!trades.isEmpty()
                            && positions.calculateQuantity(trades, start.minusDays(1)).signum() > 0)
                        throw new HistoricalQuoteUnavailableException(asset.getTicker(), day);
                    continue;
                }
                // Fully exited positions (including the interval before repurchase)
                // do not require a closing price. Never infer suspension from silence.
                if (!trades.isEmpty() && positions.calculateQuantity(trades, day).signum() <= 0) continue;
                if (previous == null || !day.isAfter(start))
                    throw new HistoricalQuoteUnavailableException(asset.getTicker(), day);
                end = previous.isBefore(start) ? day.minusDays(1) : previous;
                interruption = new Interruption(day, calendar.gap(asset.getTicker(), day));
                break;
            }
        }
        return new Coverage(end, interruption);
    }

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
