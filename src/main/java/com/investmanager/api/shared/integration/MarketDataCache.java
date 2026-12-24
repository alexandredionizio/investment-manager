package com.investmanager.api.shared.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/** Redis is an optimization. Only connectivity/timeouts may bypass it. */
@Component
public class MarketDataCache {
    private static final Logger log = LoggerFactory.getLogger(MarketDataCache.class);
    private final StringRedisTemplate redis;
    public MarketDataCache(StringRedisTemplate redis) { this.redis = redis; }
    private static final String BATCH = MarketDataCache.class.getName();
    private static final String BYPASS = BATCH + ".offline";

    private boolean offline() {
        var request = RequestContextHolder.getRequestAttributes();
        return request != null && Boolean.TRUE.equals(request.getAttribute(BYPASS, RequestAttributes.SCOPE_REQUEST));
    }

    private void bypass() {
        var request = RequestContextHolder.getRequestAttributes();
        if (request != null) request.setAttribute(BYPASS, true, RequestAttributes.SCOPE_REQUEST);
    }

    /** Read warm keys in one round trip. Never remember misses: another request may fill them. */
    public void prefetch(List<String> keys) {
        var request = RequestContextHolder.getRequestAttributes();
        if (request == null || keys.size() < 2 || offline()) return;
        try {
            var values = redis.opsForValue().multiGet(keys);
            if (values == null || values.size() != keys.size()) return;
            var hits = new HashMap<String, String>();
            for (int i = 0; i < keys.size(); i++) {
                if (values.get(i) != null) hits.put(keys.get(i), values.get(i));
            }
            request.setAttribute(BATCH, hits, RequestAttributes.SCOPE_REQUEST);
        } catch (DataAccessResourceFailureException | QueryTimeoutException e) {
            bypass();
            log.warn("integration=redis operation=prefetch outcome=bypass category={}", e.getClass().getSimpleName());
        }
    }

    public String get(String key) {
        var request = RequestContextHolder.getRequestAttributes();
        if (request != null && request.getAttribute(BATCH, RequestAttributes.SCOPE_REQUEST) instanceof java.util.Map<?, ?> hits
                && hits.remove(key) instanceof String value) return value;
        if (offline()) return null;
        try { return redis.opsForValue().get(key); }
        catch (DataAccessResourceFailureException | QueryTimeoutException e) {
            bypass();
            log.warn("integration=redis operation=read outcome=bypass category={}", e.getClass().getSimpleName());
            return null;
        }
    }
    public void put(String key, String value, Duration ttl) {
        if (offline()) return;
        try { redis.opsForValue().set(key, value, ttl); }
        catch (DataAccessResourceFailureException | QueryTimeoutException e) {
            bypass();
            log.warn("integration=redis operation=write outcome=bypass category={}", e.getClass().getSimpleName());
        }
    }
    public void invalidEntry() { log.warn("integration=redis operation=read outcome=miss category=invalid_payload"); }
}
