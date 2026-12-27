package com.investmanager.api.benchmark.service;

import com.investmanager.api.benchmark.entity.BenchmarkQuote;
import com.investmanager.api.benchmark.model.BenchmarkType;
import com.investmanager.api.benchmark.repository.BenchmarkQuoteRepository;
import com.investmanager.api.shared.integration.MarketDataCache;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static com.investmanager.api.benchmark.service.BenchmarkHistoryFixture.q;

@DataJpaTest
@Testcontainers
@Import({BenchmarkQuoteWriter.class,BenchmarkHistorySynchronizer.class,
        BenchmarkCoverageChecks.class, BenchmarkQuoteWriterIntegrationTest.CalendarConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BenchmarkQuoteWriterIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    @Autowired BenchmarkQuoteWriter writer;
    @Autowired BenchmarkHistorySynchronizer synchronizer;
    @Autowired BenchmarkQuoteRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean MarketDataCache cache;
    @Autowired BenchmarkCoverageChecks checks;
    @Autowired BenchmarkCalendar calendar;

    @org.springframework.boot.test.context.TestConfiguration
    static class CalendarConfig {
        @org.springframework.context.annotation.Bean
        BenchmarkCalendar calendar() { return new BenchmarkCalendar(); }
    }

    @Test void unresolvedDatesSurviveCacheLossAndExpireWithoutHidingNewObservations() {
        jdbc.update("DELETE FROM benchmark_quotes WHERE quote_date BETWEEN '2026-06-01' AND '2026-06-02'");
        var type = BenchmarkType.CDI;
        var start = LocalDate.of(2026, 6, 1);
        var end = start.plusDays(1);
        var now = java.time.Instant.parse("2026-12-26T15:00:00Z");
        var clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);
        var service = new BenchmarkHistorySynchronizer(repository, writer, cache, clock, calendar, checks);
        assertThat(service.load(type, start, end, (a,b) -> List.of())).isEmpty();
        assertThat(service.load(type, start, end, (a,b) -> { throw new AssertionError(); })).isEmpty();
        var quote = new BenchmarkQuote(type, start, BigDecimal.ONE);
        writer.insertMissing(List.of(quote));
        var count = new java.util.concurrent.atomic.AtomicInteger();
        assertThat(service.load(type, start, end, (a,b) -> {
            count.incrementAndGet();
            return List.of(quote);
        })).hasSize(1);
        assertThat(count.get()).isOne();
        assertThat(checks.active(type,start,end,now)).hasSize(1);
        var later = new BenchmarkHistorySynchronizer(repository, writer, cache,
                java.time.Clock.offset(clock, java.time.Duration.ofHours(25)), calendar, checks);
        assertThat(later.load(type,start,end,(a,b) -> List.of(quote,
                new BenchmarkQuote(type, end, BigDecimal.ONE)))).hasSize(2);
        assertThat(later.load(type,start,end,(a,b) -> { throw new AssertionError(); })).hasSize(2);
    }

    @Test void completePostgresHistoryNeedsNoProviderWithEmptyExpiredOrOfflineRedis() {
        try (var redis = new org.testcontainers.containers.GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
            redis.start();
            var connection = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                    new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                            redis.getHost(), redis.getMappedPort(6379)),
                    org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                            .commandTimeout(java.time.Duration.ofSeconds(2)).build());
            connection.afterPropertiesSet();
            try {
                var template = new org.springframework.data.redis.core.StringRedisTemplate(connection);
                var isolated = new MarketDataCache(template);
                var service = new BenchmarkHistorySynchronizer(repository, writer, isolated,
                        java.time.Clock.fixed(java.time.Instant.parse("2026-12-26T15:00:00Z"),
                                java.time.ZoneOffset.UTC), calendar, checks);
                var end = LocalDate.of(2026,11,13);
                var cdi = LocalDate.of(2020,3,11);
                var ibov = LocalDate.of(2026,9,1);
                for (var type : BenchmarkType.values()) {
                    var start = type == BenchmarkType.CDI ? cdi : ibov;
                    writer.insertMissing(start.datesUntil(end.plusDays(1)).filter(day -> calendar.expected(type, day))
                            .map(day -> new BenchmarkQuote(type,day,BigDecimal.ONE)).toList());
                }
                var bcb = org.mockito.Mockito.mock(com.investmanager.api.benchmark.client.bcb.BcbClient.class);
                var brapi = org.mockito.Mockito.mock(com.investmanager.api.quote.client.BrapiClient.class);
                Runnable verifyBoth = () -> {
                    assertThat(new CdiBenchmarkService(bcb,service).load(cdi,end)).hasSize(1677);
                    assertThat(new IbovBenchmarkService(brapi,service).load(ibov,end)).hasSize(51);
                    org.mockito.Mockito.verifyNoInteractions(bcb,brapi);
                };
                String key = "benchmark:history:v2:CDI:2020-03-11:2020-03-31";
                assertThat(template.hasKey(key)).isFalse();
                verifyBoth.run();
                isolated.put(key, "v1\n", java.time.Duration.ofMinutes(1));
                assertThat(template.hasKey(key)).isTrue();
                template.expire(key, java.time.Duration.ZERO);
                assertThat(template.hasKey(key)).isFalse();
                verifyBoth.run();
                redis.stop();
                assertThat(isolated.get(key)).isNull();
                verifyBoth.run();
            } finally {
                connection.destroy();
            }
        }
    }

    @Test void concurrentReplaysUseUniqueConstraintAndPreserveExistingValues() throws Exception {
        jdbc.update("DELETE FROM benchmark_quotes");
        var first=q(BenchmarkType.CDI,"2026-09-01","0.05");
        writer.insertMissing(List.of(first));
        var next=q(BenchmarkType.CDI,"2026-09-02","0.06");
        var gate=new CountDownLatch(1);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var a=pool.submit(()->{gate.await();writer.insertMissing(List.of(next,q(BenchmarkType.CDI,"2026-09-01","999")));return null;});
            var b=pool.submit(()->{gate.await();writer.insertMissing(List.of(first,next));return null;});
            gate.countDown();a.get(20,TimeUnit.SECONDS);b.get(20,TimeUnit.SECONDS);
        }
        writer.insertMissing(List.of(first,next));
        assertThat(repository.count()).isEqualTo(2);
        assertThat(repository.findByBenchmarkAndDate(BenchmarkType.CDI,first.getDate()).orElseThrow().getValue()).isEqualByComparingTo("0.05");
    }

    @Test void failedBatchRollsBackAllItsInserts() {
        jdbc.update("DELETE FROM benchmark_quotes");
        writer.insertMissing(List.of(q(BenchmarkType.CDI,"2026-09-01","0.05")));
        var valid=q(BenchmarkType.CDI,"2026-09-02","0.06");
        var invalid=new BenchmarkQuote(BenchmarkType.CDI,LocalDate.of(2026,9,3),null);
        assertThatThrownBy(()->writer.insertMissing(List.of(valid,invalid))).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test void concurrentSynchronizationsSuspendAmbientTransactionsAroundHttp() throws Exception {
        jdbc.update("DELETE FROM benchmark_quotes");
        var first=q(BenchmarkType.CDI,"2026-09-01","0.05");
        var last=q(BenchmarkType.CDI,"2026-09-03","0.07");
        var missing=q(BenchmarkType.CDI,"2026-09-02","0.06");
        writer.insertMissing(List.of(first,last));
        var bothFetching=new CyclicBarrier(2);
        Callable<List<BenchmarkQuote>> run=()->new TransactionTemplate(transactions).execute(status->
                synchronizer.load(BenchmarkType.CDI,first.getDate(),last.getDate(),(a,b)->{
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    try { bothFetching.await(10,TimeUnit.SECONDS); } catch(Exception error) {throw new RuntimeException(error);}
                    return List.of(last,missing,first,missing);
                }));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var a=pool.submit(run);var b=pool.submit(run);
            assertThat(a.get(30,TimeUnit.SECONDS)).hasSize(3);
            assertThat(b.get(30,TimeUnit.SECONDS)).hasSize(3);
        }
        assertThat(repository.count()).isEqualTo(3);
    }
}
