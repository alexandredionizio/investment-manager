package com.investmanager.api.quote.market;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.CotahistArchiveService;
import com.investmanager.api.shared.integration.IntegrationProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.investmanager.api.asset.AssetType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PublicListTest {
    private static final Instant START = Instant.parse("2026-12-24T15:00:00Z");
    private static final LocalDate SESSION = LocalDate.of(2026,11,13);
    private static final Map<String,AssetType> ETFS = Map.of("BITH11",ETF,"HASH11",ETF,"IVVB11",ETF,"WRLD11",ETF);
    private final Clock clock = mock(Clock.class);
    private final CotahistArchiveService archive = mock(CotahistArchiveService.class);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger unexpected = new AtomicInteger();
    private HttpServer server;
    private DashboardMarket market;
    private String url;
    private volatile String body;
    private volatile int status = 200;

    @BeforeEach void setup() throws Exception {
        when(clock.withZone(any())).thenReturn(clock);
        when(clock.getZone()).thenReturn(ZoneId.of("America/Sao_Paulo"));
        when(clock.instant()).thenReturn(START);
        var dated = new HashMap<String, HistoricalQuote>();
        ETFS.keySet().forEach(t -> dated.put(t, new HistoricalQuote(SESSION, BigDecimal.TEN)));
        when(archive.latest(any(),any(),any())).thenReturn(dated);
        var fixtures = Path.of("src/test/resources/im068");
        body = Files.readString(fixtures.resolve("brapi-list.json"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            boolean list = path.equals("/api/quote/list");
            if (!exchange.getRequestMethod().equals("GET") || exchange.getRequestHeaders().containsKey("Authorization")
                    || exchange.getRequestHeaders().containsKey("Cookie")
                    || !list && !path.matches("/api/(acoes|fiis)[?]limite=200")) unexpected.incrementAndGet();
            if (list) calls.incrementAndGet();
            if (list && status == 429) exchange.getResponseHeaders().add("Retry-After","180");
            byte[] data = list ? body.getBytes(StandardCharsets.UTF_8)
                    : Files.readAllBytes(fixtures.resolve(path.contains("acoes") ? "acoes.json" : "fiis.json"));
            exchange.sendResponseHeaders(list ? status : 200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void start(String capital, String list) {
        market = new DashboardMarket(new MarketSources(clock,null,new IntegrationProperties(),capital,list,"",""),archive,clock);
    }

    @AfterEach void close() {
        if (market != null) market.close();
        server.stop(0);
        assertThat(unexpected).hasValue(0);
    }

    @Test void oneAnonymousListForFourStaleEtfsAndRepeatedReads() {
        start("",url);
        var refs = market.references(ETFS);
        assertThat(refs).containsOnlyKeys(ETFS.keySet());
        Map.of("BITH11","59.89","HASH11","35.00","IVVB11","470.50","WRLD11","153.91").forEach((ticker, price) -> {
            var ref = refs.get(ticker);
            assertThat(ref.source()).isEqualTo("B3 COTAHIST");
            assertThat(ref.session()).isEqualTo(SESSION);
            assertThat(ref.price()).isEqualByComparingTo("10");
            assertThat(ref.indicative().source()).isEqualTo("Brapi pública");
            assertThat(ref.indicative().price()).isEqualByComparingTo(price);
            assertThat(ref.indicative().fetched()).isEqualTo(START);
        });
        assertThat(market.references(ETFS)).isEqualTo(refs);
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"stocks\":[]}", "{", "{\"stocks\":[{\"stock\":\"IVVB11\",\"subType\":\"etf\",\"close\":-1}]}"})
    void missingOrMalformedListPreservesAllClosings(String response) {
        body = response;
        start("",url);
        for (int i = 0; i < 2; i++)
            assertThat(market.references(ETFS).values()).hasSize(4).allMatch(ref ->
                    ref.session().equals(SESSION) && ref.price().equals(BigDecimal.TEN) && ref.indicative() == null);
        assertThat(calls).hasValue(1);
    }

    @Test void rateLimitDefersRequestsUntilRetryAfter() {
        status = 429;
        start("",url);
        assertThat(market.references(ETFS).values()).hasSize(4).allMatch(r -> r.indicative() == null);
        when(clock.instant()).thenReturn(START.plusSeconds(90));
        status = 200;
        market.references(ETFS);
        assertThat(calls).hasValue(1);
        when(clock.instant()).thenReturn(START.plusSeconds(181));
        assertThat(market.references(ETFS).values()).hasSize(4).allMatch(r -> r.indicative() != null);
        assertThat(calls).hasValue(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"stocks\":[{\"stock\":\"PETR4\",\"subType\":\"etf\",\"close\":10}]}",
            "{\"stocks\":[{\"stock\":\"PETR4\",\"subType\":\"stock\",\"close\":10},{\"stock\":\"PETR4\",\"subType\":\"stock\",\"close\":11}]}"})
    void disabledOrConflictingListCannotSuppressDatedProvider(String response) {
        body = response;
        start(url, response.isEmpty() ? "" : url);
        var requested = new HashMap<>(ETFS);
        requested.put("PETR4",STOCK);
        var refs = market.references(requested);
        assertThat(refs).containsKey("PETR4");
        assertThat(refs.get("PETR4").source()).isEqualTo("Capital Agora");
        assertThat(refs.get("PETR4").session()).isEqualTo(LocalDate.of(2026,12,23));
        assertThat(refs.get("PETR4").indicative()).isNull();
        assertThat(calls).hasValue(response.isEmpty() ? 0 : 1);
    }
}
