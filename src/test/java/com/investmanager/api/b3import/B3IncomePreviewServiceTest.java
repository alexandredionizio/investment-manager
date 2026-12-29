package com.investmanager.api.b3import;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class B3IncomePreviewServiceTest {
    private final B3IncomePreviewService service = new B3IncomePreviewService();

    private MockMultipartFile excel(String movement, String direction, String date, String amount) throws Exception {
        return excel(movement, direction, date, amount, 100, "R$ 0,50");
    }

    private MockMultipartFile excel(String movement, String direction, String date, String amount,
                                    int quantity, Object unitPrice) throws Exception {
        try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Movimentação");
            var header = sheet.createRow(0);
            String[] columns = {"Entrada/Saída", "Data", "Movimentação", "Produto", "Instituição",
                    "Quantidade", "Preço unitário", "Valor da Operação"};
            for (int i = 0; i < columns.length; i++) header.createCell(i).setCellValue(columns[i]);
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue(direction);
            row.createCell(1).setCellValue(date);
            row.createCell(2).setCellValue(movement);
            row.createCell(3).setCellValue("PETR4");
            row.createCell(4).setCellValue("CORRETORA");
            row.createCell(5).setCellValue(quantity);
            if (unitPrice instanceof Number number) row.createCell(6).setCellValue(number.doubleValue());
            else if (unitPrice != null) row.createCell(6).setCellValue(unitPrice.toString());
            row.createCell(7).setCellValue(amount);
            book.write(output);
            return new MockMultipartFile("file", "movimentacao.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", output.toByteArray());
        }
    }

    @Test
    void acceptsRoundedZeroUnitPriceAndPreservesActualCredit() throws Exception {
        for (Object unit : java.util.List.of(0, "R$ 0,00")) {
            var row = service.preview(excel("Dividendo", "Credito", "15/12/2020", "R$ 0,26", 600, unit))
                    .rows().get(0);
            assertTrue(row.errors().isEmpty());
            assertEquals(0, row.unitPrice().signum());
            assertEquals(new BigDecimal("0.26"), row.creditedAmount());
            assertEquals(0, new BigDecimal("600").compareTo(row.quantity()));
            assertTrue(row.warnings().stream().anyMatch(s -> s.contains("informado como zero")));
        }
    }

    @Test
    void zeroUnitExceptionDoesNotAcceptInvalidAmountsOrMissingUnit() throws Exception {
        for (Object unit : new Object[] { -1, null, "inválido" }) {
            var row = service.preview(excel("Dividendo", "Credito", "15/12/2020", "R$ 0,26", 600, unit))
                    .rows().get(0);
            assertTrue(row.errors().stream().anyMatch(s -> s.startsWith("Preço unitário")));
        }
        var zeroQuantity = service.preview(excel("Dividendo", "Credito", "15/12/2020", "R$ 0,26", 0, 0)).rows().get(0);
        assertTrue(zeroQuantity.errors().stream().anyMatch(s -> s.startsWith("Quantidade")));
        var zeroCredit = service.preview(excel("Dividendo", "Credito", "15/12/2020", "R$ 0,00", 600, 0)).rows().get(0);
        assertTrue(zeroCredit.errors().stream().anyMatch(s -> s.startsWith("Valor da Operação")));
    }

    @Test
    void previewsDividendWithoutInventingBaseDateOrSaving() throws Exception {
        var result = service.preview(excel("Dividendo", "Credito", "10/11/2026", "R$ 50,00"));
        assertEquals(1, result.totalRows());
        assertEquals(1, result.incomeRows());
        assertEquals(0, result.skippedRows());
        var row = result.rows().get(0);
        assertEquals("DIVIDEND", row.type());
        assertEquals(new BigDecimal("50.00"), row.creditedAmount());
        assertEquals(2026, row.paymentDate().getYear());
        assertTrue(row.warnings().stream().anyMatch(s -> s.contains("Valor creditado")));
        assertTrue(row.errors().isEmpty());
    }

    @Test
    void identifiesJcpAndDoesNotTreatGrossAsCredited() throws Exception {
        var result = service.preview(excel("Juros sobre Capital Próprio", "Credito", "10/11/2026", "R$ 42,50"));
        assertEquals("JCP", result.rows().get(0).type());
        assertEquals(new BigDecimal("42.50"), result.rows().get(0).creditedAmount());
        assertTrue(result.rows().get(0).warnings().stream().anyMatch(s -> s.contains("difere")));
    }

    @Test
    void ignoresUnrelatedMovementAndFlagsInvalidDate() throws Exception {
        var skipped = service.preview(excel("Transferência", "Credito", "10/11/2026", "R$ 50,00"));
        assertEquals(1, skipped.skippedRows());
        assertEquals(0, skipped.incomeRows());
        assertTrue(skipped.rows().isEmpty());
        assertEquals(1, skipped.skippedDetails().size());
        assertEquals(2, skipped.skippedDetails().get(0).lineNumber());
        assertEquals("Transferência", skipped.skippedDetails().get(0).movement());
        assertTrue(skipped.skippedDetails().get(0).reason().contains("nenhum lançamento automático"));
        var invalid = service.preview(excel("Rendimento", "Debito", "31/02/2026", "R$ 50,00"));
        assertEquals("REVIEW", invalid.rows().get(0).type(), "Rendimento sem classe confirmada exige revisão");
        assertEquals(2, invalid.rows().get(0).errors().size());
    }

    @Test
    void rejectsUnexpectedSheetInsteadOfGuessingColumns() throws Exception {
        var invalid = new MockMultipartFile("file", "dados.txt", "text/plain", "a".getBytes());
        assertThrows(IllegalArgumentException.class, () -> service.preview(invalid));
    }
    @Test
    void tracksUnrecognizedCorporateEventsWithoutTreatingThemAsIncome() throws Exception {
        var result = service.preview(excel("Direito de Subscrição", "Credito", "10/11/2026", "R$ 50,00"));
        assertEquals(1, result.totalRows());
        assertEquals(0, result.incomeRows());
        assertEquals(1, result.skippedRows());
        assertEquals(2, result.skippedDetails().get(0).lineNumber());
        assertEquals("Direito de Subscrição", result.skippedDetails().get(0).movement());
        assertTrue(result.rows().isEmpty());
    }

    @Test
    void keepsLegacyPreviewResponseConstructorCompatible() {
        var response = new B3IncomePreviewResponse("arquivo.xlsx", 0, 0, 0, java.util.List.of());
        assertTrue(response.skippedDetails().isEmpty());
    }
}
