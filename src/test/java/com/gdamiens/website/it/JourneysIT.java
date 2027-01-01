package com.gdamiens.website.it;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.FakeServer.Request;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.Fixtures;
import com.gdamiens.website.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Journeys planned by Navitia, with the GTFS lines, paths and the usage budgets */
class JourneysIT extends IntegrationTest {

    /** Searches within a minute are shared (positions within ~50 m): each test starts from its own place */
    private static final AtomicInteger PLACES = new AtomicInteger();

    @Test
    void plansAJourney() {
        Api user = newUser().api();

        JsonNode plan = user.get("/api/v2/journeys?from=48.8512,2.3401&to=IDFM:70002").json();

        assertThat(plan.path("journeys")).hasSize(3);
        JsonNode best = plan.path("journeys").path(0);
        assertThat(best.path("sections").values().stream().map(section -> section.path("kind").asString())).containsExactly("WALK", "TRANSIT");
        assertThat(best.path("sections").path(1).path("line").path("id").asString()).isEqualTo("C01371");
        assertThat(best.path("sections").path(1).path("line").path("longName").asString()).isEqualTo("Métro 1");
        // The station entrance the walk goes in by, under its GTFS id
        JsonNode access = best.path("sections").path(0).path("accesses").path(0);
        assertThat(access.path("id").asString()).isEqualTo("IDFM:StopPlaceEntrance:3");
        assertThat(access.path("code").asString()).isEqualTo("3");
        assertThat(best.path("sections").path(1).has("accesses")).isFalse();
        assertThat(plan.path("earlier").path("arriveBy").asBoolean()).isTrue();
        assertThat(plan.path("later").path("arriveBy").asBoolean()).isFalse();

        Request request = navitiaJourneyRequests().getFirst();
        // Positions go to Navitia on a grid of 0.0005°, shared with the searches next to them
        assertThat(request.param("from")).isEqualTo("2.3400;48.8510");
        assertThat(request.param("to")).isEqualTo("stop_area:IDFM:70002");
        assertThat(request.param("data_freshness")).isEqualTo("realtime");
        assertThat(request.param("datetime_represents")).isEqualTo("departure");
        assertThat(request.param("_access_points")).isEqualTo("true");
        assertThat(request.params("forbidden_uris[]")).isEmpty();
    }

    @Test
    void passesTheOptions() {
        Api user = newUser().api();

        user.get(journey() + "&datetime=2026-10-10T08:30:00Z&arriveBy=true&modes=METRO,RER&wheelchair=true&walkingSpeed=SLOW&maxTransfers=1");

        Request request = navitiaJourneyRequests().getFirst();
        assertThat(request.param("datetime")).isEqualTo("20261010T103000");
        assertThat(request.param("datetime_represents")).isEqualTo("arrival");
        assertThat(request.param("wheelchair")).isEqualTo("true");
        assertThat(request.param("walking_speed")).isEqualTo("0.9");
        assertThat(request.param("max_nb_transfers")).isEqualTo("1");
        assertThat(request.params("forbidden_uris[]")).contains("physical_mode:Bus").doesNotContain("physical_mode:Metro");
    }

    @Test
    void drawsAStraightRideAlongItsGtfsPath() throws InterruptedException {
        Api user = newUser().api();
        String journey = journey();

        // Navitia only gives the two stops of the metro ride: the GTFS shape of the line replaces them (looked up within
        // 300 ms, then cached for the next requests)
        int points = 0;
        for (int attempt = 0; attempt < 10 && points <= 2; attempt++) {
            points = user.get(journey).json().path("journeys").path(0).path("sections").path(1).path("shape").size();
            Thread.sleep(200);
        }
        assertThat(points).isGreaterThan(2);
    }

    @Test
    void givesTheOtherLinesDoingARide() throws InterruptedException {
        Api user = newUser().api();
        String journey = journey();

        // Navitia rides the métro 1 from Châtelet to Gare de Lyon (2 min); the RER A does it too (3 min): looked up in the
        // GTFS within 500 ms, then cached for the next requests
        JsonNode metro = null;
        for (int attempt = 0; attempt < 10 && (metro == null || !metro.has("alternatives")); attempt++) {
            metro = user.get(journey).json().path("journeys").path(0).path("sections").path(1);
            Thread.sleep(200);
        }
        assertThat(metro.path("line").path("id").asString()).isEqualTo("C01371");
        assertThat(metro.path("alternatives").values().stream().map(line -> line.path("id").asString())).containsExactly("C01742");
        assertThat(metro.path("alternatives").path(0).path("name").asString()).isEqualTo("A");

        // From Châtelet to Vincennes, the RER A alone (the métro 1 stops at Nation; the bus 38 is no train)
        JsonNode plan = user.get(journey).json();
        assertThat(plan.path("journeys").path(1).path("sections").path(0).path("line").path("id").asString()).isEqualTo("C01742");
        assertThat(plan.path("journeys").path(1).path("sections").path(0).has("alternatives")).isFalse();
    }

