package com.investmanager.api.b3import;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.IncomeType;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class B3IncomeReconciliationServiceTest {
    private final B3IncomePreviewService previews = mock(B3IncomePreviewService.class);
    private final PortfolioRepository portfolios = mock(PortfolioRepository.class);
    private final AssetRepository assets = mock(AssetRepository.class);
    private final IncomeRepository incomes = mock(IncomeRepository.class);
    private final B3IncomeForecastMatcher forecasts = mock(B3IncomeForecastMatcher.class);
    private final B3IncomeReconciliationService service = new B3IncomeReconciliationService(previews, portfolios, assets, incomes, forecasts);
    private final MockMultipartFile file = new MockMultipartFile("file", "movimentacao.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", new byte[] {1});

    private B3IncomePreviewRow row(String product) {
        return new B3IncomePreviewRow(2, LocalDate.of(2026, 10, 15), "Juros Sobre Capital Próprio",
                product, "CORRETORA", "JCP", new BigDecimal("100"), new BigDecimal("0.20"),
                new BigDecimal("17.00"), List.of(), List.of());
    }

    @Test
    void refusesPortfolioOfAnotherUserBeforeReadingFile() {
        assertThrows(IllegalArgumentException.class, () -> service.reconcile(file, 10L, 99L));
        verifyNoInteractions(previews, assets, incomes);
    }

    @Test
    void identifiesTickerButBlocksAutomaticCommitWithoutBaseDate() {
        when(portfolios.findByIdAndUserId(10L, 99L)).thenReturn(Optional.of(mock(Portfolio.class)));
        when(previews.preview(file)).thenReturn(new B3IncomePreviewResponse("movimentacao.xlsx", 1, 1, 0, List.of(row("BBDC3 - BRADESCO"))));
        register("BBDC3","STOCK");
        var answer = service.reconcile(file, 10L, 99L);
        assertEquals(1, answer.identified());
        assertEquals("READY", answer.rows().get(0).status());
        assertTrue(answer.rows().get(0).messages().stream().anyMatch(m -> m.contains("líquido")));
        verify(incomes, never()).save(any(Income.class));
    }

    @Test
    void marksSuspectedDuplicateWithoutClaimingExactIdentity() {
        when(portfolios.findByIdAndUserId(10L, 99L)).thenReturn(Optional.of(mock(Portfolio.class)));
        when(previews.preview(file)).thenReturn(new B3IncomePreviewResponse("x.xlsx", 1, 1, 0, List.of(row("BBDC3"))));
        register("BBDC3","STOCK");
        Income existing = mock(Income.class);
        when(existing.getPaymentDate()).thenReturn(LocalDate.of(2026, 10, 15));
        when(existing.getType()).thenReturn(IncomeType.JCP);
        when(existing.getQuantity()).thenReturn(new BigDecimal("100"));
        when(existing.getAmountPerUnit()).thenReturn(new BigDecimal("0.17"));
        Asset asset = mock(Asset.class);
        when(asset.getId()).thenReturn(7L);
        when(existing.getAsset()).thenReturn(asset);
        when(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(10L)).thenReturn(List.of(existing));
        assertEquals("POSSIBLE_DUPLICATE", service.reconcile(file, 10L, 99L).rows().get(0).status());
        verify(incomes, never()).save(any(Income.class));
    }

    @Test
    void flagsAllSimilarFilePaymentsBeforeCommitAndKeepsDistinctPaymentReady() {
        when(portfolios.findByIdAndUserId(10L, 99L)).thenReturn(Optional.of(mock(Portfolio.class)));
        register("BBDC3","STOCK");
        var first = row("BBDC3");
        for (String credit : List.of("17.00", "17.01")) {
            var similar = new B3IncomePreviewRow(3, first.paymentDate(), first.movement(), "BBDC3 - BRADESCO",
                    first.institution(), first.type(), new BigDecimal("100.000"), first.unitPrice(),
                    new BigDecimal(credit), List.of(), List.of());
            var distinct = new B3IncomePreviewRow(4, first.paymentDate(), first.movement(), first.product(),
                    first.institution(), first.type(), first.quantity(), first.unitPrice(),
                    new BigDecimal("50.00"), List.of(), List.of());
            when(previews.preview(file)).thenReturn(new B3IncomePreviewResponse("x.xlsx", 3, 3, 0,
                    List.of(first, similar, distinct)));
            var result = service.reconcile(file, 10L, 99L);
            assertEquals(List.of("POSSIBLE_DUPLICATE", "POSSIBLE_DUPLICATE", "READY"),
                    result.rows().stream().map(B3IncomeReconciliationResponse.Row::status).toList());
            assertEquals("50.00", result.rows().get(2).netAmount());
            assertTrue(result.rows().get(0).messages().stream().anyMatch(m -> m.equals("Possível duplicidade com a linha 3.")));
            assertTrue(result.rows().get(1).messages().stream().anyMatch(m -> m.equals("Possível duplicidade com a linha 2.")));
        }
        verify(incomes, never()).save(any());
        verify(incomes, never()).saveAndFlush(any());
    }

    private void register(String ticker, String type) {
        var identity = mock(AssetRepository.IncomeIdentity.class);
        when(identity.getAssetId()).thenReturn(7L);
        when(identity.getAssetClass()).thenReturn(type);
        when(identity.getCode()).thenReturn(ticker);
        when(identity.getTicker()).thenReturn(ticker);
        when(assets.findIncomeIdentities(java.util.Set.of(ticker))).thenReturn(List.of(identity));
    }

    @Test void genericStockNeedsExplicitCompatibleReview() {
        register("BBDC3","STOCK");
        when(portfolios.findByIdAndUserId(10L,99L)).thenReturn(Optional.of(mock(Portfolio.class)));
        var row = new B3IncomePreviewRow(2,LocalDate.of(2025,1,2),"Rendimentos","BBDC3","XP","REVIEW",
                BigDecimal.TEN,BigDecimal.ONE,BigDecimal.TEN,List.of(),List.of());
        when(previews.preview(file)).thenReturn(new B3IncomePreviewResponse("x.xlsx",1,1,0,List.of(row)));
        var generic = service.reconcile(file,10L,99L).rows().getFirst();
        assertEquals("BLOCKED",generic.status());
        assertEquals("REVIEW",generic.classification());
        assertNull(generic.suggestedType());
        var reviewed = service.reconcile(file,10L,99L,java.util.Map.of(2,"JCP")).rows().getFirst();
        assertEquals("READY",reviewed.status());
        assertEquals("JCP",reviewed.suggestedType());
        assertEquals("BLOCKED",service.reconcile(file,10L,99L,java.util.Map.of(2,"FII_INCOME")).rows().getFirst().status());
    }
}
