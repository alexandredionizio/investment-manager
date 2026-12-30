package com.investmanager.api.quote.market;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.shared.integration.ExternalCalls;
import com.investmanager.api.shared.integration.IntegrationProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.investmanager.api.asset.AssetType.*;

/** Dedicated anonymous transport, no inherited auth, redirects, cookies or HTTP request loggers. */
@Component
public class MarketSources {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MarketSources.class);
    enum Feed {
        STOCKS("Capital Agora"), FUNDS("Capital Agora"), PUBLIC_LIST("Brapi pública"), HG("HG Brasil");
        final String provider;
        Feed(String provider) { this.provider = provider; }
    }

    private static final class Stats {
        final long started = System.nanoTime();
        int status, received, duplicates;
        String failure = "invalid_payload";

        Page failure(String reason) {
            failure = reason;
            return null;
        }

        void report(Feed feed, String cache, int valid, int conflicts) {
            log.info("provider={} operation={} elapsedMs={} httpStatus={} received={} valid={} duplicates={} conflicts={} cache={} failure={}",
                    feed.provider, feed, (System.nanoTime() - started) / 1_000_000,
                    status == 0 ? "NA" : status, received, valid, duplicates, conflicts, cache, failure);
        }
    }

    static void cached(Feed feed, Page page, String state) {
        var stats = new Stats();
        stats.failure = state.equals("cooldown") ? "retry_deferred" : "none";
        stats.report(feed, state, page == null ? 0 : page.prices().size(), page == null ? 0 : page.conflicts().size());
    }
    record Price(String ticker, AssetType type, BigDecimal price, BigDecimal change, LocalDate session,
                 Instant fetched, String source, BigDecimal sell) {}
    record Page(Map<String, Price> prices, Set<String> conflicts, Instant expires, Instant retryAt) {}
    private record Capital(String pregao, Integer total, List<Closing> itens) {}
    private record Closing(String ticker, BigDecimal fechamento, BigDecimal variacao_dia) {}
    private record Listing(List<Stock> stocks) {}
    private record Stock(String stock, String subType, String exchange, String currency, BigDecimal close, BigDecimal change) {}
    private record Finance(Boolean valid_key, Indicators results) {}
    private record Indicators(Map<String, Index> stocks, Currencies currencies) {}
    private record Currencies(String source, @JsonProperty("USD") Currency usd, @JsonProperty("EUR") Currency eur) {}
    private record Index(BigDecimal points, BigDecimal variation) {}
    private record Currency(BigDecimal buy, BigDecimal sell, BigDecimal variation) {}

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private static final Pattern MAX_AGE = Pattern.compile("(?:^|,)\\s*(s-maxage|max-age)\\s*=\\s*\"?(\\d+)");
    private static final ZoneId B3 = ZoneId.of("America/Sao_Paulo");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Clock clock;
    private final JdbcTemplate db;
    private final String capital, list, hg, key;
    private final long ttl;

    public MarketSources(Clock clock, JdbcTemplate db, IntegrationProperties properties,
            @Value("${investment.market.capital-url:}") String capital,
            @Value("${investment.market.public-list-url:}") String list,
            @Value("${investment.market.hg-url:}") String hg,
            @Value("${investment.market.hg-key:}") String key) {
        this.clock = clock;
        this.db = db;
        this.capital = allowed(capital, "https://capitalagora.com.br");
        this.list = allowed(list, "https://brapi.dev");
        this.hg = allowed(hg, "https://api.hgbrasil.com");
        this.key = key;
        ttl = properties.getQuoteTtlSeconds();
    }

    private static String allowed(String url, String expected) {
        // Loopback is reserved for isolated fixtures.
        return expected.equals(url) || url.matches("http://127[.]0[.]0[.]1:[0-9]+") ? url : "";
    }

    boolean pricesEnabled() { return !capital.isEmpty() || !list.isEmpty(); }
    boolean tickerEnabled() { return pricesEnabled() || (!hg.isEmpty() && !key.isBlank()); }

    boolean enabled(Feed feed) {
        return switch (feed) {
            case STOCKS, FUNDS -> !capital.isEmpty();
            case PUBLIC_LIST -> !list.isEmpty();
            case HG -> !hg.isEmpty() && !key.isBlank();
        };
    }

    static boolean hgWindowOpen(Instant instant) {
        int hour = instant.atZone(B3).getHour();
        return hour >= 10 && hour < 18;
    }

    private boolean reserve() {
        var now = clock.instant();
        if (!hgWindowOpen(now)) return false;
        // Before each GET, including any later retry. Failure to reserve disables that request.
        return db.update("""
                INSERT INTO hg_daily_budget(billing_day, attempts) VALUES (?, 1)
                ON CONFLICT (billing_day) DO UPDATE SET attempts=hg_daily_budget.attempts+1
                WHERE hg_daily_budget.attempts < 30
                """, now.atZone(B3).toLocalDate()) == 1;
    }

    Page load(Feed feed) {
        var stats = new Stats();
        var prices = new HashMap<String, Price>();
        var conflicts = new HashSet<String>();
        try {
            if (!enabled(feed)) return stats.failure("disabled");
            if (feed == Feed.HG && !reserve()) return stats.failure("outside_window_or_budget_exhausted");
            String url = switch (feed) {
                case STOCKS -> capital + "/api/acoes?limite=200";
                case FUNDS -> capital + "/api/fiis?limite=200";
                case PUBLIC_LIST -> list + "/api/quote/list";
                case HG -> hg + "/finance?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8);
            };
            var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            stats.status = response.statusCode();
            if (feed == Feed.PUBLIC_LIST && stats.status == 429) {
                stats.failure = "rate_limit";
                var now = clock.instant();
                var delay = ExternalCalls.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null), now);
                return new Page(Map.of(), Set.of(), now, now.plusMillis(delay));
            }
            if (stats.status != 200) return stats.failure("http_error");
            if (response.body().length > 4_000_000) return stats.failure("payload_limit");
            Instant fetched = clock.instant();
            switch (feed) {
                case STOCKS, FUNDS -> {
                    var data = JSON.readValue(response.body(), Capital.class);
                    stats.received = data.itens() == null ? 0 : data.itens().size();
                    var session = LocalDate.parse(data.pregao());
                    if (session.isAfter(fetched.atZone(B3).toLocalDate()) || session.getDayOfWeek().getValue() > 5
                            || data.itens() == null || data.itens().size() > 200
                            || data.total() != null && data.total() < data.itens().size()) return null;
                    for (var row : data.itens()) if (row != null)
                        add(stats, prices, conflicts, new Price(row.ticker(), feed == Feed.FUNDS ? FII : STOCK,
                                row.fechamento(), row.variacao_dia(), session, fetched, "Capital Agora", null));
                }
                case PUBLIC_LIST -> {
                    var data = JSON.readValue(response.body(), Listing.class);
                    stats.received = data.stocks() == null ? 0 : data.stocks().size();
                    if (data.stocks() == null || data.stocks().size() > 2000) return null;
                    for (var row : data.stocks()) {
                        if (row == null || row.subType() == null
                                || row.exchange() != null && !"B3".equals(row.exchange())
                                || row.currency() != null && !"BRL".equals(row.currency())) continue;
                        AssetType type = switch (row.subType()) {
                            case "unit", "stock" -> STOCK;
                            case "fii" -> FII;
                            case "etf" -> ETF;
                            default -> null;
                        };
                        if (type != null) add(stats, prices, conflicts, new Price(row.stock(), type,
                                row.close(), row.change(), null, fetched, "Brapi pública", null));
                    }
                }
                case HG -> {
                    var data = JSON.readValue(response.body(), Finance.class);
                    if (!Boolean.TRUE.equals(data.valid_key()) || data.results() == null) return stats.failure("hg_unavailable");
                    var result = data.results();
                    stats.received = result.stocks() == null ? 0 : result.stocks().size();
                    for (var name : List.of("IBOVESPA", "IFIX")) {
                        var index = result.stocks() == null ? null : result.stocks().get(name);
                        String symbol = name.equals("IBOVESPA") ? "IBOV" : name;
                        if (index != null && positive(index.points()))
                            prices.put(symbol, new Price(symbol, null, index.points(), index.variation(),
                                    null, fetched, "HG Brasil", null));
                    }
                    var currencies = result.currencies();
                    if (currencies != null && (currencies.source() == null || "BRL".equals(currencies.source()))) {
                        for (var symbol : List.of("EUR", "USD")) {
                            var fx = symbol.equals("EUR") ? currencies.eur() : currencies.usd();
                            if (fx == null) continue;
                            stats.received++;
                            if (!positive(fx.buy())) continue;
                            prices.put(symbol, new Price(symbol, null, fx.buy(), fx.variation(),
                                    null, fetched, "HG Brasil", positive(fx.sell()) ? fx.sell() : null));
                        }
                    }
                }
            }
            long seconds = retention(response.headers(), feed == Feed.HG ? 1800 : ttl);
            stats.failure = prices.isEmpty() ? "no_valid_records" : "none";
            return new Page(Map.copyOf(prices), Set.copyOf(conflicts), fetched.plusSeconds(seconds), null);
        } catch (InterruptedException cancelled) {
            stats.failure = "interrupted";
            Thread.currentThread().interrupt();
        } catch (HttpTimeoutException timeout) {
            stats.failure = "timeout";
        } catch (java.io.IOException unavailable) {
            stats.failure = "transport";
        } catch (org.springframework.dao.DataAccessException unavailable) {
            stats.failure = "budget_unavailable";
        } catch (RuntimeException invalid) {
            // Provider exceptions can carry request URIs or response bodies. Never forward them.
            stats.failure = "invalid_payload";
        } finally {
            stats.report(feed, "miss", prices.size(), conflicts.size());
        }
        return null;
    }

    private static boolean positive(BigDecimal value) { return value != null && value.signum() > 0; }

    private static void add(Stats stats, Map<String, Price> prices, Set<String> conflicts, Price item) {
        String ticker = item.ticker();
        if (ticker == null || !ticker.matches("[A-Z][A-Z0-9]{3}[0-9]{1,2}")
                || !positive(item.price())) return;
        if (conflicts.contains(ticker)) {
            stats.duplicates++;
            return;
        }
        var old = prices.putIfAbsent(ticker, item);
        if (old != null) stats.duplicates++;
        if (old != null && (old.type() != item.type() || old.price().compareTo(item.price()) != 0
                || old.change() != null && item.change() != null && old.change().compareTo(item.change()) != 0)) {
            prices.remove(ticker);
            conflicts.add(ticker);
        }
    }

    static long retention(HttpHeaders headers, long seconds) {
        String control = String.join(",", headers.allValues("Cache-Control")).toLowerCase(Locale.ROOT);
        if (control.contains("no-store") || control.contains("no-cache") || control.contains("private")) return 0;
        var matcher = MAX_AGE.matcher(control);
        while (matcher.find()) seconds = Math.min(seconds, Long.parseLong(matcher.group(2)));
        return Math.max(0, seconds - Math.max(0, headers.firstValueAsLong("Age").orElse(0)));
    }
}
