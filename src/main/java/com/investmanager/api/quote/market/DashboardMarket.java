package com.investmanager.api.quote.market;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.quote.service.B3TradingCalendar;
import com.investmanager.api.quote.service.CotahistArchiveService;
import com.investmanager.api.quote.ticker.MarketTickerResponse;
import com.investmanager.api.shared.integration.IntegrationBudgetFilter;
import com.investmanager.api.valuation.ValuationUnavailableException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.investmanager.api.quote.market.MarketSources.*;

/** Only public pages are shared. Local selection and valuation stay inside the authorized request. */
@Service
public class DashboardMarket {
    public record Alternative(BigDecimal price, String source, Instant fetched) {}
    public record Reference(BigDecimal price, String source, LocalDate session, Instant fetched,
                            Alternative indicative) {
        public Reference(BigDecimal price, String source, LocalDate session, Instant fetched) {
            this(price, source, session, fetched, null);
        }
    }
    private final B3TradingCalendar calendar;
    public synchronized LocalDate lastDue() {
        var due = calendar.lastDue(LocalDate.now(clock));
        for (var page : pages.values()) {
            if (!page.expires().isAfter(clock.instant()) || page.prices().isEmpty()) continue;
            // Each Capital page carries one session for all instruments.
            var date = page.prices().values().iterator().next().session();
            if (date != null && date.isAfter(due) && calendar.session(date)) due = date;
        }
        return due;
    }
    private final MarketSources sources;
    private final CotahistArchiveService archive;
    private final Clock clock;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Feed, CompletableFuture<Page>> pending = new EnumMap<>(Feed.class);
    private final Map<Feed, Page> pages = new EnumMap<>(Feed.class);
    private final Map<Feed, Instant> next = new EnumMap<>(Feed.class);

    public DashboardMarket(MarketSources sources, CotahistArchiveService archive, Clock clock) {
        this.sources = sources;
        this.archive = archive;
        this.clock = clock.withZone(B3TradingCalendar.ZONE);
        this.calendar = Objects.requireNonNullElseGet(archive.calendar(), () -> new B3TradingCalendar(clock, ""));
    }

    @PreDestroy void close() { workers.shutdownNow(); }
    public boolean pricesEnabled() { return sources.pricesEnabled(); }
    public boolean tickerEnabled() { return sources.tickerEnabled(); }

    private synchronized CompletableFuture<Page> request(Feed feed) {
        if (pending.containsKey(feed)) {
            MarketSources.cached(feed, null, "inflight");
            return pending.get(feed);
        }
        Instant now = clock.instant();
        Page stored = pages.get(feed);
        if (stored != null && !stored.expires().isAfter(now)) pages.remove(feed);
        if (now.isBefore(next.getOrDefault(feed, Instant.MIN))) {
            Page cached = pages.get(feed);
            MarketSources.cached(feed, cached, cached == null ? "cooldown" : "hit");
            return CompletableFuture.completedFuture(cached);
        }
        // A visit before 10:00 must not start the 30-minute interval for HG.
        if (feed == Feed.HG && !MarketSources.hgWindowOpen(now)) return CompletableFuture.completedFuture(null);
        var task = CompletableFuture.supplyAsync(() -> sources.load(feed), workers);
        pending.put(feed, task);
        task.whenComplete((page, error) -> {
            synchronized (this) {
                pending.remove(feed);
                Instant at = clock.instant();
                boolean valid = page != null && (!page.prices().isEmpty() || !page.conflicts().isEmpty());
                if (valid && page.expires().isAfter(at)) pages.put(feed, page);
                Instant resume = feed == Feed.HG ? at.plusSeconds(1800)
                        : valid && page.expires().isAfter(at) ? page.expires() : at.plusSeconds(60);
                if (page != null && page.retryAt() != null && page.retryAt().isAfter(resume)) resume = page.retryAt();
                next.put(feed, resume);
            }
        });
        return task;
    }

