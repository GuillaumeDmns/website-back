package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.client.siri.EstimatedVehicleJourney;
import com.gdamiens.website.configuration.ApplicationProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The vehicle journeys of the whole network, asked to PRIM in one request (estimated-timetable "requête globale") about
 * every minute while the vehicles of several lines are watched, nothing otherwise ({@link VehiclePacing} gives the
 * pace, and says when it is worth it). One request serves every line, where asking each line alone costs a request per
 * line: the estimated-timetable quota is small. It is made when PRIM has just renewed the journeys, once a minute,
 * rather than a minute after the last one. A line missing from it or a snapshot older than {@link #MAX_AGE} (PRIM down,
 * quota used up) are asked line by line ({@link VehicleService}).
 * <p>
 * Off with {@code application.vehicles.network-feed} (the development machine, which shares the production's PRIM
 * key). The snapshot lives in memory, each line's journeys kept as JSON until asked for (about 30 MB in all).
 */
@Component
public class NetworkVehicleFeed {

    private static final Logger log = LoggerFactory.getLogger(NetworkVehicleFeed.class);

    /** An older snapshot is not used: its lines are asked alone */
    public static final Duration MAX_AGE = Duration.ofMinutes(2);

    /**
     * PRIM renews the journeys of the whole network together, every minute, and gives them a few seconds later (measured
     * on 12 December 2026)
     */
    static final Duration RENEWED = Duration.ofSeconds(68);

    /** The time to read the network, for the apps told when to ask again */
    private static final Duration READING = Duration.ofSeconds(4);

    /**
     * One line's journeys in a snapshot
     *
     * @param at when the snapshot was read
     */
    public record Line(Instant at, byte[] json) {

        public List<EstimatedVehicleJourney> journeys() {
            return PrimRealtimeClient.readJourneys(json);
        }
    }

    /**
     * @param madeAt     when PRIM made it, null when it doesn't say
     * @param recordedAt when its journeys were renewed, null when they don't say
     */
    private record Snapshot(Instant at, Map<String, byte[]> lines, Instant madeAt, Instant recordedAt) {
    }

    private final PrimRealtimeClient primRealtimeClient;

    private final VehiclePacing pacing;

    private final Clock clock;

    private final boolean enabled;

    private final TaskJournal tasks;

    private final ReentrantLock reading = new ReentrantLock();

    private volatile Snapshot snapshot;

    /** Last request, answered or not: a failure is not tried again before the next one is due */
    private volatile Instant attempted;

    public NetworkVehicleFeed(PrimRealtimeClient primRealtimeClient, VehiclePacing pacing, Clock clock,
                              ApplicationProperties applicationProperties, TaskJournal tasks) {
        this.tasks = tasks;
        this.primRealtimeClient = primRealtimeClient;
        this.pacing = pacing;
        this.clock = clock;
        this.enabled = applicationProperties.getVehicles().isNetworkFeed();
    }

    /**
     * @return the line's journeys in the current snapshot, empty when it is too old (a minute when it is no longer read:
     * too few lines watched) or lacks the line (then the line is asked alone)
     */
    public Optional<Line> line(String lineId) {
        Snapshot current = snapshot;
        Duration maxAge = pacing.networkAsked() ? MAX_AGE : VehiclePacing.SHORTEST;
        if (current == null || current.at().isBefore(clock.instant().minus(maxAge))) {
            return Optional.empty();
        }
        return Optional.ofNullable(current.lines().get(lineId)).map(json -> new Line(current.at(), json));
    }

    /** When the current snapshot was read, empty when it is too old to be used */
    public Optional<Instant> usableAt() {
        return Optional.ofNullable(snapshot).map(Snapshot::at).filter(at -> !at.isBefore(clock.instant().minus(MAX_AGE)));
    }

    /** Whether the whole network is asked here at all (not on the development machine) */
    public boolean enabled() {
        return enabled;
    }

