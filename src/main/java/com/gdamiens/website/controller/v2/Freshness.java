package com.gdamiens.website.controller.v2;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;

import java.time.Duration;
import java.util.Optional;

/**
 * Tells the callers how long an answer is the latest there is ({@code Cache-Control: private, max-age}): the apps ask
 * again right then, as the sources renew their data, rather than on a clock of their own (up to a period behind, or for
 * the same answer again), and a page opened again meanwhile asks nothing. Only for answers that are everyone's, never
 * an account's; nothing said leaves Spring Security's {@code no-store}.
 */
final class Freshness {

    /** What comes from the GTFS: it changes twice a day, its answers are the same for a while */
    static final Duration NETWORK = Duration.ofMinutes(10);

    private Freshness() {
    }

    static void say(HttpServletResponse response, Duration goodFor) {
        // Rounded up: asked again once there is something new, not just before
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, max-age=" + Math.max(1, (goodFor.toMillis() + 999) / 1000));
    }

    static void say(HttpServletResponse response, Optional<Duration> goodFor) {
        goodFor.ifPresent(duration -> say(response, duration));
    }
}
