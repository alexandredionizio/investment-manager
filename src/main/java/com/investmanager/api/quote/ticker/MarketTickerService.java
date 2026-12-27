package com.investmanager.api.quote.ticker;

import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.quote.exception.QuoteNotFoundException;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import com.investmanager.api.shared.integration.IntegrationProperties;
import com.investmanager.api.shared.integration.MarketDataCache;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.investmanager.api.quote.client.dto.BrapiQuoteResponse;
import com.investmanager.api.shared.integration.IntegrationBudgetFilter;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Service
public class MarketTickerService {
    private static final Logger log = LoggerFactory.getLogger(MarketTickerService.class);
    static final List<String> SYMBOLS = List.of("IBOV", "IFIX", "EUR", "USD", "IVVB11", "PETR4", "VALE3",
            "ITUB4", "WEGE3", "TAEE11", "BBAS3", "BBDC3", "PSSA3", "B3SA3", "KLBN11");
    private static final String CACHE_KEY = "market-ticker:brapi:v2";
    private static final Duration PARTIAL_TTL = Duration.ofSeconds(60);
    private final BrapiClient client;
    private final MarketDataCache cache;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration ttl;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile MarketTickerResponse snapshot;
    private volatile Instant expiresAt = Instant.MIN;

    public MarketTickerService(BrapiClient client, MarketDataCache cache, ObjectMapper json,
                               Clock clock, IntegrationProperties properties) {
        this.client = client;
        this.cache = cache;
        this.json = json;
        this.clock = clock;
        ttl = Duration.ofSeconds(Math.max(60, properties.getQuoteTtlSeconds()));
    }

    // Shared across portfolios/users. No portfolio writes or persistence transactions.
    @org.springframework.beans.factory.annotation.Autowired
    private com.investmanager.api.quote.market.DashboardMarket market;

    public MarketTickerResponse getTicker() {
        if (market != null && market.tickerEnabled()) return market.ticker(SYMBOLS);
        if (clock.instant().isBefore(expiresAt)) return snapshot;
        if (!refreshLock.tryLock()) return snapshot != null ? snapshot : new MarketTickerResponse(List.of(), clock.instant());
        try {
            if (clock.instant().isBefore(expiresAt)) return snapshot;
            String cached = cache.get(CACHE_KEY);
            if (cached != null) {
                try {
                    var value = json.readValue(cached, MarketTickerResponse.class);
                    if (validSnapshot(value) && value.fetchedAt().plus(value.items().size() == SYMBOLS.size() ? ttl : PARTIAL_TTL).isAfter(clock.instant())) {
                        snapshot = value;
                        expiresAt = value.fetchedAt().plus(value.items().size() == SYMBOLS.size() ? ttl : PARTIAL_TTL);
                        return value;
                    }
                    cache.invalidEntry();
                } catch (RuntimeException invalid) { cache.invalidEntry(); }
            }
            Map<String, MarketTickerResponse.Item> items = new HashMap<>();
            // Bulk first. On failed/partial batches, isolate affected symbols without
            // discarding the healthy quotes. Stop on rate limits or exhausted budget.
            var stocks = SYMBOLS.subList(4, SYMBOLS.size());
            for (int start = 0; start < stocks.size(); start += 10) {
                var batch = stocks.subList(start, Math.min(start + 10, stocks.size()));
                fetchStocks(items, batch, true);
            }
            addIndex(items, "IBOV", "^BVSP");
            addIndex(items, "IFIX", "IFIX.SA");
            var currencies = available("currencies", client::getTickerCurrencies);
            if (currencies != null && currencies.currency() != null) {
                for (var value : currencies.currency()) {
                    if (value == null || !"BRL".equals(value.toCurrency())
                            || !("EUR".equals(value.fromCurrency()) || "USD".equals(value.fromCurrency()))) continue;
                    add(items, value.fromCurrency(), "CURRENCY", value.bidPrice(),
                            value.percentageChange(), value.updatedAtTimestamp());
                }
            }
            // Some providers accept one currency pair but not both in a single GET.
            for (String currency : List.of("EUR", "USD")) {
                if (items.containsKey(currency) || !hasBudget()) continue;
                var individual = available("currency_" + currency,
                        () -> client.getTickerCurrency(currency + "-BRL"));
                if (individual == null || individual.currency() == null) continue;
                for (var quote : individual.currency()) {
                    if (quote != null && currency.equals(quote.fromCurrency()) && "BRL".equals(quote.toCurrency()))
                        add(items, currency, "CURRENCY", quote.bidPrice(), quote.percentageChange(), quote.updatedAtTimestamp());
                }
            }
            snapshot = new MarketTickerResponse(SYMBOLS.stream().map(items::get).filter(Objects::nonNull).toList(), clock.instant());
            // Cache failures too, so an unavailable provider is not hammered by every user.
            Duration lifetime = snapshot.items().size() == SYMBOLS.size() ? ttl : PARTIAL_TTL;
            expiresAt = snapshot.fetchedAt().plus(lifetime);
            cache.put(CACHE_KEY, json.writeValueAsString(snapshot), lifetime);
            return snapshot;
        } finally { refreshLock.unlock(); }
    }

