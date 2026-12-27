package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.service.IncomePaymentPolicy;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryDateRange;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.service.HistoricalPositionCalculator;
import com.investmanager.api.portfoliohistory.service.HistoricalQuoteResolver;
import com.investmanager.api.portfoliohistory.service.HistoricalAssetQuoteService;
import com.investmanager.api.portfoliohistory.service.HistoricalAvailability;
import com.investmanager.api.portfoliohistory.service.PortfolioHistoryDateGenerator;
import com.investmanager.api.portfoliohistory.service.PortfolioActivityStartDate;
import com.investmanager.api.portfoliohistory.service.PortfolioHistoryDateRangeResolver;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.HistoricalQuoteService;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.transaction.repository.TransactionRepository;
import org.springframework.stereotype.Service;
import com.investmanager.api.shared.integration.InFlight;
import com.investmanager.api.shared.integration.IntegrationBudgetFilter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class PortfolioReturnService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PortfolioReturnService.class);

    private static final int QUOTE_LOOKBACK_DAYS = 7;
    private record Opening(String trace, Long portfolio, Long user, PortfolioHistoryPeriod period,
                           LocalDate from, LocalDate to, LocalDate end) {}
    private final InFlight<Opening, PortfolioReturnResponse> openings = new InFlight<>();

    private final PortfolioRepository portfolioRepository;
    private final TransactionRepository transactionRepository;
    private final IncomeRepository incomeRepository;
    private final IncomePaymentPolicy incomePaymentPolicy;
    private final HistoricalQuoteService historicalQuoteService;
    private final HistoricalAssetQuoteService historicalAssetQuoteService;
    private final PortfolioHistoryDateGenerator dateGenerator;
    private final PortfolioHistoryDateRangeResolver dateRangeResolver;
    private final HistoricalPositionCalculator positionCalculator;
    private final HistoricalQuoteResolver quoteResolver;
    private final PortfolioHistoricalValueCalculator historicalValueCalculator;

    private final PortfolioDailyMovementsCalculator movementsCalculator;
    private final PortfolioDailyReturnCalculator dailyReturnCalculator;

    public PortfolioReturnService(
            PortfolioRepository portfolioRepository,
            TransactionRepository transactionRepository,
            IncomeRepository incomeRepository,
            HistoricalQuoteService historicalQuoteService,
            PortfolioHistoryDateGenerator dateGenerator,
            PortfolioHistoryDateRangeResolver dateRangeResolver,
            HistoricalPositionCalculator positionCalculator,
            HistoricalQuoteResolver quoteResolver,
            PortfolioHistoricalValueCalculator historicalValueCalculator,
            IncomePaymentPolicy incomePaymentPolicy) {
        this(portfolioRepository, transactionRepository, incomeRepository, historicalQuoteService,
                dateGenerator, dateRangeResolver, positionCalculator, quoteResolver,
                historicalValueCalculator, incomePaymentPolicy, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PortfolioReturnService(
            PortfolioRepository portfolioRepository,
            TransactionRepository transactionRepository,
            IncomeRepository incomeRepository,
            HistoricalQuoteService historicalQuoteService,
            PortfolioHistoryDateGenerator dateGenerator,
            PortfolioHistoryDateRangeResolver dateRangeResolver,
            HistoricalPositionCalculator positionCalculator,
            HistoricalQuoteResolver quoteResolver,
            PortfolioHistoricalValueCalculator historicalValueCalculator,
            IncomePaymentPolicy incomePaymentPolicy,
            HistoricalAssetQuoteService historicalAssetQuoteService) {

        this.portfolioRepository = portfolioRepository;
        this.transactionRepository = transactionRepository;
        this.incomeRepository = incomeRepository;
        this.incomePaymentPolicy = incomePaymentPolicy;
        this.historicalQuoteService = historicalQuoteService;
        this.historicalAssetQuoteService = historicalAssetQuoteService;
        this.dateGenerator = dateGenerator;
        this.dateRangeResolver = dateRangeResolver;
        this.positionCalculator = positionCalculator;
        this.quoteResolver = quoteResolver;
        this.historicalValueCalculator = historicalValueCalculator;

        this.movementsCalculator =
                new PortfolioDailyMovementsCalculator();

        this.dailyReturnCalculator =
                new PortfolioDailyReturnCalculator();

    }

    public PortfolioReturnResponse getReturns(
            Long portfolioId,
            Long userId,
            PortfolioHistoryPeriod period,
            LocalDate customStartDate,
            LocalDate customEndDate,
            LocalDate endDate) {

        // The comparison and card share only an overlapping calculation in the same opening.
        String trace = IntegrationBudgetFilter.trace();
        if (trace == null) return getReturnsForClass(portfolioId, userId, period, customStartDate, customEndDate, endDate, null);
        validatePortfolioOwnership(portfolioId, userId);
        var key = new Opening(trace, portfolioId, userId, period, customStartDate, customEndDate, endDate);
        return openings.load(key, Long.MAX_VALUE, () -> calculateReturns(portfolioId, userId, period,
                customStartDate, customEndDate, endDate, null, null));
    }

    public PortfolioReturnResponse getReturnsForClass(
            Long portfolioId,
            Long userId,
            PortfolioHistoryPeriod period,
            LocalDate customStartDate,
            LocalDate customEndDate,
            LocalDate endDate,
            AssetType assetClass) {

        return getReturnsScoped(portfolioId, userId, period, customStartDate,
                customEndDate, endDate, assetClass, null);
    }

    /** Same historical TWR methodology, scoped to one instrument within the authorized portfolio. */
    public PortfolioReturnResponse getReturnsForAsset(
            Long portfolioId, Long userId, PortfolioHistoryPeriod period,
            LocalDate customStartDate, LocalDate customEndDate,
            LocalDate endDate, Long assetId) {
        if (assetId == null || assetId <= 0) {
            throw new IllegalArgumentException("Ativo inválido");
        }
        return getReturnsScoped(portfolioId, userId, period, customStartDate,
                customEndDate, endDate, null, assetId);
    }

    private PortfolioReturnResponse getReturnsScoped(
            Long portfolioId, Long userId, PortfolioHistoryPeriod period,
            LocalDate customStartDate, LocalDate customEndDate,
            LocalDate endDate, AssetType assetClass, Long assetId) {

        validatePortfolioOwnership(portfolioId, userId);
        return calculateReturns(portfolioId, userId, period, customStartDate, customEndDate, endDate, assetClass, assetId);
    }

    private PortfolioReturnResponse calculateReturns(
            Long portfolioId, Long userId, PortfolioHistoryPeriod period,
            LocalDate customStartDate, LocalDate customEndDate,
            LocalDate endDate, AssetType assetClass, Long assetId) {
        long requestStarted = System.nanoTime();
        List<Transaction> transactions =
                transactionRepository
                        .findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(
                                portfolioId,
                                userId
                        ).stream()
                        .filter(transaction -> (assetClass == null || transaction.getAsset().getType() == assetClass)
                                && (assetId == null || assetId.equals(transaction.getAsset().getId())))
                        .toList();

        LocalDate paymentCutoff = incomePaymentPolicy.today();
        List<Income> incomes =
                incomeRepository
                        .findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(
                                portfolioId,
                                userId
                        ).stream()
                        .filter(income -> !income.getPaymentDate().isAfter(paymentCutoff))
                        .filter(income -> (assetClass == null || income.getAsset().getType() == assetClass)
                                && (assetId == null || assetId.equals(income.getAsset().getId())))
                        .toList();

        LocalDate firstTransactionDate =
                transactions.isEmpty()
                        ? null
                        : transactions.getFirst().getTransactionDate();

        // A data de referência histórica considera negociações e pagamentos já registrados.
        // O cálculo TWR continua começando somente após existir posição contábil válida.
        LocalDate firstActivityDate = PortfolioActivityStartDate.earliest(transactions, incomes);
        PortfolioHistoryDateRange dateRange =
                dateRangeResolver.resolve(
                        period,
                        endDate,
                        customStartDate,
                        customEndDate,
                        firstActivityDate
                );

        if (firstTransactionDate == null || !firstTransactionDate.isBefore(dateRange.endDate())) {
            return new PortfolioReturnResponse(
                    portfolioId, dateRange.startDate(), dateRange.endDate(), null, List.of()
            );
        }

        LocalDate effectiveStartDate =
                firstTransactionDate != null
                        && firstTransactionDate.isAfter(dateRange.startDate())
                        ? firstTransactionDate
                        : dateRange.startDate();

        PortfolioHistoryDateRange effectiveDateRange =
                new PortfolioHistoryDateRange(
                        effectiveStartDate,
                        dateRange.endDate()
                );

        List<LocalDate> returnDates =
                dateGenerator.generate(
                        effectiveDateRange.startDate(),
                        effectiveDateRange.endDate(),
                        PortfolioHistoryGranularity.DAILY
                );

        Map<Asset, List<Transaction>> transactionsByAsset =
                transactions.stream()
                        .collect(
                                Collectors.groupingBy(
                                        Transaction::getAsset
                                )
                        );

        long quotesStarted = System.nanoTime();
        Map<Asset, List<HistoricalQuote>> quotesByAsset =
                loadHistoricalQuotes(
                        portfolioId,
                        transactionsByAsset,
                        effectiveDateRange
                );
        var coverage = HistoricalAvailability.coverage(
                effectiveDateRange.startDate(), effectiveDateRange.endDate(), quotesByAsset, transactionsByAsset,
                positionCalculator, historicalQuoteService.calendar());
        LocalDate confirmedEnd = coverage.end();
        quotesByAsset.replaceAll((asset, quotes) -> quoteResolver.index(quotes));
        long calculationStarted = System.nanoTime();

        Map<LocalDate, PortfolioDailyMovements> movementsByDate =
                movementsCalculator
                        .calculate(
                                transactions,
                                incomes
                        )
                        .stream()
                        .collect(
                                Collectors.toMap(
                                        PortfolioDailyMovements::date,
                                        Function.identity()
                                )
                        );

        var accumulatedReturn = new PortfolioCumulativeReturnCalculator.Accumulator();

        List<PortfolioReturnSeriesPoint> points =
                new ArrayList<>();

        boolean hasReturnBasis = false;

        LocalDate lastValuedDate = null;
        BigDecimal lastMarketValue = null;

        for (LocalDate date : returnDates) {
            if (date.isAfter(confirmedEnd)) break;

            LocalDate previousDate =
                    date.minusDays(1);

            BigDecimal previousMarketValue;
            if (previousDate.equals(lastValuedDate)) {
                previousMarketValue = lastMarketValue;
            } else {
                validateHistoricalQuotes(previousDate, transactionsByAsset, quotesByAsset);
                previousMarketValue = historicalValueCalculator.calculate(
                        previousDate, transactionsByAsset, quotesByAsset);
            }

            validateHistoricalQuotes(
                    date,
                    transactionsByAsset,
                    quotesByAsset
            );

            BigDecimal currentMarketValue =
                    historicalValueCalculator.calculate(
                            date,
                            transactionsByAsset,
                            quotesByAsset
                    );
            lastValuedDate = date;
            lastMarketValue = currentMarketValue;

            PortfolioDailyMovements movements =
                    movementsByDate.getOrDefault(
                            date,
                            new PortfolioDailyMovements(
                                    date,
                                    BigDecimal.ZERO,
                                    BigDecimal.ZERO,
                                    BigDecimal.ZERO
                            )
                    );

            PortfolioDailyReturnInput input =
                    new PortfolioDailyReturnInput(
                            date,
                            previousMarketValue,
                            currentMarketValue,
                            movements.purchases(),
                            movements.sales(),
                            movements.incomes()
                    );

            if (!date.equals(firstTransactionDate)
                    && previousMarketValue.add(movements.purchases()).signum() > 0) {
                hasReturnBasis = true;
            }

            BigDecimal dailyReturn =
                    date.equals(firstTransactionDate)
                            ? BigDecimal.ZERO
                            : dailyReturnCalculator.calculate(
                            input
                    );

            accumulatedReturn.add(dailyReturn);
            BigDecimal cumulativeReturn = accumulatedReturn.value();

            points.add(
                    new PortfolioReturnSeriesPoint(
                            date,
                            dailyReturn,
                            cumulativeReturn
                    )
            );
        }

        BigDecimal totalReturn = accumulatedReturn.value();
        long completed = System.nanoTime();
        log.info("portfolioReturnTiming period={} points={} preparationMs={} quotesMs={} calculationMs={} totalMs={} trace={} from={} to={}",
                period, points.size(), (quotesStarted - requestStarted) / 1_000_000,
                (calculationStarted - quotesStarted) / 1_000_000,
                (completed - calculationStarted) / 1_000_000, (completed - requestStarted) / 1_000_000,
                IntegrationBudgetFilter.trace(), effectiveStartDate, confirmedEnd);

        return new PortfolioReturnResponse(
                portfolioId,
                effectiveDateRange.startDate(),
                confirmedEnd,
                hasReturnBasis ? totalReturn : null,
                hasReturnBasis ? points : List.of(),
                confirmedEnd.isBefore(effectiveDateRange.endDate()), coverage.interruption()
        );
    }

    private Map<Asset, List<HistoricalQuote>> loadHistoricalQuotes(
            Long portfolioId,
            Map<Asset, List<Transaction>> transactionsByAsset,
            PortfolioHistoryDateRange dateRange) {

        LocalDate quoteStartDate =
                dateRange.startDate()
                        .minusDays(
                                QUOTE_LOOKBACK_DAYS
                        );

        var requiredAssets = transactionsByAsset.keySet().stream()
                .filter(asset -> positionCalculator.requiresQuotes(
                        transactionsByAsset.get(asset), dateRange.startDate(), dateRange.endDate())).toList();
        if (historicalAssetQuoteService != null)
            historicalAssetQuoteService.prepare(requiredAssets, quoteStartDate, dateRange.endDate());

        return requiredAssets
                .stream()
                .collect(
                        Collectors.toMap(
                                asset -> asset,
                                asset ->
                                        historicalAssetQuoteService == null
                                                ? historicalQuoteService.getHistoricalQuotes(
                                                        asset.getTicker(), quoteStartDate, dateRange.endDate(),
                                                        PortfolioHistoryGranularity.DAILY)
                                                : historicalAssetQuoteService.quotes(
                                                        portfolioId, asset, transactionsByAsset.get(asset),
                                                        quoteStartDate, dateRange.endDate(), PortfolioHistoryGranularity.DAILY)
                        )
                );
    }

    private void validateHistoricalQuotes(
            LocalDate date,
            Map<Asset, List<Transaction>> transactionsByAsset,
            Map<Asset, List<HistoricalQuote>> quotesByAsset) {

        for (Map.Entry<Asset, List<Transaction>> entry
                : transactionsByAsset.entrySet()) {

            Asset asset =
                    entry.getKey();

            List<Transaction> assetTransactions =
                    entry.getValue();

            BigDecimal quantity =
                    positionCalculator.calculateQuantity(
                            assetTransactions,
                            date
                    );

            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }

            List<HistoricalQuote> quotes =
                    quotesByAsset.get(asset);

            BigDecimal closePrice =
                    quoteResolver.resolveClosePrice(
                            quotes,
                            date
                    );

            if (closePrice == null) {
                throw new HistoricalQuoteUnavailableException(
                        asset.getTicker(),
                        date
                );
            }
        }
    }

    public void validateOwnership(Long portfolioId, Long userId) {
        validatePortfolioOwnership(portfolioId, userId);
    }

    private void validatePortfolioOwnership(
            Long portfolioId,
            Long userId) {

        portfolioRepository
                .findByIdAndUserId(
                        portfolioId,
                        userId
                )
                .orElseThrow(
                        () ->
                                new PortfolioNotFoundException(
                                        portfolioId
                                )
                );
    }
}
