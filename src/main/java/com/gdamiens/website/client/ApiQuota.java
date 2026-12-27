package com.gdamiens.website.client;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.exceptions.QuotaExceededException;
import com.gdamiens.website.security.Role;
import com.gdamiens.website.utils.ParisTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Daily quotas of the PRIM APIs (marketplace account, see CLAUDE.md): requests are counted per Paris day and refused
 * above {@link #SAFETY} of the quota, so that the app degrades (no vehicles, schedule only…) instead of having the
 * key blocked. Guest devices (the caller's authentication, propagated to the worker threads) only get
 * {@code application.quota.guest-share} of each quota, at most {@link #GUEST_HOURS}th of it per hour: however many
 * guests there are, the accounts keep the rest. Background tasks count as accounts.
 * <p>
 * Each request is counted under the {@link Feature} that made it, to know where the quotas go. The count follows
 * PRIM's own (its answers say how much of the day's quota is left: other users of the key, such as a development
 * machine, count too) and survives restarts ({@code ApiQuotaStore} saves it).
 */
@Component
public class ApiQuota {

    private static final Logger log = LoggerFactory.getLogger(ApiQuota.class);

    /** Share of a quota used at most, the rest kept for restarts and manual calls */
    private static final double SAFETY = 0.9;

    /** The guests' share is spread over this many hours at least, so that a morning burst can't use the whole day's */
    private static final int GUEST_HOURS = 16;

    public enum Api {
        /** Prochains passages, requête unitaire (stop-monitoring) */
        STOP_MONITORING(1_000_000),
        /** Prochains passages, requête globale (estimated-timetable, also with a LineRef: measured 11 October 2026) */
        ESTIMATED_TIMETABLE(1_500),
        /** Calculateur Île-de-France Mobilités, accès générique v2 (Navitia: journeys, places, walking paths) */
        NAVITIA(20_000),
        /** Messages Info Trafic, requête globale (disruptions_bulk) */
        DISRUPTIONS_BULK(18_000);

        final int perDay;

        Api(int perDay) {
            this.perDay = perDay;
        }

        /** PRIM's daily quota */
        public int perDay() {
            return perDay;
        }
    }

    /** What a request is for: where the quotas go */
    public enum Feature {
        DEPARTURES(Api.STOP_MONITORING),
        VEHICLES(Api.ESTIMATED_TIMETABLE),
        JOURNEYS(Api.NAVITIA),
        /** Walking paths of the Vélib rides */
        WALKING_PATHS(Api.NAVITIA),
        /** Every text typed asks its own while the Géoplateforme is down: the journeys keep the rest of the quota */
        PLACES(Api.NAVITIA, 0.2),
        TRAFFIC(Api.DISRUPTIONS_BULK);

        private final Api api;

        /** Part of the API's quota it may use, and of the guests' share of it */
        private final double share;

        Feature(Api api) {
            this(api, 1);
        }

        Feature(Api api, double share) {
            this.api = api;
            this.share = share;
        }

        public Api api() {
            return api;
        }
    }

    private record Counters(AtomicInteger day, AtomicInteger guestDay, AtomicInteger guestHour) {
        Counters() {
            this(new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
        }
    }

    /** What PRIM said at its last answer */
    private record Observed(int used, int limit, Instant at) {
    }

    private final Map<Api, Counters> counters = new EnumMap<>(Api.class);

    private final Map<Feature, Counters> features = new EnumMap<>(Feature.class);

    private final Map<Api, Observed> observed = new EnumMap<>(Api.class);

    /**
     * What each API had used at the end of the day before (PRIM's count, else ours), until PRIM is seen to have started
     * again: the time it does isn't written anywhere
     */
    private final Map<Api, Integer> dayBefore = new ConcurrentHashMap<>();

    /** From this hour, PRIM has started again whatever it says */
    private static final int STARTED_AGAIN = 6;

    /** Read at each call: an admin may change the guests' share ({@code Settings}) */
    private final ApplicationProperties.Quota quota;

    private final Clock clock;

    private LocalDateTime hour;

    public ApiQuota(ApplicationProperties applicationProperties, Clock clock) {
        this.quota = applicationProperties.getQuota();
        this.clock = clock;
        this.hour = currentHour();
        for (Api api : Api.values()) {
            counters.put(api, new Counters());
        }
        for (Feature feature : Feature.values()) {
            features.put(feature, new Counters());
        }
    }

    /**
     * Counts a request for [feature] by the current caller
     *
     * @throws QuotaExceededException 503 when the day's quota, or the guests' share for a guest, is used up, or the part
     *                                of it the feature may use
     */
    public void consume(Feature feature) {
        resetOnNewPeriod();
        Api api = feature.api();
        Counters counter = counters.get(api);

        boolean guest = Role.isGuest(SecurityContextHolder.getContext().getAuthentication());
        if (feature.share < 1) {
            requireShare(feature, guest);
        }
        if (guest) {
            int guestLimit = (int) (api.perDay * quota.getGuestShare());
            int guestHourLimit = Math.max(1, guestLimit / GUEST_HOURS);
            if (counter.guestDay().incrementAndGet() > guestLimit | counter.guestHour().incrementAndGet() > guestHourLimit) {
                counter.guestDay().decrementAndGet();
                counter.guestHour().decrementAndGet();
                throw new QuotaExceededException("Guest share of " + api + " used up", QuotaExceededException.GUEST_QUOTA_EXHAUSTED);
            }
        }

        int limit = (int) (api.perDay * SAFETY);
        int count = counter.day().incrementAndGet();
        if (count > limit) {
            counter.day().decrementAndGet();
            if (guest) {
                counter.guestDay().decrementAndGet();
                counter.guestHour().decrementAndGet();
            }
            throw new QuotaExceededException("Daily quota of " + api + " used up", QuotaExceededException.QUOTA_EXHAUSTED);
        }
        features.get(feature).day().incrementAndGet();
        if (guest) {
            features.get(feature).guestDay().incrementAndGet();
            features.get(feature).guestHour().incrementAndGet();
        }
        if (count == limit / 2 || count == limit * 8 / 10) {
            log.warn("{} requests to {} today ({} allowed, {} by guests)", count, api, limit, counter.guestDay().get());
        }
    }

    /** Read before the request is counted: simultaneous ones may go over the share by a few, never over the quota */
    private void requireShare(Feature feature, boolean guest) {
        Counters used = features.get(feature);
        double guestLimit = feature.api.perDay * quota.getGuestShare() * feature.share;
        if (guest && (used.guestDay().get() >= guestLimit || used.guestHour().get() >= guestLimit / GUEST_HOURS)) {
            throw new QuotaExceededException("Guest share of " + feature.api + " for " + feature + " used up", QuotaExceededException.GUEST_QUOTA_EXHAUSTED);
        }
        if (used.day().get() >= feature.api.perDay * SAFETY * feature.share) {
            throw new QuotaExceededException("Share of " + feature.api + " for " + feature + " used up", QuotaExceededException.QUOTA_EXHAUSTED);
        }
    }

    /**
     * [request] counted as the server's own, not in the guests' share: what it gives is shared by every caller, and its
     * pace is not the caller's ({@code VehiclePacing})
     */
    public static <T> T asServer(Supplier<T> request) {
        SecurityContext caller = SecurityContextHolder.getContext();
        SecurityContextHolder.clearContext();
        try {
            return request.get();
        } finally {
            SecurityContextHolder.setContext(caller);
        }
    }

    /**
     * PRIM's count, from the headers of its answer: the local count catches up with it (the key's other users count
     * too), never goes back. An answer to a request of the day before is left out, and so is a count that still is the
     * day before's: poured into the new day, it would slow the vehicles down, or stop them, until the next one.
     *
     * @param asked     the {@link #day} the request was made: an answer coming after midnight counts the day before
     * @param limit     {@code x-ratelimit-limit-day}
     * @param remaining {@code x-ratelimit-remaining-day}
     */
    public void observe(Api api, LocalDate asked, int limit, int remaining) {
        resetOnNewPeriod();
        if (!asked.equals(day())) {
            return;
        }
        int used = Math.max(0, limit - remaining);
        if (notStartedAgain(api, used)) {
            return;
        }
        observed.put(api, new Observed(used, limit, clock.instant()));
        counters.get(api).day().accumulateAndGet(used, Math::max);
        if (limit != api.perDay) {
            log.warn("PRIM's daily quota of {} is {}, not {}", api, limit, api.perDay);
        }
    }

    /** Whether PRIM's count, [used], still is the day before's: as high as it was then, in the first hours of the day */
    private boolean notStartedAgain(Api api, int used) {
        Integer before = dayBefore.get(api);
        if (before == null) {
            return false;
        }
        if (used >= before && currentHour().getHour() < STARTED_AGAIN) {
            return true;
        }
        // Once a day: its time tells when PRIM starts its days
        if (dayBefore.remove(api) != null) {
            log.info("First count of {} by PRIM taken for today: {} used, {} the day before", api, used, before);
        }
        return false;
    }

    /**
     * Use of a quota today, for the admin status
     *
     * @param primUsed       used according to PRIM at its last answer (null before one today)
     * @param primObservedAt when PRIM said so
     */
    public record Usage(Api api, int used, int limit, int guestUsed, int guestLimit, Integer primUsed, Integer primLimit,
                        Instant primObservedAt) {
    }

    public List<Usage> usage() {
        resetOnNewPeriod();
        List<Usage> usage = new ArrayList<>();
        counters.forEach((api, counter) -> {
            Observed prim = observed.get(api);
            usage.add(new Usage(api, counter.day().get(), (int) (api.perDay * SAFETY), counter.guestDay().get(),
                (int) (api.perDay * quota.getGuestShare()), prim == null ? null : prim.used(), prim == null ? null : prim.limit(),
                prim == null ? null : prim.at()));
        });
        return usage;
    }

    /** Requests of a feature today, by this server, and the guests' share of them */
    public record FeatureUsage(Feature feature, Api api, int calls, int guestCalls) {
    }

    public List<FeatureUsage> featureUsage() {
        resetOnNewPeriod();
        List<FeatureUsage> usage = new ArrayList<>();
        features.forEach((feature, counter) ->
            usage.add(new FeatureUsage(feature, feature.api(), counter.day().get(), counter.guestDay().get())));
        return usage;
    }

    /** Requests counted today, per API */
    public Map<Api, Integer> today() {
        resetOnNewPeriod();
        Map<Api, Integer> today = new EnumMap<>(Api.class);
        counters.forEach((api, counter) -> today.put(api, counter.day().get()));
        return today;
    }

    /** The Paris day being counted */
    public LocalDate day() {
        resetOnNewPeriod();
        return hour.toLocalDate();
    }

    /**
     * Counts of a day saved before a restart: kept when it is today (the counts go on from there)
     */
    public void restore(LocalDate day, List<FeatureUsage> saved) {
        if (!day.equals(day())) {
            return;
        }
        for (FeatureUsage usage : saved) {
            features.get(usage.feature()).day().accumulateAndGet(usage.calls(), Math::max);
            features.get(usage.feature()).guestDay().accumulateAndGet(usage.guestCalls(), Math::max);
        }
        for (Api api : Api.values()) {
            int calls = saved.stream().filter(usage -> usage.api() == api).mapToInt(FeatureUsage::calls).sum();
            int guestCalls = saved.stream().filter(usage -> usage.api() == api).mapToInt(FeatureUsage::guestCalls).sum();
            counters.get(api).day().accumulateAndGet(calls, Math::max);
            counters.get(api).guestDay().accumulateAndGet(guestCalls, Math::max);
        }
    }

    private synchronized void resetOnNewPeriod() {
        LocalDateTime now = currentHour();
        if (now.equals(hour)) {
            return;
        }
        boolean newDay = !now.toLocalDate().equals(hour.toLocalDate());
        if (newDay) {
            dayBefore.clear();
            // Nothing used tells nothing of PRIM's count, nor does a day further back
            if (now.toLocalDate().equals(hour.toLocalDate().plusDays(1))) {
                counters.forEach((api, counter) -> {
                    Observed prim = observed.get(api);
                    int used = prim == null ? counter.day().get() : prim.used();
                    if (used > 0) {
                        dayBefore.put(api, used);
                    }
                });
            }
        }
        hour = now;
        counters.values().forEach(counter -> {
            counter.guestHour().set(0);
            if (newDay) {
                counter.day().set(0);
                counter.guestDay().set(0);
            }
        });
        features.values().forEach(counter -> counter.guestHour().set(0));
        if (newDay) {
            features.values().forEach(counter -> {
                counter.day().set(0);
                counter.guestDay().set(0);
            });
            observed.clear();
        }
    }

    private LocalDateTime currentHour() {
        return LocalDateTime.now(clock.withZone(ParisTime.ZONE)).truncatedTo(ChronoUnit.HOURS);
    }
}
