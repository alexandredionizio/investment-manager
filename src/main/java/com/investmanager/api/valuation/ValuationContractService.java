package com.investmanager.api.valuation;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.discovery.InstrumentException;
import java.util.Objects;
import java.util.Optional;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.asset.exception.AssetNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ValuationContractService {
    private final ValuationContractRepository contracts;
    private final PortfolioRepository portfolios;
    private final AssetRepository assets;
    private final JsonMapper json = JsonMapper.builder().build();
    public ValuationContractService(ValuationContractRepository contracts, PortfolioRepository portfolios, AssetRepository assets) {
        this.contracts=contracts; this.portfolios=portfolios; this.assets=assets;
    }
    public void authorize(Long portfolioId, Long userId) {
        portfolios.findByIdAndUserId(portfolioId,userId).orElseThrow(() -> new PortfolioNotFoundException(portfolioId));
    }
    public ValuationTerms get(Long portfolioId, Long assetId, Long userId) {
        authorize(portfolioId,userId);
        return find(portfolioId,assetId);
    }
    public ValuationTerms find(Long portfolioId, Long assetId) {
        return contracts.findByPortfolioIdAndAssetId(portfolioId,assetId)
                .map(c -> json.readValue(c.getTermsJson(),ValuationTerms.class)).orElse(null);
    }
    public Optional<Long> matchingAsset(Long portfolioId, ValuationTerms requested) {
        Long match = null;
        for (var row : contracts.findByPortfolioId(portfolioId)) {
            var known = json.readValue(row.getTermsJson(), ValuationTerms.class);
            if (requested.treasury()) {
                if (requested.instrument() != known.instrument() || !requested.maturityDate().equals(known.maturityDate())
                        || !Objects.equals(requested.conversionDate(), known.conversionDate())) continue;
            } else {
                boolean sameId = requested.identifier() != null && !requested.identifier().isBlank()
                        && known.identifier() != null && known.issuer() != null
                        && requested.issuer().strip().equalsIgnoreCase(known.issuer().strip())
                        && requested.identifier().strip().equalsIgnoreCase(known.identifier().strip());
                if (!sameId && !requested.applicationId().equals(known.applicationId())) continue;
            }
            if (match != null) throw InstrumentException.ambiguous();
            match = row.getAssetId();
        }
        return Optional.ofNullable(match);
    }

    public FixedIncomeInfo describeFixedIncome(String payload) {
        if (payload == null) return null;
        try {
            return FixedIncomeInfo.from(json.readValue(payload, ValuationTerms.class));
        } catch (tools.jackson.core.JacksonException malformed) {
            // Keep the accounting row and its original ticker when metadata cannot be read.
            return null;
        }
    }

    /** Used only after checking portfolio ownership. */
    public java.util.Map<Long, FixedIncomeInfo> fixedIncomeInfo(Long portfolioId, java.util.List<Long> assetIds) {
        if (assetIds.isEmpty()) return java.util.Map.of();
        var info = new java.util.HashMap<Long, FixedIncomeInfo>();
        for (var row : contracts.findByPortfolioIdAndAssetIdIn(portfolioId, assetIds)) {
            var details = describeFixedIncome(row.getTermsJson());
            if (details != null) info.put(row.getAssetId(), details);
        }
        return info;
    }

    /** One read for a previously authorized portfolio. Decode independently to isolate malformed contracts. */
    public java.util.function.Function<Long, ValuationTerms> historicalTerms(Long portfolioId, java.util.List<Long> ids) {
        if (ids.isEmpty()) return id -> null;
        var terms = contracts.findByPortfolioIdAndAssetIdIn(portfolioId, ids).stream().collect(
                java.util.stream.Collectors.toMap(ValuationContract::getAssetId, ValuationContract::getTermsJson));
        return id -> terms.containsKey(id) ? json.readValue(terms.get(id), ValuationTerms.class) : null;
    }

    @Transactional
    public ValuationTerms save(Long portfolioId, Long assetId, Long userId, ValuationTerms terms) {
        authorize(portfolioId,userId);
        terms.validate();
        var asset=assets.findById(assetId).orElseThrow(() -> new AssetNotFoundException(assetId));
        if (asset.getType() != (terms.treasury() ? AssetType.TREASURE : AssetType.FIXED_INCOME))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Contrato incompatível com a classe do ativo");
        String payload=json.writeValueAsString(terms);
        var contract=contracts.findByPortfolioIdAndAssetId(portfolioId,assetId)
                .orElseGet(() -> new ValuationContract(portfolioId,assetId,payload));
        if ("APLICACAO".equals(asset.getExchange())) {
            var previous = json.readValue(contract.getTermsJson(), ValuationTerms.class);
            if (terms.applicationId() == null || !terms.applicationId().equals(previous.applicationId())
                    || terms.instrument() != previous.instrument() || !Objects.equals(terms.issuer(), previous.issuer())
                    || !Objects.equals(terms.identifier(), previous.identifier())
                    || !Objects.equals(terms.applicationDate(), previous.applicationDate())
                    || terms.liquidity() == null || terms.liquidity().isBlank())
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Preserve a identificação da aplicação original");
        }
        contract.setTermsJson(payload);
        contracts.save(contract);
        return terms;
    }
}
