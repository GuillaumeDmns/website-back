package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * A next stop of a vehicle
 *
 * @param stopId       stop area
 * @param expectedAt   expected arrival (its departure when no arrival is given)
 * @param departureAt  expected departure, when the feed gives one later than the arrival (a train's stop), else null
 * @param delaySeconds expected minus scheduled time, when known
 * @param platform     platform announced, when known
 * @param estimated    true for a stop the real time doesn't give yet, its time estimated from the line's usual rides
 *                     ({@code /lines/{id}/run}: the RATP only gives a metro's next stop at its terminus); absent otherwise
 */
public record VehicleCall(String stopId, String stopName, Instant expectedAt, Instant departureAt, Integer delaySeconds,
                          String platform, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean estimated) {

    public VehicleCall(String stopId, String stopName, Instant expectedAt, Instant departureAt, Integer delaySeconds, String platform) {
        this(stopId, stopName, expectedAt, departureAt, delaySeconds, platform, null);
    }
}
