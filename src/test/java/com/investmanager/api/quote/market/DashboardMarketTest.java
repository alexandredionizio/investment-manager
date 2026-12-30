package com.investmanager.api.quote.market;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.quote.service.CotahistArchiveService;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.shared.integration.IntegrationProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.*;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.investmanager.api.quote.market.MarketSources.Feed.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
class DashboardMarketTest {
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    static JdbcTemplate db;
    final Clock now = Clock.fixed(Instant.parse("2026-12-24T15:00:00Z"),ZoneId.of("America/Sao_Paulo"));
    final CotahistArchiveService archive = mock(CotahistArchiveService.class);
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger invalid = new AtomicInteger();
    static final String FINANCE = "/finance?key=synthetic";
    static final List<String> INDICATORS = List.of("IBOV","IFIX","USD","EUR");
    volatile int financeStatus = 200;
    final Map<String,String> fixtures = new ConcurrentHashMap<>();
    final Map<String,AssetType> symbols = new HashMap<>();
    HttpServer http;
    String url;
    DashboardMarket market;

    @BeforeAll static void create() throws Exception {
        db = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()));
        db.execute(Files.readString(Path.of("src/main/resources/db/migration/V26__provider_limits.sql")));
    }
    @BeforeEach void setup() throws Exception {
        db.update("DELETE FROM hg_daily_budget");
        var path = Path.of("src/test/resources/im068");
        fixtures.put("/api/acoes?limite=200", Files.readString(path.resolve("acoes.json")));
        fixtures.put("/api/fiis?limite=200", Files.readString(path.resolve("fiis.json")));
        fixtures.put("/api/quote/list", Files.readString(path.resolve("brapi-list.json")));
        fixtures.put("/finance?key=synthetic", Files.readString(path.resolve("hg.json")));
        for (var row : JsonMapper.builder().build().readTree(fixtures.get("/api/quote/list")).path("stocks"))
            symbols.put(row.path("stock").asString(), switch (row.path("subType").asString()) {
                case "fii" -> AssetType.FII;
                case "etf" -> AssetType.ETF;
                default -> AssetType.STOCK;
            });
        http = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/", exchange -> {
            requests.incrementAndGet();
            String body = fixtures.get(exchange.getRequestURI().toString());
            if (body == null || exchange.getRequestHeaders().getFirst("Authorization") != null
                    || !"GET".equals(exchange.getRequestMethod())) invalid.incrementAndGet();
            byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(FINANCE.equals(exchange.getRequestURI().toString()) ? financeStatus : 200,bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        http.start();
        url = "http://127.0.0.1:"+http.getAddress().getPort();
        market = new DashboardMarket(sources("synthetic"),archive,now);
    }
    MarketSources sources(String key) {
        return new MarketSources(now,db,new IntegrationProperties(),url,url,url,key);
    }
    @AfterEach void close() { market.close(); http.stop(0); }

    @Test void twoPortfoliosAndTickerShareExactlyFourCallsWithoutSharingSelection() throws Exception {
        fixtures.computeIfPresent("/finance?key=synthetic",(k,v) -> v.replace("false","true"));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var all = pool.submit(() -> market.references(symbols));
            var single = pool.submit(() -> market.references(Map.of("PETR4",AssetType.STOCK)));
            var strip = pool.submit(() -> market.ticker(List.of("PETR4","IBOV","IFIX","EUR","USD")));
            var values = all.get();
            assertThat(values).hasSize(27);
            assertThat(values.values()).filteredOn(v -> v.session() != null).hasSize(23);
            assertThat(values.values()).filteredOn(v -> v.session() == null).hasSize(4)
                    .allMatch(v -> v.source().equals("Brapi pública") && now.instant().equals(v.fetched()));
            assertThat(values.get("TRXF11").price()).isEqualByComparingTo("47.65");
            assertThat(single.get()).containsOnlyKeys("PETR4");
            assertThat(strip.get().items()).hasSize(5).anyMatch(i -> "USD".equals(i.symbol())
                    && i.price().compareTo(new BigDecimal("5.642")) == 0 && i.sell().compareTo(new BigDecimal("5.6486")) == 0);
            assertThat(market.references(symbols)).isEqualTo(values);
            assertThat(requests).hasValue(4);
            assertThat(invalid).hasValue(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {43,45,46})
    void staleOfficialPriceAndSeparateUndatedAlternativeRegardlessOfAge(int age) {
        var date = LocalDate.of(2026,11,13);
        var clock = Clock.fixed(date.plusDays(age).atTime(13,0).atZone(now.getZone()).toInstant(), now.getZone());
        market.close();
        market = new DashboardMarket(new MarketSources(clock,db,new IntegrationProperties(),url,url,url,""),archive,clock);
        when(archive.latest(any(),any(),any())).thenReturn(Map.of(
                "IVVB11", new HistoricalQuote(date, new BigDecimal("483.15")),
                "PETR4", new HistoricalQuote(date, BigDecimal.TEN)));
        var result = market.references(symbols);
        var etf = result.get("IVVB11");
        verify(archive).latest(any(),argThat(from -> !from.isAfter(date)),eq(date.plusDays(age)));
        assertThat(etf.price()).isEqualByComparingTo("483.15");
        assertThat(etf.session()).isBefore(market.lastDue());
        assertThat(etf.indicative().source()).isEqualTo("Brapi pública");
        assertThat(etf.indicative().fetched()).isEqualTo(clock.instant());
        assertThat(result.get("PETR4").source()).isEqualTo("Capital Agora");
        assertThat(result.get("PETR4").indicative() == null).isEqualTo(age != 46);
    }

    @Test void adapterTelemetryReportsCountsAndCacheWithoutCredentials() {
        var logger = (ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(MarketSources.class);
        var capture = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try {
            market.references(symbols);
            market.references(symbols);
            market.ticker(List.of("USD"));
            var lines = capture.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
            assertThat(lines).anyMatch(s -> s.contains("Capital Agora") && s.contains("duplicates=1"))
                    .anyMatch(s -> s.contains("Brapi pública") && s.contains("cache=hit"))
                    .anyMatch(s -> s.contains("HG Brasil") && s.contains("httpStatus=200"))
                    .allMatch(s -> s.contains("elapsedMs=") && s.contains("received=") && s.contains("valid=")
                            && s.contains("conflicts=") && s.contains("failure=") && !s.contains("synthetic")
                            && !s.contains("http://") && !s.contains("PETR4"));
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test void conflictingDuplicateIsNotFilledByUndatedList() {
        fixtures.computeIfPresent("/api/fiis?limite=200", (k,v) -> {
            int index = v.lastIndexOf("47.65");
            return v.substring(0,index) + "47.66" + v.substring(index+5);
        });
        assertThat(market.references(symbols)).hasSize(26).doesNotContainKey("TRXF11");
        assertThat(market.references(Map.of("PETR4",AssetType.FII))).isEmpty();
        assertThat(requests).hasValue(3);
    }

    @Test void officialClosingWinsOverEqualOlderAndUndatedObservations() {
        market.references(symbols);
        for (String symbol : List.of("PETR4","IVVB11")) {
            for (var date : List.of(LocalDate.of(2026,12,23),LocalDate.of(2026,12,24))) {
                when(archive.latest(any(),any(),any())).thenReturn(Map.of(symbol,new HistoricalQuote(date,BigDecimal.TEN)));
                var ref = market.references(symbols).get(symbol);
                assertThat(ref.session()).isEqualTo(date);
                assertThat(ref.source()).isEqualTo("B3 COTAHIST");
                assertThat(ref.price()).isEqualByComparingTo(BigDecimal.TEN);
            }
        }
    }

    @Test void invalidMissingAndPartialHgAndDailyLimitAcrossRestarts() {
        assertThat(sources("").load(HG)).isNull();
        assertThat(requests).hasValue(0);
        assertThat(sources("synthetic").load(HG)).isNull();
        fixtures.put("/finance?key=synthetic","""
                {"valid_key":true,"results":{"stocks":{"IFIX":{"points":12.34}},"currencies":{"EUR":{"sell":6}}}}
                """);
        assertThat(sources("synthetic").load(HG).prices()).containsOnlyKeys("IFIX");
        db.update("UPDATE hg_daily_budget SET attempts=29");
        assertThat(sources("synthetic").load(HG)).isNotNull();
        assertThat(sources("synthetic").load(HG)).isNull();
        assertThat(requests).hasValue(3);
    }

    @Test void financeSummaryAcceptsBrlMetadataAndPreservesBothSidesOfFx() {
        fixtures.put(FINANCE, """
                {"valid_key":true,"results":{"currencies":{"source":"BRL",
                  "USD":{"buy":5.642,"sell":5.6486,"variation":-0.05},
                  "EUR":{"buy":6.0462,"sell":6.0496,"variation":0.34}},
                  "stocks":{"IBOVESPA":{"points":166987.44,"variation":0.63},
                            "IFIX":{"points":3626.87,"variation":1.85}}}}
                """);
        market.close();
        market = new DashboardMarket(new MarketSources(now,db,new IntegrationProperties(),"","",url,"synthetic"),archive,now);
        var result = market.ticker(INDICATORS);
        assertThat(result.onDemand()).isTrue();
        assertThat(result.items()).extracting(i -> i.symbol()).containsExactlyElementsOf(INDICATORS);
        assertThat(result.items()).allMatch(i -> i.source().equals("HG Brasil") && i.fetchedAt().equals(now.instant())
                && i.quotedAt() == null && i.sessionDate() == null);
        assertThat(result.items()).extracting(i -> i.price()).containsExactly(
                new BigDecimal("166987.44"),new BigDecimal("3626.87"),new BigDecimal("5.642"),new BigDecimal("6.0462"));
        assertThat(result.items()).extracting(i -> i.changePercent()).containsExactly(
                new BigDecimal("0.63"),new BigDecimal("1.85"),new BigDecimal("-0.05"),new BigDecimal("0.34"));
        assertThat(result.items().get(2).sell()).isEqualByComparingTo("5.6486");
        assertThat(result.items().get(3).sell()).isEqualByComparingTo("6.0496");
        assertThat(requests).hasValue(1);
        assertThat(invalid).hasValue(0);
    }

    @Test void financeWindowConcurrencyAndHalfHourCache() throws Exception {
        var clock = mock(Clock.class);
        var opening = Instant.parse("2026-12-23T13:00:00Z");
        when(clock.withZone(any())).thenReturn(clock);
        when(clock.getZone()).thenReturn(now.getZone());
        when(clock.instant()).thenReturn(opening.minusSeconds(1));
        fixtures.computeIfPresent(FINANCE, (k,v) -> v.replace("false","true"));
        market.close();
        market = new DashboardMarket(new MarketSources(clock,db,new IntegrationProperties(),"","",url,"synthetic"),archive,clock);
        assertThat(market.ticker(INDICATORS).items()).isEmpty();
        assertThat(requests).hasValue(0);
        when(clock.instant()).thenReturn(opening);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var reads = java.util.stream.IntStream.range(0,8).mapToObj(i -> pool.submit(() -> market.ticker(INDICATORS))).toList();
            for (var read : reads) assertThat(read.get().items()).hasSize(4);
        }
        when(clock.instant()).thenReturn(opening.plusSeconds(1799));
        assertThat(market.ticker(INDICATORS).items()).hasSize(4).allMatch(i -> opening.equals(i.fetchedAt()));
        assertThat(requests).hasValue(1);
        when(clock.instant()).thenReturn(opening.plusSeconds(1800));
        assertThat(market.ticker(INDICATORS).items()).hasSize(4).allMatch(i -> opening.plusSeconds(1800).equals(i.fetchedAt()));
        assertThat(requests).hasValue(2);
        when(clock.instant()).thenReturn(opening.plus(Duration.ofHours(8)));
        assertThat(market.ticker(INDICATORS).items()).isEmpty();
        assertThat(requests).hasValue(2);
        assertThat(db.queryForObject("SELECT attempts FROM hg_daily_budget",Integer.class)).isEqualTo(2);
    }

    @Test void failedAttemptsPersistAndOnlyOneWorkerCanReserveTheLastSlot() throws Exception {
        financeStatus = 503;
        var first = sources("synthetic");
        for (int i = 0; i < 29; i++) assertThat(first.load(HG)).isNull();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = pool.submit(() -> sources("synthetic").load(HG));
            var right = pool.submit(() -> sources("synthetic").load(HG));
            assertThat(left.get()).isNull();
            assertThat(right.get()).isNull();
        }
        assertThat(sources("synthetic").load(HG)).isNull();
        assertThat(requests).hasValue(30);
        assertThat(db.queryForObject("SELECT attempts FROM hg_daily_budget",Integer.class)).isEqualTo(30);
        var tomorrow = Clock.offset(now, Duration.ofDays(1));
        new MarketSources(tomorrow,db,new IntegrationProperties(),"","",url,"synthetic").load(HG);
        assertThat(requests).hasValue(31);
        assertThat(db.queryForObject("SELECT attempts FROM hg_daily_budget WHERE billing_day=?",
                Integer.class,LocalDate.now(tomorrow))).isEqualTo(1);
    }

    @Test void unavailableOrDisabledHgPreservesIndependentClosing() {
        financeStatus = 503;
        var symbols = List.of("PETR4","IBOV","USD");
        for (int i=0; i<2; i++)
            assertThat(market.ticker(symbols).items()).singleElement().satisfies(item -> assertThat(item.source()).isEqualTo("Capital Agora"));
        assertThat(requests).hasValue(4);
        market.close();
        market = new DashboardMarket(sources(""),archive,now);
        assertThat(market.ticker(symbols).items()).singleElement().satisfies(item -> assertThat(item.symbol()).isEqualTo("PETR4"));
        assertThat(requests).hasValue(7);
        assertThat(db.queryForObject("SELECT attempts FROM hg_daily_budget",Integer.class)).isEqualTo(1);
    }

    @Test void foreignBaseIsNotReportedAsBrlAndPartialIndexSurvives() {
        fixtures.put(FINANCE, """
                {"valid_key":true,"results":{"currencies":{"source":"USD","EUR":{"buy":1.20}},
                "stocks":{"IFIX":{"points":3600}}}}
                """);
        var result = sources("synthetic").load(HG);
        assertThat(result.prices()).containsOnlyKeys("IFIX");
        assertThat(result.prices().get("IFIX").change()).isNull();
    }

    @Test void invalidSessionAndMissingItemsDoNotPoisonOtherFeeds() {
        fixtures.computeIfPresent("/api/acoes?limite=200",(k,v) -> v.replace("2026-12-23","2026-02-30"));
        fixtures.put("/api/fiis?limite=200","{}");
        var refs = market.references(symbols);
        assertThat(refs.values()).hasSize(27).allMatch(v -> v.session() == null);
    }

    @Test void respectsShorterCacheControlAndNoStore() {
        for (var directive : List.of("private","no-store","no-cache","max-age=0","max-age=12")) {
            var headers = HttpHeaders.of(Map.of("Cache-Control",List.of(directive),"Age",List.of("2")),(a,b) -> true);
            assertThat(MarketSources.retention(headers,300)).isEqualTo(directive.endsWith("12") ? 10 : 0);
        }
    }
}
