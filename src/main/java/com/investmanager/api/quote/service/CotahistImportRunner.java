package com.investmanager.api.quote.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/** Imports local official history before the application is ready to serve dashboards. */
@Component
public class CotahistImportRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CotahistImportRunner.class);
    private final JdbcTemplate jdbc;
    private final CotahistArchiveService archives;

    public CotahistImportRunner(JdbcTemplate jdbc, CotahistArchiveService archives) {
        this.jdbc = jdbc;
        this.archives = archives;
    }

    private record Instrument(String symbol, LocalDate firstDate) {}

    @Override
    public void run(ApplicationArguments args) {
        var instruments = jdbc.query("""
                SELECT a.ticker, MIN(t.transaction_date) AS first_date
                FROM transactions t JOIN assets a ON a.id = t.asset_id
                WHERE t.reversed_at IS NULL AND a.type IN ('STOCK', 'FII', 'ETF')
                  AND UPPER(TRIM(a.exchange)) = 'B3'
                GROUP BY a.ticker
                """, (rs, row) -> new Instrument(rs.getString(1), rs.getDate(2).toLocalDate()));
        if (instruments.isEmpty()) return;
        LocalDate from = instruments.stream().map(Instrument::firstDate).min(LocalDate::compareTo).orElseThrow().minusDays(7);
        long started = System.nanoTime();
        try {
            archives.prepare(instruments.stream().map(Instrument::symbol).toList(), from,
                    LocalDate.now(ZoneId.of("America/Sao_Paulo")));
            log.info("cotahistPreparationComplete instruments={} elapsedMs={}",
                    instruments.size(), (System.nanoTime() - started) / 1_000_000);
        } catch (RuntimeException unavailable) {
            // Accounting remains usable; historical endpoints still report the source failure.
            log.warn("cotahistPreparationUnavailable exception={}", unavailable.getClass().getSimpleName());
        }
    }
}
