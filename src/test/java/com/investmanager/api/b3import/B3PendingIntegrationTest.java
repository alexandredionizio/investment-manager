package com.investmanager.api.b3import;

import com.investmanager.api.asset.Asset;
import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.broker.Broker;
import com.investmanager.api.broker.repository.BrokerRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;


@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "brapi.token=test-token",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Testcontainers
class B3PendingIntegrationTest {
    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired private B3ImportCommitService importer;
    @Autowired private B3PendingService pending;
    @Autowired private B3ImportRejectionAuditService audit;
    @Autowired private UserRepository users;
    @Autowired private PortfolioRepository portfolios;
    @Autowired private AssetRepository assets;
    @Autowired private BrokerRepository brokers;
    @Autowired private JdbcTemplate jdbc;

    private Long user;
    private Long portfolio;
    private String broker;

    @org.junit.jupiter.api.BeforeEach
    void setup() {
        String name = java.util.UUID.randomUUID().toString();
        User owner = users.save(new User("B3", name + "@test.invalid", "unused"));
        user = owner.getId();
        portfolio = portfolios.save(new Portfolio("B3", "Teste", owner)).getId();
        broker = "Corretora " + name;
        Broker b = new Broker();
        b.setName(broker);
        brokers.save(b);
    }

    private void register(String ticker) {
        Asset asset = new Asset();
        asset.setTicker(ticker);
        asset.setName(ticker);
        asset.setExchange("B3");
        asset.setType(AssetType.STOCK);
        assets.save(asset);
    }

