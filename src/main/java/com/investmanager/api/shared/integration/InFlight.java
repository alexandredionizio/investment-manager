package com.investmanager.api.shared.integration;

import java.util.concurrent.*;
import java.util.function.Supplier;

/** Coalesces concurrent work only. Each waiter keeps its own HTTP deadline. */
public final class InFlight<K, V> {
    private final ConcurrentMap<K, CompletableFuture<V>> active = new ConcurrentHashMap<>();

    public V load(K key, long timeoutMs, Supplier<V> loader) {
        var pending = new CompletableFuture<V>();
        var owner = active.putIfAbsent(key, pending);
        if (owner != null) return await(owner, timeoutMs);
        try {
            V value = loader.get();
            pending.complete(value);
            return value;
        } catch (RuntimeException | Error failure) {
            pending.completeExceptionally(failure);
            throw failure;
        } finally {
            active.remove(key, pending);
        }
    }

    private V await(CompletableFuture<V> owner, long timeoutMs) {
        long remaining = IntegrationBudgetFilter.remainingNanos(TimeUnit.MILLISECONDS.toNanos(timeoutMs));
        if (remaining <= 0) throw new ExternalIntegrationException(504, "request_budget");
        try {
            return owner.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            throw new ExternalIntegrationException(504, "shared_wait_timeout");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ExternalIntegrationException(503, "interrupted");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException failure) throw failure;
            if (failed.getCause() instanceof Error error) throw error;
            throw new ExternalIntegrationException(502, "invalid_response");
        }
    }
}
