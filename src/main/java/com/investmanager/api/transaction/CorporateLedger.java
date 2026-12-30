package com.investmanager.api.transaction;

import com.investmanager.api.transaction.repository.TransactionRepository;
import java.time.LocalDate;
import java.util.*;

/** Joins effective events only for position-dependent reads. Trade lists keep their original scope. */
public final class CorporateLedger {
    private CorporateLedger() {}

    public static List<Transaction> all(TransactionRepository repo, Long portfolio) {
        return merge(repo.findByPortfolioIdOrderByTransactionDateAscIdAsc(portfolio), repo.adjustments(portfolio), null);
    }

    public static List<Transaction> owned(TransactionRepository repo, Long portfolio, Long user) {
        return merge(repo.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(portfolio, user),
                repo.adjustments(portfolio), null);
    }

    public static List<Transaction> asset(TransactionRepository repo, Long portfolio, Long asset) {
        return merge(repo.findByPortfolioIdAndAssetIdOrderByTransactionDateAscIdAsc(portfolio, asset),
                repo.adjustments(portfolio), null);
    }

    public static List<Transaction> until(TransactionRepository repo, Long portfolio, Long asset, LocalDate day) {
        return merge(repo.findByPortfolioIdAndAssetIdAndTransactionDateLessThanEqualOrderByTransactionDateAscIdAsc(
                portfolio, asset, day), repo.adjustments(portfolio), day);
    }

    public static List<Transaction> merge(List<Transaction> trades, List<TransactionRepository.Adjustment> events,
                                          LocalDate through) {
        if (events.isEmpty() || trades.isEmpty()) return trades;
        var holdings = new HashMap<Long,Transaction>();
        for (var trade : trades) holdings.putIfAbsent(trade.getAsset().getId(), trade);
        var result = new ArrayList<>(trades);
        for (var event : events) {
            var holding = holdings.get(event.getAssetId());
            if (holding != null && (through == null || !event.getDay().isAfter(through)))
                result.add(Transaction.adjustment(event.getId(), holding, event.getDay(),
                        event.getUnits(), event.getCost(), event.getFlow()));
        }
        result.sort(Comparator.comparing(Transaction::getTransactionDate));
        return result;
    }
}
