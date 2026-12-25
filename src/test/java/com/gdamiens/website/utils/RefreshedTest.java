package com.gdamiens.website.utils;

import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class RefreshedTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-12T18:00:00Z"));

    private final AtomicInteger loads = new AtomicInteger();

    private Refreshed<Integer> refreshed(Duration patience, Supplier<Integer> loader) {
        return new Refreshed<>("test", patience, Duration.ofMinutes(3), loader, value -> MINUTE, clock);
    }

    @Test
    void nothingIsLoadedWhileItsSourceHasNothingNew() {
        Refreshed<Integer> value = refreshed(MINUTE, loads::incrementAndGet);

        assertThat(value.peek()).isEmpty();
        assertThat(value.get()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(45));

        assertThat(value.get()).isEqualTo(1);
        assertThat(value.goodFor()).contains(Duration.ofSeconds(15));
    }

    @Test
    void whoeverAsksAsItsSourceRenewsItGetsTheNewOne() {
        Refreshed<Integer> value = refreshed(MINUTE, loads::incrementAndGet);
        value.get();
        clock.advance(Duration.ofSeconds(61));

        assertThat(value.goodFor()).isEmpty();
        assertThat(value.get()).isEqualTo(2);
    }

    @Test
    void theOneKeptIsGivenWhenTheNewOneTakesTooLong() throws InterruptedException {
        CountDownLatch slow = new CountDownLatch(1);
        Refreshed<Integer> value = refreshed(Duration.ofMillis(20), () -> {
            int load = loads.incrementAndGet();
            if (load > 1) {
                awaitLatch(slow);
            }
            return load;
        });
        value.get();
        clock.advance(Duration.ofSeconds(61));

        assertThat(value.get()).isEqualTo(1);
        // One reload for everyone waiting
        assertThat(value.get()).isEqualTo(1);
        slow.countDown();

        await().atMost(Duration.ofSeconds(5)).until(() -> value.peek().orElseThrow() == 2);
        assertThat(loads).hasValue(2);
    }

    @Test
    void anErrorDoesNotStopTheReloads() {
        Refreshed<Integer> value = refreshed(Duration.ofSeconds(5), () -> {
            int load = loads.incrementAndGet();
            if (load == 2) {
                throw new AssertionError("a class missing from a jar");
            }
            return load;
        });
        value.get();
        clock.advance(Duration.ofSeconds(61));

        assertThat(value.get()).isEqualTo(1);
        clock.advance(Refreshed.RETRY.plusSeconds(1));
        assertThat(value.get()).isEqualTo(3);
    }

    @Test
    void anErrorOfTheFirstLoadIsThrownThenForgotten() {
        Refreshed<Integer> value = refreshed(MINUTE, () -> {
            if (loads.incrementAndGet() == 1) {
                throw new AssertionError("a class missing from a jar");
            }
            return loads.get();
        });

        assertThatThrownBy(value::get).isInstanceOf(AssertionError.class);
        assertThat(value.get()).isEqualTo(2);
    }

    @Test
    void atOnceDoesNotWaitUnlessTheOneKeptIsTooOld() {
        CountDownLatch never = new CountDownLatch(1);
        Refreshed<Integer> value = refreshed(MINUTE, () -> {
            int load = loads.incrementAndGet();
            if (load == 2) {
                awaitLatch(never);
            }
            return load;
        });
        value.get();
        clock.advance(Duration.ofSeconds(61));
        assertThat(value.getAtOnce()).isEqualTo(1);
        never.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> value.peek().orElseThrow() == 2);

        // A night without anyone: yesterday's is not given
        clock.advance(Duration.ofHours(8));

        assertThat(value.getAtOnce()).isEqualTo(3);
    }

    @Test
    void aFailedReloadKeepsTheOneBeforeAndIsTriedAgainLater() {
        Refreshed<Integer> value = refreshed(MINUTE, () -> {
            if (loads.incrementAndGet() == 2) {
                throw new IllegalStateException("down");
            }
            return loads.get();
        });
        value.get();
        clock.advance(Duration.ofSeconds(61));

        assertThat(value.get()).isEqualTo(1);
        assertThat(value.get()).isEqualTo(1);
        assertThat(loads).hasValue(2);

        clock.advance(Refreshed.RETRY.plusSeconds(1));
        assertThat(value.get()).isEqualTo(3);
    }

    @Test
    void aFirstLoadFailsTheRequestUnlessThereIsAFallback() {
        Supplier<Integer> down = () -> {
            loads.incrementAndGet();
            throw new IllegalStateException("down");
        };
        assertThatThrownBy(() -> refreshed(MINUTE, down).get()).isInstanceOf(IllegalStateException.class);

        Refreshed<Integer> value = refreshed(MINUTE, down).withFallback(0, Duration.ofMinutes(5));
        assertThat(value.get()).isZero();
        assertThat(value.get()).isZero();
        assertThat(loads).hasValue(2);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
