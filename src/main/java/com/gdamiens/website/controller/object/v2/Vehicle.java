package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;

/**
 * A vehicle of a line placed between two stops of one of its branches, estimated from the real-time next passages.
 *
 * @param name         mission code or train number, when given (RER, Transilien)
 * @param direction    index in {@link LineDetail#directions()}
 * @param branch       index in that direction's branches
 * @param fromStopId   stop area just left, null at the first stop of the branch (waiting to leave)
 * @param toStopId     next stop area
 * @param progress     between the two stops, 0 (just left) to 1 (at the next stop)
 * @param expectedAt   expected time at the next stop
 * @param delaySeconds expected minus scheduled time at the next stop, when known
 * @param calls        its next stops with their times, from the next one (as far as the real time goes)
 * @param stale        missing from the latest real time: kept for a minute or two, moved along from where it was last
 *                     seen
 * @param leftAt       when it left {@code fromStopId}, as measured (the real time's {@code ActualDepartureTime}), null
 *                     when not measured
 * @param trainLength  {@code short} or {@code long} train, when the real time says
 * @param journeyKey   its journey's scheduled start and destination, when the feed gives them: the same journey from
 *                     load to load even when its ref changes; not sent
 */
public record Vehicle(String id, String name, String destination, int direction, int branch, String fromStopId, String toStopId,
                      String toStopName, double progress, Instant expectedAt, Integer delaySeconds, List<VehicleCall> calls,
                      boolean stale, Instant leftAt, String trainLength, @JsonIgnore String journeyKey) {

    public Vehicle withDestination(String destination) {
        return new Vehicle(id, name, destination, direction, branch, fromStopId, toStopId, toStopName, progress, expectedAt, delaySeconds,
            calls, stale, leftAt, trainLength, journeyKey);
    }

    public Vehicle withCalls(List<VehicleCall> calls) {
        return new Vehicle(id, name, destination, direction, branch, fromStopId, toStopId, toStopName, progress, expectedAt, delaySeconds,
            calls, stale, leftAt, trainLength, journeyKey);
    }

    public Vehicle withId(String id) {
        return new Vehicle(id, name, destination, direction, branch, fromStopId, toStopId, toStopName, progress, expectedAt, delaySeconds,
            calls, stale, leftAt, trainLength, journeyKey);
    }

    public Vehicle withProgress(double progress) {
        return new Vehicle(id, name, destination, direction, branch, fromStopId, toStopId, toStopName, progress, expectedAt, delaySeconds,
            calls, stale, leftAt, trainLength, journeyKey);
    }

    public Vehicle withLeftAt(Instant leftAt) {
        return new Vehicle(id, name, destination, direction, branch, fromStopId, toStopId, toStopName, progress, expectedAt, delaySeconds,
            calls, stale, leftAt, trainLength, journeyKey);
    }
}
