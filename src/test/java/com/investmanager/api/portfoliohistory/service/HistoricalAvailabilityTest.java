package com.investmanager.api.portfoliohistory.service;
import com.investmanager.api.asset.*;
import com.investmanager.api.quote.model.HistoricalQuote;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class HistoricalAvailabilityTest {
    @org.junit.jupiter.api.Test void stopsAtGapButDoesNotTruncateAClosedPosition() {
        var stock = mock(Asset.class);
        when(stock.getType()).thenReturn(AssetType.STOCK);
        var day = LocalDate.of(2026,11,3);
        var trades = java.util.List.<com.investmanager.api.transaction.Transaction>of();
        var positions = mock(HistoricalPositionCalculator.class);
        when(positions.lastRequiredQuoteDate(trades,day.plusDays(15))).thenReturn(day.plusDays(15));
        when(positions.requiresQuotes(trades,day.plusDays(1),day.plusDays(14))).thenReturn(true);
        var start = new HistoricalQuote(day,BigDecimal.TEN);
        var end = new HistoricalQuote(day.plusDays(15),BigDecimal.TEN);
        for (var prices : List.of(List.of(start),List.of(start,end)))
            assertEquals(day,HistoricalAvailability.confirmedEnd(day,day.plusDays(15),
                    Map.of(stock,prices),Map.of(stock,trades),positions));
        when(positions.lastRequiredQuoteDate(trades,day.plusDays(15))).thenReturn(day);
        assertEquals(day.plusDays(15),HistoricalAvailability.confirmedEnd(day,day.plusDays(15),
                Map.of(stock,List.of(start)),Map.of(stock,trades),positions));
    }

    @Test void capsAtLastFixedIncomeQuoteWithoutAlteringOtherAssetPrices() {
        Asset fixed = mock(Asset.class);
        when(fixed.getType()).thenReturn(AssetType.FIXED_INCOME);
        Asset stock = mock(Asset.class);
        when(stock.getType()).thenReturn(AssetType.STOCK);
        LocalDate end=LocalDate.of(2026,11,15);
        assertEquals(end.minusDays(2), HistoricalAvailability.completeThrough(end,Map.of(
                fixed,List.of(new HistoricalQuote(end.minusDays(2),BigDecimal.TEN)),
                stock,List.of(new HistoricalQuote(end,BigDecimal.TEN)))));
    }
}
