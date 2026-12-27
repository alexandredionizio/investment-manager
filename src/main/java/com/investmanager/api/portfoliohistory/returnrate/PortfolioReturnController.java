package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.asset.AssetType;
import java.util.ArrayList;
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

    /** Each class is isolated so missing historical coverage in one class cannot fabricate another class return. */
    @GetMapping("/by-class")
    public ResponseEntity<List<ClassReturnResponse>> returnsByClass(
            @PathVariable Long portfolioId,
            @RequestParam PortfolioHistoryPeriod period,
            Authentication authentication) {
        Long userId = Long.valueOf(authentication.getName());
        portfolioReturnService.validateOwnership(portfolioId, userId);
        List<ClassReturnResponse> result = new ArrayList<>();
        for (AssetType assetClass : AssetType.values()) {
            try {
                PortfolioReturnResponse value = portfolioReturnService.getReturnsForClass(
                        portfolioId, userId, period, null, null, LocalDate.now(), assetClass);
                boolean available = !value.incomplete() && value.totalReturn() != null;
                result.add(new ClassReturnResponse(assetClass, available ? "AVAILABLE" : "UNAVAILABLE",
                        available ? value.totalReturn() : null, value.startDate(), value.endDate(),
                        available ? null : value.incomplete() ? "Histórico incompleto até " + value.endDate() : "Sem histórico suficiente para calcular a rentabilidade desta classe."));
            } catch (com.investmanager.api.portfolio.exception.PortfolioNotFoundException e) {
                throw e;
            } catch (HistoricalQuoteUnavailableException | com.investmanager.api.valuation.ValuationUnavailableException e) {
                // The ticker/date or confirmed source limit is safe to expose. No provider response or credentials.
                result.add(new ClassReturnResponse(assetClass, "UNAVAILABLE", null, null, null, e.getMessage()));
            } catch (RuntimeException e) {
                // Do not disguise unexpected failures as successful calculations or expose internal exceptions.
                result.add(new ClassReturnResponse(assetClass, "UNAVAILABLE", null, null, null,
                        "Falha ao obter histórico confirmado desta classe; consulte os logs do backend."));
            }
        }
        return ResponseEntity.ok(result);
    }

    /** Scope by the already authorized portfolio; returns only verified historical data for this asset. */
    @GetMapping("/by-asset/{assetId}")
    public ResponseEntity<AssetReturnResponse> returnsByAsset(
            @PathVariable Long portfolioId,
            @PathVariable Long assetId,
            @RequestParam PortfolioHistoryPeriod period,
            Authentication authentication) {
        Long userId = Long.valueOf(authentication.getName());
        try {
            PortfolioReturnResponse value = portfolioReturnService.getReturnsForAsset(
                    portfolioId, userId, period, null, null, LocalDate.now(), assetId);
            boolean available = !value.incomplete() && value.totalReturn() != null;
            return ResponseEntity.ok(new AssetReturnResponse(assetId,
                    available ? "AVAILABLE" : "UNAVAILABLE", available ? value.totalReturn() : null,
                    value.startDate(), value.endDate(),
                    available ? null : value.incomplete() ? "Histórico incompleto até " + value.endDate() : "Sem histórico suficiente para este ativo."));
        } catch (com.investmanager.api.portfolio.exception.PortfolioNotFoundException e) {
            throw e;
        } catch (HistoricalQuoteUnavailableException | com.investmanager.api.valuation.ValuationUnavailableException e) {
            return ResponseEntity.ok(new AssetReturnResponse(assetId, "UNAVAILABLE", null,
                    null, null, e.getMessage()));
        } catch (RuntimeException e) {
            // Never turn unavailable quotes into a fabricated zero rate or expose internal exceptions.
            return ResponseEntity.ok(new AssetReturnResponse(assetId, "UNAVAILABLE", null,
                    null, null, "Falha ao obter histórico confirmado deste ativo; consulte os logs do backend."));
        }
    }

    public record AssetReturnResponse(Long assetId, String status,
            java.math.BigDecimal totalReturn, LocalDate startDate, LocalDate endDate,
            String reason) { }

    public record ClassReturnResponse(AssetType assetClass, String status,
            java.math.BigDecimal totalReturn, LocalDate startDate, LocalDate endDate, String reason) { }

}