package com.investmanager.api.quote.service;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.quote.client.dto.BrapiHistoricalResponse;
import com.investmanager.api.quote.client.mapper.BrapiHistoricalQuoteMapper;
import com.investmanager.api.quote.client.mapper.BrapiHistoricalRangeMapper;
import com.investmanager.api.quote.exception.QuoteNotFoundException;
import com.investmanager.api.quote.model.HistoricalQuote;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.investmanager.api.shared.integration.MarketDataCache;
import com.investmanager.api.shared.integration.IntegrationProperties;
import com.investmanager.api.shared.integration.IntegrationBudgetFilter;
import com.investmanager.api.shared.integration.InFlight;
import com.investmanager.api.valuation.ValuationUnavailableException;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;
import java.time.ZoneId;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import java.time.LocalDate;
import java.util.List;

@Service
public class HistoricalQuoteService {

    private static final String DAILY_INTERVAL = "1d";

    public void prepareHistoricalQuotes(java.util.Collection<String> symbols, LocalDate from, LocalDate to) {
        quoteSupport.prepare(symbols);
        LocalDate today = LocalDate.now(MARKET);
        if (cotahist != null) {
            try {
                cotahist.prepare(symbols, from, to);
            } catch (ValuationUnavailableException unavailable) {
                if (from.isBefore(today.minusMonths(3))) throw unavailable;
                // Inside the free window a damaged optional archive must not block Brapi.
                return;
            }
        }
        if (cache != null && !to.isBefore(today.minusMonths(3)))
            cache.prefetch(symbols.stream().map(s -> key(s, "3mo", today)).toList());
    }

    private final BrapiClient brapiClient;
    private final AssetQuoteSupport quoteSupport;
    private final BrapiHistoricalQuoteMapper historicalQuoteMapper;
    private final BrapiHistoricalRangeMapper historicalRangeMapper;

