package com.gdamiens.website.client;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.support.FakeServer;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.MutableClock;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Géoplateforme left alone for a while once it keeps failing */
class GeoplateformeClientTest {

    private static final Response FOUND = Response.json("{\"features\": []}");

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-25T10:00:00Z"));

    private final FakeServer server = FakeServer.start();

    private final CloseableHttpClient httpClient = HttpClients.custom().disableAutomaticRetries().build();

    private GeoplateformeClient client;

    @BeforeEach
    void setUp() {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getUrls().setGeoplateforme(server.url());
        client = new GeoplateformeClient(properties, httpClient, clock);
        server.on("/reverse", FOUND);
    }

    @AfterEach
    void close() throws IOException {
        httpClient.close();
        server.close();
    }

    private void searchFails() {
        assertThatThrownBy(() -> client.search("rivoli", null, null, 10)).isInstanceOf(RestClientException.class);
    }

    private int asked() {
        return server.requests("/search").size();
    }

    @Test
    void isNoLongerAskedForAWhileOnceItKeepsFailing() {
        server.on("/search", Response.status(503));
        for (int i = 0; i < 5; i++) {
            searchFails();
        }

        clock.advance(Duration.ofSeconds(29));
        searchFails();
        // Its addresses at a position too
        assertThatThrownBy(() -> client.reverse(48.85, 2.35)).isInstanceOf(RestClientException.class);
        assertThat(asked()).isEqualTo(5);
        assertThat(server.requests("/reverse")).isEmpty();

        // One try, failed: left alone again
        clock.advance(Duration.ofSeconds(1));
        searchFails();
        searchFails();
        assertThat(asked()).isEqualTo(6);

        clock.advance(Duration.ofSeconds(30));
        server.on("/search", FOUND);
        client.search("rivoli", null, null, 10);
        client.search("rivoli", null, null, 10);
        assertThat(asked()).isEqualTo(8);
    }

    @Test
    void oneAnswerForgetsTheFailuresBefore() {
        for (int round = 0; round < 3; round++) {
            server.on("/search", Response.status(503));
            for (int i = 0; i < 4; i++) {
                searchFails();
            }
            server.on("/search", FOUND);
            client.search("rivoli", null, null, 10);
        }

        assertThat(asked()).isEqualTo(15);
    }

    /** The text's fault, not the Géoplateforme's */
    @Test
    void aTextItRefusesIsAnAnswer() {
        server.on("/search", Response.status(400));
        for (int i = 0; i < 7; i++) {
            searchFails();
        }

        assertThat(asked()).isEqualTo(7);
    }
}
