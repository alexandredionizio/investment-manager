package com.investmanager.api.quote.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@Testcontainers
@Import(CotahistQuoteStore.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CotahistQuoteStoreIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired CotahistQuoteStore store;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path emptyDirectory;

    private TreeMap<LocalDate, BigDecimal> prices(String value) {
        return new TreeMap<>(Map.of(LocalDate.of(2025, 10, 21), new BigDecimal(value)));
    }

    @Test void concurrentReplayIsIdempotentAndSurvivesRestartWithoutZip() throws Exception {
        var series = Map.of("TEST11", prices("123.456789012345"));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); store.save(2025, 100, 500, series); return null; });
            var b = pool.submit(() -> { start.await(); store.save(2025, 100, 500, series); return null; });
            start.countDown();
            a.get(15, TimeUnit.SECONDS); b.get(15, TimeUnit.SECONDS);
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM cotahist_imports WHERE symbol = 'TEST11'", Integer.class));
        var restarted = new CotahistArchiveService(emptyDirectory.toString(), store);
        var from = LocalDate.of(2025, 1, 1); var to = LocalDate.of(2025, 12, 31);
        assertTrue(restarted.coversRequiredYears(from, to));
        var result = restarted.quotes("TEST11", from, to);
        assertEquals(1, result.size());
        assertEquals(0, new BigDecimal("123.456789012345").compareTo(result.getFirst().closePrice()));
    }

    @Test void newerArchiveKeepsProvenanceAndAnEmptyYearDoesNotResurrectOldPrices() {
        store.save(2025, 100, 500, Map.of("VERSION11", prices("10")));
        store.save(2025, 200, 600, Map.of("VERSION11", new TreeMap<>()));
        assertTrue(store.find(Set.of("VERSION11"), 2025, null, null).get("VERSION11").prices().isEmpty());
        assertEquals(1, store.find(Set.of("VERSION11"), 2025, 100L, 500L).get("VERSION11").prices().size());
        assertTrue(store.find(Set.of("VERSION11"), 2025, 300L, 700L).isEmpty());
    }

    @Test void failedImportRollsBackBothItsMarkerAndItsQuotes() {
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> store.save(2025, 100, 500, Map.of("INVALID11", prices("-1"))));
        assertTrue(store.find(Set.of("INVALID11"), 2025, null, null).isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM cotahist_imports WHERE symbol = 'INVALID11'", Integer.class));
    }
}
