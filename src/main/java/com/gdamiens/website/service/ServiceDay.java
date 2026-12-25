package com.gdamiens.website.service;

import com.gdamiens.website.utils.ParisTime;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The departures of a service day (of a direction at a stop, of a line between two stops) among those of the two GTFS
 * days holding them, which overlap: a train leaving at 0:20 is often on the next day's timetable, though it ends this
 * evening's service, and a night bus leaving from 0:30 to 5:30 is there too. The service day runs from the end of a break
 * (without departures) ending between 3:00 and 3:00 the next day to the start of such a break ending in the following
 * 24 hours: the one over 3:00, the night's, else the longest one (a night bus's). A break is 2 hours at least and half
 * the longest one seen: the tail of the night before is no service day of its own. Without any, the service doesn't stop
 * at night: its day starts at 3:00.
 *
 * @param departures in time order, empty without service that day
 * @param endless    the service doesn't stop the night after either (a metro on New Year's Eve): the departures go on to
 *                   the end of the next GTFS day, none being the last one of the night
 */
record ServiceDay(List<Instant> departures, boolean endless) {

    /** Time of the service day at which the next one starts, as {@code MobilityController.serviceDay} */
    static final int TURN = 3 * 3600;

    /** Shortest break between two service days of a direction */
    private static final Duration MIN_BREAK = Duration.ofHours(2);

    /**
     * @param departures departures of the GTFS days [date] and [date] + 1
     */
    static ServiceDay of(LocalDate date, Collection<Instant> departures) {
        List<Instant> sorted = departures.stream().distinct().sorted().toList();
        int n = sorted.size();
        if (n == 0) {
            return new ServiceDay(List.of(), false);
        }
        Instant dayStart = ParisTime.ofServiceDay(date, TURN);
        Instant nextDayStart = ParisTime.ofServiceDay(date.plusDays(1), TURN);
        Instant followingDayStart = ParisTime.ofServiceDay(date.plusDays(2), TURN);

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

        int start = nightBreak(lengths, ends, 0, n - 1, dayStart, nextDayStart, least);
        if (start < 0) {
            start = startWithoutBreak(sorted, date, least);
        }
        if (start < 0) {
            return new ServiceDay(List.of(), false);
        }
        int end = nightBreak(lengths, ends, start + 1, n, nextDayStart, followingDayStart, least);
        return new ServiceDay(sorted.subList(start, end < 0 ? n : end), end < 0);
    }

    /** [departure], of one of the two GTFS days, is one of the day's */
    boolean holds(Instant departure) {
        return !departures.isEmpty() && !departure.isBefore(departures.getFirst()) && !departure.isAfter(departures.getLast());
    }

    /**
     * [rows] of GTFS days next to each other without the vehicles listed on two of them (0:20 is also the day before's
     * 24:20): the earlier day's is kept. Two rows of one day are never compared.
     *
     * @param vehicle what tells a row's vehicle: its time as an instant, where it goes…
     */
    static <T> List<T> onceAcrossDays(List<T> rows, Function<T, LocalDate> day, Function<T, ?> vehicle) {
        Map<Object, LocalDate> firstDays = new HashMap<>();
        rows.forEach(row -> firstDays.merge(vehicle.apply(row), day.apply(row), (a, b) -> b.isBefore(a) ? b : a));
        return rows.stream().filter(row -> firstDays.get(vehicle.apply(row)).equals(day.apply(row))).toList();
    }

    /**
     * Index of the break at least [least] long among [from, to] ending within [after, before): the one that [after] is in,
     * else the longest one; -1 without
     */
    private static int nightBreak(long[] lengths, Instant[] ends, int from, int to, Instant after, Instant before, long least) {
        int best = -1;
        for (int i = from; i <= to; i++) {
            if (!ends[i].isBefore(after) && ends[i].isBefore(before) && lengths[i] >= least) {
                if (lengths[i] >= Duration.between(after, ends[i]).toSeconds()) {
                    return i;
                }
                if (best < 0 || lengths[i] > lengths[best]) {
                    best = i;
                }
            }
        }
        return best;
    }

    /**
     * Index of the first departure of a day whose service never stopped the night before, when it goes on until the next
     * one; -1 when it was only the end of the night before's (a night bus's last ones, until 6:14)
     */
    private static int startWithoutBreak(List<Instant> sorted, LocalDate date, long least) {
        Instant dayStart = ParisTime.ofServiceDay(date, TURN);
        Instant midnight = ParisTime.ofServiceDay(date.plusDays(1), 0);
        int start = -1;
        Instant last = null;
        for (int i = 0; i < sorted.size() && sorted.get(i).isBefore(midnight); i++) {
            last = sorted.get(i);
            if (start < 0 && !last.isBefore(dayStart)) {
                start = i;
            }
        }
        return start < 0 || Duration.between(last, midnight).toSeconds() >= least ? -1 : start;
    }
}
