package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.quote.model.HistoricalQuote;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HistoricalQuoteResolverTest {

    private HistoricalQuoteResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new HistoricalQuoteResolver();
    }

    @Test
    void shouldReturnQuoteForExactDate() {

        List<HistoricalQuote> quotes =
                createQuotes();

        BigDecimal price =
                resolver.resolveClosePrice(
                        quotes,
                        LocalDate.of(2026, 9, 18)
                );

        assertEquals(
                0,
                new BigDecimal("42.26")
                        .compareTo(price)
        );
    }

    @Test
    void shouldReturnLastAvailableQuoteBeforeDate() {

        List<HistoricalQuote> quotes =
                createQuotes();

        BigDecimal price =
                resolver.resolveClosePrice(
                        quotes,
                        LocalDate.of(2026, 9, 20)
                );

        assertEquals(
                0,
                new BigDecimal("42.26")
                        .compareTo(price)
        );
    }

    @Test
    void shouldReturnMostRecentPreviousQuote() {

        List<HistoricalQuote> quotes =
                createQuotes();

        BigDecimal price =
                resolver.resolveClosePrice(
                        quotes,
                        LocalDate.of(2026, 9, 17)
                );

        assertEquals(
                0,
                new BigDecimal("42.00")
                        .compareTo(price)
        );
    }

    @Test
    void shouldReturnNullWhenThereIsNoPreviousQuote() {

        List<HistoricalQuote> quotes =
                createQuotes();

        BigDecimal price =
                resolver.resolveClosePrice(
                        quotes,
                        LocalDate.of(2026, 9, 14)
                );

        assertNull(price);
    }

    @Test
    void shouldReturnNullWhenQuoteListIsEmpty() {

        BigDecimal price =
                resolver.resolveClosePrice(
                        List.of(),
                        LocalDate.of(2026, 9, 18)
                );

        assertNull(price);
    }

    @Test
    void shouldWorkWhenQuotesAreNotOrdered() {

        List<HistoricalQuote> quotes =
                List.of(
                        new HistoricalQuote(
                                LocalDate.of(2026, 9, 18),
                                new BigDecimal("42.26")
                        ),
                        new HistoricalQuote(
                                LocalDate.of(2026, 9, 15),
                                new BigDecimal("40.00")
                        ),
                        new HistoricalQuote(
                                LocalDate.of(2026, 9, 17),
                                new BigDecimal("42.00")
                        ),
                        new HistoricalQuote(
                                LocalDate.of(2026, 9, 16),
                                new BigDecimal("41.00")
                        )
                );

        BigDecimal price =
                resolver.resolveClosePrice(
                        quotes,
                        LocalDate.of(2026, 9, 17)
                );

        assertEquals(
                0,
                new BigDecimal("42.00")
                        .compareTo(price)
        );
    }

    @Test
    void shouldThrowExceptionWhenQuotesAreNull() {

        assertThrows(
                IllegalArgumentException.class,
                () -> resolver.resolveClosePrice(
                        null,
                        LocalDate.of(2026, 9, 18)
                )
        );
    }

    @Test
    void shouldThrowExceptionWhenDateIsNull() {

        assertThrows(
                IllegalArgumentException.class,
                () -> resolver.resolveClosePrice(
                        List.of(),
                        null
                )
        );
    }

    @Test
    void indexedLookupMatchesOriginalForUnsortedDatesGapsDuplicatesAndZeroPrices() {
        LocalDate start = LocalDate.of(2026, 9, 15);
        var quotes = List.of(
                new HistoricalQuote(start.plusDays(3), new BigDecimal("42.26")),
                new HistoricalQuote(start, BigDecimal.ZERO),
                new HistoricalQuote(start, new BigDecimal("999")),
                new HistoricalQuote(start.plusDays(2), new BigDecimal("41.12")));
        var indexed = resolver.index(quotes);
        assertEquals(quotes, indexed);
        for (int offset = -2; offset < 10; offset++) {
            LocalDate date = start.plusDays(offset);
            assertEquals(resolver.resolveClosePrice(quotes, date), resolver.resolveClosePrice(indexed, date));
        }
        assertNull(resolver.resolveClosePrice(resolver.index(List.of()), start));
    }

    @Test
    void indexedLookupDoesNotRescanTheSourceOrShareMutableHistoryAcrossRequests() {
        var rows = new java.util.ArrayList<>(createQuotes());
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        List<HistoricalQuote> source = new java.util.AbstractList<>() {
            @Override public HistoricalQuote get(int index) { reads.incrementAndGet(); return rows.get(index); }
            @Override public int size() { return rows.size(); }
        };
        var indexed = resolver.index(source);
        reads.set(0);
        LocalDate date = LocalDate.of(2026, 9, 18);
        for (int day = 0; day < 1000; day++)
            assertEquals(new BigDecimal("42.26"), resolver.resolveClosePrice(indexed, date.plusDays(day)));
        assertEquals(0, reads.get());
        rows.set(3, new HistoricalQuote(date, new BigDecimal("50.00")));
        assertEquals(new BigDecimal("42.26"), resolver.resolveClosePrice(indexed, date));
        assertEquals(new BigDecimal("50.00"), resolver.resolveClosePrice(resolver.index(source), date));
    }

    private List<HistoricalQuote> createQuotes() {

        return List.of(
                new HistoricalQuote(
                        LocalDate.of(2026, 9, 15),
                        new BigDecimal("40.00")
                ),
                new HistoricalQuote(
                        LocalDate.of(2026, 9, 16),
                        new BigDecimal("41.00")
                ),
                new HistoricalQuote(
                        LocalDate.of(2026, 9, 17),
                        new BigDecimal("42.00")
                ),
                new HistoricalQuote(
                        LocalDate.of(2026, 9, 18),
                        new BigDecimal("42.26")
                )
        );
    }
}
