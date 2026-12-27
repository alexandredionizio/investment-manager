package com.investmanager.api.shared.integration;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.*;

/** One logical credential scope. No token, account, URI or provider body is persisted. */
@Component
public class BrapiQuota {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SCOPE = "brapi-authenticated";
    private final JdbcTemplate db;
    private final Clock clock;
    private final long pause;
    private volatile Instant blockedUntil = Instant.MIN;
    private boolean unsaved;
    private int active;

    public BrapiQuota(JdbcTemplate db, Clock clock,
                      @Value("${investment.integrations.brapi-pause-seconds:300}") long seconds) {
        this.db = db;
        this.clock = clock;
        pause = Math.clamp(seconds, 1L, 3600L);
    }

    void check() {
        if (clock.instant().isBefore(blockedUntil)) throw blocked();
    }

    // Called again inside the semaphore. DB statements are atomic, never held across HTTP.
    synchronized Instant enter(long timeoutMs) {
        check();
        Instant now = clock.instant();
        Instant lease = null;
        try {
            if (unsaved) persist(blockedUntil);
            Instant until = db == null ? (blockedUntil.equals(Instant.MIN) ? null : blockedUntil)
                    : db.query("SELECT until_at FROM provider_pause WHERE scope=?",
                        rs -> { return rs.next() ? rs.getTimestamp(1).toInstant() : null; }, SCOPE);
            if (until != null) {
                if (until.isAfter(now)) {
                    blockedUntil = until;
                    throw blocked();
                }
                lease = now.plusMillis(timeoutMs + 1000).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                if (db != null && db.update("""
                        UPDATE provider_pause SET reason='probe', until_at=?
                        WHERE scope=? AND until_at <= ?
                        """, Timestamp.from(lease), SCOPE, Timestamp.from(now)) != 1) throw blocked();
                blockedUntil = lease;
            }
        } catch (ExternalIntegrationException blocked) {
            throw blocked;
        } catch (RuntimeException unavailable) {
            if (!unsaved) blockedUntil = now.plusSeconds(pause);
            throw new ExternalIntegrationException(503, "quota_store_unavailable");
        }
        active++;
        return lease;
    }

    synchronized void success(Instant lease) {
        active--;
        if (lease == null || !blockedUntil.equals(lease)) return;
        try {
            if (db == null || db.update("""
                    DELETE FROM provider_pause WHERE scope=? AND reason='probe' AND until_at=?
                    """, SCOPE, Timestamp.from(lease)) == 1) blockedUntil = Instant.MIN;
        } catch (RuntimeException unavailable) {
            // Keep the lease until it can safely be checked again.
            LoggerFactory.getLogger(getClass()).warn("integration=brapi category=quota_store_unavailable");
        }
    }

    synchronized RuntimeException failure(Instant lease, RuntimeException cause) {
        active--;
        Instant reset = monthlyReset(cause);
        if (reset == null && lease == null) return cause;
        Instant now = clock.instant();
        Instant until = reset != null && reset.isAfter(now) ? reset : now.plusSeconds(pause);
        if (lease != null && blockedUntil.equals(lease) || until.isAfter(blockedUntil)) blockedUntil = until;
        try {
            persist(blockedUntil);
        } catch (RuntimeException unavailable) {
            unsaved = true;
            LoggerFactory.getLogger(getClass()).warn("integration=brapi category=quota_store_unavailable");
        }
        LoggerFactory.getLogger(getClass()).info("integration=brapi category={} alreadyInFlight={}",
                reset == null ? "probe_failure" : "monthly_limit", active);
        return blocked();
    }

    private void persist(Instant until) {
        if (db != null) db.update("""
                INSERT INTO provider_pause(scope,reason,until_at) VALUES (?, 'quota_pause', ?)
                ON CONFLICT(scope) DO UPDATE SET reason='quota_pause', until_at=
                  CASE WHEN provider_pause.reason='probe' THEN excluded.until_at
                       ELSE greatest(provider_pause.until_at, excluded.until_at) END
                """, SCOPE, Timestamp.from(until));
        unsaved = false;
    }

    // null denotes a different kind of failure. MIN requires a bounded conservative pause.
    static Instant monthlyReset(Throwable cause) {
        if (!(cause instanceof RestClientResponseException http) || http.getStatusCode().value() != 429) return null;
        try {
            var body = JSON.readTree(http.getResponseBodyAsByteArray());
            if (!"MONTHLY_LIMIT_EXCEEDED".equals(body.path("code").asString(""))) return null;
            try { return Instant.parse(body.path("details").path("usage").path("resetsAt").asString("")); }
            catch (DateTimeException invalid) { return Instant.MIN; }
        } catch (RuntimeException invalid) { return null; }
    }

    private static ExternalIntegrationException blocked() {
        return new ExternalIntegrationException(503, "quota_paused");
    }
}
