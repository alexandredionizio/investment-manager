package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.income.Income;
import com.investmanager.api.transaction.Transaction;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Início do histórico observado: menor data de movimentação persistida na carteira.
 * Não representa saldo inicial de caixa ou aporte externo.
 * Eventos B3 rejeitados/ignorados não podem ser inferidos a partir deste serviço.
 */
public final class PortfolioActivityStartDate {
    private PortfolioActivityStartDate() { }

    public static LocalDate earliest(List<Transaction> transactions, List<Income> incomes) {
        Stream<LocalDate> tradeDates = transactions == null ? Stream.empty()
                : transactions.stream().filter(Objects::nonNull).map(Transaction::getTransactionDate);
        Stream<LocalDate> incomeDates = incomes == null ? Stream.empty()
                : incomes.stream().filter(Objects::nonNull).map(Income::getPaymentDate);
        return Stream.concat(tradeDates, incomeDates).filter(Objects::nonNull)
                .min(LocalDate::compareTo).orElse(null);
    }
}
