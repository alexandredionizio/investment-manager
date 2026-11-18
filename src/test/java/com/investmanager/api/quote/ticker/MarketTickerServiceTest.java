package com.investmanager.api.quote.ticker;

import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.quote.client.dto.*;
import com.investmanager.api.shared.integration.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MarketTickerServiceTest {
    final BrapiClient client = mock(BrapiClient.class);
    final MarketDataCache cache = mock(MarketDataCache.class);
    final Clock clock = Clock.fixed(Instant.parse("2026-11-17T12:00:00Z"), ZoneOffset.UTC);
    final JsonMapper json = JsonMapper.builder().build();
    MarketTickerService service;
    @BeforeEach void setup() {
        service = create(clock);
        when(client.getTickerStocks(anyString())).thenAnswer(call -> new BrapiQuoteResponse(
                Arrays.stream(((String) call.getArgument(0)).split(",")).map(symbol -> new BrapiQuoteResult(symbol, symbol,
                        new BrapiQuoteData(symbol, "BRL", new BigDecimal("44.04"), new BigDecimal("-0.05"), "2026-11-17T11:59:00Z"))).toList()));
        when(client.getTickerIndex(anyString())).thenAnswer(call -> new BrapiTickerIndexResponse(List.of(
                new BrapiTickerIndexResponse.Index(call.getArgument(0), new BigDecimal("169757.39"), BigDecimal.ZERO, "1794916800"))));
        when(client.getTickerCurrencies()).thenReturn(new BrapiCurrencyResponse(List.of(
                new BrapiCurrencyResponse.Currency("EUR", "BRL", new BigDecimal("6.1234"), new BigDecimal("0.27"), "1794916800"),
                new BrapiCurrencyResponse.Currency("USD", "BRL", new BigDecimal("5.1234"), BigDecimal.ZERO, "1794916800"))));
    }
    private MarketTickerService create(Clock time) { return new MarketTickerService(client, cache, json, time, new IntegrationProperties()); }

    @Test void failedLargeBatchRecoversIndividualSymbolsAndKeepsSuccessfulQuotes() {
        when(client.getTickerStocks(anyString())).thenAnswer(call -> {
            String names = call.getArgument(0);
            if (names.contains(",")) throw new ExternalIntegrationException(502, "http_400");
            return new BrapiQuoteResponse(List.of(new BrapiQuoteResult(names, names,
                    new BrapiQuoteData(names, "BRL", BigDecimal.TEN, BigDecimal.ONE, "2026-11-17T11:59:00Z"))));
        });
        var result = service.getTicker();
        assertThat(result.items()).extracting(MarketTickerResponse.Item::symbol)
                .containsExactlyElementsOf(MarketTickerService.SYMBOLS);
        verify(client, times(12)).getTickerStocks(anyString());
    }

    @Test void partialBatchDoesNotLeaveGhostItemsAndUsesShortCache() {
        when(client.getTickerStocks(anyString())).thenAnswer(call -> {
            String requested = call.getArgument(0);
            if (requested.contains(",")) return new BrapiQuoteResponse(List.of());
            if (requested.equals("KLBN11")) return new BrapiQuoteResponse(List.of(new BrapiQuoteResult("KLBN11", "KLBN11",
                    new BrapiQuoteData("KLBN11", "BRL", BigDecimal.TEN, BigDecimal.ONE))));
            throw new ExternalIntegrationException(502, "http_403");
        });
        var result = service.getTicker();
        assertThat(result.items()).extracting(MarketTickerResponse.Item::symbol)
                .containsExactly("IBOV", "IFIX", "EUR", "USD", "KLBN11");
        verify(cache).put(anyString(), anyString(), eq(Duration.ofSeconds(60)));
    }

    @Test void doesNotAmplifyRateLimitedBatchIntoMoreRequests() {
        when(client.getTickerStocks(anyString())).thenThrow(new ExternalIntegrationException(503, "http_429"));
        var result = service.getTicker();
        assertThat(result.items()).extracting(MarketTickerResponse.Item::symbol)
                .containsExactly("IBOV", "IFIX", "EUR", "USD");
        verify(client, times(2)).getTickerStocks(anyString());
    }
    @Test void recoversIndividualCurrencyPairsWhenCombinedRequestFails() {
        when(client.getTickerCurrencies()).thenThrow(new ExternalIntegrationException(502, "http_400"));
        when(client.getTickerCurrency(anyString())).thenAnswer(call -> {
            String symbol = ((String)call.getArgument(0)).substring(0, 3);
            return new BrapiCurrencyResponse(List.of(new BrapiCurrencyResponse.Currency(
                    symbol, "BRL", BigDecimal.TEN, BigDecimal.ONE, "1794916800")));
        });
        assertThat(service.getTicker().items()).extracting(MarketTickerResponse.Item::symbol)
                .containsExactlyElementsOf(MarketTickerService.SYMBOLS);
        verify(client).getTickerCurrency("EUR-BRL");
        verify(client).getTickerCurrency("USD-BRL");
    }
    @Test void returnsAllFifteenInOrderWithoutRoundingOrMixingUnits() {
        var result = service.getTicker();
        assertThat(result.items()).extracting(MarketTickerResponse.Item::symbol).containsExactlyElementsOf(MarketTickerService.SYMBOLS);
        assertThat(result.items().getFirst().currency()).isNull();
        assertThat(result.items().getFirst().changePercent()).isEqualByComparingTo("0");
        assertThat(result.items().get(2).price()).isEqualByComparingTo("6.1234");
        assertThat(result.items().get(5).changePercent()).isEqualByComparingTo("-0.05");
        assertThat(result.items().get(5).quotedAt()).isEqualTo(Instant.parse("2026-11-17T11:59:00Z"));
        verify(client, times(2)).getTickerStocks(anyString());
    }
    @Test void anUnavailableIndexDoesNotDiscardOtherQuotes() {
        when(client.getTickerIndex("IFIX.SA")).thenThrow(new ExternalIntegrationException(503, "timeout"));
        assertThat(service.getTicker().items()).hasSize(14).extracting(MarketTickerResponse.Item::symbol).doesNotContain("IFIX").contains("IBOV", "EUR", "PETR4");
    }
    @Test void missingChangesAndWrongCurrenciesAreNotInventedAsZero() {
        when(client.getTickerStocks(anyString())).thenReturn(new BrapiQuoteResponse(Arrays.asList(null,
                new BrapiQuoteResult("PETR4", "PETR4", new BrapiQuoteData("P", "BRL", BigDecimal.TEN, null)),
                new BrapiQuoteResult("VALE3", "VALE3", new BrapiQuoteData("V", "USD", BigDecimal.TEN, BigDecimal.ONE)),
                new BrapiQuoteResult("ITUB4", "ITUB4", new BrapiQuoteData("I", "BRL", null, BigDecimal.ONE)))));
        assertThat(service.getTicker().items()).extracting(MarketTickerResponse.Item::symbol).containsExactly("IBOV", "IFIX", "EUR", "USD");
    }
    @Test void sharesMemoryCacheAndRedisAcrossUsersAndInstances() {
        var result = service.getTicker();
        assertThat(service.getTicker()).isSameAs(result);
        when(cache.get(anyString())).thenReturn(json.writeValueAsString(result));
        assertThat(create(clock).getTicker()).isEqualTo(result);
        verify(client, times(2)).getTickerStocks(anyString());
        verify(client, times(2)).getTickerIndex(anyString());
        verify(client).getTickerCurrencies();
    }
    @Test void expiredOrCorruptCacheIsRefreshed() {
        when(cache.get(anyString())).thenReturn("broken-json");
        assertThat(service.getTicker().items()).hasSize(15);
        verify(cache).invalidEntry();
        var old = service.getTicker();
        when(cache.get(anyString())).thenReturn(json.writeValueAsString(old));
        assertThat(create(Clock.offset(clock, Duration.ofMinutes(6))).getTicker().fetchedAt()).isAfter(old.fetchedAt());
        verify(client, times(4)).getTickerStocks(anyString());
    }
    @Test void totalOutageReturnsAnEmptySnapshotAndIsNegativelyCached() {
        when(client.getTickerStocks(anyString())).thenThrow(new ExternalIntegrationException(503, "timeout"));
        when(client.getTickerIndex(anyString())).thenThrow(new ExternalIntegrationException(503, "timeout"));
        when(client.getTickerCurrencies()).thenThrow(new ExternalIntegrationException(503, "timeout"));
        assertThat(service.getTicker().items()).isEmpty();
        service.getTicker();
        // A total timeout must not fan out into one request per symbol.
        verify(client, times(2)).getTickerStocks(anyString());
        verify(cache).put(anyString(), anyString(), eq(Duration.ofSeconds(60)));
    }
    @Test void concurrentRequestsDoNotFanOutOrBlockOnTheProvider() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(client.getTickerStocks(anyString())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return new BrapiQuoteResponse(List.of());
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(service::getTicker);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                assertThat(executor.submit(service::getTicker).get(1, TimeUnit.SECONDS).items()).isEmpty();
            } finally { release.countDown(); }
            assertThat(first.get(2, TimeUnit.SECONDS).items()).hasSize(4);
        }
        verify(client, times(12)).getTickerStocks(anyString());
    }
}
