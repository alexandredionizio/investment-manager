package com.investmanager.api.b3import;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class B3PartialImportSelectionTest {
    private static final LocalDate DAY = LocalDate.of(2026, 9, 15);

    private B3PreviewRow trade(int line, String symbol, String side) {
        return new B3PreviewRow(line, DAY, side, "Mercado à Vista", "-", "XP", symbol,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, List.of(), List.of());
    }
    private B3ReconciliationResponse.Row checked(B3PreviewRow row, String status, Long assetId) {
        return new B3ReconciliationResponse.Row(row.excelRow(), DAY, row.ticker(), "XP", row.movementType(),
                assetId, 1L, row.quantity(), row.unitPrice(), status,
                status.equals("READY") ? List.of() : List.of("Ativo não identificado"));
    }

    @Test void importsOnlyUnrelatedSafeInstrumentsAndKeepsSourceRowNumbers() {
        var buy = trade(2,"PETR4","Compra");
        var sell = trade(3,"PETR4","Venda");
        var unknown = trade(4,"BARI11","Compra");
        var another = trade(5,"BBAS3","Compra");
        var all = List.of(buy,sell,unknown,another);
        var reconciled = List.of(checked(buy,"READY",11L), checked(sell,"READY",11L),
                checked(unknown,"BLOCKED",null), checked(another,"READY",14L));
        var result = B3PartialImportSelection.evaluate(new B3PreviewResponse("file.xlsx",4,4,0,all),
                new B3ReconciliationResponse("file.xlsx",1L,4,3,0,1,reconciled));
        assertEquals(List.of(2,3,5),result.accepted().stream().map(B3PreviewRow::excelRow).toList());
        assertEquals(List.of(4),result.excluded().stream().map(B3PartialImportSelection.Excluded::excelRow).toList());
        assertEquals("BARI11",result.excluded().getFirst().ticker());
    }

    @Test void neverImportsASellWhenAnotherRowOfTheSameAssetNeedsReview() {
        var buy = trade(2,"ABCB4F","Compra");
        var sell = trade(3,"ABCB4","Venda");
        var result = B3PartialImportSelection.evaluate(
                new B3PreviewResponse("f",2,2,0,List.of(buy,sell)),
                new B3ReconciliationResponse("f",1L,2,1,1,0,List.of(
                        checked(buy,"REVIEW",15L),checked(sell,"READY",15L))));
        assertTrue(result.accepted().isEmpty());
        assertEquals(2,result.excluded().size());
    }

    @Test void sameDayExpiryDoesNotBlockAllEgie3Purchases() {
        var first = new B3PreviewRow(12, LocalDate.of(2026, 10, 23), "Compra", "Mercado à Vista", "-",
                "XP", "EGIE3", BigDecimal.valueOf(100), new BigDecimal("30.79"), new BigDecimal("3079.00"), List.of(), List.of());
        var dated = new B3PreviewRow(42, LocalDate.of(2026, 8, 20), "Compra", "Mercado à Vista", "20/08/2026",
                "XP", "EGIE3", BigDecimal.valueOf(200), new BigDecimal("27.84"), new BigDecimal("5568.00"), List.of(), List.of());
        var last = new B3PreviewRow(54, LocalDate.of(2026, 7, 30), "Compra", "Mercado à Vista", "-",
                "XP", "EGIE3", BigDecimal.valueOf(100), new BigDecimal("29.58"), new BigDecimal("2958.00"), List.of(), List.of());
        var rows = List.of(first, dated, last);
        var result = B3PartialImportSelection.evaluate(
                new B3PreviewResponse("b3.xlsx", 3, 3, 0, rows),
                new B3ReconciliationResponse("b3.xlsx", 1L, 3, 3, 0, 0,
                        rows.stream().map(r -> checked(r, "READY", 8L)).toList()));
        assertEquals(List.of(12, 42, 54), result.accepted().stream().map(B3PreviewRow::excelRow).toList());
        assertTrue(result.excluded().isEmpty());
    }

    @Test void differentExpiryStillBlocksWholeInstrumentAndExplainsWhichRow() {
        var safe = trade(12, "EGIE3", "Compra");
        var wrong = new B3PreviewRow(42, DAY, "Compra", "Mercado à Vista", "16/09/2026",
                "XP", "EGIE3", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, List.of(), List.of());
        var result = B3PartialImportSelection.evaluate(
                new B3PreviewResponse("b3.xlsx", 2, 2, 0, List.of(safe, wrong)),
                new B3ReconciliationResponse("b3.xlsx", 1L, 2, 2, 0, 0,
                        List.of(checked(safe, "READY", 8L), checked(wrong, "READY", 8L))));
        assertTrue(result.accepted().isEmpty());
        assertEquals(2, result.excluded().size());
        assertTrue(result.excluded().stream().anyMatch(e -> e.excelRow() == 42 && e.reason().contains("Prazo/Vencimento incompatível")));
    }

    @Test void stopsWhenPreviewAndReconciliationDisagree() {
        var buy = trade(2,"PETR4","Compra");
        assertThrows(IllegalStateException.class, () -> B3PartialImportSelection.evaluate(
                new B3PreviewResponse("f",1,1,0,List.of(buy)),
                new B3ReconciliationResponse("f",1L,1,0,0,1,List.of())));
    }
}
