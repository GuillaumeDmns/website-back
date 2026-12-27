package com.gdamiens.website.it;

import com.gdamiens.website.supervision.Alerts;
import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.ExternalApis;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.support.MiniTraces;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IDFM's traces of the rail network: what the maps draw of the metro and the RER (NetworkIT for the default traces),
 * the lines they don't fit drawn from the GTFS, the train lines they cut short told to the admins. Each test puts the
 * default traces back.
 */
class RailTracesIT extends IntegrationTest {

    private static final String EXPORT = "/rail-traces/exports/geojson";

    @Autowired
    private Alerts alerts;

    @Autowired
    private TaskJournal taskJournal;

    private Api admin;

    /** The alerts' checks look at the sites too, at most once a minute: the same answers as the other tests' (AlertsIT) */
    @BeforeEach
    void signIn() {
        EXTERNAL.on("/site/", Response.json("{}"));
        EXTERNAL.on("/site/down", Response.status(503));
        admin = admin().api();
    }

    @AfterEach
    void putTheDefaultTracesBack() {
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.network(), MiniTraces.VERSION);
        railTraceService.reload();
        // An alert raised by a test resolved: two checks without it
        alerts.check();
        alerts.check();
    }

    private JsonNode line(String name) {
        return guest().get("/api/v2/line-paths").json().values().stream()
            .filter(entry -> name.equals(entry.path("line").path("name").asString()))
            .findFirst().orElseThrow();
    }

    @Test
    void drawsFromTheGtfsALineItsTracesMissTheStopsOf() {
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.metroOffItsStations(), MiniTraces.VERSION);

        JsonNode result = admin.post("/api/admin/actions/rail-traces").json();

        assertThat(result.path("count").asInt()).isEqualTo(7);
        // The metro from its GTFS shapes, both ways once; the RER A alone on the stretch: nothing beside it, and drawn
        // through Nation
        assertThat(NetworkIT.paths(line("1"))).containsExactly("IDFM:70001 > IDFM:70003 at 0.0");
        assertThat(NetworkIT.paths(line("A"))).containsExactlyInAnyOrder(
            "IDFM:70001 > IDFM:70004 at 0.0",
            "IDFM:70004 > IDFM:70005 at 0.0",
            "IDFM:70004 > IDFM:70006 at 0.0");
    }

    @Test
    void tellsTheAdminsATrainLineItsTracesCutShort() {
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.withoutJoinville(), MiniTraces.VERSION);
        admin.post("/api/admin/actions/rail-traces");

        // Drawn without its branch to Joinville
        assertThat(NetworkIT.paths(line("A"))).noneMatch(path -> path.contains("IDFM:70006"));
        alerts.check();
        List<Alerts.Alert> found = alerts.check().alerts();
        assertThat(found).filteredOn(alert -> alert.id().equals("rail-trace:C01742")).singleElement().satisfies(alert -> {
            assertThat(alert.kind()).isEqualTo("gtfs");
            assertThat(alert.text()).startsWith("Tracés IDFM : le RER A passe à ").endsWith(" de Joinville-le-Pont, que la carte ne relie pas");
        });
        // The metro is no train: drawn from the GTFS when its traces miss its stops, nothing to tell
        assertThat(found).noneMatch(alert -> alert.id().equals("rail-trace:C01371"));
    }

    @Test
    void theMapOfTheNetworkIsSentAgainOnlyOnceChanged() {
        Api device = guest();
        Api.Response paths = device.get("/api/v2/line-paths");
        Api.Response stations = device.get("/api/v2/stations");
        // Weak: a strong one would have Tomcat send the paths uncompressed
        assertThat(paths.header("ETag")).startsWith("W/\"");
        assertThat(device.withHeader("Accept-Encoding", "gzip").get("/api/v2/stations").header("Content-Encoding")).isEqualTo("gzip");
        assertThat(stations.header("ETag")).startsWith("W/\"").isNotEqualTo(paths.header("ETag"));

        Api withPaths = device.withHeader("If-None-Match", paths.header("ETag"));
        Api withStations = device.withHeader("If-None-Match", stations.header("ETag"));
        for (Api.Response kept : List.of(withPaths.get("/api/v2/line-paths"), withStations.get("/api/v2/stations"))) {
            assertThat(kept.status()).isEqualTo(304);
            assertThat(kept.body()).isEmpty();
            assertThat(kept.header("Cache-Control")).isEqualTo("private, max-age=600");
        }
        assertThat(withPaths.get("/api/v2/line-paths").header("ETag")).isEqualTo(paths.header("ETag"));

        // The traces alone imported again: other paths, the same stations
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.withoutJoinville(), MiniTraces.VERSION);
        admin.post("/api/admin/actions/rail-traces");
        Api.Response changed = withPaths.get("/api/v2/line-paths");
        assertThat(changed.status()).isEqualTo(200);
        assertThat(changed.header("ETag")).isNotEqualTo(paths.header("ETag"));
        assertThat(changed.json()).isNotEmpty();
        assertThat(withStations.get("/api/v2/stations").status()).isEqualTo(304);

        // Imported without any change to the map: nothing to send
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.network(), MiniTraces.VERSION);
        admin.post("/api/admin/actions/rail-traces");
        assertThat(withPaths.get("/api/v2/line-paths").status()).isEqualTo(304);
    }

    @Test
    void importsOnlyANewVersion() {
        int exports = EXTERNAL.requests(EXPORT).size();

        railTraceService.importNewVersion();
        assertThat(EXTERNAL.requests(EXPORT)).hasSize(exports);

        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.withoutJoinville(), Instant.parse("2026-12-01T08:00:00Z"));
        railTraceService.importNewVersion();
        assertThat(EXTERNAL.requests(EXPORT)).hasSize(exports + 1);
        assertThat(NetworkIT.paths(line("A"))).noneMatch(path -> path.contains("IDFM:70006"));
    }

    @Test
    void keepsTheTracesOfADatasetThatLostMostOfThem() {
        ExternalApis.serveRailTraces(EXTERNAL, MiniTraces.broken(), MiniTraces.VERSION);

        assertThat(admin.post("/api/admin/actions/rail-traces").status()).isEqualTo(500);

        assertThat(NetworkIT.paths(line("1"))).containsExactly("IDFM:70001 > IDFM:70003 at -0.5");
        assertThat(taskJournal.tasks()).filteredOn(task -> task.task().equals("rail-traces")).singleElement()
            .satisfies(task -> assertThat(task.lastError()).contains("dataset looks broken"));
    }

    @Test
    void refusesToImportTheTracesDuringAGtfsImport() {
        // The import's lock held here: the admin's request waits a few seconds for it, then gives up
        Api.Response response = gtfsImportService.betweenImports(Duration.ofSeconds(1), () -> admin.post("/api/admin/actions/rail-traces"))
            .orElseThrow();

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.json().path("code").asString()).isEqualTo("gtfs_import_running");
    }

    @Test
    void onlyAnAdminImportsTheTraces() {
        assertThat(newUser().api().post("/api/admin/actions/rail-traces").status()).isEqualTo(403);
        assertThat(guest().post("/api/admin/actions/rail-traces").status()).isEqualTo(403);
        // The métro 1's 2 sections and the RER A's 5 (not the one opening in 2099)
        assertThat(admin.post("/api/admin/actions/rail-traces").json().path("count").asInt()).isEqualTo(7);
    }
}
