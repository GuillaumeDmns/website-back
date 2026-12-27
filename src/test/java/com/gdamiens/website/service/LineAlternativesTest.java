package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.JourneyOption;
import com.gdamiens.website.controller.object.v2.JourneyPoint;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LineAlternativesTest {

    private static final String SARTROUVILLE = "IDFM:64918";
    private static final String MAISONS_LAFFITTE = "IDFM:64919";
    private static final String POISSY = "IDFM:64883";

    private static final LineSummary RER_A = line("C01742", "A", TransportMode.RER);
    private static final LineSummary J = line("C01739", "J", TransportMode.TRANSILIEN);
    private static final LineSummary L = line("C01740", "L", TransportMode.TRANSILIEN);
    /** Serves both, much slower */
    private static final LineSummary TER = line("C01700", "TER", TransportMode.TER);
    /** Serves both, but from Poissy to Sartrouville only */
    private static final LineSummary BACKWARDS = line("C01701", "X", TransportMode.TRANSILIEN);
    /** Serves both, but not around the departure */
    private static final LineSummary MORNING_ONLY = line("C01702", "Y", TransportMode.TRANSILIEN);
    private static final LineSummary BUS = line("C02000", "262", TransportMode.BUS);
    private static final LineSummary NIGHT_BUS = line("C03000", "N152", TransportMode.NOCTILIEN);
    private static final LineSummary REPLACEMENT = new LineSummary("C01849", "A", "Remplacement RER A", TransportMode.BUS, "EB2132",
        "FFFFFF", true);

    /** 10:00 in Paris */
    private static final Instant DEPARTURE = Instant.parse("2026-12-16T09:00:00Z");

    @ParameterizedTest
    @CsvSource({
        "RER, TRANSILIEN, true",
        "RER, METRO, true",
        "TRAM, TER, true",
        "BUS, NOCTILIEN, true",
        "BUS, RER, false",
        "TRAM, BUS, false",
    })
    void groupsTrainsTogetherAndBusesTogether(TransportMode a, TransportMode b, boolean same) {
        assertThat(LineAlternatives.sameKind(a, b)).isEqualTo(same);
        assertThat(LineAlternatives.sameKind(b, a)).isEqualTo(same);
    }

    @Test
    void needsABranchServingTheBoardingStopThenTheAlightingOne() {
        LineDetail j = detail(J, branch(SARTROUVILLE, MAISONS_LAFFITTE, POISSY), branch(POISSY, MAISONS_LAFFITTE, SARTROUVILLE));
        LineDetail backwards = detail(BACKWARDS, branch(POISSY, SARTROUVILLE));
        // Two branches, one serving each stop area: none serves both
        LineDetail split = detail(L, branch(SARTROUVILLE, MAISONS_LAFFITTE), branch(MAISONS_LAFFITTE, POISSY));

        assertThat(LineAlternatives.servesInOrder(j, SARTROUVILLE, POISSY)).isTrue();
        assertThat(LineAlternatives.servesInOrder(j, POISSY, SARTROUVILLE)).isTrue();
        assertThat(LineAlternatives.servesInOrder(backwards, SARTROUVILLE, POISSY)).isFalse();
        assertThat(LineAlternatives.servesInOrder(split, SARTROUVILLE, POISSY)).isFalse();
    }

    @Test
    void takesTheMedianRideAroundTheDeparture() {
        List<ScheduledRide> rides = List.of(
            ride(DEPARTURE.minus(Duration.ofMinutes(50)), 30),
            ride(DEPARTURE.minus(Duration.ofMinutes(20)), 12),
            ride(DEPARTURE, 14),
            ride(DEPARTURE.plus(Duration.ofMinutes(20)), 13),
            ride(DEPARTURE.plus(Duration.ofMinutes(50)), 30));

        assertThat(LineAlternatives.usualRide(rides, DEPARTURE)).contains(Duration.ofMinutes(13));
        // Nothing around then: the line doesn't run then
        assertThat(LineAlternatives.usualRide(rides, DEPARTURE.plus(Duration.ofHours(3)))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        // Up to 5 min more for a short ride
        "600, 900, true",
        "600, 901, false",
        "240, 540, true",
        // 30 % more for a long one
        "1800, 2340, true",
        "1800, 2400, false",
        // Shorter, of course
        "900, 600, true",
    })
    void allowsAFewMinutesOrAThirdMore(long planned, long ride, boolean allowed) {
        assertThat(LineAlternatives.closeEnough(Duration.ofSeconds(planned), Duration.ofSeconds(ride))).isEqualTo(allowed);
    }

    @Test
    void leavesDatabaseConnectionsToTheOthersWhenManySearchesComeAtOnce() throws InterruptedException {
        NetworkService network = mock(NetworkService.class);
        RideService rides = mock(RideService.class);
        when(network.getStopAreaSummary(anyString())).thenAnswer(call -> Optional.of(stopArea(call.getArgument(0), List.of(RER_A, J))));
        AtomicInteger reading = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        AtomicInteger read = new AtomicInteger();
        // Nothing cached, as after a GTFS import: each read of the database takes its time
        when(network.getLineDetail(anyString())).thenAnswer(call -> read(reading, most, read,
            Optional.of(detail(J, IntStream.range(0, 20).mapToObj(i -> branch(SARTROUVILLE, "IDFM:9" + i)).toArray(LineBranch[]::new)))));
        when(rides.scheduledDay(anyString(), anyString(), anyString(), any())).thenAnswer(call -> read(reading, most, read, every(15, 13)));
        LineAlternatives alternatives = new LineAlternatives(network, rides);

        List<List<JourneyOption>> searches = IntStream.range(0, 20)
            .mapToObj(i -> List.of(journey(transit(RER_A, SARTROUVILLE, "IDFM:9" + i, 780)))).toList();
        searches.forEach(alternatives::lookUp);
        // The J's branches, then the RER A's rides and the J's, for each search
        for (int i = 0; i < 200 && read.get() < 20 * 3; i++) {
            Thread.sleep(50);
        }

        assertThat(read).hasValue(20 * 3);
        assertThat(most.get()).isLessThanOrEqualTo(JourneyLookups.AT_ONCE);
        // Asked again, each has its other line
        for (List<JourneyOption> search : searches) {
            assertThat(alternatives.withAlternatives(search, alternatives.lookUp(search)).getFirst().sections().getFirst().alternatives())
                .containsExactly(J);
        }
    }

    private static <T> T read(AtomicInteger reading, AtomicInteger most, AtomicInteger read, T value) throws InterruptedException {
        most.accumulateAndGet(reading.incrementAndGet(), Math::max);
        Thread.sleep(20);
        reading.decrementAndGet();
        read.incrementAndGet();
        return value;
    }

    @Test
    void findsTheLinesDoingTheSameRide() {
        NetworkService network = mock(NetworkService.class);
        RideService rides = mock(RideService.class);
        List<LineSummary> both = List.of(RER_A, J, TER, BACKWARDS, MORNING_ONLY, BUS, NIGHT_BUS, REPLACEMENT);
        List<LineSummary> atSartrouville = new ArrayList<>(both);
        atSartrouville.add(L);
        when(network.getStopAreaSummary(SARTROUVILLE)).thenReturn(Optional.of(stopArea(SARTROUVILLE, atSartrouville)));
        when(network.getStopAreaSummary(POISSY)).thenReturn(Optional.of(stopArea(POISSY, both)));
        for (LineSummary line : List.of(RER_A, J, TER, MORNING_ONLY)) {
            when(network.getLineDetail(line.id())).thenReturn(Optional.of(detail(line, branch(SARTROUVILLE, MAISONS_LAFFITTE, POISSY))));
        }
        when(network.getLineDetail(BACKWARDS.id())).thenReturn(Optional.of(detail(BACKWARDS, branch(POISSY, SARTROUVILLE))));
        // The RER A in 13 min, the J in 10, the TER in 25
        when(rides.scheduledDay(eq(RER_A.id()), eq(SARTROUVILLE), eq(POISSY), any())).thenReturn(every(15, 13));
        when(rides.scheduledDay(eq(J.id()), eq(SARTROUVILLE), eq(POISSY), any())).thenReturn(every(30, 10));
        when(rides.scheduledDay(eq(TER.id()), eq(SARTROUVILLE), eq(POISSY), any())).thenReturn(every(60, 25));
        when(rides.scheduledDay(eq(MORNING_ONLY.id()), eq(SARTROUVILLE), eq(POISSY), any()))
            .thenReturn(List.of(ride(DEPARTURE.minus(Duration.ofHours(3)), 10)));
        LineAlternatives alternatives = new LineAlternatives(network, rides);

        List<JourneyOption> journeys = List.of(journey(transit(RER_A, SARTROUVILLE, POISSY, 780)), journey(transit(J, POISSY, SARTROUVILLE, 600)));
        List<JourneyOption> found = alternatives.withAlternatives(journeys, alternatives.lookUp(journeys));

        assertThat(found.getFirst().sections().getFirst().alternatives()).containsExactly(J);
        // From Poissy to Sartrouville, the line serving them that way only, which doesn't run then
        assertThat(found.get(1).sections().getFirst().alternatives()).isEmpty();
        // The bus, the replacement bus and the L were never looked at
        verify(network, never()).getLineDetail(BUS.id());
        verify(network, never()).getLineDetail(REPLACEMENT.id());
        verify(network, never()).getLineDetail(L.id());
        verify(rides, never()).scheduledDay(eq(BACKWARDS.id()), eq(SARTROUVILLE), eq(POISSY), any());
        verify(rides).scheduledDay(eq(BACKWARDS.id()), eq(POISSY), eq(SARTROUVILLE), any());
    }

    @Test
    void findsAfterMidnightTheLinesOfTheNextDaysCalendar() {
        // A ride at 0:20: the RER A's is on the evening's GTFS day (24:20), the J's on the next one
        NetworkService network = mock(NetworkService.class);
        RideService rides = mock(RideService.class);
        LocalDate evening = LocalDate.of(2026, 12, 4);
        Instant departure = ParisTime.ofServiceDay(evening, 24 * 3600 + 1200);
        for (String id : List.of(SARTROUVILLE, POISSY)) {
            when(network.getStopAreaSummary(id)).thenReturn(Optional.of(stopArea(id, List.of(RER_A, J))));
        }
        when(network.getLineDetail(J.id())).thenReturn(Optional.of(detail(J, branch(SARTROUVILLE, POISSY))));
        when(rides.scheduledDay(RER_A.id(), SARTROUVILLE, POISSY, evening)).thenReturn(List.of(ride(departure, 13)));
        when(rides.scheduledDay(J.id(), SARTROUVILLE, POISSY, evening.plusDays(1))).thenReturn(List.of(ride(departure.plusSeconds(600), 10)));
        LineAlternatives alternatives = new LineAlternatives(network, rides);

        JourneySection section = new JourneySection(Kind.TRANSIT, departure, departure.plusSeconds(780), 780, new JourneyPoint(SARTROUVILLE, 48.9, 2.1, SARTROUVILLE),
            new JourneyPoint(POISSY, 48.9, 2.0, POISSY), RER_A, POISSY, List.of(), List.of(), List.of(), false, null, null, List.of(), List.of());
        List<JourneyOption> journeys = List.of(journey(section));

        assertThat(alternatives.withAlternatives(journeys, alternatives.lookUp(journeys)).getFirst().sections().getFirst().alternatives()).containsExactly(J);
    }

    @Test
    void leavesWalksAndUnknownStopsAlone() {
        NetworkService network = mock(NetworkService.class);
        LineAlternatives alternatives = new LineAlternatives(network, mock(RideService.class));
        JourneyPoint place = new JourneyPoint("Rue", 48.9, 2.2, null);
        JourneyPoint stop = new JourneyPoint("Poissy", 48.93, 2.04, POISSY);
        List<JourneyOption> journeys = List.of(journey(
            new JourneySection(Kind.WALK, DEPARTURE, DEPARTURE.plusSeconds(300), 300, place, stop, null, null, List.of(), List.of(),
                List.of(), null, null, 400, List.of(), List.of()),
            new JourneySection(Kind.TRANSIT, DEPARTURE, DEPARTURE.plusSeconds(600), 600, place, stop, J, null, List.of(), List.of(),
                List.of(), null, null, null, List.of(), List.of())));

        assertThat(alternatives.withAlternatives(journeys, alternatives.lookUp(journeys))).isEqualTo(journeys);
        verify(network, never()).getStopAreaSummary(anyString());
    }

    private static LineSummary line(String id, String name, TransportMode mode) {
        return new LineSummary(id, name, name, mode, "000000", "FFFFFF");
    }

    private static StopAreaSummary stopArea(String id, List<LineSummary> lines) {
        return new StopAreaSummary(id, id, 48.9, 2.1, null, lines);
    }

    private static LineDetail detail(LineSummary line, LineBranch... branches) {
        return new LineDetail(line, List.of(new LineDirection(0, List.of(branches))));
    }

    private static LineBranch branch(String... stopAreas) {
        return new LineBranch(stopAreas[stopAreas.length - 1], 10,
            java.util.Arrays.stream(stopAreas).map(id -> new StopRef(id, id, 48.9, 2.1)).toList(), List.of());
    }

    private static ScheduledRide ride(Instant departure, int minutes) {
        return new ScheduledRide(departure, departure.plus(Duration.ofMinutes(minutes)), "Poissy", null);
    }

    /** A ride of [minutes] every [headway] minutes from 2 h before the departure to 2 h after */
    private static List<ScheduledRide> every(int headway, int minutes) {
        List<ScheduledRide> rides = new ArrayList<>();
        for (int offset = -120; offset <= 120; offset += headway) {
            rides.add(ride(DEPARTURE.plus(Duration.ofMinutes(offset)), minutes));
        }
        return rides;
    }

    private static JourneySection transit(LineSummary line, String from, String to, int duration) {
        return new JourneySection(Kind.TRANSIT, DEPARTURE.plusSeconds(20), DEPARTURE.plusSeconds(20 + duration), duration,
            new JourneyPoint(from, 48.9, 2.1, from), new JourneyPoint(to, 48.9, 2.0, to), line, to, List.of(), List.of(), List.of(),
            false, null, null, List.of(), List.of());
    }

    private static JourneyOption journey(JourneySection... sections) {
        JourneySection first = sections[0];
        JourneySection last = sections[sections.length - 1];
        return new JourneyOption("best", List.of(), first.departure(), last.arrival(), 0, 0, 0, 0, 0.0, null, List.of(sections));
    }
}
