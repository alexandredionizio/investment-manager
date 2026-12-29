package com.investmanager.api.b3import;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "brapi.token=test-token",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Testcontainers
class B3IncomeCommitIntegrationTest {
    @Container @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired private B3IncomeCommitService service;
    @Autowired private UserRepository users;
    @Autowired private PortfolioRepository portfolios;
    @Autowired private AssetRepository assets;
    @Autowired private IncomeRepository incomes;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private B3IncomePreviewService preview;
    @MockitoBean private B3IncomeReconciliationService reconcile;

    private final MockMultipartFile file = new MockMultipartFile("file", "movimentacao.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", new byte[]{1});
    private Long user, portfolio, asset;

    @BeforeEach void setup() {
        jdbc.execute("TRUNCATE transactions, incomes, portfolio_asset_locks, " +
                "b3_import_batch_rows, b3_import_batches, portfolios, assets, brokers, users RESTART IDENTITY CASCADE");
        var owner = users.save(new User("IM054 Test", "im054-test@example.invalid", "test"));
        user = owner.getId();
        portfolio = portfolios.save(new Portfolio("Teste IM-054", "Somente Testcontainers", owner)).getId();
        var instrument = new Asset();
        instrument.setTicker("HGLG11");instrument.setName("FII de teste");
        instrument.setType(AssetType.FII);instrument.setExchange("B3");
        asset = assets.save(instrument).getId();
        var one = row(2, LocalDate.of(2026, 10, 15), "59.67");
        var two = row(3, LocalDate.of(2026, 10, 23), "60.20");
        when(preview.preview(any())).thenReturn(new B3IncomePreviewResponse("movimentacao.xlsx", 2, 2, 0, List.of(one, two)));
        when(reconcile.reconcile(any(), eq(portfolio), eq(user))).thenReturn(new B3IncomeReconciliationResponse(
                portfolio, 2, 2, 2, 0, List.of(
                new B3IncomeReconciliationResponse.Row(2, "HGLG11", asset, "READY", List.of()),
                new B3IncomeReconciliationResponse.Row(3, "HGLG11", asset, "READY", List.of()))));
    }

    private B3IncomePreviewRow row(int line, LocalDate payment, String amount) {
        return new B3IncomePreviewRow(line, payment, "Rendimento", "HGLG11 - FII", "XP", "FII_INCOME",
                new BigDecimal("51"), new BigDecimal("1.17"), new BigDecimal(amount), List.of(), List.of());
    }

    private B3IncomeCommitRequest request(int... lines) {
        var entries = java.util.Arrays.stream(lines)
                .mapToObj(i -> new B3IncomeCommitRequest.Entry(i)).toList();
        return new B3IncomeCommitRequest(true, entries);
    }

