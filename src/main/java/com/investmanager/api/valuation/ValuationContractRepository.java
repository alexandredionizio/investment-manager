package com.investmanager.api.valuation;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface ValuationContractRepository extends JpaRepository<ValuationContract, Long> {
    java.util.List<ValuationContract> findByPortfolioIdAndAssetIdIn(Long portfolioId, java.util.Collection<Long> assetIds);
    Optional<ValuationContract> findByPortfolioIdAndAssetId(Long portfolioId, Long assetId);
}