    @Test
    void noSolutionIsAnEmptyPlan() {
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404, "{\"error\":{\"id\":\"no_solution\",\"message\":\"no solution found\"}}"));

        Api.Response plan = newUser().api().get(journey());

        assertThat(plan.status()).isEqualTo(200);
        assertThat(plan.json().path("journeys")).isEmpty();
    }

    @Test
    void noPublicTransportWithinReachIsAnEmptyPlanToo() {
        Api user = newUser().api();
        for (String id : List.of("no_origin", "no_destination", "no_origin_nor_destination")) {
            EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404,
                "{\"error\":{\"id\":\"" + id + "\",\"message\":\"Public transport is not reachable\"}}"));

            Api.Response plan = user.get(journey());

            assertThat(plan.status()).isEqualTo(200);
            assertThat(plan.json().path("journeys")).isEmpty();
        }
    }

    @Test
    void givesAWalkAgainFromWhereTheTravellerIs() {
        Api user = newUser().api();

        JsonNode walk = user.get("/api/v2/journeys/walk?from=48.86,2.34&to=IDFM:70002&walkingSpeed=SLOW").json();

        assertThat(walk.path("sections").values().stream().map(section -> section.path("kind").asString())).containsExactly("WALK");
        assertThat(walk.path("sections").path(0).path("length").asInt()).isEqualTo(2600);
        Request request = EXTERNAL.requests("/prim/v2/navitia/journeys").stream()
            .filter(sent -> "only".equals(sent.param("direct_path"))).toList().getLast();
        // Where the traveller is, not on the searches' grid
        assertThat(request.param("from")).isEqualTo("2.34;48.86");
        assertThat(request.param("to")).isEqualTo("stop_area:IDFM:70002");
        assertThat(request.param("direct_path_mode[]")).isEqualTo("walking");
        assertThat(request.param("walking_speed")).isEqualTo("0.9");
        assertThat(request.param("_access_points")).isEqualTo("true");

        assertThat(user.get("/api/v2/journeys/walk?from=somewhere&to=IDFM:70002").status()).isEqualTo(400);
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404, "{\"error\":{\"id\":\"no_solution\",\"message\":\"no solution found\"}}"));
        assertThat(user.get("/api/v2/journeys/walk?from=48.86,2.34&to=IDFM:70002").status()).isEqualTo(404);
    }

    @Test
    void refusesUnknownPlaces() {
        Api user = newUser().api();

        assertThat(user.get("/api/v2/journeys?from=Chatelet&to=IDFM:70002").status()).isEqualTo(400);
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(400, "{\"error\":{\"id\":\"unknown_object\"}}"));
        Api.Response unknown = user.get(journey());
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().path("code").asString()).isEqualTo("unknown_place");
        assertThat(user.get(walk()).status()).isEqualTo(400);
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404, "{\"error\":{\"id\":\"unknown_object\"}}"));
        assertThat(user.get(journey()).status()).isEqualTo(400);
    }

    /** Our key or its quota refused by PRIM: the place asked for has nothing wrong, and the search isn't counted */
    @Test
    void primRefusingUsIsNoUnknownPlace() {
        Api guest = guest();
        for (int status : new int[]{401, 403, 429}) {
            EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(status, "{\"message\":\"Refused\"}"));
            for (int i = 0; i < 2; i++) {
                for (String search : List.of(journey(), walk())) {
                    circuitBreaker.success(ApiQuota.Api.NAVITIA);
                    Api.Response refused = guest.get(search);
                    assertThat(refused.status()).as("%s after %d", search, status).isEqualTo(503);
                    assertThat(refused.json().path("code").asString()).isEqualTo("prim_unavailable");
                }
            }
        }
        circuitBreaker.success(ApiQuota.Api.NAVITIA);

        // More searches than a guest has a day: the next one still goes through
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404, "{\"error\":{\"id\":\"no_solution\"}}"));
        assertThat(guest.get(journey()).status()).isEqualTo(200);
    }

    @Test
    void guestsHaveAFewJourneysADay() {
        Api guest = guest();
        // The same search answered from the cache counts too
        String journey = journey();
        for (int i = 0; i < 10; i++) {
            assertThat(guest.get(journey).status()).isEqualTo(200);
        }

        Api.Response limited = guest.get(journey());

        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().path("code").asString()).isEqualTo("guest_journey_limit");
    }

    @Test
    void aSearchThatFailsIsNotCounted() {
        Api guest = guest();
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.status(503));
        String walk = walk();
        // Navitia down, then no longer called
        for (int i = 0; i < 6; i++) {
            assertThat(guest.get(journey()).status()).isIn(502, 503);
            assertThat(guest.get(walk).status()).isIn(502, 503);
        }
        circuitBreaker.success(ApiQuota.Api.NAVITIA);

        // A search refused or without any journey is one: nine and the tenth
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.json(404, "{\"error\":{\"id\":\"no_solution\"}}"));
        for (int i = 0; i < 4; i++) {
            assertThat(guest.get(journey()).status()).isEqualTo(200);
            assertThat(guest.get(walk).status()).isEqualTo(404);
        }
        assertThat(guest.get("/api/v2/journeys?from=nowhere&to=IDFM:70002").status()).isEqualTo(400);
        assertThat(guest.get(journey()).status()).isEqualTo(200);
        assertThat(guest.get(journey()).status()).isEqualTo(429);
    }

    @Test
    void stopsCallingNavitiaWhileItIsDown() {
        EXTERNAL.on("/prim/v2/navitia/journeys", Response.status(503));
        Api user = newUser().api();
        // Failures are not cached: each search asks Navitia
        String journey = journey();
        for (int i = 0; i < 5; i++) {
            assertThat(user.get(journey).status()).isEqualTo(502);
        }

        Api.Response refused = user.get(journey);

        assertThat(refused.status()).isEqualTo(503);
        assertThat(refused.json().path("code").asString()).isEqualTo("prim_unavailable");
        assertThat(navitiaJourneyRequests()).hasSize(5);
    }

    @Test
    void sharesTheSameSearchWithinAMinute() {
        String datetime = "&to=IDFM:70002&datetime=2026-10-10T08:30:";

        // Two travellers side by side, a few seconds apart
        JsonNode first = newUser().api().get("/api/v2/journeys?from=48.8301,2.3301" + datetime + "00Z").json();
        JsonNode second = newUser().api().get("/api/v2/journeys?from=48.8302,2.3302" + datetime + "40Z").json();

        assertThat(second).isEqualTo(first);
        assertThat(navitiaJourneyRequests()).hasSize(1);

        // Another minute is another search
        newUser().api().get("/api/v2/journeys?from=48.8301,2.3301&to=IDFM:70002&datetime=2026-10-10T08:31:00Z");
        assertThat(navitiaJourneyRequests()).hasSize(2);
    }

    @Test
    void addsAVelibOption() {
        Api user = newUser().api();

        JsonNode journeys = user.get("/api/v2/journeys?from=48.8584,2.3470&to=48.8443,2.3730&bikeShare=true").json().path("journeys");

        JsonNode bike = journeys.values().stream().filter(journey -> "bike_share".equals(journey.path("type").asString())).findFirst().orElseThrow();
        assertThat(bike.path("sections").values().stream().map(section -> section.path("kind").asString())).containsExactly("WALK", "BIKE", "WALK");
        assertThat(bike.path("sections").path(1).path("from").path("name").asString()).isEqualTo("Station Vélib Châtelet - Rivoli");
        assertThat(bike.path("sections").path(1).path("to").path("name").asString()).isEqualTo("Station Vélib Gare de Lyon - Diderot");
        // The ride follows Navitia's walking path between the stations
        assertThat(bike.path("sections").path(1).path("length").asInt()).isEqualTo(2600);
    }

    @Test
    void asksForAVelibPathAgainAfterAFailureOnly() {
        // The stations the other way round: a pair no other test rides
        String search = "/api/v2/journeys?from=48.8443,2.3730&to=48.8584,2.3470&bikeShare=true&datetime=2026-10-10T09:0";
        Api user = newUser().api();
        AtomicBoolean down = new AtomicBoolean(true);
        EXTERNAL.on("/prim/v2/navitia/journeys", request -> request.param("direct_path") == null
            ? Response.json(Fixtures.read("navitia/journeys.json"))
            : down.get() ? Response.status(500) : Response.json(Fixtures.read("navitia/walking-path.json")));

        // Navitia down: the straight line between the stations, not kept
        assertThat(velibRide(user.get(search + "0:00Z").json()).path("shape")).hasSize(2);
        assertThat(walkingPathRequests()).hasSize(1);

        // Back: its path, asked once for the day
        down.set(false);
        assertThat(velibRide(user.get(search + "1:00Z").json()).path("length").asInt()).isEqualTo(2600);
        assertThat(velibRide(user.get(search + "2:00Z").json()).path("length").asInt()).isEqualTo(2600);
        assertThat(walkingPathRequests()).hasSize(2);
    }

    private static JsonNode velibRide(JsonNode plan) {
        return plan.path("journeys").values().stream().filter(journey -> "bike_share".equals(journey.path("type").asString()))
            .findFirst().orElseThrow().path("sections").path(1);
    }

    private static List<Request> walkingPathRequests() {
        return EXTERNAL.requests("/prim/v2/navitia/journeys").stream().filter(request -> request.param("direct_path") != null).toList();
    }

    /** A search no other test made */
    private static String journey() {
        return String.format(Locale.ROOT, "/api/v2/journeys?from=%.4f,2.3200&to=IDFM:70002", 48.80 + PLACES.incrementAndGet() * 0.001);
    }

    /** The walk of a search no other test made */
    private static String walk() {
        return journey().replace("/journeys?", "/journeys/walk?");
    }

    private static List<Request> navitiaJourneyRequests() {
        return EXTERNAL.requests("/prim/v2/navitia/journeys").stream().filter(request -> request.param("direct_path") == null).toList();
    }
}
