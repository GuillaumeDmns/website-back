package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * A vehicle of a line the real time measured leaving a stop area (a call already made, {@code ActualDepartureTime})
 *
 * @param trainNumber SNCF train number, when given
 * @param aimedTime   its scheduled departure there, when given: tells it apart without a number
 * @param leftAt      when it left, as measured
 * @param destination announced destination
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DepartedRide(String trainNumber, Instant aimedTime, Instant leftAt, String destination) {
}
