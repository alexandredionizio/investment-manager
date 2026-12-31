package com.investmanager.api.valuation;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface ValuationContractRepository extends JpaRepository<ValuationContract, Long> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<ValuationContract> findForUpdateByPortfolioIdAndAssetId(Long portfolioId, Long assetId);
    java.util.List<ValuationContract> findByPortfolioIdAndAssetIdIn(Long portfolioId, java.util.Collection<Long> assetIds);
    java.util.List<ValuationContract> findByPortfolioId(Long portfolioId);
    Optional<ValuationContract> findByPortfolioIdAndAssetId(Long portfolioId, Long assetId);
}
