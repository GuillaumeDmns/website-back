package com.gdamiens.website.it;

import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.supervision.Alerts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** What needs an admin's look, pushed to ntfy (the tests' FakeServer) once found twice in a row */
class AlertsIT extends IntegrationTest {

    @Autowired
    private Alerts alerts;

    @Test
    void raisesASiteDownOnceFoundTwiceAndPushesIt() {
        EXTERNAL.on("/site/", Response.json("{}"));
        EXTERNAL.on("/site/down", Response.status(503));
        EXTERNAL.on("/ntfy/admin-topic", Response.json("{}"));
        int pushed = EXTERNAL.requests("/ntfy/admin-topic").size();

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
        assertThat(EXTERNAL.requests("/ntfy/admin-topic").subList(pushed, EXTERNAL.requests("/ntfy/admin-topic").size()))
            .anySatisfy(request -> {
                assertThat(request.method()).isEqualTo("POST");
                assertThat(request.header("Priority")).isEqualTo("high");
                assertThat(request.header("Click")).isEqualTo("https://admin.guillaumedamiens.com/");
            });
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
