package com.gdamiens.website.service;

import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.controller.object.v2.Departure;
import com.gdamiens.website.controller.object.v2.JourneyStop;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDepartures;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.Quay;
import com.gdamiens.website.controller.object.v2.Ride;
import com.gdamiens.website.controller.object.v2.RideSpan;
import com.gdamiens.website.controller.object.v2.ScheduledRide;
import com.gdamiens.website.controller.object.v2.StopDepartures;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledRideRow;
import com.gdamiens.website.service.DepartureService.Arrival;
import com.gdamiens.website.utils.TtlCache;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Next departures of a line from a stop area that stop at a further one, with their arrival there and, from their
 * scheduled trip, where they stop in between (a direct train skips some): what a traveller can take for a ride of a
 * journey. Cached per line and stop pair, as long as the departures of the boarding stop are the latest.
 * <p>
 * The arrival comes from the real-time arrivals at the alighting stop (its stop-monitoring: same train number, else
 * the vehicle expected there about when it should arrive), else from its scheduled GTFS trip shifted by its delay,
 * else from the line's usual ride time between the two stops. No estimated-timetable here: its daily quota is
 * small (see {@link ApiQuota}).
 * <p>
 * A loop (the bus 412 at Marcel Maillard) passes the boarding stop area twice before the alighting one, at a quay on
 * its way out and another on its way back, both towards the same terminus: it is boarded on its way back. The
 * real-time departures of a quay of the line that no ride to the alighting stop leaves from are left out (from the
 * quay on its way out, it would go all the way round first).
 */
@Service
public class RideService {

    public static final int MAX_RIDES = 10;

    /** A real-time arrival at [to] this close to when a vehicle should get there is that vehicle */
    private static final Duration SAME_ARRIVAL = Duration.ofMinutes(2);

    /** A list starting this soon starts now */
    private static final Duration NEAR_FUTURE = Duration.ofMinutes(5);

    /** A list starting at a given time keeps the departures this much before */
    private static final Duration PAST_MARGIN = Duration.ofMinutes(10);

    /** Same trip in the real-time departures and the schedule */
    private static final Duration SAME_SCHEDULE = Duration.ofSeconds(60);

    /** A vehicle listed at the second of two stops of a stop area in a row comes at most this long after the first */
    private static final Duration NEXT_STOP_GAP = Duration.ofMinutes(3);

    /** Scheduled trips used for the usual ride time: leaving this close to the departure */
    private static final Duration TYPICAL_WINDOW = Duration.ofMinutes(45);

    /** Words left out when comparing destination names ("Paris Saint-Lazare" / "Gare Saint-Lazare") */
    private static final Pattern GENERIC_WORDS = Pattern.compile("\\b(gare|paris|de|des|du|la|le|les|l|d|station)\\b");

    private final DepartureService departureService;

    private final NetworkService networkService;

    private final NetworkRepository networkRepository;

    /** Each entry good as long as its boarding stop's departures: kept 30 s more, they would be up to a minute old */
    private final TtlCache<Key, List<Ride>> cache = new TtlCache<>(Duration.ofSeconds(35), 5000);

    /** Scheduled rides between two stop areas over a GTFS day */
    private final TtlCache<DayKey, List<ScheduledRide>> dayCache = new TtlCache<>(Duration.ofHours(6), 5000);

    /** Service days whose rides are looked for after the current one */
    private static final int NEXT_DAYS = 7;

    public RideService(DepartureService departureService, NetworkService networkService, NetworkRepository networkRepository) {
        this.departureService = departureService;
        this.networkService = networkService;
        this.networkRepository = networkRepository;
    }

