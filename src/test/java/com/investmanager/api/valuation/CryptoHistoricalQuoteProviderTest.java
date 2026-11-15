package com.investmanager.api.valuation;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import com.investmanager.api.shared.integration.ExternalCalls;
import org.springframework.web.client.RestClient;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class CryptoHistoricalQuoteProviderTest {
    @Test void mapsActualBrlPricesWithoutFabricatingMissingDates() throws Exception {
        var json = JsonMapper.builder().build().readTree("""
            {"prices":[[1793664000000,100.25],[1793707200000,101.50],
                       [1793836800000,103.75],[1793577600000,98.0]]}
            """);
        var rows = CryptoHistoricalQuoteProvider.parse(json, LocalDate.of(2026,11,3), LocalDate.of(2026,11,5));
        assertEquals(2, rows.size());
        assertEquals(LocalDate.of(2026,11,3), rows.getFirst().date());
        assertEquals(0, new BigDecimal("101.50").compareTo(rows.getFirst().closePrice()));
        assertEquals(LocalDate.of(2026,11,5), rows.getLast().date());
    }
    @Test void rejectsMalformedPayloadInsteadOfAssumingZero() throws Exception {
        var json = JsonMapper.builder().build().readTree("{\"prices\":[[1793664000000,-2]]}");
        assertThrows(ValuationUnavailableException.class, () ->
            CryptoHistoricalQuoteProvider.parse(json,LocalDate.of(2026,11,1),LocalDate.of(2026,11,9)));
    }
    @Test void reusesWiderCachedWindowWithoutAnotherExternalCall() throws Exception {
        ExternalCalls calls = mock(ExternalCalls.class);
        RestClient client = mock(RestClient.class);
        var json = JsonMapper.builder().build().readTree("""
                {"prices":[[1793664000000,100.25],[1793707200000,101.50],
                           [1793836800000,103.75]]}
                """);
        when(calls.get(eq("coingecko"), eq("history-brl"), any())).thenReturn(json);
        var provider = new CryptoHistoricalQuoteProvider(client, calls,
                Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC));
        assertEquals(2, provider.quotes(SupportedCryptocurrency.BTC,
                LocalDate.of(2026,11,3), LocalDate.of(2026,11,5)).size());
        assertEquals(1, provider.quotes(SupportedCryptocurrency.BTC,
                LocalDate.of(2026,11,3), LocalDate.of(2026,11,3)).size());
        verify(calls, times(1)).get(eq("coingecko"), eq("history-brl"), any());
    }

    @Test void concurrentSameWindowTriggersOnlyOneProviderRequest() throws Exception {
        ExternalCalls calls = mock(ExternalCalls.class);
        RestClient client = mock(RestClient.class);
        var json = JsonMapper.builder().build().readTree("""
                {"prices":[[1793664000000,100.25]]}
                """);
        when(calls.get(eq("coingecko"), eq("history-brl"), any())).thenAnswer(inv -> {
            Thread.sleep(70);
            return json;
        });
        var provider = new CryptoHistoricalQuoteProvider(client, calls,
                Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC));
        var from = LocalDate.of(2026,11,3);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { gate.await(); return provider.quotes(SupportedCryptocurrency.BTC, from, from); });
            var b = executor.submit(() -> { gate.await(); return provider.quotes(SupportedCryptocurrency.BTC, from, from); });
            gate.countDown();
            assertEquals(1, a.get(3, TimeUnit.SECONDS).size());
            assertEquals(1, b.get(3, TimeUnit.SECONDS).size());
        }
        verify(calls, times(1)).get(eq("coingecko"), eq("history-brl"), any());
    }

}
