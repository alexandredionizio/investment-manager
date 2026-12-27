package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.benchmark.exception.BenchmarkHistoryIncompleteException;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.benchmark.repository.BenchmarkQuoteRepository;
import com.investmanager.api.shared.integration.ExternalIntegrationException;

import java.time.LocalDate;
import java.util.List;
import java.util.TreeMap;
import java.util.function.BiFunction;

/** Identifies candidate gaps; publication dates are confirmed independently for each provider. */
final class BenchmarkHistoryGapDetector {
    private final BenchmarkQuoteRepository repository;
    private final BenchmarkCalendar calendar = new BenchmarkCalendar();

    BenchmarkHistoryGapDetector(BenchmarkQuoteRepository repository) {
        this.repository = repository;
    }

    List<BenchmarkQuote> verify(BenchmarkType benchmark, LocalDate start, LocalDate end,
                               List<BenchmarkQuote> quotes,
                               BiFunction<LocalDate, LocalDate, List<BenchmarkQuote>> source) {
        var stored = index(benchmark, quotes);
        // Neighbours expose gaps even when the requested interval contains no stored rows.
        if (!stored.containsKey(start)) {
            repository.findTopByBenchmarkAndDateLessThanEqualOrderByDateDesc(benchmark, start)
                    .ifPresent(q -> stored.put(q.getDate(), q));
        }
        if (!stored.containsKey(end)) {
            repository.findTopByBenchmarkAndDateGreaterThanEqualOrderByDateAsc(benchmark, end)
                    .ifPresent(q -> stored.put(q.getDate(), q));
        }

        LocalDate verificationStart = null;
        LocalDate verificationEnd = null;
        LocalDate previous = null;
        for (LocalDate date : stored.keySet()) {
            if (previous != null) {
                LocalDate gapStart = previous.plusDays(1).isBefore(start) ? start : previous.plusDays(1);
                LocalDate gapEnd = date.minusDays(1).isAfter(end) ? end : date.minusDays(1);
                if (!gapStart.isAfter(gapEnd) && gapStart.datesUntil(gapEnd.plusDays(1))
                        .anyMatch(day -> calendar.expected(benchmark, day))) {
                    if (verificationStart == null) verificationStart = previous;
                    verificationEnd = date;
                }
            }
            previous = date;
        }

        if (verificationStart != null) {
            var published = index(benchmark, source.apply(verificationStart, verificationEnd));
            // A truncated/empty provider range cannot establish that a gap is a holiday.
            if (!published.keySet().containsAll(stored.subMap(verificationStart, true, verificationEnd, true).keySet())) {
                throw new ExternalIntegrationException(502, "incomplete_benchmark_coverage");
            }
            var missing = published.keySet().stream()
                    .filter(date -> !date.isBefore(start) && !date.isAfter(end))
                    .filter(date -> !stored.containsKey(date))
                    .toList();
            if (!missing.isEmpty()) throw new BenchmarkHistoryIncompleteException(benchmark, missing);
        }

        return stored.subMap(start, true, end, true).values().stream().toList();
    }

    record Coverage(java.util.SortedMap<LocalDate, List<LocalDate>> gaps, int avoided) {}

    static Coverage coverage(BenchmarkType type, LocalDate start, LocalDate end,
                             java.util.Set<LocalDate> storedDates, BenchmarkCalendar calendar) {
        var quarters = new TreeMap<LocalDate, List<LocalDate>>();
        var weekdayCandidates = new java.util.HashSet<LocalDate>();
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            if (storedDates.contains(date)) continue;
            var quarter = LocalDate.of(date.getYear(), ((date.getMonthValue() - 1) / 3) * 3 + 1, 1);
            // Compare with the former weekday heuristic for telemetry only.
            if (date.getDayOfWeek().getValue() <= 5) weekdayCandidates.add(quarter);
            if (calendar.expected(type, date))
                quarters.computeIfAbsent(quarter, ignored -> new java.util.ArrayList<>()).add(date);
        }
        weekdayCandidates.removeAll(quarters.keySet());
        return new Coverage(quarters, weekdayCandidates.size());
    }

    private static TreeMap<LocalDate, BenchmarkQuote> index(BenchmarkType benchmark, List<BenchmarkQuote> quotes) {
        if (quotes == null) throw new ExternalIntegrationException(502, "invalid_benchmark_history");
        var result = new TreeMap<LocalDate, BenchmarkQuote>();
        for (var quote : quotes) {
            if (quote == null || quote.getBenchmark() != benchmark || quote.getDate() == null || quote.getValue() == null) {
                throw new ExternalIntegrationException(502, "invalid_benchmark_history");
            }
            var previous = result.putIfAbsent(quote.getDate(), quote);
            if (previous != null && previous.getValue().compareTo(quote.getValue()) != 0) {
                throw new ExternalIntegrationException(502, "conflicting_benchmark_history");
            }
        }
        return result;
    }
}
