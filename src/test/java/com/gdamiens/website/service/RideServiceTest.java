package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.Departure;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDepartures;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.Ride;
import com.gdamiens.website.controller.object.v2.RideSpan;
import com.gdamiens.website.controller.object.v2.StopDepartures;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledRideRow;
import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class RideServiceTest {

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "Gare de Lyon, Paris Gare de Lyon, true",
        "Marne-la-Vallée Chessy, Marne la Vallee - Chessy, true",
        "Gare du Nord, Nord, true",
        "Saint-Germain-en-Laye, Boissy-Saint-Léger, false",
        "Gare de Lyon, Gare du Nord, false",
        "null, Nation, false",
        "Gare, Paris, false",
    })
    void comparesDestinationNames(String a, String b, boolean same) {
        assertThat(RideService.sameName(a, b)).isEqualTo(same);
    }

    @Test
    void findsAStopAreaServedAtTwoStopsInARow() {
        // Like the bus 341 around Péreire: two stops of the stop area, one after the other
        LineDetail line = new LineDetail(null, List.of(new LineDirection(0, List.of(new LineBranch("Charles de Gaulle - Étoile", 10, List.of(
            stop("IDFM:71453"), stop("IDFM:71453"), stop("IDFM:71470"), stop("IDFM:71347"), stop("IDFM:71347")), List.of())))));

        assertThat(RideService.servesTwiceInARow(line, "IDFM:71453")).isTrue();
        assertThat(RideService.servesTwiceInARow(line, "IDFM:71347")).isTrue();
        assertThat(RideService.servesTwiceInARow(line, "IDFM:71470")).isFalse();
        assertThat(RideService.servesTwiceInARow(null, "IDFM:71453")).isFalse();
    }

    @Test
    void keepsEachVehicleOnceAtTwoStopsInARow() {
        Instant now = Instant.parse("2026-11-03T12:00:00Z");
        // Each bus a minute later at the second stop; buses every 15 min
        List<Departure> buses = List.of(departure(now, null), departure(now.plusSeconds(60), null), departure(now.plusSeconds(900), null),
            departure(now.plusSeconds(960), null));

        assertThat(RideService.onceEach(buses)).extracting(Departure::time).containsExactly(now, now.plusSeconds(900));
        // Two numbered trains are two trains, however close
        List<Departure> trains = List.of(departure(now, "154101"), departure(now.plusSeconds(120), "154103"));
        assertThat(RideService.onceEach(trains)).hasSize(2);
        // Further than a stop away: another vehicle
        assertThat(RideService.onceEach(List.of(departure(now, null), departure(now.plus(Duration.ofMinutes(4)), null)))).hasSize(2);
    }

    @Test
    void findsTheQuaysNoRideLeavesFrom() {
        // The 412 at Marcel Maillard: boarded on its way back (12274), its way out (12273) only a detour to Théâtre - Mairie
        List<String> maillard = List.of("IDFM:12273", "IDFM:12274");
        List<ScheduledRideRow> rows = List.of(row("IDFM:12273", true), row("IDFM:12274", false), row("IDFM:12273", true));
        assertThat(RideService.otherQuays(rows, maillard)).containsExactly("IDFM:12273");
        // To Châtenay, only the way out
        assertThat(RideService.otherQuays(List.of(row("IDFM:12273", false)), maillard)).containsExactly("IDFM:12274");
        // A quay that some trips leave from is one, whatever the others do (a short trip starting there)
        assertThat(RideService.otherQuays(List.of(row("IDFM:12273", true), row("IDFM:12273", false), row("IDFM:12274", false)), maillard)).isEmpty();
        // No ride known: no quay left out
        assertThat(RideService.otherQuays(List.of(), maillard)).isEmpty();
        assertThat(RideService.otherQuays(List.of(row("IDFM:12273", true)), maillard)).isEmpty();
    }

    @Test
    void keepsAScheduledDepartureUntilItsTimeWhenOnlyTheOtherWayHasRealTime() {
        // The RER B at La Croix de Berny on 1 January 2027: real time towards the south only, the 14:23:57 to Paris gone
        // from the list at 14:23:01
        LocalDate today = LocalDate.now(ParisTime.ZONE);
        Instant now = Instant.now();
        List<ScheduledRideRow> rows = IntStream.of(-90, -30, 30, 600)
            .map(seconds -> (int) Duration.between(ParisTime.ofServiceDay(today, 0), now.plusSeconds(seconds)).toSeconds())
            .boxed().map(ride(today)).toList();
        NetworkRepository repository = mock(NetworkRepository.class);
        when(repository.findScheduledRides(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(rows);
        NetworkService network = mock(NetworkService.class);
        when(network.getStopArea(any())).thenReturn(Optional.empty());
        when(network.getLineDetail(any())).thenReturn(Optional.empty());
        DepartureService departures = mock(DepartureService.class);
        when(departures.getDepartures(any(), any(), anyInt())).thenReturn(Optional.of(new StopDepartures(null, true,
            List.of(new LineDepartures(null, "Robinson", List.of(departure(now.plusSeconds(300), null)))))));
        when(departures.freshFor(anyString())).thenReturn(Optional.empty());

        List<Ride> rides = new RideService(departures, network, repository).getRides("C01743", "IDFM:1", "IDFM:2", null, 8);

        // The one gone over a minute ago left out, the ones just gone, about to leave and to come kept
        assertThat(rides).extracting(ride -> ride.departure().time())
            .containsExactlyElementsOf(rows.stream().skip(1).map(row -> ParisTime.ofServiceDay(today, row.departureSeconds())).toList());
    }

    @Test
    void endsTheNightWithTheTrainsOfTheNextDaysCalendar() {
        // The L from Bécon to Saint-Lazare: each GTFS day starts with the night before's last trains (0:20, 0:49)
        NetworkRepository repository = mock(NetworkRepository.class);
        LocalDate day = LocalDate.of(2026, 12, 4);
        for (LocalDate gtfsDay = day.minusDays(1); gtfsDay.isBefore(day.plusDays(3)); gtfsDay = gtfsDay.plusDays(1)) {
            List<ScheduledRideRow> rows = Stream.concat(Stream.of(20 * 60, 49 * 60), IntStream.iterate(5 * 3600 + 1200, s -> s <= 23 * 3600 + 3000, s -> s + 1800)
                .boxed()).map(ride(gtfsDay)).toList();
            when(repository.findRidesOfDay("IDFM:C01740", "IDFM:72124", "IDFM:71370", gtfsDay)).thenReturn(rows);
        }
        RideService service = new RideService(null, null, repository);

        for (int now : List.of(22 * 3600, 24 * 3600 + 5 * 60, 24 * 3600 + 25 * 60)) {
            RideSpan span = service.getSpan("C01740", "IDFM:72124", "IDFM:71370", ParisTime.ofServiceDay(day, now));

            assertThat(span.first().departure()).isEqualTo(ParisTime.ofServiceDay(day, 5 * 3600 + 1200));
            assertThat(span.last().departure()).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 49 * 60));
            assertThat(span.next().departure()).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 5 * 3600 + 1200));
        }
        // Two GTFS days read, once each: the evening's and the next one
        verify(repository).findRidesOfDay("IDFM:C01740", "IDFM:72124", "IDFM:71370", day);
        verify(repository).findRidesOfDay("IDFM:C01740", "IDFM:72124", "IDFM:71370", day.plusDays(1));
        verifyNoMoreInteractions(repository);
    }

    @Test
    void tellsTheLastMetroPastMidnightOfItsDaysCalendar() {
        // The metro: 5:30 to 24:45 on the day's own calendar, no service on Sunday then
        NetworkRepository repository = mock(NetworkRepository.class);
        LocalDate friday = LocalDate.of(2026, 12, 4);
        for (LocalDate gtfsDay : List.of(friday.minusDays(1), friday, friday.plusDays(1), friday.plusDays(3))) {
            List<ScheduledRideRow> rows = IntStream.iterate(5 * 3600 + 1800, s -> s <= 24 * 3600 + 2700, s -> s + 900).boxed().map(ride(gtfsDay)).toList();
            when(repository.findRidesOfDay("IDFM:C01371", "IDFM:71264", "IDFM:71673", gtfsDay)).thenReturn(rows);
        }
        RideService service = new RideService(null, null, repository);

        RideSpan night = service.getSpan("C01371", "IDFM:71264", "IDFM:71673", ParisTime.ofServiceDay(friday, 24 * 3600 + 600));
        assertThat(night.last().departure()).isEqualTo(ParisTime.ofServiceDay(friday, 24 * 3600 + 2700));
        assertThat(night.next().departure()).isEqualTo(ParisTime.ofServiceDay(friday.plusDays(1), 5 * 3600 + 1800));
        // Saturday night, the first metro is Monday's
        RideSpan saturday = service.getSpan("C01371", "IDFM:71264", "IDFM:71673", ParisTime.ofServiceDay(friday.plusDays(1), 23 * 3600));
        assertThat(saturday.last().departure()).isEqualTo(ParisTime.ofServiceDay(friday.plusDays(1), 24 * 3600 + 2700));
        assertThat(saturday.next().departure()).isEqualTo(ParisTime.ofServiceDay(friday.plusDays(3), 5 * 3600 + 1800));
        // On Sunday too
        RideSpan sunday = service.getSpan("C01371", "IDFM:71264", "IDFM:71673", ParisTime.ofServiceDay(friday.plusDays(2), 12 * 3600));
        assertThat(sunday.first().departure()).isEqualTo(ParisTime.ofServiceDay(friday.plusDays(3), 5 * 3600 + 1800));
        // Nowhere the line goes
        assertThat(service.getSpan("C01371", "IDFM:71264", "IDFM:1", Instant.parse("2026-12-04T12:00:00Z"))).isEqualTo(new RideSpan(null, null, null));
    }

    /** A 10 min ride of the GTFS day [day] leaving at each of its seconds */
    private static Function<Integer, ScheduledRideRow> ride(LocalDate day) {
        return seconds -> new ScheduledRideRow("Terminus", null, "Terminus", day, seconds, seconds + 600, "IDFM:1", false, List.of());
    }

    private static ScheduledRideRow row(String quayId, boolean detour) {
        return new ScheduledRideRow("Gare de la Croix de Berny", null, "Gare de la Croix de Berny", LocalDate.of(2026, 11, 26), 28_000, 28_240,
            quayId, detour, List.of());
    }

    private static StopRef stop(String id) {
        return new StopRef(id, "Stop " + id, 48.88, 2.29);
    }

    private static Departure departure(Instant time, String trainNumber) {
        return new Departure(time, null, true, null, null, null, null, trainNumber, null, null, null);
    }
}
