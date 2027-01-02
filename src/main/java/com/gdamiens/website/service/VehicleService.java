package com.gdamiens.website.service;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimAnswer;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.controller.object.v2.DepartedRide;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.PastCall;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleCall;
import com.gdamiens.website.controller.object.v2.VehicleRun;
import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.exceptions.QuotaExceededException;
import com.gdamiens.website.client.SiriValues;
import com.gdamiens.website.client.siri.ArrivalPlatformName;
import com.gdamiens.website.client.siri.TrainNumberRef;
import com.gdamiens.website.client.siri.TrainNumbers;
import com.gdamiens.website.client.siri.ArrivalStopAssignment;
import com.gdamiens.website.client.siri.DepartureStopAssignment;
import com.gdamiens.website.client.siri.ExpectedQuayRef;
import com.gdamiens.website.client.siri.DeparturePlatformName;
import com.gdamiens.website.client.siri.DatedVehicleJourneyRef;
import com.gdamiens.website.client.siri.DestinationDisplay;
import com.gdamiens.website.client.siri.DestinationName;
import com.gdamiens.website.client.siri.DestinationRef;
import com.gdamiens.website.client.siri.EstimatedCall;
import com.gdamiens.website.client.siri.EstimatedCalls;
import com.gdamiens.website.client.siri.EstimatedVehicleJourney;
import com.gdamiens.website.client.siri.JourneyNote;
import com.gdamiens.website.client.siri.JourneyPatternName;
import com.gdamiens.website.client.siri.RecordedCall;
import com.gdamiens.website.client.siri.RecordedCalls;
import com.gdamiens.website.client.siri.StopPointRef;
import com.gdamiens.website.client.siri.VehicleJourneyName;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledCallRow;
import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.utils.TtlCache;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Vehicles of a line on its map, estimated from the PRIM estimated-timetable: the line's journeys in the whole
 * network's snapshot ({@link NetworkVehicleFeed}, placed once per snapshot, while several lines are watched), else the
 * line's own estimated-timetable, cached until PRIM has a new one ({@link VehiclePacing}).
 * <p>
 * Two shapes of data come out of it:
 * <ul>
 *     <li>real vehicle journeys (SNCF, Métro 14…): each journey's next calls give its next stop; the stop it left
 *     comes from its calls already made when the feed gives them, else from its trip in the GTFS (same train number
 *     or same scheduled times: the stops it serves, so that skipped stops and the branch it comes from are known),
 *     else it is the stop before on the branch. The progress between the two comes from the time to the next
 *     stop. Real time always wins: the GTFS only tells where it comes from and how long that ride usually takes;</li>
 *     <li>next passages per stop under made-up journeys mixing several vehicles (most RATP lines, buses): vehicles
 *     are followed from stop to stop along each branch (see {@link #fromStops}).</li>
 * </ul>
 * Stops the line doesn't serve now (closed by a blocking disruption, see {@link TrafficService#getClosedStops}) are
 * never taken as the stop a vehicle left, and are skipped when following vehicles stop by stop.
 */
@Service
public class VehicleService {

    private static final Logger log = LoggerFactory.getLogger(VehicleService.class);

    /** Calls a bit in the past are kept: the vehicle may still be at the stop */
    private static final Duration PAST_MARGIN = Duration.ofSeconds(30);

    /** Default time between two stops when it can't be told from the data */
    private static final Duration DEFAULT_SEGMENT = Duration.ofMinutes(2);

    private static final Duration MIN_SEGMENT = Duration.ofSeconds(45);

    private static final Duration MAX_SEGMENT = Duration.ofMinutes(10);

    /** Two passages of a stop closer than this are the same vehicle; a stop may see a vehicle that much before the previous one */
    private static final Duration SAME_VEHICLE = Duration.ofSeconds(30);

    /** Vehicles at the first stop of their branch are shown when leaving within this time */
    private static final Duration TERMINUS_WINDOW = Duration.ofMinutes(3);

    /** Share of journeys whose calls don't follow a branch above which journeys are taken as passages per stop */
    private static final double MIXED_JOURNEYS = 0.2;

    /**
     * Producer of the RATP buses' journeys (Noctiliens included), made up from the next passages per stop: each one
     * mixes several vehicles (the N52's {@code MeC_Bus_PC:VehicleJourney::20261204.6.R.C01393:LOC} at Europe at
     * 02:23, at Place des Arts in Argenteuil at 02:25 and at Fauvettes at 02:27 on 5 December 2026), often with few
     * calls each, too few to tell out of order: 40 of the 257 lines it gave on 5 December 2026 were taken as vehicle
     * journeys, a fifth of their vehicles jumping more than 10 minutes from a stop to the next
     */
    private static final String PASSAGES_PRODUCER = "MeC_Bus_PC:";

    /** A scheduled call and a real-time one at the same stop are the same trip when their scheduled times are this close */
    private static final Duration SCHEDULE_TOLERANCE = Duration.ofSeconds(90);

    /** The same train number is the same trip within this time (one number a day, the schedule may have changed since) */
    private static final Duration NUMBER_TOLERANCE = Duration.ofMinutes(30);

    /** Longest ride between two stops served (direct trains) */
    private static final Duration MAX_RIDE = Duration.ofMinutes(30);

    /** A vehicle not gone yet from the stop it left (held there) is shown there for this long after its departure time */
    private static final Duration HELD = Duration.ofMinutes(5);

    /** From this hour, tomorrow's scheduled trips are read too */
    private static final int EVENING = 20;

    /**
     * A vehicle missing from the feed is kept for that many loads at least, and this long after the first one (a load
     * may come half a minute after the other), moved along from its last known position
     */
    private static final int MAX_MISSED = 2;

    private static final Duration MISSED_FOR = Duration.ofSeconds(75);

    /** A vehicle of the previous load is the same as one of this load when they are expected at a stop this close */
    private static final Duration SAME_CALL = Duration.ofSeconds(60);

    /**
     * Calls of a journey out of the order of its branch that are left out (passages of another train listed under
     * this one, at the same stops for every train: Créteil - Préfecture and Montgallet on the Métro 8 towards Pointe du
     * Lac in November 2026), at most this many and less than a third of its calls: more is a journey mixing vehicles
     */
    private static final int MAX_STRAY_CALLS = 2;

    /**
     * Least time to go past a stop without serving it: calls further apart on the branch and closer in time are not the
     * same vehicle's (the Métro 8's Lourmel 20 s before Richelieu - Drouot, 11 stops further)
     */
    private static final Duration PAST_A_STOP = Duration.ofSeconds(15);

    private final PrimRealtimeClient primRealtimeClient;

    private final NetworkService networkService;

    private final NetworkRepository networkRepository;

    private final TrafficService trafficService;

    /** Scheduled trips of a line over a service day, for the lines with real vehicle journeys */
    private final TtlCache<ScheduleKey, Schedule> schedules = new TtlCache<>(Duration.ofHours(6), 200);

    /**
     * Usual rides alone ({@link Schedule#rides}) of every line: all the buses need, a thousand times lighter than their
     * trips, which the map of the whole network's vehicles would have kept for hundreds of lines
     */
    private final TtlCache<ScheduleKey, Map<String, Duration>> rides = new TtlCache<>(Duration.ofHours(6), 3000);

    /** A line's load recalls the one before it up to this old: a little over the slowest pace a line is asked at */
    private static final Duration RECALLED = VehiclePacing.LONGEST.plusMinutes(1);

    /** What is kept of a line from a load to the next is forgotten this long after: with every line, it adds up */
    private static final Duration FORGOTTEN = Duration.ofMinutes(10);

    /** Vehicles of each line's last load, to keep the ones missing for a while and their ids */
    private final Map<String, Previous> previous = new ConcurrentHashMap<>();

    /**
     * Stop area of each zone ({@code zone:58566}, SIRI {@code STIF:StopArea:SP:58566:}, IDFM's "zone d'arrêts", not in
     * the GTFS but for trains' monomodal stop places), learned from the calls giving both their zone and their quay
     * (IDFM's new platform gives a call's zone as its StopPointRef, its quay in its stop assignments, and only the
     * zone for the calls already made); kept from load to load and line to line until the next GTFS import
     */
    private final Map<String, String> zoneStopAreas = new ConcurrentHashMap<>();

    /** Journeys of each line's own estimated-timetable, as last loaded for its vehicles (not the network snapshot's) */
    private final Map<String, LineAnswer> lastLineJourneys = new ConcurrentHashMap<>();

    /** @param at when it was received */
    private record LineAnswer(Instant at, PrimAnswer<List<EstimatedVehicleJourney>> answer) {
    }

    /** Journeys of each line's last load that have been seen with several calls (see {@link #withoutTerminusSlots}) */
    private final Map<String, Seen> withCalls = new ConcurrentHashMap<>();

    private record Seen(Instant at, Set<String> ids) {
    }

    /**
     * As long as {@link VehiclePacing} says at each call: until PRIM has a new answer for the line (31 s), longer as the
     * day's estimated-timetable quota goes
     */
    private final TtlCache<String, List<Vehicle>> cache;

    /** Vehicles placed from a network snapshot: once per line and snapshot */
    private final TtlCache<NetworkKey, List<Vehicle>> networkCache = new TtlCache<>(Duration.ofMinutes(3), 1000);

    /** Departures measured at a stop area, once per snapshot */
    private final TtlCache<DepartedKey, List<DepartedRide>> departedCache = new TtlCache<>(Duration.ofMinutes(3), 2000);

    private record DepartedKey(String lineId, String stopAreaId, Instant at) {
    }

    /** How long a measured departure is given back */
    private static final Duration DEPARTED_FOR = Duration.ofMinutes(30);

    private record NetworkKey(String lineId, Instant at) {
    }

    private final VehiclePacing pacing;

    private final NetworkVehicleFeed networkFeed;

    private final Clock clock;

    public VehicleService(PrimRealtimeClient primRealtimeClient, NetworkService networkService, NetworkRepository networkRepository,
                          TrafficService trafficService, VehiclePacing pacing, NetworkVehicleFeed networkFeed, Clock clock) {
        this.clock = clock;
        this.cache = new TtlCache<>(VehiclePacing.LONGEST, 500, clock);
        this.pacing = pacing;
        this.networkFeed = networkFeed;
        this.primRealtimeClient = primRealtimeClient;
        this.networkService = networkService;
        this.networkRepository = networkRepository;
        this.trafficService = trafficService;
    }

    /** Vehicles are placed on the line's branches and scheduled trips: both may have changed */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        schedules.invalidateAll();
        rides.invalidateAll();
        zoneStopAreas.clear();
        cache.invalidateAll();
        networkCache.invalidateAll();
    }

    /**
     * @return vehicles of the line, empty when it is unknown or has no real time
     */
    public List<Vehicle> getVehicles(String lineId) {
        try {
            return vehicles(lineId);
        } catch (QuotaExceededException e) {
            // The guests' share is used up: no vehicles for this caller, not cached so that accounts keep them
            return List.of();
        }
    }

    /** @throws QuotaExceededException when the guests' share is used up */
    private List<Vehicle> vehicles(String lineId) {
        Optional<NetworkVehicleFeed.Line> network = networkFeed.line(lineId);
        if (network.isPresent()) {
            pacing.watch(lineId);
            NetworkVehicleFeed.Line line = network.get();
            return networkCache.get(new NetworkKey(lineId, line.at()), key -> load(lineId, line::journeys, "network"));
        }
        return cache.get(lineId, id -> load(id, () -> lineJourneys(id), "line"), pacing.interval(lineId));
    }

    /**
     * @param snapshot when the network was read
     * @param placedAt when the vehicles were placed: their progress is of then
     */
    record NetworkVehicles(Instant snapshot, Instant placedAt, List<Vehicle> vehicles) {
    }

    /**
     * The line's vehicles in the whole network's snapshot, the same as {@link #getVehicles} gives for its page; empty when
     * the snapshot lacks the line: never a request for the line alone, nor the line counted as watched
     */
    Optional<NetworkVehicles> getNetworkVehicles(String lineId) {
        return networkFeed.line(lineId).map(line -> {
            List<Vehicle> vehicles = networkCache.get(new NetworkKey(lineId, line.at()), key -> load(lineId, line::journeys, "network"));
            Previous last = previous.get(lineId);
            return new NetworkVehicles(line.at(), last == null ? clock.instant() : last.at(), vehicles);
        });
    }

    /** The lines something is kept of from a load to the next */
    Set<String> linesKept() {
        return Stream.of(previous, withCalls, lastLineJourneys).flatMap(kept -> kept.keySet().stream()).collect(Collectors.toSet());
    }

    /**
     * How long the vehicles {@link #getVehicles} just gave for a line are the latest, for the apps to ask again then;
     * empty when none were loaded
     */
    public Optional<Duration> freshFor(String lineId) {
        if (networkFeed.line(lineId).isPresent()) {
            return networkFeed.freshFor();
        }
        Duration interval = pacing.interval(lineId);
        // Entries last the pacing's longest: what is left of its interval of now
        return cache.goodFor(lineId).map(left -> left.minus(VehiclePacing.LONGEST).plus(interval)).filter(Duration::isPositive);
    }

    /**
     * The line's own estimated-timetable, kept as it came for {@link #getRun} and {@link #getDeparted}. Where the network
     * feed takes over from the second line on, and while the day is not ahead, its pace is the server's, not the caller's: it
     * isn't counted in the guests' share, a few requests an hour for this quota.
     */
    private List<EstimatedVehicleJourney> lineJourneys(String lineId) {
        boolean server = networkFeed.enabled() && !pacing.networkAsked() && !pacing.aheadOfTheDay();
        PrimAnswer<List<EstimatedVehicleJourney>> answer = server
            ? ApiQuota.asServer(() -> primRealtimeClient.getEstimatedVehicleJourneys(lineId))
            : primRealtimeClient.getEstimatedVehicleJourneys(lineId);
        // PRIM's servers don't all have the same answer: an older one would take the vehicles back where they were
        return lastLineJourneys.merge(lineId, new LineAnswer(clock.instant(), answer),
            (before, next) -> next.answer().olderThan(before.answer()) ? before : next).answer().value();
    }

    /** The line's last answer, unless PRIM has given none for longer than its vehicles are ever kept */
    private Optional<PrimAnswer<List<EstimatedVehicleJourney>>> lastAnswer(String lineId) {
        return Optional.ofNullable(lastLineJourneys.get(lineId))
            .filter(last -> !last.at().isBefore(clock.instant().minus(VehiclePacing.LONGEST)))
            .map(LineAnswer::answer);
    }

    /** Frees what is kept of the lines nobody has asked for a while */
    private void forget(Instant now) {
        Instant since = now.minus(FORGOTTEN);
        previous.values().removeIf(last -> last.at().isBefore(since));
        withCalls.values().removeIf(last -> last.at().isBefore(since));
        lastLineJourneys.values().removeIf(last -> last.at().isBefore(since));
    }

    /**
     * A journey of the line, whole: the stops it served with their measured times (its calls already made, {@code
     * RecordedCalls}), then its next ones, and where it is. Found by its ref ([vehicleId], the id of a vehicle of
     * {@link #getVehicles}), else by its train number, else (no number) by its scheduled time at [stopAreaId] ([aimed],
     * within {@link #SAME_RUN}): a departure of a stop's board. Read from what the line's vehicles are placed from (network
     * snapshot, else the line's own estimated-timetable as paced and cached for its vehicles): never a request of its
     * own.
     *
     * @throws QuotaExceededException when it isn't found because the guests' share is used up: the apps say so, not that
     *                                the train isn't followed
     */
    public Optional<VehicleRun> getRun(String lineId, String vehicleId, String stopAreaId, String trainNumber, Instant aimed) {
        try {
            return findRun(lineId, vehicleId, stopAreaId, trainNumber, aimed, vehicles(lineId));
        } catch (QuotaExceededException refused) {
            // What was last loaded for the accounts may still have it
            Optional<VehicleRun> run = findRun(lineId, vehicleId, stopAreaId, trainNumber, aimed, List.of());
            if (run.isEmpty()) {
                throw refused;
            }
            return run;
        }
    }

    private Optional<VehicleRun> findRun(String lineId, String vehicleId, String stopAreaId, String trainNumber, Instant aimed,
                                         List<Vehicle> vehicles) {
        Optional<LineDetail> detail = networkService.getLineDetail(lineId);
        if (detail.isEmpty()) {
            return Optional.empty();
        }
        List<EstimatedVehicleJourney> journeys = withoutCopies(networkFeed.line(lineId).map(NetworkVehicleFeed.Line::journeys)
            .orElseGet(() -> lastAnswer(lineId).map(PrimAnswer::value).orElse(List.of())));
        if (journeys.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> stopAreas = stopAreas(journeys);
        Instant now = clock.instant();
        Vehicle asked = vehicleId == null ? null : vehicles.stream().filter(v -> v.id().equals(vehicleId)).findFirst().orElse(null);
        EstimatedVehicleJourney journey = null;
        if (vehicleId != null) {
            // Its ref, else the same scheduled start and destination (a vehicle keeps its id when its journey's ref changes)
            journey = journeys.stream().filter(j -> vehicleId.equals(ref(j))).findFirst()
                .or(() -> asked == null || asked.journeyKey() == null ? Optional.empty() : journeys.stream()
                    .filter(j -> asked.journeyKey().equals(toRun(j, stopAreas, now).journeyKey())).findFirst())
                .orElse(null);
        } else if (StringUtils.isNotBlank(trainNumber)) {
            // The same number may come back on another day's journey: the one at the stop about when asked
            journey = journeys.stream().filter(j -> names(j).contains(trainNumber))
                .min(Comparator.comparing(j -> aimedGap(j, stopAreaId, aimed, stopAreas))).orElse(null);
        } else if (stopAreaId != null && aimed != null) {
            // Without number (RATP): scheduled at the stop then, the closest; a number not found is no other journey
            journey = journeys.stream().filter(j -> aimedGap(j, stopAreaId, aimed, stopAreas).compareTo(SAME_RUN) <= 0)
                .min(Comparator.comparing(j -> aimedGap(j, stopAreaId, aimed, stopAreas))).orElse(null);
        }
        if (journey == null) {
            return Optional.empty();
        }
        return Optional.of(run(journey, detail.get(), vehicles, stopAreas, rides(lineId, now), trafficService.getClosedStops(lineId), now));
    }

    /** Off the scheduled time asked for a departure, at most this to be the same journey (without a train number) */
    private static final Duration SAME_RUN = Duration.ofSeconds(90);

    private VehicleRun run(EstimatedVehicleJourney journey, LineDetail detail, List<Vehicle> vehicles, Map<String, String> stopAreas,
                           Map<String, Duration> rides, Set<String> closed, Instant now) {
        Map<String, String> names = new HashMap<>();
        detail.directions().forEach(direction -> direction.branches()
            .forEach(branch -> branch.stops().forEach(stop -> names.putIfAbsent(stop.id(), stop.name()))));
        Run run = toRun(journey, stopAreas, now);
        List<PastCall> past = new ArrayList<>();
        for (RecordedCall call : recordedCalls(journey)) {
            String stopAreaId = stopArea(quayId(call), stopAreas);
            if (stopAreaId == null || !names.containsKey(stopAreaId) || gone(call.getArrivalStatus(), call.getDepartureStatus())) {
                continue;
            }
            Instant actualArrival = parse(call.getActualArrivalTime());
            Instant actualDeparture = parse(call.getActualDepartureTime());
            boolean measured = actualArrival != null || actualDeparture != null;
            past.add(pastCall(stopAreaId, names.get(stopAreaId),
                measured ? actualArrival : parse(call.getExpectedArrivalTime()),
                measured ? actualDeparture : parse(call.getExpectedDepartureTime()),
                parse(call.getAimedArrivalTime()), parse(call.getAimedDepartureTime()), measured,
                SiriValues.platform(Optional.ofNullable(call.getArrivalPlatformName()).map(ArrivalPlatformName::getValue).orElse(null),
                    Optional.ofNullable(call.getDeparturePlatformName()).map(DeparturePlatformName::getValue).orElse(null))));
        }
        // The calls still to make whose times are gone without being recorded yet: passed as far as they say
        Set<String> recorded = past.stream().map(PastCall::stopId).collect(Collectors.toSet());
        Duration delay = unannouncedDelay(journey, stopAreas, now);
        for (EstimatedCall call : calls(journey)) {
            String stopAreaId = stopArea(quayId(call), stopAreas);
            Instant arrival = expectedArrival(call, delay);
            Instant departure = expectedDeparture(call, delay);
            Instant leaves = departure != null ? departure : arrival;
            if (stopAreaId == null || !names.containsKey(stopAreaId) || recorded.contains(stopAreaId) || cancelled(call)
                || leaves == null || !leaves.isBefore(now.minus(PAST_MARGIN))) {
                continue;
            }
            past.add(pastCall(stopAreaId, names.get(stopAreaId), arrival, departure, parse(call.getAimedArrivalTime()),
                parse(call.getAimedDepartureTime()), false,
                SiriValues.platform(Optional.ofNullable(call.getArrivalPlatformName()).map(ArrivalPlatformName::getValue).orElse(null),
                    Optional.ofNullable(call.getDeparturePlatformName()).map(DeparturePlatformName::getValue).orElse(null))));
        }
        // In time order (the feed's Order is not reliable: it jumps between the calls made and the next ones)
        past.sort(Comparator.comparing(call -> Stream.of(call.departure(), call.arrival(), call.aimedDeparture(), call.aimedArrival())
            .filter(Objects::nonNull).findFirst().orElse(Instant.MAX)));
        Vehicle vehicle = vehicles.stream()
            .filter(v -> v.id().equals(run.id()) || (run.journeyKey() != null && run.journeyKey().equals(v.journeyKey())))
            .findFirst().orElse(null);
        Map<String, String> destinations = DestinationNames.of(detail);
        if (vehicle != null) {
            vehicle = vehicle.withDestination(DestinationNames.named(vehicle.destination(), destinations));
        }
        return new VehicleRun(run.id(), run.name(), run.number(),
            names.getOrDefault(run.destinationId(), DestinationNames.named(run.destination(), destinations)), run.trainLength(), vehicle, past,
            completed(calls(run, names), detail, vehicle, run.destinationId(), run.destination(), rides, closed, names));
    }

    /** Index of the first stop of the branch from [from] on named [name], -1 without */
    private static int destinationByName(LineBranch branch, String name, int from) {
        for (int k = from; k < branch.stops().size(); k++) {
            if (name.equalsIgnoreCase(branch.stops().get(k).name())) {
                return k;
            }
        }
        return -1;
    }

    /**
     * {@link #getVehicles} as the apps get them: each one's destination named as the line's stop area
     * ({@link DestinationNames}) and its next calls completed up to it with the stops the real time doesn't give yet
     * ({@link #completed}), never kept from a load to the next
     */
    public List<Vehicle> getVehiclesWithStops(String lineId) {
        List<Vehicle> vehicles = getVehicles(lineId);
        Optional<LineDetail> detail = vehicles.isEmpty() ? Optional.empty() : networkService.getLineDetail(lineId);
        if (detail.isEmpty()) {
            return vehicles;
        }
        Map<String, String> names = new HashMap<>();
        detail.get().directions().forEach(direction -> direction.branches()
            .forEach(branch -> branch.stops().forEach(stop -> names.putIfAbsent(stop.id(), stop.name()))));
        Map<String, Duration> rides = rides(lineId, clock.instant());
        Set<String> closed = trafficService.getClosedStops(lineId);
        Map<String, String> destinations = DestinationNames.of(detail.get());
        Previous last = previous.get(lineId);
        Instant now = clock.instant();
        return vehicles.stream()
            // Where they are now, not when the line was last loaded: the apps move them along from there
            .map(vehicle -> last == null ? vehicle : vehicle.withProgress(progressAt(vehicle, last.at(), now)))
            .map(vehicle -> vehicle.withDestination(DestinationNames.named(vehicle.destination(), destinations)))
            .map(vehicle -> vehicle.withCalls(completed(vehicle.calls(), detail.get(), vehicle, null, vehicle.destination(), rides, closed, names)))
            .toList();
    }

    /**
     * [next] completed with the stops of its branch the real time doesn't give yet, up to its destination (the branch's
     * end when neither its id nor its name is known), estimated from the line's usual rides after its last call: the
     * RATP gives a metro 1 at its La Défense terminus with that stop alone. Stops [closed] are skipped; none past a ride
     * the schedule doesn't know.
     *
     * @param vehicle         where it is, when placed: its branch first
     * @param destinationName its destination's name, when its id is unknown (a vehicle followed stop by stop)
     */
    static List<VehicleCall> completed(List<VehicleCall> next, LineDetail detail, Vehicle vehicle, String destinationId,
                                       String destinationName, Map<String, Duration> rides, Set<String> closed, Map<String, String> names) {
        if (next.isEmpty() || next.getLast().stopId().equals(destinationId)) {
            return next;
        }
        List<String> given = next.stream().map(VehicleCall::stopId).toList();
        // Its branch: the vehicle's, else the first one serving its calls in their order, then its destination
        List<LineBranch> branches = new ArrayList<>();
        if (vehicle != null && vehicle.direction() < detail.directions().size()
            && vehicle.branch() < detail.directions().get(vehicle.direction()).branches().size()) {
            branches.add(detail.directions().get(vehicle.direction()).branches().get(vehicle.branch()));
        }
        detail.directions().forEach(direction -> branches.addAll(direction.branches()));
        for (LineBranch branch : branches) {
            List<String> ids = branch.stops().stream().map(StopRef::id).toList();
            int at = -1;
            boolean inOrder = true;
            for (String stopId : given) {
                int found = ids.subList(at + 1, ids.size()).indexOf(stopId);
                if (found < 0) {
                    inOrder = false;
                    break;
                }
                at += found + 1;
            }
            int end = destinationId != null ? ids.subList(at + 1, ids.size()).indexOf(destinationId) + at + 1
                : destinationName != null ? destinationByName(branch, destinationName, at + 1)
                : ids.size() - 1;
            if (!inOrder || end <= at) {
                continue;
            }
            List<VehicleCall> completed = new ArrayList<>(next);
            VehicleCall last = next.getLast();
            Instant time = last.departureAt() != null ? last.departureAt() : last.expectedAt();
            for (int k = at + 1; k <= end; k++) {
                Duration ride = rides.get(rideKey(ids.get(k - 1), ids.get(k)));
                if (ride == null) {
                    break;
                }
                time = time.plus(ride);
                if (!closed.contains(ids.get(k))) {
                    completed.add(new VehicleCall(ids.get(k), names.getOrDefault(ids.get(k), branch.stops().get(k).name()), time, null, null,
                        null, true));
                }
            }
            return completed;
        }
        return next;
    }

    private static PastCall pastCall(String stopAreaId, String name, Instant arrival, Instant departure, Instant aimedArrival,
                                     Instant aimedDeparture, boolean measured, String platform) {
        Integer delay = departure != null && aimedDeparture != null ? Integer.valueOf((int) Duration.between(aimedDeparture, departure).toSeconds())
            : arrival != null && aimedArrival != null ? Integer.valueOf((int) Duration.between(aimedArrival, arrival).toSeconds())
            : null;
        return new PastCall(stopAreaId, name, arrival, departure, aimedArrival, aimedDeparture, measured, delay, platform);
    }

    /** Every status given says the stop was not served ({@code cancelled}, {@code missed}) */
    private static boolean gone(String... statuses) {
        List<String> given = Stream.of(statuses).filter(StringUtils::isNotBlank).toList();
        return !given.isEmpty() && given.stream().map(SiriValues::status).allMatch(SiriValues::gone);
    }

    private static String ref(EstimatedVehicleJourney journey) {
        return Optional.ofNullable(journey.getDatedVehicleJourneyRef()).map(DatedVehicleJourneyRef::getValue).orElse(null);
    }

    /** Every number and name the journey is given */
    private static Set<String> names(EstimatedVehicleJourney journey) {
        return Stream.of(
                Optional.ofNullable(journey.getVehicleJourneyName()).orElse(List.of()).stream().map(VehicleJourneyName::getValue),
                Optional.ofNullable(journey.getJourneyNote()).orElse(List.of()).stream().map(JourneyNote::getValue),
                Optional.ofNullable(journey.getJourneyPatternName()).orElse(List.of()).stream().map(JourneyPatternName::getValue),
                Optional.ofNullable(journey.getTrainNumbers()).map(TrainNumbers::getTrainNumberRef).orElse(List.of()).stream()
                    .map(TrainNumberRef::getValue))
            .flatMap(Function.identity())
            .filter(StringUtils::isNotBlank)
            .collect(Collectors.toSet());
    }

    /**
     * How far the journey's scheduled time at the stop area (departure, else arrival; a call made or to make) is from
     * [aimed]; the longest when it doesn't stop there or either is unknown
     */
    private static Duration aimedGap(EstimatedVehicleJourney journey, String stopAreaId, Instant aimed, Map<String, String> stopAreas) {
        if (stopAreaId == null || aimed == null) {
            return ChronoUnit.FOREVER.getDuration();
        }
        Stream<Instant> recorded = recordedCalls(journey).stream()
            .filter(call -> stopAreaId.equals(stopArea(quayId(call), stopAreas)))
            .map(call -> Optional.ofNullable(parse(call.getAimedDepartureTime())).orElse(parse(call.getAimedArrivalTime())));
        Stream<Instant> next = calls(journey).stream()
            .filter(call -> stopAreaId.equals(stopArea(quayId(call), stopAreas)))
            .map(call -> Optional.ofNullable(parse(call.getAimedDepartureTime())).orElse(parse(call.getAimedArrivalTime())));
        return Stream.concat(recorded, next).filter(Objects::nonNull)
            .map(time -> Duration.between(time, aimed).abs())
            .min(Comparator.naturalOrder())
            .orElse(ChronoUnit.FOREVER.getDuration());
    }

    /**
     * Each journey once: IDFM's new platform gives every SNCF journey under two producers, the same id after
     * {@code VehicleJourney::} ({@code SNCF:VehicleJourney::5b9bc12f-…:LOC} and {@code SNCF_MAGENTA_PRD:VehicleJourney::
     * 5b9bc12f-…:LOC}), one following the train, the other its schedule loaded in the night and never updated (line L
     * on 2 December 2026: 54 of its 82 trains twice, shown as two vehicles). The one recorded last is kept, in the
     * place of the first one.
     */
    static List<EstimatedVehicleJourney> withoutCopies(List<EstimatedVehicleJourney> journeys) {
        Map<String, EstimatedVehicleJourney> kept = new LinkedHashMap<>();
        for (EstimatedVehicleJourney journey : journeys) {
            String ref = Optional.ofNullable(journey.getDatedVehicleJourneyRef()).map(DatedVehicleJourneyRef::getValue).orElse(null);
            int at = ref == null ? -1 : ref.indexOf("::");
            if (at < 0) {
                kept.put("journey:" + kept.size(), journey);
                continue;
            }
            kept.merge(ref.substring(at + 2), journey, (first, second) -> recordedAt(second).isAfter(recordedAt(first)) ? second : first);
        }
        return kept.size() == journeys.size() ? journeys : List.copyOf(kept.values());
    }

    private static Instant recordedAt(EstimatedVehicleJourney journey) {
        return Optional.ofNullable(parse(journey.getRecordedAtTime())).orElse(Instant.MIN);
    }

    /**
     * The line's vehicles the real time measured leaving a stop area in the last half hour, the last one first, from the
     * calls already made ({@code ActualDepartureTime}) of what its vehicles are placed from: the network snapshot, else
     * the line's own journeys, as paced and cached for its vehicles. Being asked keeps them coming like watching the
     * line's vehicles does.
     */
    public List<DepartedRide> getDeparted(String lineId, String stopAreaId) {
        Optional<NetworkVehicleFeed.Line> network = networkFeed.line(lineId);
        if (network.isPresent()) {
            pacing.watch(lineId);
            NetworkVehicleFeed.Line line = network.get();
            return departedCache.get(new DepartedKey(lineId, stopAreaId, line.at()), key -> departed(line.journeys(), stopAreaId));
        }
        getVehicles(lineId);
        PrimAnswer<List<EstimatedVehicleJourney>> last = lastAnswer(lineId).orElse(null);
        if (last == null) {
            return List.of();
        }
        return last.madeAt() == null ? departed(last.value(), stopAreaId)
            : departedCache.get(new DepartedKey(lineId, stopAreaId, last.madeAt()), key -> departed(last.value(), stopAreaId));
    }

    private List<DepartedRide> departed(List<EstimatedVehicleJourney> raw, String stopAreaId) {
        List<EstimatedVehicleJourney> journeys = withoutCopies(raw);
        Map<String, String> stopAreas = stopAreas(journeys);
        Instant since = clock.instant().minus(DEPARTED_FOR);
        List<DepartedRide> departed = new ArrayList<>();
        for (EstimatedVehicleJourney journey : journeys) {
            String number = Stream.concat(
                    Optional.ofNullable(journey.getVehicleJourneyName()).orElse(List.of()).stream().map(VehicleJourneyName::getValue),
                    Optional.ofNullable(journey.getTrainNumbers()).map(TrainNumbers::getTrainNumberRef).orElse(List.of()).stream()
                        .map(TrainNumberRef::getValue))
                .filter(DepartureService::isTrainNumber)
                .findFirst().orElse(null);
            for (RecordedCall call : recordedCalls(journey)) {
                Instant left = parse(call.getActualDepartureTime());
                if (left != null && left.isAfter(since) && stopAreaId.equals(stopArea(quayId(call), stopAreas))) {
                    departed.add(new DepartedRide(number, parse(call.getAimedDepartureTime()), left, destination(journey)));
                }
            }
        }
        departed.sort(Comparator.comparing(DepartedRide::leftAt).reversed());
        return departed;
    }

    /**
     * A call of a journey at a stop area
     *
     * @param expected  expected arrival, else departure
     * @param departure expected departure when later than [expected], else null
     */
    private record TimedCall(String stopAreaId, Instant expected, Instant departure, Instant aimed, String platform) {

        /** When the vehicle leaves the stop, as far as the feed says */
        Instant leaves() {
            return departure != null ? departure : expected;
        }
    }

    /**
     * The stop a vehicle left, and when; a null stop for a vehicle whose trip starts at its next stop
     *
     * @param measured its departure as measured by the feed ({@code ActualDepartureTime}), else null
     */
    private record Left(String stopAreaId, Instant at, Instant measured) {

        Left(String stopAreaId, Instant at) {
            this(stopAreaId, at, null);
        }
    }

    /**
     * A journey of the feed with its future calls in time order
     *
     * @param name          mission code or train number, when given
     * @param number        SNCF train number, when given
     * @param destinationId stop area of its destination, when known
     * @param recorded      its last call already made, when the feed gives them
     * @param originAimed   scheduled departure from its first stop ({@code OriginAimedDepartureTime}), when given
     * @param trainLength   {@code short} or {@code long}, when given
     */
    private record Run(String id, String name, String number, String destination, String destinationId, List<TimedCall> calls,
                       Left recorded, Instant originAimed, String trainLength) {

        Run withCalls(List<TimedCall> calls) {
            return new Run(id, name, number, destination, destinationId, calls, recorded, originAimed, trainLength);
        }

        /** Its scheduled start and destination: the same journey whatever its ref; null when either is unknown */
        String journeyKey() {
            return originAimed == null || destinationId == null ? null : originAimed + ">" + destinationId;
        }
    }

    private record ScheduleKey(String lineId, LocalDate date) {
    }

    private record ScheduledStop(String stopAreaId, Instant arrival, Instant departure) {
    }

    /** A trip of the GTFS and the stops it serves, in order */
    private record ScheduledTrip(String number, List<ScheduledStop> stops) {
    }

    /** The stop at [index] of a trip */
    private record TripStop(ScheduledTrip trip, int index) {

        ScheduledStop stop() {
            return trip.stops().get(index);
        }
    }

    /**
     * Trips of a line over a service day, by the stop areas they serve
     *
     * @param rides usual ride from a stop area to the next one a trip serves (median over the day's trips), by
     *              {@link #rideKey}
     */
    private record Schedule(Map<String, List<TripStop>> byStop, Map<String, Duration> rides) {
    }

    private static String rideKey(String fromStopAreaId, String toStopAreaId) {
        return fromStopAreaId + ">" + toStopAreaId;
    }

    /**
     * @param journeys the line's journeys, from the network snapshot or asked for the line alone
     * @param source   where they come from, for the logs
     */
    private List<Vehicle> load(String lineId, Supplier<List<EstimatedVehicleJourney>> journeysSource, String source) {
        Optional<LineDetail> detail = networkService.getLineDetail(lineId);
        if (detail.isEmpty()) {
            return List.of();
        }
        forget(clock.instant());
        // Until PRIM has answered: a failure is tried again as soon as usual
        pacing.silent(lineId, false);
        List<EstimatedVehicleJourney> journeys;
        try {
            journeys = withoutCopies(journeysSource.get());
        } catch (QuotaExceededException e) {
            if (e.isGuestShare()) {
                throw e;
            }
            log.info("No vehicles for line {}: {}", lineId, e.getMessage());
            return List.of();
        } catch (CustomException e) {
            // No real time for this line
            log.info("No vehicles for line {}: {}", lineId, e.getMessage());
            return List.of();
        } catch (RuntimeException e) {
            // Refused (4xx) or unreadable
            log.warn("No vehicles for line {}: {}", lineId, e.getMessage());
            return List.of();
        }

        Map<String, String> quayStopAreas = stopAreas(journeys);

        Instant now = clock.instant();
        List<Run> runs = journeys.stream().map(journey -> toRun(journey, quayStopAreas, now)).filter(run -> !run.calls().isEmpty()).toList();

        // Without the odd call of another train, to tell vehicle journeys from journeys mixing vehicles
        List<Run> inOrder = runs.stream().map(run -> withoutStrayCalls(run, detail.get(), true)).toList();
        // Vehicle journeys, followed by their ref: on a line whose journeys are, every call out of order is another train's
        List<Run> straight = runs.stream().map(run -> withoutStrayCalls(run, detail.get(), false)).toList();
        List<Run> journeysOnly = withoutTerminusSlots(lineId, straight, detail.get(), now);

        // Made-up journeys mixing vehicles: their calls don't follow a branch in time order
        List<Run> multiCall = inOrder.stream().filter(run -> run.calls().size() > 1).toList();
        long mixed = multiCall.stream().filter(run -> {
            Position position = locate(detail.get(), stopIds(run), run);
            return position == null || position.matched() < run.calls().size() - 1;
        }).count();
        boolean perStop = (!multiCall.isEmpty() && mixed > multiCall.size() * MIXED_JOURNEYS)
            || runs.stream().anyMatch(run -> run.id() != null && run.id().startsWith(PASSAGES_PRODUCER));

        Set<String> closed = trafficService.getClosedStops(lineId);
        List<Vehicle> vehicles = perStop
            // Every passage, those of the stray calls too
            ? fromStops(detail.get(), runs, rides(lineId, now), closed, now)
            : fromJourneys(detail.get(), journeysOnly, schedules(lineId, now), closed, now);
        vehicles = withPrevious(lineId, vehicles, perStop, now);
        // Not at the first answer missing the vehicles there were
        pacing.silent(lineId, journeys.isEmpty() && vehicles.isEmpty());
        // Hundreds of lines a minute from the network's
        log.atLevel("network".equals(source) ? Level.DEBUG : Level.INFO).log("{} vehicles on line {} ({} journeys from the {} feed, {})", vehicles.size(), lineId, journeys.size(), source,
            perStop ? "passages per stop" : "vehicle journeys, %d stray calls and %d terminus slots left out".formatted(
                callCount(runs) - callCount(straight), straight.size() - journeysOnly.size()));
        return vehicles;
    }

    /** A vehicle of a load, how many loads in a row it has been missing from the feed since, and since when */
    private record Kept(Vehicle vehicle, int missed, Instant missedSince) {

    }

    /** Whether a vehicle missing from [missed] loads in a row, since [since] (null before the first one), is still kept */
    static boolean keepsMissing(int missed, Instant since, Instant now) {
        return missed < MAX_MISSED || since != null && since.isAfter(now.minus(MISSED_FOR));
    }

    private record Previous(Instant at, List<Kept> vehicles) {
    }

    /**
     * The vehicles of this load, with the ids they had in the previous one (vehicles followed stop by stop get a new
     * one at each stop: [perStop], they are recognised by their calls), and those of the previous load missing from
     * this one (the feed sometimes misses a vehicle for a minute or two), moved along, for {@link #MAX_MISSED} loads or
     * {@link #MISSED_FOR}, and until their next stop
     */
    private List<Vehicle> withPrevious(String lineId, List<Vehicle> loaded, boolean perStop, Instant now) {
        Previous before = previous.get(lineId);
        List<Kept> candidates = before == null || before.at().isBefore(now.minus(RECALLED)) ? List.of() : before.vehicles();
        Set<Kept> found = new HashSet<>();
        Map<Integer, Kept> same = new HashMap<>();
        for (int v = 0; v < loaded.size(); v++) {
            for (Kept candidate : candidates) {
                if (!found.contains(candidate) && candidate.vehicle().id().equals(loaded.get(v).id())) {
                    found.add(candidate);
                    same.put(v, candidate);
                    break;
                }
            }
        }
        // A journey whose ref changed (T3a): the same scheduled start and destination, when only one vehicle has them
        Map<String, Long> loadedKeys = loaded.stream().map(Vehicle::journeyKey).filter(Objects::nonNull)
            .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        Map<String, Long> candidateKeys = candidates.stream().map(candidate -> candidate.vehicle().journeyKey()).filter(Objects::nonNull)
            .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        for (int v = 0; v < loaded.size(); v++) {
            String key = loaded.get(v).journeyKey();
            if (same.containsKey(v) || key == null || loadedKeys.get(key) != 1 || candidateKeys.getOrDefault(key, 0L) != 1) {
                continue;
            }
            for (Kept candidate : candidates) {
                if (!found.contains(candidate) && key.equals(candidate.vehicle().journeyKey())) {
                    found.add(candidate);
                    same.put(v, candidate);
                    break;
                }
            }
        }
        if (perStop) {
            // The closest pairs first: the vehicle behind, expected a headway later, is never taken for this one
            record Match(int vehicle, Kept candidate, Duration gap) {
            }
            List<Match> matches = new ArrayList<>();
            for (int v = 0; v < loaded.size(); v++) {
                if (same.containsKey(v)) {
                    continue;
                }
                for (Kept candidate : candidates) {
                    if (!found.contains(candidate)) {
                        Duration gap = gapAtNextStop(candidate.vehicle(), loaded.get(v));
                        if (gap != null) {
                            matches.add(new Match(v, candidate, gap));
                        }
                    }
                }
            }
            matches.sort(Comparator.comparing(Match::gap));
            for (Match match : matches) {
                if (!same.containsKey(match.vehicle()) && !found.contains(match.candidate())) {
                    found.add(match.candidate());
                    same.put(match.vehicle(), match.candidate());
                }
            }
        }
        List<Kept> kept = new ArrayList<>();
        for (int v = 0; v < loaded.size(); v++) {
            Kept match = same.get(v);
            kept.add(new Kept(match == null ? loaded.get(v) : loaded.get(v).withId(match.vehicle().id()), 0, null));
        }
        for (Kept candidate : candidates) {
            Vehicle vehicle = candidate.vehicle();
            if (!found.contains(candidate) && keepsMissing(candidate.missed(), candidate.missedSince(), now) && vehicle.expectedAt().isAfter(now.minus(PAST_MARGIN))) {
                kept.add(new Kept(moved(vehicle, before.at(), now), candidate.missed() + 1,
                    candidate.missedSince() == null ? now : candidate.missedSince()));
            }
        }
        previous.put(lineId, new Previous(now, kept));
        return kept.stream().map(Kept::vehicle).toList();
    }

    /**
     * How far apart the two loads expect the vehicle at its next stop now: null when they can't be the same (other
     * direction, [before] not going there, or over {@link #SAME_CALL} apart)
     */
    private static Duration gapAtNextStop(Vehicle before, Vehicle now) {
        if (before.direction() != now.direction()) {
            return null;
        }
        return before.calls().stream()
            .filter(call -> call.stopId().equals(now.toStopId()))
            .map(call -> Duration.between(call.expectedAt(), now.expectedAt()).abs())
            .filter(gap -> gap.compareTo(SAME_CALL) <= 0)
            .findFirst()
            .orElse(null);
    }

    /** How far along its segment [vehicle], placed at [at], is at [now], at the same pace */
    static double progressAt(Vehicle vehicle, Instant at, Instant now) {
        double progress = vehicle.progress();
        long remainingThen = Duration.between(at, vehicle.expectedAt()).toMillis();
        if (vehicle.fromStopId() == null || progress >= 1 || remainingThen <= 0) {
            return progress;
        }
        double segment = remainingThen / (1 - progress);
        return Math.clamp(1 - Duration.between(now, vehicle.expectedAt()).toMillis() / segment, progress, 1);
    }

    /** [vehicle] as loaded at [at], moved along its segment at the same pace until [now], marked stale */
    private static Vehicle moved(Vehicle vehicle, Instant at, Instant now) {
        double progress = progressAt(vehicle, at, now);
        List<VehicleCall> calls = vehicle.calls().stream()
            .filter(call -> Optional.ofNullable(call.departureAt()).orElse(call.expectedAt()).isAfter(now.minus(PAST_MARGIN)))
            .toList();
        return new Vehicle(vehicle.id(), vehicle.name(), vehicle.destination(), vehicle.direction(), vehicle.branch(), vehicle.fromStopId(),
            vehicle.toStopId(), vehicle.toStopName(), progress, vehicle.expectedAt(), vehicle.delaySeconds(), calls, true, vehicle.leftAt(),
            vehicle.trainLength(), vehicle.journeyKey());
    }

    /**
     * How late the vehicle left the last stop it was measured leaving, when the times the feed expects it at next can't
     * be right: one is over by {@link #PAST_MARGIN} without the vehicle recorded there. Null otherwise: they are the
     * best there is. The feed says some trains on time, or less late than they are, until long after: a RER B of 31
     * December 2026 expected at Arcueil - Cachan at 17:13:55 left Gentilly, two stops before, at 17:13:39. On 2 January
     * 2027 (RER B, 40 min, a train measured leaving is recorded about a minute after it did), 11 % of the answers had
     * such a stop: the next departure was then 51 s later than the feed's time (median), 8 s later with the delay
     * measured.
     */
    private static Duration unannouncedDelay(EstimatedVehicleJourney journey, Map<String, String> quayStopAreas, Instant now) {
        String id = Optional.ofNullable(journey.getDatedVehicleJourneyRef()).map(DatedVehicleJourneyRef::getValue).orElse("");
        RecordedCall last = recordedCalls(journey).stream().filter(call -> parse(call.getActualDepartureTime()) != null)
            .max(Comparator.comparing(call -> parse(call.getActualDepartureTime()))).orElse(null);
        // A journey of passages mixes vehicles: the delay of one isn't the others'
        if (last == null || parse(last.getAimedDepartureTime()) == null || id.startsWith(PASSAGES_PRODUCER)) {
            return null;
        }
        Set<String> recorded = recordedCalls(journey).stream().map(call -> stopArea(quayId(call), quayStopAreas))
            .filter(Objects::nonNull).collect(Collectors.toSet());
        boolean overdue = false;
        for (EstimatedCall call : calls(journey)) {
            String stopAreaId = stopArea(quayId(call), quayStopAreas);
            Instant leaves = Optional.ofNullable(parse(call.getExpectedDepartureTime())).orElse(parse(call.getExpectedArrivalTime()));
            if (stopAreaId == null || leaves == null || cancelled(call) || recorded.contains(stopAreaId)) {
                continue;
            }
            Instant aimed = Optional.ofNullable(parse(call.getAimedDepartureTime())).orElse(parse(call.getAimedArrivalTime()));
            if (aimed == null) {
                // Some stops' times moved and not the others': out of order
                return null;
            }
            overdue |= leaves.isBefore(now.minus(PAST_MARGIN)) && aimed.isAfter(parse(last.getAimedDepartureTime()));
        }
        return overdue ? Duration.between(parse(last.getAimedDepartureTime()), parse(last.getActualDepartureTime())) : null;
    }

    /** The time [expected] by the feed, never sooner than [aimed] with the [delay] measured ({@link #unannouncedDelay}) */
    private static Instant expected(String expected, String aimed, Duration delay) {
        Instant time = parse(expected);
        Instant scheduled = parse(aimed);
        if (time == null || scheduled == null || delay == null) {
            return time;
        }
        Instant late = scheduled.plus(delay);
        return late.isAfter(time) ? late : time;
    }

    private static Instant expectedArrival(EstimatedCall call, Duration delay) {
        return expected(call.getExpectedArrivalTime(), call.getAimedArrivalTime(), delay);
    }

    private static Instant expectedDeparture(EstimatedCall call, Duration delay) {
        return expected(call.getExpectedDepartureTime(), call.getAimedDepartureTime(), delay);
    }

    private static Run toRun(EstimatedVehicleJourney journey, Map<String, String> quayStopAreas, Instant now) {
        Duration delay = unannouncedDelay(journey, quayStopAreas, now);
        List<TimedCall> calls = calls(journey).stream()
            // A stop the vehicle won't make
            .filter(call -> !cancelled(call))
            .map(call -> {
                String stopAreaId = stopArea(quayId(call), quayStopAreas);
                Instant expected = Optional.ofNullable(expectedArrival(call, delay)).orElse(expectedDeparture(call, delay));
                Instant departure = Optional.ofNullable(expectedDeparture(call, delay))
                    .filter(time -> expected != null && time.isAfter(expected)).orElse(null);
                Instant aimed = Optional.ofNullable(parse(call.getAimedArrivalTime())).orElse(parse(call.getAimedDepartureTime()));
                String platform = SiriValues.platform(
                    Optional.ofNullable(call.getArrivalPlatformName()).map(ArrivalPlatformName::getValue).orElse(null),
                    Optional.ofNullable(call.getDeparturePlatformName()).map(DeparturePlatformName::getValue).orElse(null));
                return stopAreaId == null || expected == null ? null : new TimedCall(stopAreaId, expected, departure, aimed, platform);
            })
            .filter(Objects::nonNull)
            // Kept while the vehicle stands there (a train's stop)
            .filter(call -> call.leaves().isAfter(now.minus(PAST_MARGIN)))
            .sorted(Comparator.comparing(TimedCall::expected))
            .toList();
        String id = Optional.ofNullable(journey.getDatedVehicleJourneyRef()).map(DatedVehicleJourneyRef::getValue).orElse(null);
        String destinationRef = destinationRef(journey);
        // A stop area ref (STIF:StopArea:SP:<id>:) not known as a zone may directly be the GTFS one (IDFM's former platform)
        String destinationId = destinationRef == null ? null
            : Optional.ofNullable(stopArea(destinationRef, quayStopAreas)).orElse(destinationRef.replace(ZONE, "IDFM:"));
        // The train's number or mission code; JourneyPatternName replaces JourneyNote on IDFM's new real-time platform
        List<String> names = Stream.of(
                Optional.ofNullable(journey.getVehicleJourneyName()).orElse(List.of()).stream().map(VehicleJourneyName::getValue),
                Optional.ofNullable(journey.getJourneyNote()).orElse(List.of()).stream().map(JourneyNote::getValue),
                Optional.ofNullable(journey.getJourneyPatternName()).orElse(List.of()).stream().map(JourneyPatternName::getValue))
            .flatMap(Function.identity())
            .filter(StringUtils::isNotBlank)
            .toList();
        String name = names.isEmpty() ? null : names.getFirst();
        String number = names.stream().filter(DepartureService::isTrainNumber).findFirst().orElse(null);
        return new Run(id, name, number, destination(journey), destinationId, calls, recorded(journey, quayStopAreas),
            parse(journey.getOriginAimedDepartureTime()), SiriValues.trainLength(journey.getVehicleFeatureRef()));
    }

    private static int callCount(List<Run> runs) {
        return runs.stream().mapToInt(run -> run.calls().size()).sum();
    }

    /**
     * The run without its calls out of the order of the branch where most of its calls follow each other in time
     * order (at least two of them); calls at stops off that branch are kept
     *
     * @param few only when they are few (see {@link #MAX_STRAY_CALLS})
     */
    private static Run withoutStrayCalls(Run run, LineDetail detail, boolean few) {
        List<TimedCall> calls = run.calls();
        if (calls.size() < (few ? 4 : 3)) {
            // A single stray call is already a third of them
            return run;
        }
        boolean[] stray = null;
        int kept = 0;
        int strays = 0;
        for (LineDirection direction : detail.directions()) {
            for (LineBranch branch : direction.branches()) {
                boolean[] out = new boolean[calls.size()];
                int inOrder = inBranchOrder(calls, branch.stops(), out);
                int outOfOrder = 0;
                for (boolean b : out) {
                    outOfOrder += b ? 1 : 0;
                }
                if (inOrder > kept || (inOrder == kept && outOfOrder < strays)) {
                    stray = out;
                    kept = inOrder;
                    strays = outOfOrder;
                }
            }
        }
        if (stray == null || strays == 0 || kept < 2 || (few && (strays > MAX_STRAY_CALLS || strays * 3 >= calls.size()))) {
            return run;
        }
        List<TimedCall> left = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            if (!stray[i]) {
                left.add(calls.get(i));
            }
        }
        return run.withCalls(left);
    }

    /**
     * The most calls (in time order) at stops following each other on the branch (a stop served twice can be either),
     * with time to go past the stops between them (see {@link #PAST_A_STOP})
     *
     * @param stray set for the calls at a stop of the branch that are not among them
     * @return how many they are
     */
    private static int inBranchOrder(List<TimedCall> calls, List<StopRef> stops, boolean[] stray) {
        // Every call at every position of its stop on the branch, and the longest chain of them ending there (among
        // equals, the one through the latest call: the stray one is then the first)
        List<int[]> nodes = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            for (int p = 0; p < stops.size(); p++) {
                if (stops.get(p).id().equals(calls.get(i).stopAreaId())) {
                    nodes.add(new int[]{i, p});
                }
            }
        }
        int[] length = new int[nodes.size()];
        int[] before = new int[nodes.size()];
        int best = -1;
        for (int n = 0; n < nodes.size(); n++) {
            length[n] = 1;
            before[n] = -1;
            for (int m = 0; m < n; m++) {
                int[] from = nodes.get(m);
                int[] to = nodes.get(n);
                if (from[0] < to[0] && from[1] < to[1] && length[m] + 1 >= length[n]
                    && !Duration.between(calls.get(from[0]).leaves(), calls.get(to[0]).expected())
                    .minus(PAST_A_STOP.multipliedBy(to[1] - from[1] - 1)).isNegative()) {
                    length[n] = length[m] + 1;
                    before[n] = m;
                }
            }
            if (best < 0 || length[n] > length[best]) {
                best = n;
            }
        }
        boolean[] chained = new boolean[calls.size()];
        for (int n = best; n >= 0; n = before[n]) {
            chained[nodes.get(n)[0]] = true;
        }
        for (int[] node : nodes) {
            stray[node[0]] = !chained[node[0]];
        }
        return best < 0 ? 0 : length[best];
    }

    /**
     * The runs without the single calls at a branch's terminus that are no vehicle: RATP's feed lists the next
     * arrivals at the terminus as journeys of their own whose refs slide from one train to the next (the Métro 8's
     * {@code 1.A} to {@code 4.A} at Pointe du Lac), so several of them at the same terminus are. A journey seen with
     * several calls before (a vehicle coming to its terminus) or known by its train number (SNCF) is kept.
     */
    private List<Run> withoutTerminusSlots(String lineId, List<Run> runs, LineDetail detail, Instant now) {
        Seen before = withCalls.get(lineId);
        Set<String> known = before == null || before.at().isBefore(now.minus(RECALLED)) ? Set.of() : before.ids();
        Set<String> seen = new HashSet<>();
        Map<String, Integer> slots = new HashMap<>();
        Set<Run> maybeSlots = new HashSet<>();
        for (Run run : runs) {
            boolean several = run.id() != null && (run.calls().size() > 1 || known.contains(run.id()));
            if (several) {
                seen.add(run.id());
            }
            if (run.calls().size() == 1 && run.number() == null && run.recorded() == null && atTerminus(run, detail)) {
                slots.merge(run.calls().getFirst().stopAreaId(), 1, Integer::sum);
                if (!several) {
                    maybeSlots.add(run);
                }
            }
        }
        withCalls.put(lineId, new Seen(now, seen));
        return runs.stream().filter(run -> !maybeSlots.contains(run) || slots.get(run.calls().getFirst().stopAreaId()) < 2).toList();
    }

    /** The run's only call is at the last stop of the branch it is on */
    private static boolean atTerminus(Run run, LineDetail detail) {
        Position position = locate(detail, stopIds(run), run);
        return position != null
            && position.index() == detail.directions().get(position.direction()).branches().get(position.branch()).stops().size() - 1;
    }

    /** Every status given for the call says the stop is not served ({@code cancelled}, {@code missed}, whatever their case) */
    private static boolean cancelled(EstimatedCall call) {
        List<String> statuses = Stream.of(call.getArrivalStatus(), call.getDepartureStatus()).filter(StringUtils::isNotBlank).toList();
        return !statuses.isEmpty() && statuses.stream().map(SiriValues::status).allMatch(SiriValues::gone);
    }

    /** The last call already made, at a known stop, with when the vehicle left it */
    private static Left recorded(EstimatedVehicleJourney journey, Map<String, String> quayStopAreas) {
        return recordedCalls(journey).stream()
            .map(call -> {
                String stopAreaId = stopArea(quayId(call), quayStopAreas);
                Instant at = Stream.of(call.getActualDepartureTime(), call.getExpectedDepartureTime(), call.getActualArrivalTime(),
                    call.getAimedDepartureTime(), call.getAimedArrivalTime()).map(VehicleService::parse).filter(Objects::nonNull)
                    .findFirst().orElse(null);
                return stopAreaId == null || at == null ? null : new Left(stopAreaId, at, parse(call.getActualDepartureTime()));
            })
            .filter(Objects::nonNull)
            .max(Comparator.comparing(Left::at))
            .orElse(null);
    }

    /**
     * Vehicles from real vehicle journeys: each one is placed from its next calls
     */
    private static List<Vehicle> fromJourneys(LineDetail detail, List<Run> runs, List<Schedule> schedules, Set<String> closed, Instant now) {
        List<Vehicle> vehicles = new ArrayList<>();
        // Names of the line's stops, for the calls
        Map<String, String> names = new HashMap<>();
        detail.directions().forEach(direction -> direction.branches()
            .forEach(branch -> branch.stops().forEach(stop -> names.putIfAbsent(stop.id(), stop.name()))));
        // Today's usual rides between stops (the service day running now comes first)
        Map<String, Duration> rides = schedules.isEmpty() ? Map.of() : schedules.getFirst().rides();
        int recorded = 0;
        int scheduled = 0;
        for (Run run : runs) {
            // Where it comes from: the stop the feed says it left, else the one before in its scheduled trip
            Left left = Optional.ofNullable(run.recorded()).orElseGet(() -> scheduledLeft(run, schedules, closed));
            if (run.recorded() != null) {
                recorded++;
            } else if (left != null) {
                scheduled++;
            }
            toVehicle(run, detail, left, rides, calls(run, names), now)
                // When it left the stop it comes from, when the feed measured it
                .map(vehicle -> left != null && left.measured() != null && Objects.equals(left.stopAreaId(), vehicle.fromStopId())
                    ? vehicle.withLeftAt(left.measured()) : vehicle)
                .ifPresent(vehicles::add);
        }
        log.info("{} journeys of line {}: {} with their calls made, {} matched with their scheduled trip", runs.size(),
            detail.line().id(), recorded, scheduled);
        return vehicles;
    }

    /**
     * Scheduled trips of the line on the service days running now: today's, yesterday's after midnight, and in the
     * evening tomorrow's (trains leaving after midnight belong to the next day in the SNCF's GTFS)
     */
    private List<Schedule> schedules(String lineId, Instant now) {
        ZonedDateTime local = now.atZone(ParisTime.ZONE);
        LocalDate today = local.toLocalDate();
        List<LocalDate> dates = local.getHour() >= EVENING ? List.of(today, today.minusDays(1), today.plusDays(1))
            : List.of(today, today.minusDays(1));
        List<Schedule> loaded = new ArrayList<>();
        for (LocalDate date : dates) {
            try {
                loaded.add(schedules.get(new ScheduleKey(lineId, date), this::loadSchedule));
            } catch (RuntimeException e) {
                // Vehicles are then placed from the real time only
                log.warn("No schedule of line {} on {}: {}", lineId, date, e.getMessage());
            }
        }
        return loaded;
    }

    private Schedule loadSchedule(ScheduleKey key) {
        Map<String, List<TripStop>> byStop = new HashMap<>();
        Map<String, List<Integer>> rideSeconds = new HashMap<>();
        List<ScheduledCallRow> rows = networkRepository.findScheduledCalls(IDFMRoute.toRouteId(key.lineId()), key.date());
        int start = 0;
        for (int i = 1; i <= rows.size(); i++) {
            if (i < rows.size() && rows.get(i).tripId().equals(rows.get(start).tripId())) {
                continue;
            }
            List<ScheduledStop> stops = rows.subList(start, i).stream()
                .map(row -> new ScheduledStop(row.stopAreaId(), ParisTime.ofServiceDay(key.date(), row.arrivalSeconds()),
                    ParisTime.ofServiceDay(key.date(), row.departureSeconds())))
                .toList();
            ScheduledTrip trip = new ScheduledTrip(StringUtils.trimToNull(rows.get(start).number()), stops);
            for (int k = 0; k < stops.size(); k++) {
                byStop.computeIfAbsent(stops.get(k).stopAreaId(), id -> new ArrayList<>()).add(new TripStop(trip, k));
                if (k > 0) {
                    rideSeconds.computeIfAbsent(rideKey(stops.get(k - 1).stopAreaId(), stops.get(k).stopAreaId()), ride -> new ArrayList<>())
                        .add((int) Duration.between(stops.get(k - 1).departure(), stops.get(k).arrival()).toSeconds());
                }
            }
            start = i;
        }
        Map<String, Duration> rides = new HashMap<>();
        rideSeconds.forEach((ride, seconds) -> {
            seconds.sort(null);
            rides.put(ride, Duration.ofSeconds(seconds.get(seconds.size() / 2)));
        });
        return new Schedule(byStop, rides);
    }

    /**
     * Usual rides between stops of the line, from today's scheduled trips; empty when the schedule can't be read
     * (vehicles followed stop by stop then take their rides from the passages)
     */
    private Map<String, Duration> rides(String lineId, Instant now) {
        try {
            return rides.get(new ScheduleKey(lineId, now.atZone(ParisTime.ZONE).toLocalDate()),
                key -> schedules.ifPresent(key).orElseGet(() -> loadSchedule(key)).rides());
        } catch (RuntimeException e) {
            log.warn("No schedule of line {}: {}", lineId, e.getMessage());
            return Map.of();
        }
    }

    /**
     * The stop the run left according to its scheduled trip: the stop served before its next one (closed stops
     * skipped), at its scheduled departure shifted by the delay at the next stop; null when no trip matches
     */
    private static Left scheduledLeft(Run run, List<Schedule> schedules, Set<String> closed) {
        TripStop match = scheduledTrip(run, schedules);
        if (match == null) {
            return null;
        }
        if (match.index() == 0) {
            return new Left(null, null);
        }
        List<ScheduledStop> stops = match.trip().stops();
        int k = match.index() - 1;
        while (k > 0 && closed.contains(stops.get(k).stopAreaId())) {
            k--;
        }
        Duration delay = Duration.between(match.stop().arrival(), run.calls().getFirst().expected());
        return new Left(stops.get(k).stopAreaId(), stops.get(k).departure().plus(delay));
    }

    /**
     * The scheduled trip of a run, at its next stop: the one with its train number, else the one whose scheduled
     * times match the run's at its next stop and the following ones (up to 3); null when none is clear
     */
    private static TripStop scheduledTrip(Run run, List<Schedule> schedules) {
        TimedCall next = run.calls().getFirst();
        List<TimedCall> following = run.calls().subList(1, Math.min(run.calls().size(), 4));
        TripStop best = null;
        Comparator<Candidate> order = Comparator.comparing(Candidate::sameNumber)
            .thenComparing(Candidate::sameStart)
            .thenComparing(Candidate::matched)
            .thenComparing(Candidate::gap, Comparator.reverseOrder());
        Candidate bestCandidate = null;
        for (Schedule schedule : schedules) {
            for (TripStop candidate : schedule.byStop().getOrDefault(next.stopAreaId(), List.of())) {
                boolean sameNumber = run.number() != null && run.number().equals(candidate.trip().number());
                Duration gap = gap(candidate.stop(), next, sameNumber);
                if (gap == null || gap.compareTo(sameNumber ? NUMBER_TOLERANCE : SCHEDULE_TOLERANCE) > 0) {
                    continue;
                }
                // Its following calls served later by the trip, at the same scheduled times
                int matched = 0;
                int from = candidate.index() + 1;
                for (TimedCall call : following) {
                    int at = indexOfStop(candidate.trip().stops(), call.stopAreaId(), from);
                    Duration callGap = at < 0 ? null : gap(candidate.trip().stops().get(at), call, sameNumber);
                    if (callGap != null && callGap.compareTo(sameNumber ? NUMBER_TOLERANCE : SCHEDULE_TOLERANCE) <= 0) {
                        matched++;
                        from = at + 1;
                    }
                }
                // The trip starting when the journey is scheduled to (OriginAimedDepartureTime)
                boolean sameStart = run.originAimed() != null && run.originAimed().equals(candidate.trip().stops().getFirst().departure());
                Candidate scored = new Candidate(sameNumber, sameStart, matched, gap);
                if (bestCandidate == null || order.compare(scored, bestCandidate) > 0) {
                    bestCandidate = scored;
                    best = candidate;
                }
            }
        }
        return bestCandidate != null && (bestCandidate.sameNumber() || bestCandidate.sameStart() || bestCandidate.matched() >= following.size())
            ? best : null;
    }

    private record Candidate(boolean sameNumber, boolean sameStart, int matched, Duration gap) {
    }

    /**
     * Between a scheduled stop and a call's scheduled time (its expected one for a train known by its number); null
     * without such a time
     */
    private static Duration gap(ScheduledStop stop, TimedCall call, boolean sameNumber) {
        Instant time = call.aimed() != null ? call.aimed() : sameNumber ? call.expected() : null;
        if (time == null) {
            return null;
        }
        Duration arrival = Duration.between(stop.arrival(), time).abs();
        Duration departure = Duration.between(stop.departure(), time).abs();
        return arrival.compareTo(departure) <= 0 ? arrival : departure;
    }

    private static int indexOfStop(List<ScheduledStop> stops, String stopAreaId, int from) {
        for (int i = from; i < stops.size(); i++) {
            if (stops.get(i).stopAreaId().equals(stopAreaId)) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(List<StopRef> stops, String stopAreaId, int from) {
        for (int i = from; i < stops.size(); i++) {
            if (stops.get(i).id().equals(stopAreaId)) {
                return i;
            }
        }
        return -1;
    }

    /** Calls of the run at stops of the line */
    private static List<VehicleCall> calls(Run run, Map<String, String> names) {
        return run.calls().stream()
            .filter(call -> names.containsKey(call.stopAreaId()))
            .map(call -> call(call, names.get(call.stopAreaId())))
            .toList();
    }

    /**
     * @param left  the stop it left, when known (null stop: its trip starts at the next stop)
     * @param rides usual rides between stops (see {@link Schedule#rides})
     */
    private static Optional<Vehicle> toVehicle(Run run, LineDetail detail, Left left, Map<String, Duration> rides,
                                               List<VehicleCall> nextCalls, Instant now) {
        List<TimedCall> calls = run.calls();
        TimedCall next = calls.getFirst();
        TimedCall following = calls.size() > 1 ? calls.get(1) : null;
        Duration toNext = Duration.between(now, next.expected());

        if (left != null && left.stopAreaId() != null) {
            // Branch serving the stop left then the next stops: the one it comes from where branches merge
            List<String> stopIds = new ArrayList<>(List.of(left.stopAreaId()));
            stopIds.addAll(stopIds(run));
            Position position = locate(detail, stopIds, run);
            if (position != null) {
                LineBranch branch = detail.directions().get(position.direction()).branches().get(position.branch());
                int to = indexOf(branch.stops(), next.stopAreaId(), position.index() + 1);
                Duration segment = clamp(Duration.between(left.at(), next.expected()), MIN_SEGMENT, MAX_RIDE);
                if (to > position.index()) {
                    if (toNext.compareTo(segment.plus(HELD)) > 0) {
                        // Not gone from there yet, long after its departure time: data to wait for
                        return Optional.empty();
                    }
                    String id = Optional.ofNullable(run.id()).orElse(position.direction() + ":" + position.branch() + ":" + next.expected());
                    return Optional.of(vehicle(id, run, run.name(), branch, position.direction(), position.branch(), to,
                        branch.stops().get(position.index()), next, progress(toNext, segment), nextCalls));
                }
            }
        }

        // Branch serving the next stop then most of the following ones, in order (branches share their trunk)
        Position position = locate(detail, stopIds(run), run);
        if (position == null) {
            return Optional.empty();
        }
        LineBranch branch = detail.directions().get(position.direction()).branches().get(position.branch());
        boolean starts = left != null && left.stopAreaId() == null;
        StopRef from = position.index() > 0 && !starts ? branch.stops().get(position.index() - 1) : null;

        double progress;
        if (from == null) {
            // Waiting at the first stop of the branch, or of its trip
            if (toNext.compareTo(TERMINUS_WINDOW) > 0) {
                return Optional.empty();
            }
            progress = 1;
        } else {
            // The usual ride from the stop before, else the time to the following stop (the feed's may be far off: the
            // Métro 8's 5 min from Boucicaut to Félix Faure for a train still at Balard)
            Duration usual = rides.get(rideKey(from.id(), next.stopAreaId()));
            Duration segment = usual != null ? clamp(usual, MIN_SEGMENT, MAX_SEGMENT)
                : following == null ? DEFAULT_SEGMENT
                : clamp(Duration.between(next.expected(), following.expected()), Duration.ofMinutes(1), MAX_SEGMENT);
            if (toNext.compareTo(usual != null ? segment.multipliedBy(2).plusMinutes(1) : segment.multipliedBy(2)) > 0) {
                // Far from the next stop: not running yet, or a gap in the data
                return Optional.empty();
            }
            progress = progress(toNext, segment);
        }

        String id = Optional.ofNullable(run.id()).orElse(position.direction() + ":" + position.branch() + ":" + next.expected());
        return Optional.of(vehicle(id, run, run.name(), branch, position.direction(), position.branch(), position.index(), from, next,
            progress, nextCalls));
    }

    /** A passage at a stop of a branch */
    private record Passage(TimedCall call, Run run) {
    }

    /**
     * Vehicles from passages per stop, along each branch: each vehicle is followed from stop to stop (see
     * {@link #trace}); one first seen at a stop has left the previous one. Closed stops without passages are left
     * out: vehicles go through them.
     *
     * @param rides usual rides between stops from the schedule (see {@link Schedule#rides}), else taken from the passages
     */
    private static List<Vehicle> fromStops(LineDetail detail, List<Run> runs, Map<String, Duration> rides, Set<String> closed, Instant now) {
        // Passages per stop area, the same one listed by several journeys (quays of both sides) counted once
        Map<String, List<Passage>> byStop = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Run run : runs) {
            for (TimedCall call : run.calls()) {
                if (seen.add(call.stopAreaId() + "|" + call.expected() + "|" + run.destinationId() + "|" + run.destination())) {
                    byStop.computeIfAbsent(call.stopAreaId(), id -> new ArrayList<>()).add(new Passage(call, run));
                }
            }
        }

        // One vehicle per direction, segment and time: on a trunk, kept on the branch going to its destination
        Map<String, Vehicle> vehicles = new LinkedHashMap<>();
        Set<String> onOwnBranch = new HashSet<>();
        List<LineDirection> directions = detail.directions();
        for (int d = 0; d < directions.size(); d++) {
            List<LineBranch> branches = directions.get(d).branches();
            for (int b = 0; b < branches.size(); b++) {
                LineBranch branch = branches.get(b);
                List<StopRef> branchStops = branch.stops();
                int last = branchStops.size() - 1;
                Set<String> served = new HashSet<>();
                Set<String> repeated = new HashSet<>();
                branchStops.forEach(stop -> {
                    if (!served.add(stop.id())) {
                        repeated.add(stop.id());
                    }
                });
                // Stops served now, by their index in the branch (below, i is a position in this list)
                List<Integer> open = new ArrayList<>();
                for (int i = 0; i < branchStops.size(); i++) {
                    String id = branchStops.get(i).id();
                    if (!closed.contains(id) || byStop.containsKey(id)) {
                        open.add(i);
                    }
                }
                List<StopRef> stops = open.stream().map(branchStops::get).toList();
                List<List<Passage>> passages = new ArrayList<>();
                for (int i = 0; i < stops.size(); i++) {
                    int index = open.get(i);
                    passages.add(repeated.contains(stops.get(i).id())
                        // Served several times (loop): its passages can't be told apart
                        ? List.of()
                        : byStop.getOrDefault(stops.get(i).id(), List.of()).stream()
                        .filter(passage -> {
                            // Going further on this branch (or ending here, but not at its first stop)
                            int to = destinationIndex(branch, passage.run(), index);
                            return to > index || (to == index && index > 0);
                        })
                        .sorted(Comparator.comparing(passage -> passage.call().expected()))
                        .collect(ArrayList::new, (list, passage) -> {
                            // The same vehicle listed by several quays with slightly different times
                            if (list.isEmpty() || Duration.between(list.getLast().call().expected(), passage.call().expected()).compareTo(SAME_VEHICLE) > 0) {
                                list.add(passage);
                            }
                        }, ArrayList::addAll));
                }
                List<Duration> segments = new ArrayList<>();
                segments.add(DEFAULT_SEGMENT);
                for (int i = 1; i < stops.size(); i++) {
                    Duration scheduled = scheduledRide(rides, branchStops, open.get(i - 1), open.get(i));
                    segments.add(scheduled != null ? scheduled : segment(passages.get(i - 1), passages.get(i)));
                }

                for (Trace trace : merged(trace(passages, segments), segments)) {
                    int i = trace.first();
                    Passage passage = trace.passages().getFirst();
                    List<VehicleCall> calls = new ArrayList<>();
                    for (int k = 0; k < trace.passages().size(); k++) {
                        calls.add(call(trace.passages().get(k).call(), stops.get(trace.stops().get(k)).name()));
                    }
                    Duration toNext = Duration.between(now, passage.call().expected());
                    Vehicle vehicle;
                    if (i == 0) {
                        // Waiting at the first stop
                        if (toNext.compareTo(TERMINUS_WINDOW) > 0) {
                            continue;
                        }
                        vehicle = vehicle(null, passage.run(), null, branch, d, b, open.get(0), null, passage.call(), 1, calls);
                    } else {
                        Duration segment = segments.get(i);
                        if (toNext.compareTo(segment.multipliedBy(2).plusMinutes(1)) > 0) {
                            // Seen from here on only: beyond what earlier stops list, or not coming from the previous stop
                            continue;
                        }
                        vehicle = vehicle(null, passage.run(), null, branch, d, b, open.get(i), stops.get(i - 1), passage.call(),
                            progress(toNext, segment), calls);
                    }
                    add(vehicles, onOwnBranch, vehicle, destinationIndex(branch, passage.run(), open.get(i)) == last);
                }
            }
        }
        return new ArrayList<>(vehicles.values());
    }

    /**
     * @param own the branch ends at the vehicle's destination
     */
    private static void add(Map<String, Vehicle> vehicles, Set<String> onOwnBranch, Vehicle vehicle, boolean own) {
        String key = vehicle.direction() + "|" + vehicle.fromStopId() + "|" + vehicle.toStopId() + "|" + vehicle.expectedAt();
        if (!vehicles.containsKey(key) || (own && !onOwnBranch.contains(key))) {
            vehicles.put(key, vehicle);
            if (own) {
                onOwnBranch.add(key);
            }
        }
    }

    /**
     * A vehicle followed along a branch
     *
     * @param stops    indexes of the stops where it is seen; it is between the stop before the first one and that one
     * @param passages its passages there
     */
    private record Trace(List<Integer> stops, List<Passage> passages) {

        int first() {
            return stops.getFirst();
        }

        int last() {
            return stops.getLast();
        }

        /** When it leaves the last stop where it is seen */
        Instant time() {
            return passages.getLast().call().leaves();
        }
    }

    /**
     * The traces with the vehicles shown twice joined: when the feed's ride between two stops is far from the
     * schedule's, a vehicle's passage there is paired with none and starts a vehicle of its own, while the vehicle goes
     * on without that stop (the N52 at Mairie de Levallois at 02:15:20 and Vaillant-Couturier at 02:15:48 on
     * 5 December 2026, 28 s for the 60 s of the schedule: once without Vaillant-Couturier, once with it alone) or
     * stops there (the 26 at Atlas at 12:06:24, then Buttes Chaumont at 12:08:44 and Pyrénées - Belleville at
     * 12:11:13: 140 s for the minute of the schedule, then 149 s for its 3 minutes). A trace starting after the first
     * stop is joined to the vehicle whose skipped stops it lies within, between its passages there, else to a vehicle
     * seen last at one of the two stops before, gone when it starts and no longer from there to its next passage than
     * a pairing allows (one and a half of the usual ride plus {@link #LATE}: never the train behind)
     */
    private static List<Trace> merged(List<Trace> traces, List<Duration> segments) {
        List<Trace> result = new ArrayList<>(traces);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Trace born : List.copyOf(result)) {
                if (born.first() == 0 || !result.contains(born)) {
                    continue;
                }
                Trace into = result.stream().filter(trace -> trace != born && around(trace, born) >= 0).findFirst()
                    .orElseGet(() -> result.stream().filter(trace -> trace != born && continues(trace, born, segments)).findFirst().orElse(null));
                if (into != null) {
                    int k = around(into, born);
                    into.stops().addAll(k < 0 ? into.stops().size() : k + 1, born.stops());
                    into.passages().addAll(k < 0 ? into.passages().size() : k + 1, born.passages());
                    result.remove(born);
                    changed = true;
                }
            }
        }
        return result;
    }

    /** Where [inside] lies within stops [around] skips, between its passages there: the index of the stop before; -1 */
    private static int around(Trace around, Trace inside) {
        for (int k = 0; k + 1 < around.stops().size(); k++) {
            if (around.stops().get(k) < inside.first() && inside.last() < around.stops().get(k + 1)) {
                boolean between = around.passages().get(k).call().leaves().isBefore(inside.passages().getFirst().call().expected())
                    && inside.time().isBefore(around.passages().get(k + 1).call().expected());
                return between ? k : -1;
            }
        }
        return -1;
    }

    /** [born] goes on from where [before] was seen last (one of the two stops before), as a pairing would allow */
    private static boolean continues(Trace before, Trace born, List<Duration> segments) {
        if (before.last() >= born.first() || before.last() < born.first() - 2
            || !before.time().isBefore(born.passages().getFirst().call().expected())) {
            return false;
        }
        // To the next passage after its first one, when it has one: its first one alone is where the ride went wrong
        int to = born.stops().size() > 1 ? 1 : 0;
        Duration usual = Duration.ZERO;
        for (int k = before.last() + 1; k <= born.stops().get(to); k++) {
            usual = usual.plus(segments.get(k));
        }
        Duration ride = Duration.between(before.time(), born.passages().get(to).call().expected());
        return ride.compareTo(usual.multipliedBy(3).dividedBy(2).plus(LATE)) <= 0;
    }

    /**
     * Vehicles followed stop by stop. The vehicles seen at one of the two previous stops (a stop sometimes misses a
     * vehicle for a while) are expected here after their usual ride; the passages of the stop are paired with them
     * in order (vehicles don't overtake), each one at most once and within its window (see {@link #pair}). A passage
     * paired with none is a vehicle first seen there, i.e. that has left the previous stop.
     */
    private static List<Trace> trace(List<List<Passage>> passages, List<Duration> segments) {
        List<Trace> traces = new ArrayList<>();
        for (int i = 0; i < passages.size(); i++) {
            List<Trace> coming = new ArrayList<>();
            List<Duration> ridesHere = new ArrayList<>();
            for (Trace trace : traces) {
                if (trace.last() < i && trace.last() >= i - 2) {
                    Duration ride = Duration.ZERO;
                    for (int k = trace.last() + 1; k <= i; k++) {
                        ride = ride.plus(segments.get(k));
                    }
                    coming.add(trace);
                    ridesHere.add(ride);
                }
            }
            // In the order they get here
            List<Integer> order = new ArrayList<>();
            for (int k = 0; k < coming.size(); k++) {
                order.add(k);
            }
            order.sort(Comparator.comparing(k -> coming.get(k).time().plus(ridesHere.get(k))));
            List<Instant> left = order.stream().map(k -> coming.get(k).time()).toList();
            List<Duration> rides = order.stream().map(ridesHere::get).toList();
            List<Passage> here = passages.get(i);
            int[] paired = pair(left, rides, here.stream().map(passage -> passage.call().expected()).toList());
            for (int j = 0; j < here.size(); j++) {
                if (paired[j] < 0) {
                    traces.add(new Trace(new ArrayList<>(List.of(i)), new ArrayList<>(List.of(here.get(j)))));
                } else {
                    Trace trace = coming.get(order.get(paired[j]));
                    trace.stops().add(i);
                    trace.passages().add(here.get(j));
                }
            }
        }
        return traces;
    }

    /** How much later than its usual ride a vehicle may get to the next stop, on top of half the ride */
    private static final Duration LATE = Duration.ofSeconds(30);

    /**
     * Pairs the passages at a stop with the vehicles coming to it: a vehicle that left at [left] gets there after
     * [rides], at any time after it left and until one and a half of it (plus {@link #LATE}): never before it left,
     * never as late as the one behind (they come minutes apart, rides between stops take one or two). The feed's
     * ride can be far shorter than the schedule's (minutes rounded, a quiet night: 28 s for its 60 s), and a vehicle
     * arriving early is told from the one ahead by the pairing itself. Pairs keep the order of both lists
     * (vehicles don't overtake) and are the closest to the usual rides, a passage or a vehicle left alone costing as
     * much as a pair at the edge of its window.
     *
     * @param left  when each vehicle left the stop where it was last seen, in the order they get here
     * @param rides its usual ride from there
     * @param here  the passages at the stop, in time order
     * @return for each passage, the index of the vehicle it continues, -1 for none
     */
    private static int[] pair(List<Instant> left, List<Duration> rides, List<Instant> here) {
        int m = left.size();
        int n = here.size();
        // cost[k][j]: best pairing of the first k vehicles with the first j passages
        double[][] cost = new double[m + 1][n + 1];
        for (int k = 0; k <= m; k++) {
            for (int j = 0; j <= n; j++) {
                if (k == 0 || j == 0) {
                    cost[k][j] = k + j;
                    continue;
                }
                double best = Math.min(cost[k - 1][j], cost[k][j - 1]) + 1;
                double pair = pairCost(left.get(k - 1), rides.get(k - 1), here.get(j - 1));
                cost[k][j] = Math.min(best, cost[k - 1][j - 1] + pair);
            }
        }
        int[] paired = new int[n];
        Arrays.fill(paired, -1);
        int k = m;
        int j = n;
        while (k > 0 && j > 0) {
            double pair = pairCost(left.get(k - 1), rides.get(k - 1), here.get(j - 1));
            if (cost[k][j] == cost[k - 1][j - 1] + pair) {
                paired[j - 1] = k - 1;
                k--;
                j--;
            } else if (cost[k][j] == cost[k - 1][j] + 1) {
                k--;
            } else {
                j--;
            }
        }
        return paired;
    }

    /**
     * How far [at] is from the usual arrival, from 0 to 1 at the edge of the window (right after it left, or one and a
     * half of the ride plus {@link #LATE}); infinite outside it
     */
    private static double pairCost(Instant left, Duration ride, Instant at) {
        // Up to the whole ride early, but never as soon as it left
        long early = ride.toMillis();
        long late = ride.toMillis() / 2 + LATE.toMillis();
        long offset = Duration.between(left.plus(ride), at).toMillis();
        if (!at.isAfter(left) || offset > late) {
            return Double.POSITIVE_INFINITY;
        }
        return offset < 0 ? (double) -offset / Math.max(early, 1) : (double) offset / late;
    }

    /**
     * Usual ride between two stops of a branch (by index) from the schedule: the rides from stop to stop between
     * them, else the direct one (trips skipping the stops between them); null when the schedule has neither
     */
    private static Duration scheduledRide(Map<String, Duration> rides, List<StopRef> stops, int from, int to) {
        Duration total = Duration.ZERO;
        for (int k = from; k < to && total != null; k++) {
            Duration ride = rides.get(rideKey(stops.get(k).id(), stops.get(k + 1).id()));
            total = ride == null ? null : total.plus(ride);
        }
        if (total == null) {
            total = rides.get(rideKey(stops.get(from).id(), stops.get(to).id()));
        }
        return total == null ? null : clamp(total, Duration.ofSeconds(20), MAX_SEGMENT);
    }

    /**
     * Usual time from a passage at the previous stop to the next one at this stop, when the schedule doesn't say:
     * the lower quartile of the gaps, since a stop missing a vehicle gives the gap to the one behind
     */
    private static Duration segment(List<Passage> before, List<Passage> here) {
        List<Duration> gaps = new ArrayList<>();
        for (Passage previous : before) {
            Instant left = previous.call().leaves();
            here.stream()
                .map(passage -> Duration.between(left, passage.call().expected()))
                .filter(gap -> gap.isPositive() && gap.compareTo(MAX_SEGMENT) <= 0)
                .findFirst()
                .ifPresent(gaps::add);
        }
        if (gaps.isEmpty()) {
            return DEFAULT_SEGMENT;
        }
        gaps.sort(null);
        return clamp(gaps.get((gaps.size() - 1) / 4), MIN_SEGMENT, MAX_SEGMENT);
    }

    private static double progress(Duration toNext, Duration segment) {
        return Math.clamp(1 - (double) toNext.toSeconds() / segment.toSeconds(), 0, 1);
    }

    /**
     * @param id    journey id, null for a vehicle found from passages per stop (an id is made from where it is)
     * @param name  mission code or train number
     * @param index position of the next stop in the branch
     * @param calls its next stops, from the next one
     */
    private static Vehicle vehicle(String id, Run run, String name, LineBranch branch, int direction, int branchIndex, int index,
                                   StopRef from, TimedCall next, double progress, List<VehicleCall> calls) {
        StopRef to = branch.stops().get(index);
        int destination = destinationIndex(branch, run, index);
        if (id == null) {
            id = "%d:%s:%s".formatted(direction, to.id(), next.expected().getEpochSecond());
        }
        // The announced destination when it is a stop ahead on the branch (it is sometimes the other end of the line),
        // the branch's terminus otherwise
        String headsign = destination >= 0 && run.destination() != null ? run.destination() : branch.stops().getLast().name();
        return new Vehicle(id, name, headsign, direction, branchIndex, from == null ? null : from.id(), to.id(), to.name(), progress,
            next.expected(), delay(next), calls, false, null, run.trainLength(), run.journeyKey());
    }

    private static VehicleCall call(TimedCall call, String stopName) {
        return new VehicleCall(call.stopAreaId(), stopName, call.expected(), call.departure(), delay(call), call.platform());
    }

    private static Integer delay(TimedCall call) {
        return call.aimed() == null ? null : (int) Duration.between(call.aimed(), call.expected()).toSeconds();
    }

    /**
     * Position of the run's destination in the branch from [from] on, by stop area then by name; -1 when it is not
     * ahead on the branch
     */
    private static int destinationIndex(LineBranch branch, Run run, int from) {
        List<StopRef> stops = branch.stops();
        if (run.destinationId() != null) {
            for (int i = from; i < stops.size(); i++) {
                if (stops.get(i).id().equals(run.destinationId())) {
                    return i;
                }
            }
        }
        String key = normalize(run.destination());
        if (key.isEmpty()) {
            return -1;
        }
        for (int i = from; i < stops.size(); i++) {
            String name = normalize(stops.get(i).name());
            if (!name.isEmpty() && (name.contains(key) || key.contains(name))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @param index     position of the next stop in the branch
     * @param lastIndex position of the last call found after it
     */
    private record Position(int direction, int branch, int index, int lastIndex, int matched) {
    }

    private static List<String> stopIds(Run run) {
        return run.calls().stream().map(TimedCall::stopAreaId).toList();
    }

    /**
     * Branch serving the first stop of [stopIds] and, in order after it, the most of the others, then going to the
     * run's destination (a single call at a stop of both directions); null when none serves the first one or a
     * following one (a vehicle needs a direction)
     */
    private static Position locate(LineDetail detail, List<String> stopIds, Run run) {
        Position best = null;
        boolean bestGoes = false;
        List<LineDirection> directions = detail.directions();
        for (int d = 0; d < directions.size(); d++) {
            List<LineBranch> branches = directions.get(d).branches();
            for (int b = 0; b < branches.size(); b++) {
                List<StopRef> stops = branches.get(b).stops();
                for (int i = 0; i < stops.size(); i++) {
                    if (!stops.get(i).id().equals(stopIds.getFirst())) {
                        continue;
                    }
                    // Following calls found in order after the next stop (skipped stops allowed)
                    int matched = 0;
                    int last = i;
                    for (String stopId : stopIds.subList(1, stopIds.size())) {
                        for (int j = last + 1; j < stops.size(); j++) {
                            if (stops.get(j).id().equals(stopId)) {
                                matched++;
                                last = j;
                                break;
                            }
                        }
                    }
                    boolean goes = destinationIndex(branches.get(b), run, i) >= 0;
                    // Same match and destination: a vehicle coming from somewhere rather than leaving the first stop
                    // (a train whose only call left is its terminus is arriving there)
                    if (best == null || matched > best.matched()
                        || (matched == best.matched() && (goes && !bestGoes || (goes == bestGoes && best.index() == 0 && i > 0)))) {
                        best = new Position(d, b, i, last, matched);
                        bestGoes = goes;
                    }
                }
            }
        }
        return best == null || (stopIds.size() > 1 && best.matched() == 0) ? null : best;
    }

    private static List<EstimatedCall> calls(EstimatedVehicleJourney journey) {
        return Optional.ofNullable(journey.getEstimatedCalls()).map(EstimatedCalls::getEstimatedCall).orElse(List.of());
    }

    private static List<RecordedCall> recordedCalls(EstimatedVehicleJourney journey) {
        return Optional.ofNullable(journey.getRecordedCalls()).map(RecordedCalls::getRecordedCall).orElse(List.of());
    }

    /**
     * Stop area of every stop key of the journeys ({@link #quayId}): a quay's from the GTFS (or its monomodal stop place,
     * trains), a zone's from the GTFS monomodal stop place of the same id, else as learned ({@link #zoneStopAreas})
     */
    private Map<String, String> stopAreas(List<EstimatedVehicleJourney> journeys) {
        Set<String> keys = new HashSet<>();
        journeys.forEach(journey -> {
            calls(journey).forEach(call -> Optional.ofNullable(quayId(call)).ifPresent(keys::add));
            recordedCalls(journey).forEach(call -> Optional.ofNullable(quayId(call)).ifPresent(keys::add));
            Optional.ofNullable(destinationRef(journey)).ifPresent(keys::add);
            // The zones of the calls whose quay is given, to learn them
            calls(journey).forEach(call -> Optional.ofNullable(stopPointKey(call)).ifPresent(keys::add));
        });
        // A zone's id is never asked as a quay's: the two kinds of ids may be the same numbers
        Set<String> asked = new HashSet<>();
        keys.forEach(key -> {
            if (!key.startsWith(ZONE)) {
                asked.add(key);
            }
            asked.add(monomodal(key));
        });
        Map<String, String> found = networkRepository.findStopAreasOfQuays(asked);
        Map<String, String> stopAreas = new HashMap<>();
        keys.stream().filter(key -> !key.startsWith(ZONE)).forEach(key -> {
            String stopArea = found.getOrDefault(key, found.get(monomodal(key)));
            if (stopArea != null) {
                stopAreas.put(key, stopArea);
            }
        });
        journeys.forEach(journey -> calls(journey).forEach(call -> {
            String zone = stopPointKey(call);
            String quay = assignedQuay(call);
            String stopArea = quay == null ? null : stopAreas.get(quay);
            if (zone != null && zone.startsWith(ZONE) && stopArea != null) {
                zoneStopAreas.put(zone, stopArea);
            }
        }));
        keys.stream().filter(key -> key.startsWith(ZONE)).forEach(key -> {
            String stopArea = Optional.ofNullable(found.get(monomodal(key))).orElse(zoneStopAreas.get(key));
            if (stopArea != null) {
                stopAreas.put(key, stopArea);
            }
        });
        // A quay missing from the GTFS (a train's platform: the GTFS only has the station's monomodal stop place) is
        // where its zone is
        journeys.forEach(journey -> calls(journey).forEach(call -> {
            String quay = assignedQuay(call);
            String zone = stopPointKey(call);
            if (quay != null && !stopAreas.containsKey(quay) && zone != null && stopAreas.containsKey(zone)) {
                stopAreas.put(quay, stopAreas.get(zone));
            }
        }));
        return stopAreas;
    }

    /** Prefix of a zone's key ({@code zone:58566}) */
    private static final String ZONE = "zone:";

    /**
     * Where the call is: its quay ({@code IDFM:<id>}) from its stop assignments (departure's, else arrival's), else its
     * StopPointRef: a quay, or a zone ({@code zone:<id>}, IDFM's new platform)
     */
    private static String quayId(EstimatedCall call) {
        return Optional.ofNullable(assignedQuay(call)).orElseGet(() -> stopPointKey(call));
    }

    /** The calls already made only give their StopPointRef */
    private static String quayId(RecordedCall call) {
        return stopKey(Optional.ofNullable(call.getStopPointRef()).map(StopPointRef::getValue).orElse(null));
    }

    private static String stopPointKey(EstimatedCall call) {
        return stopKey(Optional.ofNullable(call.getStopPointRef()).map(StopPointRef::getValue).orElse(null));
    }

    /** The quay of the call's {@code ExpectedQuayRef}, departure's else arrival's; null without */
    private static String assignedQuay(EstimatedCall call) {
        return Stream.of(
                Optional.ofNullable(call.getDepartureStopAssignment()).map(DepartureStopAssignment::getExpectedQuayRef)
                    .map(ExpectedQuayRef::getValue).orElse(null),
                Optional.ofNullable(call.getArrivalStopAssignment()).map(ArrivalStopAssignment::getExpectedQuayRef)
                    .map(ExpectedQuayRef::getValue).orElse(null))
            .map(SiriValues::quayId)
            .filter(Objects::nonNull)
            .findFirst().orElse(null);
    }

    private static String destinationRef(EstimatedVehicleJourney journey) {
        return stopKey(Optional.ofNullable(journey.getDestinationRef()).map(DestinationRef::getValue).orElse(null));
    }

    /** {@code STIF:StopPoint:Q:<id>:} → {@code IDFM:<id>}, {@code STIF:StopArea:SP:<id>:} → {@code zone:<id>} */
    private static String stopKey(String ref) {
        String[] parts = ref == null ? new String[0] : ref.split(":");
        if (parts.length <= 3 || StringUtils.isBlank(parts[3])) {
            return null;
        }
        return parts[1].equals("StopArea") ? ZONE + parts[3] : "IDFM:" + parts[3];
    }

    private static String monomodal(String key) {
        return "IDFM:monomodalStopPlace:" + key.substring(key.indexOf(':') + 1);
    }

    private static String stopArea(String key, Map<String, String> stopAreas) {
        return key == null ? null : stopAreas.get(key);
    }

    private static String normalize(String name) {
        return name == null ? "" : StringUtils.stripAccents(name).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static String destination(EstimatedVehicleJourney journey) {
        String name = Optional.ofNullable(journey.getDestinationName()).flatMap(names -> names.stream().findFirst())
            .map(DestinationName::getValue).orElse(null);
        if (StringUtils.isNotBlank(name)) {
            return name;
        }
        return calls(journey).stream()
            .map(EstimatedCall::getDestinationDisplay)
            .filter(Objects::nonNull)
            .flatMap(List::stream)
            .map(DestinationDisplay::getValue)
            .filter(StringUtils::isNotBlank)
            .findFirst()
            .orElse(null);
    }

    private static Duration clamp(Duration value, Duration min, Duration max) {
        return value.compareTo(min) < 0 ? min : value.compareTo(max) > 0 ? max : value;
    }

    private static Instant parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
