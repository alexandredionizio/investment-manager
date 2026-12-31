package com.investmanager.api.transaction.service;

import com.investmanager.api.valuation.ValuationTerms;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

import static com.investmanager.api.valuation.ValuationTerms.Instrument.*;
import static com.investmanager.api.valuation.ValuationTerms.RateType.IPCA_PLUS;

final class RedemptionPolicy {
    private static final Pattern WAIT = Pattern.compile(
            "(?:diaria (?:apos |com )?)?(?:carencia (?:de )?|apos )?(\\d{1,4}) (dias?(?: corridos)?|mes|meses)");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private RedemptionPolicy() {}

    static String restriction(ValuationTerms terms, LocalDate date, boolean total) {
        var start = terms.applicationDate();
        var maturity = terms.maturityDate();
        if (date.isBefore(start)) return "A aplicação ainda não começou.";
        if (date.isAfter(maturity)) return "Informe a data do vencimento, " + DATE.format(maturity) + ".";
        if (terms.instrument() != CDB) {
            LocalDate floor = minimum(terms);
            if (date.isBefore(floor)) return "Prazo mínimo de " + terms.instrument() + " até " + DATE.format(floor) + ".";
            if (terms.rateType() == IPCA_PLUS && date.isBefore(maturity))
                return "A letra indexada ao IPCA exige conciliação do valor antecipado. Resgate automático apenas no vencimento.";
        }
        if (date.equals(maturity)) return total ? null : "No vencimento, selecione o resgate total.";
        String condition = Normalizer.normalize(terms.liquidity() == null ? "" : terms.liquidity(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")
                .replaceFirst("^liquidez ", "");
        if (condition.matches("diaria( d\\+0)?|imediata|d\\+0|diaria sem carencia")) return null;
        if (condition.matches("(?:(?:somente |apenas )?no )?vencimento|sem liquidez( antecipada)?"))
            return "Resgate permitido apenas no vencimento, " + DATE.format(maturity) + ".";
        var wait = WAIT.matcher(condition);
        if (wait.matches()) {
            int n = Integer.parseInt(wait.group(1));
            LocalDate release = wait.group(2).startsWith("mes") ? start.plusMonths(n) : start.plusDays(n);
            return date.isBefore(release) ? "Carência até " + DATE.format(release) + "." : null;
        }
        return "Liquidez não reconhecida. Confira a carência e revise o contrato antes de antecipar o resgate.";
    }

    // CMN 4.410, 5.006, 5.119, 5.168 and 5.215. The application date identifies the issuance lot.
    private static LocalDate minimum(ValuationTerms terms) {
        var start = terms.applicationDate();
        if (terms.rateType() == IPCA_PLUS) return start.plusMonths(terms.instrument() == LCI ? 36 : 12);
        if (start.isBefore(LocalDate.of(2024, 2, 2))) return start.plusDays(90);
        if (terms.instrument() == LCI && start.isBefore(LocalDate.of(2024, 8, 26))) return start.plusMonths(12);
        return start.plusMonths(start.isBefore(LocalDate.of(2025, 5, 26)) ? 9 : 6);
    }
}
