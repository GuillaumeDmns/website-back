package com.gdamiens.website.service;

import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.Timetable;
import com.gdamiens.website.controller.object.v2.TimetableDirection;
import com.gdamiens.website.controller.object.v2.TimetableEntry;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.StopTimetableRow;
import com.gdamiens.website.repository.NetworkRepository.TimetableRow;
import com.gdamiens.website.utils.TtlCache;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Scheduled timetable of a line at a stop area for a day, from the GTFS. Cached 6 h (the GTFS changes twice a day).
 */
@Service
public class TimetableService {

    /** Destinations named in a direction's name */
    private static final int NAMED_DESTINATIONS = 3;

    private final NetworkService networkService;

    private final NetworkRepository networkRepository;

    private final TtlCache<Key, Optional<KeyedTimetable>> cache = new TtlCache<>(Duration.ofHours(6), 2000);

    /** A new GTFS replaced the previous one */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        cache.invalidateAll();
    }

    public TimetableService(NetworkService networkService, NetworkRepository networkRepository) {
        this.networkService = networkService;
        this.networkRepository = networkRepository;
    }

    private record Key(String stopAreaId, String lineId, LocalDate date) {
    }

    /**
     * A timetable and the key of each of its directions, the same from one day to the next: the index of the line's
     * direction, else 100 + the GTFS direction id
     */
    public record KeyedTimetable(Timetable timetable, List<Integer> directionKeys) {
    }

    /**
     * @return empty when the stop area or the line is unknown
     */
    public Optional<Timetable> getTimetable(String stopAreaId, String lineId, LocalDate date) {
        return getKeyedTimetable(stopAreaId, lineId, date).map(KeyedTimetable::timetable);
    }

    /**
     * The same over the service day [date], as the service hours cut it ({@link ServiceDay}): from its first departure to
     * its last one of the night, those of the next day's timetable included, the end of the night before left out. A
     * service that doesn't stop at night goes on to 3:00.
     */
    public Optional<Timetable> getServiceDayTimetable(String stopAreaId, String lineId, LocalDate date) {
        LocalDate nextDate = date.plusDays(1);
        Optional<KeyedTimetable> nextDay = getKeyedTimetable(stopAreaId, lineId, nextDate);
        return getKeyedTimetable(stopAreaId, lineId, date).map(day -> {
            List<TimetableDirection> directions = new ArrayList<>();
            byDirection(date, Optional.of(day), nextDay).values().forEach(departures -> {
                ServiceDay service = ServiceDay.of(date, departures.stream().map(departure -> departure.entry().time()).toList());
                Instant turn = ParisTime.ofServiceDay(nextDate, ServiceDay.TURN);
                List<TimetableEntry> entries = departures.stream()
                    .filter(departure -> service.holds(departure.entry().time()))
                    .filter(departure -> !service.endless() || departure.day().equals(date) || departure.entry().time().isBefore(turn))
                    .map(DayEntry::entry)
                    .sorted(Comparator.comparing(TimetableEntry::time))
                    .toList();
                if (!entries.isEmpty()) {
                    directions.add(new TimetableDirection(name(entries.stream().map(TimetableEntry::destination).toList()), entries));
                }
            });
            return new Timetable(day.timetable().stop(), day.timetable().line(), date, directions);
        });
    }

    /** A departure and the GTFS day it is of */
    record DayEntry(LocalDate day, TimetableEntry entry) {
    }

    /** Departures of the timetables of the GTFS days [date] and the day after per direction key, a train of both once */
    static Map<Integer, List<DayEntry>> byDirection(LocalDate date, Optional<KeyedTimetable> day, Optional<KeyedTimetable> nextDay) {
        Map<Integer, List<DayEntry>> byKey = new TreeMap<>();
        for (Optional<KeyedTimetable> timetable : List.of(day, nextDay)) {
            LocalDate gtfsDay = timetable == day ? date : date.plusDays(1);
            timetable.ifPresent(keyed -> {
                for (int i = 0; i < keyed.directionKeys().size(); i++) {
                    List<DayEntry> entries = byKey.computeIfAbsent(keyed.directionKeys().get(i), k -> new ArrayList<>());
                    keyed.timetable().directions().get(i).departures().forEach(entry -> entries.add(new DayEntry(gtfsDay, entry)));
                }
            });
        }
        byKey.replaceAll((key, entries) -> ServiceDay.onceAcrossDays(entries, DayEntry::day,
            departure -> List.of(departure.entry().time(), departure.entry().destination())));
        return byKey;
    }

    /**
     * {@link #getTimetable} with the key of each direction, to tell the same direction on two days
     */
    public Optional<KeyedTimetable> getKeyedTimetable(String stopAreaId, String lineId, LocalDate date) {
        return cache.get(new Key(stopAreaId, lineId, date),
            key -> load(key, networkRepository.findTimetable(key.stopAreaId(), IDFMRoute.toRouteId(key.lineId()), key.date())));
    }

    /**
     * {@link #getKeyedTimetable} of each of the lines over {@code days} service days from {@code date}, read at once
     *
     * @return per line, its timetable of each day
     */
    public Map<String, List<Optional<KeyedTimetable>>> getKeyedTimetables(String stopAreaId, List<String> lineIds, LocalDate date, int days) {
        Map<Key, List<TimetableRow>> rows = networkRepository.findTimetables(stopAreaId, date, days).stream()
            .collect(Collectors.groupingBy(row -> new Key(stopAreaId, IDFMRoute.toLineId(row.routeId()), row.date()),
                Collectors.mapping(StopTimetableRow::row, Collectors.toList())));
        Map<String, List<Optional<KeyedTimetable>>> timetables = new LinkedHashMap<>();
        for (String lineId : lineIds) {
            timetables.put(lineId, date.datesUntil(date.plusDays(days))
                .map(day -> cache.get(new Key(stopAreaId, lineId, day), key -> load(key, rows.getOrDefault(key, List.of()))))
                .toList());
        }
        return timetables;
    }

    private Optional<KeyedTimetable> load(Key key, List<TimetableRow> departures) {
        Optional<StopAreaSummary> stop = networkService.getStopAreaSummary(key.stopAreaId());
        Optional<LineSummary> line = networkService.getLine(key.lineId());
        if (stop.isEmpty() || line.isEmpty()) {
            return Optional.empty();
        }

        // Per direction of the line (where the trip's last stop is after this one; GTFS direction ids are unreliable),
        // else per GTFS direction. Trips ending here are arrivals, not departures.
        Map<String, Integer> directionOf = directionsOfTermini(key);
        Map<Integer, List<TimetableRow>> byDirection = new TreeMap<>();
        // The GTFS sometimes lists a train under several calendars active the same day: once per time and destination
        // (two trains may still leave the same minute, e.g. a direct one and a stopping one)
        Set<String> seen = new HashSet<>();
        for (TimetableRow row : departures) {
            if (!key.stopAreaId().equals(row.terminusId()) && seen.add(row.departureSeconds() + "|" + row.terminusId())) {
                int direction = Optional.ofNullable(directionOf.get(row.terminusId()))
                    .orElse(100 + Optional.ofNullable(row.directionId()).map(Short::intValue).orElse(0));
                byDirection.computeIfAbsent(direction, d -> new ArrayList<>()).add(row);
            }
        }

        List<TimetableDirection> directions = byDirection.values().stream()
            .map(rows -> new TimetableDirection(name(rows.stream().map(TimetableRow::terminus).toList()), rows.stream()
                .map(row -> new TimetableEntry(ParisTime.ofServiceDay(key.date(), row.departureSeconds()), row.terminus(),
                    DepartureService.isMission(row.headsign()) ? row.headsign() : null))
                .toList()))
            .toList();
        return Optional.of(new KeyedTimetable(new Timetable(stop.get(), line.get(), key.date(), directions), List.copyOf(byDirection.keySet())));
    }

    /** Index of the line's direction serving each stop after this one */
    private Map<String, Integer> directionsOfTermini(Key key) {
        Map<String, Integer> directions = new java.util.HashMap<>();
        networkService.getLineDetail(key.lineId()).ifPresent(detail -> {
            for (int d = 0; d < detail.directions().size(); d++) {
                for (var branch : detail.directions().get(d).branches()) {
                    List<String> ids = branch.stops().stream().map(stop -> stop.id()).toList();
                    int here = ids.indexOf(key.stopAreaId());
                    if (here >= 0) {
                        for (String id : ids.subList(here + 1, ids.size())) {
                            directions.putIfAbsent(id, d);
                        }
                    }
                }
            }
        });
        return directions;
    }

    /** Most served destinations first */
    private static String name(List<String> destinations) {
        Map<String, Long> counts = destinations.stream()
            .collect(Collectors.groupingBy(destination -> destination, LinkedHashMap::new, Collectors.counting()));
        return counts.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .limit(NAMED_DESTINATIONS)
            .map(Map.Entry::getKey)
            .collect(Collectors.joining(" / "));
    }
}
