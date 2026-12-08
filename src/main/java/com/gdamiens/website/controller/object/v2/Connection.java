package com.gdamiens.website.controller.object.v2;

import java.util.List;

/**
 * Another stop area reachable on foot from this one.
 *
 * @param minTransferSeconds shortest transfer time given by the GTFS
 * @param lines              the lines leaving it, as a stop area's: what one finds there
 */
public record Connection(String id, String name, Integer minTransferSeconds, List<LineSummary> lines) {
}