    private void addIndex(Map<String, MarketTickerResponse.Item> items, String label, String symbol) {
        var response = available("index_" + label, () -> client.getTickerIndex(symbol));
        if (response == null || response.results() == null) return;
        for (var value : response.results()) {
            if (value == null || !symbol.equals(value.symbol())) continue;
            add(items, label, "INDEX", value.regularMarketPrice(), value.regularMarketChangePercent(), value.regularMarketTime());
        }
    }

    private void add(Map<String, MarketTickerResponse.Item> items, String symbol, String kind,
                     BigDecimal price, BigDecimal change, String timestamp) {
        if (price == null || price.signum() <= 0 || change == null) return;
        items.put(symbol, new MarketTickerResponse.Item(symbol, kind, "INDEX".equals(kind) ? null : "BRL",
                price, change, quotedAt(timestamp), "BRAPI"));
    }

    private static Instant quotedAt(String value) {
        if (value == null || value.isBlank()) return null;
        try { return value.matches("[0-9]+") ? Instant.ofEpochSecond(Long.parseLong(value)) : Instant.parse(value); }
        catch (RuntimeException invalid) { return null; }
    }

    /** A failed multi-symbol request must not discard all other symbols in the batch. */
    private void fetchStocks(Map<String, MarketTickerResponse.Item> items, List<String> batch, boolean allowFallback) {
        if (batch.isEmpty() || !hasBudget()) return;
        BrapiQuoteResponse response;
        try {
            response = client.getTickerStocks(String.join(",", batch));
        } catch (ExternalIntegrationException error) {
            log.warn("marketTickerUnavailable operation=stocks_batch_{} status={} category={}",
                    batch.size(), error.status(), error.category());
            // Authentication failures and rate limits apply to the account, not a batch.
            // Never amplify them into eleven more requests.
            if (Set.of("http_401", "http_403", "http_429", "http_502", "http_503", "http_504",
                    "timeout", "operation_timeout", "request_budget", "capacity_timeout", "connection", "dns", "tls")
                    .contains(error.category())) return;
            response = null;
        } catch (QuoteNotFoundException missingQuote) {
            log.info("marketTickerUnavailable operation=stocks_batch_{} category=not_found", batch.size());
            response = null;
        }
        if (response != null && response.results() != null) {
            for (var result : response.results()) {
                if (result == null || !batch.contains(result.symbol()) || result.data() == null) continue;
                var data = result.data();
                if (!"BRL".equals(data.currency())) continue;
                add(items, result.symbol(), "STOCK", data.regularMarketPrice(),
                        data.regularMarketChangePercent(), data.regularMarketTime());
            }
        }
        if (!allowFallback || batch.size() == 1 || !hasBudget()) return;
        // Try each missing symbol once. Do not retry valid symbols or fill gaps with fake prices.
        var missing = batch.stream().filter(symbol -> !items.containsKey(symbol)).toList();
        if (!missing.isEmpty()) {
            log.info("marketTickerMissingQuotes batchSize={} missingCount={} symbols={}",
                    batch.size(), missing.size(), missing);
            for (String symbol : missing) {
                if (!hasBudget()) break;
                fetchStocks(items, List.of(symbol), false);
            }
        }
    }

    private static boolean hasBudget() {
        return IntegrationBudgetFilter.remainingNanos(TimeUnit.SECONDS.toNanos(5))
                > TimeUnit.MILLISECONDS.toNanos(500);
    }

    private static <T> T available(String operation, Supplier<T> request) {
        try { return request.get(); }
        catch (ExternalIntegrationException unavailable) {
            log.warn("marketTickerUnavailable operation={} status={} category={}",
                    operation, unavailable.status(), unavailable.category());
            return null;
        } catch (QuoteNotFoundException missing) {
            log.info("marketTickerUnavailable operation={} category=not_found", operation);
            return null;
        }
    }

    private static boolean validSnapshot(MarketTickerResponse value) {
        return value != null && value.fetchedAt() != null && value.items() != null
                && value.items().stream().allMatch(item -> item != null && SYMBOLS.contains(item.symbol())
                && item.price() != null && item.price().signum() > 0 && item.changePercent() != null
                && ("INDEX".equals(item.kind()) || (("STOCK".equals(item.kind()) || "CURRENCY".equals(item.kind()))
                    && "BRL".equals(item.currency()))));
    }
}
