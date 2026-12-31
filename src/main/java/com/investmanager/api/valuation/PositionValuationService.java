package com.investmanager.api.valuation;

import com.investmanager.api.asset.*;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.position.dto.PositionResponse;
import com.investmanager.api.position.service.PositionService;
import com.investmanager.api.quote.service.QuoteService;
import com.investmanager.api.quote.exception.*;
import com.investmanager.api.shared.integration.ExternalIntegrationException;
import com.investmanager.api.transaction.*;
import com.investmanager.api.transaction.repository.TransactionRepository;
import com.investmanager.api.income.repository.IncomeRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import java.math.*;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import com.investmanager.api.quote.market.DashboardMarket;
import com.investmanager.api.quote.service.B3TradingCalendar;
import com.investmanager.api.valuation.PositionValuationResponse.QuoteStatus;
import com.investmanager.api.valuation.PositionValuationResponse.Indicative;
import com.investmanager.api.quote.market.DashboardMarket.Reference;
import static com.investmanager.api.valuation.ValuationTerms.Instrument;

@Service
public class PositionValuationService {
    private final PositionService positions;
    private final AssetRepository assets;
    private final QuoteService stocks;
    private final CryptoQuoteService crypto;
    private final TreasuryQuoteProvider treasury;
    private final ValuationContractService contracts;
    private final FixedIncomeCalculator fixed;
    private final TransactionRepository transactions;
    private final IncomeRepository incomes;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    private DashboardMarket market;
    public PositionValuationService(PositionService positions, AssetRepository assets, QuoteService stocks,
            CryptoQuoteService crypto, TreasuryQuoteProvider treasury, ValuationContractService contracts,
            FixedIncomeCalculator fixed, TransactionRepository transactions, IncomeRepository incomes, Clock clock) {
        this.positions=positions;this.assets=assets;this.stocks=stocks;this.crypto=crypto;this.treasury=treasury;
        this.contracts=contracts;this.fixed=fixed;this.transactions=transactions;this.incomes=incomes;this.clock=clock;
    }
    public List<PositionValuationResponse> evaluate(Long portfolioId,Long userId) {
        // Authorization and stabilized accounting remain in PositionService.
        var open = positions.calculatePositions(portfolioId,userId).stream().filter(p->p.quantity().signum()>0).toList();
        if (open.isEmpty()) return List.of();
        var byId = assets.findAllById(open.stream().map(PositionResponse::assetId).toList()).stream()
                .collect(java.util.stream.Collectors.toMap(Asset::getId, java.util.function.Function.identity()));
        stocks.prepare(byId.values().stream().filter(a -> a.getType() == AssetType.STOCK
                || a.getType() == AssetType.FII || a.getType() == AssetType.ETF).map(Asset::getTicker).toList());
        Map<String, AssetType> requested = new HashMap<>();
        if (market != null) for (var asset : byId.values()) {
            if (asset.getType() != AssetType.STOCK && asset.getType() != AssetType.FII && asset.getType() != AssetType.ETF) continue;
            try {
                requested.put(stocks.supported(asset.getTicker()), asset.getType());
            } catch (UnsupportedAssetQuoteException unsupported) { /* isolated below */ }
        }
        var references = market == null ? Map.<String, Reference>of() : market.references(requested);
        return open.stream().map(p -> evaluate(portfolioId,p,byId.get(p.assetId()),references)).toList();
    }
    private PositionValuationResponse evaluate(Long portfolioId,PositionResponse p,Asset asset,Map<String, Reference> references) {
        if (asset == null) throw new java.util.NoSuchElementException();
        FixedIncomeInfo info = null;
        PositionValuationResponse result;
        try {
            result = switch(asset.getType()) {
                case CRYPTO -> market(p,asset.getType(),crypto.quote(asset.getTicker()));
                case TREASURE -> treasury(portfolioId,p);
                case FIXED_INCOME -> {
                    var contract = terms(portfolioId,p.assetId());
                    info = FixedIncomeInfo.from(contract);
                    yield fixed(portfolioId,p,contract);
                }
                default -> {
                    var ref = references.get(asset.getTicker().strip().toUpperCase(java.util.Locale.ROOT));
                    if (market != null && market.pricesEnabled()) {
                        stocks.supported(asset.getTicker());
                        if (ref == null) yield PositionValuationResponse.unavailable(p,asset.getType(),
                                "Sem preço confirmado nas fontes disponíveis.");
                        yield reference(p,asset.getType(),ref);
                    }
                    QuoteService.Snapshot quote;
                    try {
                        quote = stocks.valuation(asset.getTicker());
                    } catch (ExternalIntegrationException | RestClientException | QuoteNotFoundException failure) {
                        if (ref != null) yield reference(p,asset.getType(),ref);
                        throw failure;
                    }
                    var date = quote.referenceTime() == null ? null
                            : quote.referenceTime().atZone(B3TradingCalendar.ZONE).toLocalDate();
                    if (date != null && date.isAfter(LocalDate.now(clock.withZone(B3TradingCalendar.ZONE)))) {
                        if (ref != null) yield reference(p, asset.getType(), ref);
                        throw new IllegalArgumentException("Data de cotação futura");
                    }
                    if (ref != null && (date == null || !date.isAfter(ref.session()))) {
                        if (date == null && !quote.stale() && ref.session().isBefore(lastDue()))
                            ref = new Reference(ref.price(), ref.source(), ref.session(), ref.fetched(),
                                    new DashboardMarket.Alternative(quote.price(), "Brapi", quote.fetchedAt()));
                        yield reference(p,asset.getType(),ref);
                    }
                    if (p.needsNewPrice(date)) yield postEventPriceMissing(p,asset.getType());
                    if (date == null) yield reference(p, asset.getType(),
                            new Reference(quote.price(), "Brapi", null, quote.fetchedAt()));
                    var status = date.isBefore(lastDue()) ? QuoteStatus.STALE : QuoteStatus.CURRENT;
                    String note = quote.stale() ? "Falha ao atualizar o preço. Última referência disponível." : null;
                    yield PositionValuationResponse.valued(p,asset.getType(),quote.price(),p.quantity().multiply(quote.price()),
                            "MARKET",quote.referenceTime(),"Brapi",note,null).withDates(date,quote.fetchedAt())
                            .classified(status, null);
                }
            };
        } catch(ValuationUnavailableException | UnsupportedAssetQuoteException | QuoteNotFoundException e) {
            result = PositionValuationResponse.unavailable(p,asset.getType(),e.getMessage());
        } catch(ExternalIntegrationException | RestClientException e) {
            result = PositionValuationResponse.unavailable(p,asset.getType(),"Fonte de dados temporariamente indisponível");
        } catch(IllegalStateException | IllegalArgumentException e) {
            result = PositionValuationResponse.unavailable(p,asset.getType(),"Dados de avaliação inválidos ou insuficientes");
        }
        return result.withFixedIncome(info);
    }
    private LocalDate lastDue() {
        return market != null ? market.lastDue() : new B3TradingCalendar(clock, "").lastDue(LocalDate.now(clock));
    }

