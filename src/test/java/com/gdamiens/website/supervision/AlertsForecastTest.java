package com.gdamiens.website.supervision;

import com.gdamiens.website.client.ApiQuota;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class AlertsForecastTest {

    private static final Instant MIDNIGHT = Instant.parse("2026-12-04T23:00:00Z");

    @Test
    void projectsTheDayAtThePaceOfTheLastHour() {
        Instant now = Instant.parse("2026-12-04T17:00:00Z");

        // 1 000 calls in the last hour, 6 hours left
        Alerts.Forecast forecast = Alerts.project(ApiQuota.Api.NAVITIA, 9_000, 18_000, now.minusSeconds(3600), 8_000, now, MIDNIGHT);

        assertThat(forecast.perHour()).isEqualTo(1_000);
        assertThat(forecast.projected()).isEqualTo(15_000);
        assertThat(forecast.exhaustedAt()).isNull();
    }

    @Test
    void saysWhenTheQuotaRunsOutBeforeMidnight() {
        Instant now = Instant.parse("2026-12-04T17:00:00Z");

        Alerts.Forecast forecast = Alerts.project(ApiQuota.Api.NAVITIA, 12_000, 18_000, now.minusSeconds(1800), 10_000, now, MIDNIGHT);

        // 4 000 an hour: the 6 000 left last 1 h 30
        assertThat(forecast.perHour()).isEqualTo(4_000);
        assertThat(forecast.exhaustedAt()).isEqualTo(Instant.parse("2026-12-04T18:30:00Z"));
    }

    @Test
    void waitsForHalfAnHourOfMeasure() {
        Instant now = Instant.parse("2026-12-04T17:00:00Z");

        Alerts.Forecast forecast = Alerts.project(ApiQuota.Api.NAVITIA, 12_000, 18_000, now.minusSeconds(600), 10_000, now, MIDNIGHT);

        assertThat(forecast.perHour()).isNull();
        assertThat(forecast.projected()).isNull();
        assertThat(forecast.used()).isEqualTo(12_000);
    }
}
