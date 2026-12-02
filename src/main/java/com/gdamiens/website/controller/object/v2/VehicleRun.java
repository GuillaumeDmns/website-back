package com.gdamiens.website.controller.object.v2;

import java.util.List;

/**
 * A vehicle journey of a line, whole: the stops it already served with their measured times, then its next ones
 *
 * @param id          the journey's ref ({@code DatedVehicleJourneyRef})
 * @param name        mission code or train number, when given
 * @param trainNumber SNCF train number, when given
 * @param trainLength {@code short} or {@code long} train, when the real time says
 * @param vehicle     where it is on the line, as in {@code /lines/{id}/vehicles}; null when it is not placed (not left
 *                    yet, off its branches)
 * @param past        the stops it served, the first one first (empty when the real time doesn't give them: RATP)
 * @param next        its next stops, from the next one
 */
public record VehicleRun(String id, String name, String trainNumber, String destination, String trainLength, Vehicle vehicle,
                         List<PastCall> past, List<VehicleCall> next) {
}
