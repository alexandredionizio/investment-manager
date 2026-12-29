package com.investmanager.api.asset.repository;

import com.investmanager.api.asset.Asset;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AssetRepository extends JpaRepository<Asset, Long> {
    interface IncomeIdentity {
        String getCode();
        Long getAssetId();
        String getAssetClass();
        String getTicker();
        String getAssetName();
    }

    @Query(value = """
            SELECT upper(trim(a.ticker)) AS code, a.id AS "assetId", a.type AS "assetClass", a.ticker AS ticker, a.name AS "assetName"
            FROM assets a WHERE upper(trim(a.ticker)) IN (:codes)
              AND coalesce(nullif(upper(trim(a.exchange)),''),'B3')='B3'
            UNION
            SELECT i.value, a.id, a.type, a.ticker, a.name FROM asset_identifiers i JOIN assets a ON a.id=i.asset_id
            WHERE i.exchange='B3' AND i.kind='TICKER' AND i.value IN (:codes)
              AND coalesce(nullif(upper(trim(a.exchange)),''),'B3')='B3'
            """, nativeQuery = true)
    List<IncomeIdentity> findIncomeIdentities(@Param("codes") java.util.Set<String> codes);

    List<Asset> findByTickerIgnoreCase(String ticker);
    @Query("select a from Asset a where upper(a.ticker) in :tickers")
    List<Asset> findQuoteRegistrations(@Param("tickers") java.util.Collection<String> tickers);
    @org.springframework.data.jpa.repository.Query("select a from Asset a where upper(trim(a.ticker)) = :ticker")
    List<Asset> findByNormalizedTicker(@org.springframework.data.repository.query.Param("ticker") String ticker);
    /** Confirmed B3 ticker identities, including historical aliases. Never guesses by name. */
    @Query(value = """
            select distinct a.* from assets a
            join asset_identifiers i on i.asset_id = a.id
            where i.exchange = 'B3' and i.kind = 'TICKER' and i.value = :ticker
              and a.type in ('STOCK', 'FII', 'ETF')
              and (a.exchange is null or upper(trim(a.exchange)) = 'B3')
            """, nativeQuery = true)
    List<Asset> findByConfirmedB3Ticker(@Param("ticker") String ticker);
}
