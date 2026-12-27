package com.investmanager.api.quote.service;

import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.quote.client.dto.BrapiQuoteResponse;
import com.investmanager.api.quote.client.dto.BrapiQuoteResult;
import com.investmanager.api.quote.exception.QuoteNotFoundException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.investmanager.api.shared.integration.MarketDataCache;
import com.investmanager.api.shared.integration.IntegrationProperties;

import java.math.BigDecimal;
import com.investmanager.api.shared.integration.InFlight;
import com.investmanager.api.shared.integration.IntegrationBudgetFilter;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import org.springframework.web.client.RestClientException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

@Service
public class QuoteService {

    private final BrapiClient brapiClient;
    private final AssetQuoteSupport quoteSupport;
    private final MarketDataCache cache;
    private final IntegrationProperties properties;

    public QuoteService(BrapiClient brapiClient, StringRedisTemplate redis, AssetQuoteSupport support) {
        this(brapiClient, new MarketDataCache(redis), support, new IntegrationProperties());
    }
    @Autowired
    public QuoteService(BrapiClient brapiClient, MarketDataCache cache, AssetQuoteSupport support, IntegrationProperties properties) {
        this.brapiClient = brapiClient;
        this.cache = cache;
        this.quoteSupport = support;
        this.properties = properties;
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QuoteService.class);
    private final InFlight<String, Snapshot> pending = new InFlight<>();
    public record Snapshot(BigDecimal price, Instant referenceTime, Instant fetchedAt, boolean stale) {}

    public void prepare(Collection<String> symbols) {
        quoteSupport.prepare(symbols);
        cache.prefetch(symbols.stream().flatMap(s -> java.util.stream.Stream.of(
                "quote:brl:v2:" + s, "quote:brl:last:" + s)).toList());
    }

    public String supported(String ticker) { return quoteSupport.requireSupported(ticker); }

    public BigDecimal getCurrentPrice(String symbol) {
        return current(quoteSupport.requireSupported(symbol), null).price();
    }

    /** Only the valuation endpoint can show an explicitly dated previous observation. */
    public Snapshot valuation(String ticker) {
        String symbol = quoteSupport.requireSupported(ticker);
        Snapshot previous = lastObservation(symbol);
        try {
            return current(symbol, previous);
        } catch (ExternalIntegrationException | RestClientException | QuoteNotFoundException unavailable) {
            if (previous == null || previous.referenceTime() == null) throw unavailable;
            return new Snapshot(previous.price(), previous.referenceTime(), previous.fetchedAt(), true);
        }
    }

    private Snapshot lastObservation(String symbol) {
        String value = cache.get("quote:brl:last:" + symbol);
        if (value == null) return null;
        try {
            var parts = value.split(";", -1);
            if (parts.length == 3) {
                BigDecimal price = new BigDecimal(parts[0]);
                Instant fetched = Instant.parse(parts[1]);
                Instant reference = parts[2].isEmpty() ? null : Instant.parse(parts[2]);
                if (price.signum() >= 0 && !fetched.isAfter(Instant.now())
                        && (reference == null || !reference.isAfter(fetched)))
                    return new Snapshot(price, reference, fetched, false);
            }
        } catch (NumberFormatException | java.time.DateTimeException ignored) { /* invalid entry */ }
        cache.invalidEntry();
        return null;
    }

    private Snapshot current(String symbol, Snapshot previous) {
        long started = System.nanoTime();
        String cacheKey = "quote:brl:v2:" + symbol;
        String cachedPrice = cache.get(cacheKey);
        if (cachedPrice != null) {
            try {
                BigDecimal price = new BigDecimal(cachedPrice);
                if (price.signum() >= 0) {
                    var hit = previous != null && price.compareTo(previous.price()) == 0
                            ? previous : new Snapshot(price, null, null, false);
                    trace(symbol, "hit", started, hit);
                    return hit;
                }
            } catch (NumberFormatException ignored) { /* Corrupt entries must not become prices. */ }
            cache.invalidEntry();
        }
        return pending.load(symbol, properties.getBrapi().getOperationTimeoutMs(), () -> {
            Snapshot snapshot = fetch(symbol, cacheKey);
            trace(symbol, "miss", started, snapshot);
            return snapshot;
        });
    }

    private void trace(String symbol, String cacheStatus, long started, Snapshot snapshot) {
        log.debug("trace={} period=CURRENT symbol={} source=Brapi asOf={} cache={} elapsedMs={}",
                IntegrationBudgetFilter.trace(), symbol, snapshot.referenceTime(), cacheStatus,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private Snapshot fetch(String symbol, String cacheKey) {
        BrapiQuoteResponse response =
                brapiClient.getQuote(symbol);

        if (response == null || response.results() == null) {
            throw new IllegalStateException("Resposta inválida do provedor de cotações");
        }
        if (response.results().isEmpty()) {

            throw new QuoteNotFoundException(symbol);
        }

        BrapiQuoteResult result =
                response.results().getFirst();

        if (result == null || result.data() == null || result.data().regularMarketPrice() == null) {
            throw new IllegalStateException("Resposta inválida do provedor de cotações");
        }
        if (!"BRL".equals(result.data().currency())) {
            throw new IllegalStateException("Moeda incompatível com a avaliação em reais");
        }
        BigDecimal price = result.data().regularMarketPrice();
        if (price.signum() < 0) throw new IllegalStateException("Preço inválido do provedor de cotações");

        Instant fetched = Instant.now();
        Instant reference = null;
        String raw = result.data().regularMarketTime();
        if (raw != null && !raw.isBlank()) {
            try {
                reference = raw.matches("[0-9]{10}") ? Instant.ofEpochSecond(Long.parseLong(raw)) : Instant.parse(raw);
            } catch (java.time.DateTimeException ignored) { /* Price is valid, reference is unknown. */ }
        }
        if (reference != null && reference.isAfter(fetched)) reference = null;
        cache.put("quote:brl:last:" + symbol, price.toPlainString() + ";" + fetched + ";" + (reference == null ? "" : reference),
                Duration.ofSeconds(properties.getQuoteTtlSeconds()).plusDays(1));
        cache.put(
                cacheKey,
                price.toPlainString(),
                Duration.ofSeconds(properties.getQuoteTtlSeconds())
        );

        return new Snapshot(price, reference, fetched, false);
    }
}
