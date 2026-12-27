package com.gdamiens.website.it;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Favorites synced between the user's devices */
class FavoritesIT extends IntegrationTest {

    @Test
    void savesAStopAreaOnceWithItsLines() {
        Api user = newUser().api();

        Api.Response saved = user.post("/api/v2/me/favorites", Map.of("kind", "STOP", "stopAreaId", "IDFM:70001"));
        Api.Response again = user.post("/api/v2/me/favorites", Map.of("kind", "STOP", "stopAreaId", " IDFM:70001 "));

        assertThat(saved.status()).isEqualTo(201);
        JsonNode favorite = saved.json();
        assertThat(favorite.path("label").asString()).isEqualTo("Châtelet");
        assertThat(favorite.path("stop").path("lines").values().stream().map(line -> line.path("name").asString()))
            .containsExactly("1", "A", "38", "N11");
        assertThat(again.json().path("id").asLong()).isEqualTo(favorite.path("id").asLong());
        assertThat(user.get("/api/v2/me/favorites").json()).hasSize(1);
    }

    @Test
    void savesAFavoriteOnceWhenAskedTenTimesAtOnce() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(logged);
        try {
            for (Map<String, Object> favorite : List.of(
                Map.<String, Object>of("kind", "STOP", "stopAreaId", "IDFM:70001"),
                Map.<String, Object>of("kind", "LINE", "lineId", "C01742"),
                place("HOME", "Home"))) {
                Api user = newUser().api();
                List<Api.Response> answers;
                try (ExecutorService executor = Executors.newFixedThreadPool(10)) {
                    CountDownLatch together = new CountDownLatch(10);
                    answers = IntStream.range(0, 10).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                        together.countDown();
                        try {
                            together.await();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                        return user.post("/api/v2/me/favorites", favorite);
                    }, executor)).toList().stream().map(CompletableFuture::join).toList();
                }

                assertThat(answers).extracting(Api.Response::status).containsOnly(201);
                assertThat(answers.stream().map(answer -> answer.json().path("id").asLong()).distinct()).hasSize(1);
                assertThat(user.get("/api/v2/me/favorites").json()).hasSize(1);
            }
            assertThat(logged.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.ERROR));
        } finally {
            context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(logged);
        }
    }

    @Test
    void savesALine() {
        Api user = newUser().api();

        JsonNode favorite = user.post("/api/v2/me/favorites", Map.of("kind", "LINE", "lineId", "C01742")).json();

        assertThat(favorite.path("line").path("name").asString()).isEqualTo("A");
        assertThat(favorite.path("line").path("mode").asString()).isEqualTo("RER");
    }

    @Test
    void replacesHome() {
        Api user = newUser().api();

        user.post("/api/v2/me/favorites", place("HOME", "Old home"));
        user.post("/api/v2/me/favorites", place("HOME", "New home"));
        user.post("/api/v2/me/favorites", place("PLACE", "Gym"));
        user.post("/api/v2/me/favorites", place("PLACE", "Gym"));

        JsonNode favorites = user.get("/api/v2/me/favorites").json();
        assertThat(favorites.values().stream().map(favorite -> favorite.path("kind").asString() + ":" + favorite.path("label").asString()))
            .containsExactly("HOME:New home", "PLACE:Gym", "PLACE:Gym");
    }

    @Test
    void checksWhatIsSaved() {
        Api user = newUser().api();

        assertThat(user.post("/api/v2/me/favorites", Map.of("kind", "STOP", "stopAreaId", "IDFM:99999")).status()).isEqualTo(400);
        assertThat(user.post("/api/v2/me/favorites", Map.of("kind", "STOP", "stopAreaId", "IDFM:1001")).status()).isEqualTo(400);
        assertThat(user.post("/api/v2/me/favorites", Map.of("kind", "LINE", "lineId", "C99999")).status()).isEqualTo(400);
        assertThat(user.post("/api/v2/me/favorites", Map.of("kind", "PLACE", "lat", 48.85, "lon", 2.35)).status()).isEqualTo(400);
        Map<String, Object> farAway = place("WORK", "Office");
        farAway.put("lat", 120.0);
        assertThat(user.post("/api/v2/me/favorites", farAway).status()).isEqualTo(400);
        assertThat(user.post("/api/v2/me/favorites", Map.of("label", "No kind")).status()).isEqualTo(400);
        assertThat(user.post("/api/v2/me/favorites", Map.of("kind", "SOMETHING")).status()).isEqualTo(400);
        assertThat(user.get("/api/v2/me/favorites").json()).isEmpty();
    }

    @Test
    void renamesAPlaceInItsPlace() {
        Api user = newUser().api();
        long gym = user.post("/api/v2/me/favorites", place("PLACE", "Gym")).json().path("id").asLong();
        user.post("/api/v2/me/favorites", place("PLACE", "Bakery"));

        Map<String, Object> renamed = place("PLACE", "  Climbing gym ");
        renamed.put("lat", 48.86);
        Api.Response updated = user.put("/api/v2/me/favorites/" + gym, renamed);

        assertThat(updated.status()).isEqualTo(200);
        assertThat(updated.json().path("id").asLong()).isEqualTo(gym);
        assertThat(updated.json().path("lat").asDouble()).isEqualTo(48.86);
        JsonNode favorites = user.get("/api/v2/me/favorites").json();
        assertThat(favorites.values().stream().map(favorite -> favorite.path("label").asString()))
            .containsExactly("Climbing gym", "Bakery");
    }

    @Test
    void changesOnlyItsOwnersPlaces() {
        Api owner = newUser().api();
        long place = owner.post("/api/v2/me/favorites", place("HOME", "Home")).json().path("id").asLong();
        long line = owner.post("/api/v2/me/favorites", Map.of("kind", "LINE", "lineId", "C01371")).json().path("id").asLong();

        assertThat(newUser().api().put("/api/v2/me/favorites/" + place, place("HOME", "Mine")).status()).isEqualTo(404);
        assertThat(owner.put("/api/v2/me/favorites/" + line, place("PLACE", "A line")).status()).isEqualTo(400);
        assertThat(owner.put("/api/v2/me/favorites/" + place, Map.of("label", "No position")).status()).isEqualTo(400);
        assertThat(owner.put("/api/v2/me/favorites/" + place, place("HOME", " ")).status()).isEqualTo(400);
        assertThat(owner.get("/api/v2/me/favorites").json().get(0).path("label").asString()).isEqualTo("Home");
    }

    @Test
    void onlyItsOwnerDeletesAFavorite() {
        Api owner = newUser().api();
        long id = owner.post("/api/v2/me/favorites", Map.of("kind", "LINE", "lineId", "C01371")).json().path("id").asLong();

        assertThat(newUser().api().delete("/api/v2/me/favorites/" + id).status()).isEqualTo(404);
        assertThat(owner.delete("/api/v2/me/favorites/" + id).status()).isEqualTo(204);
        assertThat(owner.delete("/api/v2/me/favorites/" + id).status()).isEqualTo(404);
        assertThat(owner.get("/api/v2/me/favorites").json()).isEmpty();
    }

    private static Map<String, Object> place(String kind, String label) {
        Map<String, Object> place = new HashMap<>();
        place.put("kind", kind);
        place.put("label", label);
        place.put("lat", 48.85);
        place.put("lon", 2.35);
        return place;
    }
}
