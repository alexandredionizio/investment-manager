package com.investmanager.api.transaction.service;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.discovery.InstrumentEvidence;
import com.investmanager.api.asset.discovery.InstrumentException;
import com.investmanager.api.asset.discovery.InstrumentIdentityService;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.transaction.concurrency.InstrumentIdentityLock;
import com.investmanager.api.transaction.dto.PurchaseRequest;
import com.investmanager.api.valuation.SupportedCryptocurrency;
import com.investmanager.api.valuation.ValuationContractService;
import com.investmanager.api.valuation.ValuationTerms;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class InvestmentRegistrationService {
    private final InstrumentIdentityService identities;
    private final InstrumentIdentityLock locks;
    private final AssetRepository assets;
    private final ValuationContractService contracts;

    public InvestmentRegistrationService(InstrumentIdentityService identities, InstrumentIdentityLock locks,
                                         AssetRepository assets, ValuationContractService contracts) {
        this.identities = identities;
        this.locks = locks;
        this.assets = assets;
        this.contracts = contracts;
    }

    public Asset document(PurchaseRequest request) {
        String ticker = InstrumentEvidence.normalize(request.ticker());
        var document = request.document();
        boolean compatible = switch (request.assetType()) {
            case STOCK -> ticker.matches("[A-Z][A-Z0-9]{3}([3-8]|11)");
            case FII, ETF -> ticker.matches("[A-Z][A-Z0-9]{3}11");
            default -> false;
        };
        if (!compatible || !Boolean.TRUE.equals(document.confirmed()) ||
                document.name().chars().anyMatch(Character::isISOControl)) throw InstrumentException.ineligible();
        String isin = document.isin();
        var evidence = new InstrumentEvidence(ticker, document.name().strip(), request.assetType(), "B3",
                isin == null || isin.isBlank() ? null : isin, List.of(), "PURCHASE_DOCUMENT", true);
        return identities.registerDocument(evidence, request.transactionDate());
    }

    public Asset crypto(String symbol) {
        var currency = SupportedCryptocurrency.identify(symbol).orElseThrow(InstrumentException::ineligible);
        String ticker = currency.name();
        locks.acquire(List.of("CRYPTO:TICKER:" + ticker));
        var existing = assets.findByNormalizedTicker(ticker).stream()
                .filter(a -> a.getType() == AssetType.CRYPTO).toList();
        if (existing.size() > 1) throw InstrumentException.ambiguous();
        if (!existing.isEmpty()) return existing.getFirst();
        String name = switch (currency) { case BTC -> "Bitcoin"; case ETH -> "Ethereum"; };
        return identities.registerConfirmed(new InstrumentEvidence(ticker, name, AssetType.CRYPTO,
                "CRYPTO", null, List.of(), "SUPPORTED_CRYPTO", true));
    }

    public Asset contract(PurchaseRequest request, Long userId) {
        var terms = request.terms();
        terms.validate();
        if (terms.treasury() != (request.assetType() == AssetType.TREASURE)
                || !request.transactionDate().isBefore(terms.maturityDate())) throw InstrumentException.ineligible();
        String ticker;
        String name;
        String exchange;
        if (terms.treasury()) {
            if (terms.applicationId() != null || terms.issuer() != null || terms.identifier() != null
                    || terms.liquidity() != null || terms.applicationDate() != null || terms.rateType() != null
                    || terms.conversionDate() != null && (terms.instrument() != ValuationTerms.Instrument.TESOURO_RENDA
                    || !request.transactionDate().isBefore(terms.conversionDate()))) throw InstrumentException.ineligible();
            String prefix = switch (terms.instrument()) {
                case TESOURO_SELIC -> "SELIC";
                case TESOURO_PREFIXADO -> "PRE";
                case TESOURO_PREFIXADO_JUROS -> "PRE-J";
                case TESOURO_IPCA -> "IPCA";
                case TESOURO_IPCA_JUROS -> "IPCA-J";
                case TESOURO_RENDA -> "RENDA";
                default -> throw InstrumentException.ineligible();
            };
            ticker = prefix + "-" + terms.maturityDate().format(DateTimeFormatter.BASIC_ISO_DATE);
            name = terms.instrument().name().replace('_', ' ') + " " + terms.maturityDate();
            exchange = "TESOURO DIRETO";
        } else {
            if (terms.applicationId() == null || terms.issuer() == null || terms.issuer().isBlank()
                    || terms.liquidity() == null || terms.liquidity().isBlank()
                    || !request.transactionDate().equals(terms.applicationDate())
                    || request.quantity().compareTo(BigDecimal.ONE) != 0) throw new InstrumentException(400,
                    "INVALID_APPLICATION", "Confira emissor, liquidez, valor e data da aplicação.");
            // Private contract details belong to the portfolio, never to the shared asset directory.
            ticker = terms.instrument() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);
            name = terms.instrument().name();
            exchange = "APLICACAO";
        }
        locks.acquire(List.of("VALUATION:" + request.portfolioId()));
        var match = contracts.matchingAsset(request.portfolioId(), terms);
        if (match.isPresent()) {
            if (!terms.treasury()) throw new InstrumentException(409, "DUPLICATE_APPLICATION",
                    "Essa aplicação já foi registrada na carteira. Confira o identificador e o histórico.");
            return assets.findById(match.get()).filter(asset -> asset.getType() == AssetType.TREASURE)
                    .orElseThrow(InstrumentException::ambiguous);
        }
        Asset asset = identities.registerConfirmed(new InstrumentEvidence(ticker, name, request.assetType(),
                exchange, null, List.of(), "PURCHASE_CONTRACT", true));
        if (contracts.find(request.portfolioId(), asset.getId()) != null) throw InstrumentException.ambiguous();
        contracts.save(request.portfolioId(), asset.getId(), userId, terms);
        return asset;
    }
}