    /** A new GTFS replaced the previous one */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        dayCache.invalidateAll();
    }

    private record DayKey(String lineId, String fromId, String toId, LocalDate date) {
    }

    /**
     * @param after start of the list (to the minute), null for now
     */
    private record Key(String lineId, String fromId, String toId, Instant after) {
    }

    /**
     * @param after departures from then on (e.g. arrival at a connection), now when null or in the past
     * @param limit rides returned, at most {@link #MAX_RIDES}
     * @return departures of the line at [fromId] stopping at [toId], earliest first
     */
    public List<Ride> getRides(String lineId, String fromId, String toId, Instant after, int limit) {
        Instant now = Instant.now();
        // Close to now, the list from now is shared
        Instant start = after == null || after.isBefore(now.plus(NEAR_FUTURE)) ? null
            : after.truncatedTo(ChronoUnit.MINUTES);
        return cache.getRenewed(new Key(lineId, fromId, toId, start), this::load, rides -> departureService.freshFor(fromId).orElse(Duration.ZERO)).stream()
            .filter(ride -> start == null || !ride.departure().time().isBefore(start.minus(PAST_MARGIN)))
            .limit(Math.clamp(limit, 1, MAX_RIDES))
            .toList();
    }

    private List<Ride> load(Key key) {
        List<LineDepartures> groups = departureService.getDepartures(key.fromId(), key.lineId(), DepartureService.MAX_DEPARTURES)
            .map(StopDepartures::lines).orElse(List.of());

        Instant now = Instant.now();
        ZonedDateTime base = Optional.ofNullable(key.after()).orElse(now).atZone(ParisTime.ZONE);
        int baseSeconds = base.toLocalTime().toSecondOfDay();
        List<ScheduledRideRow> rows = ServiceDay.onceAcrossDays(networkRepository.findScheduledRides(IDFMRoute.toRouteId(key.lineId()),
            key.fromId(), key.toId(), base.toLocalDate(), baseSeconds - 3600, baseSeconds + 3 * 3600), ScheduledRideRow::serviceDate,
            row -> Arrays.asList(row.tripShortName(), row.terminus(), ParisTime.ofServiceDay(row.serviceDate(), row.departureSeconds())));
        List<Scheduled> scheduled = rows.stream()
            .filter(row -> !row.detour())
            .map(row -> new Scheduled(row.headsign(), DepartureService.isTrainNumber(row.tripShortName()) ? row.tripShortName() : null, row.terminus(), ParisTime.ofServiceDay(row.serviceDate(), row.departureSeconds()),
                ParisTime.ofServiceDay(row.serviceDate(), row.arrivalSeconds()), stops(row)))
            .toList();
        Set<String> otherQuays = otherQuays(rows, networkService.getStopArea(key.fromId())
            .map(stop -> stop.quays().stream().filter(quay -> quay.lineIds().contains(key.lineId())).map(Quay::id).toList())
            .orElse(List.of()));
        boolean realtime = groups.stream().anyMatch(group -> group.departures().stream().anyMatch(Departure::realtime));
        List<Arrival> arrivals = realtime ? departureService.getArrivals(key.toId(), key.lineId()) : List.of();
        LineDetail detail = networkService.getLineDetail(key.lineId()).orElse(null);
        Set<String> destinations = destinations(key, scheduled, detail);
        // A line serving two stops of [from] in a row (a bus around a square) has each vehicle listed at both: its
        // stops share a name, which the stop's departures never compare (a station's platforms)
        boolean twice = servesTwiceInARow(detail, key.fromId());

        List<Ride> rides = new ArrayList<>();
        // Departures listed by the stop for the destinations going to [to], until when each destination is listed
        List<Departure> listed = new ArrayList<>();
        Instant covered = null;
        for (LineDepartures group : groups) {
            boolean towards = served(group.destination(), destinations);
            int before = rides.size();
            List<Departure> boarded = group.departures().stream()
                .filter(departure -> departure.quayId() == null || !otherQuays.contains(departure.quayId()))
                .toList();
            if (boarded.isEmpty()) {
                continue;
            }
            for (Departure departure : twice ? onceEach(boarded) : boarded) {
                ride(group.destination(), departure, towards, arrivals, scheduled).ifPresent(rides::add);
            }
            if (rides.size() > before) {
                listed.addAll(boarded);
                Instant last = boarded.getLast().time();
                covered = covered == null || last.isBefore(covered) ? last : covered;
            }
        }

        // Beyond what the stop lists (real time only goes so far): the schedule, without the trips already listed. Nothing
        // listed that way (real time for the other direction only): the whole schedule, a departure staying as long after
        // its time as on the stop's page, never gone while its train is still to come
        Instant from = covered == null ? now.minus(DepartureService.PAST_MARGIN) : covered.plus(SAME_SCHEDULE);
        for (Scheduled ride : scheduled) {
            boolean known = listed.stream().anyMatch(departure -> ride.number() != null
                ? ride.number().equals(departure.trainNumber())
                : departure.aimedTime() != null && Duration.between(departure.aimedTime(), ride.departure()).abs().compareTo(SAME_SCHEDULE) <= 0);
            // (a minute after the last one listed: the same vehicle a few seconds off in the schedule)
            if (!known && ride.departure().isAfter(from)) {
                String mission = DepartureService.isMission(ride.headsign()) ? ride.headsign() : null;
                Departure departure = Departure.scheduled(ride.departure(), mission, ride.number());
                rides.add(new Ride(departure, Optional.ofNullable(ride.terminus()).orElse(ride.headsign()), ride.arrival(), "scheduled",
                    ride.shiftedStops(Duration.ZERO)));
            }
        }
        rides.sort(Comparator.comparing(ride -> ride.departure().time()));
        return rides;
    }

    /**
     * First and last scheduled rides from [fromId] to [toId] of the service day running at [now] (the previous one
     * while its last trips still run after midnight; the next one once it is over), and the first ride after them (of the
     * following service day). GTFS only.
     */
    public RideSpan getSpan(String lineId, String fromId, String toId, Instant now) {
        LocalDate today = ParisTime.serviceDayAt(now);
        LocalDate current = today;
        List<ScheduledRide> rides = serviceDay(lineId, fromId, toId, today);
        // Before its first ride, the night before's last ones may still run (a night bus until 6:14)
        if (rides.isEmpty() || rides.getFirst().departure().isAfter(now)) {
            List<ScheduledRide> night = serviceDay(lineId, fromId, toId, today.minusDays(1));
            if (!over(night, now)) {
                current = today.minusDays(1);
                rides = night;
            }
        }
        while (over(rides, now)) {
            current = current.plusDays(1);
            if (current.isAfter(today.plusDays(NEXT_DAYS))) {
                return new RideSpan(null, null, null);
            }
            rides = serviceDay(lineId, fromId, toId, current);
        }
        Instant last = rides.getLast().departure();
        ScheduledRide next = null;
        for (LocalDate day = current; next == null && day.isBefore(current.plusDays(NEXT_DAYS)); day = day.plusDays(1)) {
            next = withNextDay(lineId, fromId, toId, day).stream().filter(ride -> ride.departure().isAfter(last)).findFirst().orElse(null);
        }
        return new RideSpan(rides.getFirst(), rides.getLast(), next);
    }

    private static boolean over(List<ScheduledRide> rides, Instant now) {
        return rides.isEmpty() || rides.getLast().departure().isBefore(now);
    }

    /** Scheduled rides of the service day [date], after midnight included whatever the GTFS day they are on; earliest first */
    private List<ScheduledRide> serviceDay(String lineId, String fromId, String toId, LocalDate date) {
        List<ScheduledRide> rides = withNextDay(lineId, fromId, toId, date);
        ServiceDay service = ServiceDay.of(date, rides.stream().map(ScheduledRide::departure).toList());
        return rides.stream().filter(ride -> service.holds(ride.departure())).toList();
    }

    /** Scheduled rides of the GTFS days [date] and the next one, earliest first */
    private List<ScheduledRide> withNextDay(String lineId, String fromId, String toId, LocalDate date) {
        return Stream.of(date, date.plusDays(1))
            .flatMap(day -> scheduledDay(lineId, fromId, toId, day).stream())
            .sorted(Comparator.comparing(ScheduledRide::departure))
            .toList();
    }

    /**
     * Scheduled rides of the line from [fromId] to [toId] on the GTFS day [date], earliest first: its times past 24:00
     * included, but a train leaving at 0:20 is often on the next day; GTFS only, cached
     */
    public List<ScheduledRide> scheduledDay(String lineId, String fromId, String toId, LocalDate date) {
        return dayCache.get(new DayKey(lineId, fromId, toId, date), key -> networkRepository.findRidesOfDay(
                IDFMRoute.toRouteId(key.lineId()), key.fromId(), key.toId(), key.date()).stream()
            .filter(row -> !row.detour())
            .map(row -> new ScheduledRide(ParisTime.ofServiceDay(row.serviceDate(), row.departureSeconds()),
                ParisTime.ofServiceDay(row.serviceDate(), row.arrivalSeconds()),
                Optional.ofNullable(row.terminus()).orElse(row.headsign()),
                DepartureService.isMission(row.headsign()) ? row.headsign() : null))
            .sorted(Comparator.comparing(ScheduledRide::departure))
            .toList());
    }

    /** A scheduled trip from [from] to [to], with where it stops from one to the other */
    private record Scheduled(String headsign, String number, String terminus, Instant departure, Instant arrival, List<JourneyStop> stops) {

        Duration duration() {
            return Duration.between(departure, arrival);
        }

        /** Its stops for a departure [delay] late, null when unknown */
        List<JourneyStop> shiftedStops(Duration delay) {
            return stops.isEmpty() ? null : stops.stream()
                .map(stop -> new JourneyStop(stop.name(), stop.lat(), stop.lon(), stop.time() == null ? null : stop.time().plus(delay)))
                .toList();
        }
    }

    /** Where a scheduled ride stops, at its scheduled times */
    private static List<JourneyStop> stops(ScheduledRideRow row) {
        return row.stops().stream()
            .map(stop -> new JourneyStop(stop.name(), stop.lat(), stop.lon(),
                stop.seconds() == null ? null : ParisTime.ofServiceDay(row.serviceDate(), stop.seconds())))
            .toList();
    }

    /**
     * @param towards the destination is beyond [to] on the line
     * @return the departure when it stops at [to]
     */
    private static Optional<Ride> ride(String destination, Departure departure, boolean towards, List<Arrival> arrivals,
                                       List<Scheduled> scheduled) {
        String number = departure.trainNumber();
        Instant aimed = Optional.ofNullable(departure.aimedTime()).orElse(departure.time());

        // Its scheduled trip: same train number, else leaving at the same scheduled time towards the same destination
        // (none for real-time departures without scheduled time: metros, whose GTFS trips are only frequencies)
        boolean numbered = number != null && scheduled.stream().anyMatch(ride -> ride.number() != null);
        Scheduled same = scheduled.stream()
            .filter(ride -> numbered
                ? number.equals(ride.number())
                : departure.aimedTime() != null && Duration.between(ride.departure(), aimed).abs().compareTo(SAME_SCHEDULE) <= 0
                    && (towards || sameName(ride.headsign(), destination)))
            .min(Comparator.comparing(ride -> Duration.between(ride.departure(), aimed).abs()))
            .orElse(null);
        // Usual ride time around then
        List<Duration> durations = scheduled.stream()
            .filter(ride -> Duration.between(ride.departure(), departure.time()).abs().compareTo(TYPICAL_WINDOW) <= 0)
            .map(Scheduled::duration)
            .sorted()
            .toList();
        Duration typical = durations.isEmpty() ? null : durations.get(durations.size() / 2);

        // Its real-time arrival at [to]: same train number, else the vehicle towards the same destination expected
        // there about when it should arrive
        Arrival arrival = null;
        if (number != null) {
            arrival = arrivals.stream()
                .filter(candidate -> number.equals(candidate.trainNumber()) && candidate.time().isAfter(departure.time()))
                .findFirst().orElse(null);
        } else if (towards || same != null) {
            // (a vehicle going the other way may leave [to] towards the same destination)
            Duration expected = same != null ? same.duration() : typical;
            if (expected != null) {
                Instant target = departure.time().plus(expected);
                arrival = arrivals.stream()
                    .filter(candidate -> candidate.time().isAfter(departure.time()))
                    .filter(candidate -> candidate.destination() == null || sameName(candidate.destination(), destination))
                    .filter(candidate -> Duration.between(candidate.time(), target).abs().compareTo(SAME_ARRIVAL) <= 0)
                    .min(Comparator.comparing(candidate -> Duration.between(candidate.time(), target).abs()))
                    .orElse(null);
            }
        }
        if (arrival == null && same == null && (numbered || !towards)) {
            // Not stopping at [to], or not going that way
            return Optional.empty();
        }

        String mission = Stream.of(departure.mission(), same == null ? null : same.headsign())
            .filter(DepartureService::isMission).findFirst().orElse(null);
        Departure shown = Objects.equals(mission, departure.mission()) ? departure : new Departure(departure.time(), departure.aimedTime(),
            departure.realtime(), departure.status(), departure.platform(), departure.atStop(), mission, number, departure.quayId(),
            departure.trainLength(), departure.note());
        // Its stops from its scheduled trip: a direct train skips some
        Duration delay = Duration.between(aimed, departure.time());
        List<JourneyStop> stops = same == null ? null : same.shiftedStops(delay);
        if (arrival != null) {
            return Optional.of(new Ride(shown, destination, arrival.time(), "realtime", stops, arrival.platform()));
        }
        if (same != null) {
            return Optional.of(new Ride(shown, destination, same.arrival().plus(delay), "scheduled", stops));
        }
        Instant arrivalAt = typical == null ? null : departure.time().plus(typical);
        return Optional.of(new Ride(shown, destination, arrivalAt, arrivalAt == null ? null : "typical", null));
    }

    /**
     * Destinations of trips from [from] stopping at [to]: headsigns of the scheduled ones, and stops at or after
     * [to] on the branches serving [from] then [to]
     */
    private static Set<String> destinations(Key key, List<Scheduled> scheduled, LineDetail detail) {
        Set<String> names = new HashSet<>();
        scheduled.forEach(ride -> names.add(ride.headsign()));
        if (detail != null) {
            for (var direction : detail.directions()) {
                for (LineBranch branch : direction.branches()) {
                    List<String> ids = branch.stops().stream().map(StopRef::id).toList();
                    int from = ids.indexOf(key.fromId());
                    int to = ids.lastIndexOf(key.toId());
                    if (from >= 0 && to > from) {
                        // Stops named after their quays, the terminus after its stop area too
                        branch.stops().subList(to, ids.size()).forEach(stop -> names.add(stop.name()));
                        names.add(branch.headsign());
                    }
                }
            }
        }
        names.remove(null);
        return names;
    }

    /**
     * Quays of the line at the boarding stop area that no scheduled ride to the alighting one leaves from (a loop's
     * way out, the way back when going round it): none when no ride is known, rather than all of them
     *
     * @param lineQuays the line's quays at the boarding stop area
     */
    static Set<String> otherQuays(List<ScheduledRideRow> rows, List<String> lineQuays) {
        Set<String> boarding = new HashSet<>();
        rows.stream().filter(row -> !row.detour() && row.quayId() != null).forEach(row -> boarding.add(row.quayId()));
        if (boarding.isEmpty()) {
            return Set.of();
        }
        Set<String> others = new HashSet<>(lineQuays);
        others.removeAll(boarding);
        return others;
    }

    /** A branch of the line stops at two stops of [stopAreaId] in a row */
    static boolean servesTwiceInARow(LineDetail detail, String stopAreaId) {
        if (detail == null) {
            return false;
        }
        for (var direction : detail.directions()) {
            for (LineBranch branch : direction.branches()) {
                List<StopRef> stops = branch.stops();
                for (int k = 1; k < stops.size(); k++) {
                    if (stopAreaId.equals(stops.get(k).id()) && stopAreaId.equals(stops.get(k - 1).id())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * [departures] (earliest first, of one destination) with each vehicle once: the one listed again at the next
     * stop, at most {@link #NEXT_STOP_GAP} later, is left out (never another numbered train)
     */
    static List<Departure> onceEach(List<Departure> departures) {
        List<Departure> kept = new ArrayList<>();
        for (Departure departure : departures) {
            Departure last = kept.isEmpty() ? null : kept.getLast();
            boolean otherTrain = last != null && last.trainNumber() != null && departure.trainNumber() != null
                && !last.trainNumber().equals(departure.trainNumber());
            if (last == null || otherTrain || Duration.between(last.time(), departure.time()).compareTo(NEXT_STOP_GAP) > 0) {
                kept.add(departure);
            }
        }
        return kept;
    }

    private static boolean served(String destination, Set<String> destinations) {
        return destinations.stream().anyMatch(name -> sameName(name, destination));
    }

    /** Same place, one name containing the other, generic words aside */
    static boolean sameName(String a, String b) {
        String x = normalize(a);
        String y = normalize(b);
        if (x.isEmpty() || y.isEmpty()) {
            return false;
        }
        if (x.contains(y) || y.contains(x)) {
            return true;
        }
        String u = GENERIC_WORDS.matcher(x).replaceAll(" ").replaceAll(" +", " ").trim();
        String v = GENERIC_WORDS.matcher(y).replaceAll(" ").replaceAll(" +", " ").trim();
        return !u.isEmpty() && !v.isEmpty() && (u.contains(v) || v.contains(u));
    }

    private static String normalize(String name) {
        return StringUtils.stripAccents(StringUtils.defaultString(name)).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }
}
