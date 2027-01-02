package com.gdamiens.website.it;

import com.gdamiens.website.client.PrimRealtimeClient;
import com.gdamiens.website.client.StopCall;
import com.gdamiens.website.client.siri.EstimatedVehicleJourney;
import com.gdamiens.website.controller.object.v2.RideSpan;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ScheduledDepartureRow;
import com.gdamiens.website.service.NetworkVehicleFeed;
import com.gdamiens.website.service.RideService;
import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.ExternalApis;
import com.gdamiens.website.support.FakeServer.Response;
import com.gdamiens.website.support.IntegrationTest;
import com.gdamiens.website.support.MiniGtfs;
import com.gdamiens.website.support.SiriJson;
import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

/** Departures, vehicles and rides from PRIM real time merged with the GTFS */
class RealtimeIT extends IntegrationTest {

    @Autowired
    private PrimRealtimeClient primRealtimeClient;

    @Autowired
    private NetworkVehicleFeed networkVehicleFeed;

    @Autowired
    private RideService rideService;

    @Autowired
    private NetworkRepository networkRepository;

    private Api user;

    @BeforeEach
    void signIn() {
        user = newUser().api();
    }

    @AfterEach
    void forgetTheNetworkFeed() {
        networkVehicleFeed.clear();
    }

    @Test
    void mergesRealTimeAndScheduledDepartures() {
        JsonNode departures = user.get("/api/v2/stops/IDFM:70001/departures?limit=5").json();

        assertThat(departures.path("realtimeAvailable").asBoolean()).isTrue();
        JsonNode lines = departures.path("lines");
        assertThat(lines.values().stream().map(group -> group.path("line").path("name").asString() + " → " + group.path("destination").asString()))
            .startsWith("1 → Nation", "A → Fontenay-sous-Bois")
            // The metro ending its trip here is not a departure; the bus has no real time and doesn't stop here now
            // ("Bus 38 : arrêt Châtelet non desservi"): not from the schedule either
            .doesNotContain("1 → Châtelet", "38 → Gare de Lyon");

        JsonNode metro = lines.path(0).path("departures");
        assertThat(metro).hasSize(2);
        assertThat(metro.path(0).path("realtime").asBoolean()).isTrue();
        assertThat(Duration.between(Instant.parse(metro.path(0).path("aimedTime").asString()), Instant.parse(metro.path(0).path("time").asString())))
            .isEqualTo(Duration.ofMinutes(1));

        JsonNode rer = lines.path(1).path("departures").path(0);
        assertThat(rer.path("mission").asString()).isEqualTo("UPAC");
        assertThat(rer.path("trainNumber").asString()).isEqualTo(ExternalApis.RER_A_TRAIN);
        assertThat(rer.path("platform").asString()).isEqualTo("A");

        // At Gare de Lyon, the buses replacing the RER A: told apart, without the station's name as platform
        JsonNode replacement = user.get("/api/v2/stops/IDFM:70002/departures?limit=5").json().path("lines").values().stream()
            .filter(group -> group.path("line").path("id").asString().equals(MiniGtfs.RER_A_REPLACEMENT)).findFirst().orElseThrow();
        assertThat(replacement.path("line").path("replacement").asBoolean()).isTrue();
        assertThat(replacement.path("line").path("mode").asString()).isEqualTo("BUS");
        assertThat(replacement.path("departures").path(0).has("platform") && !replacement.path("departures").path(0).path("platform").isNull()).isFalse();
        assertThat(user.get("/api/v2/stops/IDFM:70002/departures?limit=5").json().path("lines").values().stream()
            .filter(group -> group.path("line").path("id").asString().equals(MiniGtfs.RER_A)))
            .allSatisfy(group -> assertThat(group.path("line").path("replacement").asBoolean()).isFalse());

        // At Gare de Lyon, the bus has no real time: from the schedule
        JsonNode bus = user.get("/api/v2/stops/IDFM:70002/departures?limit=5").json().path("lines").values().stream()
            .filter(group -> group.path("line").path("name").asString().equals("38")).findFirst().orElseThrow();
        assertThat(bus.path("destination").asString()).isEqualTo("Châtelet");
        assertThat(bus.path("departures").path(0).path("realtime").asBoolean()).isFalse();

        assertThat(EXTERNAL.requests("/prim/stop-monitoring")).allSatisfy(request -> assertThat(request.header("apiKey")).isEqualTo("test-prim-key"));
    }

    @Test
    void saysHowLongItsAnswersAreTheLatest() {
        // PRIM made its answer for this stop (no other test's) 20 s ago, for someone else: another one in 10 s
        String made = Instant.now().minusSeconds(20).toString();
        EXTERNAL.on("/prim/stop-monitoring", request -> Response.json(SiriJson.stopMonitoring(List.of())
            .replaceFirst("\\{\"StopMonitoringDelivery\"", "{\"ResponseTimestamp\":\"" + made + "\",\"StopMonitoringDelivery\"")));

        assertThat(maxAge(user.get("/api/v2/stops/" + MiniGtfs.CROIX_DE_BERNY + "/departures"))).isBetween(5, 11);
        // The traffic until PRIM publishes it again, the network for minutes, an account's data never
        assertThat(maxAge(user.get("/api/v2/traffic"))).isBetween(1, 60);
        assertThat(maxAge(user.get("/api/v2/lines/C01371"))).isEqualTo(600);
        assertThat(user.get("/api/v2/me/favorites").header("Cache-Control")).contains("no-store");
        assertThat(user.get("/api/v2/lines/C99999").header("Cache-Control")).contains("no-store");
    }

