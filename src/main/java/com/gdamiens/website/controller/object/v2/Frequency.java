package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * How often a direction leaves over a period of the day, from the schedule. A period whose departures stop for far longer
 * than usual (a last bus at 21:00, the night's first one at 23:34) comes as one frequency per run of departures.
 *
 * @param start      start of the period, else the run's first departure (the first of the day, after a hole)
 * @param end        end of the period, else the run's last departure (the last of the day, before a hole)
 * @param departures scheduled departures in the period
 * @param minMinutes usual time between two departures, shortest (absent with a single departure)
 * @param maxMinutes usual time between two departures, longest (the odd longer or shorter gap left out)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Frequency(DayPeriod period, Instant start, Instant end, int departures, Integer minMinutes, Integer maxMinutes) {
}
