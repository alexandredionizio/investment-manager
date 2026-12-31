package com.investmanager.api.transaction.service;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.transaction.*;
import com.investmanager.api.transaction.concurrency.PortfolioAssetLockManager;
import com.investmanager.api.transaction.concurrency.TransactionCreationExecutor;
import com.investmanager.api.transaction.dto.TransactionRequest;
import com.investmanager.api.transaction.dto.TransactionResponse;
import com.investmanager.api.transaction.repository.TransactionRepository;
import com.investmanager.api.valuation.*;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

import static com.investmanager.api.valuation.FixedIncomeCalculator.money;
import static java.math.MathContext.DECIMAL128;
import static java.math.RoundingMode.HALF_UP;

@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class RedemptionService {
    public record Request(@NotNull Long portfolioId, @NotNull Long assetId, @NotNull LocalDate transactionDate,
                          @NotNull Boolean total, @Positive @Digits(integer=11, fraction=2) BigDecimal amount,
                          boolean confirmResident, UUID reference) {}
    public record Preview(Long brokerId, LocalDate applicationDate, BigDecimal balance, BigDecimal gross,
                          BigDecimal cost, BigDecimal earnings, FixedIncomeCalculator.Taxes taxes,
                          BigDecimal remaining, String restriction, UUID reference) {}
    private record Holding(ValuationTerms terms, Long brokerId, Long lastId, BigDecimal units, BigDecimal unitCost) {}
    private record Plan(Holding holding, Preview preview, BigDecimal units, BigDecimal price) {}

    private final TransactionRepository ledger;
    private final IncomeRepository incomes;
    private final ValuationContractService contracts;
    private final ValuationContractRepository rows;
    private final FixedIncomeCalculator calculator;
    private final TransactionCreationExecutor executor;
    private final PortfolioAssetLockManager locks;
    private final TransactionService transactions;
    private final Clock clock;

    public RedemptionService(TransactionRepository ledger, IncomeRepository incomes, ValuationContractService contracts,
                             ValuationContractRepository rows, FixedIncomeCalculator calculator,
                             TransactionCreationExecutor executor, PortfolioAssetLockManager locks,
                             TransactionService transactions, Clock clock) {
        this.ledger = ledger;
        this.incomes = incomes;
        this.contracts = contracts;
        this.rows = rows;
        this.calculator = calculator;
        this.executor = executor;
        this.locks = locks;
        this.transactions = transactions;
        this.clock = clock;
    }

    public Preview preview(Request input, Long user) {
        return calculate(input, user).preview();
    }

    public TransactionResponse confirm(Request input, Long user) {
        if (input.reference() == null) throw invalid("Confira a prévia antes de confirmar.");
        // Resolve the contractual index outside the transaction, then check the lot again under lock.
        var plan = calculate(input, user);
        var quote = plan.preview();
        if (quote.restriction() != null) throw invalid(quote.restriction());
        if (quote.taxes() == null) throw invalid("Confirme o perfil tributário para simular o líquido.");
        if (!input.reference().equals(quote.reference())) throw stale();
        return executor.execute(() -> {
            locks.acquire(input.portfolioId(), input.assetId());
            rows.findForUpdateByPortfolioIdAndAssetId(input.portfolioId(), input.assetId()).orElseThrow(RedemptionService::stale);
            if (!holding(input, user).equals(plan.holding())) throw stale();
            return transactions.createConfirmed(new TransactionRequest(input.portfolioId(), input.assetId(),
                    quote.brokerId(), TransactionType.SELL, plan.units(), plan.price(), input.transactionDate()), user, null);
        });
    }

    private Holding holding(Request input, Long user) {
        var portfolio = input.portfolioId();
        var asset = input.assetId();
        var date = input.transactionDate();
        var terms = contracts.get(portfolio, asset, user);
        if (terms == null || terms.treasury()) throw invalid("Complete o contrato de renda fixa na carteira.");
        terms.validate();
        if (date.isAfter(LocalDate.now(clock))) throw invalid("O resgate não pode ter data futura.");
        if (date.isBefore(terms.applicationDate())) throw invalid("A data antecede a aplicação.");
        var history = ledger.findByPortfolioIdAndAssetIdOrderByTransactionDateAscIdAsc(portfolio, asset);
        if (history.isEmpty() || history.getFirst().getAsset().getType() != AssetType.FIXED_INCOME)
            throw invalid("Aplicação não encontrada nesta carteira.");
        if (history.getLast().getTransactionDate().isAfter(date))
            throw invalid("Há movimentações posteriores. Confira a data e o histórico do contrato.");
        var buys = history.stream().filter(t -> t.getType() == TransactionType.BUY).toList();
        if (buys.size() != 1 || !buys.getFirst().getTransactionDate().equals(terms.applicationDate()))
            throw invalid("Identifique uma única aplicação com a data do contrato.");
        var purchase = buys.getFirst();
        if (purchase.getBroker() == null) throw invalid("A aplicação original não informa a corretora.");
        if (!incomes.findByPortfolioIdAndAssetIdAndBaseDateGreaterThanEqualOrderByBaseDateAscIdAsc(
                portfolio, asset, terms.applicationDate()).isEmpty())
            throw invalid("Concilie os pagamentos já registrados para evitar duplicidade de rendimentos.");
        var units = history.stream().map(Transaction::signedQuantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (units.signum() <= 0) throw invalid("Contrato sem saldo para resgate.");
        return new Holding(terms, purchase.getBroker().getId(), history.getLast().getId(), units, purchase.getUnitPrice());
    }

    private Plan calculate(Request input, Long user) {
        if (input.total() != (input.amount() == null)) throw invalid("Informe o valor apenas no resgate parcial.");
        var lot = holding(input, user);
        var date = input.transactionDate();
        var terms = lot.terms();
        var restriction = RedemptionPolicy.restriction(terms, date, input.total());
        BigDecimal unit;
        try {
            unit = lot.unitCost().multiply(calculator.factor(terms, date), DECIMAL128);
        } catch (ValuationUnavailableException e) {
            throw invalid(restriction == null ? e.getMessage() : restriction);
        }
        var balance = money(unit.multiply(lot.units()));
        if (balance.signum() <= 0) throw invalid("Saldo insuficiente para resgate.");
        var gross = input.total() ? balance : money(input.amount());
        if (gross.compareTo(balance) > 0) restriction = "Saldo insuficiente para este resgate.";
        else if (!input.total() && gross.compareTo(balance) == 0) restriction = "Para retirar todo o saldo, selecione Total.";
        if (restriction != null) return new Plan(lot, new Preview(lot.brokerId(), terms.applicationDate(), balance,
                null, null, null, null, null, restriction, null), null, null);

        // Preserve the existing eight-decimal ledger. Never silently round a partial into a full sale.
        var units = input.total() ? lot.units() : gross.divide(unit, 8, HALF_UP);
        var remaining = balance.subtract(gross);
        if (money(lot.units().subtract(units).multiply(unit)).compareTo(remaining) != 0)
            units = lot.units().subtract(remaining.divide(unit, 8, HALF_UP));
        if (units.signum() <= 0 || (!input.total() && units.compareTo(lot.units()) >= 0)
                || money(lot.units().subtract(units).multiply(unit)).compareTo(remaining) != 0)
            throw invalid("A precisão do contrato não permite esse valor. Ajuste o resgate em centavos.");
        var price = gross.divide(units, 8, HALF_UP);
        if (price.precision() > 19 || money(units.multiply(price)).compareTo(gross) != 0)
            throw invalid("O valor não pode ser registrado com a precisão do contrato.");
        var cost = units.multiply(lot.unitCost());
        var taxes = Boolean.TRUE.equals(terms.brazilResidentIndividual()) || input.confirmResident()
                ? calculator.residentTaxes(terms, gross, cost, date) : null;
        // Optimistic revision only. No client-provided financial calculation is trusted.
        var reference = UUID.nameUUIDFromBytes((input.portfolioId() + ":" + input.assetId() + ":" + date + ":"
                + lot + ":" + gross + ":" + balance + ":" + taxes).getBytes(StandardCharsets.UTF_8));
        var preview = new Preview(lot.brokerId(), terms.applicationDate(), balance, gross, money(cost),
                money(gross.subtract(cost)), taxes, remaining, null, reference);
        return new Plan(lot, preview, units, price);
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "O contrato ou saldo mudou. Atualize a prévia.");
    }
}
