package com.gdamiens.website.it;

import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What the apps ask at start-up (application-test.yml sets it) */
class AppConfigIT extends IntegrationTest {

    @Test
    void tellsTheAppsWithoutAToken() {
        Api.Response config = api.get("/api/v2/app-config");

        assertThat(config.status()).isEqualTo(200);
        assertThat(config.json().path("minVersions").path("android").asString()).isEqualTo("0.9.0");
        // A platform without a minimum supports every version
        assertThat(config.json().path("minVersions").has("web")).isFalse();
        assertThat(config.json().path("disabledFeatures").get(0).asString()).isEqualTo("vehicles");
        // Trimmed, and a language without text left out
        assertThat(config.json().path("notice").path("fr").asString()).isEqualTo("Grève mardi : trafic très perturbé");
        assertThat(config.json().path("notice").has("en")).isFalse();
        assertThat(config.header("Cache-Control")).contains("max-age=300");
    }

    @Test
    void letsAnAdminChangeWhatTheAppsAreToldAtOnce() {
        Api admin = admin().api();
        try {
            Api.Response set = admin.put("/api/admin/settings/apps.notice", Map.of("value", Map.of("fr", "Maintenance ce soir")));
            assertThat(set.status()).isEqualTo(200);
            assertThat(set.json().path("updatedAt").isNull()).isFalse();
            assertThat(set.json().path("defaultValue").path("fr").asString().strip()).isEqualTo("Grève mardi : trafic très perturbé");

            assertThat(api.get("/api/v2/app-config").json().path("notice").path("fr").asString()).isEqualTo("Maintenance ce soir");
            JsonNode listed = admin.get("/api/admin/settings").json().values().stream()
                .filter(setting -> "apps.notice".equals(setting.path("key").asString())).findFirst().orElseThrow();
            assertThat(listed.path("value").path("fr").asString()).isEqualTo("Maintenance ce soir");
        } finally {
            admin.delete("/api/admin/settings/apps.notice");
        }

        assertThat(api.get("/api/v2/app-config").json().path("notice").path("fr").asString()).isEqualTo("Grève mardi : trafic très perturbé");
    }

    @Test
    void keepsWhatEachChangeReplaced() {
        Api admin = admin().api();
        try {
            admin.put("/api/admin/settings/budget.guest-journeys-per-day", Map.of("value", 7));
            admin.put("/api/admin/settings/budget.guest-journeys-per-day", Map.of("value", 9));
        } finally {
            admin.delete("/api/admin/settings/budget.guest-journeys-per-day");
        }
        // A setting already the configuration's: nothing changed, nothing kept
        admin.delete("/api/admin/settings/budget.guest-journeys-per-day");

        List<JsonNode> changes = admin.get("/api/admin/settings/history").json().values().stream()
            .filter(change -> "budget.guest-journeys-per-day".equals(change.path("key").asString())).toList();
        assertThat(changes).hasSize(3);
        // The latest first: given back to the configuration, then 7 → 9, then the configuration's → 7
        assertThat(changes.get(0).path("before").asInt()).isEqualTo(9);
        assertThat(changes.get(0).path("after").isNull()).isTrue();
        assertThat(changes.get(1).path("before").asInt()).isEqualTo(7);
        assertThat(changes.get(1).path("after").asInt()).isEqualTo(9);
        assertThat(changes.get(2).path("before").isNull()).isTrue();
        assertThat(guest().get("/api/admin/settings/history").status()).isEqualTo(403);
    }

    @Test
    void refusesAWrongSetting() {
        Api admin = admin().api();

        assertThat(admin.put("/api/admin/settings/apps.min-versions", Map.of("value", Map.of("android", "soon"))).status()).isEqualTo(400);
        assertThat(admin.put("/api/admin/settings/quota.guest-share", Map.of("value", 0.9)).json().path("code").asString())
            .isEqualTo("invalid_setting");
        assertThat(admin.put("/api/admin/settings/budget.user-journeys-per-day", Map.of("value", 0)).status()).isEqualTo(400);
        assertThat(admin.put("/api/admin/settings/unknown", Map.of("value", 1)).status()).isEqualTo(404);
        assertThat(guest().put("/api/admin/settings/apps.notice", Map.of("value", Map.of())).status()).isEqualTo(403);
        assertThat(api.get("/api/v2/app-config").json().path("minVersions").path("android").asString()).isEqualTo("0.9.0");
    }
}
