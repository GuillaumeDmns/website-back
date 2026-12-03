package com.gdamiens.website.it;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.ApiQuotaStore;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.ExternalApis;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.support.SiriJson;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What supervision reads: quotas, circuit breakers, GTFS imports */
class AdminIT extends IntegrationTest {

    @Autowired
    private ApiQuota apiQuota;

    @Autowired
    private ApiQuotaStore apiQuotaStore;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void describesTheService() {
        JsonNode status = admin().api().get("/api/admin/status").json();

        assertThat(status.path("quotas").values().stream().map(quota -> quota.path("api").asString()))
            .containsExactlyInAnyOrder("STOP_MONITORING", "ESTIMATED_TIMETABLE", "NAVITIA", "DISRUPTIONS_BULK");
        assertThat(status.path("features").values().stream()
            .filter(feature -> "TRAFFIC".equals(feature.path("feature").asString()))
            .map(feature -> feature.path("api").asString())).containsExactly("DISRUPTIONS_BULK");
        assertThat(status.path("prim").values().stream().map(circuit -> circuit.path("state").asString())).containsOnly("CLOSED");
        assertThat(status.path("lastGtfsSuccess").path("status").asString()).isEqualTo("SUCCESS");
        assertThat(status.path("gtfsStale").asBoolean()).isFalse();
    }

    @Test
    void countsThePrimCalls() {
        Api admin = admin().api();
        int before = stopMonitoringUsed(admin);

        // A stop area no other test asks: not cached yet
        admin.get("/api/v2/stops/IDFM:70006/departures");

        assertThat(stopMonitoringUsed(admin)).isEqualTo(before + 1);
    }

    @Test
    void countsTheCallsPerFeature() {
        Api admin = admin().api();
        int before = departuresCalls(admin);

        admin.get("/api/v2/stops/IDFM:70007/departures");

        JsonNode status = admin.get("/api/admin/status").json();
        assertThat(departuresCalls(admin)).isEqualTo(before + 1);
        assertThat(status.path("features").values().stream().map(feature -> feature.path("feature").asString()))
            .contains("DEPARTURES", "VEHICLES", "JOURNEYS", "WALKING_PATHS", "PLACES", "TRAFFIC");
    }

    @Test
    void followsPrimsCount() {
        // The key's other users (a development machine) made 5 000 stop-monitoring calls today
        EXTERNAL.on("/prim/stop-monitoring", ExternalApis.primCount(Response.json(SiriJson.stopMonitoring(List.of())),
            ExternalApis.STOP_MONITORING_PER_DAY, 5_000));
        Api admin = admin().api();

        admin.get("/api/v2/stops/IDFM:70004/departures");

        JsonNode quota = stopMonitoring(admin);
        assertThat(quota.path("primUsed").asInt()).isEqualTo(5_000);
        assertThat(quota.path("primLimit").asInt()).isEqualTo(ExternalApis.STOP_MONITORING_PER_DAY);
        assertThat(quota.path("primObservedAt").isNull()).isFalse();
        assertThat(quota.path("used").asInt()).isGreaterThanOrEqualTo(5_000);
    }

    @Test
    void savesTheCountsForTheNextStart() {
        Api admin = admin().api();
        admin.get("/api/v2/stops/IDFM:70005/departures");
        int calls = departuresCalls(admin);

        apiQuotaStore.save();

        assertThat(jdbc.queryForObject("SELECT calls FROM public.api_quota_usage WHERE day = ? AND feature = 'DEPARTURES'",
            Integer.class, apiQuota.day())).isGreaterThanOrEqualTo(calls);
        assertThat(jdbc.queryForObject("SELECT api FROM public.api_quota_usage WHERE day = ? AND feature = 'DEPARTURES'",
            String.class, apiQuota.day())).isEqualTo("STOP_MONITORING");
    }

