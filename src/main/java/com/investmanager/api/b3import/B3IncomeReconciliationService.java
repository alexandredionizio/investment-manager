package com.investmanager.api.b3import;

import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** IM-054: correspondência de ativos e suspeitas de repetição, SEM GRAVAÇÃO. */
@Service
public class B3IncomeReconciliationService {
    private final B3IncomePreviewService previews;
    private final PortfolioRepository portfolios;
    private final AssetRepository assets;
    private final IncomeRepository incomes;
    private final B3IncomeForecastMatcher forecasts;

    public B3IncomeReconciliationService(B3IncomePreviewService previews, PortfolioRepository portfolios,
                                         AssetRepository assets, IncomeRepository incomes, B3IncomeForecastMatcher forecasts) {
        this.previews = previews;
        this.portfolios = portfolios;
        this.assets = assets;
        this.incomes = incomes;
        this.forecasts = forecasts;
    }

    @Transactional(readOnly = true)
    public B3IncomeReconciliationResponse reconcile(MultipartFile file, Long portfolioId, Long userId) {
        return reconcile(file, portfolioId, userId, Map.of());
    }

    @Transactional(readOnly = true)
    public B3IncomeReconciliationResponse reconcile(MultipartFile file, Long portfolioId, Long userId,
                                                      Map<Integer,String> choices) {
        if (portfolioId == null || userId == null || portfolios.findByIdAndUserId(portfolioId, userId).isEmpty())
            throw new IllegalArgumentException("Carteira não encontrada ou não pertence ao usuário autenticado.");
        var preview = previews.preview(file);
        var identities = B3IncomeClassification.identities(assets, preview.rows().stream().map(B3IncomePreviewRow::product));
        var existing = incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolioId).stream()
                .collect(Collectors.groupingBy(i -> i.getAsset().getId()));
        var pending = forecasts.pending(portfolioId);
        var groups = new java.util.HashMap<PaymentGroup,List<B3IncomePreviewRow>>();
        for (var row : preview.rows()) {
            var ticker = B3IncomeClassification.ticker(row.product());
            var matches = ticker == null ? List.<AssetRepository.IncomeIdentity>of() : identities.getOrDefault(ticker, List.of());
            if (matches.size() == 1 && valid(row))
                groups.computeIfAbsent(key(row, matches.getFirst().getAssetId()), ignored -> new ArrayList<>()).add(row);
        }
        var rows = new ArrayList<B3IncomeReconciliationResponse.Row>();
        int identified = 0, blocked = 0;
        for (var row : preview.rows()) {
            String ticker = B3IncomeClassification.ticker(row.product());
            var matches = ticker == null ? List.<AssetRepository.IncomeIdentity>of() : identities.getOrDefault(ticker, List.of());
            var asset = matches.size() == 1 ? matches.getFirst() : null;
            String status = "BLOCKED";
            List<String> messages = new ArrayList<>(row.errors());
            var forecast = B3IncomeForecastMatcher.Match.none();
            var decision = new B3IncomeClassification("REVIEW", null, "Confirme o instrumento e os dados do extrato.");
            if (asset == null) {
                messages.add(ticker == null ? "Produto sem ticker inequívoco." :
                        matches.isEmpty() ? "Ativo não cadastrado: " + ticker : "Ticker ambíguo: " + ticker);
            } else if (valid(row)) {
                identified++;
                long id = asset.getAssetId();
                if (!ticker.equals(asset.getTicker())) messages.add("Código histórico vinculado a " + asset.getTicker() + ".");
                decision = B3IncomeClassification.decide(asset.getAssetClass(),
                        B3IncomeClassification.movement(row.movement()), choices.get(row.excelRow()));
                boolean suspected = existing.getOrDefault(id,List.of()).stream().anyMatch(i -> samePayment(i,row));
                var similar = groups.get(key(row,id)).stream().filter(other -> other.excelRow()!=row.excelRow()
                        && other.creditedAmount().subtract(row.creditedAmount()).abs().compareTo(CENT)<=0)
                        .limit(10).map(other -> Integer.toString(other.excelRow())).toList();
                if (!similar.isEmpty()) messages.add("Possível duplicidade com "
                        + (similar.size() == 1 ? "a linha " : "as linhas ") + String.join(", ",similar) + ".");
                if (suspected || !similar.isEmpty()) {
                    status = "POSSIBLE_DUPLICATE";
                    messages.add("Pagamento semelhante no histórico ou no arquivo, mesmo que o tipo seja diferente.");
                } else if (decision.type() != null) {
                    var key = new B3IncomeForecastMatcher.Key(id,decision.type(),row.paymentDate(),row.quantity());
                    forecast = B3IncomeForecastMatcher.match(pending.getOrDefault(key,List.of()),row.creditedAmount(),row.institution());
                    status = "READY";
                    switch (forecast.status()) {
                        case "EXACT" -> messages.add("Previsão correspondente será baixada após a confirmação.");
                        case "DIFFERENT_AMOUNT" -> {
                            status = "REVIEW_AMOUNT";
                            messages.add("Valor previsto diferente. Confira e autorize a diferença.");
                        }
                        case "AMBIGUOUS" -> {
                            status = "BLOCKED";
                            messages.add("Previsão ambígua ou instituição divergente.");
                        }
                        default -> messages.add("Confira o valor efetivamente recebido.");
                    }
                }
                if (row.unitPrice() != null && row.quantity().multiply(row.unitPrice())
                        .subtract(row.creditedAmount()).abs().compareTo(new BigDecimal("0.02")) > 0)
                    messages.add("Valor creditado diferente do bruto calculado. Preservar o líquido recebido.");
            }
            if ("BLOCKED".equals(status)) blocked++;
            rows.add(new B3IncomeReconciliationResponse.Row(row.excelRow(),ticker,asset == null ? null : asset.getAssetId(),
                    status,List.copyOf(messages),forecast.expectedId(),forecast.expectedAmount(),
                    asset == null ? null : asset.getAssetClass(),decision.status(),decision.type(),decision.reason(),
                    asset != null && B3IncomeClassification.isUnit(asset.getAssetClass(), asset.getAssetName()),
                    row.creditedAmount() == null ? null : row.creditedAmount().toPlainString()));
        }
        return new B3IncomeReconciliationResponse(portfolioId,rows.size(),identified,rows.size()-blocked,blocked,List.copyOf(rows));
    }

    private static final BigDecimal CENT = new BigDecimal("0.01");
    private record PaymentGroup(long asset, LocalDate date, BigDecimal quantity) {}
    private static PaymentGroup key(B3IncomePreviewRow row, long asset) {
        return new PaymentGroup(asset,row.paymentDate(),row.quantity().stripTrailingZeros());
    }
    private static boolean valid(B3IncomePreviewRow row) {
        return row.errors().isEmpty() && row.paymentDate()!=null && row.quantity()!=null && row.creditedAmount()!=null;
    }

    static boolean samePayment(Income existing, B3IncomePreviewRow row) {
        if (existing.getPaymentDate() == null || existing.getType() == null ||
                existing.getAmountPerUnit() == null || existing.getQuantity() == null) return false;
        return existing.getPaymentDate().equals(row.paymentDate())
                && existing.getQuantity().compareTo(row.quantity()) == 0
                && (existing.getTotalAmount() == null
                        ? existing.getAmountPerUnit().multiply(existing.getQuantity()) : existing.getTotalAmount())
                   .subtract(row.creditedAmount()).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }
}
