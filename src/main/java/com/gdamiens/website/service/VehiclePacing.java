package com.gdamiens.website.service;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimAnswer;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.utils.ParisTime;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How often vehicles may be asked to PRIM: its estimated-timetable quota is small (1 500 a day for everyone). A line
 * watched by itself is asked alone: PRIM renews a line's own answer every 30 s, its vehicles seen a few seconds before,
 * where the whole network's is renewed every minute (measured on 12 December 2026). From {@link #NETWORK_FROM} lines on,
 * they come from the whole network's feed ({@link NetworkVehicleFeed}, a request a minute however many lines), but for those
 * it lacks or while it is down. The day's allowance is spread: a reserve usable at any time, the rest earned as the day
 * goes. While the requests made stay under half of what the day has earned so far, a line is asked again as soon as PRIM
 * has something new; then less and less often, down to a minute at what the day has earned; once ahead of it, the network
 * feed and the lines asked alone share the rate at which the allowance is earned (about a request every 75 s in all),
 * each asked less often: the network feed at most every {@link #NETWORK_LONGEST} (so that it never gets too old to be used), a line alone at most every
 * {@link #LONGEST}. Vehicles get a little staler at a busy moment instead of disappearing for the rest of the day when
 * the quota is gone. Their expected times stay right meanwhile, and the apps move them along on those.
 */
@Component
public class VehiclePacing {

    /** The network's vehicles are never asked more often, PRIM renewing them every minute */
    static final Duration SHORTEST = Duration.ofSeconds(60);

    /** A line's own are never asked more often: PRIM gives the same answer until then ({@link PrimAnswer}) */
    static final Duration LINE_SHORTEST = PrimAnswer.KEPT.plusSeconds(1);

    /** Lines watched from which a request a minute for the whole network costs less than one every 31 s for each */
    static final int NETWORK_FROM = 2;

    /** Nor kept longer: staler, they would mislead (see {@link ApiQuota} for what happens once the quota is used up) */
    static final Duration LONGEST = Duration.ofMinutes(5);

    /** The network feed is asked at least this often while lines are watched: under {@link NetworkVehicleFeed#MAX_AGE} */
    static final Duration NETWORK_LONGEST = Duration.ofSeconds(100);

    /** Share of the day's allowance usable at any time, the rest being earned from midnight to midnight */
    static final double RESERVE = 0.15;

    /**
     * A line asked within this long is being watched: the apps ask again within 90 s at most while they show it
     * (but a {@link #silent} one). Longer, a line looked at for a moment went on costing requests nobody saw
     */
    static final Duration WATCHED = Duration.ofSeconds(100);

    private static final int SECONDS_PER_DAY = 24 * 3600;

    private final ApiQuota quota;

    private final Clock clock;

    /** Share of the quota for this server: under 1 on the development machine, which shares the production's key */
    private final double share;

    /** When each line was last asked for */
    private final Map<String, Instant> watched = new ConcurrentHashMap<>();

    /** When the whole network was last asked for, null never */
    private volatile Instant networkWatched;

    /** Lines PRIM gave no journey for at their last answer: a bus at night, a line without real time */
    private final Set<String> silent = ConcurrentHashMap.newKeySet();

    /** The lines of the network feed's last snapshot, and when it was taken */
    private volatile Network network;

    private record Network(Instant at, Set<String> lineIds) {
    }

    public VehiclePacing(ApiQuota quota, Clock clock, ApplicationProperties applicationProperties) {
        this.quota = quota;
        this.clock = clock;
        this.share = applicationProperties.getVehicles().getQuotaShare();
    }

    /** {@code lineId}'s vehicles are asked for: the line is watched for a while */
    public void watch(String lineId) {
        Instant now = clock.instant();
        watched.put(lineId, now);
        watched.values().removeIf(at -> at.isBefore(now.minus(WATCHED)));
    }

    /** The vehicles of the whole network are asked for (the map of every line's): read for a while, however few lines are watched */
    public void watchNetwork() {
        networkWatched = clock.instant();
    }

    private int watchedLines(Instant now) {
        Instant since = now.minus(WATCHED);
        return (int) watched.values().stream().filter(at -> at.isAfter(since)).count();
    }

    /**
     * Enough lines are watched for the network feed to be worth asking, or the map of every line's vehicles; otherwise the
     * line is asked alone, fresher
     */
    public boolean networkAsked() {
        Instant now = clock.instant();
        Instant map = networkWatched;
        return map != null && map.isAfter(now.minus(WATCHED)) || watchedLines(now) >= NETWORK_FROM;
    }

    /** More requests made than the day has earned so far */
    public boolean aheadOfTheDay() {
        Budget budget = budget(clock.instant());
        return budget.used() > budget.earned();
    }

    /** Requests made today, against what the day has earned so far and allows in all */
    private record Budget(int used, double earned, double limit) {
    }

    private Budget budget(Instant now) {
        ApiQuota.Usage usage = quota.usage().stream()
            .filter(api -> api.api() == ApiQuota.Api.ESTIMATED_TIMETABLE)
            .findFirst()
            .orElseThrow();
        double limit = usage.limit() * share;
        // With a share of the key's quota, this server's own requests: the key's other users have theirs
        int used = share >= 1 ? usage.used() : quota.featureUsage().stream()
            .filter(feature -> feature.api() == ApiQuota.Api.ESTIMATED_TIMETABLE)
            .mapToInt(ApiQuota.FeatureUsage::calls).sum();
        double dayDone = (double) now.atZone(ParisTime.ZONE).toLocalTime().toSecondOfDay() / SECONDS_PER_DAY;
        return new Budget(used, limit * (RESERVE + (1 - RESERVE) * dayDone), limit);
    }

    /** The network feed has just been read: its lines no longer need asking alone */
    public void networkRead(Instant at, Set<String> lineIds) {
        network = new Network(at, Set.copyOf(lineIds));
    }

    /**
     * Whether PRIM has just answered without any journey for {@code lineId} (not when it didn't answer): asked alone again
     * after {@link #LONGEST} only, a page left open on it costing a request every 31 s for nothing otherwise
     */
    public void silent(String lineId, boolean without) {
        if (without) {
            silent.add(lineId);
        } else {
            silent.remove(lineId);
        }
    }

    /**
     * @return how old the vehicles of {@code lineId}, asked alone, may be before PRIM is asked again, the line counted
     * as watched
     */
    public Duration interval(String lineId) {
        watch(lineId);
        return silent.contains(lineId) ? LONGEST : interval(LINE_SHORTEST, LONGEST);
    }

    /** @return how old the network feed may be before PRIM is asked again */
    public Duration networkInterval() {
        return interval(SHORTEST, NETWORK_LONGEST);
    }

    private Duration interval(Duration shortest, Duration longest) {
        Instant now = clock.instant();
        Budget budget = budget(now);
        if (budget.used() <= budget.earned()) {
            // From the shortest at half of what the day has earned to a minute at all of it
            double spent = Math.max(0, budget.used() / budget.earned() - 0.5) * 2;
            return Duration.ofSeconds(Math.round(shortest.toSeconds() + spent * (SHORTEST.toSeconds() - shortest.toSeconds())));
        }
        // Ahead of the day: together, the network feed and the lines asked alone get what the day earns
        double secondsPerRequest = SECONDS_PER_DAY / ((1 - RESERVE) * budget.limit());
        long seconds = Math.round(Math.max(1, shares(now)) * secondsPerRequest);
        return Duration.ofSeconds(Math.clamp(seconds, SHORTEST.toSeconds(), longest.toSeconds()));
    }

    /**
     * Where the pacing stands, for the administration
     *
     * @param watchedLines   lines whose vehicles were asked in the last minutes ({@link #WATCHED})
     * @param linesAlone     of those, the ones asked alone (missing from the network feed, the feed unused, or too few
     *                       lines for it)
     * @param earned         estimated-timetable requests the day has earned so far
     * @param networkSeconds how old the network feed may be before PRIM is asked again
     */
    public record State(int watchedLines, int linesAlone, int earned, int used, int limit, long networkSeconds) {
    }

    public State state() {
        Instant now = clock.instant();
        Budget budget = budget(now);
        Network current = network;
        boolean networkUsed = current != null && !current.at().isBefore(now.minus(NetworkVehicleFeed.MAX_AGE));
        return new State(watchedLines(now), shares(now) - (networkUsed ? 1 : 0), (int) budget.earned(), budget.used(), (int) budget.limit(),
            networkInterval().toSeconds());
    }

    /** The network feed while it is in use, and each line watched that it doesn't give */
    private int shares(Instant now) {
        Network current = network;
        boolean networkUsed = current != null && !current.at().isBefore(now.minus(NetworkVehicleFeed.MAX_AGE));
        Instant since = now.minus(WATCHED);
        long alone = watched.entrySet().stream()
            .filter(entry -> entry.getValue().isAfter(since))
            .filter(entry -> !networkUsed || !current.lineIds().contains(entry.getKey()))
            .count();
        return (int) alone + (networkUsed ? 1 : 0);
    }
}
