package com.gdamiens.website.controller.object.v2;

import java.time.Instant;
import java.util.List;

/**
 * The vehicles of a part of the map, every line together
 *
 * @param at       the time theirs are counted from
 * @param complete every line of that part is there; false while some are still being placed (the first time they are
 *                 asked for), to be asked again soon
 * @param lines    the lines of {@code vehicles}
 */
public record MapVehicles(Instant at, boolean complete, List<LineSummary> lines, List<MapVehicle> vehicles) {
}
