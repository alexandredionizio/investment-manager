package com.investmanager.api.auth.lifecycle;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Atomic PostgreSQL buckets, shared across application instances; no raw addresses stored. */
@Service
public class AuthRateLimiter {
    private final JdbcTemplate jdbc;
    public AuthRateLimiter(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public void check(String operation, String ip, String email) {
        limit(operation + ":ip:" + ip, 30, 900);
        if (email != null) limit(operation + ":email:" + AccountService.normalize(email),
                operation.equals("login") ? 10 : 3, operation.equals("login") ? 900 : 3600);
    }
    private void limit(String key, int maximum, int seconds) {
        jdbc.update("delete from auth_rate_limits where expires_at < now()");
        Integer attempts = jdbc.queryForObject("""
            insert into auth_rate_limits(bucket_hash, attempts, expires_at)
            values (?, 1, now() + (? * interval '1 second'))
            on conflict (bucket_hash) do update set attempts = auth_rate_limits.attempts + 1
            returning attempts
            """, Integer.class, AccountTokens.hash(key), seconds);
        if (attempts != null && attempts > maximum)
            throw new AccountException(429, "Muitas tentativas. Aguarde alguns minutos antes de solicitar novamente.");
    }
}
