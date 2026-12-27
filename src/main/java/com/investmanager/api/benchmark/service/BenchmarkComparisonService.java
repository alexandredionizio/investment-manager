package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.calculator.CdiReturnCalculator;
import com.investmanager.api.benchmark.calculator.IbovReturnCalculator;
import com.investmanager.api.benchmark.dto.BenchmarkComparisonPointResponse;
import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.PortfolioReturnService;
import com.investmanager.api.benchmark.dto.BenchmarkComparisonPointResponse.Status;
import com.investmanager.api.benchmark.exception.BenchmarkHistoryIncompleteException;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
public class BenchmarkComparisonService {
    private static final Logger log = LoggerFactory.getLogger(BenchmarkComparisonService.class);
    private final PortfolioReturnService portfolioReturnService;
    private final CdiBenchmarkService cdi;
    private final IbovBenchmarkService ibov;
    private final CdiReturnCalculator cdiCalculator;
    private final IbovReturnCalculator ibovCalculator;
    private final Clock clock;
    private final BenchmarkCalendar calendar;

    public BenchmarkComparisonService(PortfolioReturnService portfolio, CdiBenchmarkService cdi,
            IbovBenchmarkService ibov, CdiReturnCalculator rates, IbovReturnCalculator index) {
        this(portfolio, cdi, ibov, rates, index, Clock.system(ZoneId.of("America/Sao_Paulo")));
    }

    BenchmarkComparisonService(PortfolioReturnService portfolio, CdiBenchmarkService cdi,
            IbovBenchmarkService ibov, CdiReturnCalculator rates, IbovReturnCalculator index, Clock clock) {
        this(portfolio, cdi, ibov, rates, index, clock, new BenchmarkCalendar());
    }

    @Autowired
    public BenchmarkComparisonService(PortfolioReturnService portfolio, CdiBenchmarkService cdi,
            IbovBenchmarkService ibov, CdiReturnCalculator rates, IbovReturnCalculator index,
            Clock clock, BenchmarkCalendar calendar) {
        this.portfolioReturnService = portfolio;
        this.cdi = cdi;
        this.ibov = ibov;
        this.cdiCalculator = rates;
        this.ibovCalculator = index;
        this.clock = clock.withZone(ZoneId.of("America/Sao_Paulo"));
        this.calendar = calendar;
    }

    public List<BenchmarkComparisonPointResponse> getComparison(
            Long portfolioId,
            Long userId,
            PortfolioHistoryPeriod period,
            LocalDate customStartDate,
            LocalDate customEndDate,
            LocalDate endDate) {

        var portfolio = portfolioReturnService.getReturns(portfolioId, userId, period, customStartDate,
                customEndDate, endDate);
        if (portfolio.points().isEmpty()) return List.of();

        LocalDate start = portfolio.points().getFirst().date();
        LocalDate end = portfolio.endDate();
        BigDecimal base = BigDecimal.ONE.add(portfolio.points().getFirst().cumulativeReturn());
        if (base.signum() <= 0) throw new IllegalStateException("Base inválida para normalizar a carteira");
        var rates = series(BenchmarkType.CDI, start, end);
        var index = series(BenchmarkType.IBOV, start, end);

        var result = new ArrayList<BenchmarkComparisonPointResponse>(portfolio.points().size());
        for (var point : portfolio.points()) {
            BigDecimal original = point.cumulativeReturn();
            BigDecimal normalized = BigDecimal.ONE.add(original).divide(base, 10, RoundingMode.HALF_UP)
                    .subtract(BigDecimal.ONE);
            var rate = rates.get(point.date());
            var level = index.get(point.date());
            result.add(new BenchmarkComparisonPointResponse(point.date(), normalized,
                    rate.value(), level.value(), original, rate.status(), level.status(), portfolio.incomplete()));
        }
        return result;
    }

    private record Observation(BigDecimal value, Status status) {}

    private Map<LocalDate, Observation> series(BenchmarkType type, LocalDate start, LocalDate end) {
        boolean isRate = type == BenchmarkType.CDI;
        LocalDate today = LocalDate.now(clock);
        LocalDate from = calendar.previousOrSame(type, start);
        // The last rate needed for a D valuation is strictly before D.
        LocalDate through = isRate && end.isAfter(from) ? end.minusDays(1) : end;
        List<BenchmarkQuote> quotes;
        Status failure = null;
        try {
            if (isRate) {
                quotes = cdi.load(from, through);
            } else if (from.isBefore(today.minusMonths(3)) && !start.isBefore(today.minusMonths(3))) {
                // A closed start must not expand a free three-month request to six months.
                quotes = new ArrayList<>(ibov.local(from, start.minusDays(1)));
                quotes.addAll(ibov.load(start, through));
            } else {
                quotes = ibov.load(from, through);
            }
        } catch (ExternalIntegrationException | BenchmarkHistoryIncompleteException unavailable) {
            failure = unavailable instanceof ExternalIntegrationException ? Status.PROVIDER_UNAVAILABLE : Status.PENDING;
            log.warn("benchmark={} from={} to={} reason={}", type, from, through, failure);
            // A later window may have failed after earlier batches committed.
            quotes = isRate ? cdi.local(from, through) : ibov.local(from, through);
        }

        var stored = BenchmarkHistorySynchronizer.index(type, quotes);
        // A confirmed exceptional publication on a scheduled closure wins.
        var base = stored.floorKey(start);
        var values = new HashMap<LocalDate, BigDecimal>();
        if (base != null) {
            var confirmed = new ArrayList<>(stored.tailMap(base, true).values());
            if (isRate) {
                var bankingDates = base.datesUntil(end.plusDays(1))
                        .filter(day -> stored.containsKey(day) || calendar.expected(type, day)).toList();
                for (var point : cdiCalculator.calculate(confirmed, bankingDates))
                    values.put(point.date(), point.accumulatedReturn());
            } else {
                for (var point : ibovCalculator.calculate(confirmed))
                    values.put(point.date(), point.accumulatedReturn());
            }
        }

        var result = new HashMap<LocalDate, Observation>();
        BigDecimal last = base == null ? null : values.get(base);
        var reasons = EnumSet.noneOf(Status.class);
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            // Only carry over a closed day. CDI cannot resume after a missing factor.
            // IBOV can resume because each close is divided by the same known base.
            if (stored.containsKey(date) || calendar.expected(type, date)) last = values.get(date);
            if (date.isAfter(today)) last = null;
            Status status = Status.AVAILABLE;
            if (last == null) {
                if (date.isAfter(today)) status = Status.PENDING;
                else if (failure != null) status = failure;
                else if (base == null) status = Status.NO_BASE;
                else if (date.equals(today)) status = Status.PENDING;
                else status = Status.GAP;
                reasons.add(status);
            }
            result.put(date, new Observation(last, status));
        }
        if (!reasons.isEmpty()) log.info("benchmark={} from={} to={} base={} unavailable={}",
                type, start, end, base, reasons);
        return result;
    }
}
