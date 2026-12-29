package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.asset.AssetType;
import java.util.ArrayList;
import com.investmanager.api.portfoliohistory.service.HistoricalAvailability.Interruption;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryDateRange;
import java.util.List;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/v1/portfolios/{portfolioId}/returns")
@Tag(
        name = "Portfolio Returns",
        description = "Endpoints for retrieving weighted portfolio returns"
)
public class PortfolioReturnController {

    private final PortfolioReturnService portfolioReturnService;

    public PortfolioReturnController(
            PortfolioReturnService portfolioReturnService) {

        this.portfolioReturnService =
                portfolioReturnService;
    }

    @Operation(
            summary = "Get portfolio returns",
            description = "Calculates weighted portfolio returns neutralizing purchases and sales while considering incomes"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Portfolio returns retrieved successfully"
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "Invalid return period or dates"
            ),
            @ApiResponse(
                    responseCode = "401",
                    description = "User not authenticated"
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "Portfolio not found"
            )
    })
    @GetMapping
    public ResponseEntity<PortfolioReturnResponse> findReturns(
            @PathVariable Long portfolioId,
            @RequestParam PortfolioHistoryPeriod period,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate startDate,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate endDate,
            Authentication authentication) {

        Long userId =
                Long.valueOf(
                        authentication.getName()
                );

        LocalDate referenceEndDate =
                period == PortfolioHistoryPeriod.CUSTOM
                        ? null
                        : LocalDate.now();

        return ResponseEntity.ok(
                portfolioReturnService.getReturns(
                        portfolioId,
                        userId,
                        period,
                        startDate,
                        endDate,
                        referenceEndDate
                )
        );
    }

    @GetMapping("/by-class")
    public ResponseEntity<List<ClassReturnResponse>> returnsByClass(
            @PathVariable Long portfolioId, @RequestParam PortfolioHistoryPeriod period, Authentication authentication) {
        var batch = portfolioReturnService.breakdown(portfolioId, Long.valueOf(authentication.getName()), period, null);
        var result = new ArrayList<ClassReturnResponse>();
        for (AssetType type : AssetType.values()) {
            var assets = batch.assetIds(type).stream().map(id -> assetResult(batch, id)).toList();
            if (assets.size() == 1 && !batch.hasPaymentsWithoutTrades(type)) {
                var only = assets.getFirst();
                result.add(new ClassReturnResponse(type, only.status(), only.totalReturn(), only.startDate(),
                        only.endDate(), only.reason(), only.requested(), only.interruption(), assets));
                continue;
            }
            var value = evaluate(batch, () -> batch.forClass(type));
            result.add(new ClassReturnResponse(type, value.status(), value.totalReturn(), value.startDate(),
                    value.endDate(), value.reason(), batch.requestedRange(), value.interruption(), assets));
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/by-asset/{assetId}")
    public ResponseEntity<AssetReturnResponse> returnsByAsset(
            @PathVariable Long portfolioId, @PathVariable Long assetId,
            @RequestParam PortfolioHistoryPeriod period, Authentication authentication) {
        var batch = portfolioReturnService.breakdown(portfolioId, Long.valueOf(authentication.getName()), period, assetId);
        return ResponseEntity.ok(assetResult(batch, assetId));
    }

    private AssetReturnResponse assetResult(PortfolioReturnBreakdown batch, Long id) {
        var value = evaluate(batch, () -> batch.forAsset(id));
        return new AssetReturnResponse(id, value.status(), value.totalReturn(), value.startDate(),
                value.endDate(), value.reason(), batch.requestedRange(), value.interruption());
    }

    private record Result(String status, java.math.BigDecimal totalReturn, LocalDate startDate, LocalDate endDate,
                          String reason, Interruption interruption) {
        Result(String status, java.math.BigDecimal rate, LocalDate start, LocalDate end, String reason) {
            this(status, rate, start, end, reason, null);
        }
    }

    private Result evaluate(PortfolioReturnBreakdown batch, java.util.function.Supplier<PortfolioReturnResponse> calculation) {
        var range = batch.requestedRange();
        var start = range == null ? null : range.startDate();
        var end = range == null ? null : range.endDate();
        try {
            var value = calculation.get();
            if (value == null) return new Result("UNAVAILABLE", null, start, end, "Sem base de comparação.");
            var gap = value.interruption();
            var reason = value.totalReturn() == null ? "Sem base de comparação suficiente." : null;
            if (gap != null && value.totalReturn() == null)
                reason = gap.ticker() + (gap.internal() ? " · Lacuna interna em " : " · Histórico insuficiente em ") + gap.date();
            return new Result(value.status(), value.totalReturn(), value.startDate(), value.endDate(), reason, gap);
        } catch (com.investmanager.api.portfolio.exception.PortfolioNotFoundException ex) {
            throw ex;
        } catch (HistoricalQuoteUnavailableException | com.investmanager.api.valuation.ValuationUnavailableException
                | com.investmanager.api.quote.exception.UnsupportedAssetQuoteException ex) {
            return new Result("UNAVAILABLE", null, start, end, ex.getMessage());
        } catch (com.investmanager.api.shared.integration.ExternalIntegrationException ex) {
            return new Result("UNAVAILABLE", null, start, end, "Falha na consulta à fonte histórica. Tente novamente.");
        } catch (com.investmanager.api.quote.exception.QuoteNotFoundException ex) {
            return new Result("UNAVAILABLE", null, start, end, "A fonte não forneceu cotações no período.");
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("scopedReturnFailure type={}", ex.getClass().getSimpleName());
            return new Result("UNAVAILABLE", null, start, end, "Não foi possível calcular a rentabilidade no período.");
        }
    }

    public record AssetReturnResponse(Long assetId, String status,
            java.math.BigDecimal totalReturn, LocalDate startDate, LocalDate endDate,
            String reason, PortfolioHistoryDateRange requested, Interruption interruption) { }

    public record ClassReturnResponse(AssetType assetClass, String status,
            java.math.BigDecimal totalReturn, LocalDate startDate, LocalDate endDate, String reason,
            PortfolioHistoryDateRange requested, Interruption interruption, List<AssetReturnResponse> assets) { }

}
