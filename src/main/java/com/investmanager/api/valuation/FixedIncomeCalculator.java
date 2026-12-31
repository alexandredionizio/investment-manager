package com.investmanager.api.valuation;

import org.springframework.stereotype.Service;
import java.math.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static com.investmanager.api.valuation.DecimalFactors.*;
import static com.investmanager.api.valuation.ValuationTerms.*;

@Service
public class FixedIncomeCalculator {
    private final IndexRateService indexes;
    private final FinancialCalendar calendar;
    public FixedIncomeCalculator(IndexRateService indexes, FinancialCalendar calendar) { this.indexes=indexes;this.calendar=calendar; }
    public BigDecimal factor(ValuationTerms terms, LocalDate date) {
        LocalDate start=terms.applicationDate(),end=date.isAfter(terms.maturityDate())?terms.maturityDate():date;
        if(end.isBefore(start))throw new ValuationUnavailableException("Aplicação ainda não iniciada");
        if(start.equals(end))return BigDecimal.ONE;
        if(terms.rateType()==RateType.CDI_PERCENT) {
            var rates=indexes.rates(12,start,end.minusDays(1));
            BigDecimal factor=BigDecimal.ONE;
            for(LocalDate day=start;day.isBefore(end);day=day.plusDays(1)) {
                if(!calendar.businessDay(day))continue;
                BigDecimal rate=rates.get(day);
                if(rate==null)throw new ValuationUnavailableException("CDI incompleto em "+day);
                factor=factor.multiply(BigDecimal.ONE.add(rate.multiply(terms.cdiPercent(),MC).movePointLeft(4),MC),MC);
            }
            return factor;
        }
        int days=terms.dayCount()==DayCount.BUSINESS_252?calendar.days(start,end):Math.toIntExact(ChronoUnit.DAYS.between(start,end));
        BigDecimal factor=power(BigDecimal.ONE.add(terms.annualRate().movePointLeft(2)),days,terms.dayCount()==DayCount.BUSINESS_252?252:365);
        if(terms.rateType()==RateType.IPCA_PLUS) factor=factor.multiply(inflation(terms,start,end),MC);
        return factor;
    }
    private BigDecimal inflation(ValuationTerms terms,LocalDate start,LocalDate end) {
        int lag=terms.ipcaLagMonths();
        var rates=indexes.rates(433,start.withDayOfMonth(1).minusMonths(lag),end.withDayOfMonth(1));
        BigDecimal factor=BigDecimal.ONE;
        // Contractual anniversary, observed monthly IPCA, geometric calendar-day pro rata.
        for(LocalDate from=start;from.isBefore(end);from=from.plusMonths(1)) {
            LocalDate next=from.plusMonths(1),to=next.isAfter(end)?end:next;
            LocalDate month=from.withDayOfMonth(1).minusMonths(lag);
            BigDecimal rate=rates.get(month);
            if(rate==null)throw new ValuationUnavailableException("IPCA não publicado para "+YearMonth.from(month));
            factor=factor.multiply(power(BigDecimal.ONE.add(rate.movePointLeft(2)),
                    Math.toIntExact(ChronoUnit.DAYS.between(from,to)),Math.toIntExact(ChronoUnit.DAYS.between(from,next))),MC);
        }
        return factor;
    }

/** Historical contractual accrual. Fetch each index window once, not once per graph point. */
public Map<LocalDate, BigDecimal> factorSeries(ValuationTerms terms, List<LocalDate> dates) {
    if (dates.isEmpty()) return Map.of();
    LocalDate start = terms.applicationDate();
    LocalDate latest = dates.stream().max(LocalDate::compareTo).orElseThrow();
    LocalDate capped = latest.isAfter(terms.maturityDate()) ? terms.maturityDate() : latest;
    Map<LocalDate, BigDecimal> cdi = terms.rateType() == RateType.CDI_PERCENT
            ? indexes.rates(12, start, capped.minusDays(1)) : Map.of();
    Map<LocalDate, BigDecimal> ipca = terms.rateType() == RateType.IPCA_PLUS
            ? indexes.rates(433, start.withDayOfMonth(1).minusMonths(terms.ipcaLagMonths()),
                    capped.withDayOfMonth(1)) : Map.of();
    Map<LocalDate, BigDecimal> result = new TreeMap<>();
    // A missing most-recent published CDI is not a zero-rate day. Return only
    // valuation dates with a complete factor; never interpolate the missing rate.
    // An internal gap followed by newer rates is a corrupt/incomplete history.
    LocalDate lastPublishedCdi = cdi.keySet().stream().max(LocalDate::compareTo).orElse(null);
    if (terms.rateType() == RateType.CDI_PERCENT && lastPublishedCdi == null && capped.isAfter(start))
        throw new ValuationUnavailableException("CDI indisponível para o período solicitado");
    for (LocalDate date : dates) {
        LocalDate end = date.isAfter(terms.maturityDate()) ? terms.maturityDate() : date;
        if (end.isBefore(start)) continue;
        if (end.equals(start)) { result.put(date, BigDecimal.ONE); continue; }
        if (terms.rateType() == RateType.CDI_PERCENT) {
            BigDecimal factor = BigDecimal.ONE;
            for (LocalDate day = start; day.isBefore(end); day = day.plusDays(1)) {
                if (!calendar.businessDay(day)) continue;
                BigDecimal rate = cdi.get(day);
                if (rate == null) {
                    if (lastPublishedCdi != null && lastPublishedCdi.isAfter(day))
                        throw new ValuationUnavailableException("CDI incompleto em " + day);
                    // Once publication is pending, no later date has a complete factor.
                    return result;
                }
                factor = factor.multiply(BigDecimal.ONE.add(
                        rate.multiply(terms.cdiPercent(), MC).movePointLeft(4), MC), MC);
            }
            result.put(date, factor);
        } else {
            int days = terms.dayCount() == DayCount.BUSINESS_252
                    ? calendar.days(start, end) : Math.toIntExact(ChronoUnit.DAYS.between(start,end));
            BigDecimal factor = power(BigDecimal.ONE.add(terms.annualRate().movePointLeft(2)),
                    days, terms.dayCount() == DayCount.BUSINESS_252 ? 252 : 365);
            if (terms.rateType() == RateType.IPCA_PLUS) {
                BigDecimal inflationFactor = BigDecimal.ONE;
                for (LocalDate from = start; from.isBefore(end); from = from.plusMonths(1)) {
                    LocalDate next = from.plusMonths(1), to = next.isAfter(end) ? end : next;
                    LocalDate month = from.withDayOfMonth(1).minusMonths(terms.ipcaLagMonths());
                    BigDecimal rate = ipca.get(month);
                    if (rate == null) throw new ValuationUnavailableException("IPCA não publicado para " + YearMonth.from(month));
                    inflationFactor = inflationFactor.multiply(power(BigDecimal.ONE.add(rate.movePointLeft(2)),
                            Math.toIntExact(ChronoUnit.DAYS.between(from,to)),
                            Math.toIntExact(ChronoUnit.DAYS.between(from,next))), MC);
                }
                factor = factor.multiply(inflationFactor, MC);
            }
            result.put(date, factor);
        }
    }
    return result;
}

