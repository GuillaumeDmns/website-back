package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.DayPeriod;
import com.gdamiens.website.controller.object.v2.Frequency;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.ServiceDirection;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository.TripCallRow;
import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceHoursServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 10, 14);

    @Test
    void tellsTheFirstAndLastDeparturesAndTheFrequencyPerPeriod() {
        List<Instant> departures = new ArrayList<>();
        // Every 10 min from 5:30, every 4 min in the morning peak, every 10 min again, a last one at 0:40
        IntStream.iterate(5 * 3600 + 1800, s -> s < 7 * 3600, s -> s + 600).forEach(s -> departures.add(at(s)));
        IntStream.iterate(7 * 3600, s -> s < 10 * 3600, s -> s + 240).forEach(s -> departures.add(at(s)));
        IntStream.iterate(10 * 3600, s -> s <= 23 * 3600, s -> s + 600).forEach(s -> departures.add(at(s)));
        departures.add(at(24 * 3600 + 2400));

        ServiceHoursService.Summary summary = ServiceHoursService.summarize(DAY, departures).orElseThrow();

        assertThat(summary.first()).isEqualTo(Instant.parse("2026-10-14T03:30:00Z"));
        // After midnight, on the same service day
        assertThat(summary.last()).isEqualTo(Instant.parse("2026-10-14T22:40:00Z"));
        assertThat(summary.frequencies()).extracting(Frequency::period).containsExactly(DayPeriod.EARLY_MORNING, DayPeriod.MORNING_PEAK,
            DayPeriod.DAYTIME, DayPeriod.EVENING_PEAK, DayPeriod.EVENING, DayPeriod.NIGHT);

        Frequency early = summary.frequencies().getFirst();
        // From the first departure to the period's end
        assertThat(early.start()).isEqualTo(summary.first());
        assertThat(early.end()).isEqualTo(Instant.parse("2026-10-14T05:00:00Z"));
        assertThat(early.departures()).isEqualTo(9);
        assertThat(early.minMinutes()).isEqualTo(10);
        assertThat(early.maxMinutes()).isEqualTo(10);

        Frequency peak = summary.frequencies().get(1);
        assertThat(peak.start()).isEqualTo(Instant.parse("2026-10-14T05:00:00Z"));
        assertThat(peak.departures()).isEqualTo(45);
        assertThat(peak.minMinutes()).isEqualTo(4);
        assertThat(peak.maxMinutes()).isEqualTo(4);

        // The 100 min gap before the last departure is left out of the evening's usual range
        Frequency evening = summary.frequencies().get(4);
        assertThat(evening.minMinutes()).isEqualTo(10);
        assertThat(evening.maxMinutes()).isEqualTo(10);

        Frequency night = summary.frequencies().getLast();
        assertThat(night.departures()).isEqualTo(1);
        assertThat(night.minMinutes()).isNull();
        assertThat(night.end()).isEqualTo(summary.last());
    }

    @Test
    void givesTheUsualRangeOfIrregularGaps() {
        // 11:00, 11:06, 11:18, 11:26, 11:40, 11:41, 11:50: gaps of 6, 12, 8, 14, 1, 9 min
        List<Instant> departures = List.of(at(11, 0), at(11, 6), at(11, 18), at(11, 26), at(11, 40), at(11, 41), at(11, 50));

        Frequency daytime = ServiceHoursService.summarize(DAY, departures).orElseThrow().frequencies().getFirst();

        assertThat(daytime.period()).isEqualTo(DayPeriod.DAYTIME);
        assertThat(daytime.minMinutes()).isEqualTo(6);
        assertThat(daytime.maxMinutes()).isEqualTo(12);
        // Two departures the same minute (two branches) are one wait
        assertThat(ServiceHoursService.summarize(DAY, List.of(at(12, 0), at(12, 0), at(12, 15))).orElseThrow()
            .frequencies().getFirst().minMinutes()).isEqualTo(15);
    }

    @Test
    void hasNothingToTellWithoutDepartures() {
        assertThat(ServiceHoursService.summarize(DAY, List.of())).isEmpty();
    }

    @Test
    void countsEachDirectionAtItsBusiestStop() {
        // A → B → C → D one way, with short trips C → D; D → C → B → A the other way
        LineDetail detail = new LineDetail(new LineSummary("C1", "1", "Ligne 1", TransportMode.METRO, null, null), List.of(
            new LineDirection(0, List.of(new LineBranch("D", 10, stops("A", "B", "C", "D"), List.of()))),
            new LineDirection(1, List.of(new LineBranch("A", 10, stops("D", "C", "B", "A"), List.of())))));
        List<TripCallRow> calls = new ArrayList<>();
        trip(calls, "east-1", 6 * 3600, "A", "B", "C", "D");
        trip(calls, "east-2", 6 * 3600 + 600, "A", "B", "C", "D");
        trip(calls, "short-1", 6 * 3600 + 300, "C", "D");
        trip(calls, "short-2", 6 * 3600 + 900, "C", "D");
        // The same train under a second calendar
        trip(calls, "east-2-bis", 6 * 3600 + 600, "A", "B", "C", "D");
        trip(calls, "west-1", 7 * 3600, "D", "C", "B", "A");

        List<ServiceDirection> directions = ServiceHoursService.directions(detail, calls, List.of(), DAY);

        assertThat(directions).hasSize(2);
        ServiceDirection east = directions.getFirst();
        assertThat(east.name()).isEqualTo("D");
        assertThat(east.direction()).isZero();
        // C sees the most trips
        assertThat(east.at().id()).isEqualTo("C");
        assertThat(east.first()).isEqualTo(ParisTime.ofServiceDay(DAY, 6 * 3600 + 120));
        assertThat(east.last()).isEqualTo(ParisTime.ofServiceDay(DAY, 6 * 3600 + 900));
        assertThat(east.frequencies().getFirst().departures()).isEqualTo(4);
        assertThat(east.frequencies().getFirst().minMinutes()).isEqualTo(3);

        // Every stop sees the one trip: its first one
        ServiceDirection west = directions.get(1);
        assertThat(west.at().id()).isEqualTo("D");
        assertThat(west.first()).isEqualTo(ParisTime.ofServiceDay(DAY, 7 * 3600));
    }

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

        List<Instant> day = ServiceHoursService.serviceDayDepartures(sunday, departures);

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

        List<Instant> night = ServiceHoursService.serviceDayDepartures(sunday, departures);

        // Sunday 23:34 to Monday 6:14, not the end of Saturday night
        assertThat(night.getFirst()).isEqualTo(Instant.parse("2026-12-06T22:34:00Z"));
        assertThat(night.getLast()).isEqualTo(Instant.parse("2026-12-07T05:14:00Z"));
        assertThat(night).hasSize(20);

        // The next day's timetable lost (no night service): Saturday night's end is no service of Sunday's
        List<Instant> lastNight = departures.stream().filter(departure -> departure.isBefore(Instant.parse("2026-12-06T12:00:00Z"))).toList();
        assertThat(ServiceHoursService.serviceDayDepartures(sunday, lastNight)).isEmpty();
        // ... but Saturday's
        assertThat(ServiceHoursService.serviceDayDepartures(sunday.minusDays(1), lastNight)).hasSize(19);
    }

    @Test
    void neverStartsTheDayAfterItsLastDeparture() {
        // Bus 178 at Faubourg de l'Arche: 6:00 to 0:13, the GTFS day starting with the night before's 0:02 to 0:32
        LocalDate day = LocalDate.of(2026, 12, 5);
        List<Instant> departures = new ArrayList<>();
        for (LocalDate gtfsDay : List.of(day, day.plusDays(1))) {
            List.of(2 * 60, 17 * 60, 32 * 60).forEach(s -> departures.add(ParisTime.ofServiceDay(gtfsDay, s)));
            IntStream.iterate(6 * 3600, s -> s <= 24 * 3600 + 13 * 60, s -> s + 13 * 60).forEach(s -> departures.add(ParisTime.ofServiceDay(gtfsDay, s)));
        }

        ServiceHoursService.Summary summary = ServiceHoursService.summarize(day, ServiceHoursService.serviceDayDepartures(day, departures)).orElseThrow();

        assertThat(summary.first()).isEqualTo(ParisTime.ofServiceDay(day, 6 * 3600));
        // 0:32 the next night, after the 0:13 ending the GTFS day
        assertThat(summary.last()).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 32 * 60));
        assertThat(summary.first()).isBefore(summary.last());
    }

    @Test
    void leavesADepartureAfterMidnightToTheEveningBefore() {
        // A replacement bus leaving once, Friday 0:25: Thursday night's, not Friday's
        LocalDate friday = LocalDate.of(2026, 12, 5);
        List<Instant> once = List.of(ParisTime.ofServiceDay(friday, 25 * 60));

        assertThat(ServiceHoursService.serviceDayDepartures(friday, once)).isEmpty();
        assertThat(ServiceHoursService.serviceDayDepartures(friday.minusDays(1), once)).containsExactlyElementsOf(once);
        // A line running on weekdays only: nothing on Sunday from Monday's timetable
        LocalDate sunday = LocalDate.of(2026, 12, 6);
        assertThat(ServiceHoursService.serviceDayDepartures(sunday, List.of(ParisTime.ofServiceDay(sunday.plusDays(1), 6 * 3600)))).isEmpty();
        assertThat(ServiceHoursService.serviceDayDepartures(sunday, List.of())).isEmpty();
    }

    @Test
    void tellsAFrequencyOnlyWhereItsDeparturesRun() {
        // Every 20 min from 6:00 to 21:00, then a last one at 23:34 and every 20 min again after midnight
        List<Instant> departures = new ArrayList<>();
        IntStream.iterate(6 * 3600, s -> s <= 21 * 3600, s -> s + 1200).forEach(s -> departures.add(at(s)));
        departures.add(at(23 * 3600 + 34 * 60));
        IntStream.iterate(24 * 3600 + 14 * 60, s -> s <= 26 * 3600, s -> s + 1200).forEach(s -> departures.add(at(s)));

        List<Frequency> frequencies = ServiceHoursService.summarize(DAY, departures).orElseThrow().frequencies();

        Frequency evening = frequencies.get(4);
        assertThat(evening.period()).isEqualTo(DayPeriod.EVENING);
        // 20:00 to 21:00, then 23:34: not "every 20 min" at 22:52, 42 min before the next one
        assertThat(evening.start()).isEqualTo(at(20 * 3600));
        assertThat(evening.end()).isEqualTo(at(21 * 3600));
        assertThat(evening.minMinutes()).isEqualTo(20);
        assertThat(evening.maxMinutes()).isEqualTo(20);
        // Continuous with the evening peak's departures
        assertThat(frequencies.get(3).end()).isEqualTo(evening.start());
        // The last one of the evening on its own, 40 min before the night's first
        Frequency late = frequencies.get(5);
        assertThat(late.period()).isEqualTo(DayPeriod.EVENING);
        assertThat(late.start()).isEqualTo(at(23 * 3600 + 34 * 60));
        assertThat(late.departures()).isEqualTo(1);
        assertThat(frequencies.getLast().period()).isEqualTo(DayPeriod.NIGHT);
    }

    private static Instant at(int seconds) {
        return ParisTime.ofServiceDay(DAY, seconds);
    }

    private static Instant at(int hour, int minute) {
        return at(hour * 3600 + minute * 60);
    }

    private static List<StopRef> stops(String... ids) {
        return java.util.Arrays.stream(ids).map(id -> new StopRef(id, id, 48.85, 2.35)).toList();
    }

    /** Calls 60 s apart from [start], no boarding at the last stop */
    private static void trip(List<TripCallRow> calls, String id, int start, String... stops) {
        for (int i = 0; i < stops.length; i++) {
            calls.add(new TripCallRow(id, stops[i], start + 60 * i, i < stops.length - 1));
        }
    }
}
