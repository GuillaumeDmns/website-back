package com.gdamiens.website.utils;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * GeoJSON produced by PostGIS ({@code ST_AsGeoJSON}).
 */
public final class GeoJson {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private GeoJson() {}

    /**
     * @return {@code [lon, lat]} points of a LineString, empty if there are none
     */
    public static List<double[]> lineStringCoordinates(String geoJson) {
        List<double[]> coordinates = new ArrayList<>();
        if (geoJson == null) {
            return coordinates;
        }
        JsonNode node = JSON_MAPPER.readTree(geoJson).get("coordinates");
        if (node != null) {
            node.forEach(point -> coordinates.add(new double[]{point.get(0).asDouble(), point.get(1).asDouble()}));
        }
        return coordinates;
    }

    /**
     * @return the lines of a LineString or a MultiLineString, each as {@code [lon, lat]} points; empty for anything else
     */
    public static List<List<double[]>> lineStrings(String geoJson) {
        List<List<double[]>> lines = new ArrayList<>();
        if (geoJson == null) {
            return lines;
        }
        JsonNode root = JSON_MAPPER.readTree(geoJson);
        JsonNode node = root.get("coordinates");
        switch (root.path("type").asString()) {
            case "LineString" -> lines.add(points(node));
            case "MultiLineString" -> node.forEach(line -> lines.add(points(line)));
            default -> {
            }
        }
        lines.removeIf(line -> line.size() < 2);
        return lines;
    }

    private static List<double[]> points(JsonNode line) {
        List<double[]> points = new ArrayList<>();
        line.forEach(point -> points.add(new double[]{point.get(0).asDouble(), point.get(1).asDouble()}));
        return points;
    }
}
