package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * @param kind             what happens during the section
 * @param line             public transport line ({@link Kind#TRANSIT} only)
 * @param headsign         direction of the vehicle ({@link Kind#TRANSIT} only)
 * @param boardingPositions best part of the train to board: {@code front}, {@code middle}, {@code back}
 * @param stops            served stops, boarding and alighting included ({@link Kind#TRANSIT} only)
 * @param realtime         times come from the real-time feed
 * @param delay            seconds late compared with the schedule (real time only, negative if early)
 * @param length           meters walked or ridden, when known
 * @param shape            {@code [lon, lat]} points of the path
 * @param accesses         ways in and out of stations the walk goes through, in walking order (Navitia's access
 *                         points: their ids are the GTFS entrances'), so that the apps name the exit or entrance the
 *                         path really takes ({@link Kind#WALK} only)
 * @param alternatives     other lines doing the same ride: of the same kind (trains with trains, buses with buses),
 *                         serving the boarding then the alighting stop area, running around then and not taking much
 *                         longer, from the GTFS ({@link Kind#TRANSIT} only; Navitia gives a ride on one line only)
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record JourneySection(
    Kind kind,
    Instant departure,
    Instant arrival,
    int duration,
    JourneyPoint from,
    JourneyPoint to,
    LineSummary line,
    String headsign,
    List<String> boardingPositions,
    List<JourneyStop> stops,
    List<WalkStep> steps,
    Boolean realtime,
    Integer delay,
    Integer length,
    List<double[]> shape,
    List<Entrance> accesses,
    List<LineSummary> alternatives) {

    public JourneySection(Kind kind, Instant departure, Instant arrival, int duration, JourneyPoint from, JourneyPoint to,
                          LineSummary line, String headsign, List<String> boardingPositions, List<JourneyStop> stops,
                          List<WalkStep> steps, Boolean realtime, Integer delay, Integer length, List<double[]> shape,
                          List<Entrance> accesses) {
        this(kind, departure, arrival, duration, from, to, line, headsign, boardingPositions, stops, steps, realtime, delay,
            length, shape, accesses, List.of());
    }

    /** The same section drawn along [path] */
    public JourneySection withShape(List<double[]> path) {
        return new JourneySection(kind, departure, arrival, duration, from, to, line, headsign, boardingPositions, stops, steps,
            realtime, delay, length, path, accesses, alternatives);
    }

    /** The same section with [lines] as its other lines */
    public JourneySection withAlternatives(List<LineSummary> lines) {
        return new JourneySection(kind, departure, arrival, duration, from, to, line, headsign, boardingPositions, stops, steps,
            realtime, delay, length, shape, accesses, lines);
    }

    public enum Kind { WALK, TRANSIT, TRANSFER, WAIT, BIKE, CAR, OTHER }
}
