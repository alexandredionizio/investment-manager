package com.investmanager.api.b3import;

import com.investmanager.api.b3import.B3ImportRejectionAuditService.RejectedAttempt;
import com.investmanager.api.b3import.B3ImportRejectionAuditService.RejectedRow;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** No execution identifier in the spreadsheet. Never pair candidates by ticker or row order alone. */
@Service
public class B3PendingService {
    public record Selection(List<Integer> lines, String fingerprint, boolean confirmed) {}
    public record Review(List<B3PreviewRow> eligible, List<B3PartialImportSelection.Excluded> blocked,
                         String fingerprint) {}
    record Plan(B3PreviewResponse source, B3MatchResponse matches, Review review) {}
    private record Key(Long asset, Long broker, LocalDate day, String type, BigDecimal quantity, BigDecimal price) {
        Key {
            quantity = quantity.stripTrailingZeros();
            price = price.stripTrailingZeros();
        }
    }
    private record Line(RejectedAttempt attempt, RejectedRow row) {}
    private record Origin(String file, int line) {}
    private record Trade(long id, OffsetDateTime imported, boolean reversed, String ticker) {}
    private record Index(Map<Line, Key> keys, Map<Key, Set<Origin>> origins, Map<Key, List<Trade>> trades) {
        boolean ambiguous(Key key) {
            // A manual trade without custody data cannot establish which broker executed it.
            var unspecified = new Key(key.asset(), null, key.day(), key.type(), key.quantity(), key.price());
            return origins.get(key).size() != 1 || trades.containsKey(unspecified);
        }
    }

    private final JdbcTemplate jdbc;
    private final B3ImportRejectionAuditService audit;
    private final B3MatchingService matching;
    private final B3ReconciliationService reconciliation;
    private final B3AutomaticRegistrationService registrations;

