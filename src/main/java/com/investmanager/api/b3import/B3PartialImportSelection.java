package com.investmanager.api.b3import;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Pure policy: an uncertain operation excludes every operation of the same instrument.
 * This prevents selling quantities whose purchases were skipped from the import. */
public final class B3PartialImportSelection {
    private B3PartialImportSelection() {}

    public record Excluded(int excelRow, String ticker, String reason) {}
    public record Result(List<B3PreviewRow> accepted, List<Excluded> excluded) {}

    public static Result evaluate(B3PreviewResponse preview, B3ReconciliationResponse reconciliation) {
        if (preview.totalRows() != reconciliation.totalRows() ||
                preview.rows().size() != reconciliation.rows().size())
            throw new IllegalStateException("Prévia e conciliação divergem; nenhuma operação será gravada.");
        return evaluateRows(preview, reconciliation.rows());
    }

    static Result evaluateRows(B3PreviewResponse preview, List<B3ReconciliationResponse.Row> rows) {
        Map<Integer, B3ReconciliationResponse.Row> byLine = rows.stream().collect(
                Collectors.toMap(B3ReconciliationResponse.Row::excelRow, Function.identity(), (a,b) -> {
                    throw new IllegalStateException("Linha duplicada na conciliação.");
                }));
        Map<String, List<B3PreviewRow>> byTicker = new LinkedHashMap<>();
        for (B3PreviewRow row : preview.rows()) {
            if (!byLine.containsKey(row.excelRow()))
                throw new IllegalStateException("Linha ausente na conciliação: " + row.excelRow());
            var matched = byLine.get(row.excelRow());
            String symbol = matched.assetId() != null ? "ASSET:" + matched.assetId()
                    : "UNMATCHED:" + B3TradingTicker.catalogTicker(row.ticker());
            byTicker.computeIfAbsent(symbol, ignored -> new ArrayList<>()).add(row);
        }
        List<B3PreviewRow> accepted = new ArrayList<>();
        List<Excluded> excluded = new ArrayList<>();
        for (List<B3PreviewRow> group : byTicker.values()) {
            boolean allReady = group.stream().allMatch(row ->
                    validTrade(row) &&
                    "READY".equals(byLine.get(row.excelRow()).status()) &&
                    byLine.get(row.excelRow()).assetId() != null &&
                    byLine.get(row.excelRow()).brokerId() != null);
            if (allReady) {
                accepted.addAll(group);
            } else {
                for (B3PreviewRow row : group) {
                    var checked = byLine.get(row.excelRow());
                    List<String> reasons = new ArrayList<>();
                    reasons.addAll(row.errors()); reasons.addAll(row.warnings());
                    reasons.addAll(checked.messages());
                    if (!B3ImportCommitService.supportedExpiry(row))
                        reasons.add("Prazo/Vencimento incompatível com a negociação: somente vazio, '-' ou a mesma data do negócio no mercado à vista.");
                    if (reasons.isEmpty()) reasons.add("Não importado: há dados ou operações pendentes deste mesmo ativo; conferir histórico, mercado e saldo.");
                    else if ("READY".equals(checked.status()))
                        reasons.add("Outra negociação do mesmo ativo está pendente; grupo preservado para correção.");
                    excluded.add(new Excluded(row.excelRow(), row.ticker(),
                            String.join("; ", reasons.stream().distinct().toList())));
                }
            }
        }
        return new Result(List.copyOf(accepted), List.copyOf(excluded));
    }

    static boolean validTrade(B3PreviewRow row) {
        return row != null && row.valid() && row.warnings().isEmpty() &&
                B3ImportCommitService.supportedMarket(row) && B3ImportCommitService.supportedExpiry(row) &&
                row.tradeDate() != null && !row.tradeDate().isAfter(java.time.LocalDate.now()) &&
                row.quantity() != null && row.unitPrice() != null && row.totalValue() != null &&
                row.quantity().stripTrailingZeros().scale() <= 8 &&
                row.unitPrice().stripTrailingZeros().scale() <= 8 &&
                row.quantity().multiply(row.unitPrice()).compareTo(row.totalValue()) == 0;
    }

    public static boolean containsAllReady(B3ReconciliationResponse checked, List<B3PreviewRow> selected) {
        Map<Integer, B3ReconciliationResponse.Row> byLine = checked.rows().stream().collect(
                Collectors.toMap(B3ReconciliationResponse.Row::excelRow, Function.identity(), (a,b) -> a));
        return selected.stream().allMatch(row -> {
            var match = byLine.get(row.excelRow());
            return match != null && "READY".equals(match.status()) && match.assetId() != null && match.brokerId() != null;
        });
    }
}
