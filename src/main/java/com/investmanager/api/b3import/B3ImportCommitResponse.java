package com.investmanager.api.b3import;

import java.util.List;

/** Resposta persistida e auditável de importação B3. */
public record B3ImportCommitResponse(
        Long batchId, Long portfolioId, String status, int importedRows, List<ImportedRow> rows, int rejectedRows) {
    public B3ImportCommitResponse(Long batchId, Long portfolioId, String status, int importedRows,
                                  List<ImportedRow> rows) {
        this(batchId, portfolioId, status, importedRows, rows, 0);
    }
    public record ImportedRow(int excelRow, Long transactionId) {}
}
