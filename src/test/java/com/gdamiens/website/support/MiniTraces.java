package com.gdamiens.website.support;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.gdamiens.website.support.MiniGtfs.CHATELET;
import static com.gdamiens.website.support.MiniGtfs.FONTENAY;
import static com.gdamiens.website.support.MiniGtfs.GARE_DE_LYON;
import static com.gdamiens.website.support.MiniGtfs.JOINVILLE;
import static com.gdamiens.website.support.MiniGtfs.METRO_1;
import static com.gdamiens.website.support.MiniGtfs.NATION;
import static com.gdamiens.website.support.MiniGtfs.RER_A;
import static com.gdamiens.website.support.MiniGtfs.STOP_AREAS;
import static com.gdamiens.website.support.MiniGtfs.VINCENNES;

/**
 * IDFM's traces of the rail network for {@link MiniGtfs}, as the dataset's GeoJSON export gives them: one section of a
 * line between two of its stations, through the same bend as the GTFS shapes. The métro 1 and the RER A run on the same
 * stretch from Châtelet to Nation here (the same vertices, as IDFM gives a stretch two lines share).
 */
public final class MiniTraces {

    /** Version of the traces served by default */
    public static final Instant VERSION = Instant.parse("2026-10-21T15:46:08Z");

    private MiniTraces() {
    }

    /** The métro 1 and the RER A with its two branches; an extension not open yet */
    public static String network() {
        return collection(metro1(0), rerA(true));
    }

    /** The métro 1 drawn 220 m north of its stations: the maps draw it from the GTFS */
    public static String metroOffItsStations() {
        return collection(metro1(0.002), rerA(true));
    }

    /** Without the RER A's branch to Joinville-le-Pont */
    public static String withoutJoinville() {
        return collection(metro1(0), rerA(false));
    }

    /** A single section: a dataset that lost most of its lines */
    public static String broken() {
        return collection(List.of(section(METRO_1, "100110001:1", "1900-07-19T00:00:00+00:00", at(CHATELET), at(GARE_DE_LYON), 0)));
    }

    private static List<String> metro1(double shift) {
        String opened = "1900-07-19T00:00:00+00:00";
        return List.of(
            section(METRO_1, "100110001:1", opened, at(CHATELET), at(GARE_DE_LYON), shift),
            section(METRO_1, "100110001:1", opened, at(GARE_DE_LYON), at(NATION), shift));
    }

    private static List<String> rerA(boolean joinville) {
        String opened = "1977-12-08T00:00:00+00:00";
        List<String> sections = new ArrayList<>(List.of(
            section(RER_A, "810:A", opened, at(CHATELET), at(GARE_DE_LYON), 0),
            section(RER_A, "810:A", opened, at(GARE_DE_LYON), at(NATION), 0),
            section(RER_A, "810:A", opened, at(NATION), at(VINCENNES), 0),
            // A code IDFM got wrong: the line's other sections give it
            section("C0174", "810:A", opened, at(VINCENNES), at(FONTENAY), 0),
            // Not open yet: not drawn
            section(RER_A, "810:A", "2099-12-13T00:00:00+00:00", at(FONTENAY), new double[]{48.84, 2.53}, 0)));
        if (joinville) {
            sections.add(section(RER_A, "810:A", opened, at(VINCENNES), at(JOINVILLE), 0));
        }
        return sections;
    }

    /** [lat, lon] of a stop area */
    private static double[] at(String stopArea) {
        MiniGtfs.Stop stop = STOP_AREAS.get(stopArea);
        return new double[]{stop.lat(), stop.lon()};
    }

    /** From [from] to [to] through the bend of the GTFS shapes ({@link MiniGtfs}), [shift] degrees north */
    private static String section(String code, String externalCode, String opened, double[] from, double[] to, double shift) {
        double[] bend = {(from[0] + to[0]) / 2 + 0.002, (from[1] + to[1]) / 2};
        String coordinates = List.of(from, bend, to).stream()
            .map(point -> "[" + point[1] + ", " + (point[0] + shift) + "]")
            .collect(Collectors.joining(", "));
        return """
            {"type": "Feature", "geometry": {"type": "LineString", "coordinates": [%s]},
             "properties": {"idrefligc": "%s", "extcode": "%s", "date_mes": "%s"}}""".formatted(coordinates, code, externalCode, opened);
    }

    @SafeVarargs
    private static String collection(List<String>... sections) {
        return "{\"type\": \"FeatureCollection\", \"features\": ["
            + java.util.Arrays.stream(sections).flatMap(List::stream).collect(Collectors.joining(",\n")) + "]}";
    }
}
