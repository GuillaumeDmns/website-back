package com.gdamiens.website.controller.object.v2;

import java.time.Instant;

/**
 * A stop a vehicle already served (or passed, as far as its expected times say)
 *
 * @param arrival      when it arrived, as measured ({@code ActualArrivalTime}) when [measured], else as expected; null
 *                     when not given (its first stop)
 * @param departure    when it left, likewise; null when not given (its last stop)
 * @param aimedArrival scheduled arrival, when given
 * @param aimedDeparture scheduled departure, when given
 * @param measured     its times were measured by the real time (a call already made with {@code Actual…} times), not
 *                     only expected
 * @param delaySeconds its departure (else arrival) minus the scheduled one, when both are known
 * @param platform     platform, when given
 */
public record PastCall(String stopId, String stopName, Instant arrival, Instant departure, Instant aimedArrival, Instant aimedDeparture,
                       boolean measured, Integer delaySeconds, String platform) {
}