    private Map<String, Price> snapshot(boolean strip, boolean wait, Map<String, Price> undated) {
        var tasks = new EnumMap<Feed, CompletableFuture<Page>>(Feed.class);
        for (var feed : Feed.values())
            if ((strip || feed != Feed.HG) && sources.enabled(feed)) tasks.put(feed, request(feed));
        if (wait) {
            try {
                CompletableFuture.allOf(tasks.values().toArray(CompletableFuture[]::new)).get(
                        Math.max(1, IntegrationBudgetFilter.remainingNanos(TimeUnit.SECONDS.toNanos(3))),
                        TimeUnit.NANOSECONDS);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException ignored) { /* independent feeds */ }
        }
        Map<String, Price> prices = new HashMap<>();
        Set<String> conflicts = new HashSet<>();
        for (var entry : tasks.entrySet()) {
            var task = entry.getValue();
            if (task.isCompletedExceptionally()) continue;
            Page page = task.getNow(null);
            if (page == null) continue;
            // Conflicts in the anonymous list invalidate only its own undated prices.
            if (entry.getKey() == Feed.PUBLIC_LIST) {
                undated.putAll(page.prices());
                continue;
            }
            conflicts.addAll(page.conflicts());
            page.prices().forEach((symbol, item) -> {
                var existing = prices.putIfAbsent(symbol, item);
                if (existing != null && existing.type() != item.type()) conflicts.add(symbol);
            });
        }
        conflicts.forEach(prices::remove);
        conflicts.forEach(undated::remove);
        undated.forEach(prices::putIfAbsent);
        return prices;
    }

    public Map<String, Reference> references(Map<String, AssetType> requested) {
        if (requested.isEmpty()) return Map.of();
        Map<String, Reference> result = new HashMap<>();
        var today = LocalDate.now(clock);
        var from = LocalDate.MIN;
        try {
            archive.latest(requested.keySet(), from, today).forEach((symbol, last) ->
                    result.put(symbol, new Reference(last.closePrice(), "B3 COTAHIST", last.date(), null)));
        } catch (ValuationUnavailableException unavailable) { /* use authorized alternatives */ }
        if (pricesEnabled()) {
            var due = lastDue();
            var undated = new HashMap<String, Price>();
            boolean needPrices = result.size() < requested.size()
                    || result.values().stream().anyMatch(r -> r.session().isBefore(due));
            var publicPrices = snapshot(false, needPrices, undated);
            // A published dated list also confirms today's session, independently
            // of whether a local annual ZIP has already been refreshed.
            var published = publicPrices.values().stream().map(Price::session).filter(Objects::nonNull)
                    .filter(calendar::session).max(LocalDate::compareTo).orElse(due);
            var latestSession = published.isAfter(due) ? published : due;
            requested.forEach((symbol, type) -> {
                Price candidate = publicPrices.get(symbol);
                if (candidate == null || candidate.type() != type) return;
                Reference dated = result.get(symbol);
                if (candidate.session() != null && calendar.session(candidate.session())
                        && (dated == null || candidate.session().isAfter(dated.session()))) {
                    dated = new Reference(candidate.price(), candidate.source(), candidate.session(), candidate.fetched());
                    result.put(symbol, dated);
                }
                var alternative = undated.get(symbol);
                if (alternative == null || alternative.type() != type) return;
                if (dated == null) {
                    result.put(symbol, new Reference(alternative.price(), alternative.source(), null, alternative.fetched()));
                } else if (dated.session().isBefore(latestSession)) {
                    result.put(symbol, new Reference(dated.price(), dated.source(), dated.session(), dated.fetched(),
                            new Alternative(alternative.price(), alternative.source(), alternative.fetched())));
                }
            });
        }
        return result;
    }

    public MarketTickerResponse ticker(List<String> symbols) {
        var values = snapshot(true, true, new HashMap<>());
        var items = new ArrayList<MarketTickerResponse.Item>();
        for (var symbol : symbols) {
            var item = values.get(symbol);
            if (item == null) continue;
            String kind = switch (symbol) {
                case "EUR", "USD" -> "CURRENCY";
                case "IBOV", "IFIX" -> "INDEX";
                default -> "STOCK";
            };
            if ("STOCK".equals(kind) && item.type() != ("IVVB11".equals(symbol) ? AssetType.ETF : AssetType.STOCK)) continue;
            items.add(new MarketTickerResponse.Item(symbol, kind, kind.equals("INDEX") ? null : "BRL",
                    item.price(), item.change(), null, item.source(), item.session(), item.fetched(), item.sell()));
        }
        return new MarketTickerResponse(List.copyOf(items), clock.instant(), true);
    }
}