    /** {@code Cache-Control: private, max-age=31} */
    private static int maxAge(Api.Response response) {
        String cacheControl = response.header("Cache-Control");
        assertThat(cacheControl).startsWith("private, max-age=");
        return Integer.parseInt(cacheControl.substring("private, max-age=".length()));
    }

    @Test
    void filtersALine() {
        JsonNode lines = user.get("/api/v2/stops/IDFM:70001/departures?lineId=C01742&limit=1").json().path("lines");

        assertThat(lines).singleElement().satisfies(group -> assertThat(group.path("departures")).hasSize(1));
    }

    @Test
    void showsABusOnceWhenTheStopAreaHoldsTwoOfItsStops() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/stop-monitoring", request -> Response.json(SiriJson.stopMonitoring(
            "STIF:StopArea:SP:70008:".equals(request.param("MonitoringRef")) ? List.of(
                new SiriJson.Visit(MiniGtfs.BUS_38, "Gare de Lyon", null, now.plusSeconds(240), null, null, null, "Gare Saint-Lazare"),
                new SiriJson.Visit(MiniGtfs.BUS_38, "Gare de Lyon", null, now.plusSeconds(274), null, null, null, "Pasquier - Anjou"))
                : List.of())));

        JsonNode lines = user.get("/api/v2/stops/" + MiniGtfs.SAINT_LAZARE + "/departures").json().path("lines");

        JsonNode bus = lines.values().stream().filter(group -> group.path("line").path("id").asString().equals(MiniGtfs.BUS_38))
            .findFirst().orElseThrow();
        assertThat(bus.path("departures")).singleElement()
            .satisfies(departure -> assertThat(Instant.parse(departure.path("time").asString())).isEqualTo(now.plusSeconds(240)));
    }

    /** IDFM's new real-time platform (end of October 2026), read by the client itself: the services cache by stop area */
    @Test
    void readsTheNewRealTimePlatformFormat() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/stop-monitoring", Response.json(SiriJson.newPlatform(SiriJson.stopMonitoring(List.of(
            new SiriJson.Visit(MiniGtfs.RER_A, "Marne-la-Vallée", now, now.plusSeconds(120), "2", "UPAC", "154023", "Châtelet-Les Halles"))))));
        EXTERNAL.on("/prim/estimated-timetable", Response.json(SiriJson.newPlatform(SiriJson.estimatedTimetable(List.of(
            new SiriJson.Journey("RERA-9", MiniGtfs.RER_A, "Fontenay-sous-Bois", null, "UPAC",
                List.of(new SiriJson.Call("IDFM:2002", now, now.plusSeconds(60)))))))));

        List<StopCall> calls = primRealtimeClient.getStopCalls(MiniGtfs.CHATELET).value();
        List<EstimatedVehicleJourney> journeys = primRealtimeClient.getEstimatedVehicleJourneys(MiniGtfs.RER_A).value();

        assertThat(calls).singleElement().satisfies(call -> {
            assertThat(call.destination()).isEqualTo("Marne-la-Vallée");
            assertThat(call.departureTime()).isEqualTo(now.plusSeconds(120));
            assertThat(call.platform()).isEqualTo("2");
            assertThat(call.vehicleJourneyName()).isEqualTo("154023");
        });
        assertThat(journeys).singleElement().satisfies(journey -> {
            assertThat(journey.getDestinationName()).singleElement().satisfies(name -> assertThat(name.getValue()).isEqualTo("Fontenay-sous-Bois"));
            assertThat(journey.getEstimatedCalls().getEstimatedCall()).singleElement().satisfies(call -> assertThat(call.getDestinationDisplay())
                .singleElement().satisfies(display -> assertThat(display.getValue()).isEqualTo("Fontenay-sous-Bois")));
        });
    }

    @Test
    void fallsBackToTheScheduleWhenPrimFails() {
        EXTERNAL.on("/prim/stop-monitoring", request -> "STIF:StopArea:SP:70003:".equals(request.param("MonitoringRef"))
            ? Response.status(503)
            : Response.json(SiriJson.stopMonitoring(List.of())));

        Api.Response departures = user.get("/api/v2/stops/IDFM:70003/departures");

        assertThat(departures.status()).isEqualTo(200);
        assertThat(departures.json().path("realtimeAvailable").asBoolean()).isFalse();
        assertThat(departures.json().path("lines").values().stream()
            .flatMap(group -> group.path("departures").values().stream())
            .noneMatch(departure -> departure.path("realtime").asBoolean())).isTrue();
        assertThat(EXTERNAL.requests("/prim/stop-monitoring")).hasSize(1);
    }

    @Test
    void listsTheDeparturesAroundAPosition() {
        JsonNode nearby = user.get("/api/v2/nearby/departures?lat=48.8584&lon=2.3470&radius=300&maxStops=3").json();

        assertThat(nearby).singleElement().satisfies(stop -> {
            assertThat(stop.path("stop").path("id").asString()).isEqualTo("IDFM:70001");
            assertThat(stop.path("stop").path("distance").asInt()).isZero();
            assertThat(stop.path("realtimeAvailable").asBoolean()).isTrue();
        });
    }

    @Test
    void placesTheVehiclesOfALine() {
        JsonNode vehicles = user.get("/api/v2/lines/C01742/vehicles").json();

        assertThat(vehicles).singleElement().satisfies(vehicle -> {
            assertThat(vehicle.path("id").asString()).isEqualTo("RERA-1");
            assertThat(vehicle.path("name").asString()).isEqualTo("UPAC");
            assertThat(vehicle.path("destination").asString()).isEqualTo("Fontenay-sous-Bois");
            assertThat(vehicle.path("direction").asInt()).isZero();
            assertThat(vehicle.path("fromStopId").asString()).isEqualTo("IDFM:70001");
            assertThat(vehicle.path("toStopId").asString()).isEqualTo("IDFM:70002");
            assertThat(vehicle.path("progress").asDouble()).isBetween(0.0, 1.0);
            assertThat(vehicle.path("calls").values().stream().map(call -> call.path("stopName").asString()))
                .containsExactly("Gare de Lyon", "Nation", "Vincennes", "Fontenay-sous-Bois");
        });
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).singleElement()
            .satisfies(request -> assertThat(request.param("LineRef")).isEqualTo("STIF:Line::C01742:"));

        // Cached until PRIM has a new answer: the estimated-timetable quota is small
        user.get("/api/v2/lines/C01742/vehicles");
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).hasSize(1);
    }

    @Test
    void takesTheVehiclesFromTheNetworkFeedAndAsksTheLinesItLacksAlone() {
        // The whole network in one request: here the Noctilien only, the bus 341 has no real time in it (a line no other
        // test asks the vehicles of: the last load of each line is kept)
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/estimated-timetable", request -> Response.json(SiriJson.estimatedTimetable("ALL".equals(request.param("LineRef"))
            ? List.of(new SiriJson.Journey("N11-NET-1", MiniGtfs.NOCTILIEN_11, "Nation", "IDFM:3003", null,
                List.of(new SiriJson.Call("IDFM:3003", now.plusSeconds(120), now.plusSeconds(120)))))
            : List.of())));
        networkVehicleFeed.read();

        JsonNode night = user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/vehicles").json();
        user.get("/api/v2/lines/" + MiniGtfs.BUS_341 + "/vehicles");

        assertThat(night).singleElement().satisfies(vehicle -> {
            assertThat(vehicle.path("id").asString()).isEqualTo("N11-NET-1");
            assertThat(vehicle.path("fromStopId").asString()).isEqualTo(MiniGtfs.CHATELET);
            assertThat(vehicle.path("toStopId").asString()).isEqualTo(MiniGtfs.NATION);
        });
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).extracting(request -> request.param("LineRef"))
            .containsExactly("ALL", "STIF:Line::" + MiniGtfs.BUS_341 + ":");
        assertThat(EXTERNAL.requests("/prim/estimated-timetable").getFirst().header("apiKey")).isEqualTo("test-prim-key");
    }

    @Test
    void givesTheVehiclesOfAPartOfTheMapFromTheNetworkFeedOnly() {
        // A bus no other test asks the vehicles of: the last load of each line is kept
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/estimated-timetable", request -> Response.json(SiriJson.estimatedTimetable("ALL".equals(request.param("LineRef"))
            ? List.of(new SiriJson.Journey("178-MAP-1", MiniGtfs.BUS_178, "Gabriel Péri", "IDFM:16001", null,
                List.of(new SiriJson.Call("IDFM:16001", now.plusSeconds(120), now.plusSeconds(120)))))
            : List.of())));
        networkVehicleFeed.read();

        // Around Faubourg de l'Arche, where it comes from
        String box = "/api/v2/vehicles?minLat=48.89&minLon=2.23&maxLat=48.90&maxLon=2.25";
        JsonNode answer = user.get(box).json();
        assertThat(answer.path("complete").asBoolean()).isTrue();
        assertThat(answer.path("lines")).singleElement().satisfies(line -> assertThat(line.path("id").asString()).isEqualTo(MiniGtfs.BUS_178));
        assertThat(answer.path("vehicles")).singleElement().satisfies(vehicle -> {
            assertThat(vehicle.path("id").asString()).isEqualTo("178-MAP-1");
            assertThat(vehicle.path("path").asString()).isNotEmpty();
            Instant arrives = Instant.parse(answer.path("at").asString()).plusSeconds(vehicle.path("stops").path(0).path(1).asLong());
            assertThat(arrives).isBetween(now.plusSeconds(119), now.plusSeconds(121));
        });

        assertThat(user.get(box + "&modes=METRO,RER").json().path("vehicles")).isEmpty();
        // Too wide for the buses, not for the trains
        String region = "/api/v2/vehicles?minLat=48.5&minLon=2&maxLat=49&maxLon=2.8";
        assertThat(user.get(region).status()).isEqualTo(400);
        assertThat(user.get(region + "&modes=RER").status()).isEqualTo(200);
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).extracting(request -> request.param("LineRef")).containsOnly("ALL");
    }

    @Test
    void tellsWhenVehiclesLeftAStopFromTheNetworkFeedOnly() {
        // A Noctilien measured leaving Châtelet a minute ago (a call already made, IDFM's new platform)
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String recorded = "\"RecordedCalls\":{\"RecordedCall\":[{\"StopPointRef\":{\"value\":\"STIF:StopPoint:Q:1003:\"},"
            + "\"AimedDepartureTime\":\"" + now.minusSeconds(120) + "\",\"ActualDepartureTime\":\"" + now.minusSeconds(60) + "\"}]},";
        EXTERNAL.on("/prim/estimated-timetable", request -> Response.json(SiriJson.estimatedTimetable("ALL".equals(request.param("LineRef"))
            ? List.of(new SiriJson.Journey("N11-NET-2", MiniGtfs.NOCTILIEN_11, "Nation", "IDFM:3003", null,
                List.of(new SiriJson.Call("IDFM:3003", now.plusSeconds(600), now.plusSeconds(600)))))
            : List.of()).replace("\"EstimatedCalls\"", recorded + "\"EstimatedCalls\"")));
        networkVehicleFeed.read();

        JsonNode departed = user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/departed?from=" + MiniGtfs.CHATELET).json();

        assertThat(departed).singleElement().satisfies(ride -> {
            assertThat(Instant.parse(ride.path("leftAt").asString())).isEqualTo(now.minusSeconds(60));
            assertThat(Instant.parse(ride.path("aimedTime").asString())).isEqualTo(now.minusSeconds(120));
            assertThat(ride.path("destination").asString()).isEqualTo("Nation");
        });
        // Never the line's own estimated-timetable
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).extracting(request -> request.param("LineRef")).containsOnly("ALL");
        assertThat(user.get("/api/v2/lines/C99999/departed?from=" + MiniGtfs.CHATELET).status()).isEqualTo(404);
    }

    @Test
    void givesAJourneyWholeFromTheNetworkFeed() {
        // A Noctilien numbered 123456 measured leaving Châtelet a minute ago, a minute late, next at Nation
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String recorded = "\"RecordedCalls\":{\"RecordedCall\":[{\"StopPointRef\":{\"value\":\"STIF:StopPoint:Q:1003:\"},"
            + "\"AimedDepartureTime\":\"" + now.minusSeconds(120) + "\",\"ActualDepartureTime\":\"" + now.minusSeconds(60) + "\"}]},";
        EXTERNAL.on("/prim/estimated-timetable", request -> Response.json(SiriJson.estimatedTimetable("ALL".equals(request.param("LineRef"))
            ? List.of(new SiriJson.Journey("N11-NET-3", MiniGtfs.NOCTILIEN_11, "Nation", "IDFM:3003", "123456",
                List.of(new SiriJson.Call("IDFM:3003", now.plusSeconds(240), now.plusSeconds(300)))))
            : List.of()).replace("\"EstimatedCalls\"", recorded + "\"EstimatedCalls\"")));
        networkVehicleFeed.read();

        JsonNode run = user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/run?stop=" + MiniGtfs.NATION + "&trainNumber=123456").json();

        assertThat(run.path("id").asString()).isEqualTo("N11-NET-3");
        assertThat(run.path("past")).singleElement().satisfies(call -> {
            assertThat(call.path("stopId").asString()).isEqualTo(MiniGtfs.CHATELET);
            assertThat(Instant.parse(call.path("departure").asString())).isEqualTo(now.minusSeconds(60));
            assertThat(call.path("measured").asBoolean()).isTrue();
            assertThat(call.path("delaySeconds").asInt()).isEqualTo(60);
        });
        assertThat(run.path("next")).singleElement().satisfies(call -> assertThat(call.path("stopId").asString()).isEqualTo(MiniGtfs.NATION));
        assertThat(run.path("vehicle").path("fromStopId").asString()).isEqualTo(MiniGtfs.CHATELET);
        // By its scheduled time at the stop, or its vehicle's id
        assertThat(user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/run?stop=" + MiniGtfs.NATION + "&aimed=" + now.plusSeconds(240))
            .json().path("id").asString()).isEqualTo("N11-NET-3");
        assertThat(user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/run?vehicle=N11-NET-3").json().path("id").asString())
            .isEqualTo("N11-NET-3");
        assertThat(user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/run?vehicle=other").status()).isEqualTo(404);
        assertThat(user.get("/api/v2/lines/" + MiniGtfs.NOCTILIEN_11 + "/run?stop=" + MiniGtfs.NATION).status()).isEqualTo(400);
        // Never the line's own estimated-timetable
        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).extracting(request -> request.param("LineRef")).containsOnly("ALL");
    }

    @Test
    void followsVehiclesStopByStopWhenJourneysMixThem() {
        // RATP lines only give the next passages per stop, under made-up journeys mixing vehicles: one train is at
        // Châtelet (its first stop) leaving in 2 min, then Gare de Lyon +4, Nation +6; another left Châtelet and
        // reaches Gare de Lyon in 1 min, Nation in 3
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/estimated-timetable", Response.json(SiriJson.estimatedTimetable(List.of(
            new SiriJson.Journey("made-up-A", "C01371", "Nation", "IDFM:3001", null, List.of(
                new SiriJson.Call("IDFM:3001", now.plus(Duration.ofMinutes(3)), now.plus(Duration.ofMinutes(3))),
                new SiriJson.Call("IDFM:2001", now.plus(Duration.ofMinutes(4)), now.plus(Duration.ofMinutes(4))),
                new SiriJson.Call("IDFM:1001", now.plus(Duration.ofMinutes(2)), now.plus(Duration.ofMinutes(2))))),
            new SiriJson.Journey("made-up-B", "C01371", "Nation", "IDFM:3001", null, List.of(
                new SiriJson.Call("IDFM:2001", now.plus(Duration.ofMinutes(1)), now.plus(Duration.ofMinutes(1))),
                new SiriJson.Call("IDFM:3001", now.plus(Duration.ofMinutes(6)), now.plus(Duration.ofMinutes(6)))))))));

        JsonNode vehicles = user.get("/api/v2/lines/C01371/vehicles").json();

        assertThat(vehicles).hasSize(2);
        assertThat(vehicles.values().stream().map(vehicle -> vehicle.path("id").asString())).noneMatch(id -> id.startsWith("made-up"));
        JsonNode waiting = vehicles.values().stream().filter(vehicle -> vehicle.path("fromStopId").isNull()).findFirst().orElseThrow();
        assertThat(waiting.path("toStopId").asString()).isEqualTo("IDFM:70001");
        assertThat(waiting.path("calls").values().stream().map(call -> call.path("stopName").asString()))
            .containsExactly("Châtelet", "Gare de Lyon", "Nation");
        JsonNode running = vehicles.values().stream().filter(vehicle -> !vehicle.path("fromStopId").isNull()).findFirst().orElseThrow();
        assertThat(running.path("fromStopId").asString()).isEqualTo("IDFM:70001");
        assertThat(running.path("toStopId").asString()).isEqualTo("IDFM:70002");
        assertThat(running.path("destination").asString()).isEqualTo("Nation");
        // Halfway: a minute left on a two-minute segment
        assertThat(running.path("progress").asDouble()).isCloseTo(0.5, within(0.05));
        assertThat(running.path("calls").values().stream().map(call -> call.path("stopName").asString()))
            .containsExactly("Gare de Lyon", "Nation");
    }

    @Test
    void aLineWithoutRealTimeHasNoVehicles() {
        Api.Response vehicles = user.get("/api/v2/lines/C02000/vehicles");

        assertThat(vehicles.status()).isEqualTo(200);
        assertThat(vehicles.json()).isEmpty();
        // Asked again in a while only: nothing to see, and the quota is small
        assertThat(maxAge(vehicles)).isBetween(200, 300);
    }

    @Test
    void aLineWhoseVehiclesPrimRefusesHasNone() {
        EXTERNAL.on("/prim/estimated-timetable", Response.json(400, "{\"message\":\"unknown LineRef\"}"));

        Api.Response vehicles = user.get("/api/v2/lines/" + MiniGtfs.RER_A_REPLACEMENT + "/vehicles");

        assertThat(EXTERNAL.requests("/prim/estimated-timetable")).isNotEmpty();
        assertThat(vehicles.status()).isEqualTo(200);
        assertThat(vehicles.json()).isEmpty();
    }

    @Test
    void followsARideToItsArrival() {
        JsonNode rides = user.get("/api/v2/lines/C01742/rides?from=IDFM:70001&to=IDFM:70002").json();

        JsonNode first = rides.path(0);
        assertThat(first.path("departure").path("trainNumber").asString()).isEqualTo(ExternalApis.RER_A_TRAIN);
        assertThat(first.path("destination").asString()).isEqualTo("Fontenay-sous-Bois");
        // Same train in the stop-monitoring of Gare de Lyon, 3 min later (the two stops' answers may be cached from
        // stubs made a second apart by earlier tests)
        assertThat(first.path("arrivalSource").asString()).isEqualTo("realtime");
        // Its platform there, from the same real time
        assertThat(first.path("arrivalPlatform").asString()).isEqualTo("A");
        assertThat(Duration.between(Instant.parse(first.path("departure").path("time").asString()), Instant.parse(first.path("arrivalAt").asString())).toSeconds())
            .isBetween(178L, 182L);
        // Not in the schedule: where it stops is not known
        assertThat(first.has("stops")).isFalse();
        // Then trains from the schedule, with their stops
        assertThat(rides.values().stream().skip(1)).allSatisfy(ride -> {
            assertThat(ride.path("arrivalSource").asString()).isEqualTo("scheduled");
            assertThat(stopNames(ride)).containsExactly("Châtelet", "Gare de Lyon");
        });
    }

    @Test
    void tellsWhereEachRideStops() {
        // RER A from Châtelet to Nation while it runs (from the next 8:00 or 20:00): trains through Gare de Lyon, and
        // hourly express trains straight there
        ZonedDateTime now = ZonedDateTime.now(ParisTime.ZONE);
        ZonedDateTime after = now.truncatedTo(ChronoUnit.DAYS).withHour(8);
        while (after.isBefore(now)) {
            after = after.plusHours(12);
        }
        JsonNode rides = user.get("/api/v2/lines/C01742/rides?from=IDFM:70001&to=IDFM:70003&limit=10&after=" + after.toInstant()).json();

        assertThat(rides.values().stream().map(RealtimeIT::stopNames))
            .contains(List.of("Châtelet", "Nation"), List.of("Châtelet", "Gare de Lyon", "Nation"))
            .allSatisfy(stops -> assertThat(stops).hasSizeBetween(2, 3));
        // Each train at its own times, from its departure to its arrival, at its quays
        JsonNode express = rides.values().stream().filter(ride -> ride.path("stops").size() == 2).findFirst().orElseThrow();
        JsonNode stops = express.path("stops");
        Instant departure = Instant.parse(express.path("departure").path("time").asString());
        assertThat(Instant.parse(stops.path(0).path("time").asString())).isEqualTo(departure);
        assertThat(Instant.parse(stops.path(1).path("time").asString()))
            .isEqualTo(Instant.parse(express.path("arrivalAt").asString()))
            .isEqualTo(departure.plus(Duration.ofMinutes(4)));
        assertThat(stops.path(1).path("lat").asDouble()).isCloseTo(MiniGtfs.STOP_AREAS.get(MiniGtfs.NATION).lat() + 0.0001, within(1e-6));
        JsonNode stopping = rides.values().stream().filter(ride -> ride.path("stops").size() == 3).findFirst().orElseThrow();
        assertThat(Duration.between(Instant.parse(stopping.path("departure").path("time").asString()),
            Instant.parse(stopping.path("stops").path(1).path("time").asString()))).isEqualTo(Duration.ofMinutes(3));
    }

    /**
     * The 341's scheduled departures: every 15 min, but for the night, its last bus at 02:30 and its first at 03:00
     * (the tests running between midnight and 03:00)
     */
    private static void everyQuarterHour(List<Instant> departures) {
        for (int k = 1; k < departures.size(); k++) {
            boolean night = departures.get(k).atZone(ParisTime.ZONE).toLocalTime().equals(LocalTime.of(3, 0));
            assertThat(Duration.between(departures.get(k - 1), departures.get(k))).isEqualTo(Duration.ofMinutes(night ? 30 : 15));
        }
    }

    @Test
    void givesEachBusOnceWhenItsLineServesTwoStopsOfTheStopArea() {
        // The 341 at Péreire: each bus listed at its two stops of the same name, a minute apart, without scheduled time
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/stop-monitoring", request -> Response.json(SiriJson.stopMonitoring(
            "STIF:StopArea:SP:70009:".equals(request.param("MonitoringRef")) ? List.of(
                new SiriJson.Visit(MiniGtfs.BUS_341, "Charles de Gaulle - Étoile", null, now.plusSeconds(300), null, null, null, "Péreire Levallois"),
                new SiriJson.Visit(MiniGtfs.BUS_341, "Charles de Gaulle - Étoile", null, now.plusSeconds(360), null, null, null, "Péreire Levallois"))
                : List.of())));

        JsonNode rides = user.get("/api/v2/lines/" + MiniGtfs.BUS_341 + "/rides?from=" + MiniGtfs.PEREIRE + "&to=" + MiniGtfs.ETOILE + "&limit=10").json();

        List<Instant> departures = departures(rides);
        assertThat(departures.getFirst()).isEqualTo(now.plusSeconds(300));
        assertThat(departures).doesNotHaveDuplicates().doesNotContain(now.plusSeconds(360));
        // Then the schedule: each bus once, a quarter of an hour apart, to the first stop of Étoile
        everyQuarterHour(departures.subList(1, departures.size()));
        assertThat(rides.values().stream().skip(1)).isNotEmpty().allSatisfy(ride -> assertThat(rideTime(ride)).isEqualTo(Duration.ofMinutes(2)));
    }

    @Test
    void givesEachScheduledBusOnceFromAndToTwoStopsOfAStopArea() {
        // Back from Étoile, without real time: each bus once, from its first stop of Étoile to its first of Péreire
        List<JsonNode> rides = new ArrayList<>(
            user.get("/api/v2/lines/" + MiniGtfs.BUS_341 + "/rides?from=" + MiniGtfs.ETOILE + "&to=" + MiniGtfs.PEREIRE + "&limit=10").json().values());

        // In the minute a bus has left its first stop of Étoile and not its second yet (the tests running at 23:46), it is
        // still caught at the second one, a minute after the quarter: first, 14 min before the next one
        Function<JsonNode, Instant> departure = ride -> Instant.parse(ride.path("departure").path("time").asString());
        if (rides.size() > 1 && Duration.between(departure.apply(rides.get(0)), departure.apply(rides.get(1))).equals(Duration.ofMinutes(14))) {
            rides.removeFirst();
        }
        List<Instant> departures = rides.stream().map(departure).toList();
        assertThat(departures).hasSizeGreaterThan(2).doesNotHaveDuplicates();
        everyQuarterHour(departures);
        assertThat(rides).allSatisfy(ride -> {
            assertThat(ride.path("arrivalSource").asString()).isEqualTo("scheduled");
            assertThat(rideTime(ride)).isEqualTo(Duration.ofMinutes(2));
            // Each stop under its own name, as Navitia's journeys name them, not twice the stop area's
            assertThat(stopNames(ride)).containsExactly("Charles de Gaulle - Étoile - Carnot", "Charles de Gaulle - Étoile - Wagram",
                "Péreire Levallois");
        });
    }

    @Test
    void boardsALoopOnItsWayBack() {
        // The 412 at Marcel Maillard, both quays listed towards La Croix de Berny: a bus on its way out (round Châtenay
        // first, 30 min to Théâtre - Mairie) then one on its way back (10 min)
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        EXTERNAL.on("/prim/stop-monitoring", request -> Response.json(SiriJson.stopMonitoring(
            "STIF:StopArea:SP:70012:".equals(request.param("MonitoringRef")) ? List.of(
                new SiriJson.Visit(MiniGtfs.BUS_412, "Gare de la Croix de Berny", null, now.plusSeconds(120), null, null, null, "Marcel Maillard",
                    MiniGtfs.MAILLARD_OUT),
                new SiriJson.Visit(MiniGtfs.BUS_412, "Gare de la Croix de Berny", null, now.plusSeconds(300), null, null, null, "Marcel Maillard",
                    MiniGtfs.MAILLARD_BACK))
                : List.of())));

        JsonNode rides = user.get("/api/v2/lines/" + MiniGtfs.BUS_412 + "/rides?from=" + MiniGtfs.MARCEL_MAILLARD + "&to=" + MiniGtfs.THEATRE_MAIRIE
            + "&limit=10").json();

        // Not the bus on its way out, nor any ride round the loop
        assertThat(departures(rides).getFirst()).isEqualTo(now.plusSeconds(300));
        assertThat(rides.values()).hasSizeGreaterThan(2).allSatisfy(ride -> {
            assertThat(rideTime(ride)).isEqualTo(Duration.ofMinutes(10));
            assertThat(ride.path("departure").has("quayId")).isFalse();
        });
        assertThat(rides.values().stream().skip(1)).allSatisfy(ride -> assertThat(stopNames(ride)).containsExactly("Marcel Maillard", "Théâtre - Mairie"));

        // To Châtenay, the way out is the ride
        JsonNode toChatenay = user.get("/api/v2/lines/" + MiniGtfs.BUS_412 + "/rides?from=" + MiniGtfs.MARCEL_MAILLARD + "&to=" + MiniGtfs.CHATENAY
            + "&limit=10").json();
        assertThat(departures(toChatenay).getFirst()).isEqualTo(now.plusSeconds(120));
        assertThat(departures(toChatenay)).doesNotContain(now.plusSeconds(300));
    }

    @Test
    void spansTheRidesOfALoopFromItsWayBack() {
        JsonNode span = user.get("/api/v2/lines/" + MiniGtfs.BUS_412 + "/rides/span?from=" + MiniGtfs.MARCEL_MAILLARD + "&to=" + MiniGtfs.THEATRE_MAIRIE)
            .json();

        for (String ride : List.of("first", "last", "next")) {
            assertThat(Duration.between(Instant.parse(span.path(ride).path("departure").asString()), Instant.parse(span.path(ride).path("arrival").asString())))
                .as(ride).isEqualTo(Duration.ofMinutes(10));
        }
    }

    private static List<Instant> departures(JsonNode rides) {
        return rides.values().stream().map(ride -> Instant.parse(ride.path("departure").path("time").asString())).toList();
    }

    private static Duration rideTime(JsonNode ride) {
        return Duration.between(Instant.parse(ride.path("departure").path("time").asString()), Instant.parse(ride.path("arrivalAt").asString()));
    }

    private static List<String> stopNames(JsonNode ride) {
        return ride.path("stops").values().stream().map(stop -> stop.path("name").asString()).toList();
    }

    @Test
    void refusesRidesTooFarAhead() {
        Api.Response rides = user.get("/api/v2/lines/C01742/rides?from=IDFM:70001&to=IDFM:70002&after=" + Instant.now().plus(Duration.ofDays(1)));

        assertThat(rides.status()).isEqualTo(400);
    }

    @Test
    void tellsTheFirstAndLastRidesOfTheNight() {
        JsonNode span = user.get("/api/v2/lines/C01742/rides/span?from=IDFM:70001&to=IDFM:70003").json();

        // RER A from Châtelet to Nation: 5:00 to 1:45 the next night (the express trains too), every service day. The
        // one running now: yesterday's until its last train has left.
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(ParisTime.ZONE);
        LocalDate day = ParisTime.ofServiceDay(today.minusDays(1), 25 * 3600 + 45 * 60).isBefore(now) ? today : today.minusDays(1);
        assertThat(Instant.parse(span.path("first").path("departure").asString())).isEqualTo(ParisTime.ofServiceDay(day, 5 * 3600));
        JsonNode last = span.path("last");
        assertThat(Instant.parse(last.path("departure").asString())).isEqualTo(ParisTime.ofServiceDay(day, 25 * 3600 + 45 * 60));
        // Two stops further
        assertThat(Instant.parse(last.path("arrival").asString())).isEqualTo(ParisTime.ofServiceDay(day, 25 * 3600 + 51 * 60));
        assertThat(last.path("destination").asString()).isEqualTo("Fontenay-sous-Bois");
        assertThat(Instant.parse(span.path("next").path("departure").asString())).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 5 * 3600));

        // Westbound trains the other way; none to a stop area the line does not serve
        JsonNode none = user.get("/api/v2/lines/C01742/rides/span?from=IDFM:70003&to=IDFM:70001").json();
        assertThat(none.has("last")).isTrue();
        assertThat(user.get("/api/v2/lines/C01742/rides/span?from=IDFM:70001&to=IDFM:70008").json().has("last")).isFalse();
        assertThat(user.get("/api/v2/lines/C99999/rides/span?from=IDFM:70001&to=IDFM:70003").status()).isEqualTo(404);
    }

    @Test
    void endsTheNightWithTheRidesOfTheNextDaysCalendar() {
        // The 178: 0:20 and 0:49 are on the next day's calendar, as IDFM does for the trains (the L's 0:20 and 0:49)
        LocalDate day = LocalDate.of(2026, 12, 4);
        for (int now : List.of(22 * 3600, 24 * 3600 + 5 * 60, 24 * 3600 + 25 * 60)) {
            RideSpan span = rideService.getSpan(MiniGtfs.BUS_178, MiniGtfs.FAUBOURG_DE_L_ARCHE, MiniGtfs.GABRIEL_PERI, ParisTime.ofServiceDay(day, now));

            assertThat(span.first().departure()).as("first at %d", now).isEqualTo(ParisTime.ofServiceDay(day, 6 * 3600));
            assertThat(span.last().departure()).as("last at %d", now).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 49 * 60));
            assertThat(span.last().arrival()).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 59 * 60));
            assertThat(span.next().departure()).as("next at %d", now).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 6 * 3600));
        }

        // Once it has left, the next day's
        RideSpan over = rideService.getSpan(MiniGtfs.BUS_178, MiniGtfs.FAUBOURG_DE_L_ARCHE, MiniGtfs.GABRIEL_PERI, ParisTime.ofServiceDay(day, 25 * 3600));
        assertThat(over.first().departure()).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 6 * 3600));
        assertThat(over.last().departure()).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 24 * 3600 + 49 * 60));
    }

    @Test
    void neverEndsTheNightOfALineRunningAllNight() {
        // The 341, every 15 min from 3:00 to 2:30 the next night: at any time, the ride after its last one follows it
        LocalDate day = LocalDate.of(2026, 12, 4);
        for (int now : List.of(12 * 3600, 23 * 3600, 25 * 3600, 26 * 3600 + 45 * 60)) {
            RideSpan span = rideService.getSpan(MiniGtfs.BUS_341, MiniGtfs.PEREIRE, MiniGtfs.ETOILE, ParisTime.ofServiceDay(day, now));

            assertThat(Duration.between(span.last().departure(), span.next().departure())).as("at %d", now).isEqualTo(Duration.ofMinutes(30));
        }
        // The Noctilien stops in the morning
        RideSpan night = rideService.getSpan(MiniGtfs.NOCTILIEN_11, MiniGtfs.CHATELET, MiniGtfs.NATION, ParisTime.ofServiceDay(day, 28 * 3600));
        assertThat(night.first().departure()).isEqualTo(ParisTime.ofServiceDay(day, 24 * 3600 + 1800));
        assertThat(night.last().departure()).isEqualTo(ParisTime.ofServiceDay(day, 29 * 3600 + 1800));
        assertThat(night.next().departure()).isEqualTo(ParisTime.ofServiceDay(day.plusDays(1), 24 * 3600 + 1800));
    }

    @Test
    void listsInTheEveningTheRidesOfTheNextDaysCalendar() {
        // Tomorrow from 23:00 on: the 0:20 once, though it is on both days' calendars (24:20 and 0:20)
        LocalDate day = LocalDate.now(ParisTime.ZONE).plusDays(1);

        List<Instant> departures = rideService.getRides(MiniGtfs.BUS_178, MiniGtfs.FAUBOURG_DE_L_ARCHE, MiniGtfs.GABRIEL_PERI,
            ParisTime.ofServiceDay(day, 23 * 3600), 10).stream().map(ride -> ride.departure().time()).toList();

        assertThat(departures).containsExactly(ParisTime.ofServiceDay(day, 23 * 3600), ParisTime.ofServiceDay(day, 23 * 3600 + 1800),
            ParisTime.ofServiceDay(day, 24 * 3600 + 20 * 60), ParisTime.ofServiceDay(day, 24 * 3600 + 49 * 60));
    }

    @Test
    void readsTheNextDaysCalendarOnlyWhenTheWindowReachesIt() {
        LocalDate day = LocalDate.of(2026, 12, 4);

        assertThat(networkRepository.findScheduledDepartures(MiniGtfs.FAUBOURG_DE_L_ARCHE, day, 23 * 3600, 25 * 3600))
            .extracting(ScheduledDepartureRow::serviceDate, ScheduledDepartureRow::departureSeconds)
            .containsExactlyInAnyOrder(tuple(day, 23 * 3600), tuple(day, 23 * 3600 + 1800), tuple(day, 24 * 3600 + 20 * 60),
                tuple(day.plusDays(1), 20 * 60), tuple(day.plusDays(1), 49 * 60));
        // After midnight, the day before's still
        assertThat(networkRepository.findScheduledDepartures(MiniGtfs.FAUBOURG_DE_L_ARCHE, day, 10 * 60, 2 * 3600))
            .extracting(ScheduledDepartureRow::serviceDate, ScheduledDepartureRow::departureSeconds)
            .containsExactlyInAnyOrder(tuple(day.minusDays(1), 24 * 3600 + 20 * 60), tuple(day, 20 * 60), tuple(day, 49 * 60));
        // At noon, the day's
        assertThat(networkRepository.findScheduledDepartures(MiniGtfs.FAUBOURG_DE_L_ARCHE, day, 12 * 3600, 14 * 3600))
            .extracting(ScheduledDepartureRow::serviceDate).containsOnly(day);
    }
}
