package com.investmanager.api.b3import;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.discovery.BrapiCatalogClient;
import com.investmanager.api.asset.discovery.InstrumentEvidence;
import com.investmanager.api.asset.discovery.InstrumentIdentityService;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.broker.Broker;
import com.investmanager.api.broker.repository.BrokerRepository;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/** IM-064: cadastros automáticos confirmados antes da conciliação, nunca cria negociações. */
@Service
public class B3AutomaticRegistrationService {
    public record Result(int createdAssets, int createdBrokers, int reusedAssets, int reusedBrokers,
                         List<String> unresolvedTickers, int totalRows, int nextOffset, int totalTickers) {}

    private final B3SpreadsheetPreviewService previews;
    private final PortfolioRepository portfolios;
    private final BrapiCatalogClient catalog;
    private final Writer writer;

    public B3AutomaticRegistrationService(B3SpreadsheetPreviewService previews, PortfolioRepository portfolios,
                                          BrapiCatalogClient catalog, Writer writer) {
        this.previews = previews; this.portfolios = portfolios; this.catalog = catalog; this.writer = writer;
    }

    /** Consultas remotas ocorrem FORA da transação, após validação do arquivo e da carteira. */
    public Result prepare(MultipartFile file, Long portfolioId, Long userId, int offset) {
        if (portfolioId == null || userId == null || portfolios.findByIdAndUserId(portfolioId, userId).isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Carteira não encontrada.");
        return prepareRows(previews.preview(file), offset);
    }

    Result prepareRows(B3PreviewResponse preview, int offset) {
        if (preview.totalRows() == 0 || preview.invalidRows() != 0 ||
                preview.totalRows() > B3SpreadsheetPreviewService.MAX_ROWS)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Corrija as linhas inválidas antes de preparar os cadastros B3.");

        Set<String> tickers = new TreeSet<>();
        Set<String> institutions = new TreeSet<>();
        for (B3PreviewRow row : preview.rows()) {
            if (row.ticker() == null || row.institution() == null || row.institution().isBlank())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Ticker ou instituição ausente na linha " + row.excelRow());
            tickers.add(B3TradingTicker.catalogTicker(row.ticker()));
            institutions.add(row.institution().strip().replaceAll("\\s+", " "));
        }
        // Em lotes pequenos para evitar timeout do navegador em carteiras com muitos ativos.
        if (offset < 0 || offset >= tickers.size() || offset % 5 != 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Lote de identificação inválido.");
        List<String> batch = tickers.stream().skip(offset).limit(5).toList();
        // Sem catálogo confiável não atribuir classe a um ticker. Isso é diferente de falha na rede:
        // falhas do catálogo são propagadas, para permitir nova tentativa sem dados inventados.
        Map<String, InstrumentEvidence> verified = new LinkedHashMap<>();
        List<String> unresolved = new ArrayList<>();
        for (String ticker : batch) {
            try {
                InstrumentEvidence evidence = catalog.confirm(ticker);
                if (evidence == null || !evidence.active() || !ticker.equals(evidence.ticker()) ||
                        !"B3".equals(evidence.exchange()) ||
                        !Set.of(AssetType.STOCK, AssetType.FII, AssetType.ETF).contains(evidence.type())) {
                    unresolved.add(ticker);
                } else verified.put(ticker, evidence);
            } catch (com.investmanager.api.asset.discovery.InstrumentException e) {
                // Somente classe ou ticker não elegível; indisponibilidade externa não é reclassificada.
                if (e.status() == 422 || e.status() == 409) unresolved.add(ticker);
                else throw new com.investmanager.api.asset.discovery.InstrumentException(
                        e.status(), e.code(), "Falha ao consultar o catálogo para " + ticker + ": " + e.getMessage());
            }
        }
        Result registered = writer.register(verified, offset == 0 ? institutions : Set.of(),
                List.copyOf(unresolved), preview.totalRows());
        return new Result(registered.createdAssets(), registered.createdBrokers(),
                registered.reusedAssets(), registered.reusedBrokers(), registered.unresolvedTickers(),
                preview.totalRows(), Math.min(offset + batch.size(), tickers.size()), tickers.size());
    }

    @Service
    public static class Writer {
        private final InstrumentIdentityService identities;
        private final AssetRepository assets;
        private final BrokerRepository brokers;
        private final B3BrokerAliasService aliases;

        public Writer(InstrumentIdentityService identities, AssetRepository assets,
                      BrokerRepository brokers, B3BrokerAliasService aliases) {
            this.identities = identities; this.assets = assets; this.brokers = brokers; this.aliases = aliases;
        }

        @Transactional
        public Result register(Map<String, InstrumentEvidence> verified, Set<String> institutions,
                               List<String> unresolved, int totalRows) {
            int createdAssets = 0, reusedAssets = 0, createdBrokers = 0, reusedBrokers = 0;
            for (InstrumentEvidence evidence : verified.values()) {
                boolean existed = identities.resolve(evidence).isPresent();
                identities.registerConfirmed(evidence);
                if (existed) reusedAssets++; else createdAssets++;
            }
            for (String institution : institutions) {
                String name = institution.strip().replaceAll("\\s+", " ");
                String normalized = B3BrokerAliasService.normalize(name);
                if (normalized.isBlank() || normalized.length() > 100 || name.length() > 100)
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Nome de corretora inválido no arquivo B3: " + name);
                List<Broker> exact = brokers.findAll().stream()
                        .filter(b -> B3BrokerAliasService.normalize(b.getName()).equals(normalized)).toList();
                if (exact.size() > 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Corretora ambígua: " + name);
                if (exact.size() == 1) {
                    aliases.confirm(name, exact.getFirst().getId());
                    reusedBrokers++;
                } else {
                    // Reutilizar somente alias confirmado, nunca sugestão aproximada.
                    var existingAlias = aliases.lookup(name);
                    if (existingAlias.isPresent()) { reusedBrokers++; continue; }
                    Broker broker = new Broker(); broker.setName(name);
                    Broker saved = brokers.saveAndFlush(broker);
                    aliases.confirm(name, saved.getId());
                    createdBrokers++;
                }
            }
            return new Result(createdAssets, createdBrokers, reusedAssets, reusedBrokers,
                    unresolved, totalRows, 0, 0);
        }
    }
}
