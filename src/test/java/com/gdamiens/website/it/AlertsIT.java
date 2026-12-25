package com.gdamiens.website.it;

import com.gdamiens.website.service.AdminStatsService;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.supervision.Alerts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/** What needs an admin's look, pushed to ntfy (the tests' FakeServer) once found twice in a row */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// Before the other classes, which check the alerts too (RailTracesIT): the site down must be raised here, and pushed
@Order(1)
class AlertsIT extends IntegrationTest {

    @Autowired
    private Alerts alerts;

    @Autowired
    private AdminStatsService adminStatsService;

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    /** The sites are checked at most once a minute: the same answers for every test, whichever comes first */
    @BeforeEach
    void sites() {
        EXTERNAL.on("/site/", Response.json("{}"));
        EXTERNAL.on("/site/down", Response.status(503));
    }

    /** First: the other tests' checks raise the site down too, and the requests ntfy got are forgotten after each test */
    @Test
    @Order(1)
    void raisesASiteDownOnceFoundTwiceAndPushesIt() {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));

        alerts.check();
        alerts.check();

        JsonNode state = admin().api().get("/api/admin/alerts").json();
        JsonNode down = state.path("alerts").values().stream().filter(alert -> alert.path("id").asString().endsWith("/site/down"))
            .findFirst().orElseThrow();
        assertThat(down.path("kind").asString()).isEqualTo("site");
        assertThat(down.path("tone").asString()).isEqualTo("bad");
        assertThat(down.path("text").asString()).endsWith("répond 503");
        assertThat(state.path("raised").values().stream().map(JsonNode::asString)).contains(down.path("id").asString());
        assertThat(state.path("notifies").asBoolean()).isTrue();
        assertThat(state.path("history").values().stream().map(event -> event.path("id").asString())).contains(down.path("id").asString());
        // Pushed with the admin's link, once
        assertThat(EXTERNAL.requests("/ntfy/admin-topic")).filteredOn(request -> request.body().endsWith("/site/down répond 503"))
            .singleElement().satisfies(request -> {
                assertThat(request.method()).isEqualTo("POST");
                assertThat(request.header("Priority")).isEqualTo("high");
                assertThat(request.header("Click")).isEqualTo("https://admin.guillaumedamiens.com/");
                assertThat(request.header("Title")).isEqualTo("Administration");
            });
    }

    @Test
    void aMutedAlertIsRaisedAndResolvedWithoutPushingIt() {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        Api admin = admin().api();
        admin.post("/api/admin/actions/logs-clear");
        alerts.check();
        alerts.check();
        int pushed = EXTERNAL.requests("/ntfy/admin-topic").size();
        try {
            for (int i = 0; i < Alerts.ERRORS_PER_HOUR; i++) {
                LoggerFactory.getLogger(AlertsIT.class).error("Failure {} of the test", i);
            }
            assertThat(alerts.check().alerts().stream().map(Alerts.Alert::id)).contains("logs");
            JsonNode muted = admin.post("/api/admin/actions/alert-mute", Map.of("id", "logs")).json();
            assertThat(muted.path("mutes").values().stream().map(mute -> mute.path("id").asString())).contains("logs");
            alerts.check();

            JsonNode state = admin.get("/api/admin/alerts").json();
            JsonNode alert = state.path("alerts").values().stream().filter(found -> "logs".equals(found.path("id").asString()))
                .findFirst().orElseThrow();
            assertThat(alert.path("mute").path("until").isNull()).isTrue();
            // Raised and in the history, but not on the phone
            assertThat(state.path("raised").values().stream().map(JsonNode::asString)).contains("logs");

            admin.post("/api/admin/actions/logs-clear");
            alerts.check();
            alerts.check();
            // Resolved: the mute until then is gone
            assertThat(admin.get("/api/admin/alerts").json().path("mutes").values().stream().map(mute -> mute.path("id").asString()))
                .doesNotContain("logs");
            assertThat(EXTERNAL.requests("/ntfy/admin-topic").subList(pushed, EXTERNAL.requests("/ntfy/admin-topic").size()))
                .noneSatisfy(request -> assertThat(request.body()).contains("erreurs journalisées"));
        } finally {
            admin.post("/api/admin/actions/alert-unmute", Map.of("id", "logs"));
            admin.post("/api/admin/actions/logs-clear");
        }
    }

    @Test
    void anAlertNtfyDidNotTakeIsSentAgain() {
        Api admin = quietLogs();
        try {
            EXTERNAL.on("/ntfy/admin-topic", Response.status(503));
            raiseLogs();
            alerts.check();
            assertThat(pushedLogs(0)).as("tried").isNotEmpty();

            int down = EXTERNAL.requests("/ntfy/admin-topic").size();
            EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
            alerts.check();
            alerts.check();

            assertThat(pushedLogs(down)).singleElement().satisfies(body -> assertThat(body).doesNotContain("ésolu"));
        } finally {
            admin.post("/api/admin/actions/logs-clear");
        }
    }

    @Test
    void anAlertResolvedBeforeItCouldBeSentIsSentOnce() {
        Api admin = quietLogs();
        EXTERNAL.on("/ntfy/admin-topic", Response.status(503));
        raiseLogs();
        admin.post("/api/admin/actions/logs-clear");
        alerts.check();
        alerts.check();

        int down = EXTERNAL.requests("/ntfy/admin-topic").size();
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        alerts.check();
        alerts.check();

        assertThat(pushedLogs(down)).singleElement().satisfies(body -> assertThat(body).endsWith(" (résolu)"));
    }

    @Test
    void anAlertMutedBeforeItCouldBeSentIsNotSent() {
        Api admin = quietLogs();
        try {
            EXTERNAL.on("/ntfy/admin-topic", Response.status(503));
            raiseLogs();
            admin.post("/api/admin/actions/alert-mute", Map.of("id", "logs"));
            // Resolved, which ends the mute, still without ntfy
            admin.post("/api/admin/actions/logs-clear");
            alerts.check();
            alerts.check();

            int down = EXTERNAL.requests("/ntfy/admin-topic").size();
            EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
            alerts.check();

            assertThat(pushedLogs(down)).isEmpty();
        } finally {
            admin.post("/api/admin/actions/alert-unmute", Map.of("id", "logs"));
        }
    }

    @Test
    void theAlertsAnswerWhileNtfyDoesNot() throws InterruptedException {
        Api admin = quietLogs();
        int before = EXTERNAL.requests("/ntfy/admin-topic").size();
        CountDownLatch answers = new CountDownLatch(1);
        EXTERNAL.on("/ntfy/admin-topic", request -> {
            try {
                answers.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Response.json("{}");
        });
        Thread sending = Thread.ofVirtual().start(this::raiseLogs);
        try {
            for (int i = 0; i < 100 && pushedLogs(before).isEmpty(); i++) {
                Thread.sleep(50);
            }
            assertThat(pushedLogs(before)).hasSize(1);

            // ntfy is given up after 10 s
            long start = System.nanoTime();
            JsonNode state = admin.get("/api/admin/alerts").json();
            JsonNode muted = admin.post("/api/admin/actions/alert-mute", Map.of("id", "logs", "hours", 1)).json();
            admin.post("/api/admin/actions/alert-unmute", Map.of("id", "logs"));

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThat(state.path("raised").values().stream().map(JsonNode::asString)).contains("logs");
            assertThat(muted.path("mutes").values().stream().map(mute -> mute.path("id").asString())).contains("logs");

            answers.countDown();
            sending.join();
            alerts.check();
            assertThat(pushedLogs(before)).as("sent once").hasSize(1);
        } finally {
            answers.countDown();
            sending.join();
            admin.post("/api/admin/actions/logs-clear");
        }
    }

    /** The check going on started a minute after the last one, and lasts */
    @Test
    void theLastAlertsAnswerWhileASiteDoesNot() throws InterruptedException {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        Api admin = admin().api();
        alerts.check();
        Instant last = Instant.now().minusSeconds(75).truncatedTo(ChronoUnit.MILLIS);
        ReflectionTestUtils.setField(alerts, "checkedAt", last);
        ReflectionTestUtils.setField(adminStatsService, "sites", null);
        CountDownLatch answers = new CountDownLatch(1);
        int before = EXTERNAL.requests("/site/").size();
        EXTERNAL.on("/site/", request -> {
            try {
                answers.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Response.json("{}");
        });
        Thread checking = Thread.ofVirtual().start(alerts::check);
        try {
            for (int i = 0; i < 100 && EXTERNAL.requests("/site/").size() == before; i++) {
                Thread.sleep(50);
            }
            assertThat(EXTERNAL.requests("/site/")).hasSizeGreaterThan(before);

            // A site is given up after 13 s
            long start = System.nanoTime();
            JsonNode state = admin.get("/api/admin/alerts").json();
            admin.post("/api/admin/actions/alert-mute", Map.of("id", "disk", "hours", 1));
            admin.post("/api/admin/actions/alert-unmute", Map.of("id", "disk"));

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
            assertThat(checking.isAlive()).isTrue();
            assertThat(Instant.parse(state.path("checkedAt").asString())).isEqualTo(last);
        } finally {
            answers.countDown();
            checking.join();
        }
        assertThat(Instant.parse(admin.get("/api/admin/alerts").json().path("checkedAt").asString())).isAfter(last);
    }

    /** No error logged, every other alert raised and sent */
    private Api quietLogs() {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        Api admin = admin().api();
        admin.post("/api/admin/actions/logs-clear");
        alerts.check();
        alerts.check();
        return admin;
    }

    private void raiseLogs() {
        for (int i = 0; i < Alerts.ERRORS_PER_HOUR; i++) {
            LoggerFactory.getLogger(AlertsIT.class).error("Failure {} of the test", i);
        }
        alerts.check();
        assertThat(alerts.check().raised()).contains("logs");
    }

    /** The notifications of the errors logged, from the [from]th request ntfy got */
    private static List<String> pushedLogs(int from) {
        return EXTERNAL.requests("/ntfy/admin-topic").stream().skip(from).map(request -> request.body())
            .filter(body -> body.contains("erreurs journalisées")).toList();
    }

    @Test
    void raisesTheAppsErrorsManyOrNew() {
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Paris"));
        MapSqlParameterSource yesterday = new MapSqlParameterSource("day", today.minusDays(1))
            .addValue("metric", "error:1.0.0:StateError@lib/features/go/known.dart:12");
        jdbc.update("INSERT INTO public.telemetry_daily (day, metric, count) VALUES (:day, :metric, 3) ON CONFLICT DO NOTHING", yesterday);
        try {
            Api device = guest();
            device.post("/api/v2/telemetry", Map.of("errors", List.of(
                // Seen yesterday in another version: not new
                Map.of("kind", "StateError", "where", "lib/features/go/known.dart:12", "count", 20),
                Map.of("kind", "RangeError", "where", "lib/features/stops/new_one.dart:7", "count", 40))));

            List<Alerts.Alert> found = alerts.check().alerts();

            assertThat(found).anySatisfy(alert -> {
                assertThat(alert.id()).isEqualTo("app-errors");
                assertThat(alert.kind()).isEqualTo("app");
            });
            assertThat(found).filteredOn(alert -> "app-errors-new".equals(alert.id())).singleElement()
                .satisfies(alert -> assertThat(alert.text()).startsWith("Nouvelle erreur de l'app : RangeError à lib/features/stops/new_one.dart:7"));
        } finally {
            jdbc.update("DELETE FROM public.telemetry_daily WHERE day = :day AND metric = :metric", yesterday);
        }
    }

    @Test
    void projectsTheQuotasDay() {
        JsonNode forecasts = admin().api().get("/api/admin/alerts").json().path("forecasts");

        // Every quota, its pace once measured for half an hour
        assertThat(forecasts.values().stream().map(forecast -> forecast.path("api").asString())).contains("NAVITIA", "STOP_MONITORING");
        assertThat(forecasts.values()).allSatisfy(forecast -> assertThat(forecast.path("limit").asInt()).isPositive());
    }

    @Test
    void refusesAMuteTooLong() {
        Api admin = admin().api();

        assertThat(admin.post("/api/admin/actions/alert-mute", Map.of("id", "disk", "hours", 200)).json().path("code").asString())
            .isEqualTo("invalid_mute");
        JsonNode day = admin.post("/api/admin/actions/alert-mute", Map.of("id", "disk", "hours", 24)).json();
        assertThat(day.path("mutes").values().stream().filter(mute -> "disk".equals(mute.path("id").asString())).findFirst().orElseThrow()
            .path("until").isNull()).isFalse();
        assertThat(admin.post("/api/admin/actions/alert-unmute", Map.of("id", "disk")).json().path("mutes").values().stream()
            .map(mute -> mute.path("id").asString())).doesNotContain("disk");
        assertThat(guest().post("/api/admin/actions/alert-mute", Map.of("id", "disk")).status()).isEqualTo(403);
    }

    @Test
    void pushesTheSummaryOfTheDayBefore() {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));

        JsonNode sent = admin().api().post("/api/admin/actions/daily-summary").json();

        assertThat(sent.path("pushed").asBoolean()).isTrue();
        assertThat(sent.path("text").asString()).startsWith("Utilisateurs : ").contains("\nPRIM : ");
        assertThat(EXTERNAL.requests("/ntfy/admin-topic")).anySatisfy(request -> {
            assertThat(request.body()).isEqualTo(sent.path("text").asString());
            assertThat(request.header("Priority")).isEqualTo("low");
        });
        assertThat(guest().post("/api/admin/actions/daily-summary").status()).isEqualTo(403);
    }

    @Test
    void sendsATestNotification() {
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        Api admin = admin().api();

        assertThat(admin.post("/api/admin/actions/alerts-test").json().path("count").asInt()).isEqualTo(1);
        assertThat(guest().get("/api/admin/alerts").status()).isEqualTo(403);
        assertThat(guest().post("/api/admin/actions/alerts-test").status()).isEqualTo(403);
    }
}
