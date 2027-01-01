package com.gdamiens.website.service;

import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.client.PrimAnswer;
import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.client.SiriValues;
import com.gdamiens.website.client.StopCall;
import com.gdamiens.website.controller.object.v2.Departure;
import com.gdamiens.website.controller.object.v2.LineDepartures;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.StopDepartures;
import com.gdamiens.website.exceptions.QuotaExceededException;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledDepartureRow;
import com.gdamiens.website.utils.TtlCache;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Next departures of a stop area: PRIM stop-monitoring (real time) for the lines it covers, GTFS schedule for the
 * other lines (or all of them when PRIM cannot be reached). Each stop area is fetched from PRIM at most every 30 s
 * whatever the number of clients, as soon as PRIM has a new answer for it ({@link PrimAnswer}); the apps are told when
 * ({@link #freshFor}).
 */
@Service
public class DepartureService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DepartureService.class);

    /** Departures kept per line and destination */
    public static final int MAX_DEPARTURES = 5;

    private static final Duration SCHEDULE_WINDOW = Duration.ofHours(2);

    /** Departures that just left are still shown for a short while */
    static final Duration PAST_MARGIN = Duration.ofSeconds(60);

    /**
     * A vehicle the real time says has arrived (and not left) stays listed this long after its departure time: a train
     * late to leave whose times are not updated
     */
    private static final Duration STANDING_MARGIN = Duration.ofMinutes(10);

    private static final Pattern MISSION = Pattern.compile("[A-Z]{4}[0-9]{0,2}");

    private static final Pattern TRAIN_NUMBER = Pattern.compile("[0-9]{4,6}");

    private final NetworkService networkService;

    private final NetworkRepository networkRepository;

    private final PrimRealtimeClient primRealtimeClient;

    private final TrafficService trafficService;

    /** Longer than PRIM gives the same answer: each entry is good until its stop's next one */
    private static final Duration LONGEST = Duration.ofSeconds(35);

    /** Schedule only (PRIM down): the real time is looked for again soon */
    private static final Duration WITHOUT_REALTIME = Duration.ofSeconds(10);

    /** Made from {@link #callCache}'s, and good as long as them: kept longer, its times would be up to a minute old */
    private final TtlCache<String, Optional<StopDepartures>> cache = new TtlCache<>(LONGEST, 10000);

    private final TtlCache<String, Optional<PrimAnswer<List<StopCall>>>> callCache = new TtlCache<>(LONGEST, 10000);

    /**
     * PRIM stops giving many trains about their time, a few of them still at the platform (of 72 departures followed on
     * 31 December 2026 and 1 January 2027, 25 gone within the minute after their time, 4 before it): one missing from
     * an answer less than this before its time is kept until {@link #PAST_MARGIN} after it. Missing sooner, it is taken
     * out as PRIM does.
     */
    private static final Duration VANISHED_BEFORE = Duration.ofMinutes(1);

    /** An answer older than this says nothing of what is missing from the next one */
    private static final Duration LAST_ANSWER = Duration.ofMinutes(2);

    /** Trains of each stop area's last answer leaving soon, to find the ones missing from the next */
    private final Map<String, LastAnswer> lastAnswers = new ConcurrentHashMap<>();

    private record LastAnswer(Instant at, List<StopCall> trains) {
    }

    public DepartureService(NetworkService networkService, NetworkRepository networkRepository, PrimRealtimeClient primRealtimeClient,
                            TrafficService trafficService) {
        this.networkService = networkService;
        this.networkRepository = networkRepository;
        this.primRealtimeClient = primRealtimeClient;
        this.trafficService = trafficService;
    }

    /**
     * @param lineId only this line when not null
     * @param limit  departures per line and destination (at most {@link #MAX_DEPARTURES})
     */
    public Optional<StopDepartures> getDepartures(String stopAreaId, String lineId, int limit) {
        Optional<StopDepartures> departures;
        try {
            departures = cache.getRenewed(stopAreaId, id -> loadDepartures(id, true),
                loaded -> callCache.goodFor(stopAreaId).orElse(Duration.ZERO));
        } catch (QuotaExceededException e) {
            // The guests' share is used up: schedule only for this caller, not cached so that accounts keep real time
            departures = loadDepartures(stopAreaId, false);
        }
        return departures.map(stopDepartures -> filter(stopDepartures, lineId, limit));
    }

    /** How long the departures given for a stop area are the latest there are, empty when asking again may give others */
    public Optional<Duration> freshFor(String stopAreaId) {
        return cache.goodFor(stopAreaId);
    }

    /**
     * How long departures around a position are the latest: until every stop has new ones (within 30 s), so that asking
     * again then renews them all at once
     */
    public Optional<Duration> freshFor(List<StopDepartures> around) {
        return around.stream().map(departures -> freshFor(departures.stop().id()).orElse(Duration.ZERO)).max(Comparator.naturalOrder())
            .filter(Duration::isPositive);
    }

    /**
     * Departures of the stop areas around a position, closest first. Stop areas are fetched in parallel.
     */
    public List<StopDepartures> getNearbyDepartures(double lat, double lon, int radius, int maxStops, int limit) {
        List<StopAreaSummary> stops = networkService.getNearbyStopAreas(lat, lon, radius, maxStops);

        // The caller's authentication goes with the tasks: ApiQuota counts guests apart
        try (ExecutorService executor = new DelegatingSecurityContextExecutorService(Executors.newVirtualThreadPerTaskExecutor())) {
            List<Future<Optional<StopDepartures>>> futures = stops.stream()
                .map(stop -> executor.submit(() -> getDepartures(stop.id(), null, limit)))
                .toList();

            List<StopDepartures> result = new ArrayList<>();
            for (int i = 0; i < stops.size(); i++) {
                StopAreaSummary stop = stops.get(i);
                getQuietly(futures.get(i))
                    .map(departures -> new StopDepartures(stop, departures.realtimeAvailable(), departures.lines()))
                    .ifPresent(result::add);
            }
            return result;
        }
    }

    /**
     * A vehicle expected at a stop area (terminating there or not)
     *
     * @param platform its arrival platform, when the real time says
     */
    public record Arrival(Instant time, String lineId, String trainNumber, String destination, String platform) {
    }

    /**
     * Vehicles of a line expected at a stop area where one may get off (not a stop for boarding only, {@code
     * noAlighting}), from its stop-monitoring (shared with its departures), empty without real time
     */
    public List<Arrival> getArrivals(String stopAreaId, String lineId) {
        List<StopCall> stopCalls;
        try {
            stopCalls = calls(stopAreaId).orElse(List.of());
        } catch (QuotaExceededException e) {
            stopCalls = List.of();
        }
        return stopCalls.stream()
            .filter(call -> lineId.equals(call.lineId()) && call.arrivalTime() != null && !SiriValues.gone(call.arrivalStatus())
                && !Boolean.FALSE.equals(call.alighting()))
            .map(call -> new Arrival(call.arrivalTime(), lineId,
                Optional.ofNullable(call.vehicleJourneyName()).filter(DepartureService::isTrainNumber).orElse(null),
                call.destination(), call.arrivalPlatform()))
            .toList();
    }

    /**
     * Stop-monitoring of a stop area, fetched again once PRIM has a new answer; empty when PRIM can't be reached
     *
     * @throws QuotaExceededException when the guests' share is used up (not cached: accounts can still call)
     */
    private Optional<List<StopCall>> calls(String stopAreaId) {
        return callCache.getRenewed(stopAreaId, id -> {
            try {
                return Optional.of(withVanished(id, primRealtimeClient.getStopCalls(id), Instant.now()));
            } catch (QuotaExceededException e) {
                if (e.isGuestShare()) {
                    throw e;
                }
                LOGGER.warn("Real-time departures unavailable for {}: {}", id, e.getMessage());
                return Optional.empty();
            } catch (RuntimeException e) {
                LOGGER.warn("Real-time departures unavailable for {}: {}", id, e.getMessage());
                return Optional.empty();
            }
        }, answer -> answer.map(calls -> calls.goodFor(Instant.now())).orElse(WITHOUT_REALTIME)).map(PrimAnswer::value);
    }

    private PrimAnswer<List<StopCall>> withVanished(String stopAreaId, PrimAnswer<List<StopCall>> answer, Instant now) {
        LastAnswer last = lastAnswers.get(stopAreaId);
        List<StopCall> calls = last == null || last.at().isBefore(now.minus(LAST_ANSWER)) ? answer.value()
            : withVanished(last.trains(), answer.value(), now);
        // Only what the next answer, before this one is too old, may have to keep
        Instant until = now.plus(LAST_ANSWER).plus(VANISHED_BEFORE);
        List<StopCall> trains = calls.stream()
            .filter(call -> !trainNames(call).isEmpty() && call.departureTime() != null && call.departureTime().isBefore(until))
            .toList();
        if (trains.isEmpty()) {
            lastAnswers.remove(stopAreaId);
        } else {
            lastAnswers.put(stopAreaId, new LastAnswer(now, trains));
        }
        if (lastAnswers.size() > 1000) {
            lastAnswers.values().removeIf(kept -> kept.at().isBefore(now.minus(LAST_ANSWER)));
        }
        return new PrimAnswer<>(calls, answer.madeAt());
    }

    /**
     * PRIM's [calls] with the trains of its answer before ([last]) missing from them about their time, unless it said
     * them departed, cancelled or missed. Only those with a number or a mission: another vehicle (a metro, a bus) can't be
     * told from the one behind it, and would be listed twice.
     */
    static List<StopCall> withVanished(List<StopCall> last, List<StopCall> calls, Instant now) {
        List<StopCall> vanished = last.stream()
            .filter(call -> call.departureTime() != null && call.departureTime().isAfter(now.minus(PAST_MARGIN))
                && call.departureTime().isBefore(now.plus(VANISHED_BEFORE)))
            .filter(call -> !SiriValues.gone(call.departureStatus()) && !SiriValues.DEPARTED.equals(call.departureStatus()))
            .filter(call -> !trainNames(call).isEmpty() && calls.stream().noneMatch(other -> sameTrain(call, other)))
            // Nothing says any more that it stands there
            .map(StopCall::withoutPresence)
            .toList();
        return vanished.isEmpty() ? calls : Stream.concat(calls.stream(), vanished.stream()).toList();
    }

    /** By its number, by its mission when one of them has no number, else by its scheduled time and destination */
    private static boolean sameTrain(StopCall call, StopCall other) {
        if (!call.lineId().equals(other.lineId())) {
            return false;
        }
        Set<String> names = trainNames(call);
        Set<String> otherNames = trainNames(other);
        if (names.stream().anyMatch(name -> isTrainNumber(name) && otherNames.contains(name))) {
            return true;
        }
        boolean sameMission = names.stream().anyMatch(otherNames::contains);
        boolean numbered = names.stream().anyMatch(DepartureService::isTrainNumber) && otherNames.stream().anyMatch(DepartureService::isTrainNumber);
        if (sameMission && !numbered) {
            return true;
        }
        return call.aimedTime() != null && call.aimedTime().equals(other.aimedTime())
            && normalize(call.destination()).equals(normalize(other.destination()));
    }

    /** Its train number and mission code, as far as the real time gives them */
    private static Set<String> trainNames(StopCall call) {
        return Stream.of(call.vehicleJourneyName(), call.journeyNote()).filter(name -> isTrainNumber(name) || isMission(name))
            .collect(Collectors.toSet());
    }

    /** @param realtime false to only read the schedule */
    private Optional<StopDepartures> loadDepartures(String stopAreaId, boolean realtime) {
        return networkService.getStopAreaSummary(stopAreaId).map(stop -> {
            Instant now = Instant.now();
            Map<String, LineSummary> lines = networkService.getLines();

            List<StopCall> calls = realtime ? calls(stopAreaId).map(DepartureService::withoutNeighbourStopRepeats).orElse(null) : null;

            Map<GroupKey, List<Departure>> groups = new LinkedHashMap<>();

            if (calls != null) {
                // One name per terminus: the line's stop area name for the real time's (DestinationNames)
                Map<String, Map<String, String>> destinationNames = new HashMap<>();
                for (StopCall call : calls) {
                    LineSummary line = lines.get(call.lineId());
                    String destination = line == null ? call.destination() : DestinationNames.named(call.destination(),
                        destinationNames.computeIfAbsent(line.id(), id -> networkService.getLineDetail(id).map(DestinationNames::of).orElse(Map.of())));
                    Departure departure = toDeparture(call, line);

                    if (line != null && destination != null && departure != null && boards(call, stop) && current(departure, now)) {
                        groups.computeIfAbsent(new GroupKey(line, destination), k -> new ArrayList<>()).add(departure);
                    }
                }
            }

            // Lines of the stop area without real-time data fall back to the schedule, unless a disruption says they
            // don't stop here now (station closed)
            Set<String> realtimeLineIds = groups.keySet().stream().map(key -> key.line().id()).collect(Collectors.toSet());
            Set<String> scheduledLineIds = stop.lines().stream().map(LineSummary::id)
                .filter(id -> !realtimeLineIds.contains(id))
                .filter(id -> !trafficService.getClosedStops(id).contains(stopAreaId))
                .collect(Collectors.toSet());

            if (!scheduledLineIds.isEmpty()) {
                addScheduledDepartures(stop, now, scheduledLineIds, lines, groups);
            }

            List<LineDepartures> lineDepartures = groups.entrySet().stream()
                .map(e -> new LineDepartures(e.getKey().line(), e.getKey().destination(), e.getValue().stream()
                    .sorted(Comparator.comparing(Departure::time))
                    .limit(MAX_DEPARTURES)
                    .toList()))
                .sorted(Comparator.comparing(LineDepartures::line, NetworkService.LINE_ORDER)
                    .thenComparing(LineDepartures::destination))
                .toList();

            return new StopDepartures(stop, calls != null, lineDepartures);
        });
    }

    private void addScheduledDepartures(StopAreaSummary stop, Instant now, Set<String> lineIds, Map<String, LineSummary> lines,
                                        Map<GroupKey, List<Departure>> groups) {
        ZonedDateTime localNow = now.atZone(ParisTime.ZONE);
        int nowSeconds = localNow.toLocalTime().toSecondOfDay();

        List<ScheduledDepartureRow> rows = networkRepository.findScheduledDepartures(stop.id(), localNow.toLocalDate(),
            nowSeconds - (int) PAST_MARGIN.toSeconds(), nowSeconds + (int) SCHEDULE_WINDOW.toSeconds());

        for (ScheduledDepartureRow row : ServiceDay.onceAcrossDays(rows, ScheduledDepartureRow::serviceDate,
            row -> Arrays.asList(row.routeId(), row.headsign(), ParisTime.ofServiceDay(row.serviceDate(), row.departureSeconds())))) {
            String lineId = IDFMRoute.toLineId(row.routeId());
            LineSummary line = lines.get(lineId);
            if (line == null || row.headsign() == null || !lineIds.contains(lineId) || isTerminating(row.headsign(), stop)) {
                continue;
            }

            Instant time = ParisTime.ofServiceDay(row.serviceDate(), row.departureSeconds());
            groups.computeIfAbsent(new GroupKey(line, row.headsign()), k -> new ArrayList<>())
                .add(Departure.scheduled(time, null, null));
        }
    }

    private static StopDepartures filter(StopDepartures departures, String lineId, int limit) {
        int max = Math.clamp(limit, 1, MAX_DEPARTURES);
        return new StopDepartures(departures.stop(), departures.realtimeAvailable(), departures.lines().stream()
            .filter(line -> lineId == null || line.line().id().equals(lineId))
            .map(line -> new LineDepartures(line.line(), line.destination(), line.departures().stream().limit(max).toList()))
            .toList());
    }

    /**
     * A replacement bus has no platform: its real time gives the name of the station it stands for
     * ({@code BECON LES BRUYERES} at "Place de Belgique / Bécon les Bruyères")
     */
    static Departure toDeparture(StopCall call, LineSummary line) {
        Instant time = call.departureTime();
        if (time == null) {
            return null;
        }

        String status = call.departureStatus();
        Boolean atStop = SiriValues.DEPARTED.equals(status) ? Boolean.FALSE
            : SiriValues.ARRIVED.equals(status) ? Boolean.TRUE : call.vehicleAtStop();
        return new Departure(time, call.aimedTime(), true, status,
            line != null && line.replacement() ? null : call.platform(),
            atStop,
            Stream.of(call.vehicleJourneyName(), call.journeyNote()).filter(DepartureService::isMission).findFirst().orElse(null),
            Optional.ofNullable(call.vehicleJourneyName()).filter(DepartureService::isTrainNumber).orElse(null),
            call.quayId(), call.trainLength(), call.note());
    }

    /**
     * Whether passengers may board there: not when the real time says so ({@code noBoarding}, a train ending its trip,
     * IDFM's new platform), nor when the vehicle's destination is this stop (in case the feed doesn't say)
     */
    static boolean boards(StopCall call, StopAreaSummary stop) {
        return !Boolean.FALSE.equals(call.boarding()) && !isTerminating(call.destination(), stop);
    }

    /**
     * Still to be shown: not left over a minute ago, or said {@code arrived} by the real time (IDFM's new platform),
     * for at most {@link #STANDING_MARGIN} after its time. Not for {@code VehicleAtStop}, said a minute and more after
     * the vehicle left.
     */
    static boolean current(Departure departure, Instant now) {
        if (departure.time().isAfter(now.minus(PAST_MARGIN))) {
            return true;
        }
        return SiriValues.ARRIVED.equals(departure.status()) && departure.time().isAfter(now.minus(STANDING_MARGIN));
    }

    /** SNCF mission code: four letters, sometimes followed by digits ({@code POPI}, {@code TETE31}) */
    public static boolean isMission(String value) {
        return value != null && MISSION.matcher(value).matches();
    }

    /** SNCF train number: digits only */
    public static boolean isTrainNumber(String value) {
        return value != null && TRAIN_NUMBER.matcher(value).matches();
    }

    /**
     * Vehicles ending their trip at this stop are not departures. The destination may be longer than the stop name
     * ("Paris Gare de Lyon" at "Gare de Lyon"), so whole-word containment counts too.
     */
    static boolean isTerminating(String destination, StopAreaSummary stop) {
        String normalizedDestination = normalize(destination);
        String normalizedStop = normalize(stop.name());
        return normalizedDestination.equals(normalizedStop)
            || (" " + normalizedDestination + " ").contains(" " + normalizedStop + " ");
    }

    private static String normalize(String name) {
        return StringUtils.stripAccents(StringUtils.defaultString(name)).toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static <T> Optional<T> getQuietly(Future<Optional<T>> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOGGER.warn("Nearby departures failed for one stop area", e);
            return Optional.empty();
        }
    }

    /** A neighbour stop's passage repeats a passage when it comes this soon after it */
    private static final Duration NEIGHBOUR_STOP_GAP = Duration.ofMinutes(5);

    /**
     * Without the repeats of a neighbour stop. A stop area sometimes holds two consecutive stops of a line under
     * different names (Gare Saint-Lazare holds "Gare Saint-Lazare" and "Pasquier - Anjou" for the bus 22), and PRIM
     * gives each bus at both: the stop whose passages mostly come 0 to 5 min after the other's, for the same line and
     * destination, is the one further along, and is left out. Quays of the same name (a station's platforms) are
     * never compared, nor different train numbers.
     */
    static List<StopCall> withoutNeighbourStopRepeats(List<StopCall> calls) {
        Map<List<String>, Map<String, List<StopCall>>> byLine = new LinkedHashMap<>();
        for (StopCall call : calls) {
            if (call.stopName() != null && call.destination() != null && call.departureTime() != null) {
                byLine.computeIfAbsent(List.of(call.lineId(), normalize(call.destination())), k -> new LinkedHashMap<>())
                    .computeIfAbsent(normalize(call.stopName()), k -> new ArrayList<>())
                    .add(call);
            }
        }
        Set<StopCall> repeats = new HashSet<>();
        for (Map<String, List<StopCall>> stops : byLine.values()) {
            for (List<StopCall> first : stops.values()) {
                for (List<StopCall> second : stops.values()) {
                    if (first == second) {
                        continue;
                    }
                    long followed = second.stream().filter(call -> first.stream().anyMatch(earlier -> repeats(earlier, call))).count();
                    long preceded = first.stream().filter(call -> second.stream().anyMatch(earlier -> repeats(earlier, call))).count();
                    if (followed * 2 >= second.size() && followed > preceded) {
                        repeats.addAll(second);
                    }
                }
            }
        }
        return repeats.isEmpty() ? calls : calls.stream().filter(call -> !repeats.contains(call)).toList();
    }

    /** [later] is [earlier]'s vehicle at the next stop: 0 to 5 min after it, and not another numbered train */
    private static boolean repeats(StopCall earlier, StopCall later) {
        Duration gap = Duration.between(earlier.departureTime(), later.departureTime());
        String earlierTrain = earlier.journeyNote() != null ? earlier.journeyNote() : earlier.vehicleJourneyName();
        String laterTrain = later.journeyNote() != null ? later.journeyNote() : later.vehicleJourneyName();
        boolean otherTrain = earlierTrain != null && laterTrain != null && !earlierTrain.equals(laterTrain);
        return !gap.isNegative() && gap.compareTo(NEIGHBOUR_STOP_GAP) <= 0 && !otherTrain;
    }

    private record GroupKey(LineSummary line, String destination) {
        GroupKey {
            Objects.requireNonNull(line);
            Objects.requireNonNull(destination);
        }
    }
}
