package com.gdamiens.website.utils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Small in-memory cache whose entries expire after a fixed duration, or when the value itself says something new is to
 * be had ({@link #getRenewed}). Concurrent requests for the same missing key share a single load; failed loads are not
 * cached.
 */
public class TtlCache<K, V> {

    private final Duration ttl;

    private final int maxSize;

    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();

    private final LongSupplier nanoTime;

    public TtlCache(Duration ttl, int maxSize) {
        this(ttl, maxSize, System::nanoTime);
    }

    /** Entries expiring by [clock], for what is told the time by it */
    public TtlCache(Duration ttl, int maxSize, Clock clock) {
        this(ttl, maxSize, () -> Duration.between(Instant.EPOCH, clock.instant()).toNanos());
    }

    private TtlCache(Duration ttl, int maxSize, LongSupplier nanoTime) {
        this.ttl = ttl;
        this.maxSize = maxSize;
        this.nanoTime = nanoTime;
    }

    public V get(K key, Function<K, V> loader) {
        return get(key, loader, ttl);
    }

    /**
     * @param ttl how long a value loaded earlier is still good for this call, at most the cache's own duration (a
     *            value older than that may already be gone)
     */
    public V get(K key, Function<K, V> loader, Duration ttl) {
        return get(key, loader, ttl, value -> this.ttl);
    }

    /**
     * @param goodFor how long a value just loaded is good for, at most the cache's own duration: its source's data are
     *                renewed on their own rhythm, asked again as they are rather than a fixed time after they were read
     */
    public V getRenewed(K key, Function<K, V> loader, Function<V, Duration> goodFor) {
        return get(key, loader, ttl, goodFor);
    }

    /** How long the value kept for [key] is still good for, empty when there is none or it has expired */
    public Optional<Duration> goodFor(K key) {
        Entry<V> entry = entries.get(key);
        long now = nanoTime.getAsLong();
        if (entry == null || !entry.value.isDone() || entry.isExpired(now, ttl)) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofNanos(Math.min(entry.createdAt + ttl.toNanos(), entry.renewedAt) - now));
    }

    /** The value kept for [key], without loading it: empty when there is none yet or it has expired */
    public Optional<V> ifPresent(K key) {
        Entry<V> entry = entries.get(key);
        return entry == null || !entry.value.isDone() || entry.value.isCompletedExceptionally() || entry.isExpired(nanoTime.getAsLong(), ttl)
            ? Optional.empty() : Optional.ofNullable(entry.value.join());
    }

    private V get(K key, Function<K, V> loader, Duration ttl, Function<V, Duration> goodFor) {
        long now = nanoTime.getAsLong();
        Entry<V> entry = entries.compute(key, (k, existing) ->
            existing != null && !existing.isExpired(now, ttl) ? existing : new Entry<>(new CompletableFuture<>(), now));

        if (entry.value.isDone() || !entry.claim()) {
            return join(key, entry);
        }

        try {
            V loaded = loader.apply(key);
            entry.renewedAt = nanoTime.getAsLong() + goodFor.apply(loaded).toNanos();
            entry.value.complete(loaded);
        } catch (Throwable e) {
            // An Error too: left without an answer, the entry would never expire and its callers wait for ever
            entries.remove(key, entry);
            entry.value.completeExceptionally(e);
            throw e;
        }

        if (entries.size() > maxSize) {
            evictExpired();
        }
        return join(key, entry);
    }

    public void invalidateAll() {
        entries.clear();
    }

    private V join(K key, Entry<V> entry) {
        try {
            return entry.value.join();
        } catch (CompletionException e) {
            entries.remove(key, entry);
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private void evictExpired() {
        long now = nanoTime.getAsLong();
        entries.values().removeIf(entry -> entry.isExpired(now, ttl));
        if (entries.size() > maxSize) {
            entries.clear();
        }
    }

    private static final class Entry<V> {
        private final CompletableFuture<V> value;
        private final long createdAt;
        private final AtomicBoolean claimed = new AtomicBoolean();
        /** When its source has something new, written before the value is given */
        private volatile long renewedAt;

        private Entry(CompletableFuture<V> value, long createdAt) {
            this.value = value;
            this.createdAt = createdAt;
        }

        /** Only the first caller loads the value, the others wait for it */
        private boolean claim() {
            return claimed.compareAndSet(false, true);
        }

        private boolean isExpired(long now, Duration ttl) {
            return value.isDone() && (now - createdAt > ttl.toNanos() || now - renewedAt > 0);
        }
    }
}
