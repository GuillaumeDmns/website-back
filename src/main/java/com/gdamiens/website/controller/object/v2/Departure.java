package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * @param time      best known departure time (expected when real-time, scheduled otherwise)
 * @param aimedTime scheduled time when known
 * @param realtime  {@code true} if it comes from the real-time feed, {@code false} for the GTFS schedule
 * @param status    real-time status, one of {@code onTime}, {@code early}, {@code delayed}, {@code cancelled} (the
 *                  vehicle won't stop), {@code missed} (it passed without stopping), {@code arrived}, {@code departed}
 *                  (gone: still listed a minute), {@code notExpected} (on demand, not booked yet); null when not said
 * @param atStop    the vehicle is at the stop (said so, or {@code arrived})
 * @param mission     SNCF mission code ({@code POPI}), when given
 * @param trainNumber SNCF train number, when given
 * @param quayId      GTFS quay of a real-time departure ({@code IDFM:12274}) when given; not sent: a stop area's quays
 *                    tell a loop's passes apart in {@code RideService}
 * @param trainLength {@code short} or {@code long} train, when the real time says
 * @param note        note of the real time about this stop, when given
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Departure(Instant time, Instant aimedTime, boolean realtime, String status, String platform, Boolean atStop, String mission, String trainNumber,
                        @JsonIgnore String quayId, String trainLength, String note) {

    /** A departure of the GTFS schedule */
    public static Departure scheduled(Instant time, String mission, String trainNumber) {
        return new Departure(time, time, false, null, null, null, mission, trainNumber, null, null, null);
    }
}