    @Test void importsExactCreditsAndRejectsSecondIdenticalImport() {
        var saved = service.commit(file, portfolio, user, request(2));
        assertEquals(1, saved.imported());
        assertEquals(0, saved.totalCredited().compareTo(new BigDecimal("59.67")));
        var records = incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio);
        assertEquals(1, records.size());
        assertEquals(0, records.getFirst().getTotalAmount().compareTo(new BigDecimal("59.67")));
        assertNull(records.getFirst().getBaseDate(), "Extrato B3 não informa data-base");
        assertThrows(RuntimeException.class, () -> service.commit(file, portfolio, user, request(2)));
        assertEquals(1, incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).size());
    }

    @Test void rollsBackWhenSecondPaymentRepeatsFirstWithinSameBatch() {
        var duplicate = row(3, LocalDate.of(2026, 10, 15), "59.67");
        when(preview.preview(any())).thenReturn(new B3IncomePreviewResponse("movimentacao.xlsx", 2, 2, 0,
                List.of(row(2, LocalDate.of(2026, 10, 15), "59.67"), duplicate)));
        assertThrows(RuntimeException.class, () -> service.commit(file, portfolio, user, request(2, 3)));
        assertTrue(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).isEmpty(),
                "Lote inteiro deve sofrer rollback");
    }

    @Test void settlesOnlyMatchingForecastAndKeepsExactCreditedAmount() {
        jdbc.update("""
                insert into b3_expected_incomes(portfolio_id,asset_id,income_type,expected_payment_date,
                        quantity,expected_net_amount,institution,fingerprint)
                values(?,?,'FII_INCOME',?,?,?,?,?)
                """, portfolio, asset, LocalDate.of(2026, 10, 15), new BigDecimal("51"),
                new BigDecimal("59.67"), "XP", "a".repeat(64));
        var saved = service.commit(file, portfolio, user, request(2));
        Long matched = jdbc.queryForObject("select matched_income_id from b3_expected_incomes where fingerprint = ?",
                Long.class, "a".repeat(64));
        assertEquals(saved.incomeIds().getFirst(), matched);
        assertEquals(1, incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).size());
        assertEquals(0, incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).getFirst()
                .getTotalAmount().compareTo(new BigDecimal("59.67")));
    }

    @Test void rejectsAmountDifferenceWithoutSpecificAuthorizationAndRollsBack() {
        jdbc.update("""
                insert into b3_expected_incomes(portfolio_id,asset_id,income_type,expected_payment_date,
                        quantity,expected_net_amount,institution,fingerprint)
                values(?,?,'FII_INCOME',?,?,?,?,?)
                """, portfolio, asset, LocalDate.of(2026, 10, 15), new BigDecimal("51"),
                new BigDecimal("60.00"), "XP", "b".repeat(64));
        assertThrows(RuntimeException.class, () -> service.commit(file, portfolio, user, request(2)));
        assertTrue(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).isEmpty());
        var authorized = new B3IncomeCommitRequest(true,
                List.of(new B3IncomeCommitRequest.Entry(2, true)));
        var saved = service.commit(file, portfolio, user, authorized);
        assertEquals(1, saved.imported());
        assertEquals(saved.incomeIds().getFirst(), jdbc.queryForObject(
                "select matched_income_id from b3_expected_incomes where fingerprint = ?", Long.class, "b".repeat(64)));
    }

    @Test void ambiguousForecastsPreventSettlementAndRollbackCredit() {
        for (String key : List.of("c".repeat(64), "d".repeat(64))) {
            jdbc.update("""
                    insert into b3_expected_incomes(portfolio_id,asset_id,income_type,expected_payment_date,
                            quantity,expected_net_amount,institution,fingerprint)
                    values(?,?,'FII_INCOME',?,?,?,?,?)
                    """, portfolio, asset, LocalDate.of(2026, 10, 15), new BigDecimal("51"),
                    new BigDecimal("59.67"), "XP", key);
        }
        assertThrows(RuntimeException.class, () -> service.commit(file, portfolio, user, request(2)));
        assertTrue(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).isEmpty());
        assertEquals(0, jdbc.queryForObject("select count(*) from b3_expected_incomes where matched_income_id is not null", Integer.class));
    }

    @Test void rejectsAnotherUsersPortfolioWithoutReadingFile() {
        assertThrows(RuntimeException.class, () -> service.commit(file, portfolio, user + 1, request(2)));
        verifyNoInteractions(preview, reconcile);
    }

    @Autowired com.investmanager.api.transaction.concurrency.PortfolioAssetLockManager locks;
    @Autowired B3IncomeForecastMatcher matcher;
    @Autowired org.springframework.transaction.PlatformTransactionManager tx;

    @Test void onlyConfirmedFundMayReceiveGenericForecast() {
        var stock = new Asset();
        stock.setTicker("TEST3"); stock.setName("Teste"); stock.setType(AssetType.STOCK); stock.setExchange("B3");
        assets.save(stock);
        var source = mock(B3ExpectedIncomePreviewService.class);
        var checks = new B3ExpectedIncomeReconciliationService(source,portfolios,assets,incomes,jdbc);
        var commits = new B3ExpectedIncomeCommitService(source,checks,portfolios,jdbc);
        var rows = List.of("HGLG11","TEST3").stream().map(code -> new B3ExpectedIncomePreviewRow(
                "TEST3".equals(code) ? 3 : 2,code,"Rendimento","REVIEW",LocalDate.of(2025,1,2),"XP","",
                BigDecimal.TEN,BigDecimal.ONE,BigDecimal.TEN,List.of(),List.of())).toList();
        when(source.preview(file)).thenReturn(new B3ExpectedIncomePreviewResponse("x.xlsx",2,2,0,rows));
        var matched = checks.reconcile(file,portfolio,user);
        assertEquals("FII_INCOME",matched.rows().getFirst().resolvedType());
        assertEquals("BLOCKED",matched.rows().getLast().status());
        assertNull(matched.rows().getLast().resolvedType());
        var transaction = new org.springframework.transaction.support.TransactionTemplate(tx);
        java.util.function.IntConsumer submit = line -> transaction.executeWithoutResult(ignored ->
                commits.commit(file,portfolio,user,new B3ExpectedIncomeCommitRequest(true,
                        List.of(new B3ExpectedIncomeCommitRequest.Entry(line)))));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> submit.accept(3));
        submit.accept(2);
        assertEquals("FII_INCOME",jdbc.queryForObject("select income_type from b3_expected_incomes",String.class));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> submit.accept(2));
        assertTrue(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).isEmpty());
    }

    @Test void aliasReviewReimportDifferentTypeAndTampering() {
        var stock = new Asset();
        stock.setTicker("NOVO3"); stock.setName("Teste"); stock.setType(AssetType.STOCK); stock.setExchange("B3");
        var id = assets.save(stock).getId();
        jdbc.update("insert into asset_identifiers(exchange,kind,value,asset_id,source,observed_name) values('B3','TICKER','ANTE3',?,'TEST','Teste')",id);
        var credit = new B3IncomePreviewRow(2,LocalDate.of(2025,1,2),"  RENDIMÉNTOS  ","ANTE3 - Teste","XP","REVIEW",
                BigDecimal.TEN,BigDecimal.ONE,BigDecimal.TEN,List.of(),List.of());
        when(preview.preview(any())).thenReturn(new B3IncomePreviewResponse("x.xlsx",1,1,0,List.of(credit)));
        var checks = new B3IncomeReconciliationService(preview,portfolios,assets,incomes,matcher);
        var commits = new B3IncomeCommitService(preview,checks,portfolios,assets,incomes,locks,matcher,jdbc);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(tx);
        java.util.function.Consumer<String> submit = type -> transaction.executeWithoutResult(ignored ->
                commits.commit(file,portfolio,user,new B3IncomeCommitRequest(true,List.of(new B3IncomeCommitRequest.Entry(2,false,type)))));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> submit.accept(null));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> submit.accept("FII_INCOME"));
        assertTrue(incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).isEmpty());
        submit.accept("DIVIDEND");
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> submit.accept("JCP"));
        assertEquals(1,incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).size());
        assertEquals(1,jdbc.queryForObject("select count(*) from b3_income_classification where reviewed and recorded_ticker='ANTE3' and selected_type='DIVIDEND'",Integer.class));
    }
}
