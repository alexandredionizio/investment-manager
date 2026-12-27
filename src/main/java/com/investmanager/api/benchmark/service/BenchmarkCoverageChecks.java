package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.model.BenchmarkType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

@Repository
public class BenchmarkCoverageChecks {
    record Window(LocalDate from, LocalDate to) {}
    private final JdbcTemplate db;

    public BenchmarkCoverageChecks(JdbcTemplate db) { this.db = db; }

    Map<Window, String> active(BenchmarkType type, LocalDate from, LocalDate to, Instant now) {
        return db.query("""
                SELECT from_date, to_date, missing_dates FROM benchmark_coverage_checks
                WHERE benchmark = ? AND from_date >= ? AND to_date <= ? AND retry_after > ?
                """, rs -> {
            Map<Window, String> result = new HashMap<>();
            while (rs.next()) result.put(new Window(rs.getDate(1).toLocalDate(),
                    rs.getDate(2).toLocalDate()), rs.getString(3));
            return result;
        }, type.name(), from, to, Timestamp.from(now));
    }

    void record(BenchmarkType type, Window window, String missing, Instant now, Instant retry) {
        db.update("""
                INSERT INTO benchmark_coverage_checks(benchmark, from_date, to_date, missing_dates, checked_at, retry_after)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (benchmark, from_date, to_date) DO UPDATE SET
                missing_dates=excluded.missing_dates, checked_at=excluded.checked_at, retry_after=excluded.retry_after
                """, type.name(), window.from(), window.to(), missing, Timestamp.from(now), Timestamp.from(retry));
    }
}
