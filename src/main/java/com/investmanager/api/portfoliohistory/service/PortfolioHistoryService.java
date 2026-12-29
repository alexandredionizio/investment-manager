package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfoliohistory.returnrate.HistoricalQuoteUnavailableException;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfoliohistory.dto.PortfolioHistoryResponse;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryDateRange;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPoint;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.HistoricalQuoteService;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.transaction.repository.TransactionRepository;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class PortfolioHistoryService {

    private static final int QUOTE_LOOKBACK_DAYS = 7;

    private final PortfolioRepository portfolioRepository;
    private final TransactionRepository transactionRepository;
    private final IncomeRepository incomeRepository;
    private final HistoricalQuoteService historicalQuoteService;
    private final HistoricalAssetQuoteService historicalAssetQuoteService;
    private final PortfolioHistoryGranularityResolver granularityResolver;
    private final PortfolioHistoryDateRangeResolver dateRangeResolver;
    private final PortfolioHistoryDateGenerator dateGenerator;
    private final HistoricalPositionCalculator positionCalculator;
    private final HistoricalQuoteResolver quoteResolver;

    public PortfolioHistoryService(
            PortfolioRepository portfolioRepository,
            TransactionRepository transactionRepository,
            HistoricalQuoteService historicalQuoteService,
            PortfolioHistoryGranularityResolver granularityResolver,
            PortfolioHistoryDateRangeResolver dateRangeResolver,
            PortfolioHistoryDateGenerator dateGenerator,
            HistoricalPositionCalculator positionCalculator,
            HistoricalQuoteResolver quoteResolver) {
        this(portfolioRepository, transactionRepository, historicalQuoteService,
                granularityResolver, dateRangeResolver, dateGenerator, positionCalculator, quoteResolver, null, null);
    }

    public PortfolioHistoryService(
            PortfolioRepository portfolioRepository,
            TransactionRepository transactionRepository,
            HistoricalQuoteService historicalQuoteService,
            PortfolioHistoryGranularityResolver granularityResolver,
            PortfolioHistoryDateRangeResolver dateRangeResolver,
            PortfolioHistoryDateGenerator dateGenerator,
            HistoricalPositionCalculator positionCalculator,
            HistoricalQuoteResolver quoteResolver,
            HistoricalAssetQuoteService historicalAssetQuoteService) {
        this(portfolioRepository, transactionRepository, historicalQuoteService,
                granularityResolver, dateRangeResolver, dateGenerator, positionCalculator,
                quoteResolver, historicalAssetQuoteService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PortfolioHistoryService(
            PortfolioRepository portfolioRepository,
            TransactionRepository transactionRepository,
            HistoricalQuoteService historicalQuoteService,
            PortfolioHistoryGranularityResolver granularityResolver,
            PortfolioHistoryDateRangeResolver dateRangeResolver,
            PortfolioHistoryDateGenerator dateGenerator,
            HistoricalPositionCalculator positionCalculator,
            HistoricalQuoteResolver quoteResolver,
            HistoricalAssetQuoteService historicalAssetQuoteService,
            IncomeRepository incomeRepository) {

        this.portfolioRepository = portfolioRepository;
        this.incomeRepository = incomeRepository;
        this.transactionRepository = transactionRepository;
        this.historicalQuoteService = historicalQuoteService;
        this.historicalAssetQuoteService = historicalAssetQuoteService;
        this.granularityResolver = granularityResolver;
        this.dateRangeResolver = dateRangeResolver;
        this.dateGenerator = dateGenerator;
        this.positionCalculator = positionCalculator;
        this.quoteResolver = quoteResolver;
    }

    public PortfolioHistoryResponse getHistory(
            Long portfolioId,
            Long userId,
            PortfolioHistoryPeriod period,
            LocalDate customStartDate,
            LocalDate customEndDate,
            LocalDate endDate) {

        validatePortfolioOwnership(
                portfolioId,
                userId
        );

        List<Transaction> transactions =
                transactionRepository
                        .findByPortfolioIdOrderByTransactionDateAscIdAsc(
                                portfolioId
                        );

        LocalDate firstTransactionDate =
                transactions.isEmpty()
                        ? null
                        : transactions.getFirst().getTransactionDate();

        // Sem valor financeiro presumido: a referência histórica mais antiga vem dos
        // eventos efetivamente persistidos (transações e proventos).
        List<Income> incomes = incomeRepository == null ? List.of()
                : incomeRepository.findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(portfolioId, userId);
        LocalDate firstActivityDate = PortfolioActivityStartDate.earliest(transactions, incomes);
        PortfolioHistoryDateRange dateRange =
                dateRangeResolver.resolve(
                        period,
                        endDate,
                        customStartDate,
                        customEndDate,
                        firstActivityDate
                );

        PortfolioHistoryGranularity granularity =
                granularityResolver.resolve(
                        period,
                        dateRange.startDate(),
                        dateRange.endDate()
                );

        if (firstTransactionDate == null || firstTransactionDate.isAfter(dateRange.endDate())) {
            return new PortfolioHistoryResponse(
                    portfolioId, period, dateRange.startDate(), dateRange.endDate(), granularity, List.of()
            );
        }

        // Do not request market quotes or emit synthetic zero points for years
        // before the first transaction. The requested range remains in the DTO.
        LocalDate effectiveStartDate = firstTransactionDate.isAfter(dateRange.startDate())
                ? firstTransactionDate : dateRange.startDate();
        PortfolioHistoryDateRange effectiveRange = new PortfolioHistoryDateRange(
                effectiveStartDate, dateRange.endDate());

        Map<Asset, List<Transaction>> transactionsByAsset =
                transactions.stream()
                        .collect(
                                Collectors.groupingBy(
                                        Transaction::getAsset
                                )
                        );

        Map<Asset, List<HistoricalQuote>> quotesByAsset =
                loadHistoricalQuotes(
                        portfolioId,
                        transactionsByAsset,
                        effectiveRange,
                        granularity
                );

        var coverage = HistoricalAvailability.coverage(
                effectiveRange.startDate(), effectiveRange.endDate(), quotesByAsset, transactionsByAsset,
                positionCalculator, historicalQuoteService.calendar());
        LocalDate confirmedEnd = coverage.end();
        if (coverage.interruption() != null && confirmedEnd.isBefore(effectiveRange.startDate()))
            throw new HistoricalQuoteUnavailableException(coverage.interruption().ticker(), coverage.interruption().date());
        quotesByAsset.replaceAll((asset, quotes) -> quoteResolver.index(quotes));

        // Append the actual cutoff even when the weekly/monthly cadence ends earlier.
        List<LocalDate> historyDates = confirmedEnd.isBefore(effectiveStartDate) ? List.of()
                : dateGenerator.generate(effectiveStartDate, confirmedEnd, granularity);
        List<PortfolioHistoryPoint> points =
                historyDates.stream()
                        .map(date ->
                                calculateHistoryPoint(
                                        date,
                                        transactionsByAsset,
                                        quotesByAsset
                                )
                        )
                        .toList();

        return new PortfolioHistoryResponse(
                portfolioId,
                period,
                dateRange.startDate(),
                confirmedEnd,
                granularity,
                points, coverage.interruption()
        );
    }

    private Map<Asset, List<HistoricalQuote>> loadHistoricalQuotes(
            Long portfolioId,
            Map<Asset, List<Transaction>> transactionsByAsset,
            PortfolioHistoryDateRange dateRange,
            PortfolioHistoryGranularity granularity) {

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
                                                        asset.getTicker(), quoteStartDate, dateRange.endDate(), granularity)
                                                : historicalAssetQuoteService.quotes(
                                                        portfolioId, asset, transactionsByAsset.get(asset),
                                                        quoteStartDate, dateRange.endDate(), granularity)
                        )
                );
    }

    private PortfolioHistoryPoint calculateHistoryPoint(
            LocalDate date,
            Map<Asset, List<Transaction>> transactionsByAsset,
            Map<Asset, List<HistoricalQuote>> quotesByAsset) {

        BigDecimal portfolioValue =
                BigDecimal.ZERO;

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
                throw new HistoricalQuoteUnavailableException(asset.getTicker(), date);
            }

            BigDecimal assetValue =
                    quantity.multiply(
                            closePrice
                    );

            portfolioValue =
                    portfolioValue.add(
                            assetValue
                    );
        }

        return new PortfolioHistoryPoint(
                date,
                portfolioValue
        );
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
                        () -> new PortfolioNotFoundException(
                                portfolioId
                        )
                );
    }
}
