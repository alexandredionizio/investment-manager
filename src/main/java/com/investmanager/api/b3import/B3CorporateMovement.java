package com.investmanager.api.b3import;

import org.springframework.web.multipart.MultipartFile;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.investmanager.api.b3import.B3IncomePreviewService.*;

record B3CorporateMovement(int line, LocalDate date, String description, String direction, String product,
                           String institution, BigDecimal quantity, BigDecimal value, Kind detected) {
    enum Kind { SPLIT, GROUP, BONUS, RIGHT, ASSIGNMENT, UNEXERCISED, EXERCISE,
                AMORTIZATION, MERGER, SPINOFF, TICKER, UPDATE, UNKNOWN }

    record Reading(List<B3CorporateMovement> rows, int ignored) {}

    static Reading read(MultipartFile file) {
        return readMovements(file, sheet -> {
            int ignored = 0;
            var entries = new ArrayList<B3CorporateMovement>();
            for (int index = 1; index <= sheet.getLastRowNum(); index++) {
                var row = sheet.getRow(index);
                if (row == null || empty(row)) continue;
                var label = B3IncomePreviewService.value(row.getCell(2)).trim();
                var product = B3IncomePreviewService.value(row.getCell(3)).trim();
                var kind = detect(label, product);
                if (kind == null) {
                    ignored++;
                    continue;
                }
                var errors = new ArrayList<String>();
                entries.add(new B3CorporateMovement(index + 1, B3IncomePreviewService.date(row.getCell(1), errors),
                        label, normalize(B3IncomePreviewService.value(row.getCell(0))), product, B3IncomePreviewService.value(row.getCell(4)).trim(),
                        amount(row.getCell(5), "Quantidade", errors), amount(row.getCell(7), "Valor", errors), kind));
            }
            return new Reading(List.copyOf(entries), ignored);
        });
    }

    static Kind detect(String label, String product) {
        String text = normalize(label).replaceAll("[^a-z0-9]+", " ").trim();
        String instrument = normalize(product);
        if (instrument.matches("^(cdb|rdb|lci|lca|lc|lf|cri|cra|debenture[s]?|tesouro|ltn|lft|ntn|renda fixa)\\b.*")
                || instrument.matches("^(cdb|rdb|lci|lca)[0-9].*")) return null;
        if (B3IncomeClassification.movement(label) != null
                || text.matches("^(aplicacao|resgate|vencimento|juros|compra|venda|transferencia|liquidacao|negociacao|aluguel|emprestimo|rendimento|dividendo|pagamento de juros|credito de operacao|debito de operacao)\\b.*"))
            return null;

        // A right, an assignment and a lapse are not evidence of paid exercise.
        if (text.matches(".*\\bdireitos?\\b.*") || text.contains("subscri")) {
            if (text.contains("nao exerc") || text.contains("sem exerc") || text.contains("nao subscri"))
                return Kind.UNEXERCISED;
            if (text.contains("cessao de direito") || text.contains("cessao de subscri")) return Kind.ASSIGNMENT;
            if (text.matches("exercicio de (direitos? de )?subscricao|subscricao exercicio")) return Kind.EXERCISE;
            if (text.contains("subscri")) return Kind.RIGHT;
        }
        if (text.matches(".*\\bcisao\\b.*")) return Kind.SPINOFF;
        if (text.matches(".*\\b(incorporacao|fusao)\\b.*")) return Kind.MERGER;
        if (text.contains("ticker") || text.contains("alteracao de codigo") || text.contains("troca de codigo")) return Kind.TICKER;
        if (text.matches("(desdobro|desdobramento)( de (acoes|cotas|ativos))?")) return Kind.SPLIT;
        if (text.matches("a?grupamento( de (acoes|cotas|ativos))?")) return Kind.GROUP;
        if (text.matches("bonificacao( em (ativos|acoes|cotas))?")) return Kind.BONUS;
        if (text.matches("amortizacao( de cotas)?")) return Kind.AMORTIZATION;
        if (text.matches("atualizacao( de (saldo|ativos|quantidade|acoes|cotas))?")
                && (B3IncomeClassification.ticker(product) != null
                || instrument.matches(".*\\b(acoes|acao|fii|etf|cotas|units?)\\b.*"))) return Kind.UPDATE;

        // Only unidentified movements with a corporate signal belong in this review.
        if (text.matches(".*\\b(societari[oa]s?|corporativ[oa]s?|bonificacao|desdobro|desdobramento|a?grupamento|fracao|fracoes|conversao de (acoes|cotas|ativos))\\b.*"))
            return Kind.UNKNOWN;
        return null;
    }
}