    @Test
    void isForAdminsOnly() {
        assertThat(api.get("/api/admin/status").status()).isEqualTo(401);
        assertThat(guest().get("/api/admin/status").status()).isEqualTo(403);
        Api.Response user = newUser().api().get("/api/admin/status");
        assertThat(user.status()).isEqualTo(403);
        assertThat(user.json().path("detail").asString()).isEqualTo("Access denied");
        // Closed as a whole, whatever its controllers say: a path with no controller is refused before being not found
        Api.Response nowhere = newUser().api().get("/api/admin/not-there-yet");
        assertThat(nowhere.status()).isEqualTo(403);
        assertThat(nowhere.header("Content-Type")).startsWith("application/problem+json");
        assertThat(nowhere.json().path("detail").asString()).isEqualTo("Access denied");
        assertThat(guest().post("/api/gtfs/anything").status()).isEqualTo(403);
    }

    private static int stopMonitoringUsed(Api admin) {
        return stopMonitoring(admin).path("used").asInt();
    }

    private static JsonNode stopMonitoring(Api admin) {
        return admin.get("/api/admin/status").json().path("quotas").values().stream()
            .filter(quota -> "STOP_MONITORING".equals(quota.path("api").asString()))
            .findFirst().orElseThrow();
    }

    private static int departuresCalls(Api admin) {
        return admin.get("/api/admin/status").json().path("features").values().stream()
            .filter(feature -> "DEPARTURES".equals(feature.path("feature").asString()))
            .findFirst().orElseThrow()
            .path("calls").asInt();
    }

    @Test
    void journalsTheBackgroundTasks() {
        Api admin = admin().api();
        admin.post("/api/admin/actions/sessions-cleanup");

        JsonNode tasks = admin.get("/api/admin/tasks").json();

        JsonNode cleanup = tasks.values().stream().filter(task -> "sessions-cleanup".equals(task.path("task").asString()))
            .findFirst().orElseThrow();
        assertThat(cleanup.path("runs").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(cleanup.path("failures").asLong()).isZero();
        assertThat(cleanup.path("lastSuccess").isNull()).isFalse();
        assertThat(cleanup.path("running").asBoolean()).isFalse();
        assertThat(guest().get("/api/admin/tasks").status()).isEqualTo(403);
    }

    @Test
    void showsTheWarningsAndErrorsLoggedUntilCleared() {
        Api admin = admin().api();
        // The tests' stop zones answer 404 at startup: "Stop towns unavailable..."
        JsonNode logs = admin.get("/api/admin/logs").json();
        assertThat(logs.path("since").isNull()).isFalse();
        assertThat(logs.path("perHour").isArray()).isTrue();
        logs.path("entries").values().forEach(entry -> {
            assertThat(entry.path("level").asString()).isIn("WARN", "ERROR");
            assertThat(entry.path("count").asLong()).isPositive();
        });

        JsonNode cleared = admin.post("/api/admin/actions/logs-clear").json();

        assertThat(cleared.path("count").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(admin.get("/api/admin/logs").json().path("since").asString()).isNotEqualTo(logs.path("since").asString());
        assertThat(guest().get("/api/admin/logs").status()).isEqualTo(403);
        assertThat(guest().post("/api/admin/actions/logs-clear").status()).isEqualTo(403);
    }

    @Test
    void describesTheRealTime() {
        JsonNode realtime = admin().api().get("/api/admin/realtime").json();

        assertThat(realtime.path("vehicles").has("enabled")).isTrue();
        assertThat(realtime.path("vehicles").path("lines").asInt()).isGreaterThanOrEqualTo(0);
        JsonNode pacing = realtime.path("pacing");
        assertThat(pacing.path("limit").asInt()).isPositive();
        assertThat(pacing.path("earned").asInt()).isBetween(0, pacing.path("limit").asInt());
        assertThat(pacing.path("networkSeconds").asLong()).isBetween(60L, 100L);
        assertThat(guest().get("/api/admin/realtime").status()).isEqualTo(403);
    }
}
