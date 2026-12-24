package com.investmanager.api.quote.service;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.quote.exception.UnsupportedAssetQuoteException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

@Component
public class AssetQuoteSupport {
    private static final Set<AssetType> SUPPORTED_TYPES = Set.of(AssetType.STOCK, AssetType.FII, AssetType.ETF);
    private final AssetRepository assets;

    public AssetQuoteSupport(AssetRepository assets) {
        this.assets = assets;
    }

    private static final String REGISTRATIONS = AssetQuoteSupport.class.getName();

    // Only registrations from this authorized request are reused, including conflicting matches.
    public void prepare(Collection<String> symbols) {
        var request = RequestContextHolder.getRequestAttributes();
        if (request == null || symbols.isEmpty()) return;
        var tickers = symbols.stream().map(t -> t.strip().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        var registrations = assets.findQuoteRegistrations(tickers).stream()
                .collect(Collectors.groupingBy(a -> a.getTicker().toUpperCase(Locale.ROOT)));
        tickers.forEach(t -> registrations.putIfAbsent(t, List.of()));
        request.setAttribute(REGISTRATIONS, registrations, RequestAttributes.SCOPE_REQUEST);
    }

    @SuppressWarnings("unchecked")
    private List<Asset> registrations(String ticker) {
        var request = RequestContextHolder.getRequestAttributes();
        if (request != null) {
            var batch = (Map<String, List<Asset>>) request.getAttribute(REGISTRATIONS, RequestAttributes.SCOPE_REQUEST);
            if (batch != null && batch.containsKey(ticker)) return batch.get(ticker);
        }
        return assets.findByTickerIgnoreCase(ticker);
    }

    public String requireSupported(String symbol) {
        String normalized = symbol == null ? "" : symbol.strip().toUpperCase(Locale.ROOT);
        List<Asset> matches = registrations(normalized);
        if (matches.isEmpty()) {
            throw new UnsupportedAssetQuoteException(normalized,
                    "cadastre o ativo com sua classe e bolsa antes de consultar a cotação.");
        }
        // A ticker alone cannot disambiguate conflicting asset registrations.
        for (Asset asset : matches) {
            if (asset.getType() == null || !SUPPORTED_TYPES.contains(asset.getType())) {
                throw new UnsupportedAssetQuoteException(normalized,
                        "a classe " + asset.getType() + " não possui fonte de preço implementada.");
            }
            if (asset.getExchange() == null || !"B3".equalsIgnoreCase(asset.getExchange().strip())) {
                throw new UnsupportedAssetQuoteException(normalized,
                        "somente ativos identificados como negociados na B3 possuem cotação implementada.");
            }
        }
        if (matches.stream().map(Asset::getType).distinct().count() != 1) {
            throw new UnsupportedAssetQuoteException(normalized, "há cadastros com classes diferentes para o mesmo ticker.");
        }
        return normalized;
    }
}
