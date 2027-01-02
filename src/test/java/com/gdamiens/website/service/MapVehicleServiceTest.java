package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.MapVehicle;
import com.gdamiens.website.controller.object.v2.MapVehicles;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleCall;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MapVehicleServiceTest {

    private static final MapVehicleService.Box PARIS = new MapVehicleService.Box(48.84, 2.29, 48.86, 2.32);

    private static final Set<TransportMode> ALL = EnumSet.allOf(TransportMode.class);

    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-02T08:00:00Z"));

    private final NetworkService network = mock(NetworkService.class);

    private final VehicleService vehicles = mock(VehicleService.class);

    private final NetworkVehicleFeed feed = mock(NetworkVehicleFeed.class);

    private final VehiclePacing pacing = mock(VehiclePacing.class);

    private final MapVehicleService service = new MapVehicleService(network, vehicles, feed, pacing, clock);

    private static LineSummary line(String id, TransportMode mode) {
        LineSummary line = mock(LineSummary.class);
        when(line.id()).thenReturn(id);
        when(line.mode()).thenReturn(mode);
        return line;
    }

    @BeforeEach
    void setUp() {
        List<LineSummary> lines = List.of(line("M1", TransportMode.METRO), line("B38", TransportMode.BUS));
        when(network.getLinesInBox(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenReturn(lines);
        LineDetail detail = new LineDetail(null, List.of(new LineDirection(0, List.of(new LineBranch("B", 1,
            List.of(new StopRef("A", "A", 48.85, 2.30), new StopRef("B", "B", 48.85, 2.31), new StopRef("C", "C", 48.85, 2.60)), List.of())))));
        when(network.getLineDetail("M1")).thenReturn(Optional.of(detail));
        when(network.getLineDetail("B38")).thenReturn(Optional.of(detail));
        when(feed.enabled()).thenReturn(true);
        when(feed.freshFor()).thenReturn(Optional.of(Duration.ofSeconds(40)));
        snapshot();
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    /** A new snapshot of the network, read now: a vehicle of each line from A to B, another far away */
    private void snapshot() {
        Instant now = clock.instant();
        when(feed.usableAt()).thenReturn(Optional.of(now));
        for (String id : List.of("M1", "B38")) {
            when(vehicles.getNetworkVehicles(id)).thenReturn(Optional.of(new VehicleService.NetworkVehicles(now, now,
                List.of(vehicle(id + "-near", "A", "B", now), vehicle(id + "-far", null, "C", now)))));
        }
    }

    private static Vehicle vehicle(String id, String from, String to, Instant now) {
        Instant arrives = now.plusSeconds(60);
        return new Vehicle(id, null, to, 0, 0, from, to, to, 0.5, arrives, null,
            List.of(new VehicleCall(to, to, arrives, null, null, null)), false, null, null, null);
    }

    @Test
    void givesTheVehiclesOfTheKindsAskedInTheBox() {
        MapVehicles all = service.getVehicles(PARIS, ALL);
        assertThat(all.complete()).isTrue();
        assertThat(all.vehicles()).extracting(MapVehicle::id).containsExactly("M1-near", "B38-near");
        assertThat(all.lines()).extracting(LineSummary::id).containsExactly("M1", "B38");
        assertThat(service.freshFor(all)).isEqualTo(Duration.ofSeconds(40));

        MapVehicles metro = service.getVehicles(PARIS, Set.of(TransportMode.METRO));
        assertThat(metro.vehicles()).extracting(MapVehicle::id).containsExactly("M1-near");
        verify(pacing, times(2)).watchNetwork();
    }

    @Test
    void placesEachLineOncePerSnapshotForEveryone() {
        service.getVehicles(PARIS, ALL);
        service.getVehicles(PARIS, ALL);
        verify(vehicles, times(1)).getNetworkVehicles("M1");

        clock.advance(Duration.ofSeconds(60));
        snapshot();
        service.getVehicles(PARIS, ALL);
        verify(vehicles, times(2)).getNetworkVehicles("M1");
        // Its branches once for all
        verify(network, times(1)).getLineDetail("M1");
    }

    @Test
    void workedOnOnlyForTheKindsAsked() {
        service.getVehicles(PARIS, Set.of(TransportMode.METRO));
        verify(vehicles, never()).getNetworkVehicles("B38");
    }

    @Test
    void doesNotWaitForALineLongToReadButSaysSo() {
        CountDownLatch read = new CountDownLatch(1);
        Optional<LineDetail> detail = network.getLineDetail("B38");
        when(network.getLineDetail("B38")).thenAnswer(call -> {
            read.await();
            return detail;
        });

        MapVehicles first = service.getVehicles(PARIS, ALL);
        assertThat(first.complete()).isFalse();
        assertThat(first.vehicles()).extracting(MapVehicle::id).containsExactly("M1-near");
        assertThat(service.freshFor(first)).isLessThan(Duration.ofSeconds(10));

        read.countDown();
        assertThat(service.getVehicles(PARIS, ALL).vehicles()).hasSize(2);
    }

    @Test
    void withoutTheNetworksAnswerNothingYetAndNothingEverWhereItIsNotRead() {
        when(feed.usableAt()).thenReturn(Optional.empty());
        MapVehicles none = service.getVehicles(PARIS, ALL);
        assertThat(none.vehicles()).isEmpty();
        assertThat(none.complete()).isFalse();
        // Asked for: the feed reads it
        verify(pacing).watchNetwork();

        assertThat(service.freshFor(none)).isLessThan(Duration.ofSeconds(10));

        // Still none: PRIM is down or its quota used up, the apps don't ask every few seconds for hours
        clock.advance(Duration.ofSeconds(25));
        assertThat(service.freshFor(service.getVehicles(PARIS, ALL))).isEqualTo(Duration.ofSeconds(30));
        // Asked for again later: a new wait
        clock.advance(Duration.ofMinutes(10));
        assertThat(service.freshFor(service.getVehicles(PARIS, ALL))).isLessThan(Duration.ofSeconds(10));

        when(feed.enabled()).thenReturn(false);
        MapVehicles off = service.getVehicles(PARIS, ALL);
        assertThat(off.complete()).isTrue();
        assertThat(service.freshFor(off)).isGreaterThan(Duration.ofMinutes(1));
    }

    @Test
    void aLineTheNetworkLacksHasNone() {
        when(vehicles.getNetworkVehicles("B38")).thenReturn(Optional.empty());
        assertThat(service.getVehicles(PARIS, ALL).vehicles()).extracting(MapVehicle::id).containsExactly("M1-near");
    }
}
