package com.investmanager.api.b3import;

import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.IncomeType;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.transaction.concurrency.PortfolioAssetLockManager;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** IM-054: somente linhas expressamente selecionadas e validadas; lote atômico. */
@Service
public class B3IncomeCommitService {
    private final B3IncomePreviewService previewService;
    private final B3IncomeReconciliationService reconciliationService;
    private final PortfolioRepository portfolios;
    private final AssetRepository assets;
    private final IncomeRepository incomes;
    private final PortfolioAssetLockManager locks;
    private final B3IncomeForecastMatcher forecasts;
    private final JdbcTemplate jdbc;

    public B3IncomeCommitService(B3IncomePreviewService previewService,
            B3IncomeReconciliationService reconciliationService, PortfolioRepository portfolios,
            AssetRepository assets, IncomeRepository incomes,
            PortfolioAssetLockManager locks, B3IncomeForecastMatcher forecasts, JdbcTemplate jdbc) {
        this.previewService = previewService;
        this.reconciliationService = reconciliationService;
        this.portfolios = portfolios;
        this.assets = assets;
        this.incomes = incomes;
        this.locks = locks;
        this.forecasts = forecasts;
        this.jdbc = jdbc;
    }

    @Transactional
    public B3IncomeCommitResponse commit(MultipartFile file, Long portfolioId, Long userId,
                                         B3IncomeCommitRequest request) {
        if (request == null || !request.confirmed()) fail("Confirmação explícita obrigatória.");
        if (request.entries() == null || request.entries().isEmpty() || request.entries().size() > 1000)
            fail("Selecione entre 1 e 1000 proventos para importar.");
        var portfolio = portfolios.findByIdAndUserId(portfolioId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Carteira não encontrada."));
        // Same portfolio advisory lock as expected-income import prevents concurrent cross-import races.
        jdbc.queryForObject("select pg_advisory_xact_lock(?)", (rs, n) -> rs.getString(1), portfolioId);
        var preview = previewService.preview(file);
        var choices = new java.util.HashMap<Integer,String>();
        for (var e : request.entries()) {
            if (e != null && e.reviewedType() != null) choices.put(e.excelRow(), e.reviewedType());
        }
        var reconciliation = choices.isEmpty() ? reconciliationService.reconcile(file, portfolioId, userId)
                : reconciliationService.reconcile(file, portfolioId, userId, choices);
        Map<Integer, B3IncomePreviewRow> byLine = preview.rows().stream()
                .collect(Collectors.toMap(B3IncomePreviewRow::excelRow, Function.identity()));
        Map<Integer, B3IncomeReconciliationResponse.Row> resolved = reconciliation.rows().stream()
                .collect(Collectors.toMap(B3IncomeReconciliationResponse.Row::excelRow, Function.identity()));
        Set<Integer> seenLines = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        var created = new ArrayList<Long>();
        var ids = request.entries().stream().filter(java.util.Objects::nonNull).map(e -> resolved.get(e.excelRow()))
                .filter(java.util.Objects::nonNull).map(B3IncomeReconciliationResponse.Row::assetId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toCollection(java.util.TreeSet::new));
        ids.forEach(id -> locks.acquire(portfolioId, id));
        var instruments = assets.findAllById(ids).stream()
                .collect(Collectors.toMap(com.investmanager.api.asset.Asset::getId, Function.identity()));
        var duplicates = incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolioId).stream()
                .collect(Collectors.groupingBy(i -> i.getAsset().getId()));
        var pending = forecasts.pending(portfolioId);
        BigDecimal credited = BigDecimal.ZERO;
        for (var entry : request.entries()) {
            if (entry == null || !seenLines.add(entry.excelRow())) fail("Linha repetida na confirmação.");
            var row = byLine.get(entry.excelRow());
            var match = resolved.get(entry.excelRow());
            if (row == null || match == null || match.assetId() == null
                    || !("READY".equals(match.status()) || "REVIEW_AMOUNT".equals(match.status()))
                    || !row.errors().isEmpty())
                fail("Linha " + entry.excelRow() + " não está liberada para confirmação.");
            if (row.paymentDate() == null || row.quantity() == null || row.creditedAmount() == null)
                fail("Valores ausentes.");
            var asset = instruments.get(match.assetId());
            if (asset == null) fail("Ativo indisponível.");
            var decision = B3IncomeClassification.decide(asset.getType().name(),
                    B3IncomeClassification.movement(row.movement()), entry.reviewedType());
            if (decision.type() == null || match.suggestedType() != null && !decision.type().equals(match.suggestedType()))
                fail("Classificação inválida na linha " + entry.excelRow());
            var type = IncomeType.valueOf(decision.type());
            boolean existingPayment = duplicates.getOrDefault(asset.getId(), List.of()).stream()
                    .anyMatch(previous -> B3IncomeReconciliationService.samePayment(previous,row));
            if (existingPayment) fail("Possível pagamento já registrado na linha " + entry.excelRow());
            var forecastKey = new B3IncomeForecastMatcher.Key(asset.getId(), type.name(), row.paymentDate(), row.quantity());
            var forecast = B3IncomeForecastMatcher.match(pending.getOrDefault(forecastKey,List.of()),
                    row.creditedAmount(),row.institution());
            if ("AMBIGUOUS".equals(forecast.status()))
                fail("Previsão ambígua: revise a linha " + entry.excelRow());
            boolean differing = "DIFFERENT_AMOUNT".equals(forecast.status());
            if (differing != entry.confirmAmountDifference())
                fail("A autorização de diferença de valor não corresponde à linha " + entry.excelRow());
            var key = fingerprint(portfolioId, asset.getId(), row);
            if (!seenKeys.add(key)) fail("Pagamento repetido dentro do arquivo: linha " + entry.excelRow());
            var netUnit = row.creditedAmount().divide(row.quantity(), 8, RoundingMode.HALF_UP);
            if (netUnit.signum() <= 0) fail("Valor unitário líquido não representável.");
            var income = Income.fromB3Receipt(portfolio, asset, type, netUnit, row.quantity(),
                    row.paymentDate(), row.creditedAmount(), key);
            Long incomeId = incomes.saveAndFlush(income).getId();
            jdbc.update("""
                    INSERT INTO b3_income_classification(income_id,actor,excel_row,movement,recorded_ticker,
                        asset_class,selected_type,reviewed) VALUES (?,?,?,?,?,?,?,?)
                    """, incomeId,userId,row.excelRow(),row.movement(),match.ticker(),asset.getType().name(),
                    type.name(),entry.reviewedType()!=null);
            if (forecast.expectedId() != null) {
                int settled = jdbc.update("""
                    update b3_expected_incomes set matched_income_id = ?, matched_at = now()
                    where id = ? and portfolio_id = ? and matched_income_id is null
                    """, incomeId, forecast.expectedId(), portfolioId);
                if (settled != 1) fail("Previsão alterada durante a confirmação; lote cancelado.");
            }
            created.add(incomeId);
            credited = credited.add(row.creditedAmount());
        }
        return new B3IncomeCommitResponse(created.size(), credited, List.copyOf(created));
    }

    private static void fail(String message) { throw new ResponseStatusException(HttpStatus.CONFLICT, message); }

    private static String fingerprint(Long portfolioId, Long assetId, B3IncomePreviewRow row) {
        String institution = Normalizer.normalize(row.institution(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").trim().toUpperCase(Locale.ROOT);
        String payload = portfolioId + "|" + assetId + "|"
                + row.paymentDate() + "|" + row.quantity().stripTrailingZeros().toPlainString()
                + "|" + row.creditedAmount().stripTrailingZeros().toPlainString() + "|" + institution;
        try {
            var digester = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digester.digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