    public B3PendingService(JdbcTemplate jdbc, B3ImportRejectionAuditService audit, B3MatchingService matching,
                            B3ReconciliationService reconciliation, B3AutomaticRegistrationService registrations) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.matching = matching;
        this.reconciliation = reconciliation;
        this.registrations = registrations;
    }

    private List<RejectedAttempt> owned(Long portfolio, Long user, boolean lock) {
        var sql = "SELECT id FROM portfolios WHERE id=? AND user_id=?" + (lock ? " FOR UPDATE" : "");
        if (jdbc.queryForList(sql, Long.class, portfolio, user).isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Carteira não encontrada.");
        return audit.find(portfolio, user);
    }

    private RejectedAttempt attempt(List<RejectedAttempt> all, long id) {
        return all.stream().filter(a -> a.id() == id).findFirst().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Tentativa não encontrada."));
    }

    @Transactional
    public int restore(Long portfolio, Long user, long id, MultipartFile file) {
        var original = attempt(owned(portfolio, user, true), id);
        try {
            audit.restore(original, file);
        } catch (IllegalArgumentException invalid) {
            throw conflict(invalid.getMessage());
        }
        return synchronize(portfolio, user);
    }

    private B3PreviewResponse selection(RejectedAttempt attempt, Selection request) {
        if (request == null || request.lines() == null || request.lines().isEmpty()
                || request.lines().size() > B3SpreadsheetPreviewService.MAX_ROWS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione as linhas da tentativa.");
        Set<Integer> lines = new HashSet<>(request.lines());
        var rows = attempt.rows().stream().filter(r -> lines.contains(r.excelRow())
                && "OPEN".equals(r.resolutionStatus()) && r.trade() != null).map(RejectedRow::trade).toList();
        if (rows.size() != request.lines().size())
            throw conflict("Seleção inválida, sem dados de origem ou já resolvida. Atualize as pendências.");
        int valid = (int) rows.stream().filter(B3PreviewRow::valid).count();
        return new B3PreviewResponse(attempt.fileName(), rows.size(), valid, rows.size() - valid, rows);
    }

    // Registration keeps the original five-symbol limit and makes remote calls outside transactions.
    public B3AutomaticRegistrationService.Result register(Long portfolio, Long user, long id, Selection request, int offset) {
        var source = selection(attempt(owned(portfolio, user, false), id), request);
        if (!request.confirmed() || !source.rows().stream().allMatch(B3PartialImportSelection::validTrade))
            throw conflict("Confirme somente cadastros de linhas válidas.");
        return registrations.prepareRows(source, offset);
    }

    @Transactional(readOnly = true)
    public Review preview(Long portfolio, Long user, long id, Selection request) {
        return prepare(portfolio, user, id, request).review();
    }

    Plan prepare(Long portfolio, Long user, long id, Selection request) {
        var all = owned(portfolio, user, false);
        var original = attempt(all, id);
        var source = selection(original, request);
        var matches = matching.matchRows(source);
        var checked = reconciliation.reconcileRows(source, matches, portfolio, user);
        var index = index(all, portfolio, user);
        Map<Integer, String> conflicts = new HashMap<>();
        index.keys().forEach((line, key) -> {
            if (line.attempt().id() != id) return;
            if (index.ambiguous(key))
                conflicts.put(line.row().excelRow(), "Há linhas equivalentes. Confira as execuções antes de importar.");
            else if (index.trades().containsKey(key))
                conflicts.put(line.row().excelRow(), "Negociação existente ou estornada. Confira os lotes.");
        });
        var rows = checked.rows().stream().map(r -> !conflicts.containsKey(r.excelRow()) ? r :
                new B3ReconciliationResponse.Row(r.excelRow(), r.tradeDate(), r.ticker(), r.institution(),
                        r.movementType(), r.assetId(), r.brokerId(), r.quantity(), r.unitPrice(),
                        "REVIEW", List.of(conflicts.get(r.excelRow())))).toList();
        var result = B3PartialImportSelection.evaluateRows(source, rows);
        var ready = new B3PreviewResponse(source.fileName(), result.accepted().size(), result.accepted().size(),
                0, result.accepted());
        var byLine = matches.rows().stream().collect(Collectors.toMap(B3MatchResponse.Row::excelRow, Function.identity()));
        var accepted = ready.rows().stream().map(row -> byLine.get(row.excelRow())).toList();
        String hash = portfolio + ":" + id + ":" + B3ImportCommitService.fingerprint(ready, byLine);
        return new Plan(ready, new B3MatchResponse(source.fileName(), accepted.size(), accepted.size(), 0, 0, accepted),
                new Review(ready.rows(), result.excluded(), hash));
    }

    private Index index(List<RejectedAttempt> attempts, Long portfolio, Long user) {
        var lines = new ArrayList<Line>();
        for (var attempt : attempts) for (var r : attempt.rows())
            if (r.trade() != null && B3PartialImportSelection.validTrade(r.trade())) lines.add(new Line(attempt, r));
        Map<Line, Key> keys = new LinkedHashMap<>();
        Map<Key, Set<Origin>> origins = new HashMap<>();
        Map<Key, List<Trade>> trades = new HashMap<>();
        if (lines.stream().noneMatch(l -> "OPEN".equals(l.row().resolutionStatus())))
            return new Index(keys, origins, trades);
        var source = lines.stream().map(l -> l.row().trade()).toList();
        var links = matching.matchRows(new B3PreviewResponse("", source.size(), source.size(), 0, source)).rows();
        for (int i = 0; i < lines.size(); i++) {
            var link = links.get(i);
            if (link.assetId() == null || link.brokerId() == null) continue;
            var line = lines.get(i);
            var row = line.row().trade();
            var key = new Key(link.assetId(), link.brokerId(), row.tradeDate(),
                    "Compra".equalsIgnoreCase(row.movementType()) ? "BUY" : "SELL", row.quantity(), row.unitPrice());
            var file = Objects.requireNonNullElse(line.attempt().sourceHash(), "attempt:" + line.attempt().id());
            origins.computeIfAbsent(key, ignored -> new HashSet<>()).add(new Origin(file, row.excelRow()));
            if ("OPEN".equals(line.row().resolutionStatus())) keys.put(line, key);
        }
        // Include manual and reversed trades in the ambiguity check, never as positive evidence.
        jdbc.query("""
                SELECT t.id,t.asset_id,t.broker_id,t.transaction_date,t.type,t.quantity,t.unit_price,
                       t.reversed_at,t.recorded_ticker,b.imported_at
                  FROM transactions t
                  LEFT JOIN b3_import_batch_rows r ON r.transaction_id=t.id
                  LEFT JOIN b3_import_batches b ON b.id=r.batch_id AND b.portfolio_id=t.portfolio_id AND b.user_id=?
                 WHERE t.portfolio_id=?
                """, rs -> {
            var key = new Key(rs.getLong("asset_id"), rs.getObject("broker_id", Long.class),
                    rs.getObject("transaction_date", LocalDate.class), rs.getString("type"),
                    rs.getBigDecimal("quantity"), rs.getBigDecimal("unit_price"));
            trades.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Trade(rs.getLong("id"),
                    rs.getObject("imported_at", OffsetDateTime.class), rs.getObject("reversed_at") != null,
                    rs.getString("recorded_ticker")));
        }, user, portfolio);
        return new Index(keys, origins, trades);
    }

    @Transactional
    public int synchronize(Long portfolio, Long user) {
        return resolve(portfolio, user, null, null, "Conciliação automática com negociação de lote B3 posterior.");
    }

    @Transactional
    public void resolveOne(Long portfolio, Long user, long attempt, int row, String note) {
        if (resolve(portfolio, user, attempt, Set.of(row), note) != 1)
            throw conflict("Sem correspondência única em lote posterior. A linha continua pendente.");
    }

    int resolve(Long portfolio, Long user, Long attempt, Set<Integer> selected, String note) {
        var index = index(owned(portfolio, user, true), portfolio, user);
        int count = 0;
        for (var entry : index.keys().entrySet()) {
            var line = entry.getKey();
            var key = entry.getValue();
            if (attempt != null && (line.attempt().id() != attempt || !selected.contains(line.row().excelRow()))) continue;
            var trades = index.trades().getOrDefault(key, List.of());
            if (index.ambiguous(key) || trades.size() != 1) continue;
            var trade = trades.getFirst();
            if (trade.reversed() || trade.imported() == null || !trade.imported().isAfter(line.attempt().rejectedAt())
                    || !line.row().trade().ticker().equalsIgnoreCase(trade.ticker())) continue;
            audit.resolveRow(line.attempt().id(), line.row().excelRow(), portfolio, user, note, trade.id());
            count++;
        }
        if (count > 0) audit.closeCompleted(portfolio, user);
        return count;
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
