package com.gdamiens.website.security;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.exceptions.CustomException;
import io.github.bucket4j.Bucket;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Usage allowed per guest device or account over hours and days (the per-minute limit is {@link RateLimitFilter}'s),
 * for what costs a PRIM call each time: the journey searches. In memory, like {@link RateLimiter}.
 */
@Component
public class UsageBudgets {

    /** Problem detail code: no more journey searches for this account for now */
    public static final String JOURNEY_LIMIT = "journey_limit";

    /** Problem detail code: no more journey searches for this guest device today, signing in gives more */
    public static final String GUEST_JOURNEY_LIMIT = "guest_journey_limit";

    private static final Duration DAY = Duration.ofDays(1);

    private final RateLimiter rateLimiter;

    private final ApplicationProperties.Budget budget;

    public UsageBudgets(RateLimiter rateLimiter, ApplicationProperties applicationProperties) {
        this.rateLimiter = rateLimiter;
        this.budget = applicationProperties.getBudget();
    }

    /**
     * Counts a journey search of the caller, at the address [ip]: a guest device has its own budget, and the guest
     * devices of an address share another (a device is only a token, and an address gets many)
     *
     * @return the search counted, given back if it fails
     * @throws CustomException 429 ({@link #JOURNEY_LIMIT} or {@link #GUEST_JOURNEY_LIMIT}) when its budget is used up
     */
    public CountedJourney consumeJourney(Authentication authentication, String ip) {
        boolean guest = Role.isGuest(authentication);
        String caller = "journeys:" + authentication.getName();
        List<Bucket> buckets = guest
            ? List.of(
                rateLimiter.bucket(caller, DAY, () -> Bucket.builder()
                    .addLimit(limit -> limit.capacity(budget.getGuestJourneysPerDay()).refillGreedy(budget.getGuestJourneysPerDay(), DAY))
                    .build()),
                rateLimiter.bucket("guest-journeys:" + ip, DAY, () -> Bucket.builder()
                    .addLimit(limit -> limit.capacity(budget.getGuestJourneysPerIpPerDay()).refillGreedy(budget.getGuestJourneysPerIpPerDay(), DAY))
                    .build()))
            : List.of(rateLimiter.bucket(caller, DAY, () -> Bucket.builder()
                .addLimit(limit -> limit.capacity(budget.getUserJourneysPerDay()).refillGreedy(budget.getUserJourneysPerDay(), DAY))
                .addLimit(limit -> limit.capacity(budget.getUserJourneysPerHour()).refillGreedy(budget.getUserJourneysPerHour(), Duration.ofHours(1)))
                .build()));

        List<Bucket> taken = new ArrayList<>();
        for (Bucket bucket : buckets) {
            if (!bucket.tryConsume(1)) {
                new CountedJourney(taken).giveBack();
                throw new CustomException(guest ? "Journey searches of this device used up for today, sign in for more"
                    : "Too many journey searches, retry later", HttpStatus.TOO_MANY_REQUESTS, guest ? GUEST_JOURNEY_LIMIT : JOURNEY_LIMIT);
            }
            taken.add(bucket);
        }
        return new CountedJourney(taken);
    }

    /** A journey search counted in every budget of its caller */
    public record CountedJourney(List<Bucket> buckets) {

        /** The caller got no answer: the search doesn't count */
        public void giveBack() {
            buckets.forEach(bucket -> bucket.addTokens(1));
        }
    }

    /**
     * Counts a guest token given to an IP address
     *
     * @throws CustomException 429 when the address got too many this hour
     */
    public void consumeGuestToken(String ip) {
        int perHour = budget.getGuestTokensPerIpPerHour();
        boolean consumed = rateLimiter.tryConsume("guest-tokens:" + ip, Duration.ofHours(1), () -> Bucket.builder()
            .addLimit(limit -> limit.capacity(perHour).refillGreedy(perHour, Duration.ofHours(1)))
            .build()).isConsumed();

        if (!consumed) {
            throw new CustomException("Too many guest tokens from this address, retry later", HttpStatus.TOO_MANY_REQUESTS);
        }
    }
}
