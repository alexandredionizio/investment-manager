package com.investmanager.api.benchmark.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;

public record BenchmarkComparisonPointResponse(

        LocalDate date,

        BigDecimal portfolioReturn,

        @Schema(nullable = true, description = "Null when there is insufficient data to calculate the return")
        BigDecimal cdiReturn,

        @Schema(nullable = true, description = "Null when there is insufficient data to calculate the return")
        BigDecimal ibovReturn,

        @Schema(description = "Original portfolio return before chart normalization")
        BigDecimal originalPortfolioReturn,
        Status cdiStatus,
        Status ibovStatus,
        boolean portfolioIncomplete
) {
    public enum Status { AVAILABLE, NO_BASE, GAP, PENDING, PROVIDER_UNAVAILABLE }

    public BenchmarkComparisonPointResponse(LocalDate date, BigDecimal portfolioReturn,
            BigDecimal cdiReturn, BigDecimal ibovReturn) {
        this(date, portfolioReturn, cdiReturn, ibovReturn, portfolioReturn,
                cdiReturn == null ? Status.NO_BASE : Status.AVAILABLE,
                ibovReturn == null ? Status.NO_BASE : Status.AVAILABLE, false);
    }
}