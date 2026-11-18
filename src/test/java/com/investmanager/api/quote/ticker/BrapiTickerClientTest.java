package com.investmanager.api.quote.ticker;

import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.shared.integration.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class BrapiTickerClientTest {
    ExternalCalls calls;
    MockRestServiceServer server;
    BrapiClient client;
    @BeforeEach void setup() {
        var properties = new IntegrationProperties();
        properties.getBrapi().setMaxAttempts(1);
        calls = new ExternalCalls(properties);
        var builder = RestClient.builder().baseUrl("https://brapi.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new BrapiClient(builder.build(), calls);
    }
    @AfterEach void close() { calls.close(); }
    @Test void readsBatchedStockPricesChangesAndSourceTime() {
        server.expect(requestTo("https://brapi.test/api/v2/stocks/quote?symbols=PETR4,VALE3")).andRespond(withSuccess(
                "{\"results\":[{\"symbol\":\"PETR4\",\"data\":{\"currency\":\"BRL\",\"regularMarketPrice\":44.04,\"regularMarketChangePercent\":-0.05,\"regularMarketTime\":\"2026-11-17T12:00:00Z\"}},{\"symbol\":\"VALE3\",\"data\":null}]}", MediaType.APPLICATION_JSON));
        var result = client.getTickerStocks("PETR4,VALE3");
        assertThat(result.results()).hasSize(2);
        assertThat(result.results().getFirst().data().regularMarketChangePercent()).isEqualByComparingTo("-0.05");
        assertThat(result.results().getFirst().data().regularMarketTime()).isEqualTo("2026-11-17T12:00:00Z");
        server.verify();
    }
    @Test void readsIndexEpochAndCurrencyNumericStrings() {
        server.expect(requestTo("https://brapi.test/api/quote/IFIX.SA")).andRespond(withSuccess(
                "{\"results\":[{\"symbol\":\"IFIX.SA\",\"regularMarketPrice\":3742.1,\"regularMarketChangePercent\":0,\"regularMarketTime\":1794916800}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://brapi.test/api/v2/currency?currency=EUR-BRL,USD-BRL")).andRespond(withSuccess(
                "{\"currency\":[{\"fromCurrency\":\"EUR\",\"toCurrency\":\"BRL\",\"bidPrice\":\"6.1234\",\"percentageChange\":\"0.27\",\"updatedAtTimestamp\":\"1794916800\"}]}", MediaType.APPLICATION_JSON));
        assertThat(client.getTickerIndex("IFIX.SA").results().getFirst().regularMarketTime()).isEqualTo("1794916800");
        assertThat(client.getTickerCurrencies().currency().getFirst().bidPrice()).isEqualByComparingTo("6.1234");
        server.verify();
    }
    @Test void readsSingleCurrencyPairForFallback() {
        server.expect(requestTo("https://brapi.test/api/v2/currency?currency=USD-BRL")).andRespond(withSuccess(
                "{\"currency\":[{\"fromCurrency\":\"USD\",\"toCurrency\":\"BRL\",\"bidPrice\":5.5,\"percentageChange\":0.1}]}", MediaType.APPLICATION_JSON));
        assertThat(client.getTickerCurrency("USD-BRL").currency()).hasSize(1);
        server.verify();
    }
    @Test void upstreamAuthorizationDoesNotBecomeUserLogoutOrLeakPayloads() {
        server.expect(anything()).andRespond(withUnauthorizedRequest().body("provider-secret"));
        assertThatThrownBy(client::getTickerCurrencies).isInstanceOfSatisfying(ExternalIntegrationException.class,
                error -> { assertThat(error.status()).isEqualTo(502); assertThat(error.getMessage()).doesNotContain("provider-secret"); });
        server.verify();
    }
}
