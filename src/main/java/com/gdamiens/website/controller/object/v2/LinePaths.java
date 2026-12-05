package com.gdamiens.website.controller.object.v2;

import java.util.List;

/**
 * What a map draws of a line: its paths, each without what another one draws already (both ways, short turns, a
 * branch's trunk).
 *
 * @param paths each a list of {@code [lon, lat]} points
 */
public record LinePaths(LineSummary line, List<List<double[]>> paths) {
}
