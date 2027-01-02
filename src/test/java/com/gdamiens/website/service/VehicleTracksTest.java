package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.MapVehicle;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleCall;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class VehicleTracksTest {

    private static final Instant ZERO = Instant.parse("2027-01-02T08:00:00Z");

    private static final Instant AT = ZERO.plusSeconds(100);

    /** Four stops along a street going east, which bends between the second and the third one */
    private final VehicleTracks line = new VehicleTracks(new LineDetail(null, List.of(new LineDirection(0, List.of(new LineBranch("D", 1,
        List.of(stop("A", 2.30), stop("B", 2.31), stop("C", 2.33), stop("D", 2.34)),
        List.of(new double[]{2.30, 48.85}, new double[]{2.305, 48.85}, new double[]{2.31, 48.85}, new double[]{2.32, 48.855}, new double[]{2.33, 48.85},
            new double[]{2.34, 48.85})))))));

    private static StopRef stop(String id, double lon) {
        return new StopRef(id, id, 48.85, lon);
    }

    private static VehicleCall call(String stop, int seconds, Integer leaves) {
        return new VehicleCall(stop, stop, ZERO.plusSeconds(seconds), leaves == null ? null : ZERO.plusSeconds(leaves), null, null);
    }

    private static Vehicle vehicle(String from, String to, double progress, VehicleCall... calls) {
        return new Vehicle("v", null, "D", 0, 0, from, to, to, progress, calls[0].expectedAt(), null, List.of(calls), false, null, null, null);
    }

    private static List<List<Double>> points(MapVehicle vehicle) {
        return VehicleTracks.decode(vehicle.path()).stream().map(point -> List.of(point[0], point[1])).toList();
    }

    @Test
    void cutsTheWayFromTheStopLeftToTheNextOnes() {
        MapVehicle track = line.track(vehicle("A", "B", 0.5, call("B", 130, 150), call("C", 300, null)), "C1", AT, ZERO);

        // The point in the middle of a straight stretch left out, the bend kept
        assertThat(points(track)).containsExactly(List.of(2.30, 48.85), List.of(2.31, 48.85), List.of(2.32, 48.855), List.of(2.33, 48.85));
        assertThat(track.stops()).containsExactly(new int[]{1, 130, 150}, new int[]{3, 300});
        // Halfway there 30 s before it: it left 30 s ago
        assertThat(track.left()).isCloseTo(70, within(1));
        assertThat(track.line()).isEqualTo("C1");
        assertThat(track.stale()).isNull();
    }

    @Test
    void startsAtItsFirstStopWhileWaitingThere() {
        MapVehicle track = line.track(vehicle(null, "A", 1, call("A", 160, 160), call("B", 250, null)), "C1", AT, ZERO);

        assertThat(track.left()).isNull();
        assertThat(points(track)).containsExactly(List.of(2.30, 48.85), List.of(2.31, 48.85));
        assertThat(track.stops()).containsExactly(new int[]{0, 160, 160}, new int[]{1, 250});
    }

    @Test
    void givesNoStopLongAfterTheNextAnswer() {
        int later = 100 + (int) VehicleTracks.AHEAD.toSeconds() + 1;
        MapVehicle track = line.track(vehicle("A", "B", 0, call("B", 130, null), call("C", later, null), call("D", later + 100, null)), "C1", AT, ZERO);

        // On its way to C by then, never to D
        assertThat(track.stops()).hasSize(2);
    }

    @Test
    void aStopOfAnotherBranchIsPassedOverAVehicleGoingToOneIsNotDrawn() {
        assertThat(line.track(vehicle("A", "B", 0, call("B", 130, null), call("X", 200, null), call("C", 300, null)), "C1", AT, ZERO).stops())
            .containsExactly(new int[]{1, 130}, new int[]{3, 300});
        assertThat(line.track(vehicle("A", "X", 0, call("X", 130, null)), "C1", AT, ZERO)).isNull();
    }

    @Test
    void encodesAsGooglesPolylines() {
        List<double[]> points = List.of(new double[]{-120.2, 38.5}, new double[]{-120.95, 40.7}, new double[]{-126.453, 43.252});
        assertThat(VehicleTracks.encode(points)).isEqualTo("_p~iF~ps|U_ulLnnqC_mqNvxq`@");
        assertThat(VehicleTracks.decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@")).usingRecursiveComparison().withEqualsForType(
            (a, b) -> Math.abs(a - b) < 1e-9, Double.class).isEqualTo(points);
    }
}
