package com.gdamiens.website.controller.object.v2;

import java.util.List;

/**
 * What a map draws of a line: its paths, each once whatever the ways and branches running on it. The metro, RER, train,
 * tram and cable car lines come from IDFM's traces of the rail network where they fit, a stretch several lines run on
 * once per line with its offset; the others from their GTFS shapes.
 *
 * @param paths   each a list of {@code [lon, lat]} points
 * @param offsets one per path: how far the map draws it from where it runs, in line widths to the right of its way, so
 *                that the lines sharing a stretch are drawn side by side (0 for a line alone there)
 */
public record LinePaths(LineSummary line, List<List<double[]>> paths, List<Double> offsets) {
}
