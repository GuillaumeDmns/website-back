package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.DayPeriod;
import com.gdamiens.website.controller.object.v2.Frequency;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineServiceHours;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.ServiceDirection;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.StopServiceHours;
import com.gdamiens.website.controller.object.v2.TimetableEntry;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.TripCallRow;
import com.gdamiens.website.service.TimetableService.KeyedTimetable;
import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.utils.TtlCache;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * First and last departures and frequency per period of the day, from the GTFS only (no real-time call): of each line
 * at a stop area, and of each direction of a line. Cached 6 h (the GTFS changes twice a day).
 */
@Service
public class ServiceHoursService {

    /** Destinations named in a direction's name */
    private static final int NAMED_DESTINATIONS = 3;

    /** Share of the gaps between departures left out at each end of the usual range (the odd longer or shorter one) */
    private static final double OUTLIERS = 0.2;

    /** Time of the service day at which the next one starts, as {@code MobilityController.serviceDay} */
    private static final int DAY_TURN = 3 * 3600;

    /** Shortest break between two service days of a direction */
    private static final Duration MIN_BREAK = Duration.ofHours(2);

    /** Shortest gap that splits the departures of a period, when twice its usual one is shorter */
    private static final Duration MIN_HOLE = Duration.ofMinutes(30);

    private final NetworkService networkService;

    private final TimetableService timetableService;

    private final NetworkRepository networkRepository;

    private final TtlCache<Key, Optional<StopServiceHours>> stopCache = new TtlCache<>(Duration.ofHours(6), 2000);

    private final TtlCache<Key, Optional<LineServiceHours>> lineCache = new TtlCache<>(Duration.ofHours(6), 2000);

    public ServiceHoursService(NetworkService networkService, TimetableService timetableService, NetworkRepository networkRepository) {
        this.networkService = networkService;
        this.timetableService = timetableService;
        this.networkRepository = networkRepository;
    }

