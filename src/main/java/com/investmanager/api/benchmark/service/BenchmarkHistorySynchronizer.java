package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.benchmark.exception.BenchmarkHistoryIncompleteException;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.benchmark.repository.BenchmarkQuoteRepository;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import com.investmanager.api.shared.integration.MarketDataCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import com.investmanager.api.benchmark.service.BenchmarkCoverageChecks.Window;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/** Calendar-first local coverage. A missing expected publication always remains a gap. */
@Service
public class BenchmarkHistorySynchronizer {
    private static final int MAX_FETCHES = 4;
    private final BenchmarkQuoteRepository repository;
    private final BenchmarkQuoteWriter writer;
    private final MarketDataCache cache;
    private final Clock clock;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BenchmarkHistorySynchronizer.class);
    private final BenchmarkCalendar calendar;
    private final BenchmarkCoverageChecks checks;
    private final ScheduledExecutorService recovery = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("benchmark-recovery").factory());
    private record Job(BenchmarkType type, LocalDate start, LocalDate end) {}
    private final Set<Job> pending = ConcurrentHashMap.newKeySet();

    @Autowired
    public BenchmarkHistorySynchronizer(BenchmarkQuoteRepository repository, BenchmarkQuoteWriter writer,
            MarketDataCache cache, BenchmarkCalendar calendar, BenchmarkCoverageChecks checks) {
        this(repository, writer, cache, Clock.system(ZoneId.of("America/Sao_Paulo")), calendar, checks);
    }

    BenchmarkHistorySynchronizer(BenchmarkQuoteRepository repository, BenchmarkQuoteWriter writer,
            MarketDataCache cache, Clock clock) {
        this(repository, writer, cache, clock, new BenchmarkCalendar(), null);
    }

    BenchmarkHistorySynchronizer(BenchmarkQuoteRepository repository, BenchmarkQuoteWriter writer,
            MarketDataCache cache, Clock clock, BenchmarkCalendar calendar, BenchmarkCoverageChecks checks) {
        this.repository = repository;
        this.writer = writer;
        this.cache = cache;
        this.clock = clock;
        this.calendar = calendar;
        this.checks = checks;
    }

    @jakarta.annotation.PreDestroy void stop() { recovery.shutdownNow(); }

    List<BenchmarkQuote> local(BenchmarkType type, LocalDate start, LocalDate end) {
        return repository.findByBenchmarkAndDateBetweenOrderByDateAsc(type, start, end);
    }

    // Both the HTTP callback and the cache run outside the short writer transactions.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<BenchmarkQuote> load(BenchmarkType type, LocalDate start, LocalDate end,
            BiFunction<LocalDate, LocalDate, List<BenchmarkQuote>> source) {
        if (start == null || end == null || start.isAfter(end))
            throw new IllegalArgumentException("Intervalo de benchmark inválido");
        LocalDate today = LocalDate.now(clock);
        if (start.isAfter(today)) return List.of();
        LocalDate effectiveEnd = end.isAfter(today) ? today : end;
        var stored = index(type, local(type, start, effectiveEnd));
        var coverage = BenchmarkHistoryGapDetector.coverage(type, start, effectiveEnd, stored.keySet(), calendar);
        var gaps = coverage.gaps();
        int avoided = coverage.avoided();
        int missing = gaps.values().stream().mapToInt(List::size).sum();
        int expected = stored.size() + missing;
        int fetches = 0;
        String outcome = "local";
        try {
            if (gaps.isEmpty()) return List.copyOf(stored.values());
            var checked = checks == null ? Map.<Window,String>of() : checks.active(type, start, effectiveEnd, clock.instant());
            for (var entry : gaps.entrySet()) {
                LocalDate quarter = entry.getKey();
                LocalDate from = quarter.isBefore(start) ? start : quarter;
                LocalDate last = quarter.plusMonths(3).minusDays(1);
                LocalDate to = last.isAfter(effectiveEnd) ? effectiveEnd : last;
                var window = new Window(from, to);
                var existing = stored.subMap(from, true, to, true);
                // Any change in expected or observed dates invalidates the durable retry delay.
                if (entry.getValue().toString().equals(checked.get(window))) {
                    avoided++;
                    outcome = "recheck_deferred";
                    continue;
                }
                String key = "benchmark:history:v2:" + type + ":" + from + ":" + to;
                var published = readCache(type, cache.get(key), from, to);
                if (published != null && !published.keySet().containsAll(existing.keySet())) published = null;
                boolean fetched = published == null;
                if (!fetched) avoided++;
                if (fetched) {
                    if (fetches == MAX_FETCHES) {
                        outcome = "pending";
                        resume(new Job(type, from, effectiveEnd), source);
                        throw new BenchmarkHistoryIncompleteException("Sincronização histórica de " + type
                                + " pendente. A recuperação continuará em lotes.");
                    }
                    fetches++;
                    outcome = "refresh";
                    published = index(type, source.apply(from, to));
                    if (published.keySet().stream().anyMatch(d -> d.isBefore(from) || d.isAfter(to)))
                        throw invalid("invalid_benchmark_date");
                    if (!published.keySet().containsAll(existing.keySet())) {
                        if (type != BenchmarkType.IBOV) throw invalid("incomplete_benchmark_coverage");
                        existing.forEach(published::putIfAbsent);
                    }
                }
                var additions = published.values().stream().filter(q -> !existing.containsKey(q.getDate())).toList();
                if (!additions.isEmpty()) {
                    writer.insertMissing(additions);
                    var persisted = index(type, local(type, from, to));
                    var failed = published.keySet().stream().filter(d -> !persisted.containsKey(d)).toList();
                    if (!failed.isEmpty()) throw new BenchmarkHistoryIncompleteException(type, failed);
                    stored.putAll(persisted);
                }
                var unresolved = entry.getValue().stream().filter(d -> !stored.containsKey(d)).toList();
                if (fetched && !unresolved.isEmpty()) {
                    // No proof of closure. Persist a finite retry time, not a zero or a carry.
                    Duration ttl = to.isBefore(today.minusDays(7)) ? Duration.ofHours(24) : Duration.ofMinutes(5);
                    Instant now = clock.instant();
                    if (checks != null) checks.record(type, window, unresolved.toString(), now, now.plus(ttl));
                    cache.put(key, encode(existing.values()), ttl);
                    outcome = "gap";
                }
            }
            return List.copyOf(stored.values());
        } catch (ExternalIntegrationException failure) {
            outcome = failure.category();
            throw failure;
        } finally {
            log.info("benchmark={} from={} to={} expected={} found={} gaps={} avoided={} windowFetches={} outcome={}",
                    type, start, effectiveEnd, expected, expected - missing, missing,
                    avoided, fetches, outcome);
        }
    }

    // Only continue the untouched suffix, never restart from the oldest gap.
    // No portfolio, user or credential data is retained in the job.
    private void resume(Job job, BiFunction<LocalDate, LocalDate, List<BenchmarkQuote>> source) {
        if (!pending.add(job)) return;
        recovery.schedule(() -> {
            try {
                load(job.type(), job.start(), job.end(), source);
            } catch (BenchmarkHistoryIncompleteException next) {
                log.info("benchmark={} recovery=pending", job.type());
            } catch (RuntimeException failure) {
                log.warn("benchmark={} recovery=failed reason={}", job.type(), failure.getClass().getSimpleName());
            } finally {
                pending.remove(job);
            }
        }, 2, TimeUnit.SECONDS);
    }

    private TreeMap<LocalDate, BenchmarkQuote> readCache(BenchmarkType type, String value, LocalDate from, LocalDate to) {
        if (value == null) return null;
        try {
            if (!value.startsWith("v1\n")) throw new IllegalArgumentException();
            var quotes = new ArrayList<BenchmarkQuote>();
            for (String line : value.substring(3).split("\n")) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("=", -1);
                if (parts.length != 2) throw new IllegalArgumentException();
                LocalDate date = LocalDate.parse(parts[0]);
                if (date.isBefore(from) || date.isAfter(to)) throw new IllegalArgumentException();
                quotes.add(new BenchmarkQuote(type, date, new BigDecimal(parts[1])));
            }
            return index(type, quotes);
        } catch (RuntimeException invalidCache) {
            cache.invalidEntry();
            return null;
        }
    }

    static TreeMap<LocalDate, BenchmarkQuote> index(BenchmarkType type, List<BenchmarkQuote> quotes) {
        if (quotes == null) throw invalid("invalid_benchmark_history");
        var result = new TreeMap<LocalDate, BenchmarkQuote>();
        for (var q : quotes) {
            if (q == null || q.getBenchmark() != type || q.getDate() == null || q.getValue() == null
                    || (type == BenchmarkType.IBOV ? q.getValue().signum() <= 0 : q.getValue().compareTo(new BigDecimal("-100")) <= 0)
                    || q.getValue().stripTrailingZeros().scale() > 8
                    || q.getValue().abs().compareTo(new BigDecimal("100000000000")) >= 0)
                throw invalid("invalid_benchmark_history");
            var previous = result.putIfAbsent(q.getDate(), q);
            if (previous != null && previous.getValue().compareTo(q.getValue()) != 0)
                throw invalid("conflicting_benchmark_history");
        }
        return result;
    }

    private static String encode(Collection<BenchmarkQuote> quotes) {
        return "v1\n" + quotes.stream().map(q -> q.getDate() + "=" + q.getValue().toPlainString())
                .collect(Collectors.joining("\n"));
    }
    private static ExternalIntegrationException invalid(String category) {
        return new ExternalIntegrationException(502, category);
    }
}
