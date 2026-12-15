package com.gdamiens.website.client;

import java.time.Duration;
import java.time.Instant;

/**
 * An answer of PRIM's real time and when PRIM made it ({@code ResponseTimestamp}). Its gateway gives the same answer
 * for 30 s from the first request that had it made (measured on 12 December 2026, stop by stop and line by line): asked
 * again sooner, a request of the quota brings nothing new; asked again right then, the answer is as fresh as it gets.
 *
 * @param madeAt null when the answer doesn't say
 */
public record PrimAnswer<T>(T value, Instant madeAt) {

    /** How long PRIM gives the same answer */
    public static final Duration KEPT = Duration.ofSeconds(30);

    /** Asked again this long after PRIM's answer expired, not just before it */
    private static final Duration MARGIN = Duration.ofMillis(500);

    /** Whatever the answer says (PRIM's clock may be off): never asked again sooner */
    static final Duration SHORTEST = Duration.ofSeconds(5);

    /** How long it is the latest PRIM has, as received at [now] */
    public Duration goodFor(Instant now) {
        Duration longest = KEPT.plus(MARGIN);
        if (madeAt == null) {
            return longest;
        }
        Duration left = Duration.between(now, madeAt.plus(longest));
        return left.compareTo(SHORTEST) < 0 ? SHORTEST : left.compareTo(longest) > 0 ? longest : left;
    }

    /** Whether it was made before [other]: PRIM's servers don't all have the same one, the next may give an older one */
    public boolean olderThan(PrimAnswer<T> other) {
        return other != null && other.madeAt() != null && madeAt != null && madeAt.isBefore(other.madeAt());
    }
}
