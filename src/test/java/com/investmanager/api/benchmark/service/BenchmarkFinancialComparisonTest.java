package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.calculator.*;
import com.investmanager.api.benchmark.client.bcb.*;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.benchmark.exception.BenchmarkHistoryIncompleteException;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import static com.investmanager.api.benchmark.dto.BenchmarkComparisonPointResponse.Status.*;
import static com.investmanager.api.benchmark.model.BenchmarkType.*;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.EnumSource;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import static com.investmanager.api.benchmark.service.BenchmarkHistoryFixture.q;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BenchmarkFinancialComparisonTest {
    private final LocalDate start = LocalDate.of(2026, 10, 5);
    private final LocalDate end = start.plusDays(2);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-26T15:00:00Z"), ZoneOffset.UTC);
    private final PortfolioReturnService portfolio = mock(PortfolioReturnService.class);
    private final CdiBenchmarkService cdi = mock(CdiBenchmarkService.class);
    private final IbovBenchmarkService ibov = mock(IbovBenchmarkService.class);
    private final BenchmarkComparisonService service = new BenchmarkComparisonService(portfolio,cdi,ibov,
            new CdiReturnCalculator(),new IbovReturnCalculator(),clock);

    private void returns() {
        when(portfolio.getReturns(1L,2L,PortfolioHistoryPeriod.ALL,null,null,end)).thenReturn(
                new PortfolioReturnResponse(1L,start,end,new BigDecimal("-0.01"),List.of(
                        new PortfolioReturnSeriesPoint(start,new BigDecimal("0.10"),new BigDecimal("0.10")),
                        new PortfolioReturnSeriesPoint(start.plusDays(1),BigDecimal.ZERO,new BigDecimal("0.10")),
                        new PortfolioReturnSeriesPoint(end,new BigDecimal("-0.10"),new BigDecimal("-0.01")))));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true","true,false","false,true","false,false"})
    void keepsIndependentCurvesAndOriginalIndicator(boolean rates, boolean index) {
        returns();
        if (rates) when(cdi.load(any(),any())).thenReturn(List.of(
                q(CDI,"2026-10-05","0.10"), q(CDI,"2026-10-06","0.20")));
        else when(cdi.load(any(),any())).thenThrow(new BenchmarkHistoryIncompleteException("pending"));
        if (index) when(ibov.load(any(),any())).thenReturn(List.of(
                q(IBOV,"2026-10-05","100"),q(IBOV,"2026-10-06","99"),q(IBOV,"2026-10-07","103")));
        else when(ibov.load(any(),any())).thenThrow(new ExternalIntegrationException(503,"offline"));
        var rows = service.getComparison(1L,2L,PortfolioHistoryPeriod.ALL,null,null,end);
        assertThat(rows).hasSize(3);
        assertThat(rows.getFirst().date()).isEqualTo(start);
        assertThat(rows.getFirst().portfolioReturn()).isZero();
        var last = rows.getLast();
        assertThat(last.originalPortfolioReturn()).isEqualByComparingTo("-0.01");
        assertThat(last.portfolioReturn()).isEqualByComparingTo("-0.10");
        assertThat(last.cdiStatus()).isEqualTo(rates ? AVAILABLE : PENDING);
        assertThat(last.ibovStatus()).isEqualTo(index ? AVAILABLE : PROVIDER_UNAVAILABLE);
        if (rates) {
            assertThat(rows.getFirst().cdiReturn()).isZero();
            assertThat(last.cdiReturn()).isEqualByComparingTo("0.003002");
        } else assertThat(last.cdiReturn()).isNull();
        if (index) {
            assertThat(rows.getFirst().ibovReturn()).isZero();
            assertThat(last.ibovReturn()).isEqualByComparingTo("0.03");
        } else assertThat(last.ibovReturn()).isNull();
    }

    @Test void knownPrefixSurvivesAndMissingFactorCannotBeSkipped() {
        returns();
        when(cdi.load(any(),any())).thenReturn(List.of(q(CDI,"2026-10-05","0.05")));
        when(ibov.load(any(),any())).thenThrow(new BenchmarkHistoryIncompleteException("pending"));
        when(ibov.local(start,end)).thenReturn(List.of(q(IBOV,"2026-10-05","100"),q(IBOV,"2026-10-07","98")));
        var rows = service.getComparison(1L,2L,PortfolioHistoryPeriod.ALL,null,null,end);
        assertThat(rows.get(1).ibovStatus()).isEqualTo(PENDING);
        assertThat(rows.get(1).cdiReturn()).isEqualByComparingTo("0.0005");
        assertThat(rows.getLast().cdiReturn()).isNull();
        assertThat(rows.getLast().cdiStatus()).isEqualTo(GAP);
        assertThat(rows.getLast().ibovReturn()).isEqualByComparingTo("-0.02");
    }

    @Test void financialErrorsAreNotProviderFailures() {
        returns();
        when(cdi.load(any(),any())).thenThrow(new ArithmeticException());
        assertThatThrownBy(() -> service.getComparison(1L,2L,PortfolioHistoryPeriod.ALL,null,null,end))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test void syntheticOctoberMovesPreserveFlowsAndCompoundMultiplicatively() {
        var daily = new PortfolioDailyReturnCalculator();
        var up = daily.calculate(new PortfolioDailyReturnInput(start, amount(10000),amount(10531),
                amount(0),amount(0),amount(0)));
        var down = daily.calculate(new PortfolioDailyReturnInput(LocalDate.of(2026,10,26),
                amount(9000),amount(9031),amount(1000),amount(0),amount(0)));
        assertThat(up).isEqualByComparingTo("0.0531");
        assertThat(down).isEqualByComparingTo("-0.0969");
        assertThat(daily.calculate(new PortfolioDailyReturnInput(end, amount(9000),amount(9600),
                amount(1000),amount(400),amount(0)))).isZero();
        assertThat(daily.calculate(new PortfolioDailyReturnInput(end, amount(9000),amount(9590),
                amount(1000),amount(400),amount(10)))).isZero();
        assertThat(new PortfolioCumulativeReturnCalculator().calculate(List.of(up,down)))
                .isEqualByComparingTo("-0.04894539");
    }

    private BigDecimal amount(long value) { return BigDecimal.valueOf(value); }
}
