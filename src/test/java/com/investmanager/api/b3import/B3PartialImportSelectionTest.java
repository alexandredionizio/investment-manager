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

    @Test void stopsWhenPreviewAndReconciliationDisagree() {
        var buy = trade(2,"PETR4","Compra");
        assertThrows(IllegalStateException.class, () -> B3PartialImportSelection.evaluate(
                new B3PreviewResponse("f",1,1,0,List.of(buy)),
                new B3ReconciliationResponse("f",1L,1,0,0,1,List.of())));
    }
}
