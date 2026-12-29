package com.investmanager.api.portfoliohistory;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.benchmark.client.bcb.BcbClient;
import com.investmanager.api.benchmark.controller.BenchmarkComparisonController;
import com.investmanager.api.benchmark.repository.BenchmarkQuoteRepository;
import com.investmanager.api.benchmark.calculator.CdiReturnCalculator;
import com.investmanager.api.benchmark.calculator.IbovReturnCalculator;
import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.benchmark.service.*;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.*;
import com.investmanager.api.portfoliohistory.service.*;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.HistoricalQuoteService;
import com.investmanager.api.shared.exception.GlobalExceptionHandler;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.transaction.TransactionType;
import com.investmanager.api.transaction.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.ResourceAccessException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DashboardDataAvailabilityTest {
    private final LocalDate first = LocalDate.of(2026, 9, 20);
    private final LocalDate end = first.plusDays(1);
    private PortfolioRepository portfolios;
    private IncomeRepository incomeRepository;
    private TransactionRepository transactions;
    private HistoricalQuoteService quotes;
    private CdiBenchmarkService cdi;
    private IbovBenchmarkService ibov;
    private PortfolioReturnService returns;
    private PortfolioHistoryService history;
    private BenchmarkComparisonService comparison;
    private Asset asset;
    private Portfolio portfolio;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        portfolios = mock(PortfolioRepository.class);
        incomeRepository = mock(IncomeRepository.class);
        transactions = mock(TransactionRepository.class);
        quotes = mock(HistoricalQuoteService.class);
        cdi = mock(CdiBenchmarkService.class);
        ibov = mock(IbovBenchmarkService.class);
        portfolio = new Portfolio();
        asset = new Asset();
        asset.setTicker("ITUB4");
        when(portfolios.findByIdAndUserId(1L, 10L)).thenReturn(Optional.of(portfolio));
        var positions = new HistoricalPositionCalculator();
        var resolver = new HistoricalQuoteResolver();
        returns = new PortfolioReturnService(portfolios, transactions, incomeRepository, quotes,
                new PortfolioHistoryDateGenerator(), new PortfolioHistoryDateRangeResolver(), positions, resolver,
                new PortfolioHistoricalValueCalculator(positions, resolver), new com.investmanager.api.income.service.IncomePaymentPolicy(java.time.Clock.fixed(java.time.Instant.parse("2026-10-31T15:00:00Z"), java.time.ZoneId.of("America/Sao_Paulo"))));
        history = new PortfolioHistoryService(portfolios, transactions, quotes,
                new PortfolioHistoryGranularityResolver(), new PortfolioHistoryDateRangeResolver(),
                new PortfolioHistoryDateGenerator(), positions, resolver);
        comparison = new BenchmarkComparisonService(returns, cdi, ibov, new CdiReturnCalculator(), new IbovReturnCalculator());
        mvc = MockMvcBuilders.standaloneSetup(new PortfolioReturnController(returns))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @ParameterizedTest
    @EnumSource(PortfolioHistoryPeriod.class)
    void emptyPortfolioHasNoCalculatedReturnsOrHistoryForEveryPeriod(PortfolioHistoryPeriod period) {
        var result = returns.getReturns(1L, 10L, period, first, end, end);
        assertThat(result.totalReturn()).isNull();
        assertThat(result.points()).isEmpty();
        assertThat(result.startDate()).isBeforeOrEqualTo(result.endDate());
        assertThat(history.getHistory(1L, 10L, period, first, end, end).points()).isEmpty();
        assertThat(comparison.getComparison(1L, 10L, period, first, end, end)).isEmpty();
        verifyNoInteractions(quotes, cdi, ibov);
    }

    @Test
    void firstDayHasValuationButNotYetMeasuredReturn() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        var result = returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, first);
        assertThat(result.totalReturn()).isNull();
        assertThat(result.points()).isEmpty();
        assertThat(history.getHistory(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, first).points())
                .singleElement().satisfies(point -> assertThat(point.value()).isEqualByComparingTo("1000"));
    }

    @Test
    void singleOlderPurchaseIsEnoughToMeasureRealZeroWithoutSnapshots() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN), new HistoricalQuote(end, BigDecimal.TEN));
        var result = returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end);
        assertThat(result.totalReturn()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(result.points()).hasSize(2);
        assertThat(result.points().getFirst().dailyReturn()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(result.points().getLast().dailyReturn()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void oneDayCustomPeriodCanHaveMeasuredReturnWhenThereIsPreviousCapital() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN), new HistoricalQuote(end, new BigDecimal("11")));
        assertThat(returns.getReturns(1L, 10L, PortfolioHistoryPeriod.CUSTOM, end, end, null).totalReturn())
                .isEqualByComparingTo("0.1");
    }

    @Test
    void periodBeforeFirstTransactionAndFutureOnlyPortfolioAreEmpty() {
        activity(buy(end.plusDays(1)));
        for (var period : PortfolioHistoryPeriod.values()) {
            assertThat(returns.getReturns(1L, 10L, period, first, end, end).totalReturn()).isNull();
            assertThat(history.getHistory(1L, 10L, period, first, end, end).points()).isEmpty();
        }
        verifyNoInteractions(quotes);
    }

    @Test
    void zeroValuationAfterClosingPositionDoesNotInventReturnWithoutCapital() {
        activity(buy(first.minusDays(3)), new Transaction(portfolio, asset, TransactionType.SELL,
                new BigDecimal("100"), BigDecimal.TEN, first.minusDays(2)));
        var result = returns.getReturns(1L, 10L, PortfolioHistoryPeriod.CUSTOM, first, end, null);
        assertThat(result.totalReturn()).isNull();
        assertThat(result.points()).isEmpty();
        assertThat(history.getHistory(1L, 10L, PortfolioHistoryPeriod.CUSTOM, first, end, null).points())
                .allSatisfy(point -> assertThat(point.value()).isEqualByComparingTo(BigDecimal.ZERO));
    }

    @Test
    void missingRequiredQuoteDoesNotBecomeZeroOrPartialValuation() {
        activity(buy(first));
        prices(new HistoricalQuote(end, BigDecimal.TEN));
        assertThatThrownBy(() -> returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end))
                .isInstanceOf(HistoricalQuoteUnavailableException.class);
        assertThatThrownBy(() -> history.getHistory(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end))
                .isInstanceOf(HistoricalQuoteUnavailableException.class);
    }

    @Test
    void missingBenchmarkDoesNotHidePortfolioOrOtherBenchmarkOrInventZero() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        when(ibov.load(any(), any())).thenReturn(List.of(
                new BenchmarkQuote(BenchmarkType.IBOV, first, new BigDecimal("100")),
                new BenchmarkQuote(BenchmarkType.IBOV, end, new BigDecimal("110"))));
        var points = comparison.getComparison(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end);
        assertThat(points).hasSize(2).allSatisfy(point -> {
            assertThat(point.cdiReturn()).isNull();
            assertThat(point.portfolioReturn()).isEqualByComparingTo(BigDecimal.ZERO);
        });
        assertThat(points.getLast().ibovReturn()).isEqualByComparingTo("0.1");
    }

    @Test
    void benchmarkStartingLateIsNotComparedAsThoughItHadInitialBaseline() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        when(ibov.load(any(), any())).thenReturn(List.of(new BenchmarkQuote(BenchmarkType.IBOV, end, BigDecimal.TEN)));
        when(cdi.load(any(), any())).thenReturn(List.of(new BenchmarkQuote(BenchmarkType.CDI, end, BigDecimal.ZERO)));
        assertThat(comparison.getComparison(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end))
                .allSatisfy(point -> { assertThat(point.ibovReturn()).isNull(); assertThat(point.cdiReturn()).isNull(); });
    }

    @Test
    void providerTimeoutIsStillAnError() {
        activity(buy(first));
        var failure = new ResourceAccessException("timeout");
        when(quotes.getHistoricalQuotes(anyString(), any(LocalDate.class), any(LocalDate.class), any())).thenThrow(failure);
        assertThatThrownBy(() -> returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end)).isSameAs(failure);
        assertThatThrownBy(() -> history.getHistory(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end)).isSameAs(failure);
    }

    @Test
    void benchmarkTechnicalFailureIsNotAnEmptyComparison() {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        var failure = new IllegalStateException("provider failure");
        when(cdi.load(any(), any())).thenThrow(failure);
        assertThatThrownBy(() -> comparison.getComparison(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end)).isSameAs(failure);
    }

    @Test
    void databaseFailureIsNotAnEmptyPortfolio() {
        var failure = new DataAccessResourceFailureException("database unavailable");
        when(transactions.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(1L, 10L)).thenThrow(failure);
        assertThatThrownBy(() -> returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end)).isSameAs(failure);
    }

    @Test
    void ownershipAndPeriodValidationStillApplyToEmptyPortfolio() {
        assertThatThrownBy(() -> returns.getReturns(1L, 10L, PortfolioHistoryPeriod.CUSTOM, end, first, null))
                .isInstanceOf(IllegalArgumentException.class);
        when(portfolios.findByIdAndUserId(1L, 10L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end))
                .isInstanceOf(PortfolioNotFoundException.class);
    }

    @Test
    void emptyAllHttpResponseKeepsStructureAndSerializesExplicitNull() throws Exception {
        mvc.perform(get("/api/v1/portfolios/1/returns").param("period", "ALL")
                .principal(new UsernamePasswordAuthenticationToken("10", null, List.of())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.portfolioId").value(1))
                .andExpect(jsonPath("$.startDate").isString()).andExpect(jsonPath("$.endDate").isString())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"totalReturn\":null")))
                .andExpect(jsonPath("$.points").isEmpty());
    }

    @Test
    void quoteUnavailableHasExplicitHttpErrorWithoutInventingSuccess() throws Exception {
        activity(buy(first));
        mvc.perform(get("/api/v1/portfolios/1/returns").param("period", "CUSTOM")
                .param("startDate", first.toString()).param("endDate", end.toString())
                .principal(new UsernamePasswordAuthenticationToken("10", null, List.of())))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("Cotação indisponível"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void comparisonRemainsHttp200WithEitherOrBothBenchmarksUnavailable(boolean rates, boolean index) throws Exception {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN), new HistoricalQuote(end, new BigDecimal("11")));
        if (rates) when(cdi.load(any(),any())).thenReturn(List.of(
                new BenchmarkQuote(BenchmarkType.CDI, first.minusDays(2), new BigDecimal("0.05"))));
        else when(cdi.load(any(),any())).thenThrow(
                new com.investmanager.api.benchmark.exception.BenchmarkHistoryIncompleteException("pending"));
        if (index) when(ibov.load(any(),any())).thenReturn(List.of(
                new BenchmarkQuote(BenchmarkType.IBOV,first.minusDays(2),BigDecimal.TEN),
                new BenchmarkQuote(BenchmarkType.IBOV,end,new BigDecimal("11"))));
        else when(ibov.load(any(),any())).thenThrow(
                new com.investmanager.api.shared.integration.ExternalIntegrationException(503, "offline"));
        var mvc = MockMvcBuilders.standaloneSetup(new BenchmarkComparisonController(comparison))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var response = mvc.perform(get("/api/v1/portfolios/1/benchmark-comparison")
                .param("period","CUSTOM").param("startDate",first.toString()).param("endDate",end.toString())
                .principal(new UsernamePasswordAuthenticationToken("10",null,List.of())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].portfolioReturn").value(0))
                .andExpect(jsonPath("$[1].portfolioReturn").value(0.1))
                .andExpect(jsonPath("$[1].cdiStatus").value(rates ? "AVAILABLE" : "PENDING"))
                .andExpect(jsonPath("$[1].ibovStatus").value(index ? "AVAILABLE" : "PROVIDER_UNAVAILABLE"));
        if (!rates) response.andExpect(jsonPath("$[1].cdiReturn").value(org.hamcrest.Matchers.nullValue()));
        if (!index) response.andExpect(jsonPath("$[1].ibovReturn").value(org.hamcrest.Matchers.nullValue()));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,404", "false,404", "true,200", "false,200"})
    void sgsNoValuesDistinguishesEmptyHistoryFromContradictoryStoredCoverage(boolean cachedCdi, int providerStatus) throws Exception {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        when(ibov.load(any(), any())).thenReturn(List.of(
                new BenchmarkQuote(BenchmarkType.IBOV, first, new BigDecimal("100")),
                new BenchmarkQuote(BenchmarkType.IBOV, end, new BigDecimal("110"))));
        var storedQuote = new BenchmarkQuote(BenchmarkType.CDI, first, new BigDecimal("0.05"));
        var fixture = new com.investmanager.api.benchmark.service.BenchmarkHistoryFixture();
        var benchmarkRepository = fixture.repository;
        if (cachedCdi) fixture.put(storedQuote);
        var builder = org.springframework.web.client.RestClient.builder();
        var bcbServer = org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
        bcbServer.expect(org.springframework.test.web.client.ExpectedCount.once(),
                        org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(org.springframework.http.HttpStatus.valueOf(providerStatus))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body("""
                                {"erro":{"statusCode":404,"detail":"br.gov.bcb.pec.sgs.comum.excecoes.SGSNegocioException: Value(s) not found"}}
                                """));
        var realCdi = new CdiBenchmarkService(new BcbClient(builder), fixture.synchronizer);
        var realComparison = new BenchmarkComparisonService(returns, realCdi, ibov,
                new CdiReturnCalculator(), new IbovReturnCalculator());
        var comparisonMvc = MockMvcBuilders.standaloneSetup(new BenchmarkComparisonController(realComparison))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var response = comparisonMvc.perform(get("/api/v1/portfolios/1/benchmark-comparison")
                        .param("period", "CUSTOM").param("startDate", first.toString()).param("endDate", end.toString())
                        .principal(new UsernamePasswordAuthenticationToken("10", null, List.of())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].portfolioReturn").value(0))
                .andExpect(jsonPath("$[1].ibovReturn").value(0.1));
        if (cachedCdi) {
            // Even a contradictory upstream response cannot suppress a confirmed local publication.
            response.andExpect(jsonPath("$[0].cdiReturn").value(0))
                    .andExpect(jsonPath("$[1].cdiReturn").value(0.0005))
                    .andExpect(jsonPath("$[1].cdiStatus").value("AVAILABLE"));
        } else {
            response.andExpect(content().string(org.hamcrest.Matchers.containsString("\"cdiReturn\":null")));
            response.andExpect(jsonPath("$[*].cdiReturn", org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.nullValue())));
            response.andExpect(jsonPath("$[0].cdiStatus").value("NO_BASE"));
        }
        assertThat(fixture.rows).hasSize(cachedCdi ? 1 : 0);
        verifyNoInteractions(fixture.writer);
        if (cachedCdi) {
            assertThat(benchmarkRepository.findByBenchmarkAndDateBetweenOrderByDateAsc(BenchmarkType.CDI, first, end))
                    .containsExactly(storedQuote);
        }
        verify(benchmarkRepository, never()).save(any());
        bcbServer.verify();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"2026-10-30,0.05", "2026-10-31,0.05", "2026-11-01,0"})
    void performanceIncludesOnlyPaidIncomeEvenWhenCustomRangeExtendsIntoFuture(String payment, String expectedReturn) {
        activity(buy(first));
        prices(new HistoricalQuote(first, BigDecimal.TEN));
        LocalDate paymentDate = LocalDate.parse(payment);
        var income = new com.investmanager.api.income.Income(portfolio, asset,
                com.investmanager.api.income.IncomeType.DIVIDEND, new BigDecimal("0.50"),
                new BigDecimal("100"), first, paymentDate);
        when(incomeRepository.findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(1L, 10L))
                .thenReturn(List.of(income));
        var result = returns.getReturns(1L, 10L, PortfolioHistoryPeriod.CUSTOM, paymentDate, paymentDate, null);
        assertThat(result.totalReturn()).isEqualByComparingTo(expectedReturn);
        assertThat(result.points()).hasSize(1);
        assertThat(income.getQuantity()).isEqualByComparingTo("100");
        verify(incomeRepository, never()).save(any());
    }

    @Test
    void recalculatesEveryPointWithCorrectedPricesAndEquivalentSplitAdjustedUnits() {
        try (var trace = org.slf4j.MDC.putCloseable("dashboard", java.util.UUID.randomUUID().toString())) {
            asset.setType(com.investmanager.api.asset.AssetType.ETF);
            activity(buy(first));
            prices(new HistoricalQuote(first, BigDecimal.TEN), new HistoricalQuote(end, new BigDecimal("11")));
            var reference = returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end);
            assertThat(reference.points()).hasSize(2);
            assertThat(reference.points().getFirst().dailyReturn()).isEqualByComparingTo("0");
            assertThat(reference.points().getLast().dailyReturn()).isEqualByComparingTo("0.1");
            // The ledger has BUY/SELL only. Compare equivalent units after a 2:1 adjustment.
            activity(new Transaction(portfolio, asset, TransactionType.BUY, new BigDecimal("200"), new BigDecimal("5"), first));
            prices(new HistoricalQuote(first, new BigDecimal("5")), new HistoricalQuote(end, new BigDecimal("5.50")));
            assertThat(returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end)).isEqualTo(reference);
            prices(new HistoricalQuote(first, new BigDecimal("5")), new HistoricalQuote(end, new BigDecimal("6")));
            assertThat(returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end).totalReturn())
                    .isEqualByComparingTo("0.2");
            activity();
            assertThat(returns.getReturns(1L, 10L, PortfolioHistoryPeriod.ALL, null, null, end).points()).isEmpty();
            assertThatThrownBy(() -> returns.getReturns(1L, 11L, PortfolioHistoryPeriod.ALL, null, null, end))
                    .isInstanceOf(PortfolioNotFoundException.class);
            assertThatThrownBy(() -> returns.getReturns(2L, 10L, PortfolioHistoryPeriod.ALL, null, null, end))
                    .isInstanceOf(PortfolioNotFoundException.class);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "2021-02-12,2021-02-17", "2022-02-25,2022-03-02", "2023-02-17,2023-02-22",
            "2024-02-09,2024-02-14", "2025-02-28,2025-03-05", "2026-02-13,2026-02-18",
            "2020-12-23,2020-12-28", "2020-12-30,2021-01-04", "2023-12-28,2024-01-02",
            "2025-04-17,2025-04-22" })
    void confirmedReturnsAcrossClosuresButNeverAcrossAMissingSession(LocalDate before, LocalDate after) {
        asset.setType(com.investmanager.api.asset.AssetType.ETF);
        activity(buy(before));
        var opening = new HistoricalQuote(before, BigDecimal.TEN);
        var resumed = new HistoricalQuote(after, new BigDecimal("11"));
        var next = new HistoricalQuote(after.plusDays(1), new BigDecimal("11"));
        prices(opening, resumed, next);
        var period = PortfolioHistoryPeriod.ALL;
        var result = returns.getReturns(1L,10L,period,null,null,next.date());
        assertThat(result.incomplete()).isFalse();
        assertThat(result.endDate()).isEqualTo(next.date());
        assertThat(result.totalReturn()).isEqualByComparingTo("0.1");
        assertThat(result.points()).anyMatch(point -> point.date().equals(after)
                && point.dailyReturn().compareTo(new BigDecimal("0.1")) == 0);
        assertThat(history.getHistory(1L,10L,period,null,null,next.date()).endDate()).isEqualTo(next.date());
        prices(opening, next);
        var truncated = returns.getReturns(1L,10L,period,null,null,next.date());
        assertThat(truncated.incomplete()).isTrue();
        assertThat(truncated.endDate()).isEqualTo(before);
        assertThat(truncated.interruption().date()).isEqualTo(after);
        assertThat(history.getHistory(1L,10L,period,null,null,next.date()).endDate()).isEqualTo(before);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"2020-03-11,2021-02-17", "2025-12-26,2026-02-18"})
    void fullObservedDateSequenceContinuesAfterCarnival(LocalDate start, LocalDate reopening) throws Exception {
        asset.setType(com.investmanager.api.asset.AssetType.STOCK);
        activity(buy(start));
        var last = LocalDate.of(2026,11,13);
        var observations = new java.util.ArrayList<HistoricalQuote>();
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("src/test/resources/im068/b3-sessions.txt"))) {
            var parts = line.split(" ");
            for (String ordinal : parts[1].split(",")) {
                var date = LocalDate.ofYearDay(Integer.parseInt(parts[0]), Integer.parseInt(ordinal));
                if (!date.isBefore(start)) observations.add(new HistoricalQuote(date, BigDecimal.TEN));
            }
        }
        prices(observations.toArray(HistoricalQuote[]::new));
        var result = returns.getReturns(1L,10L,PortfolioHistoryPeriod.ALL,null,null,last);
        assertThat(result.endDate()).isEqualTo(last);
        assertThat(result.points()).anyMatch(p -> p.date().equals(reopening));
        assertThat(result.totalReturn()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(result.incomplete()).isFalse();
    }

    @Test void closedPositionDoesNotRequirePricesUntilReopening() {
        asset.setType(com.investmanager.api.asset.AssetType.STOCK);
        var start = LocalDate.of(2026,2,12);
        var next = LocalDate.of(2026,2,20);
        activity(buy(start), new Transaction(portfolio, asset, TransactionType.SELL,
                new BigDecimal("100"), BigDecimal.TEN, start.plusDays(1)), buy(next));
        prices(new HistoricalQuote(start,BigDecimal.TEN),new HistoricalQuote(next,BigDecimal.TEN));
        assertThat(returns.getReturns(1L,10L,PortfolioHistoryPeriod.ALL,null,null,next).endDate()).isEqualTo(next);
    }

    @ParameterizedTest
    @EnumSource(value = PortfolioHistoryPeriod.class, names = {"ONE_MONTH", "ONE_YEAR", "ALL"})
    void chartsAndCardsReachExactlyTheLastConfirmedSession(PortfolioHistoryPeriod period) {
        var start = LocalDate.of(2025,11,3);
        var cutoff = LocalDate.of(2026,12,23);
        var through = LocalDate.of(2026,12,29);
        var calendar = new com.investmanager.api.quote.service.B3TradingCalendar();
        asset.setType(com.investmanager.api.asset.AssetType.STOCK);
        activity(buy(start));
        prices(start.datesUntil(cutoff.plusDays(1)).filter(calendar::session)
                .map(day -> new HistoricalQuote(day,day.equals(cutoff) ? new BigDecimal("11") : BigDecimal.TEN))
                .toArray(HistoricalQuote[]::new));
        var card = returns.getReturns(1L,10L,period,null,null,through);
        var chart = history.getHistory(1L,10L,period,null,null,through);
        assertThat(card.status()).isEqualTo("PARTIAL");
        assertThat(card.endDate()).isEqualTo(cutoff);
        assertThat(card.totalReturn()).isEqualByComparingTo("0.10");
        assertThat(card.interruption().date()).isEqualTo(LocalDate.of(2026,12,28));
        assertThat(chart.endDate()).isEqualTo(cutoff);
        assertThat(chart.points().getLast().date()).isEqualTo(cutoff);
        assertThat(chart.points().getLast().value()).isEqualByComparingTo("1100");
        assertThat(chart.points().stream().filter(p -> p.date().equals(cutoff))).hasSize(1);
    }

    private Transaction buy(LocalDate date) {
        return new Transaction(portfolio, asset, TransactionType.BUY, new BigDecimal("100"), BigDecimal.TEN, date);
    }

    private void activity(Transaction... values) {
        when(transactions.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(1L, 10L)).thenReturn(List.of(values));
        when(transactions.findByPortfolioIdOrderByTransactionDateAscIdAsc(1L)).thenReturn(List.of(values));
    }

    private void prices(HistoricalQuote... values) {
        when(quotes.getHistoricalQuotes(anyString(), any(LocalDate.class), any(LocalDate.class), any())).thenReturn(List.of(values));
    }
}
