package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.MapVehicle;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleCall;
import com.gdamiens.website.utils.Geo;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The branches of a line as paths its vehicles are cut out of ({@link MapVehicle}): each branch's points with its stops
 * put on them, worked out once per line. The stops are projected one after the other along the path, as the apps do on
 * a line's page: a vehicle is at the same place on both.
 */
final class VehicleTracks {

    /** How far ahead a vehicle's stops are given: longer than the real time is ever kept before it is read again */
    static final Duration AHEAD = Duration.ofMinutes(4);

    /** Points of a path closer than this to the line without them are left out, meters: not seen on a screen */
    private static final double TOLERANCE = 4;

    private final List<List<Branch>> directions;

    VehicleTracks(LineDetail detail) {
        directions = detail.directions().stream().map(direction -> direction.branches().stream().map(Branch::new).toList()).toList();
    }

    /**
     * @param at   when {@code vehicle} was placed
     * @param zero what the times are counted from
     * @return null when its stops aren't on its branch
     */
    MapVehicle track(Vehicle vehicle, String lineId, Instant at, Instant zero) {
        if (vehicle.direction() >= directions.size() || vehicle.branch() >= directions.get(vehicle.direction()).size()) {
            return null;
        }
        Branch branch = directions.get(vehicle.direction()).get(vehicle.branch());
        int to = branch.stop(vehicle.toStopId(), 0);
        if (to < 0) {
            return null;
        }
        boolean waiting = vehicle.fromStopId() == null;
        int from = waiting ? to : branch.stopBefore(vehicle.fromStopId(), to);

        List<double[]> points = new ArrayList<>();
        points.add(branch.at(from));
        List<int[]> stops = new ArrayList<>();
        int last = from;
        if (!waiting) {
            branch.addBetween(from, to, points);
            last = to;
        }
        Instant departure = vehicle.calls().isEmpty() || !vehicle.calls().getFirst().stopId().equals(vehicle.toStopId()) ? null
            : vehicle.calls().getFirst().departureAt();
        stops.add(stop(points.size() - 1, vehicle.expectedAt(), departure, zero));
        for (int i = 1; i < vehicle.calls().size(); i++) {
            // As far as the next stop past the time given: on its way there by then
            if (Duration.between(at, vehicle.calls().get(i - 1).expectedAt()).compareTo(AHEAD) > 0) {
                break;
            }
            VehicleCall call = vehicle.calls().get(i);
            int next = branch.stop(call.stopId(), last + 1);
            if (next < 0) {
                continue;
            }
            branch.addBetween(last, next, points);
            stops.add(stop(points.size() - 1, call.expectedAt(), call.departureAt(), zero));
            last = next;
        }
        return new MapVehicle(vehicle.id(), lineId, vehicle.name(), vehicle.destination(), waiting ? null : left(vehicle, at, zero),
            encode(points), stops, vehicle.stale() ? true : null);
    }

    /** When it left its stop, as its progress says: the share of its stretch's time gone when it was placed */
    private static int left(Vehicle vehicle, Instant at, Instant zero) {
        double remaining = Duration.between(at, vehicle.expectedAt()).toMillis() / 1000.0;
        double stretch = vehicle.progress() >= 1 || remaining <= 0 ? 0 : remaining / (1 - vehicle.progress());
        return (int) Math.round(Duration.between(zero, vehicle.expectedAt()).toMillis() / 1000.0 - stretch);
    }

    private static int[] stop(int point, Instant expected, Instant departure, Instant zero) {
        int at = (int) Duration.between(zero, expected).toSeconds();
        return departure == null ? new int[]{point, at} : new int[]{point, at, (int) Duration.between(zero, departure).toSeconds()};
    }

    /** {@code [lon, lat]} points as Google's encoded polyline, latitude first, 1e-5 degree */
    static String encode(List<double[]> points) {
        StringBuilder out = new StringBuilder(points.size() * 6);
        long lat = 0;
        long lon = 0;
        for (double[] point : points) {
            long nextLat = Math.round(point[1] * 1e5);
            long nextLon = Math.round(point[0] * 1e5);
            encode(nextLat - lat, out);
            encode(nextLon - lon, out);
            lat = nextLat;
            lon = nextLon;
        }
        return out.toString();
    }

    private static void encode(long delta, StringBuilder out) {
        long value = delta < 0 ? ~(delta << 1) : delta << 1;
        while (value >= 0x20) {
            out.append((char) ((0x20 | (value & 0x1f)) + 63));
            value >>= 5;
        }
        out.append((char) (value + 63));
    }

    /** The {@code [lon, lat]} points of {@link #encode} */
    static List<double[]> decode(String path) {
        List<double[]> points = new ArrayList<>();
        int i = 0;
        long[] at = new long[2];
        while (i < path.length()) {
            for (int axis = 0; axis < 2; axis++) {
                long value = 0;
                int shift = 0;
                int chunk;
                do {
                    chunk = path.charAt(i++) - 63;
                    value |= (long) (chunk & 0x1f) << shift;
                    shift += 5;
                } while (chunk >= 0x20);
                at[axis] += (value & 1) == 1 ? ~(value >> 1) : value >> 1;
            }
            points.add(new double[]{at[1] / 1e5, at[0] / 1e5});
        }
        return points;
    }

