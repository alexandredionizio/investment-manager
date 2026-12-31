package com.investmanager.api.transaction.service;

import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.transaction.TransactionType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import com.investmanager.api.valuation.FixedIncomeInfo;
import com.investmanager.api.valuation.ValuationContractService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class TransactionHistoryService {
    public record Filters(String search, TransactionType type, Long brokerId, LocalDate from, LocalDate to) {}
    // Decimal strings keep the full precision of quantities, prices and their product in the browser.
    public record Row(long id, LocalDate transactionDate, String assetTicker, String assetName,
                      String type, String brokerName, String quantity, String unitPrice, String total, boolean imported,
                      FixedIncomeInfo fixedIncome, Boolean fullRedemption) {}
    public record Page(List<Row> items, long total, int page, int size) {}

    private static final String COLUMNS = """
            SELECT t.id, t.asset_id, vc.terms_json, t.transaction_date, coalesce(t.recorded_ticker, a.ticker) AS ticker,
                   a.name AS asset_name, t.type, b.name AS broker_name, t.quantity, t.unit_price, lot.remaining,
                   EXISTS (SELECT 1 FROM b3_import_batch_rows r JOIN b3_import_batches batch ON batch.id=r.batch_id
                           WHERE r.transaction_id=t.id AND batch.portfolio_id=t.portfolio_id
                             AND batch.user_id=:owner) AS imported
            """;
    private static final String SOURCE = """
            FROM transactions t JOIN portfolios p ON p.id=t.portfolio_id
            JOIN assets a ON a.id=t.asset_id LEFT JOIN brokers b ON b.id=t.broker_id
            LEFT JOIN valuation_contracts vc ON a.type='FIXED_INCOME'
                AND vc.asset_id=t.asset_id AND vc.portfolio_id=t.portfolio_id
            """;
    // Classify each redemption at its ledger date, before filtering or paging the displayed history.
    private static final String BALANCES = """
            LEFT JOIN (
                SELECT h.id, sum(CASE WHEN h.type='BUY' THEN h.quantity ELSE -h.quantity END)
                    OVER (PARTITION BY h.asset_id ORDER BY h.transaction_date, h.id ROWS UNBOUNDED PRECEDING) AS remaining
                FROM transactions h JOIN assets instrument ON instrument.id=h.asset_id
                WHERE h.portfolio_id=:portfolio AND instrument.type='FIXED_INCOME' AND h.reversed_at IS NULL
            ) lot ON lot.id=t.id
            """;
    private static final String CONDITIONS = """
            WHERE t.portfolio_id=:portfolio AND p.user_id=:owner AND t.reversed_at IS NULL
            """;
    private final NamedParameterJdbcTemplate jdbc;
    private final ValuationContractService contracts;
    private final PortfolioRepository portfolios;

    public TransactionHistoryService(NamedParameterJdbcTemplate jdbc, PortfolioRepository portfolios,
                                     ValuationContractService contracts) {
        this.contracts = contracts;
        this.jdbc = jdbc;
        this.portfolios = portfolios;
    }

    public Page page(long portfolio, long user, Filters filters, int page, int size) {
        if (page < 1 || !Set.of(10, 20, 50, 100).contains(size))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Paginação inválida");
        Query query = authorizedQuery(portfolio, user, filters);
        long total = jdbc.queryForObject("SELECT count(*) " + SOURCE + query.conditions(), query.params(), Long.class);
        int current = (int) Math.min(page, Math.max(1, (total + size - 1) / size));
        query.params().addValue("size", size).addValue("offset", (current - 1L) * size);
        return new Page(rows(query, true), total, current, size);
    }

    public List<Row> export(long portfolio, long user, Filters filters) {
        return rows(authorizedQuery(portfolio, user, filters), false);
    }

    private record Query(String conditions, MapSqlParameterSource params) {}

    private Query authorizedQuery(long portfolio, long user, Filters f) {
        portfolios.findByIdAndUserId(portfolio, user).orElseThrow(() -> new PortfolioNotFoundException(portfolio));
        if (f.from() != null && f.to() != null && f.from().isAfter(f.to()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        if (f.type() == TransactionType.CORPORATE || f.search() != null && f.search().length() > 120)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Filtro inválido");
        var params = new MapSqlParameterSource("portfolio", portfolio).addValue("owner", user);
        String sql = CONDITIONS;
        if (f.search() != null && !f.search().isBlank()) {
            sql += """
                    AND (strpos(upper(coalesce(t.recorded_ticker, a.ticker)), upper(:term)) > 0
                         OR strpos(upper(a.ticker), upper(:term)) > 0 OR strpos(upper(a.name), upper(:term)) > 0
                         OR CASE WHEN vc.terms_json IS JSON OBJECT THEN
                              strpos(upper(concat_ws(' ', cast(vc.terms_json as json)->>'instrument',
                                    cast(vc.terms_json as json)->>'issuer', cast(vc.terms_json as json)->>'identifier')),
                                    upper(:term)) > 0 ELSE false END)
                    """;
            params.addValue("term", f.search().strip());
        }
        if (f.type() != null) {
            sql += " AND t.type=:type";
            params.addValue("type", f.type().name());
        }
        if (f.brokerId() != null) {
            sql += " AND t.broker_id=:broker";
            params.addValue("broker", f.brokerId());
        }
        if (f.from() != null) {
            sql += " AND t.transaction_date>=:fromDate";
            params.addValue("fromDate", f.from());
        }
        if (f.to() != null) {
            sql += " AND t.transaction_date<=:toDate";
            params.addValue("toDate", f.to());
        }
        return new Query(sql, params);
    }

    private List<Row> rows(Query query, boolean paginated) {
        String sql = COLUMNS + SOURCE + BALANCES + query.conditions() + " ORDER BY t.transaction_date DESC, t.id DESC"
                + (paginated ? " LIMIT :size OFFSET :offset" : "");
        var descriptions = new java.util.HashMap<Long, FixedIncomeInfo>();
        return jdbc.query(sql, query.params(), (rs, index) -> {
            String payload = rs.getString("terms_json");
            var info = payload == null ? null : descriptions.computeIfAbsent(rs.getLong("asset_id"),
                    id -> contracts.describeFixedIncome(payload));
            var quantity = rs.getBigDecimal("quantity");
            var price = rs.getBigDecimal("unit_price");
            var total = quantity.multiply(price);
            Boolean fullRedemption = null;
            if (info != null && "SELL".equals(rs.getString("type"))) {
                total = com.investmanager.api.valuation.FixedIncomeCalculator.money(total);
                var remaining = rs.getBigDecimal("remaining");
                if (remaining != null && remaining.signum() >= 0) fullRedemption = remaining.signum() == 0;
            }
            return new Row(rs.getLong("id"), rs.getObject("transaction_date", LocalDate.class),
                    rs.getString("ticker"), rs.getString("asset_name"), rs.getString("type"),
                    rs.getString("broker_name"), quantity.toPlainString(), price.toPlainString(),
                    total.toPlainString(), rs.getBoolean("imported"), info, fullRedemption);
        });
    }
}
