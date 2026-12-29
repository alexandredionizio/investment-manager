package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.HistoricalQuoteService;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.transaction.TransactionType;
import com.investmanager.api.valuation.*;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import com.investmanager.api.income.Income;
import java.util.function.Function;
import java.util.function.Predicate;

/** Asset-class-aware historic prices; never interprets contractual accrual as a market quote. */
@Service
public class HistoricalAssetQuoteService {
    private static final Logger log = LoggerFactory.getLogger(HistoricalAssetQuoteService.class);
    private final HistoricalQuoteService stocks;
    private final ValuationContractService contracts;
    private final FixedIncomeCalculator fixed;
    private final TreasuryHistoricalCsvProvider treasury;
    private final IncomeRepository incomes;
    private final CryptoHistoricalQuoteProvider cryptos;
    private final HistoricalPositionCalculator historicalPositions = new HistoricalPositionCalculator();

    public HistoricalAssetQuoteService(HistoricalQuoteService stocks, ValuationContractService contracts,
            FixedIncomeCalculator fixed, TreasuryHistoricalCsvProvider treasury, IncomeRepository incomes) {
        this(stocks, contracts, fixed, treasury, incomes, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HistoricalAssetQuoteService(HistoricalQuoteService stocks, ValuationContractService contracts,
            FixedIncomeCalculator fixed, TreasuryHistoricalCsvProvider treasury, IncomeRepository incomes,
            CryptoHistoricalQuoteProvider cryptos) {
        this.stocks=stocks; this.contracts=contracts; this.fixed=fixed; this.treasury=treasury; this.incomes=incomes;
        this.cryptos=cryptos;
    }

    public List<HistoricalQuote> quotes(Long portfolioId, Asset asset, List<Transaction> transactions,
            LocalDate from, LocalDate to, PortfolioHistoryGranularity granularity) {
        try {
            return quotesInternal(asset, transactions, from, to, granularity,
                    id -> contracts.find(portfolioId, id),
                    date -> !incomes.findByPortfolioIdAndAssetIdAndBaseDateGreaterThanEqualOrderByBaseDateAscIdAsc(
                            portfolioId, asset.getId(), date).isEmpty());
        } catch (RuntimeException failure) {
            // Operational context stays server-side. No user IDs, tokens or provider payloads.
            log.warn("historicalQuoteFailure asset={} type={} from={} to={} exception={}",
                    asset.getTicker(), asset.getType(), from, to,
                    failure.getClass().getSimpleName());
            throw failure;
        }
    }

    public void prepare(java.util.Collection<Asset> assets, LocalDate from, LocalDate to) {
        stocks.prepareHistoricalQuotes(assets.stream()
                .filter(asset -> asset.getType() == AssetType.STOCK || asset.getType() == AssetType.FII
                        || asset.getType() == AssetType.ETF)
                .map(Asset::getTicker).toList(), from, to);
    }

    @FunctionalInterface
    public interface Batch {
        List<HistoricalQuote> load(Asset asset, List<Transaction> trades, LocalDate from, LocalDate to);
    }

    public Batch batch(Long portfolioId, List<Asset> assets, List<Income> payments) {
        var ids = assets.stream().filter(a -> a.getType() == AssetType.FIXED_INCOME || a.getType() == AssetType.TREASURE)
                .map(Asset::getId).toList();
        var terms = contracts.historicalTerms(portfolioId, ids);
        var latestBase = payments.stream().filter(i -> i.getBaseDate() != null)
                .collect(java.util.stream.Collectors.toMap(i -> i.getAsset().getId(), Income::getBaseDate,
                        java.util.function.BinaryOperator.maxBy(LocalDate::compareTo)));
        return (asset, trades, from, to) -> quotesInternal(asset, trades, from, to, PortfolioHistoryGranularity.DAILY,
                terms, date -> !latestBase.getOrDefault(asset.getId(), LocalDate.MIN).isBefore(date));
    }

    private List<HistoricalQuote> quotesInternal(Asset asset, List<Transaction> transactions,
            LocalDate from, LocalDate to, PortfolioHistoryGranularity granularity,
            Function<Long, ValuationTerms> termsFor, Predicate<LocalDate> hasPaymentSince) {
        if (asset.getType() == AssetType.CRYPTO) {
            SupportedCryptocurrency currency = SupportedCryptocurrency.identify(asset.getTicker())
                    .orElseThrow(() -> new ValuationUnavailableException("Criptomoeda sem histórico suportado: " + asset.getTicker()));
            if (cryptos == null) throw new ValuationUnavailableException("Provedor histórico de criptomoedas indisponível");
            return cryptos.quotes(currency, from, to);
        }
        if (asset.getType() != AssetType.FIXED_INCOME && asset.getType() != AssetType.TREASURE) {
            LocalDate requiredEnd = historicalPositions.lastRequiredQuoteDate(transactions, to);
            // A fully sold instrument needs no market refresh after its final sale.
            // Future purchases must not extend a historical request.
            if (requiredEnd.isBefore(from)) return List.of();
            try {
                return stocks.getHistoricalQuotes(asset.getTicker(), from, requiredEnd, granularity);
            } catch (com.investmanager.api.quote.exception.QuoteNotFoundException missing) {
                // A new holding can begin in the uncovered tail. Let the calendar locate
                // its first required close. Provider failures are never treated as an empty series.
                if (!transactions.isEmpty() && !transactions.getFirst().getTransactionDate().isBefore(from))
                    return List.of();
                throw missing;
            }
        }
        ValuationTerms terms = termsFor.apply(asset.getId());
        if (terms == null || terms.treasury() != (asset.getType() == AssetType.TREASURE))
            throw new ValuationUnavailableException("Informe os dados contratuais do título para avaliar o histórico");
        LocalDate firstPurchase = transactions.stream().filter(t -> t.getType() == TransactionType.BUY)
                .map(Transaction::getTransactionDate).min(LocalDate::compareTo)
                .orElseThrow(() -> new ValuationUnavailableException("Título sem aplicação registrada"));
        LocalDate effectiveFrom = from.isBefore(firstPurchase) ? firstPurchase : from;
        if (effectiveFrom.isAfter(to)) return List.of();
        if (!to.isBefore(terms.maturityDate()))
            throw new ValuationUnavailableException("Histórico após vencimento exige conciliação do pagamento do título");
        if (terms.treasury()) {
            if (terms.instrument() == ValuationTerms.Instrument.TESOURO_IPCA_JUROS ||
                    terms.instrument() == ValuationTerms.Instrument.TESOURO_PREFIXADO_JUROS)
                throw new ValuationUnavailableException("Título com cupons semestrais exige conciliação dos pagamentos");
            if (terms.instrument() == ValuationTerms.Instrument.TESOURO_RENDA &&
                    !to.isBefore(terms.conversionDate()))
                throw new ValuationUnavailableException("RendA+ após a conversão exige conciliação das amortizações");
            List<HistoricalQuote> values = treasury.quotes(terms.instrument(), terms.maturityDate(), effectiveFrom, to);
            if (values.isEmpty()) throw new ValuationUnavailableException("PU histórico oficial indisponível para o título e vencimento");
            return values;
        }
        if (terms.applicationDate() == null || firstPurchase.isBefore(terms.applicationDate()) ||
                transactions.stream().filter(t -> t.getType() == TransactionType.BUY)
                        .anyMatch(t -> !t.getTransactionDate().equals(terms.applicationDate())))
            throw new ValuationUnavailableException("Aplicações em datas diferentes exigem contratos separados");
        if (hasPaymentSince.test(terms.applicationDate()))
            throw new ValuationUnavailableException("Pagamentos do contrato precisam ser conciliados antes da rentabilidade histórica");
        List<Transaction> buys = transactions.stream().filter(t -> t.getType() == TransactionType.BUY).toList();
        BigDecimal initialQuantity = buys.stream().map(Transaction::getQuantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal principal = buys.stream().map(t -> t.getQuantity().multiply(t.getUnitPrice()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (initialQuantity.signum() <= 0 || principal.signum() <= 0)
            throw new ValuationUnavailableException("Principal contratual inválido");
        BigDecimal unit = principal.divide(initialQuantity, 12, RoundingMode.HALF_UP);
        LocalDate start = effectiveFrom.isBefore(terms.applicationDate()) ? terms.applicationDate() : effectiveFrom;
        if (start.isAfter(to)) return List.of();
        // DAILY for CDI/IPCA: factors are batch-calculated with one index fetch per window.
        List<LocalDate> days = start.datesUntil(to.plusDays(1)).toList();
        var factors = fixed.factorSeries(terms, days);
        return days.stream().filter(factors::containsKey)
                .map(day -> new HistoricalQuote(day, unit.multiply(factors.get(day), java.math.MathContext.DECIMAL128)))
                .toList();
    }
}
