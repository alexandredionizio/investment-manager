package com.investmanager.api.quote.service;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.quote.client.BrapiClient;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.client.dto.BrapiHistoricalData;
import com.investmanager.api.quote.client.dto.BrapiHistoricalPrice;
import com.investmanager.api.quote.client.dto.BrapiHistoricalResponse;
import com.investmanager.api.quote.client.dto.BrapiHistoricalResult;
import com.investmanager.api.quote.client.mapper.BrapiHistoricalQuoteMapper;
import com.investmanager.api.quote.client.mapper.BrapiHistoricalRangeMapper;
import com.investmanager.api.quote.exception.QuoteNotFoundException;
import com.investmanager.api.quote.model.HistoricalQuote;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HistoricalQuoteServiceTest {

    @Mock
    private BrapiClient brapiClient;

    @Mock
    private AssetQuoteSupport quoteSupport;

    private HistoricalQuoteService historicalQuoteService;

    @BeforeEach
    void setUp() {

        org.mockito.Mockito.lenient().when(quoteSupport.requireSupported(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        BrapiHistoricalQuoteMapper historicalQuoteMapper =
                new BrapiHistoricalQuoteMapper();

        BrapiHistoricalRangeMapper historicalRangeMapper =
                new BrapiHistoricalRangeMapper();

        historicalQuoteService =
                new HistoricalQuoteService(
                        brapiClient,
                        historicalQuoteMapper,
                        historicalRangeMapper, quoteSupport
                );
    }

    @Test
    void aSingleRollingSeriesComplementsBothHistoriesWithoutOverwritingB3OrLeakingFuturePrices() {
        var today = LocalDate.now(java.time.ZoneId.of("America/Sao_Paulo"));
        var archives = org.mockito.Mockito.mock(CotahistArchiveService.class);
        var cache = org.mockito.Mockito.mock(com.investmanager.api.shared.integration.MarketDataCache.class);
        var values = new java.util.HashMap<String,String>();
        when(cache.get(org.mockito.ArgumentMatchers.anyString())).thenAnswer(i -> values.get(i.<String>getArgument(0)));
        org.mockito.Mockito.doAnswer(i -> {
            values.put(i.getArgument(0), i.getArgument(1)); return null;
        }).when(cache).put(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        var service = new HistoricalQuoteService(brapiClient, new BrapiHistoricalQuoteMapper(),
                new BrapiHistoricalRangeMapper(), quoteSupport, cache,
                new com.investmanager.api.shared.integration.IntegrationProperties(), archives);
        var b3 = new HistoricalQuote(today.minusDays(9), new BigDecimal("42.26"));
        when(archives.quotes(org.mockito.ArgumentMatchers.eq("ITUB4"), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(b3));
        int boundary = (int) java.time.temporal.ChronoUnit.DAYS.between(today.minusMonths(3), today);
        var prices = List.of(boundary, 10, 9, 8, 1, 0).stream().map(days -> new BrapiHistoricalPrice(
                today.minusDays(days).atStartOfDay(java.time.ZoneId.of("America/Sao_Paulo")).toEpochSecond(),
                null, null, null, BigDecimal.TEN, null, BigDecimal.ONE)).toList();
        when(brapiClient.getHistoricalQuotes("ITUB4","3mo","1d")).thenReturn(new BrapiHistoricalResponse(
                List.of(new BrapiHistoricalResult("ITUB4", "ITUB4", false, new BrapiHistoricalData("1d","3mo",prices))), null, null));
        for (var from : List.of(today.minusYears(1), today.minusYears(6), today.minusDays(9))) {
            var result = service.getHistoricalQuotes("ITUB4", from, today.minusDays(1), PortfolioHistoryGranularity.DAILY);
            assertEquals(b3, result.get(result.size() - 3));
            assertEquals(today.minusDays(1), result.getLast().date());
            assertEquals(BigDecimal.TEN, result.getLast().closePrice());
            assertEquals(from.equals(b3.date()) ? 3 : 5, result.size());
        }
        verify(brapiClient).getHistoricalQuotes("ITUB4", "3mo", "1d");
    }

    @Test
    void shouldReturnHistoricalQuotes() {

        BrapiHistoricalPrice price =
                createHistoricalPrice();

        BrapiHistoricalResponse response =
                createHistoricalResponse(
                        "1d",
                        "1y",
                        price
                );

        when(brapiClient.getHistoricalQuotes(
                "ITUB4",
                "1y",
                "1d"
        )).thenReturn(response);

        List<HistoricalQuote> quotes =
                historicalQuoteService.getHistoricalQuotes(
                        "ITUB4",
                        PortfolioHistoryPeriod.ONE_YEAR,
                        PortfolioHistoryGranularity.WEEKLY
                );

        assertEquals(1, quotes.size());

        assertEquals(
                LocalDate.of(2026, 9, 18),
                quotes.getFirst().date()
        );

        assertEquals(
                new BigDecimal("42.26"),
                quotes.getFirst().closePrice()
        );

        verify(brapiClient).getHistoricalQuotes(
                "ITUB4",
                "1y",
                "1d"
        );
    }

    @Test
    void shouldReturnHistoricalQuotesForCustomPeriod() {

        LocalDate endDate = LocalDate.now(java.time.ZoneId.of("America/Sao_Paulo")).minusDays(1);
        LocalDate startDate = endDate.minusDays(17);
        var price = new BrapiHistoricalPrice(endDate.atStartOfDay(java.time.ZoneId.of("America/Sao_Paulo")).toEpochSecond(),
                null, null, null, new BigDecimal("42.26"), null, null);

        BrapiHistoricalResponse response =
                createHistoricalResponse(
                        "1d",
                        "1mo",
                        price
                );

        when(brapiClient.getHistoricalQuotes(
                "ITUB4",
                "3mo",
                "1d"
        )).thenReturn(response);

        List<HistoricalQuote> quotes =
                historicalQuoteService.getHistoricalQuotes(
                        "ITUB4",
                        startDate,
                        endDate,
                        PortfolioHistoryGranularity.DAILY
                );

        assertEquals(1, quotes.size());

        assertEquals(
                endDate,
                quotes.getFirst().date()
        );

        assertEquals(
                new BigDecimal("42.26"),
                quotes.getFirst().closePrice()
        );

        verify(brapiClient).getHistoricalQuotes(
                "ITUB4",
                "3mo",
                "1d"
        );
    }

    @Test
    void shouldThrowExceptionWhenHistoricalResponseIsEmpty() {

        BrapiHistoricalResponse response =
                new BrapiHistoricalResponse(
                        List.of(),
                        "2026-09-18T15:45:12.189Z",
                        0L
                );

        when(brapiClient.getHistoricalQuotes(
                "ABCXYZ",
                "1mo",
                "1d"
        )).thenReturn(response);

        assertThrows(
                QuoteNotFoundException.class,
                () -> historicalQuoteService.getHistoricalQuotes(
                        "ABCXYZ",
                        PortfolioHistoryPeriod.ONE_MONTH,
                        PortfolioHistoryGranularity.DAILY
                )
        );

        verify(brapiClient).getHistoricalQuotes(
                "ABCXYZ",
                "1mo",
                "1d"
        );
    }

    @Test
    void shouldThrowExceptionWhenCustomPeriodUsesPredefinedMethod() {

        assertThrows(
                IllegalArgumentException.class,
                () -> historicalQuoteService.getHistoricalQuotes(
                        "ITUB4",
                        PortfolioHistoryPeriod.CUSTOM,
                        PortfolioHistoryGranularity.DAILY
                )
        );
    }

    @Test
    void shouldThrowExceptionWhenCustomDatesAreMissing() {

        assertThrows(
                IllegalArgumentException.class,
                () -> historicalQuoteService.getHistoricalQuotes(
                        "ITUB4",
                        null,
                        null,
                        PortfolioHistoryGranularity.DAILY
                )
        );
    }

    @Test
    void shouldThrowExceptionWhenCustomEndDateIsBeforeStartDate() {

        LocalDate startDate =
                LocalDate.of(2026, 9, 18);

        LocalDate endDate =
                LocalDate.of(2026, 9, 17);

        assertThrows(
                IllegalArgumentException.class,
                () -> historicalQuoteService.getHistoricalQuotes(
                        "ITUB4",
                        startDate,
                        endDate,
                        PortfolioHistoryGranularity.DAILY
                )
        );
    }

    @Test
    void refusesUncachedRequestsBeyondThreeMonthFreeLimitWithoutCallingProvider() {
        LocalDate oldStart = LocalDate.now(java.time.ZoneId.of("America/Sao_Paulo")).minusMonths(5);
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Sao_Paulo"));
        assertThrows(com.investmanager.api.valuation.ValuationUnavailableException.class,
                () -> historicalQuoteService.getHistoricalQuotes("HGLG11", oldStart, today, PortfolioHistoryGranularity.DAILY));
        org.mockito.Mockito.verifyNoInteractions(brapiClient);
    }

    @Test
    void officialArchivesAvoidPaidBrapiQueriesWhenTheyCoverTheEndDate() {
        CotahistArchiveService archives = org.mockito.Mockito.mock(CotahistArchiveService.class);
        var start = LocalDate.of(2025, 11, 9);
        var end = LocalDate.of(2026, 11, 16);
        org.mockito.Mockito.when(archives.quotes("SAPR11", start, end)).thenReturn(List.of(
                new HistoricalQuote(LocalDate.of(2025, 11, 10), new BigDecimal("35.00")),
                new HistoricalQuote(LocalDate.of(2026, 11, 16), new BigDecimal("44.00"))));
        var service = new HistoricalQuoteService(brapiClient, new BrapiHistoricalQuoteMapper(),
                new BrapiHistoricalRangeMapper(), quoteSupport, null,
                new com.investmanager.api.shared.integration.IntegrationProperties(), archives);
        var quotes = service.getHistoricalQuotes("SAPR11", start, end, PortfolioHistoryGranularity.DAILY);
        assertEquals(2, quotes.size());
        org.mockito.Mockito.verifyNoInteractions(brapiClient);
    }

    @Test
    void failedRecentProviderDoesNotDiscardOfficialArchiveObservations() {
        CotahistArchiveService archives = org.mockito.Mockito.mock(CotahistArchiveService.class);
        var start = LocalDate.of(2025, 11, 9);
        var end = LocalDate.of(2026, 11, 16);
        org.mockito.Mockito.when(archives.quotes("SAPR11", start, end)).thenReturn(List.of(
                new HistoricalQuote(LocalDate.of(2026, 11, 5), new BigDecimal("44.00"))));
        org.mockito.Mockito.when(brapiClient.getHistoricalQuotes("SAPR11", "3mo", "1d"))
                .thenThrow(new com.investmanager.api.shared.integration.ExternalIntegrationException(400, "range_not_supported"));
        var service = new HistoricalQuoteService(brapiClient, new BrapiHistoricalQuoteMapper(),
                new BrapiHistoricalRangeMapper(), quoteSupport, null,
                new com.investmanager.api.shared.integration.IntegrationProperties(), archives);
        var quotes = service.getHistoricalQuotes("SAPR11", start, end, PortfolioHistoryGranularity.DAILY);
        assertEquals(1, quotes.size());
    }

    private BrapiHistoricalPrice createHistoricalPrice() {

        return new BrapiHistoricalPrice(
                1789700400L,
                new BigDecimal("42.40"),
                new BigDecimal("42.60"),
                new BigDecimal("41.98"),
                new BigDecimal("42.26"),
                5267500L,
                new BigDecimal("42.26")
        );
    }

    private BrapiHistoricalResponse createHistoricalResponse(
            String interval,
            String range,
            BrapiHistoricalPrice price) {

        BrapiHistoricalData data =
                new BrapiHistoricalData(
                        interval,
                        range,
                        List.of(price)
                );

        BrapiHistoricalResult result =
                new BrapiHistoricalResult(
                        "ITUB4",
                        "ITUB4",
                        false,
                        data
                );

        return new BrapiHistoricalResponse(
                List.of(result),
                "2026-09-18T15:45:12.189Z",
                0L
        );
    }

    @Test
    void shouldRejectMalformedProviderResponseInsteadOfReportingMissingQuote() {
        when(brapiClient.getHistoricalQuotes("ITUB4", "1mo", "1d"))
                .thenReturn(null, new BrapiHistoricalResponse(null, null, 0L),
                        new BrapiHistoricalResponse(List.of(new BrapiHistoricalResult("ITUB4", "ITUB4", false, null)), null, 0L));
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThrows(IllegalStateException.class, () -> historicalQuoteService.getHistoricalQuotes(
                    "ITUB4", PortfolioHistoryPeriod.ONE_MONTH, PortfolioHistoryGranularity.DAILY));
        }
    }

    @Test
    void shouldReportLegitimatelyEmptyHistoricalPricesAsUnavailable() {
        when(brapiClient.getHistoricalQuotes("ITUB4", "1mo", "1d")).thenReturn(
                new BrapiHistoricalResponse(List.of(new BrapiHistoricalResult("ITUB4", "ITUB4", false,
                        new BrapiHistoricalData("1d", "1mo", List.of()))), null, 0L));
        assertThrows(QuoteNotFoundException.class, () -> historicalQuoteService.getHistoricalQuotes(
                "ITUB4", PortfolioHistoryPeriod.ONE_MONTH, PortfolioHistoryGranularity.DAILY));
    }

}
