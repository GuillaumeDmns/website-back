package com.gdamiens.website.service;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * The database reads that complete a journey search in the background (a ride's other lines, its GTFS path), a few at
 * once whatever the number of searches: just after a GTFS import nothing is cached and each may take most of a second,
 * and a handful of searches would hold every connection of the pool, the departures of everyone waiting behind them.
 * One whose turn comes too late for its search is cached for the next ones.
 */
final class JourneyLookups {

    /** Less than half of the pool ({@code spring.datasource.hikari.maximum-pool-size}) */
    static final int AT_ONCE = 4;

    private static final Semaphore TURNS = new Semaphore(AT_ONCE);

    private JourneyLookups() {
    }

    /** [lookup] when its turn comes; it must not wait for another one (they would wait for each other) */
    static <T> T inTurn(Supplier<T> lookup) {
        TURNS.acquireUninterruptibly();
        try {
            return lookup.get();
        } finally {
            TURNS.release();
        }
    }
}
