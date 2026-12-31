package com.investmanager.api.asset.discovery;
import com.investmanager.api.asset.*;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.auth.security.JwtService;
import com.investmanager.api.broker.*;
import com.investmanager.api.broker.repository.BrokerRepository;
import com.investmanager.api.portfolio.*;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.transaction.*;
import com.investmanager.api.transaction.dto.*;
import com.investmanager.api.transaction.repository.TransactionRepository;
import com.investmanager.api.transaction.service.*;
import com.investmanager.api.portfoliohistory.returnrate.*;
import com.investmanager.api.position.exception.InsufficientPositionException;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "brapi.token=test-token","jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="})
@Testcontainers
class InstrumentOperationsIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired AssetRepository assets;
    @Autowired TransactionRepository transactions;
    @Autowired PortfolioRepository portfolios;
    @Autowired UserRepository users;
    @Autowired BrokerRepository brokers;
    @Autowired TransactionOperationsService operations;
    @Autowired TransactionService accounting;
    @Autowired SaleOptionsService saleOptions;
    @Autowired InstrumentIdentityService identities;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired JwtService jwt;
    @Autowired Environment environment;
    @MockitoBean BrapiCatalogClient catalog;
    User user, other;
    Portfolio portfolio;
    Broker broker;
    String token;
    final LocalDate date=LocalDate.of(2026,9,1);
    @BeforeEach void setup() {
        // Exclusively the synthetic @ServiceConnection database.
        jdbc.execute("TRUNCATE transactions, incomes, portfolio_asset_locks, portfolios, assets, brokers, users RESTART IDENTITY CASCADE");
        user=users.save(new User("Discovery", "discovery@test.local", "test"));
        other=users.save(new User("Other", "other@test.local", "test"));
        portfolio=portfolios.save(new Portfolio("Discovery", "Test", user));
        broker=new Broker(); broker.setName("Test"); broker=brokers.save(broker); token=jwt.generateToken(user);
        when(catalog.confirm(anyString())).thenAnswer(inv -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return evidence(inv.getArgument(0),null,List.of());
        });
    }
    InstrumentEvidence evidence(String ticker,String isin,List<InstrumentEvidence.Alias> aliases) {
        return new InstrumentEvidence(ticker,"Test "+ticker,AssetType.STOCK,"B3",isin,aliases,"BRAPI",true);
    }
    PurchaseRequest request(String ticker) { return new PurchaseRequest(portfolio.getId(),ticker,broker.getId(),BigDecimal.TEN,BigDecimal.TEN,date); }
    Asset register(InstrumentEvidence evidence) { return new TransactionTemplate(manager).execute(s -> identities.registerConfirmed(evidence)); }
    Asset legacy(String ticker,AssetType type,String exchange) {
        Asset a=new Asset(); a.setTicker(ticker);a.setName(ticker);a.setType(type);a.setExchange(exchange);return assets.save(a);
    }
    @Test void searchDoesNotWriteAndPurchaseCreatesAtomically() throws Exception {
        when(catalog.search("PETR",1,10)).thenReturn(new BrapiCatalogClient.Page(List.of(evidence("PETR4",null,List.of())),1,false));
        var search=http("GET","/api/v1/assets/search?query=PETR",null,token);
        assertThat(search.statusCode()).isEqualTo(200); assertThat(search.body()).contains("PETR4","assetId");
        assertThat(assets.count()).isZero(); assertThat(transactions.count()).isZero();
        var buy=http("POST","/api/v1/transactions/purchases",purchaseJson("PETR4"),token);
        assertThat(buy.statusCode()).as(buy.body()).isEqualTo(201);
        assertThat(assets.count()).isEqualTo(1); assertThat(transactions.count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from asset_identifiers",Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select recorded_ticker from transactions",String.class)).isEqualTo("PETR4");
    }
    @Test void failedPurchaseRollsBackAssetAndIdentifiers() {
        var bad=new PurchaseRequest(portfolio.getId(),"PETR4",9999L,BigDecimal.TEN,BigDecimal.TEN,date);
        assertThatThrownBy(() -> operations.purchase(bad,user.getId())).isInstanceOf(com.investmanager.api.broker.exception.BrokerNotFoundException.class);
        assertThat(assets.count()).isZero();assertThat(transactions.count()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from asset_identifiers",Long.class)).isZero();
    }
    @Test void providerOutageOrInactiveInstrumentCannotRegisterAnything() {
        when(catalog.confirm("PETR4")).thenThrow(new InstrumentException(503,"INSTRUMENT_CATALOG_UNAVAILABLE","Catálogo indisponível"));
        assertThatThrownBy(() -> operations.purchase(request("PETR4"),user.getId())).isInstanceOf(InstrumentException.class);
        doThrow(InstrumentException.ineligible()).when(catalog).confirm("PETR4");
        assertThatThrownBy(() -> operations.purchase(request("PETR4"),user.getId())).isInstanceOf(InstrumentException.class);
        assertThat(assets.count()).isZero(); assertThat(transactions.count()).isZero();
    }
    @Test void simultaneousPurchasesReuseOneAssetAcrossPortfolios() throws Exception {
        Portfolio second=portfolios.save(new Portfolio("Second","Test",user));
        CyclicBarrier ready=new CyclicBarrier(4);
        when(catalog.confirm("PETR4")).thenAnswer(inv -> { assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse(); ready.await(10,TimeUnit.SECONDS); return evidence("PETR4",null,List.of()); });
        try (var pool=Executors.newFixedThreadPool(4)) {
            List<Future<TransactionResponse>> futures=new ArrayList<>();
            for(int i=0;i<4;i++) { long portfolioId=i%2==0?portfolio.getId():second.getId();
                futures.add(pool.submit(() -> operations.purchase(new PurchaseRequest(portfolioId,"PETR4",broker.getId(),BigDecimal.TEN,BigDecimal.TEN,date),user.getId()))); }
            Set<Long> ids=new HashSet<>();for(var f:futures)ids.add(f.get(20,TimeUnit.SECONDS).assetId());
            assertThat(ids).hasSize(1);
        }
        assertThat(assets.count()).isEqualTo(1);assertThat(transactions.count()).isEqualTo(4);
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date).getFirst().quantityAtDate()).isEqualByComparingTo("20");
    }
    @Test void exactLegacyIdentityIsReusedButAmbiguousLegacyRowsRequireReview() {
        Asset original=legacy(" petr4 ",AssetType.STOCK,null);
        assertThat(operations.purchase(request("PETR4"),user.getId()).assetId()).isEqualTo(original.getId());
        legacy("PETR4",AssetType.STOCK,"B3");
        assertThatThrownBy(() -> operations.purchase(request("PETR4"),user.getId())).isInstanceOf(InstrumentException.class)
                .extracting(e -> ((InstrumentException)e).status()).isEqualTo(409);
        assertThat(transactions.count()).isEqualTo(1);
    }
    @Test void verifiedRenameReusesIdentityAndKeepsHistoricalTickerAndOrigin() throws Exception {
        var first=operations.purchase(request("VIIA3"),user.getId());
        when(catalog.confirm("BHIA3")).thenReturn(evidence("BHIA3",null,List.of(new InstrumentEvidence.Alias("VIIA3",date.plusDays(1)))));
        var renamed=operations.purchase(request("BHIA3"),user.getId());
        assertThat(renamed.assetId()).isEqualTo(first.assetId());assertThat(renamed.assetTicker()).isEqualTo("BHIA3");
        assertThat(accounting.findById(first.id(),user.getId()).assetTicker()).isEqualTo("VIIA3");
        assertThat(identities.identifiers(first.assetId())).extracting(InstrumentIdentityService.Identifier::value).containsExactly("BHIA3","VIIA3");
        var identitiesHttp = http("GET", "/api/v1/assets/" + first.assetId() + "/identifiers", null, token);
        assertThat(identitiesHttp.statusCode()).isEqualTo(200);
        assertThat(identitiesHttp.body()).contains("VIIA3", "BHIA3", "TICKER").doesNotContain("assetId");
        assertThat(assets.count()).isEqualTo(1);
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date).getFirst().quantityAtDate()).isEqualByComparingTo("20");
    }
    @Test void isinReconcilesVerifiedRenameAndConflictingIsinDoesNotMerge() {
        Asset first=register(evidence("AAAA3","BRAAAAACNOR0",List.of()));
        assertThat(register(evidence("BBBB3","BRAAAAACNOR0",List.of())).getId()).isEqualTo(first.getId());
        assertThatThrownBy(() -> register(evidence("BBBB3","BRBBBBACNOR0",List.of()))).isInstanceOf(InstrumentException.class);
        assertThat(assets.count()).isEqualTo(1);
        assertThat(identities.identifiers(first.getId())).hasSize(3);
    }
    @Test void differentTickersWithoutIsinOrConfirmedAliasesRemainDifferent() {
        Asset a=register(evidence("AAAA3",null,List.of())); Asset b=register(evidence("BBBB3",null,List.of()));
        assertThat(a.getId()).isNotEqualTo(b.getId());assertThat(assets.count()).isEqualTo(2);
    }
    @Test void knownSeparateAssetsAreNeverMergedByRenameOrClassConflict() {
        register(evidence("AAAA3",null,List.of()));register(evidence("BBBB3",null,List.of()));
        assertThatThrownBy(() -> register(evidence("BBBB3",null,List.of(new InstrumentEvidence.Alias("AAAA3",date)))))
                .isInstanceOf(InstrumentException.class);
        assertThatThrownBy(() -> register(new InstrumentEvidence("AAAA3","Test",AssetType.FII,"B3",null,List.of(),"OTHER_SOURCE",true)))
                .isInstanceOf(InstrumentException.class);
        assertThat(assets.count()).isEqualTo(2);
    }
    @Test void historicalPositionExhaustedByFutureSaleIsNotEligible() {
        var buy=operations.purchase(request("PETR4"),user.getId());
        accounting.create(new TransactionRequest(portfolio.getId(),buy.assetId(),broker.getId(),TransactionType.SELL,BigDecimal.TEN,BigDecimal.TEN,date.plusDays(10)),user.getId());
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date.plusDays(10))).isEmpty();
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date)).isEmpty();
        assertThatThrownBy(() -> operations.create(new TransactionRequest(portfolio.getId(),buy.assetId(),broker.getId(),TransactionType.SELL,BigDecimal.ONE,BigDecimal.TEN,date),user.getId()))
                .isInstanceOf(InsufficientPositionException.class);
        assertThat(transactions.count()).isEqualTo(2);
    }
    @Test void sameDayIncludesAllCommittedOperationsAndSellNeedsNoCatalog() {
        var buy=operations.purchase(request("PETR4"),user.getId());
        clearInvocations(catalog);
        doThrow(InstrumentException.ineligible()).when(catalog).confirm(anyString());
        operations.create(new TransactionRequest(portfolio.getId(),buy.assetId(),broker.getId(),TransactionType.SELL,BigDecimal.ONE,BigDecimal.TEN,date),user.getId());
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date).getFirst().quantityAtDate()).isEqualByComparingTo("9");
        assertThat(saleOptions.find(portfolio.getId(),user.getId(),date.minusDays(1))).isEmpty();
        verifyNoInteractions(catalog);
    }
    @Test void legacyBuyEndpointCannotBypassEligibilityAndNonB3IsSeparate() {
        Asset stock=legacy("PETR4",AssetType.STOCK,"B3"); when(catalog.confirm("PETR4")).thenThrow(InstrumentException.ineligible());
        assertThatThrownBy(() -> operations.create(new TransactionRequest(portfolio.getId(),stock.getId(),broker.getId(),TransactionType.BUY,BigDecimal.ONE,BigDecimal.ONE,date),user.getId()))
                .isInstanceOf(InstrumentException.class);
        clearInvocations(catalog);
        for(AssetType type:List.of(AssetType.CRYPTO,AssetType.FIXED_INCOME,AssetType.TREASURE)) {
            Asset asset=legacy(type==AssetType.CRYPTO?"BTC":type.name(),type,"OTHER");
            operations.create(new TransactionRequest(portfolio.getId(),asset.getId(),broker.getId(),TransactionType.BUY,BigDecimal.ONE,BigDecimal.ONE,date),user.getId());
        }
        verifyNoInteractions(catalog);assertThat(transactions.count()).isEqualTo(3);
    }
    @Test void sellDoesNotQueryCatalogButRejectsInvalidClassIdentity() {
        Asset invalidCrypto = legacy("UNKNOWNCOIN", AssetType.CRYPTO, "OTHER");
        assertThatThrownBy(() -> operations.create(new TransactionRequest(portfolio.getId(), invalidCrypto.getId(),
                broker.getId(), TransactionType.SELL, BigDecimal.ONE, BigDecimal.ONE, date), user.getId()))
                .isInstanceOf(InstrumentException.class);
        verifyNoInteractions(catalog);
        assertThat(transactions.count()).isZero();
    }

    @Test void unauthorizedPortfolioCannotQueryOrRegisterAndEndpointsRequireAuthentication() throws Exception {
        assertThatThrownBy(() -> operations.purchase(request("PETR4"),other.getId())).isInstanceOf(com.investmanager.api.portfolio.exception.PortfolioNotFoundException.class);
        assertThatThrownBy(() -> saleOptions.find(portfolio.getId(),other.getId(),date)).isInstanceOf(com.investmanager.api.portfolio.exception.PortfolioNotFoundException.class);
        verifyNoInteractions(catalog);assertThat(assets.count()).isZero();
        assertThat(http("GET","/api/v1/assets/search?query=PETR",null,null).statusCode()).isIn(401,403);
        assertThat(http("POST","/api/v1/transactions/purchases",purchaseJson("PETR4"),null).statusCode()).isIn(401,403);
        assertThat(http("GET","/api/v1/transactions/portfolio/"+portfolio.getId()+"/sale-options?date=2026-09-01",null,jwt.generateToken(other)).statusCode()).isEqualTo(404);
    }
    @Test void restValidationRejectsMalformedRequestsWithoutWrites() throws Exception {
        assertThat(http("POST","/api/v1/transactions/purchases",purchaseJson("BTC"),token).statusCode()).isEqualTo(400);
        assertThat(http("POST","/api/v1/transactions/purchases",purchaseJson("PETR4").replace("\"quantity\":10","\"quantity\":0"),token).statusCode()).isEqualTo(400);
        assertThat(http("GET","/api/v1/transactions/portfolio/"+portfolio.getId()+"/sale-options?date=invalid",null,token).statusCode()).isEqualTo(400);
        verifyNoInteractions(catalog);assertThat(transactions.count()).isZero();
    }
    @Test void pagedHistoryFiltersAndExportUseSameAuthorizedSnapshotRules() throws Exception {
        Asset asset = legacy("WEGE3", AssetType.STOCK, "B3");
        asset.setName("Motores Elétricos");
        assets.save(asset);
        Broker second = new Broker();
        second.setName("Segunda");
        brokers.save(second);
        jdbc.update("""
                INSERT INTO transactions(portfolio_id,asset_id,recorded_ticker,broker_id,type,quantity,unit_price,transaction_date)
                SELECT ?,?,case when n=1 then 'ORIG3' else 'WEGE3' end,
                       case when n%4<2 then ? else ? end,case when n%2=0 then 'SELL' else 'BUY' end,
                       1.00000001,2.00000001,date '2026-01-01'+((n-1)/10)
                  FROM generate_series(1,1000) n
                """,portfolio.getId(),asset.getId(),broker.getId(),second.getId());
        jdbc.update("""
                WITH batch AS (INSERT INTO b3_import_batches(portfolio_id,user_id,content_sha256,source_filename,row_count)
                               VALUES (?,?,repeat('a',64),'demo.xlsx',1) RETURNING id)
                INSERT INTO b3_import_batch_rows(batch_id,excel_row,transaction_id) SELECT id,2,1000 FROM batch
                """, portfolio.getId(),user.getId());
        String path = "/api/v1/transactions/portfolio/"+portfolio.getId()+"/history";
        var mapper = JsonMapper.builder().build();
        var first = http("GET",path,null,token);
        assertThat(first.statusCode()).isEqualTo(200);
        var page = mapper.readTree(first.body());
        assertThat(page.path("total").asInt()).isEqualTo(1000);
        assertThat(page.path("items").size()).isEqualTo(20);
        var top = page.path("items").get(0);
        assertThat(top.path("id").asInt()).isEqualTo(1000);
        assertThat(top.path("imported").asBoolean()).isTrue();
        assertThat(top.path("total").asText()).isEqualTo("2.0000000300000001");
        assertThat(page.path("items").get(19).path("id").asInt()).isEqualTo(981);
        for (int size : List.of(10,20,50,100)) {
            var last = mapper.readTree(http("GET",path+"?page=101&size="+size,null,token).body());
            assertThat(last.path("page").asInt()).isEqualTo(1000/size);
            assertThat(last.path("items").size()).isEqualTo(size);
            assertThat(last.path("items").get(size-1).path("assetTicker").asText()).isEqualTo("ORIG3");
        }
        String filter = "?search=mOtOrEs&type=BUY&brokerId="+broker.getId()+"&from=2026-01-01&to=2026-01-20";
        var filtered = mapper.readTree(http("GET",path+filter,null,token).body());
        assertThat(filtered.path("total").asInt()).isEqualTo(50);
        var all = mapper.readTree(http("GET",path+"/export"+filter,null,token).body());
        assertThat(all.size()).isEqualTo(50);
        for (int i=0;i<50;i++) assertThat(all.get(i).path("id").asInt()).isEqualTo(197-i*4);
        assertThat(mapper.readTree(http("GET",path+"?search=orig3",null,token).body()).path("total").asInt()).isOne();
        assertThat(http("GET",path+"?size=500",null,token).statusCode()).isEqualTo(400);
        assertThat(http("GET",path+"?from=2026-05-01&to=2026-03-01",null,token).statusCode()).isEqualTo(400);
        for (String endpoint : List.of(path,path+"/export"))
            assertThat(http("GET",endpoint,null,jwt.generateToken(other)).statusCode()).isEqualTo(404);
        jdbc.update("UPDATE transactions SET reversed_at=now() WHERE id=1000");
        assertThat(mapper.readTree(http("GET",path,null,token).body()).path("total").asInt()).isEqualTo(999);
        assertThat(mapper.readTree(http("GET",path+"/export",null,token).body()).size()).isEqualTo(999);
        verifyNoInteractions(catalog);
    }

    private InstrumentException offline() {
        return new InstrumentException(503, "INSTRUMENT_CATALOG_UNAVAILABLE", "Catálogo indisponível");
    }

    @Test void wegeDiscoveryAndPurchaseSurviveCatalogOutageWithoutCreatingAnotherAsset() throws Exception {
        when(catalog.search("WEGE3",1,10)).thenReturn(new BrapiCatalogClient.Page(
                List.of(evidence("WEGE3",null,List.of())),1,false)).thenThrow(offline());
        String path = "/api/v1/assets/search?query=WEGE3";
        assertThat(http("GET",path,null,token).body()).contains("WEGE3","\"catalogUnavailable\":false");
        var first = operations.purchase(request("WEGE3"),user.getId());
        var local = http("GET",path,null,token);
        assertThat(local.statusCode()).isEqualTo(200);
        assertThat(local.body()).contains("WEGE3","\"localOnly\":true","\"catalogUnavailable\":true");
        doThrow(offline()).when(catalog).confirm("WEGE3");
        assertThat(operations.purchase(request("WEGE3"),user.getId()).assetId()).isEqualTo(first.assetId());
        assertThat(operations.create(new TransactionRequest(portfolio.getId(),first.assetId(),broker.getId(),
                TransactionType.BUY,BigDecimal.ONE,BigDecimal.TEN,date),user.getId()).assetId()).isEqualTo(first.assetId());
        assertThat(assets.count()).isOne();
        assertThat(transactions.count()).isEqualTo(3);
    }

    private String documented(String ticker) {
        return purchaseJson(ticker).replace("\"ticker\":", """
                "assetType":"STOCK","document":{"name":"WEG","confirmed":true},"ticker":
                """);
    }
    private HttpResponse<String> purchase(String body) throws Exception {
        return http("POST","/api/v1/transactions/purchases",body,token);
    }

    @Test void manualNeedsDocumentationValidClassAndUnambiguousIdentity() throws Exception {
        when(catalog.search("WEGE3",1,10)).thenThrow(offline());
        assertThat(http("GET","/api/v1/assets/search?query=WEGE3",null,token).body())
                .contains("\"items\":[]","\"catalogUnavailable\":true");
        String data = documented("WEGE3");
        assertThat(purchase(data.replace("true","false")).statusCode()).isEqualTo(400);
        assertThat(purchase(data.replace("STOCK","ETF")).statusCode()).isEqualTo(422);
        assertThat(http("POST","/api/v1/transactions/purchases",data,jwt.generateToken(other)).statusCode()).isEqualTo(404);
        assertThat(assets.count()).isZero();
        assertThat(purchase(data).statusCode()).isEqualTo(201);
        assertThat(purchase(data).statusCode()).isEqualTo(201);
        assertThat(assets.count()).isOne();
        assertThat(identities.identifiers(assets.findAll().getFirst().getId()).getFirst().source()).isEqualTo("PURCHASE_DOCUMENT");
        assertThat(purchase(data.replace("\"ticker\":","\"expectedAssetId\":999,\"ticker\":")).statusCode()).isEqualTo(409);
        legacy(" wege3 ",AssetType.STOCK,null);
        assertThat(purchase(data).statusCode()).isEqualTo(409);
        assertThat(transactions.count()).isEqualTo(2);
        verify(catalog,never()).confirm(anyString());
    }

    @Test void documentUsesHistoricalAliasOnlyBeforeRenameAndCannotInferAnotherByIsin() throws Exception {
        Asset known = register(evidence("NEWW3","BRNEWWACNOR0",List.of(new InstrumentEvidence.Alias("OLDD3",date.plusDays(1)))));
        assertThat(purchase(documented("OLDD3")).statusCode()).isEqualTo(201);
        assertThat(purchase(documented("OLDD3").replace("09-01","09-02")).statusCode()).isEqualTo(422);
        assertThat(purchase(documented("WEGE3").replace("\"name\":","\"isin\":\"BRNEWWACNOR0\",\"name\":")).statusCode()).isEqualTo(409);
        assertThat(transactions.findAll().getFirst().getAsset().getId()).isEqualTo(known.getId());
        assertThat(transactions.findAll().getFirst().getRecordedTicker()).isEqualTo("OLDD3");
        assertThat(assets.count()).isOne();
        verifyNoInteractions(catalog);
    }

    private String fixed(String number, int percent) {
        return """
            {"portfolioId":%d,"brokerId":%d,"quantity":1,"unitPrice":1750.35,"transactionDate":"2026-09-01",
             "assetType":"FIXED_INCOME","terms":{"instrument":"CDB","applicationDate":"2026-09-01",
             "maturityDate":"2028-09-01","issuer":"Itaú","identifier":"%s","liquidity":"No vencimento",
             "applicationId":"%s","rateType":"CDI_PERCENT","cdiPercent":%d,"dayCount":"BUSINESS_252","bulletPaymentConfirmed":true}}
            """.formatted(portfolio.getId(), broker.getId(), number, UUID.randomUUID(), percent);
    }

    @Autowired com.investmanager.api.valuation.ValuationContractService contracts;
    @Autowired com.investmanager.api.realizedresult.service.RealizedResultService realized;
    @Autowired com.investmanager.api.position.service.PositionService positions;

    private Long invest(String product, String identifier, String liquidity) throws Exception {
        String body = fixed(identifier, 105).replace("CDB",product).replace("1750.35","1000")
                .replace("2026-09-01","2024-09-02").replace("2028-09-01","2026-09-02")
                .replace("No vencimento",liquidity).replace("BUSINESS_252","ACT_365")
                .replace("CDI_PERCENT","PRE_FIXED").replace("\"cdiPercent\":105","\"annualRate\":10");
        var result = purchase(body);
        assertThat(result.statusCode()).isEqualTo(201);
        return JsonMapper.builder().build().readTree(result.body()).path("assetId").asLong();
    }

    private static final String REDEEM = "/api/v1/transactions/redemptions";
    private String redemption(Long asset, String date, String amount) {
        return """
            {"portfolioId":%d,"assetId":%d,"transactionDate":"%s","total":%s,"amount":%s,"confirmResident":true}
            """.formatted(portfolio.getId(),asset,date,amount == null,amount).strip();
    }
    private RedemptionService.Preview quote(String request) throws Exception {
        var response = http("POST",REDEEM+"/preview",request,token);
        assertThat(response.statusCode()).isEqualTo(200);
        return JsonMapper.builder().build().readValue(response.body(),RedemptionService.Preview.class);
    }
    private int confirm(String request, RedemptionService.Preview preview) throws Exception {
        return http("POST",REDEEM,request.replace("}",",\"reference\":\""+preview.reference()+"\"}"),token).statusCode();
    }

    @Test void redeemPartialThenMaturityPreservesOtherLotsReturnsAndCost() throws Exception {
        Long id = invest("CDB","C1","Diária");
        Long second = invest("CDB","C2","No vencimento");
        var partial = redemption(id,"2025-09-02","440.00");
        var p = quote(partial);
        assertThat(p.balance()).isEqualByComparingTo("1100");
        assertThat(p.brokerId()).isEqualTo(broker.getId());
        assertThat(p.cost()).isEqualByComparingTo("400");
        assertThat(p.earnings()).isEqualByComparingTo("40");
        assertThat(p.taxes().iof()).isZero();
        assertThat(p.taxes().ir()).isEqualByComparingTo("7");
        assertThat(p.taxes().net()).isEqualByComparingTo("433");
        assertThat(p.remaining()).isEqualByComparingTo("660");
        assertThat(confirm(partial,p)).isEqualTo(201);
        assertThat(confirm(partial,p)).isEqualTo(409);
        var position = positions.calculatePositionByAsset(portfolio.getId(),id);
        assertThat(position.quantity()).isEqualByComparingTo("0.6");
        assertThat(position.totalCost()).isEqualByComparingTo("600");
        var history = transactions.findByPortfolioIdAndAssetIdOrderByTransactionDateAscIdAsc(portfolio.getId(),id);
        var flow = new PortfolioDailyMovementsCalculator().calculate(history,List.of()).getLast();
        assertThat(flow.sales()).isEqualByComparingTo("440");
        assertThat(new PortfolioDailyReturnCalculator().calculate(new PortfolioDailyReturnInput(flow.date(),
                new BigDecimal("1100"),p.remaining(),flow.purchases(),flow.sales(),flow.incomes()))).isZero();
        var total = redemption(id,"2026-09-02",null);
        var last = quote(total);
        assertThat(last.balance()).isEqualByComparingTo("726");
        assertThat(last.taxes().ir()).isEqualByComparingTo("18.90");
        assertThat(last.remaining()).isZero();
        assertThat(confirm(total,last)).isEqualTo(201);
        var result = realized.calculateRealizedResults(portfolio.getId(),user.getId()).getFirst();
        assertThat(result.totalSoldCost()).isEqualByComparingTo("1000");
        assertThat(result.realizedProfitLoss()).isEqualByComparingTo("166");
        var mapper = JsonMapper.builder().build();
        var path = "/api/v1/transactions/portfolio/" + portfolio.getId() + "/history?type=SELL&from=2025-09-02";
        var sales = mapper.readTree(http("GET", path, null, token).body()).path("items");
        assertThat(sales.size()).isEqualTo(2);
        assertThat(sales.get(0).path("fullRedemption").asBoolean()).isTrue();
        assertThat(sales.get(0).path("quantity").asText()).isEqualTo("0.60000000");
        assertThat(sales.get(1).path("fullRedemption").asBoolean(true)).isFalse();
        assertThat(sales.get(1).path("total").asText()).isEqualTo("440.00");
        var options = saleOptions.find(portfolio.getId(),user.getId(),LocalDate.parse("2026-09-02"));
        assertThat(options).extracting(SaleOptionsService.Option::assetId).containsExactly(second);
        assertThat(positions.calculatePositionByAsset(portfolio.getId(),second).totalCost()).isEqualByComparingTo("1000");
    }

    @Test void redeemRequiresAuthorizationLiquidityBalanceAndCurrentPreview() throws Exception {
        var id = invest("CDB","C1","Diária após 90 dias");
        var request = redemption(id,"2025-09-02","100");
        assertThat(http("POST",REDEEM+"/preview",request,jwt.generateToken(other)).statusCode()).isEqualTo(404);
        assertThat(http("POST",REDEEM,request,token).statusCode()).isEqualTo(400);
        assertThat(quote(request.replace("true","false")).taxes()).isNull();
        assertThat(quote(redemption(id,"2024-10-01","50")).restriction()).contains("Carência");
        assertThat(quote(redemption(id,"2025-09-02","1100.01")).restriction()).contains("insuficiente");
        assertThat(quote(redemption(id,"2026-09-02","10")).restriction()).contains("total");
        assertThat(quote(redemption(id,"2026-09-03",null)).restriction()).contains("vencimento");
        assertThat(confirm(redemption(id,"2025-09-02","250"),quote(request))).isEqualTo(409);
        assertThatThrownBy(() -> operations.create(new TransactionRequest(portfolio.getId(),id,broker.getId(),
                TransactionType.SELL,BigDecimal.ONE,BigDecimal.ONE,date),user.getId())).hasMessageContaining("resgate");
        assertThat(transactions.count()).isOne();
    }

    @Test void redeemLettersOnlyAfterMinimumAndWithoutResidentTaxes() throws Exception {
        for (String product : List.of("LCI","LCA")) {
            var id = invest(product,product+"01","Diária");
            assertThat(quote(redemption(id,"2025-03-03",null)).restriction()).contains("mínimo");
            var request = redemption(id,"2025-09-02","550");
            var p = quote(request);
            assertThat(p.taxes().ir()).isZero();
            assertThat(p.taxes().iof()).isZero();
            assertThat(p.taxes().net()).isEqualByComparingTo("550");
            assertThat(confirm(request,p)).isEqualTo(201);
        }
    }

    @Test void redemptionLabelsUseTheContractHistoryAcrossPagesAndSameDayTrades() throws Exception {
        Long id = invest("LCI","LOT1","Diária");
        invest("LCA","LOT2","Diária");
        for (int i=0; i<10; i++) {
            String partial = redemption(id,"2025-09-02","55");
            assertThat(confirm(partial, quote(partial))).isEqualTo(201);
        }
        String total = redemption(id,"2025-09-02",null);
        assertThat(confirm(total, quote(total))).isEqualTo(201);
        var mapper = JsonMapper.builder().build();
        var path = "/api/v1/transactions/portfolio/" + portfolio.getId() + "/history?type=SELL&size=10&page=";
        var first = mapper.readTree(http("GET",path+"1",null,token).body()).path("items");
        var second = mapper.readTree(http("GET",path+"2",null,token).body()).path("items");
        assertThat(first.size()).isEqualTo(10);
        assertThat(second.size()).isOne();
        assertThat(first.get(0).path("fullRedemption").asBoolean()).isTrue();
        for (int i=1; i<10; i++) assertThat(first.get(i).path("fullRedemption").asBoolean(true)).isFalse();
        assertThat(second.get(0).path("fullRedemption").asBoolean(true)).isFalse();
    }

    @Test void redeemFractionalCentsAndContractualRestrictions() throws Exception {
        var locked = invest("CDB","L1","No vencimento");
        assertThat(quote(redemption(locked,"2025-09-02",null)).restriction()).contains("apenas no vencimento");
        var ambiguous = invest("CDB","L2","Mediante análise do emissor");
        assertThat(quote(redemption(ambiguous,"2025-09-02","100")).restriction()).contains("não reconhecida");
        var id = invest("CDB","L3","Diária após 90 dias");
        var request = redemption(id,"2024-12-01","123.45");
        var preview = quote(request);
        assertThat(preview.restriction()).isNull();
        assertThat(preview.remaining().add(preview.gross())).isEqualByComparingTo(preview.balance());
        assertThat(confirm(request,preview)).isEqualTo(201);
        assertThat(quote(redemption(id,"2024-12-01",null)).balance()).isEqualByComparingTo(preview.remaining());
        var history = http("GET","/api/v1/transactions/portfolio/"+portfolio.getId()+"/history?type=SELL",null,token);
        assertThat(JsonMapper.builder().build().readTree(history.body()).path("items").get(0).path("total").asText())
                .isEqualTo("123.45");
    }

    @Test void fixedIncomeIdentificationIsScopedToEachExistingContract() throws Exception {
        String first = fixed("ITAU-001",105).replace("CDI_PERCENT","PRE_FIXED")
                .replace("\"cdiPercent\":105", "\"annualRate\":11.75");
        assertThat(purchase(first).statusCode()).isEqualTo(201);
        assertThat(purchase(first.replace("CDB","LCI").replace("ITAU-001","ITAU-002")
                .replace("11.75","12.25").replaceFirst("[a-f0-9-]{36}", UUID.randomUUID().toString())).statusCode()).isEqualTo(201);
        // Simulate a stored contract predating the application UUID, without re-registering it.
        jdbc.update("UPDATE valuation_contracts SET terms_json=(terms_json::jsonb - 'applicationId')::text WHERE portfolio_id=?", portfolio.getId());
        String ledger = "/api/v1/transactions/portfolio/" + portfolio.getId();
        String positions = "/api/v1/portfolios/" + portfolio.getId() + "/positions";
        var mapper = JsonMapper.builder().build();
        for (String path : List.of(ledger+"/history", ledger+"/sale-options?date=2026-09-02",
                positions+"?includeFixedIncome=true", positions+"/valuations")) {
            var response = http("GET",path,null,token);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.body()).doesNotContain("applicationId", "brazilResidentIndividual");
            var payload = mapper.readTree(response.body());
            var rows = payload.isArray() ? payload : payload.path("items");
            assertThat(rows.size()).as(path).isEqualTo(2);
            var seen = new HashSet<String>();
            for (var row : rows) {
                var info = row.path("fixedIncome");
                assertThat(info.path("issuer").asText()).isEqualTo("Itaú");
                assertThat(info.path("liquidity").asText()).isEqualTo("No vencimento");
                assertThat(info.path("maturityDate").asText()).isEqualTo("2028-09-01");
                seen.add(info.path("instrument").asText()+":"+info.path("identifier").asText()+":"+info.path("annualRate").asText());
            }
            assertThat(seen).containsExactlyInAnyOrder("CDB:ITAU-001:11.75","LCI:ITAU-002:12.25");
            assertThat(http("GET",path,null,jwt.generateToken(other)).statusCode()).isEqualTo(404);
        }
        var filtered = http("GET",ledger+"/history?search=itau-002&size=10",null,token);
        assertThat(filtered.body()).contains("ITAU-002","\"total\":1").doesNotContain("ITAU-001");
        assertThat(assets.count()).isEqualTo(2);
        assertThat(transactions.count()).isEqualTo(2);
        verifyNoInteractions(catalog);
    }

    @Test void separateApplicationsReuseValuationContractsAndPreventReplayOrDisclosure() throws Exception {
        String initial = fixed("ITA-01",101);
        assertThat(purchase(initial).statusCode()).isEqualTo(201);
        assertThat(purchase(initial).statusCode()).isEqualTo(409);
        assertThat(purchase(fixed("ita-01",110)).statusCode()).isEqualTo(409);
        assertThat(purchase(fixed("ITA-02",110)).statusCode()).isEqualTo(201);
        assertThat(assets.count()).isEqualTo(2);
        var buys = transactions.findAll();
        assertThat(buys).hasSize(2).allSatisfy(t -> assertThat(t.getQuantity().multiply(t.getUnitPrice())).isEqualByComparingTo("1750.35"));
        assertThat(buys.stream().map(t -> contracts.get(portfolio.getId(),t.getAsset().getId(),user.getId()).cdiPercent().intValue()))
                .containsExactlyInAnyOrder(101,110);
        assertThat(http("GET","/api/v1/assets",null,jwt.generateToken(other)).body()).doesNotContain("Itaú","ITA-01","ITA-02");
        verifyNoInteractions(catalog);
    }

    @Test void allowsSupportedLettersAndNoIdentifierWithoutMergingSeparateApplications() throws Exception {
        for (String product : List.of("LCI","LCA")) {
            String body = fixed("",98).replace("\"identifier\":\"\",","").replace("CDB",product);
            assertThat(purchase(body).statusCode()).isEqualTo(201);
            assertThat(purchase(body).statusCode()).isEqualTo(409);
        }
        assertThat(assets.count()).isEqualTo(2);
        assertThat(transactions.count()).isEqualTo(2);
        verifyNoInteractions(catalog);
    }

    @Test void documentChecksFundClassAndReusesLegacyRowWithoutProvider() throws Exception {
        Asset known = legacy("TEST11",AssetType.FII,"B3");
        when(catalog.search("TEST",1,10)).thenThrow(offline());
        assertThat(http("GET","/api/v1/assets/search?query=TEST",null,token).body())
                .contains("TEST11","\"assetId\":"+known.getId());
        String data = documented("TEST11").replace("STOCK","FII");
        assertThat(purchase(data).statusCode()).isEqualTo(201);
        assertThat(purchase(data.replace("FII","ETF")).statusCode()).isEqualTo(409);
        assertThat(purchase(documented("ETFF11").replace("STOCK","ETF")).statusCode()).isEqualTo(201);
        assertThat(assets.count()).isEqualTo(2);
        assertThat(transactions.count()).isEqualTo(2);
        verify(catalog,never()).confirm(anyString());
    }

    @Test void contractAndAssetRollbackWhenPurchaseFails() throws Exception {
        assertThat(purchase(fixed("X",100).replace("\"brokerId\":"+broker.getId(),"\"brokerId\":9999")).statusCode()).isEqualTo(404);
        assertThat(purchase(fixed("X",100).replace("2028-09-01","2026-08-01")).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("select count(*) from valuation_contracts",Long.class)).isZero();
        assertThat(assets.count()).isZero();
        assertThat(transactions.count()).isZero();
    }

    @Test void supportedCryptoAndTreasuryDoNotRequireAPreviousAssetOrQuote() throws Exception {
        legacy("BTC",AssetType.CRYPTO,"BINANCE");
        for(String symbol : List.of("BTC","ETH","ETH","SOL")) {
            String data = purchaseJson(symbol).replace("\"ticker\":","\"assetType\":\"CRYPTO\",\"ticker\":");
            assertThat(purchase(data).statusCode()).isEqualTo(symbol.equals("SOL") ? 422 : 201);
        }
        String treasury = purchaseJson("XXX").replace("\"ticker\":\"XXX\"", """
                "assetType":"TREASURE","terms":{"instrument":"TESOURO_SELIC","maturityDate":"2031-03-01"}
                """);
        assertThat(purchase(treasury).statusCode()).isEqualTo(201);
        assertThat(purchase(treasury).statusCode()).isEqualTo(201);
        assertThat(assets.count()).isEqualTo(3);
        assertThat(transactions.count()).isEqualTo(5);
        assertThat(jdbc.queryForObject("select count(*) from valuation_contracts",Long.class)).isOne();
        verifyNoInteractions(catalog);
    }

    String purchaseJson(String ticker) { return """
        {"portfolioId":%d,"ticker":"%s","brokerId":%d,"quantity":10,"unitPrice":10,"transactionDate":"2026-09-01"}
        """.formatted(portfolio.getId(),ticker,broker.getId()); }
    HttpResponse<String> http(String method,String path,String body,String auth) throws Exception {
        try(var client=HttpClient.newHttpClient()) {
            var req=HttpRequest.newBuilder(URI.create("http://localhost:"+environment.getRequiredProperty("local.server.port")+path))
                    .header("Content-Type","application/json").method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
            if(auth!=null)req.header("Authorization","Bearer "+auth);
            return client.send(req.build(),HttpResponse.BodyHandlers.ofString());
        }
    }
}
