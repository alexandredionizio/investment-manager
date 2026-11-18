package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.quote.model.HistoricalQuote;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.AbstractList;
import java.util.RandomAccess;
import java.util.TreeMap;

@Component
public class HistoricalQuoteResolver {

    /** Immutable, request-local index; retains the original list order and tie behavior. */
    public List<HistoricalQuote> index(List<HistoricalQuote> quotes) {
        if (quotes == null) throw new IllegalArgumentException("Lista de cotações é obrigatória");
        return quotes instanceof IndexedQuotes ? quotes : new IndexedQuotes(quotes);
    }

    private static final class IndexedQuotes extends AbstractList<HistoricalQuote> implements RandomAccess {
        private final List<HistoricalQuote> quotes;
        private final TreeMap<LocalDate, HistoricalQuote> byDate = new TreeMap<>();

        private IndexedQuotes(List<HistoricalQuote> quotes) {
            this.quotes = List.copyOf(quotes);
            // Stream.max chooses the first encountered quotation when dates tie.
            this.quotes.forEach(quote -> byDate.putIfAbsent(quote.date(), quote));
        }

        @Override public HistoricalQuote get(int index) { return quotes.get(index); }
        @Override public int size() { return quotes.size(); }
    }

    public BigDecimal resolveClosePrice(
            List<HistoricalQuote> quotes,
            LocalDate date) {

        if (quotes == null) {
            throw new IllegalArgumentException(
                    "Lista de cotações é obrigatória"
            );
        }

        if (date == null) {
            throw new IllegalArgumentException(
                    "Data é obrigatória"
            );
        }

        if (quotes instanceof IndexedQuotes indexed) {
            var entry = indexed.byDate.floorEntry(date);
            return entry == null ? null : entry.getValue().closePrice();
        }

        return quotes.stream()
                .filter(quote ->
                        !quote.date().isAfter(date)
                )
                .max(
                        Comparator.comparing(
                                HistoricalQuote::date
                        )
                )
                .map(HistoricalQuote::closePrice)
                .orElse(null);
    }
}