    private Indicative indicative(PositionResponse p, BigDecimal price, String source, Instant fetched) {
        return new Indicative(price, p.quantity().multiply(price).setScale(2, RoundingMode.HALF_UP),
                source, null, fetched);
    }

    private PositionValuationResponse postEventPriceMissing(PositionResponse p, AssetType type) {
        return PositionValuationResponse.unavailable(p,type,"Sem cotação datada a partir do evento de " + p.lastAdjustment() + ".");
    }

    private PositionValuationResponse reference(PositionResponse p, AssetType type, Reference ref) {
        if (p.needsNewPrice(ref.session())) return postEventPriceMissing(p,type);
        if (ref.session() == null) {
            return PositionValuationResponse.unavailable(p, type, "Sem preço datado. Referência apenas indicativa.")
                    .classified(QuoteStatus.INDICATIVE, indicative(p, ref.price(), ref.source(), ref.fetched()));
        }
        var stale = ref.indicative() != null || ref.session().isBefore(lastDue());
        var alt = ref.indicative();
        return PositionValuationResponse.valued(p,type,ref.price(),p.quantity().multiply(ref.price()),
                "MARKET",null,ref.source(),stale ? "Fechamento defasado." : null,null)
                .withDates(ref.session(),ref.fetched())
                .classified(stale ? QuoteStatus.STALE : QuoteStatus.CURRENT, !stale || alt == null ? null
                        : indicative(p, alt.price(), alt.source(), alt.fetched()));
    }

