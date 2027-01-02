package com.gdamiens.website.controller.object.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * A vehicle of the network's map ({@link MapVehicles}): the piece of its line's path it runs on for the next minutes and
 * when it gets to each stop there. Enough to move it on a map without knowing its line, whose branches weigh a hundred
 * times more; the same for everyone until the real time is read again.
 *
 * @param id          as in {@code /lines/{id}/vehicles}
 * @param line        its line's id, among {@link MapVehicles#lines()}
 * @param name        mission code or train number, when given
 * @param destination where it goes, when known
 * @param left        when it left the stop its path starts at, in seconds from {@link MapVehicles#at()} (below 0 when
 *                    gone); null while it waits at its first stop, where its path then starts
 * @param path        the path, from the stop it left to the last one of {@code stops}, as an encoded polyline (1e-5 degree)
 * @param stops       its next stops on it: the index of the path's point it is at, when it gets there, and when it leaves
 *                    when the real time says, in seconds from {@link MapVehicles#at()}
 * @param stale       missing from the latest real time, moved along; absent otherwise
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MapVehicle(String id, String line, String name, String destination, Integer left, String path, List<int[]> stops,
                         Boolean stale) {
}
