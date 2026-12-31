package com.investmanager.api.asset.discovery;
import com.investmanager.api.asset.*;
import org.springframework.stereotype.Service;
import java.util.*;
@Service
public class InstrumentDiscoveryService {
    public record Candidate(String ticker, String name, AssetType type, String exchange, Long assetId, boolean requiresReview, boolean localOnly) {}
    public record SearchResult(List<Candidate> items, int page, boolean hasNextPage, boolean catalogUnavailable) {}
    private final BrapiCatalogClient catalog;
    private final InstrumentIdentityService identities;
    public InstrumentDiscoveryService(BrapiCatalogClient catalog, InstrumentIdentityService identities) { this.catalog = catalog; this.identities = identities; }
    public SearchResult search(String query, int page, int limit) {
        BrapiCatalogClient.Page remote;
        boolean unavailable = false;
        try {
            remote = catalog.search(query, page, limit);
        } catch (InstrumentException failure) {
            if (!"INSTRUMENT_CATALOG_UNAVAILABLE".equals(failure.code())) throw failure;
            unavailable = true;
            remote = new BrapiCatalogClient.Page(List.of(), page, false);
        }
        // The catalog validates pagination before any I/O. Its conflicts take priority over local matches.
        var local = identities.localB3(query, page, limit);
        Map<String, Candidate> items = new LinkedHashMap<>();
        remote.items().forEach(item -> items.put(item.ticker(), candidate(item, false)));
        local.stream().limit(limit).forEach(item -> items.computeIfAbsent(item.ticker(), key -> candidate(item, true)));
        return new SearchResult(List.copyOf(items.values()), page, remote.hasNextPage() || local.size() > limit, unavailable);
    }

    private Candidate candidate(InstrumentEvidence item, boolean localOnly) {
        Long id = null;
        boolean review = false;
        try {
            id = identities.resolve(item).map(Asset::getId).orElse(null);
            review = localOnly && id == null;
        } catch (InstrumentException conflict) {
            if (conflict.status() != 409) throw conflict;
            review = true;
        }
        return new Candidate(item.ticker(), item.name(), item.type(), item.exchange(), id, review, localOnly);
    }
}
