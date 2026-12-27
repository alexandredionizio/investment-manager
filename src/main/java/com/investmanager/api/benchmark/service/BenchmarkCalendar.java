package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.quote.service.B3TradingCalendar;
import com.investmanager.api.quote.service.CotahistArchiveService;
import com.investmanager.api.valuation.FinancialCalendar;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/** CDI uses banking days, independently of the B3 equity market. A persisted
 * observation always takes precedence over an exceptional scheduled closure. */
@Component
public class BenchmarkCalendar {
    private final FinancialCalendar banking;
    private final B3TradingCalendar equity;

    @Autowired
    public BenchmarkCalendar(FinancialCalendar banking, CotahistArchiveService archive) {
        this.banking = banking;
        this.equity = archive.calendar();
    }

    BenchmarkCalendar() {
        banking = new FinancialCalendar();
        equity = new B3TradingCalendar();
    }

    boolean expected(BenchmarkType type, LocalDate date) {
        return type == BenchmarkType.CDI ? banking.businessDay(date) : equity.session(date);
    }

    LocalDate previousOrSame(BenchmarkType type, LocalDate date) {
        while (!expected(type, date)) date = date.minusDays(1);
        return date;
    }
}