    private final MarketDataCache cache;
    private final CotahistArchiveService cotahist;
    private final B3TradingCalendar calendar;
    public B3TradingCalendar calendar() { return calendar; }
    private final IntegrationProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();
    private static final ZoneId MARKET = ZoneId.of("America/Sao_Paulo");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HistoricalQuoteService.class);
    private final InFlight<String, Series> inFlight = new InFlight<>();

    // A provider response for a narrower range must never serve a different slice.
    private record Series(String restrictedTo, List<HistoricalQuote> points) {
        boolean accepts(String slice) { return restrictedTo == null || restrictedTo.equals(slice); }
    }

    public HistoricalQuoteService(
            BrapiClient brapiClient,
            BrapiHistoricalQuoteMapper historicalQuoteMapper,
            BrapiHistoricalRangeMapper historicalRangeMapper,
            AssetQuoteSupport quoteSupport) {

        this(brapiClient, historicalQuoteMapper, historicalRangeMapper, quoteSupport, null, new IntegrationProperties(), null);
    }

    public HistoricalQuoteService(BrapiClient brapiClient, BrapiHistoricalQuoteMapper historicalQuoteMapper,
            BrapiHistoricalRangeMapper historicalRangeMapper, AssetQuoteSupport quoteSupport,
            MarketDataCache cache, IntegrationProperties properties) {
        this(brapiClient, historicalQuoteMapper, historicalRangeMapper, quoteSupport, cache, properties, null);
    }

    @Autowired
    public HistoricalQuoteService(BrapiClient brapiClient, BrapiHistoricalQuoteMapper historicalQuoteMapper,
            BrapiHistoricalRangeMapper historicalRangeMapper, AssetQuoteSupport quoteSupport,
            MarketDataCache cache, IntegrationProperties properties, CotahistArchiveService cotahist) {
        this.cotahist = cotahist;
        this.calendar = java.util.Objects.requireNonNullElseGet(
                cotahist == null ? null : cotahist.calendar(), B3TradingCalendar::new);
        this.cache = cache;
        this.properties = properties;
        this.brapiClient = brapiClient;
        this.quoteSupport = quoteSupport;
        this.historicalQuoteMapper = historicalQuoteMapper;
        this.historicalRangeMapper = historicalRangeMapper;
    }

    public List<HistoricalQuote> getHistoricalQuotes(
            String symbol,
            PortfolioHistoryPeriod period,
            PortfolioHistoryGranularity granularity) {

        if (period == PortfolioHistoryPeriod.CUSTOM) {
            throw new IllegalArgumentException(
                    "Período CUSTOM requer data inicial e data final"
            );
        }

        String range =
                historicalRangeMapper.toRange(period);

        symbol = quoteSupport.requireSupported(symbol);

        return series(symbol, range, null, null);
    }

    public List<HistoricalQuote> getHistoricalQuotes(
            String symbol,
            LocalDate startDate,
            LocalDate endDate,
            PortfolioHistoryGranularity granularity) {

        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException(
                    "Datas inicial e final são obrigatórias"
            );
        }

        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException(
                    "Data final não pode ser anterior à data inicial"
            );
        }

        symbol = quoteSupport.requireSupported(symbol);

        LocalDate boundary = LocalDate.now(MARKET).minusMonths(3);
        boolean needsArchive = startDate.isBefore(boundary);
        // A new year may be entirely inside the rolling window, before publication of its first ZIP.
        LocalDate archiveEnd = endDate;
        if (needsArchive && endDate.getYear() > boundary.getYear() && cotahist != null
                && !cotahist.coversRequiredYears(endDate.withDayOfYear(1), endDate)) {
            archiveEnd = endDate.withDayOfYear(1).minusDays(1);
        }
        List<HistoricalQuote> local;
        try {
            local = cotahist == null ? List.of() : cotahist.quotes(symbol, startDate, archiveEnd);
        } catch (ValuationUnavailableException unavailable) {
            if (needsArchive) throw unavailable;
            local = List.of();
        }
        if (needsArchive && local.isEmpty()) {
            var missing = new java.util.ArrayList<Integer>();
            for (int year = startDate.getYear(); year <= archiveEnd.getYear(); year++) {
                if (cotahist == null || !cotahist.coversRequiredYears(
                        LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31))) missing.add(year);
            }
            throw new ValuationUnavailableException(missing.isEmpty()
                    ? "COTAHIST não contém cotações para " + symbol + " no intervalo solicitado"
                    : "Histórico oficial de " + symbol + " indisponível para os anos: " + missing
                            + ". Forneça os arquivos COTAHIST correspondentes.");
        }
        if (!local.isEmpty()) {
            var latest = local.getLast().date();
            log.debug("trace={} period={} symbol={} source=B3 from={} to={} asOf={}",
                    IntegrationBudgetFilter.trace(), IntegrationBudgetFilter.period(), symbol, startDate, endDate, latest);
            // Only refresh a due boundary inside the free window. Portfolio coverage
            // checks every interior session separately, including cache hits.
            if (endDate.isBefore(boundary) || !latest.isBefore(calendar.lastDue(endDate))
                    && (needsArchive || !local.getFirst().date().isAfter(calendar.firstOnOrAfter(startDate))))
                return local;
        }
        LocalDate from = needsArchive ? boundary : startDate;
        try {
            var recent = series(symbol, "3mo", from, endDate).stream()
                    .filter(p -> !p.date().isBefore(from) && !p.date().isAfter(endDate)).toList();
            if (local.isEmpty()) return recent;
            var merged = new TreeMap<LocalDate, HistoricalQuote>();
            local.forEach(p -> merged.put(p.date(), p));
            recent.forEach(p -> merged.putIfAbsent(p.date(), p));
            return List.copyOf(merged.values());
        } catch (RuntimeException failure) {
            if (local.isEmpty()) throw failure;
            if (failure instanceof com.investmanager.api.shared.integration.ExternalIntegrationException external
                    && "interrupted".equals(external.category())) throw failure;
            log.warn("trace={} symbol={} supplement=unavailable asOf={} category={}",
                    IntegrationBudgetFilter.trace(), symbol, local.getLast().date(), failure.getClass().getSimpleName());
            return local;
        }
    }

    private static String key(String symbol, String range, LocalDate today) {
        return "history:v3:" + symbol + ":" + range + ":" + DAILY_INTERVAL + ":" + today;
    }

    private List<HistoricalQuote> series(String symbol, String range, LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(MARKET);
        String key = key(symbol, range, today);
        String slice = from + ":" + to;
        long start = System.nanoTime();
        String[] outcome = {"wait"};
        Series result = null;
        try {
            result = inFlight.load(key, properties.getBrapi().getOperationTimeoutMs(), () -> {
                outcome[0] = "miss";
                String value = cache == null ? null : cache.get(key);
                if (value != null) {
                    try {
                        Series saved = json.readValue(value, Series.class);
                        if (saved != null && saved.points() != null && !saved.points().isEmpty()
                                && saved.points().stream().allMatch(p -> p != null && p.date() != null
                                && !p.date().isAfter(today) && p.closePrice() != null && p.closePrice().signum() >= 0)) {
                            if (saved.accepts(slice)) {
                                outcome[0] = "hit";
                                return saved;
                            }
                        } else cache.invalidEntry();
                    } catch (tools.jackson.core.JacksonException invalid) { cache.invalidEntry(); }
                }
                return fetch(symbol, range, today, slice, key);
            });
            if (!result.accepts(slice)) {
                outcome[0] = "miss";
                result = fetch(symbol, range, today, slice, key);
            }
            return result.points();
        } finally {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (log.isDebugEnabled()) log.debug("trace={} period={} symbol={} source=Brapi range={} interval=1d from={} to={} asOf={} cache={} waitMs={} elapsedMs={}",
                    IntegrationBudgetFilter.trace(), IntegrationBudgetFilter.period(), symbol, range, from, to,
                    result == null ? null : result.points().stream().map(HistoricalQuote::date).max(LocalDate::compareTo).orElse(null),
                    outcome[0], outcome[0].equals("wait") ? elapsed : 0, elapsed);
        }
    }

    private Series fetch(String symbol, String range, LocalDate today, String slice, String key) {
        var response = brapiClient.getHistoricalQuotes(symbol, range, DAILY_INTERVAL);
        var points = mapHistoricalQuotes(symbol, response);
        var data = response.results().getFirst().data();
        if (data.usedInterval() != null && !DAILY_INTERVAL.equals(data.usedInterval())
                || points.stream().anyMatch(p -> p.date().isAfter(today)))
            throw new IllegalStateException("Intervalo histórico inválido");
        boolean narrower = data.usedRange() != null && !range.equals(data.usedRange());
        if ("3mo".equals(range)) {
            // A truncated response may supply observations for this slice only. Do not
            // promote it to a rolling cache hit across periods or fill absent sessions.
            var first = calendar.firstOnOrAfter(today.minusMonths(3));
            var last = calendar.lastDue(today);
            narrower |= points.stream().noneMatch(p -> !p.date().isAfter(first))
                    || points.stream().noneMatch(p -> !p.date().isBefore(last));
        }
        var result = new Series(narrower ? slice : null, points);
        if (cache != null && !points.isEmpty())
            cache.put(key, json.writeValueAsString(result), Duration.ofSeconds(properties.getHistoryTtlSeconds()));
        return result;
    }

    private List<HistoricalQuote> mapHistoricalQuotes(
            String symbol,
            BrapiHistoricalResponse response) {

        if (response == null || response.results() == null) {
            throw new IllegalStateException("Resposta histórica inválida do provedor de cotações");
        }
        if (response.results().isEmpty()) {

            throw new QuoteNotFoundException(symbol);
        }

        var result =
                response.results().getFirst();

        if (result == null || result.data() == null || result.data().historicalDataPrice() == null
                || result.data().historicalDataPrice().stream()
                        .anyMatch(price -> price == null || price.date() == null || price.close() == null || price.close().signum() < 0)) {
            throw new IllegalStateException("Resposta histórica inválida do provedor de cotações");
        }
        if (result.data().historicalDataPrice().isEmpty()) {

            throw new QuoteNotFoundException(symbol);
        }

        return result.data()
                .historicalDataPrice()
                .stream()
                .map(
                        historicalQuoteMapper
                                ::toHistoricalQuote
                )
                .toList();
    }
}