    /** A contractual CDI estimate has a reference date, never an assumed missing rate.
     * Only a recent trailing publication gap is eligible; historic internal gaps still fail.
     */
    public ConfirmedFactor latestConfirmedFactor(ValuationTerms terms, LocalDate requestedDate) {
        if (terms.rateType() != RateType.CDI_PERCENT)
            return new ConfirmedFactor(requestedDate, factor(terms, requestedDate));
        LocalDate earliest = requestedDate.minusDays(7);
        if (earliest.isBefore(terms.applicationDate())) earliest = terms.applicationDate();
        List<LocalDate> candidates = earliest.datesUntil(requestedDate.plusDays(1)).toList();
        Map<LocalDate, BigDecimal> factors = factorSeries(terms, candidates);
        LocalDate confirmed = factors.keySet().stream().max(LocalDate::compareTo)
                .orElseThrow(() -> new ValuationUnavailableException("CDI sem data recente de avaliação confirmada"));
        if (confirmed.isBefore(requestedDate.minusDays(7)))
            throw new ValuationUnavailableException("CDI sem atualização recente confirmada");
        return new ConfirmedFactor(confirmed, factors.get(confirmed));
    }

    public record ConfirmedFactor(LocalDate date, BigDecimal factor) {}

    public BigDecimal netValue(ValuationTerms terms, BigDecimal gross, BigDecimal principal, LocalDate date) {
        if(!Boolean.TRUE.equals(terms.brazilResidentIndividual()))return null;
        return residentTaxes(terms, gross, principal, date).net();
    }

    public record Taxes(BigDecimal iof, BigDecimal ir, BigDecimal net) {}

    /** Brazilian resident individual. IOF is deducted before IR (IN RFB 1585, art. 46). */
    public Taxes residentTaxes(ValuationTerms terms, BigDecimal gross, BigDecimal principal, LocalDate date) {
        if(terms.instrument()==Instrument.LCI||terms.instrument()==Instrument.LCA)
            return new Taxes(money(BigDecimal.ZERO), money(BigDecimal.ZERO), money(gross));
        long days=ChronoUnit.DAYS.between(terms.applicationDate(),date.isAfter(terms.maturityDate())?terms.maturityDate():date);
        BigDecimal gain=gross.subtract(principal).max(BigDecimal.ZERO);
        int[] iof={100,96,93,90,86,83,80,76,73,70,66,63,60,56,53,50,46,43,40,36,33,30,26,23,20,16,13,10,6,3};
        BigDecimal iofTax=days<30?gain.multiply(BigDecimal.valueOf(iof[(int)Math.max(0,days)]).movePointLeft(2),MC):BigDecimal.ZERO;
        BigDecimal rate=new BigDecimal(days<=180?"0.225":days<=360?"0.20":days<=720?"0.175":"0.15");
        if (days > 0 && days < 30)
            iofTax = iofTax.min(gross.multiply(BigDecimal.valueOf(days, 2)));
        BigDecimal iofDue = money(iofTax);
        BigDecimal irDue = money(gain.subtract(iofDue).max(BigDecimal.ZERO).multiply(rate,MC));
        return new Taxes(iofDue, irDue, money(gross).subtract(iofDue).subtract(irDue));
    }
    public static BigDecimal money(BigDecimal value) { return value.setScale(2,RoundingMode.HALF_UP); }
}