    /** A new GTFS replaced the previous one */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        stopCache.invalidateAll();
        lineCache.invalidateAll();
    }

    /** A stop area or a line, and a service day */
    private record Key(String id, LocalDate date) {
    }

    /**
     * Each line leaving the stop area, per direction (those of its timetable)
     *
     * @return empty when the stop area is unknown
     */
    public Optional<StopServiceHours> getStopServiceHours(String stopAreaId, LocalDate date) {
        return stopCache.get(new Key(stopAreaId, date), key -> networkService.getStopAreaSummary(key.id()).map(stop -> {
            List<LineServiceHours> lines = new ArrayList<>();
            for (LineSummary line : stop.lines()) {
                // The departures after midnight that end the evening are on the next day's timetable
                Optional<KeyedTimetable> day = timetableService.getKeyedTimetable(key.id(), line.id(), key.date());
                Optional<KeyedTimetable> nextDay = timetableService.getKeyedTimetable(key.id(), line.id(), key.date().plusDays(1));
                day.or(() -> nextDay)
                    .map(timetable -> new LineServiceHours(timetable.timetable().line(), key.date(), fromTimetables(key.date(), day, nextDay)))
                    .filter(hours -> !hours.directions().isEmpty())
                    .ifPresent(lines::add);
            }
            return new StopServiceHours(new StopAreaSummary(stop.id(), stop.name(), stop.lat(), stop.lon(), null, stop.lines()),
                key.date(), lines);
        }));
    }

    /**
     * Each direction of the line (those of its detail), counted at its stop served by the most trips
     *
     * @return empty when the line is unknown
     */
    public Optional<LineServiceHours> getLineServiceHours(String lineId, LocalDate date) {
        return lineCache.get(new Key(lineId, date), key -> networkService.getLineDetail(key.id())
            .map(detail -> new LineServiceHours(detail.line(), key.date(), directions(detail,
                networkRepository.findTripCalls(IDFMRoute.toRouteId(key.id()), key.date()),
                networkRepository.findTripCalls(IDFMRoute.toRouteId(key.id()), key.date().plusDays(1)), key.date()))));
    }

    /** Directions of the service day [date] from the timetables of the GTFS days [date] and the day after */
    static List<ServiceDirection> fromTimetables(LocalDate date, Optional<KeyedTimetable> day, Optional<KeyedTimetable> nextDay) {
        Map<Integer, List<TimetableEntry>> byKey = new TreeMap<>();
        for (Optional<KeyedTimetable> timetable : List.of(day, nextDay)) {
            timetable.ifPresent(keyed -> {
                for (int i = 0; i < keyed.directionKeys().size(); i++) {
                    byKey.computeIfAbsent(keyed.directionKeys().get(i), k -> new ArrayList<>())
                        .addAll(keyed.timetable().directions().get(i).departures());
                }
            });
        }
        List<ServiceDirection> directions = new ArrayList<>();
        byKey.values().forEach(entries -> {
            List<Instant> departures = serviceDayDepartures(date, entries.stream().map(TimetableEntry::time).toList());
            if (departures.isEmpty()) {
                return;
            }
            List<String> destinations = entries.stream()
                .filter(entry -> !entry.time().isBefore(departures.getFirst()) && !entry.time().isAfter(departures.getLast()))
                .map(TimetableEntry::destination)
                .toList();
            summarize(date, departures).ifPresent(summary -> directions.add(new ServiceDirection(mostServed(destinations), null, null,
                summary.first(), summary.last(), summary.frequencies())));
        });
        return directions;
    }

    /** A trip of a GTFS day: its calls in order */
    private record Trip(LocalDate day, List<TripCallRow> calls) {

        String origin() {
            return calls.getFirst().stopAreaId();
        }

        String terminus() {
            return calls.getLast().stopAreaId();
        }
    }

    /**
     * Departures of each direction of [detail] at its busiest stop over the service day [date], from the calls of the
     * trips of the GTFS days [date] and the day after (its trips leaving after midnight may end the evening before)
     */
    static List<ServiceDirection> directions(LineDetail detail, List<TripCallRow> calls, List<TripCallRow> nextDayCalls, LocalDate date) {
        Map<Integer, List<Trip>> tripsByDirection = new TreeMap<>();
        addTrips(detail, date, calls, tripsByDirection);
        addTrips(detail, date.plusDays(1), nextDayCalls, tripsByDirection);

        Map<String, StopRef> stops = new HashMap<>();
        detail.directions().forEach(direction -> direction.branches().forEach(branch -> branch.stops().forEach(stop -> stops.putIfAbsent(stop.id(), stop))));

        List<ServiceDirection> directions = new ArrayList<>();
        tripsByDirection.forEach((index, trips) -> {
            List<String> order = detail.directions().get(index).branches().stream()
                .flatMap(branch -> branch.stops().stream().map(StopRef::id))
                .distinct()
                .toList();
            // Boarding trips per stop; the busiest one, the first of the direction among equals
            Map<String, Integer> boardings = new HashMap<>();
            trips.forEach(trip -> trip.calls().stream().filter(TripCallRow::pickup).map(TripCallRow::stopAreaId).distinct()
                .forEach(stop -> boardings.merge(stop, 1, Integer::sum)));
            Optional<String> busiest = boardings.entrySet().stream()
                .max(Map.Entry.<String, Integer>comparingByValue()
                    .thenComparing(entry -> -Optional.of(order.indexOf(entry.getKey())).filter(i -> i >= 0).orElse(order.size())))
                .map(Map.Entry::getKey);
            if (busiest.isEmpty() || !stops.containsKey(busiest.get())) {
                return;
            }
            Map<Trip, Instant> departureOf = new LinkedHashMap<>();
            trips.forEach(trip -> trip.calls().stream().filter(call -> call.pickup() && call.stopAreaId().equals(busiest.get())).findFirst()
                .ifPresent(call -> departureOf.put(trip, ParisTime.ofServiceDay(trip.day(), call.departureSeconds()))));
            List<Instant> departures = serviceDayDepartures(date, departureOf.values());
            if (departures.isEmpty()) {
                return;
            }
            List<String> destinations = departureOf.entrySet().stream()
                .filter(entry -> !entry.getValue().isBefore(departures.getFirst()) && !entry.getValue().isAfter(departures.getLast()))
                .map(entry -> Optional.ofNullable(stops.get(entry.getKey().terminus())).map(StopRef::name).orElse(""))
                .toList();
            summarize(date, departures).ifPresent(summary -> directions.add(new ServiceDirection(mostServed(destinations), index,
                stops.get(busiest.get()), summary.first(), summary.last(), summary.frequencies())));
        });
        return directions;
    }

    /** The trips of the GTFS day [day] in [calls], by direction of [detail] */
    private static void addTrips(LineDetail detail, LocalDate day, List<TripCallRow> calls, Map<Integer, List<Trip>> tripsByDirection) {
        Map<String, List<TripCallRow>> byTrip = new LinkedHashMap<>();
        calls.forEach(call -> byTrip.computeIfAbsent(call.tripId(), id -> new ArrayList<>()).add(call));

        // The GTFS sometimes lists a train under several calendars active the same day: once per stops and time
        Set<String> seen = new HashSet<>();
        for (List<TripCallRow> tripCalls : byTrip.values()) {
            Trip trip = new Trip(day, tripCalls);
            String signature = tripCalls.stream().map(call -> call.stopAreaId() + "@" + call.departureSeconds()).collect(Collectors.joining(","));
            if (tripCalls.size() >= 2 && seen.add(signature)) {
                directionOf(detail, trip).ifPresent(direction -> tripsByDirection.computeIfAbsent(direction, d -> new ArrayList<>()).add(trip));
            }
        }
    }

    /** Direction whose branch serves the trip's first stop then its last one */
    private static Optional<Integer> directionOf(LineDetail detail, Trip trip) {
        for (int d = 0; d < detail.directions().size(); d++) {
            for (LineBranch branch : detail.directions().get(d).branches()) {
                List<String> ids = branch.stops().stream().map(StopRef::id).toList();
                int from = ids.indexOf(trip.origin());
                if (from >= 0 && ids.lastIndexOf(trip.terminus()) > from) {
                    return Optional.of(d);
                }
            }
        }
        return Optional.empty();
    }

    /** Most served destinations first */
    private static String mostServed(List<String> destinations) {
        Map<String, Long> counts = destinations.stream()
            .filter(name -> !name.isEmpty())
            .collect(Collectors.groupingBy(name -> name, LinkedHashMap::new, Collectors.counting()));
        return counts.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .limit(NAMED_DESTINATIONS)
            .map(Map.Entry::getKey)
            .collect(Collectors.joining(" / "));
    }

    /**
     * The departures of the service day [date] among those of the GTFS days [date] and the day after, which overlap: a
     * train leaving at 0:20 is often on the next day's timetable, though it ends this evening's service, and a night bus
     * leaving from 0:30 to 5:30 is there too. The service day runs from the end of the direction's longest break
     * (without departures) ending between 3:00 and 3:00 the next day (as {@code serviceDay} turns), to the start of the
     * longest one ending in the following 24 hours. A break is 2 hours at least and half the longest one seen: the
     * tail of the night before is no service day of its own.
     *
     * @param departures departures of the GTFS days [date] and [date] + 1
     * @return in time order, empty when the direction has no service that day
     */
    static List<Instant> serviceDayDepartures(LocalDate date, Collection<Instant> departures) {
        List<Instant> sorted = departures.stream().distinct().sorted().toList();
        int n = sorted.size();
        if (n == 0) {
            return List.of();
        }
        Instant dayStart = ParisTime.ofServiceDay(date, DAY_TURN);
        Instant nextDayStart = ParisTime.ofServiceDay(date.plusDays(1), DAY_TURN);
        Instant followingDayStart = ParisTime.ofServiceDay(date.plusDays(2), DAY_TURN);

        // Break i ends at departure i: none known before the first one, as long as can be; break n is after the last
        // departure, until the GTFS day after the next one could start
        long[] lengths = new long[n + 1];
        Instant[] ends = new Instant[n + 1];
        lengths[0] = Long.MAX_VALUE;
        ends[0] = sorted.getFirst();
        long longest = 0;
        for (int i = 1; i < n; i++) {
            lengths[i] = Duration.between(sorted.get(i - 1), sorted.get(i)).toSeconds();
            ends[i] = sorted.get(i);
            longest = Math.max(longest, lengths[i]);
        }
        ends[n] = ParisTime.ofServiceDay(date.plusDays(2), 0);
        lengths[n] = Duration.between(sorted.getLast(), ends[n]).toSeconds();
        long least = Math.max(MIN_BREAK.toSeconds(), longest / 2);

        int start = longestBreak(lengths, ends, 0, n - 1, dayStart, nextDayStart, least);
        if (start < 0) {
            return List.of();
        }
        int end = longestBreak(lengths, ends, start + 1, n, nextDayStart, followingDayStart, least);
        return sorted.subList(start, end < 0 ? n : end);
    }

    /** Index of the longest break among [from, to] ending within [after, before) and at least [least] long, -1 without */
    private static int longestBreak(long[] lengths, Instant[] ends, int from, int to, Instant after, Instant before, long least) {
        int best = -1;
        for (int i = from; i <= to; i++) {
            if (!ends[i].isBefore(after) && ends[i].isBefore(before) && lengths[i] >= least && (best < 0 || lengths[i] > lengths[best])) {
                best = i;
            }
        }
        return best;
    }

    /** First and last departures of a service day, and the frequency per period */
    record Summary(Instant first, Instant last, List<Frequency> frequencies) {
    }

    /**
     * @param departures departures of the service day [date]
     * @return empty without departures
     */
    static Optional<Summary> summarize(LocalDate date, List<Instant> departures) {
        if (departures.isEmpty()) {
            return Optional.empty();
        }
        Instant midnight = ParisTime.ofServiceDay(date, 0);
        List<Instant> sorted = departures.stream().sorted().toList();
        TreeMap<DayPeriod, List<Integer>> indexes = new TreeMap<>();
        for (int i = 0; i < sorted.size(); i++) {
            int seconds = (int) Duration.between(midnight, sorted.get(i)).toSeconds();
            indexes.computeIfAbsent(DayPeriod.of(seconds), period -> new ArrayList<>()).add(i);
        }

        List<Frequency> frequencies = new ArrayList<>();
        indexes.forEach((period, inPeriod) -> {
            // Gaps from each departure of the period to the next one (two departures the same minute, e.g. towards
            // two branches, are one for the traveller)
            List<Long> periodGaps = new ArrayList<>();
            for (int i : inPeriod) {
                gapAfter(sorted, i).ifPresent(periodGaps::add);
            }
            periodGaps.sort(null);
            long hole = periodGaps.isEmpty() ? MIN_HOLE.toSeconds()
                : Math.max(MIN_HOLE.toSeconds(), 2 * periodGaps.get(periodGaps.size() / 2));
            // The period's runs of departures, split where the next one is far later than usual: no frequency is
            // told over such a hole (the last bus at 21:00, the night's first one at 23:34)
            List<List<Integer>> runs = new ArrayList<>();
            for (int i : inPeriod) {
                if (runs.isEmpty() || Duration.between(sorted.get(i - 1), sorted.get(i)).toSeconds() > hole) {
                    runs.add(new ArrayList<>());
                }
                runs.getLast().add(i);
            }
            for (int r = 0; r < runs.size(); r++) {
                List<Integer> run = runs.get(r);
                int first = run.getFirst();
                int last = run.getLast();
                List<Long> gaps = run.stream()
                    .flatMap(i -> gapAfter(sorted, i).filter(gap -> gap <= hole).stream())
                    .sorted()
                    .toList();
                Integer min = gaps.isEmpty() ? null : minutes(gaps.get((int) Math.floor(OUTLIERS * (gaps.size() - 1))));
                Integer max = gaps.isEmpty() ? null : minutes(gaps.get((int) Math.ceil((1 - OUTLIERS) * (gaps.size() - 1))));
                // From the period's start when the service runs then, else from the run's first departure; to the
                // period's end likewise
                boolean runningBefore = r == 0 && first > 0 && Duration.between(sorted.get(first - 1), sorted.get(first)).toSeconds() <= hole;
                boolean runningAfter = r == runs.size() - 1 && last + 1 < sorted.size()
                    && Duration.between(sorted.get(last), sorted.get(last + 1)).toSeconds() <= hole;
                Instant start = runningBefore ? ParisTime.ofServiceDay(date, period.startSeconds()) : sorted.get(first);
                Instant end = runningAfter ? ParisTime.ofServiceDay(date, period.endSeconds()) : sorted.get(last);
                frequencies.add(new Frequency(period, start, end, run.size(), min, max));
            }
        });
        return Optional.of(new Summary(sorted.getFirst(), sorted.getLast(), frequencies));
    }

    /** Seconds from departure [i] to the next one, when a minute at least */
    private static Optional<Long> gapAfter(List<Instant> sorted, int i) {
        return i + 1 < sorted.size() ? Optional.of(Duration.between(sorted.get(i), sorted.get(i + 1)).toSeconds()).filter(gap -> gap >= 60)
            : Optional.empty();
    }

    private static int minutes(long seconds) {
        return (int) Math.max(1, Math.round(seconds / 60.0));
    }
}
