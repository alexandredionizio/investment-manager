package com.investmanager.api.b3import;

import com.investmanager.api.position.service.PositionService.Balance;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import static java.math.BigDecimal.ZERO;
import static com.investmanager.api.b3import.B3CorporateMovement.Kind;

/** Signed units and cost. Only paid exercise and repayment of capital affect cash. */
record CorporateEffect(BigDecimal units, BigDecimal cost, BigDecimal flow) {
    record Review(int line, Kind kind, LocalDate date, String origin, String destination, BigDecimal quantity,
                  BigDecimal numerator, BigDecimal denominator, BigDecimal amount, String document) {}

    record State(BigDecimal quantity, BigDecimal cost, BigDecimal average) {
        static State of(Balance b) {
            return new State(b.quantity(), b.cost(), b.quantity().signum() == 0 ? ZERO :
                    b.cost().divide(b.quantity(), 12, RoundingMode.HALF_UP));
        }
    }

    State after(Balance b) {
        return State.of(new Balance(b.quantity().add(units), b.cost().add(cost)));
    }

    static boolean positiveInteger(BigDecimal n) {
        return n != null && n.signum() > 0 && n.stripTrailingZeros().scale() <= 0 && n.compareTo(new BigDecimal("1E11")) < 0;
    }

    static CorporateEffect calculate(Review r, Balance before, String assetClass) {
        var qty = r.quantity();
        var amount = r.amount();
        if (!positiveInteger(before.quantity())) throw new IllegalArgumentException("Posição anterior ausente ou fracionária. Confira o histórico.");
        if (r.kind() == Kind.TICKER) return new CorporateEffect(ZERO, ZERO, ZERO);
        if (r.kind() == Kind.SPLIT || r.kind() == Kind.GROUP) {
            if (!positiveInteger(r.numerator()) || !positiveInteger(r.denominator()))
                throw new IllegalArgumentException("Informe o fator em unidades novas por unidades antigas.");
            var parts = before.quantity().multiply(r.numerator()).divideAndRemainder(r.denominator());
            if (parts[1].signum() != 0)
                throw new IllegalArgumentException("Fração separada de " + parts[1].stripTrailingZeros().toPlainString() + "/" +
                        r.denominator().stripTrailingZeros().toPlainString() + " de unidade. Confira a liquidação e o custo da fração.");
            var delta = parts[0].subtract(before.quantity());
            if (delta.signum() != (r.kind() == Kind.SPLIT ? 1 : -1) || !positiveInteger(parts[0]))
                throw new IllegalArgumentException("Fator incompatível com o tipo ou saldo final.");
            if (qty == null || delta.abs().compareTo(qty) != 0)
                throw new IllegalArgumentException("O fator exige uma movimentação de " + delta.abs().stripTrailingZeros().toPlainString() + " unidades.");
            return new CorporateEffect(delta, ZERO, ZERO);
        }
        if (amount == null || amount.scale() > 8 || amount.abs().compareTo(new BigDecimal("1E19")) >= 0 ||
                amount.signum() < 0 || amount.signum() == 0 && r.kind() != Kind.BONUS)
            throw new IllegalArgumentException("Informe o valor total documentado em reais, com até oito casas decimais.");
        if (r.kind() == Kind.AMORTIZATION) {
            if (!"FII".equals(assetClass) || amount.compareTo(before.cost()) > 0)
                throw new IllegalArgumentException("Somente devolução de capital de FII até o custo remanescente.");
            if (qty != null && qty.compareTo(before.quantity()) != 0)
                throw new IllegalArgumentException("Confira a quantidade de cotas da amortização.");
            return new CorporateEffect(ZERO, amount.negate(), amount.negate());
        }
        if (!positiveInteger(qty) || !positiveInteger(before.quantity().add(qty)))
            throw new IllegalArgumentException("Confira a quantidade inteira creditada e eventuais frações.");
        return switch (r.kind()) {
            case BONUS -> new CorporateEffect(qty, amount, ZERO);
            case EXERCISE -> new CorporateEffect(qty, amount, amount);
            default -> throw new IllegalArgumentException("Evento sem regra de cálculo confirmada.");
        };
    }
}
