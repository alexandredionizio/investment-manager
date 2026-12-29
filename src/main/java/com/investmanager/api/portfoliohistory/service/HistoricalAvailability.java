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

    public record Interruption(LocalDate date, B3TradingCalendar.Gap reason, String ticker, boolean internal) {}
    public record Coverage(LocalDate end, Interruption interruption) {}

    // Compare complete per-instrument windows. A shorter series must not mask
    // an internal gap in another holding, regardless of iteration order.
    public static Coverage forReturns(LocalDate start, LocalDate end, Map<Asset, List<HistoricalQuote>> quotes,
            Map<Asset, List<Transaction>> movements, HistoricalPositionCalculator positions, B3TradingCalendar calendar) {
        Coverage result = new Coverage(end, null);
        for (var entry : quotes.entrySet()) {
            var asset = entry.getKey();
            var trades = movements.get(asset);
            var values = entry.getValue();
            var type = asset.getType();
            Coverage limit;
            if (type == AssetType.CRYPTO || type == AssetType.TREASURE || type == AssetType.FIXED_INCOME) {
                limit = dailyCoverage(asset, start, end, values, trades, positions);
            } else {
                limit = coverage(start, end, Map.of(asset, values), Map.of(asset, trades), positions, calendar);
            }
            if (limit.interruption() == null) continue;
            var gap = limit.interruption();
            var previous = result.interruption();
            if (previous == null || (gap.internal() && !previous.internal())
                    || gap.internal() == previous.internal() && (limit.end().isBefore(result.end())
                    || limit.end().equals(result.end()) && gap.ticker().compareTo(previous.ticker()) < 0))
                result = limit;
        }
        return result;
    }

    private static Coverage dailyCoverage(Asset asset, LocalDate start, LocalDate end, List<HistoricalQuote> values,
            List<Transaction> trades, HistoricalPositionCalculator positions) {
        var dates = new java.util.HashSet<LocalDate>();
        for (var q : values) if (q.closePrice() != null && q.closePrice().signum() > 0) dates.add(q.date());
        var banking = new com.investmanager.api.valuation.FinancialCalendar();
        LocalDate gap = null;
        boolean resumed = false;
        for (var day = start.minusDays(1); !day.isAfter(end); day = day.plusDays(1)) {
            if (positions.calculateQuantity(trades, day).signum() <= 0) continue;
            var due = asset.getType() == AssetType.TREASURE ? banking.previousOrSame(day) : day;
            if (dates.contains(due)) {
                if (gap != null) { resumed = true; break; }
            } else if (gap == null) {
                if (due.isBefore(start)) throw new HistoricalQuoteUnavailableException(asset.getTicker(), due);
                gap = due;
            }
        }
        return gap == null ? new Coverage(end, null) : new Coverage(gap.minusDays(1),
                new Interruption(gap, B3TradingCalendar.Gap.ASSET_MISSING, asset.getTicker(), resumed));
    }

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
            for (var quote : entry.getValue())
                if (quote.closePrice() != null && quote.closePrice().signum() > 0) dates.add(quote.date());
            for (var day : sessions) {
                if (day.isAfter(end) || day.isAfter(required)) break;
                if (dates.contains(day)) {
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
                boolean resumed = sessions.stream().anyMatch(later -> later.isAfter(day) && !later.isAfter(required)
                        && dates.contains(later) && (trades.isEmpty() || positions.calculateQuantity(trades, later).signum() > 0));
                // Do not rewind to a prior holding when a new lot opens after a flat interval.
                end = calendar.previousOrSame(day.minusDays(1));
                interruption = new Interruption(day, calendar.gap(asset.getTicker(), day), asset.getTicker(), resumed);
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
