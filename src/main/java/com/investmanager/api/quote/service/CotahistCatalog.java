package com.investmanager.api.quote.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import static com.investmanager.api.quote.service.CotahistQuoteStore.Snapshot;

@Repository
class CotahistCatalog {
    private final JdbcTemplate db;
    private final CotahistQuoteStore store;
    private final CotahistArchiveService archive;
    private final CotahistCoverage coverage;

    CotahistCatalog(JdbcTemplate db, CotahistQuoteStore store, CotahistArchiveService archive,
                    CotahistCoverage coverage) {
        this.db = db;
        this.store = store;
        this.archive = archive;
        this.coverage = coverage;
    }

    record Version(int year, String key, String name, long size, String sha256, Instant importedAt,
                   boolean active, int assets, int quotes, CotahistCoverage.Summary coverage, boolean fileAvailable,
                   boolean legacy, String integrity) {
        Snapshot snapshot() { return new Snapshot(Long.parseLong(key.split("_")[0]), size, sha256); }
    }
    record Event(int year, String name, Instant date, String result, String reason, String code,
                 String severity, String key, String sha256, Integer affected, long actor) {}

    record Operation(UUID id, int year, String name, long actor, String key) {}

    List<Version> versions() {
        return db.query("""
                SELECT v.*, count(distinct i.symbol) FILTER (WHERE q.quote_date IS NOT NULL) AS assets, count(q.quote_date) AS quotes,
                  coalesce(v.sessions, array_agg(distinct q.quote_date) FILTER (WHERE q.quote_date IS NOT NULL),
                           ARRAY[]::date[]) AS days
                FROM cotahist_versions v LEFT JOIN cotahist_imports i USING (archive_year,archive_stamp,archive_size)
                LEFT JOIN cotahist_quotes q ON q.import_id=i.id
                GROUP BY v.archive_year,v.archive_stamp,v.archive_size
                ORDER BY v.archive_year DESC, v.active DESC, v.imported_at DESC
                """, (rs, n) -> {
            int year = rs.getInt("archive_year");
            long stamp = rs.getLong("archive_stamp"), size = rs.getLong("archive_size");
            String hash = rs.getString("sha256");
            var days = new TreeSet<LocalDate>();
            for (var date : (java.sql.Date[])rs.getArray("days").getArray()) days.add(date.toLocalDate());
            var path = hash == null ? archive.archivePath(year) : archive.managedDirectory().resolve(hash + ".zip");
            boolean available = false, wrongSize = false;
            try {
                if (path != null && Files.isRegularFile(path)) {
                    wrongSize = hash != null && Files.size(path) != size;
                    available = hash != null || Files.size(path) == size && Files.getLastModifiedTime(path).toMillis() == stamp;
                }
            } catch (java.io.IOException ignored) { /* persisted series remain readable */ }
            return new Version(year, stamp + "_" + size, rs.getString("filename"), size, hash,
                    rs.getTimestamp("imported_at").toInstant(), rs.getBoolean("active"), rs.getInt("assets"),
                    rs.getInt("quotes"), coverage.summary(year, days), available, stamp >= 0,
                    wrongSize || "MISMATCH".equals(rs.getString("integrity")) ? "Divergência"
                            : !available ? "Arquivo indisponível"
                            : hash == null ? "Integridade pendente" : "Integridade confirmada");
        });
    }

    static final String EXTERNAL_CHECK = "Verificação de cópia externa";

    List<Event> history() {
        return events("SELECT * FROM cotahist_activity ORDER BY id DESC LIMIT 100");
    }

    List<Event> lastCopies() {
        return events("""
                SELECT DISTINCT ON (e.archive_year, e.version_key) e.*
                FROM cotahist_activity e JOIN cotahist_activity start ON start.operation_id=e.operation_id
                WHERE e.terminal AND start.code='STARTED' AND start.result=?
                ORDER BY e.archive_year, e.version_key, e.id DESC
                """, EXTERNAL_CHECK);
    }

    private List<Event> events(String query, Object... args) {
        return db.query(query, (rs, n) -> new Event(rs.getInt("archive_year"), rs.getString("filename"),
                rs.getTimestamp("occurred_at").toInstant(), rs.getString("result"), rs.getString("reason"),
                rs.getString("code"), rs.getString("severity"), rs.getString("version_key"), rs.getString("sha256"),
                rs.getObject("affected", Integer.class), rs.getLong("actor")), args);
    }

