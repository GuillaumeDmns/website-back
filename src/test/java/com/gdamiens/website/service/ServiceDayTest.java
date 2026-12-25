package com.gdamiens.website.service;

import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceDayTest {

    @Test
    void endsTheEveningWithTheTrainsOfTheNextDaysTimetableLeavingAfterMidnight() {
        // Line L at Bécon, Sunday 6 December 2026: the GTFS day starts with Saturday night's last trains (0:07 to 0:53)
        // and ends with some of Sunday night's (24:06 to 24:24); Monday's starts with Sunday night's others (0:07 to 0:53)
        LocalDate sunday = LocalDate.of(2026, 12, 6);
        List<Instant> departures = new ArrayList<>();
        for (LocalDate day : List.of(sunday, sunday.plusDays(1))) {
            IntStream.iterate(7 * 60, s -> s <= 53 * 60, s -> s + 15 * 60).forEach(s -> departures.add(ParisTime.ofServiceDay(day, s)));
            IntStream.iterate(5 * 3600 + 20 * 60, s -> s <= 24 * 3600 + 24 * 60, s -> s + 15 * 60)
                .forEach(s -> departures.add(ParisTime.ofServiceDay(day, s)));
        }

        List<Instant> day = ServiceDay.of(sunday, departures).departures();

        // From Sunday 5:20 to Monday 0:52, not from Sunday 0:07 to Monday 0:24
        assertThat(day.getFirst()).isEqualTo(Instant.parse("2026-12-06T04:20:00Z"));
        assertThat(day.getLast()).isEqualTo(Instant.parse("2026-12-06T23:52:00Z"));
        assertThat(day).doesNotHaveDuplicates().isSorted();
    }

    @Test
    void givesANightBusTheNightAfterItsServiceDay() {
        // N52 at Place de Belgique: every 20 min from 0:14 to 6:14 each GTFS day, and one at 23:34
        LocalDate sunday = LocalDate.of(2026, 12, 6);
        List<Instant> departures = new ArrayList<>();
        for (LocalDate day : List.of(sunday, sunday.plusDays(1))) {
            IntStream.iterate(14 * 60, s -> s <= 6 * 3600 + 14 * 60, s -> s + 20 * 60).forEach(s -> departures.add(ParisTime.ofServiceDay(day, s)));
            departures.add(ParisTime.ofServiceDay(day, 23 * 3600 + 34 * 60));
        }

        List<Instant> night = ServiceDay.of(sunday, departures).departures();

        // Sunday 23:34 to Monday 6:14, not the end of Saturday night
        assertThat(night.getFirst()).isEqualTo(Instant.parse("2026-12-06T22:34:00Z"));
        assertThat(night.getLast()).isEqualTo(Instant.parse("2026-12-07T05:14:00Z"));
        assertThat(night).hasSize(20);

        // The next day's timetable lost (no night service): Saturday night's end is no service of Sunday's
        List<Instant> lastNight = departures.stream().filter(departure -> departure.isBefore(Instant.parse("2026-12-06T12:00:00Z"))).toList();
        assertThat(ServiceDay.of(sunday, lastNight).departures()).isEmpty();
        // ... but Saturday's
        assertThat(ServiceDay.of(sunday.minusDays(1), lastNight).departures()).hasSize(19);
    }

    @Test
    void leavesADepartureAfterMidnightToTheEveningBefore() {
        // A replacement bus leaving once, Friday 0:25: Thursday night's, not Friday's
        LocalDate friday = LocalDate.of(2026, 12, 5);
        List<Instant> once = List.of(ParisTime.ofServiceDay(friday, 25 * 60));

        assertThat(ServiceDay.of(friday, once).departures()).isEmpty();
        assertThat(ServiceDay.of(friday.minusDays(1), once).departures()).containsExactlyElementsOf(once);
        // A line running on weekdays only: nothing on Sunday from Monday's timetable
        LocalDate sunday = LocalDate.of(2026, 12, 6);
        assertThat(ServiceDay.of(sunday, List.of(ParisTime.ofServiceDay(sunday.plusDays(1), 6 * 3600))).departures()).isEmpty();
        assertThat(ServiceDay.of(sunday, List.of()).departures()).isEmpty();
    }

    @Test
    void goesOnThroughANightWithoutBreak() {
        // Friday 1 January 2027, a train line running all New Year's night, hourly, on the calendar of the day it leaves
        LocalDate eve = LocalDate.of(2026, 12, 31);
        LocalDate newYear = eve.plusDays(1);
        List<Instant> departures = new ArrayList<>();
        every(departures, eve, 5 * 3600 + 1800, 23 * 3600 + 1800, 1800);
        every(departures, newYear, 1200, 5 * 3600 + 1200, 3600);
        every(departures, newYear, 5 * 3600 + 1800, 23 * 3600 + 1800, 1800);

        // No last train that night
        ServiceDay day = ServiceDay.of(eve, departures);
        assertThat(day.endless()).isTrue();
        assertThat(day.departures().getFirst()).isEqualTo(ParisTime.ofServiceDay(eve, 5 * 3600 + 1800));
        assertThat(day.departures().getLast()).isEqualTo(ParisTime.ofServiceDay(newYear, 23 * 3600 + 1800));

        // New Year's Day starts without a break before it, at 3:00, and stops at night
        List<Instant> next = new ArrayList<>(departures.stream().filter(departure -> !departure.isBefore(ParisTime.ofServiceDay(newYear, 0))).toList());
        next.add(ParisTime.ofServiceDay(newYear.plusDays(1), 49 * 60));
        every(next, newYear.plusDays(1), 5 * 3600 + 1800, 23 * 3600 + 1800, 1800);
        ServiceDay after = ServiceDay.of(newYear, next);
        assertThat(after.endless()).isFalse();
        assertThat(after.departures().getFirst()).isEqualTo(ParisTime.ofServiceDay(newYear, 3 * 3600 + 1200));
        assertThat(after.departures().getLast()).isEqualTo(ParisTime.ofServiceDay(newYear, 24 * 3600 + 49 * 60));
    }

    @Test
    void breaksAtNightEvenWhenTheMiddayBreakIsLonger() {
        // A bus of the morning and evening peaks: nothing from 9:00 to 19:00, then until 0:20, on the next day's calendar
        LocalDate day = LocalDate.of(2026, 12, 8);
        List<Instant> departures = new ArrayList<>();
        for (LocalDate gtfsDay : List.of(day, day.plusDays(1))) {
            departures.add(ParisTime.ofServiceDay(gtfsDay, 20 * 60));
            every(departures, gtfsDay, 6 * 3600, 9 * 3600, 1800);
            every(departures, gtfsDay, 19 * 3600, 23 * 3600 + 1800, 1800);
        }

        ServiceDay service = ServiceDay.of(day, departures);

        assertThat(service.departures().getFirst()).isEqualTo(ParisTime.ofServiceDay(day, 6 * 3600));
        assertThat(service.departures().getLast()).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 20 * 60));
        assertThat(service.holds(ParisTime.ofServiceDay(day, 9 * 3600))).isTrue();
        assertThat(service.holds(ParisTime.ofServiceDay(day, 20 * 60))).isFalse();
        assertThat(service.holds(ParisTime.ofServiceDay(day, 30 * 3600))).isFalse();
    }

    private static void every(List<Instant> departures, LocalDate gtfsDay, int first, int last, int headway) {
        IntStream.iterate(first, s -> s <= last, s -> s + headway).forEach(s -> departures.add(ParisTime.ofServiceDay(gtfsDay, s)));
    }

    @Test
    void listsOnceAVehicleOfTwoCalendars() {
        record Row(LocalDate day, int seconds, String to) {
        }
        LocalDate day = LocalDate.of(2026, 12, 4);
        LocalDate next = day.plusDays(1);
        Row late = new Row(day, 24 * 3600 + 20 * 60, "Gabriel Péri");
        Row elsewhere = new Row(next, 20 * 60, "Pont de Levallois");
        Row later = new Row(next, 49 * 60, "Gabriel Péri");

        assertThat(ServiceDay.onceAcrossDays(List.of(new Row(next, 20 * 60, "Gabriel Péri"), late, elsewhere, later, later), Row::day,
            row -> List.of(row.to(), ParisTime.ofServiceDay(row.day(), row.seconds()))))
            // Two rows of one day are two vehicles
            .containsExactly(late, elsewhere, later, later);
    }
}
