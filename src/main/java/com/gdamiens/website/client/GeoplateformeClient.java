package com.gdamiens.website.client;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.configuration.HttpClientConfig;
import org.apache.hc.client5.http.classic.HttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * IGN Géoplateforme geocoder (successor of the BAN's API Adresse): addresses and places (POI index: monuments,
 * airports, parks...), reverse geocoding. Free, no key, 50 requests/s per IP: callers cache. Answers are GeoJSON
 * feature collections. Not PRIM: no quota. Once it keeps failing (no answer, 5xx, 429), left alone for a while, as
 * {@link PrimCircuitBreaker} does for PRIM: its calls fail at once, then a single one tries again.
 */
@Component
public class GeoplateformeClient {

    private static final Logger log = LoggerFactory.getLogger(GeoplateformeClient.class);

    /** Typing: a late answer is no use */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    /** Failures in a row before it is left alone */
    private static final int FAILURES = 5;

    private static final Duration LEFT_ALONE_FOR = Duration.ofSeconds(30);

    private final ApplicationProperties applicationProperties;

    private final RestTemplate restTemplate;

    private final Clock clock;

    private int failures;

    /** Not asked before then, null while it answers */
    private Instant leftAloneUntil;

    public GeoplateformeClient(ApplicationProperties applicationProperties, HttpClient httpClient, Clock clock) {
        this.clock = clock;
        this.applicationProperties = applicationProperties;
        this.restTemplate = new RestTemplate(HttpClientConfig.requestFactory(httpClient, READ_TIMEOUT));
    }

    /**
     * Addresses and places matching a text being typed, those around [lat], [lon] first when given
     */
    public JsonNode search(String query, Double lat, Double lon, int limit) {
        log.debug("Geocoding");
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(applicationProperties.getUrls().getGeoplateforme()).path("/search")
            .queryParam("q", query)
            .queryParam("index", "address,poi")
            .queryParam("autocomplete", 1)
            .queryParam("limit", limit)
            .queryParamIfPresent("lat", Optional.ofNullable(lat))
            .queryParamIfPresent("lon", Optional.ofNullable(lon));
        return get(builder.encode().build().toUri());
    }

    /**
     * The address closest to a position (its {@code distance} in meters in the properties)
     */
    public JsonNode reverse(double lat, double lon) {
        log.info("Reverse geocoding");
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(applicationProperties.getUrls().getGeoplateforme()).path("/reverse")
            .queryParam("lat", lat)
            .queryParam("lon", lon)
            .queryParam("index", "address")
            .queryParam("limit", 1);
        return get(builder.build().toUri());
    }

    private JsonNode get(URI uri) {
        beforeCall();
        boolean failed = false;
        try {
            return restTemplate.getForObject(uri, JsonNode.class);
        } catch (ResourceAccessException | HttpServerErrorException | HttpClientErrorException.TooManyRequests e) {
            failed = true;
            throw e;
        } finally {
            afterCall(failed);
        }
    }

    private synchronized void beforeCall() {
        if (leftAloneUntil == null) {
            return;
        }
        if (clock.instant().isBefore(leftAloneUntil)) {
            throw new ResourceAccessException("Géoplateforme left alone until " + leftAloneUntil);
        }
        // This call tries again, the ones meanwhile are refused
        leftAloneUntil = clock.instant().plus(LEFT_ALONE_FOR);
    }

    private synchronized void afterCall(boolean failed) {
        if (!failed) {
            failures = 0;
            leftAloneUntil = null;
        } else if (++failures >= FAILURES) {
            leftAloneUntil = clock.instant().plus(LEFT_ALONE_FOR);
            log.warn("Géoplateforme failed {} times in a row, not asked for {} s", failures, LEFT_ALONE_FOR.toSeconds());
        }
    }
}
