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

    record Snapshot(long stamp, long size, String hash) {}

    Optional<Snapshot> active(int year) {
        return jdbc.query("""
                SELECT archive_stamp, archive_size, sha256 FROM cotahist_versions
                WHERE archive_year = ? AND active
                """, (rs, n) -> new Snapshot(rs.getLong(1), rs.getLong(2), rs.getString(3)), year)
                .stream().findFirst();
    }

    List<LocalDate> observed(int year, Snapshot version) {
        var days = jdbc.queryForList("""
                SELECT unnest(sessions) FROM cotahist_versions
                WHERE archive_year=? AND archive_stamp=? AND archive_size=?
                """, LocalDate.class, year, version.stamp(), version.size());
        return days.isEmpty() ? sessions(year, version.stamp(), version.size()) : days;
    }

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
        jdbc.queryForObject("select pg_advisory_xact_lock(70070, ?)", (rs, n) -> rs.getString(1), year);
        if (stamp >= 0) {
            jdbc.update("""
                    INSERT INTO cotahist_versions(archive_year,archive_stamp,archive_size,filename,active)
                    VALUES (?,?,?, ?,true) ON CONFLICT DO NOTHING
                    """, year, stamp, size, "COTAHIST_A" + year + ".ZIP");
        }
        persist(year, stamp, size, series);
    }

    void persist(int year, long stamp, long size, Map<String, TreeMap<LocalDate, BigDecimal>> series) {
        if (series.isEmpty()) return;
        // Only new markers receive prices. Bound each batch independently of the archive size.
        Map<String,Long> inserted = new HashMap<>();
        jdbc.query("""
                INSERT INTO cotahist_imports(symbol,archive_year,archive_stamp,archive_size)
                SELECT s,?,?,? FROM unnest(?::text[]) AS s ORDER BY s
                ON CONFLICT (symbol,archive_year,archive_stamp,archive_size) DO NOTHING RETURNING symbol,id
                """, ps -> {
            ps.setInt(1, year);
            ps.setLong(2, stamp);
            ps.setLong(3, size);
            ps.setArray(4, ps.getConnection().createArrayOf("text", series.keySet().toArray()));
        }, rs -> { inserted.put(rs.getString(1), rs.getLong(2)); });
        var rows = new ArrayList<Object[]>(500);
        String sql = "INSERT INTO cotahist_quotes(import_id,quote_date,close_price) VALUES (?,?,?)";
        inserted.forEach((symbol,id) -> series.get(symbol).forEach((date,price) -> {
            rows.add(new Object[]{id,java.sql.Date.valueOf(date),price});
            if (rows.size() == 500) {
                jdbc.batchUpdate(sql, rows);
                rows.clear();
            }
        }));
        if (!rows.isEmpty()) jdbc.batchUpdate(sql, rows);
    }
}
