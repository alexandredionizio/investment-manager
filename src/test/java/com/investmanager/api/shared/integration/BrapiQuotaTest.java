package com.investmanager.api.shared.integration;

import com.investmanager.api.quote.client.BrapiClient;
import org.junit.jupiter.api.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
class BrapiQuotaTest {
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    static JdbcTemplate jdbc;
    static final Instant RESET = Instant.parse("2027-01-04T18:23:14Z");
    static final Instant NOW = RESET.minusSeconds(86400);
    static final IntegrationProperties policy = new IntegrationProperties();

    @BeforeAll static void setup() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/migration/V26__provider_limits.sql")));
    }
    @BeforeEach void clearIsolatedScope() { jdbc.update("DELETE FROM provider_pause"); }

    static RestClientResponseException monthly(String body) {
        var headers = new HttpHeaders();
        headers.set("RateLimit-Remaining","20");
        headers.set("RateLimit-Reset","60");
        return HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "limited", headers,
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    static ExternalCalls calls(Instant now) {
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        return new ExternalCalls(policy, new BrapiQuota(jdbc, clock, 20), clock);
    }

    @Test void queuedOperationsAndRestartNeverConsumeAnotherAttempt() throws Exception {
        var fixture = JsonMapper.builder().build().readTree(Files.readString(Path.of("src/test/resources/im068/limite.json")));
        var error = monthly(fixture.path("body").toString());
        var count = new AtomicInteger();
        var first = calls(NOW);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = java.util.stream.IntStream.range(0,16).mapToObj(i -> pool.submit(() ->
                    assertThatThrownBy(() -> first.get("brapi", "history", () -> {
                        count.incrementAndGet();
                        throw error;
                    })).isInstanceOf(ExternalIntegrationException.class))).toList();
            for (var task : tasks) task.get(10,TimeUnit.SECONDS);
            assertThat(count).hasValue(1);
        } finally { first.close(); }
        assertThat(jdbc.queryForObject("SELECT until_at FROM provider_pause",java.sql.Timestamp.class).toInstant()).isEqualTo(RESET);

        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), getClass().getName());
        process.environment().put("IM_TEST_DB",postgres.getJdbcUrl());
        process.environment().put("IM_TEST_USER",postgres.getUsername());
        process.environment().put("IM_TEST_PASS",postgres.getPassword());
        var child = process.inheritIO().start();
        try {
            assertThat(child.waitFor(30,TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
        } finally { child.destroy(); }

        var resumed = calls(RESET);
        try {
            assertThat(resumed.get("brapi","quote",count::incrementAndGet)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_pause",Integer.class)).isZero();
        } finally { resumed.close(); }
    }

    public static void main(String[] args) {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(System.getenv("IM_TEST_DB"),
                System.getenv("IM_TEST_USER"),System.getenv("IM_TEST_PASS")));
        var resumed = calls(RESET.minusSeconds(1));
        var transport = mock(RestClient.class);
        var client = new BrapiClient(transport,resumed);
        try {
            assertThatThrownBy(() -> client.getQuote("PETR4")).isInstanceOf(ExternalIntegrationException.class);
            assertThatThrownBy(() -> client.getHistoricalQuotes("PETR4","3mo","1d")).isInstanceOf(ExternalIntegrationException.class);
            assertThatThrownBy(() -> client.getTickerIndex("^BVSP")).isInstanceOf(ExternalIntegrationException.class);
            verifyNoInteractions(transport);
        } finally { resumed.close(); }
    }

    @Test void malformedMissingAndPastDatesPauseAndAllowOnlyOneProbeAcrossInstances() {
        for (String value : new String[]{"", "invalid", NOW.minusSeconds(1).toString()}) {
            var clock = Clock.fixed(NOW,ZoneOffset.UTC);
            var quota = new BrapiQuota(jdbc,clock,20);
            var error = monthly("""
                    {"code":"MONTHLY_LIMIT_EXCEEDED","details":{"usage":{"resetsAt":"%s"}}}
                    """.formatted(value));
            quota.failure(quota.enter(500), error);
            assertThatThrownBy(() -> quota.enter(500)).isInstanceOf(ExternalIntegrationException.class);
            var later = Clock.fixed(NOW.plusSeconds(20),ZoneOffset.UTC);
            var probe = new BrapiQuota(jdbc,later,20);
            var lease = probe.enter(500);
            assertThat(lease).isNotNull();
            assertThatThrownBy(() -> new BrapiQuota(jdbc,later,20).enter(500)).isInstanceOf(ExternalIntegrationException.class);
            probe.success(lease);
        }
    }

    @Test void renewedLimitReplacesProbeLeaseWithoutAnotherAttempt() {
        var initial = new BrapiQuota(jdbc,Clock.fixed(NOW,ZoneOffset.UTC),20);
        initial.failure(initial.enter(100),monthly("""
                {"code":"MONTHLY_LIMIT_EXCEEDED"}
                """));
        var restarted = calls(NOW.plusSeconds(20));
        var attempts = new AtomicInteger();
        try {
            for (int i=0; i<2; i++) {
                assertThatThrownBy(() -> restarted.get("brapi","quote",() -> {
                    attempts.incrementAndGet();
                    throw monthly("""
                            {"code":"MONTHLY_LIMIT_EXCEEDED","details":{"usage":{"resetsAt":"%s"}}}
                            """.formatted(RESET));
                })).isInstanceOf(ExternalIntegrationException.class);
            }
            assertThat(attempts).hasValue(1);
            assertThat(jdbc.queryForObject("SELECT until_at FROM provider_pause",java.sql.Timestamp.class).toInstant()).isEqualTo(RESET);
        } finally { restarted.close(); }
    }

    @Test void unavailableStoreFailsClosed() {
        var unavailable = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/unavailable"));
        var quota = new BrapiQuota(unavailable,Clock.systemUTC(),5);
        assertThatThrownBy(() -> quota.enter(100)).isInstanceOf(ExternalIntegrationException.class);
        assertThatThrownBy(quota::check).isInstanceOf(ExternalIntegrationException.class);
    }

    @Test void temporaryConcurrencyLimitDoesNotHoldSlotOrPersist() throws Exception {
        var calls = calls(NOW);
        var started = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        Supplier<Integer> failing = () -> {
            if (attempts.incrementAndGet() > 1) return 2;
            var headers = new HttpHeaders();
            headers.set("X-Brapi-Concurrency-Limit","1");
            headers.set("Retry-After","1");
            started.countDown();
            throw HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS,"limited",headers,new byte[0],StandardCharsets.UTF_8);
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var retry = pool.submit(() -> calls.get("brapi","quote",failing));
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get("brapi","ticker",() -> 1)).isOne();
            assertThat(retry.isDone()).isFalse();
            assertThat(retry.get()).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_pause",Integer.class)).isZero();
        } finally { calls.close(); }
    }
}
