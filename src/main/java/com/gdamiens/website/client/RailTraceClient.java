package com.gdamiens.website.client;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.configuration.HttpClientConfig;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.HttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * IDFM's traces of the rail network (open data "Tracés du réseau de transport ferré d'Île-de-France" on Opendatasoft,
 * public, Licence Ouverte; not PRIM, no quota): every metro, RER, train, tram and cable car line as drawn on IDFM's maps,
 * one LineString per section of a line, between two of its stations or a station and a fork, the sections several lines
 * share given once per line with the same vertices. About 1 700 sections, 1 MB compressed; updated when a line opens.
 */
@Component
public class RailTraceClient {

    private static final Logger log = LoggerFactory.getLogger(RailTraceClient.class);

    /** A commercial line's code in IDFM's referential, the GTFS route id without its {@code IDFM:} ({@code C01371}) */
    private static final Pattern LINE_CODE = Pattern.compile("C\\d{5}");

    /**
     * A section of a line
     *
     * @param routeId its line's GTFS route id ({@code IDFM:C01371})
     * @param points  {@code [lon, lat]}, two at least
     */
    public record RailTrace(String routeId, List<double[]> points) {
    }

    private final ApplicationProperties applicationProperties;

    private final RestTemplate restTemplate;

    private final RestTemplate downloadTemplate;

    public RailTraceClient(ApplicationProperties applicationProperties, HttpClient httpClient) {
        this.applicationProperties = applicationProperties;
        this.restTemplate = new RestTemplate(HttpClientConfig.requestFactory(httpClient, HttpClientConfig.DEFAULT_READ_TIMEOUT));
        this.downloadTemplate = new RestTemplate(HttpClientConfig.requestFactory(httpClient, HttpClientConfig.BULK_READ_TIMEOUT));
    }

    /**
     * @return version of the traces (when Opendatasoft last processed them), empty when the metadata don't say
     */
    public Optional<Instant> getDataDate() {
        return Opendatasoft.dataDate(restTemplate.getForObject(datasetUrl(), JsonNode.class));
    }

    /**
     * @return the sections of the lines in service on [today]
     */
    public List<RailTrace> getTraces(LocalDate today) {
        JsonNode export = downloadTemplate.getForObject(UriComponentsBuilder.fromUriString(datasetUrl() + "/exports/geojson")
            .queryParam("select", "idrefligc,extcode,date_mes").build().toUri(), JsonNode.class);
        List<RailTrace> traces = traces(export, today);
        log.info("{} rail traces read", traces.size());
        return traces;
    }

    /**
     * The sections of a GeoJSON export, each with its line's code ({@code idrefligc}) or, when that code is malformed
     * ({@code C0173} for a section of the J), the one the other sections of its line carry (same external code,
     * {@code 800:J}); a section put into service after [today] ({@code date_mes}: a line about to open) left out
     */
    static List<RailTrace> traces(JsonNode export, LocalDate today) {
        if (export == null) {
            return List.of();
        }
        List<JsonNode> features = List.copyOf(export.path("features").values());
        Map<String, Set<String>> codesByExternalCode = new HashMap<>();
        for (JsonNode feature : features) {
            String code = property(feature, "idrefligc");
            String externalCode = property(feature, "extcode");
            if (code != null && externalCode != null && LINE_CODE.matcher(code).matches()) {
                codesByExternalCode.computeIfAbsent(externalCode, key -> new TreeSet<>()).add(code);
            }
        }

        List<RailTrace> traces = new ArrayList<>();
        for (JsonNode feature : features) {
            String code = property(feature, "idrefligc");
            if (code == null || !LINE_CODE.matcher(code).matches()) {
                Set<String> codes = codesByExternalCode.getOrDefault(property(feature, "extcode"), Set.of());
                code = codes.size() == 1 ? codes.iterator().next() : null;
            }
            if (code == null || openedAfter(property(feature, "date_mes"), today)) {
                continue;
            }
            for (List<double[]> points : lines(feature.path("geometry"))) {
                traces.add(new RailTrace("IDFM:" + code, points));
            }
        }
        return traces;
    }

    private static String property(JsonNode feature, String name) {
        return StringUtils.trimToNull(feature.path("properties").path(name).asString(null));
    }

    /** Put into service after [today] ({@code 2026-12-13T00:00:00+00:00}); a date not understood, or none, is not */
    private static boolean openedAfter(String date, LocalDate today) {
        if (date == null || date.length() < 10) {
            return false;
        }
        try {
            return LocalDate.parse(date.substring(0, 10)).isAfter(today);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** The lines of a LineString or a MultiLineString, without their points that aren't two finite numbers */
    private static List<List<double[]>> lines(JsonNode geometry) {
        List<JsonNode> parts = switch (geometry.path("type").asString("")) {
            case "LineString" -> List.of(geometry.path("coordinates"));
            case "MultiLineString" -> List.copyOf(geometry.path("coordinates").values());
            default -> List.of();
        };
        List<List<double[]>> lines = new ArrayList<>();
        for (JsonNode part : parts) {
            List<double[]> points = new ArrayList<>();
            for (JsonNode point : part.values()) {
                double lon = point.path(0).asDouble(Double.NaN);
                double lat = point.path(1).asDouble(Double.NaN);
                if (Double.isFinite(lon) && Double.isFinite(lat)) {
                    points.add(new double[]{lon, lat});
                }
            }
            if (points.size() >= 2) {
                lines.add(points);
            }
        }
        return lines;
    }

    private String datasetUrl() {
        return applicationProperties.getUrls().getRailTraces();
    }
}
