package com.gdamiens.website.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A value loaded on the first request, then reloaded by the first request that finds its source has something new;
 * nothing is loaded while nobody asks. The new value is waited for a moment ([patience]): given the previous one at
 * once, whoever asks as its source renews it would always be one behind. Past it the previous one is given, the new one
 * coming in the background, unless it is too old (nobody had asked for a while): waited for longer then. A failed reload
 * keeps the previous value, tried again after {@link #RETRY}.
 */
public final class Refreshed<T> {

    private static final Logger log = LoggerFactory.getLogger(Refreshed.class);

    /** A reload that failed is tried again after this long */
    static final Duration RETRY = Duration.ofSeconds(15);

    /** How long a request waits for the new value when the previous one is too old */
    static final Duration LONG_PATIENCE = Duration.ofSeconds(2);

    private record Loaded<T>(T value, Instant at, Instant renewedAt) {
    }

    private final String name;

    private final Duration tooOld;

    private final Duration patience;

    private final Supplier<T> loader;

    private final Function<T, Duration> goodFor;

    private final Clock clock;

    private Fallback<T> fallback;

    private record Fallback<T>(T value, Duration retry) {
    }

    private volatile Loaded<T> loaded;

    /** The reload on its way, shared by the requests waiting for it */
    private CompletableFuture<Void> refreshing;

    private Instant failedAt;

    /**
     * @param patience how long a request waits for the new value rather than taking the previous one
     * @param tooOld   older than this, the previous value is worth waiting longer ({@link #LONG_PATIENCE})
     * @param goodFor  how long a value just loaded is the latest its source has
     */
    public Refreshed(String name, Duration patience, Duration tooOld, Supplier<T> loader, Function<T, Duration> goodFor, Clock clock) {
        this.name = name;
        this.patience = patience;
        this.tooOld = tooOld;
        this.loader = loader;
        this.goodFor = goodFor;
        this.clock = clock;
    }

    /** With [value] for [retry] when the first load fails, instead of failing the request */
    public Refreshed<T> withFallback(T value, Duration retry) {
        this.fallback = new Fallback<>(value, retry);
        return this;
    }

    /** The latest value, the previous one when the new one takes too long to come */
    public T get() {
        return get(patience);
    }

    /** The value at once, the new one coming in the background: only waited for when the previous one is too old */
    public T getAtOnce() {
        return get(Duration.ZERO);
    }

    private T get(Duration patience) {
        Loaded<T> current = loaded;
        if (current == null) {
            synchronized (this) {
                if (loaded == null) {
                    loaded = firstLoad();
                }
                return loaded.value();
            }
        }
        Instant now = clock.instant();
        if (!current.renewedAt().isBefore(now)) {
            return current.value();
        }
        CompletableFuture<Void> refresh = refresh(now);
        Duration wait = current.at().isBefore(now.minus(tooOld)) ? LONG_PATIENCE : patience;
        if (refresh == null || wait.isZero()) {
            return current.value();
        }
        try {
            refresh.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // The previous value then
        }
        return loaded.value();
    }

    /** The reload on its way, started when there is none; null while the last one's failure is too recent */
    private synchronized CompletableFuture<Void> refresh(Instant now) {
        if (refreshing != null) {
            return refreshing;
        }
        if (!loaded.renewedAt().isBefore(now)) {
            return CompletableFuture.completedFuture(null);
        }
        if (failedAt != null && failedAt.isAfter(now.minus(RETRY))) {
            return null;
        }
        CompletableFuture<Void> started = new CompletableFuture<>();
        refreshing = started;
        Thread.ofVirtual().name(name + "-refresh").start(() -> {
            Loaded<T> reloaded = null;
            try {
                reloaded = load();
            } catch (Throwable e) {
                // An Error too: this reload would stay on its way for ever, and no other one be started
                log.warn("{} refresh failed, keeping the data of {}", name, loaded.at(), e);
            }
            synchronized (this) {
                if (reloaded != null) {
                    loaded = reloaded;
                }
                failedAt = reloaded == null ? clock.instant() : null;
                refreshing = null;
            }
            started.complete(null);
        });
        return started;
    }

    /** Loads it now, keeping the previous value on failure */
    public Instant reload() {
        Loaded<T> reloaded = load();
        synchronized (this) {
            loaded = reloaded;
        }
        return reloaded.at();
    }

    /** The value loaded last, without loading nor refreshing it */
    public Optional<T> peek() {
        return Optional.ofNullable(loaded).map(Loaded::value);
    }

    public Optional<Instant> loadedAt() {
        return Optional.ofNullable(loaded).map(Loaded::at);
    }

    /** How long the value loaded last is still the latest, empty when its source may have something new */
    public Optional<Duration> goodFor() {
        Instant now = clock.instant();
        return Optional.ofNullable(loaded).map(Loaded::renewedAt).filter(at -> at.isAfter(now)).map(at -> Duration.between(now, at));
    }

    private Loaded<T> firstLoad() {
        try {
            return load();
        } catch (RuntimeException e) {
            if (fallback == null) {
                throw e;
            }
            log.warn("{} unavailable, tried again in {}", name, fallback.retry(), e);
            Instant now = clock.instant();
            return new Loaded<>(fallback.value(), now, now.plus(fallback.retry()));
        }
    }

    private Loaded<T> load() {
        T value = loader.get();
        Instant now = clock.instant();
        return new Loaded<>(value, now, now.plus(goodFor.apply(value)));
    }
}
