package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.calculator.CdiReturnCalculator;
import com.investmanager.api.benchmark.calculator.IbovReturnCalculator;
import com.investmanager.api.benchmark.dto.BenchmarkComparisonPointResponse;
import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnResponse;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnSeriesPoint;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnService;
import org.springframework.stereotype.Service;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class BenchmarkComparisonService {

    private static final int BENCHMARK_LOOKBACK_DAYS = 7;
    private static final Logger log = LoggerFactory.getLogger(BenchmarkComparisonService.class);

    private final PortfolioReturnService portfolioReturnService;
    private final CdiBenchmarkService cdiBenchmarkService;
    private final IbovBenchmarkService ibovBenchmarkService;
    private final CdiReturnCalculator cdiReturnCalculator;
    private final IbovReturnCalculator ibovReturnCalculator;

    private final Clock clock;

    @Autowired
    public BenchmarkComparisonService(
            PortfolioReturnService portfolioReturnService,
            CdiBenchmarkService cdiBenchmarkService,
            IbovBenchmarkService ibovBenchmarkService,
            CdiReturnCalculator cdiReturnCalculator,
            IbovReturnCalculator ibovReturnCalculator) {

        this(portfolioReturnService, cdiBenchmarkService, ibovBenchmarkService,
                cdiReturnCalculator, ibovReturnCalculator, Clock.system(ZoneId.of("America/Sao_Paulo")));
    }

    BenchmarkComparisonService(PortfolioReturnService portfolioReturnService,
            CdiBenchmarkService cdiBenchmarkService, IbovBenchmarkService ibovBenchmarkService,
            CdiReturnCalculator cdiReturnCalculator, IbovReturnCalculator ibovReturnCalculator, Clock clock) {
        this.clock = clock;
        this.portfolioReturnService = portfolioReturnService;
        this.cdiBenchmarkService = cdiBenchmarkService;
        this.ibovBenchmarkService = ibovBenchmarkService;
        this.cdiReturnCalculator = cdiReturnCalculator;
        this.ibovReturnCalculator = ibovReturnCalculator;
    }

    public List<BenchmarkComparisonPointResponse> getComparison(
            Long portfolioId,
            Long userId,
            PortfolioHistoryPeriod period,
            LocalDate customStartDate,
            LocalDate customEndDate,
            LocalDate endDate) {

        PortfolioReturnResponse portfolioReturns =
                portfolioReturnService.getReturns(
                        portfolioId,
                        userId,
                        period,
                        customStartDate,
                        customEndDate,
                        endDate
                );

        if (portfolioReturns.points().isEmpty()) {
            return List.of();
        }

        LocalDate effectiveStartDate =
                portfolioReturns.startDate();

        LocalDate effectiveEndDate =
                portfolioReturns.endDate();

        // A benchmark provider failure must not discard confirmed portfolio returns.
        // Missing benchmark series remain null; they must never become zero returns.
        List<BenchmarkQuote> cdiQuotes = loadCdi(effectiveStartDate, effectiveEndDate);
        List<BenchmarkQuote> ibovQuotes = loadIbov(effectiveStartDate, effectiveEndDate);

        boolean cdiHasStartDate =
                hasQuoteOnDate(
                        cdiQuotes,
                        effectiveStartDate
                );

        boolean ibovHasStartDate =
                hasQuoteOnDate(
                        ibovQuotes,
                        effectiveStartDate
                );

        if (!cdiHasStartDate) {

            if (!cdiQuotes.isEmpty()) {
                cdiQuotes = loadCdi(effectiveStartDate.minusDays(BENCHMARK_LOOKBACK_DAYS), effectiveEndDate);
            }
        }

        if (!ibovHasStartDate) {
            // A long-range comparison may start at the provider's three-month
            // boundary on a weekend. Extending it seven days can turn an
            // otherwise valid request into HTTP 400 (INVALID_RANGE). Never
            // invent a benchmark baseline from a later closing price.
            if (effectiveStartDate.minusDays(BENCHMARK_LOOKBACK_DAYS)
                    .isBefore(LocalDate.now(clock).minusMonths(3))) {
                // Keep the verified observations already returned. Without a price on or
                // before the start date, prepareIbovQuotes will still return no series.
                // Discarding known real quotes here can only lose information.
                log.info("ibovBaselineUnavailable start={} earliestAvailable={} freeWindowBoundary={}",
                        effectiveStartDate,
                        ibovQuotes.stream().map(BenchmarkQuote::getDate).min(LocalDate::compareTo).orElse(null),
                        LocalDate.now(clock).minusMonths(3));
            } else {
                if (!ibovQuotes.isEmpty()) {
                    ibovQuotes = loadIbov(effectiveStartDate.minusDays(BENCHMARK_LOOKBACK_DAYS), effectiveEndDate);
                }
            }
        }

        List<CdiReturnCalculator.ReturnPoint> cdiReturns =
                cdiReturnCalculator.calculate(
                        prepareCdiQuotes(
                                cdiQuotes,
                                effectiveStartDate
                        )
                );

        List<IbovReturnCalculator.ReturnPoint> ibovReturns =
                ibovReturnCalculator.calculate(
                        prepareIbovQuotes(
                                ibovQuotes,
                                effectiveStartDate
                        )
                );

        Map<LocalDate, BigDecimal> cdiByDate =
                new HashMap<>();

        for (CdiReturnCalculator.ReturnPoint point
                : cdiReturns) {

            if (!point.date().isBefore(
                    effectiveStartDate
            )) {

                cdiByDate.put(
                        point.date(),
                        point.accumulatedReturn()
                );
            }
        }

        Map<LocalDate, BigDecimal> ibovByDate =
                new HashMap<>();

        for (IbovReturnCalculator.ReturnPoint point
                : ibovReturns) {

            if (!point.date().isBefore(
                    effectiveStartDate
            )) {

                ibovByDate.put(
                        point.date(),
                        point.accumulatedReturn()
                );
            }
        }

        List<BenchmarkComparisonPointResponse> result =
                new ArrayList<>();

        BigDecimal lastCdiReturn =
                cdiQuotes.stream().anyMatch(q -> !q.getDate().isAfter(effectiveStartDate))
                        ? BigDecimal.ZERO : null;

        BigDecimal lastIbovReturn =
                ibovQuotes.stream().anyMatch(q -> !q.getDate().isAfter(effectiveStartDate))
                        ? BigDecimal.ZERO : null;

        for (PortfolioReturnSeriesPoint portfolioPoint
                : portfolioReturns.points()) {

            LocalDate date =
                    portfolioPoint.date();

            if (cdiByDate.containsKey(date)) {

                lastCdiReturn =
                        cdiByDate.get(date);
            }

            if (ibovByDate.containsKey(date)) {

                lastIbovReturn =
                        ibovByDate.get(date);
            }

            result.add(
                    new BenchmarkComparisonPointResponse(
                            date,
                            portfolioPoint.cumulativeReturn(),
                            publicationPending(date, cdiQuotes) ? null : lastCdiReturn,
                            publicationPending(date, ibovQuotes) ? null : lastIbovReturn
                    )
            );
        }

        return result;
    }

    private List<BenchmarkQuote> loadCdi(LocalDate from, LocalDate to) {
        try {
            return cdiBenchmarkService.load(from, to);
        } catch (ExternalIntegrationException failure) {
            log.warn("benchmarkUnavailable type=CDI from={} to={} status={} category={}",
                    from, to, failure.status(), failure.category());
            return List.of();
        }
    }

    private List<BenchmarkQuote> loadIbov(LocalDate from, LocalDate to) {
        try {
            return ibovBenchmarkService.load(from, to);
        } catch (ExternalIntegrationException failure) {
            log.warn("benchmarkUnavailable type=IBOV from={} to={} status={} category={}",
                    from, to, failure.status(), failure.category());
            return List.of();
        }
    }

    private boolean publicationPending(LocalDate date, List<BenchmarkQuote> quotes) {
        LocalDate today = LocalDate.now(clock);
        if (date.isAfter(today)) return true;
        // An empty current business day is not yet evidence of a closed publication day.
        return date.equals(today) && date.getDayOfWeek() != DayOfWeek.SATURDAY
                && date.getDayOfWeek() != DayOfWeek.SUNDAY && !hasQuoteOnDate(quotes, date);
    }

    private boolean hasQuoteOnDate(
            List<BenchmarkQuote> quotes,
            LocalDate date) {

        return quotes.stream()
                .anyMatch(quote ->
                        quote.getDate().equals(date)
                );
    }

    private List<BenchmarkQuote> prepareCdiQuotes(
            List<BenchmarkQuote> quotes,
            LocalDate effectiveStartDate) {

        List<BenchmarkQuote> orderedQuotes =
                quotes.stream()
                        .sorted((first, second) ->
                                first.getDate()
                                        .compareTo(
                                                second.getDate()
                                        )
                        )
                        .toList();

        boolean hasStartDate =
                hasQuoteOnDate(
                        orderedQuotes,
                        effectiveStartDate
                );

        if (hasStartDate) {

            return orderedQuotes.stream()
                    .filter(quote ->
                            !quote.getDate().isBefore(
                                    effectiveStartDate
                            )
                    )
                    .toList();
        }

        BenchmarkQuote previousQuote =
                findLastQuoteBefore(
                        orderedQuotes,
                        effectiveStartDate
                );

        List<BenchmarkQuote> result =
                new ArrayList<>();

        if (previousQuote == null) {
            return List.of();
        }
        result.add(previousQuote);

        orderedQuotes.stream()
                .filter(quote ->
                        quote.getDate().isAfter(
                                effectiveStartDate
                        )
                )
                .forEach(result::add);

        return result;
    }

    private List<BenchmarkQuote> prepareIbovQuotes(
            List<BenchmarkQuote> quotes,
            LocalDate effectiveStartDate) {

        List<BenchmarkQuote> orderedQuotes =
                quotes.stream()
                        .sorted((first, second) ->
                                first.getDate()
                                        .compareTo(
                                                second.getDate()
                                        )
                        )
                        .toList();

        boolean hasStartDate =
                hasQuoteOnDate(
                        orderedQuotes,
                        effectiveStartDate
                );

        if (hasStartDate) {

            return orderedQuotes.stream()
                    .filter(quote ->
                            !quote.getDate().isBefore(
                                    effectiveStartDate
                            )
                    )
                    .toList();
        }

        BenchmarkQuote previousQuote =
                findLastQuoteBefore(
                        orderedQuotes,
                        effectiveStartDate
                );

        List<BenchmarkQuote> result =
                new ArrayList<>();

        if (previousQuote == null) {
            return List.of();
        }
        result.add(previousQuote);

        orderedQuotes.stream()
                .filter(quote ->
                        quote.getDate().isAfter(
                                effectiveStartDate
                        )
                )
                .forEach(result::add);

        return result;
    }

    private BenchmarkQuote findLastQuoteBefore(
            List<BenchmarkQuote> quotes,
            LocalDate date) {

        BenchmarkQuote result = null;

        for (BenchmarkQuote quote : quotes) {

            if (quote.getDate().isBefore(date)) {
                result = quote;
            } else {
                break;
            }
        }

        return result;
    }
}