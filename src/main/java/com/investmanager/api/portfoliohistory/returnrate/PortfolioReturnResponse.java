package com.investmanager.api.portfoliohistory.returnrate;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import com.investmanager.api.portfoliohistory.service.HistoricalAvailability.Interruption;
import java.time.LocalDate;
import java.util.List;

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
        Interruption interruption
) {
    public PortfolioReturnResponse(Long portfolioId, LocalDate startDate, LocalDate endDate,
            BigDecimal totalReturn, List<PortfolioReturnSeriesPoint> points, boolean incomplete) {
        this(portfolioId, startDate, endDate, totalReturn, points, incomplete, null);
    }
    public PortfolioReturnResponse(Long portfolioId, LocalDate startDate, LocalDate endDate,
                                   BigDecimal totalReturn, List<PortfolioReturnSeriesPoint> points) {
        this(portfolioId, startDate, endDate, totalReturn, points, false);
    }
}