    private MockMultipartFile file(String ticker, int... quantities) throws Exception {
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             var bytes = new java.io.ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var header = sheet.createRow(0);
            int i = 0;
            for (String h : List.of("Data do Negócio", "Tipo de Movimentação", "Mercado", "Prazo/Vencimento",
                    "Instituição", "Código de Negociação", "Quantidade", "Preço", "Valor"))
                header.createCell(i++).setCellValue(h);
            int number = 1;
            for (int qty : quantities) {
                var row = sheet.createRow(number++);
                i = 0;
                for (String s : List.of("11/03/2024", "Compra", ticker.endsWith("F") ? "Fracionário" :
                        "Mercado à Vista", "-", broker, ticker)) row.createCell(i++).setCellValue(s);
                row.createCell(6).setCellValue(qty);
                row.createCell(7).setCellValue(20);
                row.createCell(8).setCellValue(20 * qty);
            }
            workbook.write(bytes);
            return new MockMultipartFile("file", "origem.xlsx", "application/octet-stream", bytes.toByteArray());
        }
    }

    private long reject(MockMultipartFile file) {
        assertEquals(0, importer.commitPartial(file, portfolio, user, true).importedRows());
        return audit.find(portfolio, user).getFirst().id();
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM transactions WHERE portfolio_id=?", Integer.class, portfolio);
    }

    private B3PendingService.Selection select(Integer... lines) {
        return new B3PendingService.Selection(List.of(lines), null, false);
    }

    @Test void laterBatchLinksOnlyExactFractionalTradeAndPreservesEvidence() throws Exception {
        long id = reject(file("PETR4F", 3, 4));
        register("PETR4");
        var before = audit.find(portfolio, user).getFirst();
        importer.commit(file("PETR4", 100), portfolio, user, true);
        assertThrows(ResponseStatusException.class, () -> pending.resolveOne(portfolio, user, id, 2, "Outro lote confirmado"));
        assertThrows(IllegalArgumentException.class, () -> audit.resolve(id, portfolio, user, "Outro lote confirmado"));
        var imported = importer.commit(file("PETR4F", 4), portfolio, user, true);
        var after = audit.find(portfolio, user).getFirst();
        assertEquals("OPEN", after.resolutionStatus());
        assertEquals("OPEN", after.rows().getFirst().resolutionStatus());
        var row = after.rows().getLast();
        assertEquals("RESOLVED", row.resolutionStatus());
        assertEquals(imported.rows().getFirst().transactionId(), row.transactionId());
        assertEquals(user, row.resolvedBy());
        assertNotNull(row.resolvedAt());
        assertNotNull(row.resolutionNote());
        assertEquals(before.rows().getLast().reason(), row.reason());
        assertEquals(0, pending.synchronize(portfolio, user));
        assertEquals(2, count());
        var check = pending.preview(portfolio, user, id, select(2));
        assertEquals(1, importer.recover(portfolio, user, id,
                new B3PendingService.Selection(List.of(2), check.fingerprint(), true)).importedRows());
        assertEquals("RESOLVED", audit.find(portfolio,user).getFirst().resolutionStatus());
    }

    @Test void collectiveRecoveryRequiresFreshPreviewAndCannotBeReplayedOrCrossUsers() throws Exception {
        long id = reject(file("VALE3", 100, 200));
        assertTrue(pending.preview(portfolio, user, id, select(2,3)).eligible().isEmpty());
        register("VALE3");
        var preview = pending.preview(portfolio, user, id, select(2,3));
        assertEquals(2, preview.eligible().size());
        assertEquals(0, count());
        var selection = new B3PendingService.Selection(List.of(2,3), preview.fingerprint(), true);
        assertTrue(audit.find(portfolio, user+1000).isEmpty());
        assertThrows(ResponseStatusException.class, () -> pending.preview(portfolio, user+1000, id, selection));
        assertThrows(ResponseStatusException.class, () -> importer.recover(portfolio, user+1000, id, selection));
        assertThrows(ResponseStatusException.class, () -> importer.recover(portfolio, user, id, select(2,3)));
        assertThrows(ResponseStatusException.class, () -> importer.recover(portfolio, user, id,
                new B3PendingService.Selection(List.of(2), preview.fingerprint(), true)));
        assertEquals(0, count());
        assertEquals(2, importer.recover(portfolio, user, id, selection).importedRows());
        assertThrows(ResponseStatusException.class, () -> importer.recover(portfolio, user, id, selection));
        assertEquals(2, count());
    }

    @Test void equivalentRowsCannotBeDisambiguatedBySelectingJustOne() throws Exception {
        long id = reject(file("ITSA4", 100, 100));
        register("ITSA4");
        assertTrue(pending.preview(portfolio, user, id, select(2)).eligible().isEmpty());
        importer.commit(file("ITSA4", 100), portfolio, user, true);
        assertTrue(audit.find(portfolio, user).getFirst().rows().stream()
                .allMatch(r -> "OPEN".equals(r.resolutionStatus())));
        assertEquals(1, count());
    }

    @Test void manualTradeWithoutBrokerIsNotAPosteriorImportOrSafeToDuplicate() throws Exception {
        long id = reject(file("MNLT3", 100));
        register("MNLT3");
        jdbc.update("""
                INSERT INTO transactions(portfolio_id, asset_id, type, transaction_date, quantity, unit_price)
                SELECT ?, id, 'BUY', DATE '2024-03-11', 100, 20 FROM assets WHERE ticker='MNLT3'
                """, portfolio);
        assertEquals(0, pending.synchronize(portfolio, user));
        assertTrue(pending.preview(portfolio, user, id, select(2)).eligible().isEmpty());
        assertEquals(1, count());
    }

    @Test void reversedTradeIsNotProofAndCannotBeRecreated() throws Exception {
        var original = file("TEST4", 100);
        long id = reject(original);
        jdbc.update("UPDATE b3_import_rejected_rows SET source_trade=NULL WHERE attempt_id=?", id);
        register("TEST4");
        importer.commit(original, portfolio, user, true);
        jdbc.update("UPDATE transactions SET reversed_at=CURRENT_TIMESTAMP WHERE portfolio_id=?", portfolio);
        assertEquals(0, pending.restore(portfolio, user, id, original));
        assertTrue(pending.preview(portfolio, user, id, select(2)).eligible().isEmpty());
        assertEquals("OPEN", audit.find(portfolio, user).getFirst().rows().getFirst().resolutionStatus());
    }

    @Test void legacyDataNeedsExactSourceEvenAfterMatchingImport() throws Exception {
        var original = file("ABCD3", 100);
        long id = reject(original);
        jdbc.update("UPDATE b3_import_rejected_rows SET source_trade=NULL WHERE attempt_id=?", id);
        register("ABCD3");
        importer.commit(original, portfolio, user, true);
        assertEquals("OPEN", audit.find(portfolio,user).getFirst().resolutionStatus());
        var altered = file("ABCD3", 200);
        assertThrows(ResponseStatusException.class, () -> pending.restore(portfolio, user, id, altered));
        assertThrows(ResponseStatusException.class, () -> pending.restore(portfolio,user+1,id,original));
        assertEquals(1, pending.restore(portfolio, user, id, original));
        assertEquals(0, pending.restore(portfolio, user, id, original));
        assertEquals(1, count());
    }
}