    private static final class Branch {

        private final List<StopRef> stops;

        /** {@code lon, lat} of each point, one after the other */
        private final double[] points;

        private final double[] cumulative;

        private final double[] stopAlongs;

        private Branch(LineBranch branch) {
            stops = branch.stops();
            List<double[]> shape = branch.shape().isEmpty() ? stops.stream().map(stop -> new double[]{stop.lon(), stop.lat()}).toList() : branch.shape();
            points = new double[shape.size() * 2];
            cumulative = new double[shape.size()];
            for (int i = 0; i < shape.size(); i++) {
                points[2 * i] = shape.get(i)[0];
                points[2 * i + 1] = shape.get(i)[1];
                if (i > 0) {
                    cumulative[i] = cumulative[i - 1] + Geo.meters(points[2 * i - 1], points[2 * i - 2], points[2 * i + 1], points[2 * i]);
                }
            }
            stopAlongs = new double[stops.size()];
            double min = 0;
            for (int i = 0; i < stopAlongs.length; i++) {
                min = project(stops.get(i), min);
                stopAlongs[i] = min;
            }
        }

        /** How far along the path its point closest to [stop] is, from [min] meters on */
        private double project(StopRef stop, double min) {
            double cos = Math.cos(Math.toRadians(stop.lat()));
            double best = Double.MAX_VALUE;
            double along = min;
            for (int i = 0; i < cumulative.length - 1; i++) {
                if (cumulative[i + 1] < min) {
                    continue;
                }
                double ax = (points[2 * i] - stop.lon()) * cos;
                double ay = points[2 * i + 1] - stop.lat();
                double dx = (points[2 * i + 2] - points[2 * i]) * cos;
                double dy = points[2 * i + 3] - points[2 * i + 1];
                double length = dx * dx + dy * dy;
                double t = length == 0 ? 0 : Math.clamp(-(ax * dx + ay * dy) / length, 0, 1);
                double x = ax + t * dx;
                double y = ay + t * dy;
                double distance = x * x + y * y;
                if (distance < best) {
                    best = distance;
                    along = cumulative[i] + t * (cumulative[i + 1] - cumulative[i]);
                }
            }
            // Never back before the stop before: both on the same stretch of the path
            return Math.max(along, min);
        }

        private int stop(String stopId, int from) {
            for (int i = from; i < stops.size(); i++) {
                if (stops.get(i).id().equals(stopId)) {
                    return i;
                }
            }
            return -1;
        }

        /** The stop [stopId] before the one at [to], else the one just before it (a stop this branch doesn't have) */
        private int stopBefore(String stopId, int to) {
            for (int i = to - 1; i >= 0; i--) {
                if (stops.get(i).id().equals(stopId)) {
                    return i;
                }
            }
            return Math.max(0, to - 1);
        }

        private double[] at(int stop) {
            double along = stopAlongs[stop];
            if (cumulative.length < 2) {
                return new double[]{stops.get(stop).lon(), stops.get(stop).lat()};
            }
            int i = 1;
            while (i < cumulative.length - 1 && cumulative[i] < along) {
                i++;
            }
            double length = cumulative[i] - cumulative[i - 1];
            double t = length == 0 ? 0 : Math.clamp((along - cumulative[i - 1]) / length, 0, 1);
            return new double[]{points[2 * i - 2] + t * (points[2 * i] - points[2 * i - 2]), points[2 * i - 1] + t * (points[2 * i + 1] - points[2 * i - 1])};
        }

        /** Adds the path after the stop [from] up to the stop [to], simplified; the stops themselves stay */
        private void addBetween(int from, int to, List<double[]> out) {
            List<double[]> stretch = new ArrayList<>();
            stretch.add(at(from));
            for (int i = 0; i < cumulative.length; i++) {
                if (cumulative[i] > stopAlongs[from] && cumulative[i] < stopAlongs[to]) {
                    stretch.add(new double[]{points[2 * i], points[2 * i + 1]});
                }
            }
            stretch.add(at(to));
            simplify(stretch, 0, stretch.size() - 1, out);
        }

        /** Douglas-Peucker: adds the points kept after [first], up to [last] */
        private static void simplify(List<double[]> points, int first, int last, List<double[]> out) {
            double farthest = 0;
            int kept = -1;
            double[] a = points.get(first);
            double[] b = points.get(last);
            double cos = Math.cos(Math.toRadians(a[1]));
            double dx = (b[0] - a[0]) * cos;
            double dy = b[1] - a[1];
            double length = dx * dx + dy * dy;
            for (int i = first + 1; i < last; i++) {
                double px = (points.get(i)[0] - a[0]) * cos;
                double py = points.get(i)[1] - a[1];
                double t = length == 0 ? 0 : Math.clamp((px * dx + py * dy) / length, 0, 1);
                double distance = Math.hypot(px - t * dx, py - t * dy) * Math.toRadians(1) * 6_371_000;
                if (distance > farthest) {
                    farthest = distance;
                    kept = i;
                }
            }
            if (farthest > TOLERANCE) {
                simplify(points, first, kept, out);
                simplify(points, kept, last, out);
            } else {
                out.add(b);
            }
        }
    }
}
