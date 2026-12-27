package com.investmanager.api.portfoliohistory.dto;

import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPoint;

import com.investmanager.api.portfoliohistory.service.HistoricalAvailability.Interruption;
import java.time.LocalDate;
import java.util.List;

public record PortfolioHistoryResponse(
        Long portfolioId,
        PortfolioHistoryPeriod period,
        LocalDate startDate,
        LocalDate endDate,
        PortfolioHistoryGranularity granularity,
        List<PortfolioHistoryPoint> points,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Interruption interruption
) {
    public PortfolioHistoryResponse(Long portfolioId, PortfolioHistoryPeriod period, LocalDate startDate,
            LocalDate endDate, PortfolioHistoryGranularity granularity, List<PortfolioHistoryPoint> points) {
        this(portfolioId, period, startDate, endDate, granularity, points, null);
    }
}