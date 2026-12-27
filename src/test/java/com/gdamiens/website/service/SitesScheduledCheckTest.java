package com.gdamiens.website.service;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.support.FakeServer;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.MutableClock;
import com.gdamiens.website.supervision.Availability;
import com.gdamiens.website.supervision.TaskJournal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The sites checked every minute, however long the check before lasted */
class SitesScheduledCheckTest {

    @Test
    void eachMinuteChecksTheSites() {
        try (FakeServer server = FakeServer.start()) {
            server.on("/site/", Response.json("{}"));
            MutableClock clock = new MutableClock(Instant.parse("2026-12-25T10:00:00Z"));
            ApplicationProperties properties = new ApplicationProperties();
            properties.setMonitoredSites(List.of(server.url() + "/site/"));
            AdminStatsService service = new AdminStatsService(null, null, null, null, null, null, properties, null, null, null, clock, null,
                mock(Availability.class), new TaskJournal(clock), null);

            service.checkSites();
            // The check before is dated of its end, 2 s after its start
            clock.advance(Duration.ofSeconds(58));
            service.checkSites();

            assertThat(server.requests("/site/")).hasSize(2);
            // Anyone looking meanwhile reads the last ones
            service.sites();
            assertThat(server.requests("/site/")).hasSize(2);
        }
    }
}
