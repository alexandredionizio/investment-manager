package com.investmanager.api.quote.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Persists complete ticker/year snapshots, including an empty but successfully parsed year. */
@Repository
public class CotahistQuoteStore {
    private final JdbcTemplate jdbc;

    public CotahistQuoteStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record StoredQuotes(long stamp, long size, TreeMap<LocalDate, BigDecimal> prices) {}

    /** Positive market evidence for a cold start from existing imports, without loading prices. */
    public java.util.List<LocalDate> sessions(int year, Long stamp, Long size) {
        String query = """
                SELECT DISTINCT q.quote_date FROM cotahist_quotes q
                JOIN cotahist_imports i ON i.id = q.import_id
                WHERE i.archive_year = ? AND q.close_price > 0
                """;
        if (stamp == null) return jdbc.queryForList(query, LocalDate.class, year);
        return jdbc.queryForList(query + " AND i.archive_stamp = ? AND i.archive_size = ?",
                LocalDate.class, year, stamp, size);
    }

    public java.util.List<Integer> yearsBefore(int year) {
        return jdbc.queryForList("SELECT DISTINCT archive_year FROM cotahist_imports WHERE archive_year < ?",
                Integer.class, year);
    }

    public boolean hasYear(int year) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM cotahist_imports WHERE archive_year = ?)", Boolean.class, year));
    }

    public Map<String, StoredQuotes> find(Set<String> symbols, int year, Long stamp, Long size) {
        if (symbols.isEmpty()) return Map.of();
        var args = new ArrayList<Object>();
        args.add(year);
        args.addAll(symbols);
        String version = "";
        if (stamp != null && size != null) {
            version = " AND archive_stamp = ? AND archive_size = ?";
            args.add(stamp);
            args.add(size);
        }
        String sql = """
                WITH latest AS (
                    SELECT DISTINCT ON (symbol) id, symbol, archive_stamp, archive_size
                    FROM cotahist_imports WHERE archive_year = ? AND symbol IN (%s)%s
                    ORDER BY symbol, imported_at DESC, id DESC
                )
                SELECT i.symbol, i.archive_stamp, i.archive_size, q.quote_date, q.close_price
                FROM latest i LEFT JOIN cotahist_quotes q ON q.import_id = i.id
                ORDER BY i.symbol, q.quote_date
                """.formatted(String.join(",", Collections.nCopies(symbols.size(), "?")), version);
        return jdbc.query(sql, rs -> {
            var result = new HashMap<String, StoredQuotes>();
            while (rs.next()) {
                String symbol = rs.getString(1);
                var found = result.get(symbol);
                if (found == null) {
                    found = new StoredQuotes(rs.getLong(2), rs.getLong(3), new TreeMap<>());
                    result.put(symbol, found);
                }
                var date = rs.getDate(4);
                if (date != null) found.prices().put(date.toLocalDate(), rs.getBigDecimal(5));
            }
            return result;
        }, args.toArray());
    }

    // Decompression happens before entering this short transaction. The marker and
    // its observations commit together, so another process never reads half an import.
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 30)
    public void save(int year, long stamp, long size, Map<String, TreeMap<LocalDate, BigDecimal>> series) {
        // Stable ordering also prevents competing imports from taking locks in opposite order.
        for (String symbol : new TreeSet<>(series.keySet())) {
            var ids = jdbc.queryForList("""
                    INSERT INTO cotahist_imports (symbol, archive_year, archive_stamp, archive_size)
                    VALUES (?, ?, ?, ?) ON CONFLICT (symbol, archive_year, archive_stamp, archive_size)
                    DO NOTHING RETURNING id
                    """, Long.class, symbol, year, stamp, size);
            if (ids.isEmpty()) continue;
            long id = ids.getFirst();
            var rows = series.get(symbol).entrySet().stream()
                    .map(e -> new Object[]{id, java.sql.Date.valueOf(e.getKey()), e.getValue()}).toList();
            if (!rows.isEmpty()) jdbc.batchUpdate(
                    "INSERT INTO cotahist_quotes (import_id, quote_date, close_price) VALUES (?, ?, ?)", rows);
        }
    }
}