    private PositionValuationResponse market(PositionResponse p,AssetType type,MarketQuote quote) {
        return PositionValuationResponse.valued(p,type,quote.price(),p.quantity().multiply(quote.price()),
                "MARKET",quote.referenceTime(),quote.source(),null,null);
    }
    private ValuationTerms terms(Long portfolioId,Long assetId) {
        var terms=contracts.find(portfolioId,assetId);
        if(terms==null)throw new ValuationUnavailableException("Complemente os dados contratuais para avaliar este ativo");
        return terms;
    }
    private PositionValuationResponse treasury(Long portfolioId,PositionResponse p) {
        var terms=terms(portfolioId,p.assetId());LocalDate today=LocalDate.now(clock);
        if(!terms.treasury())throw new ValuationUnavailableException("Contrato incompatível");
        if(!today.isBefore(terms.maturityDate()))throw new ValuationUnavailableException("Título vencido: concilie o pagamento e a posição");
        if(terms.instrument()==Instrument.TESOURO_RENDA && !today.isBefore(terms.conversionDate()))
            throw new ValuationUnavailableException("RendA+ em fase de pagamentos: amortizações exigem conciliação antes da avaliação");
        return market(p,AssetType.TREASURE,treasury.quote(terms.instrument(),terms.maturityDate(),today));
    }
    private PositionValuationResponse fixed(Long portfolioId,PositionResponse p,ValuationTerms terms) {
        LocalDate today=LocalDate.now(clock);
        if(terms.treasury())throw new ValuationUnavailableException("Contrato incompatível");
        var history=transactions.findByPortfolioIdAndAssetIdOrderByTransactionDateAscIdAsc(portfolioId,p.assetId());
        var buys=history.stream().filter(t->t.getType()==TransactionType.BUY).toList();
        // One issuance/application per asset: a second lot needs its own contractual registration.
        if(buys.isEmpty() || buys.stream().anyMatch(t->!t.getTransactionDate().equals(terms.applicationDate()))
                || history.stream().anyMatch(t->t.getTransactionDate().isAfter(today)))
            throw new ValuationUnavailableException("Aplicações em datas distintas exigem contratos separados por ativo");
        if(!incomes.findByPortfolioIdAndAssetIdAndBaseDateGreaterThanEqualOrderByBaseDateAscIdAsc(
                portfolioId,p.assetId(),terms.applicationDate()).isEmpty())
            throw new ValuationUnavailableException("Contrato com pagamentos: concilie os rendimentos para evitar dupla contagem");
        BigDecimal originalQuantity=buys.stream().map(Transaction::getQuantity).reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal originalPrincipal=buys.stream().map(t->t.getQuantity().multiply(t.getUnitPrice())).reduce(BigDecimal.ZERO,BigDecimal::add);
        BigDecimal principal=originalPrincipal.multiply(p.quantity()).divide(originalQuantity,DecimalFactors.MC);
        LocalDate requestedDate=today.isAfter(terms.maturityDate())?terms.maturityDate():today;
        var confirmed=fixed.latestConfirmedFactor(terms,requestedDate);
        BigDecimal gross=principal.multiply(confirmed.factor(),DecimalFactors.MC);
        BigDecimal unit=gross.divide(p.quantity(),12,RoundingMode.HALF_UP);
        LocalDate reference=confirmed.date();
        String note="Remuneração contratual estimada, sem preço de resgate nem taxas/custódia. Líquido simulado apenas para pessoa física residente confirmada.";
        if (reference.isBefore(requestedDate))
            note+=" CDI pendente: valor calculado somente até "+reference+"; não representa a avaliação de hoje.";
        if(!today.isBefore(terms.maturityDate()))note+=" Vencido: valor limitado ao vencimento; pagamento pendente de conciliação.";
        return PositionValuationResponse.valued(p,AssetType.FIXED_INCOME,unit,gross,"CONTRACTUAL",
                reference.atStartOfDay(clock.getZone()).toInstant(),terms.rateType()==ValuationTerms.RateType.PRE_FIXED?"Contrato":"Contrato / BCB SGS",
                note,fixed.netValue(terms,gross,principal,reference));
    }
}
