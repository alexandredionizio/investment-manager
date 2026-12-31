package com.investmanager.api.transaction.service;
import com.investmanager.api.asset.*;
import com.investmanager.api.asset.discovery.*;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.asset.exception.AssetNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.transaction.TransactionType;
import com.investmanager.api.transaction.concurrency.TransactionCreationExecutor;
import com.investmanager.api.transaction.dto.*;
import com.investmanager.api.valuation.SupportedCryptocurrency;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** Public operation boundary. External identification precedes the existing bounded DB retry. */
@Service
public class TransactionOperationsService {
    private final BrapiCatalogClient catalog;
    private final InstrumentIdentityService identities;
    private final AssetRepository assets;
    private final PortfolioRepository portfolios;
    private final TransactionCreationExecutor executor;
    private final TransactionService transactions;
    private final InvestmentRegistrationService registration;
    public TransactionOperationsService(BrapiCatalogClient catalog, InstrumentIdentityService identities, AssetRepository assets,
            PortfolioRepository portfolios, TransactionCreationExecutor executor, TransactionService transactions,
            InvestmentRegistrationService registration) {
        this.registration = registration;
        this.catalog = catalog; this.identities = identities; this.assets = assets;
        this.portfolios = portfolios; this.executor = executor; this.transactions = transactions;
    }
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse purchase(PurchaseRequest request, Long userId) {
        authorize(request.portfolioId(), userId);
        if (request.document() != null)
            return executor.execute(() -> recordPurchase(request, userId, registration.document(request),
                    InstrumentEvidence.normalize(request.ticker())));
        if (request.assetType() == AssetType.CRYPTO)
            return executor.execute(() -> recordPurchase(request, userId, registration.crypto(request.ticker()), null));
        if (request.terms() != null)
            return executor.execute(() -> recordPurchase(request, userId, registration.contract(request, userId), null));

        return catalogPurchase(request, userId);
    }

    private TransactionResponse catalogPurchase(PurchaseRequest request, Long userId) {
        InstrumentEvidence evidence;
        try {
            evidence = catalog.confirm(request.ticker());
        } catch (InstrumentException failure) {
            if (!"INSTRUMENT_CATALOG_UNAVAILABLE".equals(failure.code())) throw failure;
            return executor.execute(() -> recordPurchase(request, userId,
                    identities.requireLocal(request.ticker(), request.transactionDate(), failure),
                    InstrumentEvidence.normalize(request.ticker())));
        }
        if (!evidence.active()) throw InstrumentException.ineligible();
        return executor.execute(() -> recordPurchase(request, userId, identities.registerConfirmed(evidence), evidence.ticker()));
    }

    private TransactionResponse recordPurchase(PurchaseRequest request, Long userId, Asset asset, String ticker) {
        if (request.assetType() != null && request.assetType() != asset.getType()
                || request.expectedAssetId() != null && !request.expectedAssetId().equals(asset.getId()))
            throw InstrumentException.ambiguous();
        return transactions.createConfirmed(new TransactionRequest(request.portfolioId(), asset.getId(), request.brokerId(),
                TransactionType.BUY, request.quantity(), request.unitPrice(), request.transactionDate()), userId,
                ticker == null ? asset.getTicker() : ticker);
    }
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse create(TransactionRequest request, Long userId) {
        if (request.type() != TransactionType.BUY) {
            // A venda não depende do catálogo externo (o ativo pode estar deslistado),
            // mas também não pode contornar regras locais de classe e identidade.
            authorize(request.portfolioId(), userId);
            Asset saleAsset = assets.findById(request.assetId())
                    .orElseThrow(() -> new AssetNotFoundException(request.assetId()));
            if (saleAsset.getType() == AssetType.FIXED_INCOME)
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "Use o resgate em reais para renda fixa.");
            if (saleAsset.getType() == null ||
                    (saleAsset.getType() == AssetType.CRYPTO &&
                            SupportedCryptocurrency.identify(saleAsset.getTicker()).isEmpty()))
                throw InstrumentException.ineligible();
            return transactions.create(request, userId);
        }
        authorize(request.portfolioId(), userId);
        Asset asset = assets.findById(request.assetId()).orElseThrow(() -> new AssetNotFoundException(request.assetId()));
        if (asset.getType() == AssetType.STOCK || asset.getType() == AssetType.FII || asset.getType() == AssetType.ETF) {
            String exchange = InstrumentEvidence.normalize(asset.getExchange());
            if (exchange != null && !exchange.isBlank() && !exchange.equals("B3")) throw InstrumentException.ineligible();
            return catalogPurchase(new PurchaseRequest(request.portfolioId(), asset.getTicker(), request.brokerId(),
                    request.quantity(), request.unitPrice(), request.transactionDate(), asset.getType(),
                    asset.getId(), null, null), userId);
        }
        if (asset.getType() == AssetType.FIXED_INCOME && "APLICACAO".equals(asset.getExchange()))
            throw InstrumentException.ineligible();
        // Existing non-B3 contracts retain their own identity/accounting flows; no ticker heuristics.
        if (asset.getType() == null || (asset.getType() == AssetType.CRYPTO && SupportedCryptocurrency.identify(asset.getTicker()).isEmpty()))
            throw InstrumentException.ineligible();
        return transactions.create(request, userId);
    }
    private void authorize(Long portfolioId, Long userId) {
        portfolios.findByIdAndUserId(portfolioId, userId).orElseThrow(() -> new PortfolioNotFoundException(portfolioId));
    }
}
