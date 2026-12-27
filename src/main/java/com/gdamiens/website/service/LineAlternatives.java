package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.JourneyOption;
import com.gdamiens.website.controller.object.v2.JourneySection;
import com.gdamiens.website.controller.object.v2.JourneySection.Kind;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.ScheduledRide;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.utils.TtlCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Other lines doing a ride of a journey. Navitia gives each ride on one line only and never groups the lines that would
 * do it as well: the RER A and the Transilien L from Sartrouville to La Défense, the A and the J from Sartrouville to
 * Poissy. Worked out from the GTFS only, never a Navitia call: lines of the same kind as the planned one (trains, metros
 * and trams together, buses together; no replacement buses) whose branches serve the boarding stop area then the
 * alighting one, with scheduled rides between them leaving around the planned departure that usually take at most
 * {@link #EXTRA_RIDE} or {@link #EXTRA_SHARE} longer than the planned line's.
 * <p>
 * The lines serving both stop areas in that order are cached per planned line and pair of stop areas until the next GTFS
 * import, the scheduled rides per line, pair and service day ({@link RideService#scheduledDay}). Lookups run in
 * parallel (a few at once, {@link JourneyLookups}) within {@link #BUDGET}: what is not ready is left out of this answer and cached for the next requests.
 */
@Service
public class LineAlternatives {

    private static final Logger LOGGER = LoggerFactory.getLogger(LineAlternatives.class);

    /** Time the lookups may add to a journey request, from when they start */
    static final Duration BUDGET = Duration.ofMillis(500);

    /** An alternative's usual ride may be this much longer than the planned line's… */
    static final Duration EXTRA_RIDE = Duration.ofMinutes(5);

    /** …or this share of it, whichever is more */
    static final double EXTRA_SHARE = 0.3;

    /** Scheduled rides leaving this close to the planned departure give the usual ride time, and say a line runs then */
    static final Duration AROUND = Duration.ofMinutes(45);

    private final NetworkService networkService;

    private final RideService rideService;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** Lines of the planned one's kind serving [from] then [to], until the next GTFS import */
    private final TtlCache<Ride, List<LineSummary>> candidates = new TtlCache<>(Duration.ofHours(30), 20000);

    public LineAlternatives(NetworkService networkService, RideService rideService) {
        this.networkService = networkService;
        this.rideService = rideService;
    }

    /** A new GTFS replaced the previous one: its lines and branches may differ */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        candidates.invalidateAll();
    }

    /** A line's ride between two stop areas */
    record Ride(String lineId, String fromId, String toId) {
    }

    /** A ride of a journey: the planned line, its stops, when it leaves (to the minute) and how long it takes */
    private record Planned(Ride ride, Instant departure, int duration) {
    }

    /** The lookups started by {@link #lookUp}, per ride of the journeys */
    public static final class Lookups {

        private final Map<Planned, CompletableFuture<List<LineSummary>>> futures;

        private final Instant deadline;

        private Lookups(Map<Planned, CompletableFuture<List<LineSummary>>> futures, Instant deadline) {
            this.futures = futures;
            this.deadline = deadline;
        }
    }

    /** Starts looking for the other lines of every ride of [journeys], in parallel */
    public Lookups lookUp(List<JourneyOption> journeys) {
        Map<Planned, CompletableFuture<List<LineSummary>>> futures = new LinkedHashMap<>();
        for (JourneyOption journey : journeys) {
            for (JourneySection section : journey.sections()) {
                Planned planned = planned(section);
                if (planned != null && !futures.containsKey(planned)) {
                    futures.put(planned, CompletableFuture.supplyAsync(() -> alternatives(section.line(), planned), executor)
                        .whenComplete((lines, error) -> {
                            if (error != null) {
                                LOGGER.warn("Line alternatives lookup failed for {}: {}", planned.ride(), error.getMessage());
                            }
                        }));
                }
            }
        }
        return new Lookups(futures, Instant.now().plus(BUDGET));
    }

    /** [journeys] with the other lines of their rides found by [lookups], waiting for them until their deadline */
    public List<JourneyOption> withAlternatives(List<JourneyOption> journeys, Lookups lookups) {
        if (lookups.futures.isEmpty()) {
            return journeys;
        }
        try {
            long wait = Math.max(0, Duration.between(Instant.now(), lookups.deadline).toMillis());
            CompletableFuture.allOf(lookups.futures.values().toArray(CompletableFuture[]::new)).get(wait, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // Timeout or failure: the lookups done are used, the others are cached for the next requests
        }
        Map<Planned, List<LineSummary>> found = new HashMap<>();
        lookups.futures.forEach((planned, lookup) -> {
            if (lookup.isDone() && !lookup.isCompletedExceptionally() && !lookup.join().isEmpty()) {
                found.put(planned, lookup.join());
            }
        });
        if (found.isEmpty()) {
            return journeys;
        }
        return journeys.stream().map(journey -> journey.withSections(journey.sections().stream().map(section -> {
            List<LineSummary> lines = found.get(planned(section));
            return lines == null ? section : section.withAlternatives(lines);
        }).toList())).toList();
    }

    /** The ride of a section on a GTFS line between two stop areas, null otherwise */
    private static Planned planned(JourneySection section) {
        if (section.kind() != Kind.TRANSIT || section.line() == null || section.line().id() == null || section.departure() == null
            || section.from() == null || section.from().stopAreaId() == null
            || section.to() == null || section.to().stopAreaId() == null
            || section.from().stopAreaId().equals(section.to().stopAreaId())) {
            return null;
        }
        return new Planned(new Ride(section.line().id(), section.from().stopAreaId(), section.to().stopAreaId()),
            section.departure().truncatedTo(ChronoUnit.MINUTES), section.duration());
    }

    /** Other lines doing [planned]'s ride, in the lines' order */
    private List<LineSummary> alternatives(LineSummary line, Planned planned) {
        List<LineSummary> lines = candidates.get(planned.ride(), ride -> JourneyLookups.inTurn(() -> candidates(line, ride)));
        if (lines.isEmpty()) {
            return List.of();
        }
        // Each line's scheduled rides in parallel: a service day not read yet takes a few hundred ms
        Map<String, CompletableFuture<List<ScheduledRide>>> rides = new HashMap<>();
        Stream.concat(Stream.of(line), lines.stream()).forEach(other -> rides.put(other.id(), CompletableFuture.supplyAsync(
            () -> JourneyLookups.inTurn(() -> scheduledRides(new Ride(other.id(), planned.ride().fromId(), planned.ride().toId()), planned.departure())),
            executor)));
        Duration usual = usualRide(rides.get(line.id()).join(), planned.departure())
            .orElse(Duration.ofSeconds(planned.duration()));
        return lines.stream()
            .filter(other -> usualRide(rides.get(other.id()).join(), planned.departure())
                .filter(ride -> closeEnough(usual, ride)).isPresent())
            .toList();
    }

    /** Lines of [line]'s kind but itself serving the ride's stop areas in its order, in the lines' order */
    private List<LineSummary> candidates(LineSummary line, Ride ride) {
        List<LineSummary> atFrom = networkService.getStopAreaSummary(ride.fromId()).map(StopAreaSummary::lines).orElse(List.of());
        Set<String> atTo = networkService.getStopAreaSummary(ride.toId()).map(StopAreaSummary::lines).orElse(List.of())
            .stream().map(LineSummary::id).collect(Collectors.toSet());
        return atFrom.stream()
            .filter(other -> !other.id().equals(line.id()) && atTo.contains(other.id()) && !other.replacement()
                && sameKind(line.mode(), other.mode()))
            .filter(other -> networkService.getLineDetail(other.id())
                .map(detail -> servesInOrder(detail, ride.fromId(), ride.toId())).orElse(false))
            .sorted(NetworkService.LINE_ORDER)
            .toList();
    }

    /**
     * The scheduled rides of the GTFS days that may have some around [departure]: at night, a train leaving at 0:20 is on
     * the day before (24:20) or on its own
     */
    private List<ScheduledRide> scheduledRides(Ride ride, Instant departure) {
        List<ScheduledRide> rides = new ArrayList<>();
        Stream.of(departure.minus(AROUND), departure.plus(AROUND))
            .flatMap(time -> Stream.of(ParisTime.serviceDayAt(time), LocalDate.ofInstant(time, ParisTime.ZONE))).distinct()
            .forEach((LocalDate day) -> rides.addAll(rideService.scheduledDay(ride.lineId(), ride.fromId(), ride.toId(), day)));
        return rides;
    }

    /** Trains, metros, trams and cable cars together, buses together (a bus is no alternative to a train) */
    static boolean sameKind(TransportMode a, TransportMode b) {
        return isBus(a) == isBus(b);
    }

    private static boolean isBus(TransportMode mode) {
        return mode == TransportMode.BUS || mode == TransportMode.NOCTILIEN;
    }

    /** A branch of the line serves [fromId] then [toId] */
    static boolean servesInOrder(LineDetail detail, String fromId, String toId) {
        for (LineDirection direction : detail.directions()) {
            for (LineBranch branch : direction.branches()) {
                List<String> ids = branch.stops().stream().map(StopRef::id).toList();
                int from = ids.indexOf(fromId);
                if (from >= 0 && ids.lastIndexOf(toId) > from) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Median ride time of the [rides] leaving within {@link #AROUND} of [departure]; empty when none does (the line
     * doesn't run then)
     */
    static Optional<Duration> usualRide(List<ScheduledRide> rides, Instant departure) {
        List<Duration> durations = rides.stream()
            .filter(ride -> Duration.between(ride.departure(), departure).abs().compareTo(AROUND) <= 0)
            .map(ride -> Duration.between(ride.departure(), ride.arrival()))
            .sorted()
            .toList();
        return durations.isEmpty() ? Optional.empty() : Optional.of(durations.get(durations.size() / 2));
    }

    /** [ride] takes at most {@link #EXTRA_RIDE} or {@link #EXTRA_SHARE} more than [planned], whichever is more */
    static boolean closeEnough(Duration planned, Duration ride) {
        Duration share = Duration.ofSeconds(Math.round(planned.toSeconds() * EXTRA_SHARE));
        Duration extra = share.compareTo(EXTRA_RIDE) > 0 ? share : EXTRA_RIDE;
        return ride.compareTo(planned.plus(extra)) <= 0;
    }
}
