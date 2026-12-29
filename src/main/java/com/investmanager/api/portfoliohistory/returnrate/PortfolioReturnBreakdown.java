package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.income.Income;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryDateRange;
import com.investmanager.api.portfoliohistory.service.HistoricalAssetQuoteService;
import com.investmanager.api.portfoliohistory.service.HistoricalAvailability;
import com.investmanager.api.portfoliohistory.service.HistoricalPositionCalculator;
import com.investmanager.api.portfoliohistory.service.HistoricalQuoteResolver;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.B3TradingCalendar;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.valuation.FinancialCalendar;
import com.investmanager.api.valuation.ValuationUnavailableException;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/** Authorized request snapshot. No cached returns survive a change of portfolio or archive. */
final class PortfolioReturnBreakdown {
    private final PortfolioReturnService engine;
    private final Long portfolio;
    private final PortfolioHistoryDateRange range;
    private final List<Transaction> transactions;
    private final Map<Asset, List<Transaction>> trades;
    private final Map<Long, List<Income>> payments;
    private final Map<AssetType, List<Income>> paymentsWithoutTrades = new EnumMap<>(AssetType.class);
    private final Map<Asset, List<HistoricalQuote>> prices = new HashMap<>();
    private final Map<Asset, RuntimeException> failures = new HashMap<>();
    private final HistoricalPositionCalculator positions;
    private final B3TradingCalendar calendar;
    private final FinancialCalendar banking = new FinancialCalendar();

    PortfolioReturnBreakdown(PortfolioReturnService engine, Long portfolio, PortfolioHistoryDateRange range,
            List<Transaction> transactions, List<Income> incomes, HistoricalAssetQuoteService history,
            B3TradingCalendar calendar, HistoricalPositionCalculator positions, HistoricalQuoteResolver resolver) {
        this.engine = engine;
        this.portfolio = portfolio;
        this.range = range;
        this.transactions = transactions;
        this.calendar = calendar;
        this.positions = positions;
        this.trades = transactions.stream().collect(Collectors.groupingBy(
                Transaction::getAsset, LinkedHashMap::new, Collectors.toList()));
        this.payments = incomes.stream().filter(i -> !i.getPaymentDate().isAfter(range.endDate()))
                .collect(Collectors.groupingBy(i -> i.getAsset().getId()));

        // Imported receipts may have no corresponding trade. Keep them in their own
        // class, without manufacturing a position or reallocating them to a held asset.
        var tradedIds = trades.keySet().stream().map(Asset::getId).collect(Collectors.toSet());
        payments.forEach((id, receipts) -> {
            if (!tradedIds.contains(id)) {
                var type = receipts.getFirst().getAsset().getType();
                paymentsWithoutTrades.computeIfAbsent(type, ignored -> new ArrayList<>()).addAll(receipts);
            }
        });

        var required = trades.keySet().stream().filter(a -> positions.requiresQuotes(
                trades.get(a), range.startDate(), range.endDate())).toList();
        if (required.isEmpty()) return;
        var listed = required.stream().filter(PortfolioReturnBreakdown::listed).toList();
        try {
            if (!listed.isEmpty()) history.prepare(listed, range.startDate().minusDays(7), range.endDate());
        } catch (RuntimeException failure) {
            // A failed annual prefetch must not prevent independent instruments from being checked.
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("classReturnPrefetch failure={}", failure.getClass().getSimpleName());
        }
        HistoricalAssetQuoteService.Batch batch;
        try {
            batch = history.batch(portfolio, required, incomes);
        } catch (RuntimeException failure) {
            for (Asset asset : required) {
                if (asset.getType() == AssetType.TREASURE || asset.getType() == AssetType.FIXED_INCOME)
                    failures.put(asset, failure);
            }
            batch = (a, moves, from, to) -> history.quotes(portfolio, a, moves, from, to,
                    com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity.DAILY);
        }
        for (Asset asset : required) {
            if (failures.containsKey(asset)) continue;
            try {
                var moves = trades.get(asset);
                var opening = range.startDate().minusDays(1);
                var first = positions.calculateQuantity(moves, opening).signum() > 0 ? opening :
                        moves.stream().map(Transaction::getTransactionDate).filter(d -> d.isAfter(opening))
                                .findFirst().orElseThrow();
                var last = positions.lastRequiredQuoteDate(moves, range.endDate());
                if (positions.calculateQuantity(moves, last).signum() == 0) last = last.minusDays(1);
                if (last.isBefore(first)) continue;
                var from = switch (asset.getType()) {
                    case CRYPTO, FIXED_INCOME -> first;
                    case TREASURE -> banking.previousOrSame(first);
                    default -> calendar.previousOrSame(first);
                };
                var values = batch.load(asset, moves, from, last).stream()
                        .filter(q -> q.closePrice() != null && q.closePrice().signum() > 0).toList();
                prices.put(asset, resolver.index(values));
            } catch (RuntimeException failure) {
                failures.put(asset, failure);
            }
        }
    }

    private static boolean listed(Asset a) {
        return a.getType() == AssetType.STOCK || a.getType() == AssetType.FII || a.getType() == AssetType.ETF;
    }

    PortfolioHistoryDateRange requestedRange() {
        return range;
    }

    List<Long> assetIds(AssetType type) {
        return trades.keySet().stream().filter(a -> a.getType() == type).map(Asset::getId).toList();
    }

    boolean hasPaymentsWithoutTrades(AssetType type) {
        return paymentsWithoutTrades.containsKey(type);
    }

    PortfolioReturnResponse forClass(AssetType type) {
        return calculate(transactions.stream().filter(t -> t.getAsset().getType() == type).toList(),
                paymentsWithoutTrades.getOrDefault(type, List.of()));
    }

    PortfolioReturnResponse forAsset(Long id) {
        return calculate(trades.entrySet().stream().filter(e -> id.equals(e.getKey().getId()))
                .map(Map.Entry::getValue).findFirst().orElse(List.of()), List.of());
    }

    private PortfolioReturnResponse calculate(List<Transaction> selected, List<Income> additionalPayments) {
        var groups = new LinkedHashMap<Asset, List<Transaction>>();
        var quotes = new HashMap<Asset, List<HistoricalQuote>>();
        var paid = new ArrayList<>(additionalPayments);
        for (var trade : selected) {
            Asset asset = trade.getAsset();
            if (groups.putIfAbsent(asset, trades.get(asset)) != null) continue;
            if (failures.containsKey(asset)) throw failures.get(asset);
            if (prices.containsKey(asset)) quotes.put(asset, prices.get(asset));
            paid.addAll(payments.getOrDefault(asset.getId(), List.of()));
        }
        if (selected.isEmpty() || groups.values().stream().noneMatch(moves ->
                positions.requiresQuotes(moves, range.startDate(), range.endDate())))
            throw new ValuationUnavailableException("Sem posição no período de " + range.startDate() + " a " + range.endDate());
        var first = selected.getFirst().getTransactionDate();
        var start = first.isAfter(range.startDate()) ? first : range.startDate();
        if (!first.isBefore(range.endDate()))
            return new PortfolioReturnResponse(portfolio, start, range.endDate(), null, List.of());
        return engine.calculateSeries(portfolio, new PortfolioHistoryDateRange(start, range.endDate()),
                selected, paid, groups, quotes, HistoricalAvailability.forReturns(start, range.endDate(),
                        quotes, groups, positions, calendar), range);
    }
}
