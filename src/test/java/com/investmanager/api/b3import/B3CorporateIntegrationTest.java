package com.investmanager.api.b3import;

import com.investmanager.api.asset.*;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.returnrate.*;
import com.investmanager.api.portfoliohistory.service.HistoricalAssetQuoteService;
import com.investmanager.api.position.service.PositionService;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.realizedresult.service.RealizedResultService;
import com.investmanager.api.transaction.*;
import com.investmanager.api.transaction.repository.TransactionRepository;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.investmanager.api.b3import.B3CorporateMovement.Kind.*;
import static com.investmanager.api.b3import.CorporateEffect.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties={"brapi.token=test","jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="})
class B3CorporateIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired B3CorporateService service;
    @Autowired PortfolioRepository portfolios;
    @Autowired AssetRepository assets;
    @Autowired UserRepository users;
    @Autowired TransactionRepository trades;
    @Autowired PositionService positions;
    @Autowired RealizedResultService results;
    @Autowired PortfolioReturnService returns;
    @Autowired PortfolioReturnController controller;
    @MockitoBean com.investmanager.api.income.service.IncomePaymentPolicy policy;
    @Autowired JdbcTemplate db;
    @MockitoBean HistoricalAssetQuoteService history;

    static final LocalDate DAY = LocalDate.of(2025,3,12);
    Portfolio portfolio;
    long owner, id;
    @BeforeEach void setup() {
        when(policy.today()).thenReturn(DAY);
        var user = users.save(new User("Teste",UUID.randomUUID()+"@example.invalid","test"));
        owner = user.getId();
        portfolio = portfolios.save(new Portfolio("Teste","Sintético",user));
        id = portfolio.getId();
    }

    private Asset holding(String ticker, int units) {
        var asset = assets.findByNormalizedTicker(ticker).stream().findFirst().orElseGet(() -> {
            var a = new Asset();
            a.setTicker(ticker); a.setName(ticker); a.setExchange("B3");
            a.setType(ticker.endsWith("11") ? AssetType.FII : AssetType.STOCK);
            return assets.save(a);
        });
        trades.save(new Transaction(portfolio,asset,TransactionType.BUY,BigDecimal.valueOf(units),BigDecimal.TEN,DAY.minusDays(1)));
        return asset;
    }

    private MockMultipartFile file(String... entries) throws Exception {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Movimentação");
            int i=0;
            var lines = new ArrayList<>(List.of("Entrada/Saída;Data;Movimentação;Produto;Instituição;Quantidade;Preço unitário;Valor da Operação"));
            for (var entry : entries) lines.add("Crédito;12/03/2025;"+entry+";-;-");
            for (var line : lines) {
                var row = sheet.createRow(i++);
                int col = 0;
                for (var value : line.split(";")) row.createCell(col++).setCellValue(value);
            }
            book.write(out);
            return new MockMultipartFile("file","mov.xlsx","application/octet-stream",out.toByteArray());
        }
    }

    private Review edit(B3CorporateMovement.Kind kind, String ticker, int qty, int factor, String amount) {
        return new Review(2,kind,DAY,ticker,"",BigDecimal.valueOf(qty),BigDecimal.valueOf(factor),
                BigDecimal.ONE,amount == null ? null : new BigDecimal(amount),"Comunicado sintético");
    }
    private void apply(MockMultipartFile file, Review review) {
        var row = service.preview(id,owner,file,review).rows().getFirst();
        assertThat(row.status()).as(row.reason()).isEqualTo("READY");
        service.confirm(id,owner,file,review,row.token(),true);
    }

    @Test void bonusDoesNotCreateTradeOrDepositAndCanBeReversed() throws Exception {
        var asset = holding("ITSA4",100);
        var file = file("Bonificação em Ativos;ITSA4;Teste;26","Dividendos;ITSA4;Teste;26");
        var edit = edit(BONUS,"ITSA4",26,0,"52");
        assertThat(service.preview(id,owner,file,null).rows()).singleElement().satisfies(r -> assertThat(r.status()).isEqualTo("PENDING"));
        var row = service.preview(id,owner,file,edit).rows().getFirst();
        assertThat(row.before().cost()).isEqualByComparingTo("1000");
        assertThat(row.after().cost()).isEqualByComparingTo("1052");
        assertThatThrownBy(() -> service.confirm(id,owner,file,edit,row.token(),false)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(id,owner,file,edit(BONUS,"ITSA4",26,0,"80"),row.token(),true))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(service.audit(id,owner)).isEmpty();
        service.confirm(id,owner,file,edit,row.token(),true);
        assertThatThrownBy(() -> service.confirm(id,owner,file,edit,row.token(),true)).isInstanceOf(ResponseStatusException.class);
        assertThat(service.preview(id,owner,file,null).rows().getFirst().status()).isEqualTo("DUPLICATE");
        assertThat(trades.findByPortfolioIdOrderByTransactionDateAscIdAsc(id)).hasSize(1);
        var held = positions.calculatePositions(id,owner).getFirst();
        assertThat(held.quantity()).isEqualByComparingTo("126");
        assertThat(held.averagePrice()).isEqualByComparingTo("8.35");
        assertThat(positions.calculatePositionByAssetAndDate(id,asset.getId(),DAY.minusDays(1)).quantity()).isEqualByComparingTo("100");
        var daily = new PortfolioDailyMovementsCalculator().calculate(CorporateLedger.all(trades,id),List.of());
        assertThat(daily.getLast().purchases()).isZero();
        var audit = service.audit(id,owner).getFirst();
        assertThat(audit.row().source().line()).isEqualTo(2);
        assertThatThrownBy(() -> service.audit(id,owner+1)).isInstanceOf(PortfolioNotFoundException.class);
        assertThatThrownBy(() -> service.preview(id,owner+1,file,null)).isInstanceOf(PortfolioNotFoundException.class);
        assertThatThrownBy(() -> service.reverse(id,owner+1,audit.id(),"Tentativa",true)).isInstanceOf(PortfolioNotFoundException.class);
        service.reverse(id,owner,audit.id(),"Teste de reversão",true);
        assertThat(positions.calculatePositions(id,owner).getFirst().quantity()).isEqualByComparingTo("100");
        assertThat(service.audit(id,owner).getFirst().reversedAt()).isNotNull();
    }

    @Test void splitNeutralReturnAndSubsequentSaleUsesNewBasis() throws Exception {
        var asset = holding("ALZR11",10);
        var file = file("Atualização;ALZR11;Teste;190");
        assertThat(service.preview(id,owner,file,null).rows().getFirst().status()).isEqualTo("PENDING");
        apply(file,edit(SPLIT,"ALZR11",190,20,null));
        var held = positions.calculatePositions(id,owner).getFirst();
        assertThat(held.quantity()).isEqualByComparingTo("200");
        assertThat(held.totalCost()).isEqualByComparingTo("100");
        assertThat(held.averagePrice()).isEqualByComparingTo("0.50");
        when(history.quotes(anyLong(),any(),anyList(),any(),any(),any())).thenReturn(List.of(
                new HistoricalQuote(DAY.minusDays(1),BigDecimal.TEN),new HistoricalQuote(DAY,new BigDecimal("0.50"))));
        var series = returns.getReturns(id,owner,PortfolioHistoryPeriod.CUSTOM,DAY.minusDays(1),DAY,DAY);
        assertThat(series.totalReturn()).isZero();
        when(history.batch(anyLong(),anyList(),anyList())).thenReturn((a,tr,from,to) -> List.of(
                new HistoricalQuote(DAY.minusDays(1),BigDecimal.TEN), new HistoricalQuote(DAY,new BigDecimal("0.55"))));
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(Long.toString(owner),null);
        var fii = controller.returnsByClass(id,PortfolioHistoryPeriod.ALL,auth).getBody().stream()
                .filter(c -> c.assetClass() == AssetType.FII).findFirst().orElseThrow();
        assertThat(fii.totalReturn()).isEqualByComparingTo("0.10");
        assertThat(fii.assets().getFirst().totalReturn()).isEqualByComparingTo("0.10");
        trades.save(new Transaction(portfolio,asset,TransactionType.SELL,BigDecimal.TEN,BigDecimal.ONE,DAY.plusDays(1)));
        assertThat(results.calculateRealizedResults(id,owner).getFirst().realizedProfitLoss()).isEqualByComparingTo("5");
        var event = service.audit(id,owner).getFirst();
        assertThatThrownBy(() -> service.reverse(id,owner,event.id(),"Venda posterior",true)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void rightsIncompleteMergerUnknownAndDuplicatesNeverCreateHoldings() throws Exception {
        holding("ABCB4",6);
        var file = file("Atualização;ABCB4;Teste;6","Incorporação;BARI11 - RBRX11;Teste;10",
                "Direito de Subscrição;ABCB4;Teste;6","Evento societário não mapeado;ABCB4;Teste;1",
                "Bonificação;ABCB4;Teste;1","Bonificação;ABCB4;Teste;1");
        assertThat(service.preview(id,owner,file,null).rows()).extracting(B3CorporateService.Row::status)
                .containsExactly("PENDING","PENDING","PENDING","PENDING","DUPLICATE","DUPLICATE");
        apply(file,edit(SPLIT,"ABCB4",6,2,null));
        assertThat(positions.calculatePositions(id,owner).getFirst().quantity()).isEqualByComparingTo("12");
        assertThat(db.queryForObject("SELECT count(*) FROM corporate_events WHERE portfolio_id=?",Integer.class,id)).isEqualTo(1);
    }

    @Test void mixedStatementCountsOnlyNonEmptyIgnoredLinesAndRecognizesOriginalB3Labels() throws Exception {
        holding("ABCB4",6);
        var mixed = file("Aplicação;CDB - Banco;Teste;1","Resgate;CDB - Banco;Teste;1",
                "Vencimento;LCI;Teste;1","Juros sobre Capital Próprio;ABCB4;Teste;1",
                "Atualização;CDB - Banco;Teste;1","Amortização;Tesouro Direto;Teste;1",
                "Compra;ABCB4;Teste;1","Venda;ABCB4;Teste;1","Transferência - Liquidação;ABCB4;Teste;1",
                "Taxa de custódia;ABCB4;Teste;1","Não mapeado;ABCB4;Teste;1",
                "Desdobro;ABCB4;Teste;6","Bonificação em Ativos;ITSA4;Teste;26",
                "Cisão;ALZR11;Teste;1","Incorporação;BARI11;Teste;1","Cessão de Direitos;ABCB4;Teste;1",
                "Direitos Não Exercidos;ABCB4;Teste;2","Direito de Subscrição - Não Exercido;ABCB4;Teste;3",
                "Atualização;ALZR11;Teste;190","Exercício de Direito de Subscrição;ABCB4;Teste;6");
        var result = service.preview(id,owner,mixed,null);
        assertThat(result.ignored()).isEqualTo(11);
        assertThat(result.rows()).extracting(r -> r.source().detected())
                .containsExactly(SPLIT,BONUS,SPINOFF,MERGER,ASSIGNMENT,UNEXERCISED,UNEXERCISED,UPDATE,EXERCISE);
        assertThat(result.rows()).allMatch(r -> r.status().equals("PENDING") && r.token() == null);
        assertThat(result.rows().getFirst().source().line()).isEqualTo(13);
        assertThatThrownBy(() -> service.preview(id,owner,mixed,edit(BONUS,"ABCB4",6,0,"10")))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(service.audit(id,owner)).isEmpty();
    }

    @Test void onlyCashAndFixedIncomeMovementsProduceNoPendingEvents() throws Exception {
        var result = service.preview(id,owner,file("Aplicação;CDB;Teste;1","Resgate antecipado;CDB;Teste;1",
                "Juros;CDB;Teste;1","Atualização;CDB12345;Teste;1","Rendimento;ALZR11;Teste;10"),null);
        assertThat(result.rows()).isEmpty();
        assertThat(result.ignored()).isEqualTo(5);
    }

    @Test void confirmedAliasKeepsIdentityAndCrossAssetConversionIsBlocked() throws Exception {
        var asset = holding("NOVA3",10);
        holding("OUTR3",10);
        db.update("""
                INSERT INTO asset_identifiers(exchange,kind,value,asset_id,source,observed_name,effective_date)
                VALUES ('B3','TICKER','ANTA3',?,'TEST','Teste',?)
                """,asset.getId(),DAY);
        var file = file("Alteração de ticker;ANTA3;Teste;10");
        var mismatch = new Review(2,TICKER,DAY,"ANTA3","OUTR3",BigDecimal.TEN,null,null,null,"Ata de teste");
        assertThat(service.preview(id,owner,file,mismatch).rows().getFirst().status()).isEqualTo("PENDING");
        apply(file,new Review(2,TICKER,DAY,"ANTA3","NOVA3",BigDecimal.TEN,null,null,null,"Ata de teste"));
        assertThat(positions.calculatePositionByAsset(id,asset.getId()).quantity()).isEqualByComparingTo("10");
        assertThat(service.audit(id,owner).getFirst().row().review().origin()).isEqualTo("ANTA3");
    }

    @Test void chronologicalEventsMustBeReversedInOrder() throws Exception {
        holding("ORDE3",10);
        apply(file("Bonificação;ORDE3;Teste;1"),edit(BONUS,"ORDE3",1,0,"0"));
        long first = service.audit(id,owner).getFirst().id();
        apply(file("Bonificação;ORDE3;Teste;2"),new Review(2,BONUS,DAY.plusDays(1),"ORDE3","",
                BigDecimal.valueOf(2),null,null,BigDecimal.TEN,"Novo comunicado"));
        long second = service.audit(id,owner).getFirst().id();
        assertThatThrownBy(() -> service.reverse(id,owner,first,"Revisão",true)).isInstanceOf(ResponseStatusException.class);
        service.reverse(id,owner,second,"Revisão",true);
        service.reverse(id,owner,first,"Revisão",true);
        assertThat(positions.calculatePositions(id,owner).getFirst().quantity()).isEqualByComparingTo("10");
    }

    @Test void groupingSeparatesFractionsAndCashHasExplicitSign() {
        var prior = new PositionService.Balance(BigDecimal.TEN,new BigDecimal("100"));
        var grouping = new Review(2,GROUP,DAY,"ABCB4","",new BigDecimal("5"),BigDecimal.ONE,
                new BigDecimal("2"),null,"Documento");
        var grouped = CorporateEffect.calculate(grouping,prior,"STOCK").after(prior);
        assertThat(grouped.average()).isEqualByComparingTo("20");
        assertThat(grouped.cost()).isEqualByComparingTo("100");
        assertThatThrownBy(() -> CorporateEffect.calculate(grouping,
                new PositionService.Balance(new BigDecimal("11"),BigDecimal.TEN),"STOCK")).hasMessageContaining("Fração");
        var exercise = CorporateEffect.calculate(edit(EXERCISE,"ABCB4",6,0,"42"),prior,"STOCK");
        assertThat(exercise.flow()).isEqualByComparingTo("42");
        assertThat(exercise.after(prior).cost()).isEqualByComparingTo("142");
        var repayment = CorporateEffect.calculate(edit(AMORTIZATION,"ALZR11",10,0,"15"),prior,"FII");
        assertThat(repayment.flow()).isEqualByComparingTo("-15");
        assertThat(repayment.after(prior).cost()).isEqualByComparingTo("85");
    }
}
