package com.gdamiens.website.service;

import com.gdamiens.website.utils.Geo;
import com.gdamiens.website.utils.Refreshed;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.configuration.HttpClientConfig;
import com.gdamiens.website.controller.object.v2.BikeStation;
import org.apache.hc.client5.http.classic.HttpClient;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Vélib stations from the GBFS open data (no key): locations refreshed every 6 h, availability as the feed is made
 * again, about every minute. One fetch at a time, a failed one keeping the last data ({@link Refreshed}).
 */
@Service
public class BikeService {

    private static final Duration INFORMATION_TTL = Duration.ofHours(6);

    private static final Duration STATUS_PERIOD = Duration.ofSeconds(60);

    private static final Duration STATUS_SHORTEST = Duration.ofSeconds(20);

    /** The stations at once, and the new availability a moment later rather than a request waiting seconds for it */
    private static final Duration STATUS_PATIENCE = Duration.ofMillis(700);

    private static final Duration STATUS_TOO_OLD = Duration.ofMinutes(5);

    /** The feed down at the first request */
    private static final Duration RETRY = Duration.ofSeconds(15);

    /** Stations returned for an area at most */
    public static final int MAX_STATIONS = 300;

    private final RestTemplate restTemplate;

    private final String gbfsUrl;

    private record Information(String id, String code, String name, double lat, double lon, int capacity) {
    }

    private record Status(int mechanical, int electric, int docks, boolean renting, boolean returning, Instant reportedAt) {
    }

    /** The availability of every station, and when the feed was made (null when it doesn't say) */
    private record Availability(Map<String, Status> stations, Instant madeAt) {
    }

    private final Refreshed<Map<String, Information>> information;

    private final Refreshed<Availability> status;

    public BikeService(HttpClient httpClient, ApplicationProperties applicationProperties) {
        this.gbfsUrl = applicationProperties.getUrls().getVelibGbfs();
        this.restTemplate = new RestTemplate(List.of(new JacksonJsonHttpMessageConverter()));
        this.restTemplate.setRequestFactory(HttpClientConfig.requestFactory(httpClient, HttpClientConfig.DEFAULT_READ_TIMEOUT));
        this.information = new Refreshed<>("velib-stations", Duration.ZERO, INFORMATION_TTL.multipliedBy(4), this::fetchInformation,
            stations -> INFORMATION_TTL, Clock.systemUTC()).withFallback(Map.of(), RETRY);
        this.status = new Refreshed<>("velib-status", STATUS_PATIENCE, STATUS_TOO_OLD, this::fetchStatus,
            availability -> goodFor(availability.madeAt(), Instant.now()), Clock.systemUTC()).withFallback(new Availability(Map.of(), null), RETRY);
    }

    /**
     * Stations inside a box, at most {@link #MAX_STATIONS} (the closest to its center)
     */
    public List<BikeStation> getStations(double minLat, double minLon, double maxLat, double maxLon) {
        double lat = (minLat + maxLat) / 2;
        double lon = (minLon + maxLon) / 2;
        return stations().stream()
            .filter(station -> station.lat() >= minLat && station.lat() <= maxLat && station.lon() >= minLon && station.lon() <= maxLon)
            .sorted(Comparator.comparingDouble(station -> Geo.meters(lat, lon, station.lat(), station.lon())))
            .limit(MAX_STATIONS)
            .toList();
    }

    /**
     * Stations around a position, closest first, with their distance
     */
    public List<BikeStation> getNearby(double lat, double lon, int radius, int limit) {
        return stations().stream()
            .map(station -> withDistance(station, (int) Math.round(Geo.meters(lat, lon, station.lat(), station.lon()))))
            .filter(station -> station.distance() <= radius)
            .sorted(Comparator.comparingInt(BikeStation::distance))
            .limit(limit)
            .toList();
    }

    /** How long the availability just given is the latest, for the apps to ask again then */
    public Optional<Duration> freshFor() {
        return status.goodFor();
    }

    private List<BikeStation> stations() {
        Map<String, Status> statuses = status.get().stations();
        List<BikeStation> stations = new ArrayList<>();
        for (Information info : information.get().values()) {
            Status s = statuses.get(info.id());
            if (s != null) {
                stations.add(new BikeStation(info.id(), info.code(), info.name(), info.lat(), info.lon(), info.capacity(),
                    s.mechanical(), s.electric(), s.docks(), s.renting(), s.returning(), null, s.reportedAt()));
            }
        }
        return stations;
    }

    private Map<String, Information> fetchInformation() {
        Map<String, Information> next = new HashMap<>();
        for (JsonNode station : fetch("station_information").path("data").path("stations").values()) {
            String id = station.path("station_id").asString();
            next.put(id, new Information(id, station.path("stationCode").asString(null), station.path("name").asString(),
                station.path("lat").asDouble(), station.path("lon").asDouble(), station.path("capacity").asInt()));
        }
        return next;
    }

    private Availability fetchStatus() {
        JsonNode feed = fetch("station_status");
        Map<String, Status> next = new HashMap<>();
        for (JsonNode station : feed.path("data").path("stations").values()) {
            if (station.path("is_installed").asInt() != 1) {
                continue;
            }
            int mechanical = 0;
            int electric = 0;
            for (JsonNode type : station.path("num_bikes_available_types").values()) {
                mechanical += type.path("mechanical").asInt(0);
                electric += type.path("ebike").asInt(0);
            }
            next.put(station.path("station_id").asString(), new Status(mechanical, electric, station.path("num_docks_available").asInt(),
                station.path("is_renting").asInt() == 1, station.path("is_returning").asInt() == 1,
                Instant.ofEpochSecond(station.path("last_reported").asLong())));
        }
        long madeAt = feed.path("last_updated").asLong(feed.path("lastUpdatedOther").asLong(0));
        return new Availability(next, madeAt == 0 ? null : Instant.ofEpochSecond(madeAt));
    }

    /** The feed is made again about every minute: asked then, not a minute after it was read */
    static Duration goodFor(Instant madeAt, Instant now) {
        if (madeAt == null) {
            return STATUS_PERIOD;
        }
        Duration left = Duration.between(now, madeAt.plus(STATUS_PERIOD).plusSeconds(3));
        return left.compareTo(STATUS_SHORTEST) < 0 ? STATUS_SHORTEST : left.compareTo(STATUS_PERIOD) > 0 ? STATUS_PERIOD : left;
    }

    private JsonNode fetch(String feed) {
        return restTemplate.getForObject(gbfsUrl + "/" + feed + ".json", JsonNode.class);
    }

    private static BikeStation withDistance(BikeStation s, int distance) {
        return new BikeStation(s.id(), s.code(), s.name(), s.lat(), s.lon(), s.capacity(), s.mechanical(), s.electric(), s.docks(),
            s.renting(), s.returning(), distance, s.reportedAt());
    }
}
