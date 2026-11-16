package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PortfolioReturnControllerTest {

    private PortfolioReturnService portfolioReturnService;
    private PortfolioReturnController controller;
    private Authentication authentication;

    @BeforeEach
    void setUp() {

        portfolioReturnService =
                mock(PortfolioReturnService.class);

        authentication =
                mock(Authentication.class);

        controller =
                new PortfolioReturnController(
                        portfolioReturnService
                );

        when(authentication.getName())
                .thenReturn("10");
    }

    @Test
    void shouldReturnIndividualReturnWithoutAveragingClassRates() {
        var expected = new PortfolioReturnResponse(1L, LocalDate.of(2026, 10, 15),
                LocalDate.of(2026, 11, 13), new BigDecimal("0.1047"), List.of());
        when(portfolioReturnService.getReturnsForAsset(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L),
                org.mockito.ArgumentMatchers.eq(PortfolioHistoryPeriod.ONE_MONTH),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(LocalDate.class), org.mockito.ArgumentMatchers.eq(9L)))
                .thenReturn(expected);
        var response = controller.returnsByAsset(1L, 9L, PortfolioHistoryPeriod.ONE_MONTH, authentication);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("AVAILABLE", response.getBody().status());
        assertEquals(new BigDecimal("0.1047"), response.getBody().totalReturn());
    }

    @Test
    void shouldReturnPortfolioReturnsForCustomPeriod() {

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate startDate =
                LocalDate.of(2026, 1, 1);

        LocalDate endDate =
                LocalDate.of(2026, 9, 21);

        PortfolioReturnResponse expectedResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        startDate,
                        endDate,
                        new BigDecimal("0.1500000000"),
                        List.of()
                );

        when(
                portfolioReturnService.getReturns(
                        portfolioId,
                        userId,
                        PortfolioHistoryPeriod.CUSTOM,
                        startDate,
                        endDate,
                        null
                )
        ).thenReturn(
                expectedResponse
        );

        ResponseEntity<PortfolioReturnResponse> response =
                controller.findReturns(
                        portfolioId,
                        PortfolioHistoryPeriod.CUSTOM,
                        startDate,
                        endDate,
                        authentication
                );

        assertEquals(
                200,
                response.getStatusCode().value()
        );

        assertSame(
                expectedResponse,
                response.getBody()
        );

        verify(
                portfolioReturnService
        ).getReturns(
                portfolioId,
                userId,
                PortfolioHistoryPeriod.CUSTOM,
                startDate,
                endDate,
                null
        );
    }

    @Test
    void shouldUseCurrentDateAsReferenceForNonCustomPeriod() {

        Long portfolioId = 1L;
        Long userId = 10L;

        LocalDate today =
                LocalDate.now();

        PortfolioReturnResponse expectedResponse =
                new PortfolioReturnResponse(
                        portfolioId,
                        today.minusYears(1),
                        today,
                        new BigDecimal("0.1200000000"),
                        List.of()
                );

        when(
                portfolioReturnService.getReturns(
                        portfolioId,
                        userId,
                        PortfolioHistoryPeriod.ONE_YEAR,
                        null,
                        null,
                        today
                )
        ).thenReturn(
                expectedResponse
        );

        ResponseEntity<PortfolioReturnResponse> response =
                controller.findReturns(
                        portfolioId,
                        PortfolioHistoryPeriod.ONE_YEAR,
                        null,
                        null,
                        authentication
                );

        assertEquals(
                200,
                response.getStatusCode().value()
        );

        assertSame(
                expectedResponse,
                response.getBody()
        );

        verify(
                portfolioReturnService
        ).getReturns(
                portfolioId,
                userId,
                PortfolioHistoryPeriod.ONE_YEAR,
                null,
                null,
                today
        );
    }
    @Test
    void byClassUsesExistingWeightedCalculatorAndIsolatesMissingCoverage() {
        com.investmanager.api.asset.AssetType stock = com.investmanager.api.asset.AssetType.STOCK;
        when(portfolioReturnService.getReturnsForClass(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L),
                org.mockito.ArgumentMatchers.eq(PortfolioHistoryPeriod.ONE_MONTH),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(LocalDate.class), org.mockito.ArgumentMatchers.eq(stock)))
            .thenReturn(new PortfolioReturnResponse(1L, LocalDate.of(2026, 10, 15),
                    LocalDate.of(2026, 11, 13), new BigDecimal("0.1047"), List.of()));
        ResponseEntity<java.util.List<PortfolioReturnController.ClassReturnResponse>> result =
                controller.returnsByClass(1L, PortfolioHistoryPeriod.ONE_MONTH, authentication);
        assertEquals(200, result.getStatusCode().value());
        assertEquals(com.investmanager.api.asset.AssetType.values().length, result.getBody().size());
        assertEquals("AVAILABLE", result.getBody().getFirst().status());
        assertEquals(new BigDecimal("0.1047"), result.getBody().getFirst().totalReturn());
        assertEquals("UNAVAILABLE", result.getBody().get(1).status());
    }

    @Test
    void allPeriodExplainsWhichHistoricalAssetIsMissingWithoutInventingReturn() {
        when(portfolioReturnService.getReturnsForClass(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L),
                org.mockito.ArgumentMatchers.eq(PortfolioHistoryPeriod.ALL),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(LocalDate.class),
                org.mockito.ArgumentMatchers.eq(com.investmanager.api.asset.AssetType.STOCK)))
                .thenThrow(new com.investmanager.api.valuation.ValuationUnavailableException(
                        "Histórico de PETR4 anterior aos últimos três meses não disponível na fonte gratuita; não foi possível calcular o período completo"));

        var response = controller.returnsByClass(1L, PortfolioHistoryPeriod.ALL, authentication);
        var stock = response.getBody().stream()
                .filter(v -> v.assetClass() == com.investmanager.api.asset.AssetType.STOCK)
                .findFirst().orElseThrow();
        assertEquals("UNAVAILABLE", stock.status());
        assertEquals(null, stock.totalReturn());
        org.junit.jupiter.api.Assertions.assertTrue(stock.reason().contains("PETR4"));
        org.junit.jupiter.api.Assertions.assertTrue(stock.reason().contains("fonte gratuita"));
    }

    @Test
    void twelveMonthsReportsHistoricalQuoteDateOnIndividualAsset() {
        when(portfolioReturnService.getReturnsForAsset(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L),
                org.mockito.ArgumentMatchers.eq(PortfolioHistoryPeriod.ONE_YEAR),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(LocalDate.class), org.mockito.ArgumentMatchers.eq(9L)))
                .thenThrow(new HistoricalQuoteUnavailableException("BOVA11", LocalDate.of(2025, 11, 15)));
        var result = controller.returnsByAsset(1L, 9L, PortfolioHistoryPeriod.ONE_YEAR, authentication).getBody();
        assertEquals("UNAVAILABLE", result.status());
        assertEquals(null, result.totalReturn());
        org.junit.jupiter.api.Assertions.assertTrue(result.reason().contains("BOVA11"));
        org.junit.jupiter.api.Assertions.assertTrue(result.reason().contains("2025-11-15"));
    }

    @Test
    void unexpectedExceptionNeverLeaksTechnicalDetailsToClient() {
        when(portfolioReturnService.getReturnsForClass(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(10L),
                org.mockito.ArgumentMatchers.eq(PortfolioHistoryPeriod.ALL),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.any(LocalDate.class),
                org.mockito.ArgumentMatchers.eq(com.investmanager.api.asset.AssetType.FII)))
                .thenThrow(new IllegalStateException("secret internal connection string"));
        var result = controller.returnsByClass(1L, PortfolioHistoryPeriod.ALL, authentication).getBody().stream()
                .filter(v -> v.assetClass() == com.investmanager.api.asset.AssetType.FII).findFirst().orElseThrow();
        assertEquals("UNAVAILABLE", result.status());
        org.junit.jupiter.api.Assertions.assertFalse(result.reason().contains("secret"));
    }

}