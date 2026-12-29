package com.investmanager.api.portfoliohistory.returnrate;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import com.investmanager.api.portfoliohistory.service.HistoricalAvailability.Interruption;
import java.time.LocalDate;
import java.util.List;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryDateRange;

public record PortfolioReturnResponse(
        Long portfolioId,
        LocalDate startDate,
        LocalDate endDate,
        @Schema(nullable = true, description = "Null when there is insufficient data to calculate the return")
        BigDecimal totalReturn,
        List<PortfolioReturnSeriesPoint> points,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        boolean incomplete,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Interruption interruption,
        PortfolioHistoryDateRange requested
) {
    @com.fasterxml.jackson.annotation.JsonProperty("status")
    public String status() {
        if (totalReturn == null) return "UNAVAILABLE";
        return incomplete ? "PARTIAL" : "AVAILABLE";
    }

    public PortfolioReturnResponse(Long portfolioId, LocalDate startDate, LocalDate endDate,
            BigDecimal totalReturn, List<PortfolioReturnSeriesPoint> points, boolean incomplete, Interruption interruption) {
        this(portfolioId, startDate, endDate, totalReturn, points, incomplete, interruption,
                new PortfolioHistoryDateRange(startDate, endDate));
    }

    public PortfolioReturnResponse(Long portfolioId, LocalDate startDate, LocalDate endDate,
            BigDecimal totalReturn, List<PortfolioReturnSeriesPoint> points, boolean incomplete) {
        this(portfolioId, startDate, endDate, totalReturn, points, incomplete, null);
    }
    public PortfolioReturnResponse(Long portfolioId, LocalDate startDate, LocalDate endDate,
                                   BigDecimal totalReturn, List<PortfolioReturnSeriesPoint> points) {
        this(portfolioId, startDate, endDate, totalReturn, points, false);
    }
}