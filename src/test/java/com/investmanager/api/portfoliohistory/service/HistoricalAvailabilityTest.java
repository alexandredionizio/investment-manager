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
