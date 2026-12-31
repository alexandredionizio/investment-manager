package com.investmanager.api.transaction.dto;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.valuation.ValuationTerms;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
public record PurchaseRequest(
        @NotNull @Positive Long portfolioId,
        @Size(max=20) String ticker,
        @NotNull @Positive Long brokerId,
        @NotNull @Positive @Digits(integer=11, fraction=8) BigDecimal quantity,
        @NotNull @Positive @Digits(integer=11, fraction=8) BigDecimal unitPrice,
        @NotNull LocalDate transactionDate,
        AssetType assetType,
        @Positive Long expectedAssetId,
        @Valid Document document,
        @Valid ValuationTerms terms) {

    public record Document(@NotBlank @Size(max=120) String name, @Size(max=12) String isin,
                           @NotNull @AssertTrue Boolean confirmed) {}

    public PurchaseRequest(Long portfolioId, String ticker, Long brokerId, BigDecimal quantity,
                           BigDecimal unitPrice, LocalDate transactionDate) {
        this(portfolioId, ticker, brokerId, quantity, unitPrice, transactionDate, null, null, null, null);
    }

    @AssertTrue(message="Confira o ticker e os dados exigidos pela classe selecionada")
    public boolean isInstrumentValid() {
        if (assetType == AssetType.FIXED_INCOME || assetType == AssetType.TREASURE)
            return ticker == null && terms != null && document == null && expectedAssetId == null;
        if (terms != null || ticker == null) return false;
        if (assetType == AssetType.CRYPTO) return document == null && expectedAssetId == null;
        return ticker.matches("(?i)[A-Z][A-Z0-9]{3}[0-9]{1,2}") && (document == null || assetType != null);
    }
}
