package com.investmanager.api.valuation;

import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.shared.integration.ExternalCalls;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Historical BRL observations from CoinGecko Demo; not simulated or back-filled prices. */
@Component
public class CryptoHistoricalQuoteProvider {
    private static final Map<SupportedCryptocurrency, String> IDS = Map.of(
            SupportedCryptocurrency.BTC, "bitcoin", SupportedCryptocurrency.ETH, "ethereum");
    private static final Duration TTL = Duration.ofMinutes(15);
    private final RestClient client;
    private final ExternalCalls calls;
    private final Clock clock;
    private final Map<RangeKey, Entry> cache = new ConcurrentHashMap<>();
    // A separate lock per currency prevents simultaneous Dashboard requests from
    // issuing overlapping provider calls before the first response is cached.
    private final Map<SupportedCryptocurrency, Object> currencyLocks = Map.of(
            SupportedCryptocurrency.BTC, new Object(), SupportedCryptocurrency.ETH, new Object());
    private record RangeKey(SupportedCryptocurrency currency, LocalDate from, LocalDate to) {}
    private record Entry(List<HistoricalQuote> points, Instant expiration) {}

    public CryptoHistoricalQuoteProvider(@Qualifier("cryptoRestClient") RestClient client,
            ExternalCalls calls, Clock valuationClock) {
        this.client = client;
        this.calls = calls;
        this.clock = valuationClock;
    }

    public List<HistoricalQuote> quotes(SupportedCryptocurrency currency, LocalDate from, LocalDate to) {
        if (currency == null || !IDS.containsKey(currency) || from == null || to == null || to.isBefore(from))
            throw new ValuationUnavailableException("Criptomoeda ou período histórico inválido");
        LocalDate today = LocalDate.now(clock);
        // CoinGecko Demo supports only the previous 365 days. Never request older paid-only history.
        LocalDate earliest = today.minusDays(364);
        LocalDate start = from.isBefore(earliest) ? earliest : from;
        LocalDate end = to.isAfter(today) ? today : to;
        if (start.isAfter(end))
            throw new ValuationUnavailableException("Histórico de criptomoedas anterior ao limite gratuito de 365 dias indisponível");
        RangeKey key = new RangeKey(currency, start, end);
        synchronized (currencyLocks.get(currency)) {
            Instant now = clock.instant();
            // Reuse a wider *real* observation window when it fully contains the
            // requested interval; never extend a shorter series with fake prices.
            for (var candidate : cache.entrySet()) {
                RangeKey window = candidate.getKey();
                Entry cached = candidate.getValue();
                if (window.currency() == currency && !now.isAfter(cached.expiration())
                        && !window.from().isAfter(start) && !window.to().isBefore(end)) {
                    return cached.points().stream()
                            .filter(point -> !point.date().isBefore(start) && !point.date().isAfter(end))
                            .toList();
                }
            }
            // Inclusive UTC boundaries. A single actual observation per day.
            long begin = start.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
            long finish = end.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond() - 1;
            JsonNode response = calls.get("coingecko", "history-brl", () -> client.get()
                    .uri(uri -> uri.path("/coins/{id}/market_chart/range")
                            .queryParam("vs_currency", "brl")
                            .queryParam("from", begin).queryParam("to", finish)
                            .build(IDS.get(currency)))
                    .retrieve().body(JsonNode.class));
            List<HistoricalQuote> points = parse(response, start, end);
            if (points.isEmpty())
                throw new ValuationUnavailableException("Sem cotações históricas reais de " + currency + " em BRL no período");
            cache.put(key, new Entry(List.copyOf(points), now.plus(TTL)));
            return points;
        }
    }

    static List<HistoricalQuote> parse(JsonNode response, LocalDate from, LocalDate to) {
        JsonNode prices = response == null ? null : response.get("prices");
        if (prices == null || !prices.isArray())
            throw new ValuationUnavailableException("Resposta histórica de criptomoedas inválida");
        NavigableMap<LocalDate, BigDecimal> daily = new TreeMap<>();
        NavigableMap<LocalDate, Long> latest = new TreeMap<>();
        for (JsonNode point : prices) {
            if (!point.isArray() || point.size() < 2 || !point.get(0).isNumber() || !point.get(1).isNumber())
                throw new ValuationUnavailableException("Cotação histórica de criptomoedas malformada");
            long timestamp = point.get(0).asLong();
            BigDecimal price = point.get(1).decimalValue();
            if (price.signum() <= 0) throw new ValuationUnavailableException("Preço histórico de criptomoeda inválido");
            LocalDate date = Instant.ofEpochMilli(timestamp).atZone(ZoneOffset.UTC).toLocalDate();
            if (date.isBefore(from) || date.isAfter(to)) continue;
            if (!latest.containsKey(date) || timestamp > latest.get(date)) {
                latest.put(date, timestamp);
                daily.put(date, price);
            }
        }
        return daily.entrySet().stream().map(e -> new HistoricalQuote(e.getKey(), e.getValue())).toList();
    }
}
