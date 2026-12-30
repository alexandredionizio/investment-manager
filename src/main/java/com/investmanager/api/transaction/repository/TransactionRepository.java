package com.investmanager.api.transaction.repository;

import com.investmanager.api.transaction.Transaction;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface TransactionRepository
        extends JpaRepository<Transaction, Long> {

    interface Adjustment {
        Long getId();
        Long getAssetId();
        LocalDate getDay();
        java.math.BigDecimal getUnits();
        java.math.BigDecimal getCost();
        java.math.BigDecimal getFlow();
    }

    @org.springframework.data.jpa.repository.Query(value = """
            SELECT id, asset_id AS "assetId", effective_date AS day, units, cost, flow
            FROM corporate_events WHERE portfolio_id=:portfolio AND reversed_at IS NULL
            ORDER BY effective_date, id
            """, nativeQuery = true)
    List<Adjustment> adjustments(@org.springframework.data.repository.query.Param("portfolio") Long portfolio);


    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    List<Transaction> findByPortfolioIdAndAssetIdOrderByTransactionDateAscIdAsc(
            Long portfolioId,
            Long assetId
    );

    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    List<Transaction> findByPortfolioIdOrderByTransactionDateAscIdAsc(
            Long portfolioId
    );

    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    List<Transaction> findByPortfolioIdAndAssetIdAndTransactionDateLessThanEqualOrderByTransactionDateAscIdAsc(
            Long portfolioId,
            Long assetId,
            LocalDate transactionDate
    );

    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    Optional<Transaction> findByIdAndPortfolioUserId(
            Long id,
            Long userId
    );

    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    List<Transaction> findAllByPortfolioUserId(
            Long userId
    );

    @EntityGraph(attributePaths = {
            "portfolio",
            "asset",
            "broker"
    })
    List<Transaction> findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(
            Long portfolioId,
            Long userId
    );
}
