package com.investmanager.api.valuation;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.Map;

class FixedIncomeHistoricalSeriesTest {
    @Test void batchAccrualMatchesExistingContractualFactor() {
        var fixed=new FixedIncomeCalculator(mock(IndexRateService.class), mock(FinancialCalendar.class));
        var initial=LocalDate.of(2026,11,1);
        var last=LocalDate.of(2026,11,15);
        var terms=new ValuationTerms(ValuationTerms.Instrument.CDB,ValuationTerms.RateType.PRE_FIXED,
                new BigDecimal("12"),null,ValuationTerms.DayCount.ACT_365,
                initial,LocalDate.of(2029,1,1),null,null,true,true);
        var values=fixed.factorSeries(terms,List.of(initial,initial.plusDays(1),last));
        assertEquals(BigDecimal.ONE,values.get(initial));
        assertEquals(0,fixed.factor(terms,last).compareTo(values.get(last)));
    }
    @Test void recentCdiGapLeavesOnlyConfirmedDatesWithoutInventingRates() {
        var index = mock(IndexRateService.class);
        var calendar = mock(FinancialCalendar.class);
        var fixed = new FixedIncomeCalculator(index, calendar);
        var start = LocalDate.of(2026,11,12);
        var missing = start.plusDays(1);
        var end = start.plusDays(3);
        var terms = new ValuationTerms(ValuationTerms.Instrument.CDB,
                ValuationTerms.RateType.CDI_PERCENT, null, new BigDecimal("100"),
                ValuationTerms.DayCount.BUSINESS_252, start, LocalDate.of(2029,1,1),
                null,null,true,true);
        when(calendar.businessDay(start)).thenReturn(true);
        when(calendar.businessDay(missing)).thenReturn(true);
        when(index.rates(12, start, end.minusDays(1)))
                .thenReturn(Map.of(start,new BigDecimal("0.05")));
        var result = fixed.factorSeries(terms, List.of(start,start.plusDays(1),end));
        assertTrue(result.containsKey(start));
        assertTrue(result.containsKey(start.plusDays(1)));
        assertFalse(result.containsKey(end));
    }
    @Test void recentMissingCdiUsesLastDateWithCompleteFactorAndNeverFabricatesRate() {
        var index = mock(IndexRateService.class);
        var calendar = new FinancialCalendar();
        var fixed = new FixedIncomeCalculator(index, calendar);
        var start = LocalDate.of(2026, 11, 12);
        var requested = LocalDate.of(2026, 11, 15);
        var terms = new ValuationTerms(ValuationTerms.Instrument.LCI,
                ValuationTerms.RateType.CDI_PERCENT, null, new BigDecimal("100"),
                ValuationTerms.DayCount.BUSINESS_252, start, LocalDate.of(2029,1,1),
                null,null,true,true);
        when(index.rates(12, start, requested.minusDays(1)))
                .thenReturn(Map.of(start, new BigDecimal("0.05")));
        var actual = fixed.latestConfirmedFactor(terms, requested);
        assertEquals(LocalDate.of(2026,11,13),actual.date());
        assertTrue(actual.factor().compareTo(BigDecimal.ONE) > 0);
        verify(index).rates(12,start,requested.minusDays(1));
    }

    @Test void internalCdiGapNeverSilentlySkipsMissingBusinessRate() {
        var index=mock(IndexRateService.class);
        var calendar=mock(FinancialCalendar.class);
        var fixed=new FixedIncomeCalculator(index,calendar);
        var start=LocalDate.of(2026,11,11);
        var end=start.plusDays(4);
        var terms=new ValuationTerms(ValuationTerms.Instrument.CDB,
                ValuationTerms.RateType.CDI_PERCENT,null,new BigDecimal("100"),
                ValuationTerms.DayCount.BUSINESS_252,start,LocalDate.of(2029,1,1),
                null,null,true,true);
        when(calendar.businessDay(any())).thenReturn(true);
        when(index.rates(12,start,end.minusDays(1))).thenReturn(Map.of(
                start,new BigDecimal("0.05"),start.plusDays(2),new BigDecimal("0.06")));
        assertThrows(ValuationUnavailableException.class,()->fixed.factorSeries(terms,List.of(end)));
    }

}
