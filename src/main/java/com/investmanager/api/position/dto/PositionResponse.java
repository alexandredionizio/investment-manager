package com.investmanager.api.position.dto;

import java.math.BigDecimal;

public record PositionResponse(
        Long assetId,
        String assetTicker,
        BigDecimal quantity,
        BigDecimal averagePrice,
        BigDecimal totalCost,
        @com.fasterxml.jackson.annotation.JsonIgnore java.time.LocalDate lastAdjustment,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        com.investmanager.api.valuation.FixedIncomeInfo fixedIncome
) {
    public PositionResponse(Long assetId, String assetTicker, BigDecimal quantity, BigDecimal averagePrice,
                            BigDecimal totalCost, java.time.LocalDate lastAdjustment) {
        this(assetId, assetTicker, quantity, averagePrice, totalCost, lastAdjustment, null);
    }

    public PositionResponse(Long assetId, String assetTicker, BigDecimal quantity, BigDecimal averagePrice, BigDecimal totalCost) {
        this(assetId, assetTicker, quantity, averagePrice, totalCost, null);
    }

    public boolean needsNewPrice(java.time.LocalDate session) {
        return lastAdjustment != null && (session == null || session.isBefore(lastAdjustment));
    }
}
