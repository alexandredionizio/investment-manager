package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.calculator.CdiReturnCalculator;
import com.investmanager.api.benchmark.calculator.IbovReturnCalculator;
import com.investmanager.api.benchmark.dto.BenchmarkComparisonPointResponse;
import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnResponse;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnSeriesPoint;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BenchmarkComparisonServiceTest {

    @Mock
    private PortfolioReturnService portfolioReturnService;

    @Mock
    private CdiBenchmarkService cdiBenchmarkService;

    @Mock
    private IbovBenchmarkService ibovBenchmarkService;

    private BenchmarkComparisonService service;

    @BeforeEach
    void setUp() {

        service = new BenchmarkComparisonService(
                portfolioReturnService,
                cdiBenchmarkService,
                ibovBenchmarkService,
                new CdiReturnCalculator(),
                new IbovReturnCalculator()
        );
    }

    @Test
    void shouldCombinePortfolioCdiAndIbovReturns() {

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate startDate =
                LocalDate.of(2026, 9, 1);

        LocalDate endDate =
                LocalDate.of(2026, 9, 3);

        PortfolioHistoryPeriod period =
                PortfolioHistoryPeriod.ONE_MONTH;

        PortfolioReturnResponse portfolioResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        startDate,
                        endDate,
                        new BigDecimal("0.0200000000"),
                        List.of(
                                portfolioPoint(
                                        LocalDate.of(2026, 9, 1),
                                        "0.0000000000"
                                ),
                                portfolioPoint(
                                        LocalDate.of(2026, 9, 2),
                                        "0.0100000000"
                                ),
                                portfolioPoint(
                                        LocalDate.of(2026, 9, 3),
                                        "0.0200000000"
                                )
                        )
                );

        when(portfolioReturnService.getReturns(
                portfolioId,
                userId,
                period,
                null,
                null,
                endDate
        )).thenReturn(portfolioResponse);

        when(cdiBenchmarkService.load(
                startDate,
                endDate
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                LocalDate.of(2026, 9, 1),
                                "0.05000000"
                        ),
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                LocalDate.of(2026, 9, 2),
                                "0.05000000"
                        ),
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                LocalDate.of(2026, 9, 3),
                                "0.05000000"
                        )
                )
        );

        when(ibovBenchmarkService.load(
                startDate,
                endDate
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                LocalDate.of(2026, 9, 1),
                                "140000.00"
                        ),
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                LocalDate.of(2026, 9, 2),
                                "141400.00"
                        ),
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                LocalDate.of(2026, 9, 3),
                                "142800.00"
                        )
                )
        );

        List<BenchmarkComparisonPointResponse> result =
                service.getComparison(
                        portfolioId,
                        userId,
                        period,
                        null,
                        null,
                        endDate
                );

        assertThat(result).hasSize(3);

        assertThat(result.get(0).portfolioReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(0).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(0).ibovReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(1).portfolioReturn())
                .isEqualByComparingTo("0.0100000000");

        assertThat(result.get(1).cdiReturn())
                .isEqualByComparingTo("0.0005000000");

        assertThat(result.get(1).ibovReturn())
                .isEqualByComparingTo("0.0100000000");

        assertThat(result.get(2).portfolioReturn())
                .isEqualByComparingTo("0.0200000000");

        assertThat(result.get(2).cdiReturn())
                .isEqualByComparingTo("0.0010002500");

        assertThat(result.get(2).ibovReturn())
                .isEqualByComparingTo("0.0200000000");

        verify(cdiBenchmarkService)
                .load(startDate, endDate);

        verify(ibovBenchmarkService)
                .load(startDate, endDate);
    }

    @Test
    void shouldCarryForwardLastBenchmarkReturnsWhenDateHasNoQuote() {

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate friday =
                LocalDate.of(2026, 9, 18);

        LocalDate saturday =
                LocalDate.of(2026, 9, 19);

        LocalDate sunday =
                LocalDate.of(2026, 9, 20);

        PortfolioHistoryPeriod period =
                PortfolioHistoryPeriod.ONE_MONTH;

        PortfolioReturnResponse portfolioResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        friday,
                        sunday,
                        BigDecimal.ZERO,
                        List.of(
                                portfolioPoint(friday, "0"),
                                portfolioPoint(saturday, "0"),
                                portfolioPoint(sunday, "0")
                        )
                );

        when(portfolioReturnService.getReturns(
                portfolioId,
                userId,
                period,
                null,
                null,
                sunday
        )).thenReturn(portfolioResponse);

        when(cdiBenchmarkService.load(
                friday,
                sunday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                friday,
                                "0.05000000"
                        )
                )
        );

        when(ibovBenchmarkService.load(
                friday,
                sunday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                friday,
                                "140000.00"
                        )
                )
        );

        List<BenchmarkComparisonPointResponse> result =
                service.getComparison(
                        portfolioId,
                        userId,
                        period,
                        null,
                        null,
                        sunday
                );

        assertThat(result).hasSize(3);

        assertThat(result.get(0).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(1).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(2).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(0).ibovReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(1).ibovReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(2).ibovReturn())
                .isEqualByComparingTo("0");
    }

    @Test
    void shouldUseEffectivePortfolioPeriodForBenchmarks() {

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate requestedEndDate =
                LocalDate.of(2026, 9, 22);

        LocalDate effectiveStartDate =
                LocalDate.of(2026, 7, 10);

        PortfolioHistoryPeriod period =
                PortfolioHistoryPeriod.ONE_YEAR;

        PortfolioReturnResponse portfolioResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        effectiveStartDate,
                        requestedEndDate,
                        BigDecimal.ZERO,
                        List.of(
                                portfolioPoint(
                                        effectiveStartDate,
                                        "0"
                                )
                        )
                );

        when(portfolioReturnService.getReturns(
                portfolioId,
                userId,
                period,
                null,
                null,
                requestedEndDate
        )).thenReturn(portfolioResponse);

        when(cdiBenchmarkService.load(
                effectiveStartDate,
                requestedEndDate
        )).thenReturn(List.of());

        when(ibovBenchmarkService.load(
                effectiveStartDate,
                requestedEndDate
        )).thenReturn(List.of());

        // No historical CDI observations were returned. A lookback cannot
        // establish a confirmed baseline, so the service must not repeat a
        // failed/empty fetch for an earlier interval.
        service.getComparison(
                portfolioId,
                userId,
                period,
                null,
                null,
                requestedEndDate
        );

        verify(cdiBenchmarkService)
                .load(
                        effectiveStartDate,
                        requestedEndDate
                );

        verify(ibovBenchmarkService)
                .load(
                        effectiveStartDate,
                        requestedEndDate
                );

        // Neither provider should be queried for a longer interval without
        // any confirmed quote in the originally requested window.
        org.mockito.Mockito.verifyNoMoreInteractions(cdiBenchmarkService, ibovBenchmarkService);
    }

    @Test
    void shouldCalculateBenchmarksCorrectlyWhenPeriodStartsOnWeekend() {
        // Keep the Friday baseline inside the free rolling window on every run.
        service = new BenchmarkComparisonService(portfolioReturnService, cdiBenchmarkService,
                ibovBenchmarkService, new CdiReturnCalculator(), new IbovReturnCalculator(),
                java.time.Clock.fixed(java.time.Instant.parse("2026-09-22T15:00:00Z"), java.time.ZoneId.of("America/Sao_Paulo")));

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate friday =
                LocalDate.of(2026, 9, 18);

        LocalDate saturday =
                LocalDate.of(2026, 9, 19);

        LocalDate sunday =
                LocalDate.of(2026, 9, 20);

        LocalDate monday =
                LocalDate.of(2026, 9, 21);

        LocalDate lookbackStartDate =
                saturday.minusDays(7);

        PortfolioHistoryPeriod period =
                PortfolioHistoryPeriod.CUSTOM;

        PortfolioReturnResponse portfolioResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        saturday,
                        monday,
                        BigDecimal.ZERO,
                        List.of(
                                portfolioPoint(saturday, "0"),
                                portfolioPoint(sunday, "0"),
                                portfolioPoint(monday, "0")
                        )
                );

        when(portfolioReturnService.getReturns(
                portfolioId,
                userId,
                period,
                saturday,
                monday,
                null
        )).thenReturn(portfolioResponse);

        when(cdiBenchmarkService.load(
                saturday,
                monday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                monday,
                                "0.05000000"
                        )
                )
        );

        when(ibovBenchmarkService.load(
                saturday,
                monday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                monday,
                                "141400.00"
                        )
                )
        );

        when(cdiBenchmarkService.load(
                lookbackStartDate,
                monday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                friday,
                                "0.05000000"
                        ),
                        benchmarkQuote(
                                BenchmarkType.CDI,
                                monday,
                                "0.05000000"
                        )
                )
        );

        when(ibovBenchmarkService.load(
                lookbackStartDate,
                monday
        )).thenReturn(
                List.of(
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                friday,
                                "140000.00"
                        ),
                        benchmarkQuote(
                                BenchmarkType.IBOV,
                                monday,
                                "141400.00"
                        )
                )
        );

        List<BenchmarkComparisonPointResponse> result =
                service.getComparison(
                        portfolioId,
                        userId,
                        period,
                        saturday,
                        monday,
                        null
                );

        assertThat(result).hasSize(3);

        assertThat(result.get(0).date())
                .isEqualTo(saturday);

        assertThat(result.get(0).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(0).ibovReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(1).date())
                .isEqualTo(sunday);

        assertThat(result.get(1).cdiReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(1).ibovReturn())
                .isEqualByComparingTo("0");

        assertThat(result.get(2).date())
                .isEqualTo(monday);

        assertThat(result.get(2).cdiReturn())
                .isEqualByComparingTo("0.0005000000");

        assertThat(result.get(2).ibovReturn())
                .isEqualByComparingTo("0.0100000000");

        verify(cdiBenchmarkService)
                .load(saturday, monday);

        verify(ibovBenchmarkService)
                .load(saturday, monday);

        verify(cdiBenchmarkService)
                .load(lookbackStartDate, monday);

        verify(ibovBenchmarkService)
                .load(lookbackStartDate, monday);
    }

    @Test
    void threeMonthWeekendWithoutVerifiedIbovBaselineDoesNotTriggerUnsupportedRange() {
        var clock = java.time.Clock.fixed(java.time.Instant.parse("2026-11-15T15:00:00Z"),
                java.time.ZoneId.of("America/Sao_Paulo"));
        var compared = new BenchmarkComparisonService(portfolioReturnService, cdiBenchmarkService,
                ibovBenchmarkService, new CdiReturnCalculator(), new IbovReturnCalculator(), clock);
        LocalDate start = LocalDate.of(2026, 8, 15);
        LocalDate end = LocalDate.of(2026, 11, 15);
        when(portfolioReturnService.getReturns(14L, 10L, PortfolioHistoryPeriod.THREE_MONTHS,
                null, null, end)).thenReturn(new PortfolioReturnResponse(14L, start, end,
                BigDecimal.ZERO, List.of(portfolioPoint(start, "0"), portfolioPoint(end, "0.01"))));
        when(cdiBenchmarkService.load(start,end)).thenReturn(List.of(benchmarkQuote(BenchmarkType.CDI,start,"0.05")));
        when(ibovBenchmarkService.load(start,end)).thenReturn(List.of(
                benchmarkQuote(BenchmarkType.IBOV, LocalDate.of(2026,8,17), "140000")));
        var rows = compared.getComparison(14L,10L,PortfolioHistoryPeriod.THREE_MONTHS,null,null,end);
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(row.ibovReturn()).isNull());
        assertThat(rows.getFirst().cdiReturn()).isNotNull();
        org.mockito.Mockito.verify(ibovBenchmarkService).load(start,end);
        org.mockito.Mockito.verifyNoMoreInteractions(ibovBenchmarkService);
    }

    @Test
    void ibovProviderFailurePreservesConfirmedPortfolioAndCdiWithoutInventingIbov() {
        LocalDate start = LocalDate.of(2026, 10, 15);
        LocalDate end = LocalDate.of(2026, 10, 16);
        when(portfolioReturnService.getReturns(9L, 10L, PortfolioHistoryPeriod.ONE_MONTH,
                null, null, end)).thenReturn(new PortfolioReturnResponse(9L, start, end,
                new BigDecimal("0.10"), List.of(portfolioPoint(start, "0"), portfolioPoint(end, "0.10"))));
        when(cdiBenchmarkService.load(start, end)).thenReturn(List.of(
                benchmarkQuote(BenchmarkType.CDI, start, "0.05"),
                benchmarkQuote(BenchmarkType.CDI, end, "0.05")));
        when(ibovBenchmarkService.load(start, end))
                .thenThrow(new com.investmanager.api.shared.integration.ExternalIntegrationException(502, "http_400"));
        var result = service.getComparison(9L, 10L, PortfolioHistoryPeriod.ONE_MONTH, null, null, end);
        assertThat(result).hasSize(2);
        assertThat(result.get(1).portfolioReturn()).isEqualByComparingTo("0.10");
        assertThat(result.get(1).cdiReturn()).isNotNull();
        assertThat(result).allSatisfy(row -> assertThat(row.ibovReturn()).isNull());
    }

    @Test
    void cdiProviderFailurePreservesConfirmedPortfolioAndIbovWithoutInventingCdi() {
        LocalDate start = LocalDate.of(2026, 10, 15);
        LocalDate end = LocalDate.of(2026, 10, 16);
        when(portfolioReturnService.getReturns(9L, 10L, PortfolioHistoryPeriod.ONE_MONTH,
                null, null, end)).thenReturn(new PortfolioReturnResponse(9L, start, end,
                new BigDecimal("0.10"), List.of(portfolioPoint(start, "0"), portfolioPoint(end, "0.10"))));
        when(cdiBenchmarkService.load(start, end))
                .thenThrow(new com.investmanager.api.shared.integration.ExternalIntegrationException(503, "timeout"));
        when(ibovBenchmarkService.load(start, end)).thenReturn(List.of(
                benchmarkQuote(BenchmarkType.IBOV, start, "140000"),
                benchmarkQuote(BenchmarkType.IBOV, end, "141400")));
        var result = service.getComparison(9L, 10L, PortfolioHistoryPeriod.ONE_MONTH, null, null, end);
        assertThat(result).hasSize(2);
        assertThat(result.get(1).portfolioReturn()).isEqualByComparingTo("0.10");
        assertThat(result.get(1).ibovReturn()).isNotNull();
        assertThat(result).allSatisfy(row -> assertThat(row.cdiReturn()).isNull());
    }

    private PortfolioReturnSeriesPoint portfolioPoint(
            LocalDate date,
            String cumulativeReturn) {

        return new PortfolioReturnSeriesPoint(
                date,
                BigDecimal.ZERO,
                new BigDecimal(cumulativeReturn)
        );
    }

    private BenchmarkQuote benchmarkQuote(
            BenchmarkType benchmark,
            LocalDate date,
            String value) {

        return new BenchmarkQuote(
                benchmark,
                date,
                new BigDecimal(value)
        );
    }
}