    void audit(Operation op, String hash, String result, String reason, String code,
               String severity, Integer affected, boolean terminal) {
        db.update("""
                INSERT INTO cotahist_activity(archive_year,filename,sha256,actor,result,reason,
                    operation_id,version_key,code,severity,affected,terminal)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, op.year(), op.name(), hash, op.actor(), result, reason, op.id(), op.key(),
                code, severity, affected, terminal);
    }

    // Only this process owns the configured volume. An outcome committed with activation closes the journal.
    List<Operation> unfinished() {
        return db.query("""
                SELECT DISTINCT ON (operation_id) operation_id,archive_year,filename,actor,version_key
                FROM cotahist_activity a WHERE terminal=false AND NOT EXISTS
                  (SELECT 1 FROM cotahist_activity b WHERE b.operation_id=a.operation_id AND b.terminal)
                ORDER BY operation_id,id DESC
                """, (rs,n) -> new Operation(rs.getObject(1, UUID.class),rs.getInt(2),rs.getString(3),
                rs.getLong(4),rs.getString(5)));
    }

    private void lock(int year) {
        db.queryForObject("select pg_advisory_xact_lock(70070, ?)", (rs, n) -> rs.getString(1), year);
    }

    CotahistValidator.Data stored(int year, Snapshot version) {
        var symbols = new TreeSet<>(db.queryForList("""
                SELECT symbol FROM cotahist_imports WHERE archive_year=? AND archive_stamp=? AND archive_size=?
                """, String.class, year, version.stamp(), version.size()));
        return read(year, version, symbols);
    }

    @Transactional
    public void verify(Operation op, Snapshot target, CotahistValidator.Data checked, String hash, boolean matches) {
        lock(op.year());
        if (!checked.equals(stored(op.year(), target))) throw new IllegalStateException();
        int n = db.update("""
                UPDATE cotahist_versions SET integrity=?, sha256=coalesce(sha256,?)
                WHERE archive_year=? AND archive_stamp=? AND archive_size=? AND sha256 IS NOT DISTINCT FROM ?::varchar
                """, matches ? "VERIFIED" : "MISMATCH", matches ? hash : null,
                op.year(), target.stamp(), target.size(), target.hash());
        if (n != 1) throw new IllegalStateException();
        audit(op, hash, matches ? "Integridade confirmada" : "Divergência",
                matches ? "Arquivo e séries conferidos." : "O arquivo armazenado diverge da versão selecionada.",
                matches ? "VERIFIED" : "MISMATCH", matches ? "INFO" : "WARNING",
                checked.prices().values().stream().mapToInt(Map::size).sum(), true);
    }

    Set<String> instruments(int year) {
        return new TreeSet<>(db.queryForList("""
                SELECT symbol FROM cotahist_imports WHERE archive_year=?
                UNION SELECT upper(trim(a.ticker)) FROM transactions t JOIN assets a ON a.id=t.asset_id
                WHERE t.reversed_at IS NULL AND a.type IN ('STOCK','FII','ETF') AND upper(trim(a.exchange))='B3'
                """, String.class, year));
    }

    Snapshot active(int year) { return store.active(year).orElse(null); }

    CotahistValidator.Data read(int year, Snapshot snapshot, Set<String> symbols) {
        var data = new CotahistValidator.Data(new TreeMap<>(), new TreeSet<>(), List.of());
        if (snapshot != null) {
            store.find(symbols, year, snapshot.stamp(), snapshot.size())
                    .forEach((s, v) -> data.prices().put(s, v.prices()));
            data.days().addAll(store.observed(year, snapshot));
        }
        return data;
    }

    @Transactional(timeout = 90)
    public void activate(Operation op, Snapshot base, Snapshot target,
                         Set<String> symbols, CotahistValidator.Data previous, CotahistValidator.Data data,
                         boolean restore) {
        int year = op.year();
        lock(year);
        if (!Objects.equals(base, active(year)) || !symbols.equals(instruments(year))
                || !previous.equals(read(year, base, symbols))
                || restore && !data.equals(read(year, target, symbols)))
            throw new IllegalStateException("Prévia desatualizada.");
        db.update("UPDATE cotahist_versions SET active=false WHERE archive_year=? AND active", year);
        if (restore) {
            int changed = db.update("""
                    UPDATE cotahist_versions SET active=true
                    WHERE archive_year=? AND archive_stamp=? AND archive_size=?
                    """, year, target.stamp(), target.size());
            if (changed != 1) throw new IllegalStateException();
        } else {
            long stamp = Objects.requireNonNull(db.queryForObject("SELECT nextval('cotahist_managed_stamp')", Long.class));
            db.update("""
                    INSERT INTO cotahist_versions(archive_year,archive_stamp,archive_size,filename,sha256,
                        imported_by,active,sessions) VALUES (?,?,?,?,?,?,true,?::date[])
                    """, year, stamp, target.size(), op.name(), target.hash(), op.actor(),
                    "{" + String.join(",", data.days().stream().map(LocalDate::toString).toList()) + "}");
            store.persist(year, stamp, target.size(), data.prices());
        }
        audit(op, target.hash(), restore ? "Restaurada" : "Importada", "Versão ativa atualizada.",
                restore ? "RESTORED" : "IMPORTED", "INFO",
                data.prices().values().stream().mapToInt(Map::size).sum(), true);
    }
}