    /**
     * Reads the network when enough lines are watched and the snapshot is due. At a fixed rate, each run on a thread of its
     * own: the {@code fixedDelay} tasks share a single one, which neither a slow answer may hold nor another task delay
     */
    @Scheduled(initialDelay = 5, fixedRate = 2, timeUnit = TimeUnit.SECONDS)
    public void tick() {
        if (!enabled || !pacing.networkAsked() || clock.instant().isBefore(nextRead())) {
            return;
        }
        read();
    }

    /**
     * When the network is to be read again: as {@link VehiclePacing} paces it, sooner when PRIM has renewed the journeys
     * since (read once at the wrong moment of its minute, they would stay up to a minute behind), unless the requests
     * made are ahead of the day
     */
    private Instant nextRead() {
        Instant last = attempted;
        if (last == null) {
            return Instant.MIN;
        }
        Instant paced = last.plus(pacing.networkInterval());
        Snapshot current = snapshot;
        if (current == null || current.recordedAt() == null || pacing.aheadOfTheDay()) {
            return paced;
        }
        Instant renewed = current.recordedAt().plus(RENEWED);
        Instant given = last.plus(VehiclePacing.LINE_SHORTEST);
        Instant aligned = renewed.isAfter(given) ? renewed : given;
        return aligned.isBefore(paced) ? aligned : paced;
    }

    /** How long the snapshot's vehicles are the latest, empty when it isn't read again or is due */
    public Optional<Duration> freshFor() {
        if (!enabled || !pacing.networkAsked() || snapshot == null) {
            return Optional.empty();
        }
        return Optional.of(Duration.between(clock.instant(), nextRead()).plus(READING)).filter(Duration::isPositive);
    }

    /** Asks PRIM for the whole network now; the current snapshot is kept when it fails */
    public void read() {
        if (!reading.tryLock()) {
            return;
        }
        try {
            tasks.run("vehicles-network", () -> {
                try {
                    Instant start = clock.instant();
                    attempted = start;
                    PrimRealtimeClient.NetworkJourneys journeys = primRealtimeClient.getNetworkVehicleJourneys();
                    Instant at = clock.instant();
                    Instant madeAt = journeys.madeAt();
                    Snapshot current = snapshot;
                    if (madeAt != null && current != null && current.madeAt() != null && madeAt.isBefore(current.madeAt())) {
                        // PRIM's servers don't all have the same answer: the vehicles would go back where they were
                        log.info("Network vehicle journeys of {} left out: those of {} already read", madeAt, current.madeAt());
                        return;
                    }
                    Map<String, byte[]> lines = journeys.lines();
                    // Not after PRIM's answer: one of the operators' clocks is ahead
                    Instant recordedAt = madeAt != null && journeys.recordedAt() != null && journeys.recordedAt().isAfter(madeAt)
                        ? madeAt : journeys.recordedAt();
                    snapshot = new Snapshot(at, Map.copyOf(lines), madeAt, recordedAt);
                    pacing.networkRead(at, lines.keySet());
                    log.info("Network vehicle journeys read in {} ms: {} lines", Duration.between(start, at).toMillis(), lines.size());
                } catch (RuntimeException e) {
                    // Quota used up, PRIM down or an unreadable answer: lines are asked alone once the snapshot is too old
                    tasks.failed(e);
                    log.warn("Network vehicle journeys not read: {}", e.getMessage());
                }
            });
        } finally {
            reading.unlock();
        }
    }

    /**
     * @param enabled     the network feed is on ({@code application.vehicles.network-feed})
     * @param snapshotAt  when the snapshot in use was read, null without one
     * @param lines       lines in it
     * @param attemptedAt last request, answered or not
     * @param usable      the snapshot is young enough to be used ({@link #MAX_AGE})
     */
    public record Status(boolean enabled, Instant snapshotAt, int lines, Instant attemptedAt, boolean usable) {
    }

    public Status status() {
        Snapshot current = snapshot;
        return new Status(enabled, current == null ? null : current.at(), current == null ? 0 : current.lines().size(), attempted,
            current != null && !current.at().isBefore(clock.instant().minus(MAX_AGE)));
    }

    /** Forgets the snapshot (integration tests: one application for all of them) */
    public void clear() {
        snapshot = null;
        attempted = null;
        pacing.networkRead(Instant.EPOCH, Set.of());
    }
}
